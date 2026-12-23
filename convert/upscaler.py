"""GPU-accelerated anime upscaling with Voronoi Alpha Bleeding and spandrel model loading."""

from __future__ import annotations

from dataclasses import dataclass
import hashlib
import inspect
from pathlib import Path
from typing import Any, Literal

import numpy as np
from PIL import Image
from scipy.ndimage import distance_transform_edt
import torch
from spandrel import ImageModelDescriptor, ModelLoader

from convert.gif_frames import DecodedGif, compute_target_size
from shared.paths import PROJECT_ROOT

MODELS_DIR = PROJECT_ROOT / "models" / "upscale"
AlphaScaleMode = Literal["lanczos", "nn"]


@dataclass(frozen=True)
class ModelSpec:
    """Metadata for a downloadable upscaling model weight."""

    key: str
    display_name: str
    filename: str
    description: str
    scale_hint: int


# Standard catalog of anime upscaling models stored under models/upscale/
MODEL_SPECS: dict[str, ModelSpec] = {
    "cugan_2x_cons": ModelSpec(
        key="cugan_2x_cons",
        display_name="Real-CUGAN 2x (conservative)",
        filename="up2x-latest-conservative.pth",
        description="B站官方 Real-CUGAN 2x 保守版，去抖动同时最大程度保留原画细节",
        scale_hint=2,
    ),
    "cugan_2x_d2": ModelSpec(
        key="cugan_2x_d2",
        display_name="Real-CUGAN 2x (denoise2x)",
        filename="up2x-latest-denoise2x.pth",
        description="B站官方 Real-CUGAN 2x 中度降噪版",
        scale_hint=2,
    ),
    "cugan_2x_d3": ModelSpec(
        key="cugan_2x_d3",
        display_name="Real-CUGAN 2x (denoise3x)",
        filename="up2x-latest-denoise3x.pth",
        description="B站官方 Real-CUGAN 2x 强降噪版，专克 GIF 256 色抖动与噪点",
        scale_hint=2,
    ),
    "cugan_4x_d3": ModelSpec(
        key="cugan_4x_d3",
        display_name="Real-CUGAN 4x (denoise3x)",
        filename="up4x-latest-denoise3x.pth",
        description="B站官方 Real-CUGAN 4x 强降噪版，直接对标 6B 4x 线条重建",
        scale_hint=4,
    ),
    "cugan_4x_cons": ModelSpec(
        key="cugan_4x_cons",
        display_name="Real-CUGAN 4x (conservative)",
        filename="up4x-latest-conservative.pth",
        description="B站官方 Real-CUGAN 4x 保守版",
        scale_hint=4,
    ),
    "animevideov3": ModelSpec(
        key="animevideov3",
        display_name="realesr-animevideov3 (4x)",
        filename="realesr-animevideov3.pth",
        description="极速动漫视频模型，线条锐利、帧间稳定性好",
        scale_hint=4,
    ),
    "anime_6b": ModelSpec(
        key="anime_6b",
        display_name="RealESRGAN_x4plus_anime_6B (4x)",
        filename="RealESRGAN_x4plus_anime_6B.pth",
        description="重型 6-block 动漫线条/五官重建模型，画质上限高",
        scale_hint=4,
    ),
    "animejanai_2x": ModelSpec(
        key="animejanai_2x",
        display_name="2x-AnimeJaNai HD V3 Sharp1",
        filename="2x_AnimeJaNai_HD_V3Sharp1_Compact.pth",
        description="OpenModelDB 社区高口碑动漫 2x 超分模型（锐利版）",
        scale_hint=2,
    ),
    "animejanai_2x_std": ModelSpec(
        key="animejanai_2x_std",
        display_name="2x-AnimeJaNai HD V3 Standard",
        filename="2x_AnimeJaNai_HD_V3_Compact.pth",
        description="OpenModelDB 社区动漫 2x 超分模型（标准版）",
        scale_hint=2,
    ),
}


def alpha_bleed_rgb(rgba_np: np.ndarray) -> np.ndarray:
    """Fill fully transparent pixels with their exact nearest opaque foreground RGB color.

    Uses an exact Euclidean distance transform (Voronoi extension) so neural convolutions
    and subsequent Lanczos downsampling never bleed black/white background halos into edges.
    """
    alpha = rgba_np[:, :, 3]
    opaque = alpha > 0
    if opaque.all() or not opaque.any():
        return rgba_np[:, :, :3].copy()

    indices = distance_transform_edt(~opaque, return_distances=False, return_indices=True)
    return rgba_np[indices[0], indices[1], :3]


def _pick_batch_size(width: int, height: int, scale: int, arch_name: str) -> int:
    """Pick a conservative GPU batch size for 8 GB VRAM to avoid OOM."""
    pixels = width * height
    heavy = arch_name.lower() in ("esrgan", "rrdbnet", "swinir", "hat", "dat") or scale >= 4
    if pixels <= 220 * 220:
        return 4 if heavy else 8
    if pixels <= 360 * 360:
        return 2 if heavy else 4
    # 500x500 with 4x RRDB outputs 2000x2000 tensors -> batch 1 keeps peak VRAM low & fast
    return 1 if heavy else 2


@dataclass
class PreparedUpscaleInput:
    """CPU-prepared unique RGB frames (Voronoi alpha-bled) and source alpha metadata."""

    bled_rgbs: list[np.ndarray]
    unique_alphas: list[np.ndarray] | None
    frame_to_unique: list[int]
    durations_ms: list[int]
    width: int
    height: int
    target_w: int
    target_h: int
    has_alpha: bool


@dataclass
class UpscaledFramesPayload:
    """Compact GPU inference output awaiting lightweight CPU alpha merge and finalization."""

    up_rgbs: list[np.ndarray]
    up_alpha_rgbs_nn: list[np.ndarray] | None
    unique_alphas: list[np.ndarray] | None
    frame_to_unique: list[int]
    durations_ms: list[int]
    target_w: int
    target_h: int
    has_alpha: bool


def _build_lanczos3_matrix(in_size: int, out_size: int, device: torch.device) -> torch.Tensor:
    """Build a row-normalized (out_size, in_size) float32 Lanczos-3 resampling matrix matching PIL."""
    scale = float(in_size) / float(out_size)
    filter_scale = max(1.0, scale)
    centers = (torch.arange(out_size, device=device, dtype=torch.float32) + 0.5) * scale - 0.5
    src = torch.arange(in_size, device=device, dtype=torch.float32)
    dist = (src.unsqueeze(0) - centers.unsqueeze(1)) / filter_scale
    mask = dist.abs() < 3.0
    weights = torch.zeros_like(dist)
    d_valid = dist[mask]
    weights[mask] = torch.sinc(d_valid) * torch.sinc(d_valid / 3.0)
    weights.div_(weights.sum(dim=1, keepdim=True).clamp_min_(1e-12))
    return weights


def _supports_target_size(upscaler: Any) -> bool:
    """Return True if upscaler.upscale_rgb_batch accepts a target_size keyword argument."""
    if isinstance(upscaler, GpuUpscaler):
        return True
    fn = getattr(upscaler, "upscale_rgb_batch", None)
    if fn is None:
        return False
    try:
        sig = inspect.signature(fn)
    except (TypeError, ValueError):
        return False
    params = sig.parameters
    if "target_size" in params:
        return True
    return any(p.kind == inspect.Parameter.VAR_KEYWORD for p in params.values())


class GpuUpscaler:
    """Resident CUDA/CPU spandrel model runner with FP16/NHWC batching, GPU Lanczos-3, and OOM-safe tiling."""

    def __init__(
        self,
        weight_path: Path,
        *,
        device: str | None = None,
        use_fp16: bool = True,
        use_channels_last: bool = True,
        tile_size: int = 0,
        tile_pad: int = 16,
    ) -> None:
        if not weight_path.is_file():
            raise FileNotFoundError(f"Model weight not found: {weight_path}")
        self.weight_path = weight_path
        self.device = torch.device(device or ("cuda" if torch.cuda.is_available() else "cpu"))
        loader = ModelLoader(device=self.device)
        desc = loader.load_from_file(weight_path)
        if not isinstance(desc, ImageModelDescriptor):
            raise TypeError(f"Expected an ImageModelDescriptor, got {type(desc).__name__}")

        self.desc = desc
        self.scale = int(desc.scale)
        self.arch_name = str(desc.architecture.name)
        self.tile_size = tile_size
        self.tile_pad = tile_pad
        self.model = desc.model.eval().to(self.device)
        self.use_fp16 = bool(use_fp16 and self.device.type == "cuda" and desc.supports_half)
        if self.use_fp16:
            self.model = self.model.half()

        # NHWC (channels_last) cuts VRAM ~30% and speeds up CUDA CNNs 15-20% (with cudnn.benchmark=False)
        self.use_channels_last = bool(use_channels_last and self.device.type == "cuda")
        if self.use_channels_last:
            try:
                self.model = self.model.to(memory_format=torch.channels_last)
            except Exception:  # noqa: BLE001
                self.use_channels_last = False

        self._lanczos_cache: dict[tuple[int, int], torch.Tensor] = {}

    def close(self) -> None:
        """Release model VRAM cleanly when switching models during benchmarks."""
        self._lanczos_cache.clear()
        del self.model
        del self.desc
        if self.device.type == "cuda":
            torch.cuda.empty_cache()

    def _get_lanczos3_matrix(self, in_size: int, out_size: int, device: torch.device) -> torch.Tensor:
        if device != self.device:
            return _build_lanczos3_matrix(in_size, out_size, device)
        key = (in_size, out_size)
        mat = self._lanczos_cache.get(key)
        if mat is None:
            if len(self._lanczos_cache) >= 16:
                self._lanczos_cache.pop(next(iter(self._lanczos_cache)))
            mat = _build_lanczos3_matrix(in_size, out_size, device)
            self._lanczos_cache[key] = mat
        return mat

    def _resize_tensor_lanczos3(self, tensor: torch.Tensor, target_size: tuple[int, int]) -> torch.Tensor:
        """Separable Lanczos-3 resize of (B, C, H, W) float32 tensor in [0, 1] to (target_w, target_h)."""
        target_w, target_h = target_size
        _, _, h_in, w_in = tensor.shape
        if w_in == target_w and h_in == target_h:
            return tensor

        out = tensor.contiguous()
        if w_in != target_w:
            ww = self._get_lanczos3_matrix(w_in, target_w, out.device)
            out = torch.matmul(out, ww.t())
        if h_in != target_h:
            wh = self._get_lanczos3_matrix(h_in, target_h, out.device)
            out = torch.matmul(wh, out)
        return out.clamp_(0.0, 1.0)

    def _forward_tensor(self, batch: torch.Tensor) -> torch.Tensor:
        if self.use_fp16 and batch.dtype != torch.float16:
            batch = batch.half()
        if self.use_channels_last:
            batch = batch.contiguous(memory_format=torch.channels_last)
        with torch.inference_mode():
            out = self.model(batch)
        return out.float().clamp_(0.0, 1.0)

    def _infer_single_tiled(self, tensor_chw: torch.Tensor, tile_size: int) -> torch.Tensor:
        """Tiled inference fallback for large images on limited VRAM."""
        _, h, w = tensor_chw.shape
        scale = self.scale
        out = torch.zeros((3, h * scale, w * scale), dtype=torch.float32, device="cpu")
        pad = self.tile_pad

        for y in range(0, h, tile_size):
            for x in range(0, w, tile_size):
                y0 = max(0, y - pad)
                x0 = max(0, x - pad)
                y1 = min(h, y + tile_size + pad)
                x1 = min(w, x + tile_size + pad)

                tile = tensor_chw[:, y0:y1, x0:x1].unsqueeze(0).to(self.device)
                tile_out = self._forward_tensor(tile).squeeze(0).cpu()

                oy0 = (y - y0) * scale
                ox0 = (x - x0) * scale
                oy1 = oy0 + min(tile_size, h - y) * scale
                ox1 = ox0 + min(tile_size, w - x) * scale

                out[:, y * scale : min(h, y + tile_size) * scale, x * scale : min(w, x + tile_size) * scale] = (
                    tile_out[:, oy0:oy1, ox0:ox1]
                )
        return out

    def upscale_rgb_batch(
        self,
        rgb_arrays: list[np.ndarray],
        *,
        target_size: tuple[int, int] | None = None,
    ) -> list[np.ndarray]:
        """Upscale a list of uint8 HxWx3 RGB numpy arrays on GPU.

        When ``target_size=(target_w, target_h)`` is provided, applies GPU separable Lanczos-3
        resampling before device-to-host transfer (16x smaller D2H copy with ~58 dB PIL parity).
        """
        if not rgb_arrays:
            return []

        h, w = rgb_arrays[0].shape[:2]
        batch_size = _pick_batch_size(w, h, self.scale, self.arch_name)
        results: list[np.ndarray] = []

        idx = 0
        while idx < len(rgb_arrays):
            chunk = rgb_arrays[idx : idx + batch_size]
            stacked = np.stack(chunk, axis=0)  # (B, H, W, 3) uint8

            if self.tile_size > 0 and max(h, w) > self.tile_size:
                tensor_cpu = torch.from_numpy(stacked).permute(0, 3, 1, 2).float().div_(255.0)
                for b in range(tensor_cpu.shape[0]):
                    out_chw = self._infer_single_tiled(tensor_cpu[b], self.tile_size)
                    with torch.inference_mode():
                        if target_size is not None:
                            out_chw = self._resize_tensor_lanczos3(out_chw.unsqueeze(0), target_size).squeeze(0)
                        out_hwc = out_chw.mul_(255.0).round_().byte().permute(1, 2, 0).numpy()
                    results.append(out_hwc)
                idx += len(chunk)
                continue

            try:
                with torch.inference_mode():
                    # Compact uint8 H2D transfer (4x smaller than float32) followed by on-device cast/scale
                    batch = torch.from_numpy(stacked).to(self.device, non_blocking=True).permute(0, 3, 1, 2)
                    batch = batch.half().div_(255.0) if self.use_fp16 else batch.float().div_(255.0)
                    out = self._forward_tensor(batch)
                    if target_size is not None:
                        out = self._resize_tensor_lanczos3(out, target_size)
                    out_np = out.mul_(255.0).round_().byte().permute(0, 2, 3, 1).cpu().numpy()
                for b in range(out_np.shape[0]):
                    results.append(out_np[b])
                idx += len(chunk)
            except torch.cuda.OutOfMemoryError:
                torch.cuda.empty_cache()
                if batch_size > 1:
                    batch_size = 1
                else:
                    # Fallback to 256px tiling on OOM (keep resize on CPU to remain OOM-proof)
                    tensor_cpu = torch.from_numpy(stacked).permute(0, 3, 1, 2).float().div_(255.0)
                    for b in range(tensor_cpu.shape[0]):
                        out_chw = self._infer_single_tiled(tensor_cpu[b], 256)
                        with torch.inference_mode():
                            if target_size is not None:
                                out_chw = self._resize_tensor_lanczos3(out_chw.unsqueeze(0), target_size).squeeze(0)
                            out_hwc = out_chw.mul_(255.0).round_().byte().permute(1, 2, 0).numpy()
                        results.append(out_hwc)
                    idx += len(chunk)

        return results


def prepare_gif_for_upscale(
    decoded: DecodedGif,
    *,
    custom_emoji: bool = False,
) -> PreparedUpscaleInput:
    """CPU Stage A: deduplicate GIF frames and apply Voronoi alpha bleeding before GPU inference."""
    target_w, target_h = compute_target_size(decoded.width, decoded.height, custom_emoji=custom_emoji)

    bled_rgbs: list[np.ndarray] = []
    unique_alphas: list[np.ndarray] | None = [] if decoded.has_alpha else None
    frame_to_unique: list[int] = []
    seen_hashes: dict[bytes, int] = {}

    for fr in decoded.frames:
        rgba = fr if fr.mode == "RGBA" else fr.convert("RGBA")
        arr = np.asarray(rgba, dtype=np.uint8)
        digest = hashlib.blake2b(arr.tobytes(), digest_size=16).digest()
        uid = seen_hashes.get(digest)
        if uid is None:
            uid = len(bled_rgbs)
            seen_hashes[digest] = uid
            if decoded.has_alpha:
                bled_rgbs.append(alpha_bleed_rgb(arr))
                assert unique_alphas is not None
                unique_alphas.append(arr[:, :, 3].copy())
            else:
                bled_rgbs.append(arr[:, :, :3].copy())
        frame_to_unique.append(uid)

    return PreparedUpscaleInput(
        bled_rgbs=bled_rgbs,
        unique_alphas=unique_alphas,
        frame_to_unique=frame_to_unique,
        durations_ms=list(decoded.durations_ms),
        width=decoded.width,
        height=decoded.height,
        target_w=target_w,
        target_h=target_h,
        has_alpha=decoded.has_alpha,
    )


def run_gpu_upscale_prepared(
    prep: PreparedUpscaleInput,
    upscaler: GpuUpscaler,
    *,
    alpha_mode: AlphaScaleMode = "lanczos",
) -> UpscaledFramesPayload:
    """GPU Stage B: run neural inference (with GPU Lanczos-3 downsampling when supported)."""
    target_size = (prep.target_w, prep.target_h)
    use_gpu_resize = _supports_target_size(upscaler)

    if use_gpu_resize:
        up_rgbs = upscaler.upscale_rgb_batch(prep.bled_rgbs, target_size=target_size)
    else:
        up_rgbs = upscaler.upscale_rgb_batch(prep.bled_rgbs)

    up_alpha_rgbs_nn: list[np.ndarray] | None = None
    keep_unique_alphas = prep.unique_alphas
    if prep.has_alpha and alpha_mode == "nn":
        assert prep.unique_alphas is not None
        alpha_rgbs = [np.repeat(a[:, :, None], 3, axis=2) for a in prep.unique_alphas]
        if use_gpu_resize:
            up_alpha_rgbs_nn = upscaler.upscale_rgb_batch(alpha_rgbs, target_size=target_size)
        else:
            up_alpha_rgbs_nn = upscaler.upscale_rgb_batch(alpha_rgbs)
        keep_unique_alphas = None

    return UpscaledFramesPayload(
        up_rgbs=up_rgbs,
        up_alpha_rgbs_nn=up_alpha_rgbs_nn,
        unique_alphas=keep_unique_alphas,
        frame_to_unique=prep.frame_to_unique,
        durations_ms=prep.durations_ms,
        target_w=prep.target_w,
        target_h=prep.target_h,
        has_alpha=prep.has_alpha,
    )


def finalize_upscaled_gif(payload: UpscaledFramesPayload) -> DecodedGif:
    """CPU Stage C helper: combine target-sized RGB with directly resized alpha into a DecodedGif."""
    target_w, target_h = payload.target_w, payload.target_h
    target_size = (target_w, target_h)
    unique_final_frames: list[Image.Image] = []

    for i, rgb_up in enumerate(payload.up_rgbs):
        if rgb_up.shape[1] == target_w and rgb_up.shape[0] == target_h:
            rgb_np = rgb_up
        else:
            rgb_img = Image.fromarray(rgb_up, mode="RGB").resize(target_size, Image.Resampling.LANCZOS)
            rgb_np = np.asarray(rgb_img, dtype=np.uint8)

        if payload.has_alpha:
            if payload.up_alpha_rgbs_nn is not None:
                a_arr = np.mean(payload.up_alpha_rgbs_nn[i], axis=2).round().astype(np.uint8)
                if a_arr.shape[1] != target_w or a_arr.shape[0] != target_h:
                    a_img = Image.fromarray(a_arr, mode="L").resize(target_size, Image.Resampling.LANCZOS)
                    a_np = np.asarray(a_img, dtype=np.uint8)
                else:
                    a_np = a_arr
            else:
                assert payload.unique_alphas is not None
                a_src = payload.unique_alphas[i]
                if a_src.shape[1] != target_w or a_src.shape[0] != target_h:
                    a_img = Image.fromarray(a_src, mode="L").resize(target_size, Image.Resampling.LANCZOS)
                    a_np = np.asarray(a_img, dtype=np.uint8)
                else:
                    a_np = a_src

            rgba_np = np.empty((target_h, target_w, 4), dtype=np.uint8)
            rgba_np[:, :, :3] = rgb_np
            rgba_np[:, :, 3] = a_np
            final_img = Image.fromarray(rgba_np, mode="RGBA")
        else:
            final_img = Image.fromarray(rgb_np, mode="RGB")

        unique_final_frames.append(final_img)

    out_frames = [unique_final_frames[uid] for uid in payload.frame_to_unique]
    return DecodedGif(
        frames=out_frames,
        durations_ms=list(payload.durations_ms),
        width=target_w,
        height=target_h,
        has_alpha=payload.has_alpha,
    )


def upscale_decoded_gif(
    decoded: DecodedGif,
    upscaler: GpuUpscaler,
    *,
    alpha_mode: AlphaScaleMode = "lanczos",
    custom_emoji: bool = False,
) -> tuple[DecodedGif, int]:
    """Upscale all unique frames of a DecodedGif on GPU and downsample cleanly to Telegram target size.

    Returns ``(upscaled_decoded_gif, unique_frame_count)``.
    """
    prep = prepare_gif_for_upscale(decoded, custom_emoji=custom_emoji)
    payload = run_gpu_upscale_prepared(prep, upscaler, alpha_mode=alpha_mode)
    return finalize_upscaled_gif(payload), len(prep.bled_rgbs)
