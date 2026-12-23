"""Production GPU motion-compensated temporal anti-flicker pipeline (Strategy E: hybrid_mc).

Eliminates per-frame GIF 256-color palette chroma jitter, Floyd-Steinberg dithering artifacts,
and single-frame neural upscaler shimmer on low-resolution animated stickers while preserving
zero ghosting on fast-moving props via dense RGB optical flow + Symmetric-Consensus and
Forward-Backward flow-consistency occlusion gating.
"""

from __future__ import annotations

from typing import Literal

import numpy as np
from PIL import Image
import torch
import torch.nn.functional as F

from convert.gif_frames import DecodedGif
from convert.upscaler import AlphaScaleMode, GpuUpscaler, alpha_bleed_rgb, upscale_decoded_gif

ANTIFLICKER_MODES: tuple[str, ...] = ("none", "hybrid_mc")
AntiflickerMode = Literal["none", "hybrid_mc"]


def format_upscale_model_tag(upscale: str, antiflicker: str = "none") -> str:
    """Format the canonical catalog ``upscale_model`` tag for model-aware resume & tracking.

    - Returns ``""`` when ``upscale == "none"`` (or empty).
    - Returns ``upscale`` unchanged when ``antiflicker == "none"`` (preserving backward
      compatibility with existing ``"cugan_4x_d3"`` rows).
    - Returns ``f"{upscale}+{antiflicker}"`` (e.g. ``"cugan_2x_d3+hybrid_mc"``) otherwise.
    """
    if antiflicker not in ANTIFLICKER_MODES:
        raise ValueError(f"Unsupported antiflicker mode: {antiflicker!r} (expected one of {ANTIFLICKER_MODES})")
    if not upscale or upscale == "none":
        return ""
    if antiflicker == "none":
        return upscale
    return f"{upscale}+{antiflicker}"


# ---------------------------------------------------------------------------
# PyTorch Color Conversions & Dense RGB Motion-Compensated Temporal Filter
# ---------------------------------------------------------------------------


def _rgb_to_ycbcr(x: torch.Tensor) -> torch.Tensor:
    """Convert (N, 3, H, W) RGB float tensor in [0, 1] to YCbCr in [0, 1]."""
    r, g, b = x[:, 0:1], x[:, 1:2], x[:, 2:3]
    y = 0.299 * r + 0.587 * g + 0.114 * b
    cb = 0.5 - 0.168736 * r - 0.331264 * g + 0.5 * b
    cr = 0.5 + 0.5 * r - 0.418688 * g - 0.081312 * b
    return torch.cat([y, cb, cr], dim=1)


def _ycbcr_to_rgb(ycc: torch.Tensor) -> torch.Tensor:
    """Convert (N, 3, H, W) YCbCr float tensor in [0, 1] back to RGB in [0, 1]."""
    y = ycc[:, 0:1]
    cb = ycc[:, 1:2] - 0.5
    cr = ycc[:, 2:3] - 0.5
    r = y + 1.402 * cr
    g = y - 0.344136 * cb - 0.714136 * cr
    b = y + 1.772 * cb
    return torch.cat([r, g, b], dim=1).clamp(0.0, 1.0)


def _warp_tensor(img: torch.Tensor, flow_xy: torch.Tensor, *, mode: str = "bicubic") -> torch.Tensor:
    """Warp (B, C, H, W) tensor using (B, 2, H, W) pixel displacement flow (dx, dy)."""
    _, _, h, w = img.shape
    yy, xx = torch.meshgrid(
        torch.arange(h, device=img.device, dtype=img.dtype),
        torch.arange(w, device=img.device, dtype=img.dtype),
        indexing="ij",
    )
    gx = 2.0 * (xx.unsqueeze(0) + flow_xy[:, 0]) / max(w - 1, 1) - 1.0
    gy = 2.0 * (yy.unsqueeze(0) + flow_xy[:, 1]) / max(h - 1, 1) - 1.0
    grid = torch.stack([gx, gy], dim=-1)
    return F.grid_sample(img, grid, mode=mode, padding_mode="border", align_corners=True)


def _lk_refine_rgb(
    ref_s: torch.Tensor,
    nbr_s: torch.Tensor,
    flow: torch.Tensor,
    *,
    lk_win: int = 9,
    iters: int = 3,
    eps: float = 2e-3,
) -> torch.Tensor:
    """Multi-channel RGB Lucas-Kanade sub-pixel optical flow refinement."""
    kx = torch.tensor([[[[-0.5, 0.0, 0.5]]]], device=ref_s.device, dtype=ref_s.dtype).repeat(3, 1, 1, 1)
    ky = torch.tensor([[[[-0.5], [0.0], [0.5]]]], device=ref_s.device, dtype=ref_s.dtype).repeat(3, 1, 1, 1)
    ix = F.conv2d(F.pad(ref_s, (1, 1, 0, 0), mode="replicate"), kx, groups=3)
    iy = F.conv2d(F.pad(ref_s, (0, 0, 1, 1), mode="replicate"), ky, groups=3)

    pad = lk_win // 2
    ixx = F.avg_pool2d((ix * ix).mean(dim=1, keepdim=True), lk_win, stride=1, padding=pad)
    iyy = F.avg_pool2d((iy * iy).mean(dim=1, keepdim=True), lk_win, stride=1, padding=pad)
    ixy = F.avg_pool2d((ix * iy).mean(dim=1, keepdim=True), lk_win, stride=1, padding=pad)
    det = (ixx + eps) * (iyy + eps) - ixy * ixy

    out_flow = flow
    for _ in range(iters):
        warped = _warp_tensor(nbr_s, out_flow, mode="bilinear")
        it = warped - ref_s
        ixt = F.avg_pool2d((ix * it).mean(dim=1, keepdim=True), lk_win, stride=1, padding=pad)
        iyt = F.avg_pool2d((iy * it).mean(dim=1, keepdim=True), lk_win, stride=1, padding=pad)
        du = -((iyy + eps) * ixt - ixy * iyt) / det
        dv = -((ixx + eps) * iyt - ixy * ixt) / det
        out_flow = out_flow + torch.cat([du.clamp(-1.0, 1.0), dv.clamp(-1.0, 1.0)], dim=1)
    return out_flow


@torch.inference_mode()
def _estimate_adjacent_flow_rgb(
    ref_rgb: torch.Tensor,
    nbr_rgb: torch.Tensor,
    *,
    search_r: int = 5,
    patch_k: int = 11,
    downsample: int = 1,
    lk_iters: int = 3,
    chunk_size: int = 16,
) -> torch.Tensor:
    """Coarse-to-fine dense RGB block matching + Lucas-Kanade subpixel flow (ref -> nbr)."""
    n, _, h, w = ref_rgb.shape
    flows: list[torch.Tensor] = []

    for start in range(0, n, chunk_size):
        ref_c = ref_rgb[start : start + chunk_size]
        nbr_c = nbr_rgb[start : start + chunk_size]
        b = ref_c.shape[0]

        if downsample > 1 and min(h, w) >= downsample * 8:
            rc = F.avg_pool2d(ref_c, downsample)
            nc = F.avg_pool2d(nbr_c, downsample)
            eff_down = downsample
        else:
            rc, nc = ref_c, nbr_c
            eff_down = 1

        rc_s = F.avg_pool2d(rc, 3, stride=1, padding=1)
        nc_s = F.avg_pool2d(nc, 3, stride=1, padding=1)
        _, _, ch, cw = rc_s.shape
        eff_r = min(search_r, max(1, min(ch, cw) // 4))
        eff_pk = min(patch_k, max(3, (min(ch, cw) // 2) | 1))
        if eff_pk % 2 == 0:
            eff_pk = max(3, eff_pk - 1)
        pad = eff_pk // 2
        nc_pad = F.pad(nc_s, (eff_r, eff_r, eff_r, eff_r), mode="replicate")

        best_cost = torch.full((b, 1, ch, cw), 1e9, device=ref_rgb.device, dtype=ref_rgb.dtype)
        best_dx = torch.zeros((b, 1, ch, cw), device=ref_rgb.device, dtype=ref_rgb.dtype)
        best_dy = torch.zeros((b, 1, ch, cw), device=ref_rgb.device, dtype=ref_rgb.dtype)

        for dy in range(-eff_r, eff_r + 1):
            for dx in range(-eff_r, eff_r + 1):
                shifted = nc_pad[:, :, eff_r + dy : eff_r + dy + ch, eff_r + dx : eff_r + dx + cw]
                diff = (rc_s - shifted).abs().mean(dim=1, keepdim=True)
                sad = F.avg_pool2d(diff, eff_pk, stride=1, padding=pad)
                cost = sad + 0.0004 * float(dx * dx + dy * dy)
                better = cost < best_cost
                best_cost = torch.where(better, cost, best_cost)
                best_dx = torch.where(better, torch.full_like(best_dx, float(dx)), best_dx)
                best_dy = torch.where(better, torch.full_like(best_dy, float(dy)), best_dy)

        flow = torch.cat([best_dx, best_dy], dim=1)
        if eff_down > 1:
            flow = F.interpolate(flow, size=(h, w), mode="bilinear", align_corners=True) * float(eff_down)
        smooth_k = min(5, max(3, (min(h, w) // 2) | 1))
        if smooth_k % 2 == 0:
            smooth_k = max(3, smooth_k - 1)
        flow = F.avg_pool2d(flow, smooth_k, stride=1, padding=smooth_k // 2)

        ref_f = F.avg_pool2d(ref_c, 3, stride=1, padding=1)
        nbr_f = F.avg_pool2d(nbr_c, 3, stride=1, padding=1)
        lk_win = 9 if h <= 256 else 13
        lk_win = min(lk_win, max(3, (min(h, w) // 2) | 1))
        if lk_win % 2 == 0:
            lk_win = max(3, lk_win - 1)
        flow = _lk_refine_rgb(ref_f, nbr_f, flow, lk_win=lk_win, iters=lk_iters)
        flows.append(flow)

    return torch.cat(flows, dim=0)


def _compose_flow(flow_ab: torch.Tensor, flow_bc: torch.Tensor) -> torch.Tensor:
    return flow_ab + _warp_tensor(flow_bc, flow_ab, mode="bilinear")


def _weighted_median(vals: torch.Tensor, weights: torch.Tensor) -> torch.Tensor:
    """Exact vectorized weighted median along dim=0."""
    sorted_vals, sort_idx = torch.sort(vals, dim=0)
    w_exp = weights.expand_as(vals)
    sorted_w = torch.gather(w_exp, 0, sort_idx)
    cum_w = torch.cumsum(sorted_w, dim=0)
    half_w = 0.5 * cum_w[-1:]
    med_idx = (cum_w >= half_w).to(torch.uint8).argmax(dim=0, keepdim=True)
    return torch.gather(sorted_vals, 0, med_idx).squeeze(0)


def _rgb_arrays_to_tensor(rgb_arrays: list[np.ndarray], device: torch.device) -> torch.Tensor:
    arr = np.stack([a.astype(np.float32) / 255.0 for a in rgb_arrays], axis=0)
    return torch.from_numpy(arr).permute(0, 3, 1, 2).to(device)


def _tensor_to_rgb_arrays(t: torch.Tensor) -> list[np.ndarray]:
    arr = t.clamp(0.0, 1.0).mul(255.0).round().byte().permute(0, 2, 3, 1).cpu().numpy()
    return [arr[i] for i in range(arr.shape[0])]


@torch.inference_mode()
def motion_compensated_antiflicker_rgb(
    rgb_arrays: list[np.ndarray],
    *,
    device: torch.device,
    radius: int = 2,
    supersample_warp: int = 1,
    sigma_struct_y: float = 0.085,
    sigma_pix_y: float = 0.120,
    sigma_struct_rgb: float = 0.145,
    sigma_fb: float = 1.6,
    sigma_time: float = 2.2,
    chroma_median_mix: float = 0.85,
    chroma_strength: float = 0.96,
    luma_strength: float = 0.78,
    edge_luma_protect: float = 0.40,
    center_weight_chroma: float = 0.65,
    center_weight_luma: float = 0.85,
    pair_consensus_gain: float = 1.30,
) -> list[np.ndarray]:
    """Run GPU dense RGB motion-compensated YCbCr temporal anti-flicker on a list of uint8 RGB arrays.

    Frees all intermediate GPU tensors before returning so VRAM does not grow across large batches.
    """
    n_frames = len(rgb_arrays)
    if n_frames <= 2:
        return [a.copy() for a in rgb_arrays]

    eff_radius = min(radius, max(1, (n_frames - 1) // 2))
    rgb_orig: torch.Tensor | None = None
    rgb: torch.Tensor | None = None
    flows_by_k: dict[int, torch.Tensor] | None = None
    warped_rgb_by_k: dict[int, torch.Tensor] | None = None
    warped_y_by_k: dict[int, torch.Tensor] | None = None
    warped_cbcr_by_k: dict[int, torch.Tensor] | None = None
    w_fb_by_k: dict[int, torch.Tensor] | None = None

    try:
        rgb_orig = _rgb_arrays_to_tensor(rgb_arrays, device)
        _, _, orig_h, orig_w = rgb_orig.shape

        if supersample_warp > 1:
            rgb = F.interpolate(
                rgb_orig,
                size=(orig_h * supersample_warp, orig_w * supersample_warp),
                mode="bicubic",
                align_corners=False,
            ).clamp(0.0, 1.0)
        else:
            rgb = rgb_orig

        _, _, h, w = rgb.shape
        downsample = 2 if max(h, w) >= 384 else 1
        search_r = 5 if downsample == 1 else 6
        patch_k = 11 if downsample == 1 else 13
        lk_win = 9 if h <= 256 else 13
        lk_win = min(lk_win, max(3, (min(h, w) // 2) | 1))
        if lk_win % 2 == 0:
            lk_win = max(3, lk_win - 1)

        # Step 1: Adjacent forward (t -> t+1) and backward (t -> t-1) RGB flows (cyclic for looping stickers)
        rgb_fwd1 = torch.roll(rgb, shifts=-1, dims=0)
        rgb_bwd1 = torch.roll(rgb, shifts=+1, dims=0)
        flow_fwd1 = _estimate_adjacent_flow_rgb(
            rgb, rgb_fwd1, search_r=search_r, patch_k=patch_k, downsample=downsample, lk_iters=3
        )
        flow_bwd1 = _estimate_adjacent_flow_rgb(
            rgb, rgb_bwd1, search_r=search_r, patch_k=patch_k, downsample=downsample, lk_iters=3
        )

        rgb_smooth = F.avg_pool2d(rgb, 3, stride=1, padding=1)

        # Step 2: Compose + LK-refine multi-step flows up to +/-eff_radius
        flows_by_k = {+1: flow_fwd1, -1: flow_bwd1}
        for k in range(2, eff_radius + 1):
            prev_f = flows_by_k[k - 1]
            step_f = torch.roll(flow_fwd1, shifts=-(k - 1), dims=0)
            comp_f = _compose_flow(prev_f, step_f)
            nbr_s = torch.roll(rgb_smooth, shifts=-k, dims=0)
            flows_by_k[k] = _lk_refine_rgb(rgb_smooth, nbr_s, comp_f, lk_win=lk_win, iters=2)

            prev_b = flows_by_k[-(k - 1)]
            step_b = torch.roll(flow_bwd1, shifts=+(k - 1), dims=0)
            comp_b = _compose_flow(prev_b, step_b)
            nbr_sb = torch.roll(rgb_smooth, shifts=+k, dims=0)
            flows_by_k[-k] = _lk_refine_rgb(rgb_smooth, nbr_sb, comp_b, lk_win=lk_win, iters=2)

        # Step 3: Warp neighbors and evaluate forward-backward consistency
        ycc_center = _rgb_to_ycbcr(rgb)
        y_center = ycc_center[:, 0:1]
        cbcr_center = ycc_center[:, 1:3]

        kx = torch.tensor([[[[-0.5, 0.0, 0.5]]]], device=device, dtype=rgb.dtype)
        ky = torch.tensor([[[[-0.5], [0.0], [0.5]]]], device=device, dtype=rgb.dtype)
        gx = F.conv2d(F.pad(y_center, (1, 1, 0, 0), mode="replicate"), kx)
        gy = F.conv2d(F.pad(y_center, (0, 0, 1, 1), mode="replicate"), ky)
        grad_mag = torch.sqrt(gx * gx + gy * gy + 1e-8)
        edge_factor = (grad_mag / 0.22).clamp(0.0, 1.0)

        patch_y_k = 5 if h <= 256 else 7
        patch_rgb_k = 9 if h <= 256 else 15
        fb_scale = float(h) / 200.0
        sigma_fb_px = sigma_fb * fb_scale

        warped_rgb_by_k = {}
        warped_y_by_k = {}
        warped_cbcr_by_k = {}
        w_fb_by_k = {}

        ks = [k for k in range(-eff_radius, eff_radius + 1) if k != 0]
        for k in ks:
            nbr_rgb = torch.roll(rgb, shifts=-k, dims=0)
            f_fwd = flows_by_k[k]
            f_rev_at_nbr = torch.roll(flows_by_k[-k], shifts=-k, dims=0)
            fb_vec = f_fwd + _warp_tensor(f_rev_at_nbr, f_fwd, mode="bilinear")
            fb_err = torch.sqrt((fb_vec[:, 0:1] ** 2) + (fb_vec[:, 1:2] ** 2) + 1e-8)

            w_rgb = _warp_tensor(nbr_rgb, f_fwd, mode="bicubic").clamp(0.0, 1.0)
            w_ycc = _rgb_to_ycbcr(w_rgb)
            warped_rgb_by_k[k] = w_rgb
            warped_y_by_k[k] = w_ycc[:, 0:1]
            warped_cbcr_by_k[k] = w_ycc[:, 1:3]
            w_fb_by_k[k] = torch.exp(-0.5 * (fb_err / sigma_fb_px) ** 2)

        # Promptly release flow tensors before stacking multi-frame candidates
        flows_by_k = None
        del flow_fwd1, flow_bwd1, rgb_fwd1, rgb_bwd1, rgb_smooth

        y_stack: list[torch.Tensor] = [y_center]
        cbcr_stack: list[torch.Tensor] = [cbcr_center]
        w_chroma_stack: list[torch.Tensor] = [torch.full_like(y_center, center_weight_chroma)]
        w_luma_stack: list[torch.Tensor] = [torch.full_like(y_center, center_weight_luma)]

        for k in ks:
            wy = warped_y_by_k[k]
            wcbcr = warped_cbcr_by_k[k]
            wrgb = warped_rgb_by_k[k]
            wy_opp = warped_y_by_k[-k]
            wrgb_opp = warped_rgb_by_k[-k]

            diff_y_c = (y_center - wy).abs()
            diff_y_pair = (wy - wy_opp).abs()
            eff_diff_y = torch.minimum(diff_y_c, pair_consensus_gain * diff_y_pair)

            err_patch_y_c = F.avg_pool2d(diff_y_c, patch_y_k, stride=1, padding=patch_y_k // 2)
            err_patch_y_pair = F.avg_pool2d(diff_y_pair, patch_y_k, stride=1, padding=patch_y_k // 2)
            eff_patch_y = torch.minimum(err_patch_y_c, pair_consensus_gain * err_patch_y_pair)

            diff_rgb_c = (rgb - wrgb).abs().mean(dim=1, keepdim=True)
            diff_rgb_pair = (wrgb - wrgb_opp).abs().mean(dim=1, keepdim=True)
            err_patch_rgb_c = F.avg_pool2d(diff_rgb_c, patch_rgb_k, stride=1, padding=patch_rgb_k // 2)
            err_patch_rgb_pair = F.avg_pool2d(diff_rgb_pair, patch_rgb_k, stride=1, padding=patch_rgb_k // 2)
            eff_patch_rgb = torch.minimum(err_patch_rgb_c, pair_consensus_gain * err_patch_rgb_pair)

            w_fb = w_fb_by_k[k] * (0.4 + 0.6 * w_fb_by_k[-k])
            w_time = float(np.exp(-0.5 * (abs(k) / sigma_time) ** 2))
            w_struct_y = torch.exp(-0.5 * (eff_patch_y / sigma_struct_y) ** 2)
            w_struct_rgb = torch.exp(-0.5 * (eff_patch_rgb / sigma_struct_rgb) ** 2)
            w_pix_y = torch.exp(-0.5 * (eff_diff_y / sigma_pix_y) ** 2)

            w_c = w_time * w_fb * w_struct_y * w_struct_rgb
            w_y = w_c * w_pix_y

            y_stack.append(wy)
            cbcr_stack.append(wcbcr)
            w_chroma_stack.append(w_c)
            w_luma_stack.append(w_y)

        warped_rgb_by_k = None
        warped_y_by_k = None
        warped_cbcr_by_k = None
        w_fb_by_k = None

        y_all = torch.stack(y_stack, dim=0)
        cbcr_all = torch.stack(cbcr_stack, dim=0)
        wc_all = torch.stack(w_chroma_stack, dim=0)
        wy_all = torch.stack(w_luma_stack, dim=0)
        del y_stack, cbcr_stack, w_chroma_stack, w_luma_stack

        # Step 4: Chroma fusion (weighted temporal median + Huber-trimmed mean)
        cbcr_med = _weighted_median(cbcr_all, wc_all)
        cbcr_huber = torch.exp(
            -0.5 * ((cbcr_all - cbcr_med.unsqueeze(0)).abs().mean(dim=2, keepdim=True) / 0.04) ** 2
        )
        wc_trim = wc_all * cbcr_huber
        wc_trim[0] = torch.maximum(wc_trim[0], torch.full_like(wc_trim[0], 0.05))
        cbcr_mean = (cbcr_all * wc_trim).sum(dim=0) / wc_trim.sum(dim=0).clamp_min(1e-6)
        cbcr_fused = chroma_median_mix * cbcr_med + (1.0 - chroma_median_mix) * cbcr_mean
        cbcr_out = (1.0 - chroma_strength) * cbcr_center + chroma_strength * cbcr_fused

        # Step 5: Luma fusion (Huber-trimmed temporal mean anchored on weighted median)
        y_med = _weighted_median(y_all, wy_all)
        huber_gate = torch.exp(-0.5 * ((y_all - y_med.unsqueeze(0)) / 0.045) ** 2)
        wy_robust = wy_all * huber_gate
        nbr_sum = wy_all[1:].sum(dim=0)
        occ_fallback = torch.exp(-nbr_sum * 3.0) * 0.6
        wy_robust[0] = torch.maximum(wy_robust[0], occ_fallback)
        y_fused = (y_all * wy_robust).sum(dim=0) / wy_robust.sum(dim=0).clamp_min(1e-6)

        eff_luma_alpha = luma_strength * (1.0 - edge_luma_protect * edge_factor)
        y_out = (1.0 - eff_luma_alpha) * y_center + eff_luma_alpha * y_fused

        rgb_out = _ycbcr_to_rgb(torch.cat([y_out, cbcr_out], dim=1))
        if supersample_warp > 1:
            rgb_out = F.interpolate(rgb_out, size=(orig_h, orig_w), mode="area").clamp(0.0, 1.0)

        return _tensor_to_rgb_arrays(rgb_out)
    finally:
        del rgb_orig, rgb, flows_by_k, warped_rgb_by_k, warped_y_by_k, warped_cbcr_by_k, w_fb_by_k
        if device.type == "cuda":
            torch.cuda.empty_cache()


def _extract_rgb_and_alpha(
    frames: list[Image.Image],
    *,
    has_alpha: bool,
) -> tuple[list[np.ndarray], list[Image.Image] | None]:
    """Extract RGB arrays (Voronoi alpha-bled when transparent) and optional untouched alpha planes."""
    rgbs: list[np.ndarray] = []
    alphas: list[Image.Image] | None = [] if has_alpha else None
    for fr in frames:
        if has_alpha:
            rgba = fr if fr.mode == "RGBA" else fr.convert("RGBA")
            arr = np.asarray(rgba, dtype=np.uint8)
            rgbs.append(alpha_bleed_rgb(arr))
            assert alphas is not None
            alphas.append(Image.fromarray(arr[:, :, 3], mode="L"))
        else:
            rgb = fr if fr.mode == "RGB" else fr.convert("RGB")
            rgbs.append(np.asarray(rgb, dtype=np.uint8))
    return rgbs, alphas


def _recombine_frames(
    rgb_arrays: list[np.ndarray],
    alphas: list[Image.Image] | None,
) -> list[Image.Image]:
    """Rebuild RGBA PIL frames from filtered uint8 RGB arrays and optional alpha channels."""
    out: list[Image.Image] = []
    for i, rgb_arr in enumerate(rgb_arrays):
        rgb_img = Image.fromarray(rgb_arr, mode="RGB")
        if alphas is not None:
            out.append(Image.merge("RGBA", (*rgb_img.split(), alphas[i])))
        else:
            out.append(rgb_img.convert("RGBA"))
    return out


def _compute_aspect_size(width: int, height: int, target_size: int) -> tuple[int, int]:
    """Compute aspect-preserving dimensions with longest side == target_size and even sides."""
    if width >= height:
        out_w = target_size
        out_h = max(2, int(round(height * target_size / width)))
        if out_h % 2 == 1:
            out_h = min(target_size, out_h + 1)
    else:
        out_h = target_size
        out_w = max(2, int(round(width * target_size / height)))
        if out_w % 2 == 1:
            out_w = min(target_size, out_w + 1)
    return out_w, out_h


def apply_hybrid_mc_upscale(
    decoded: DecodedGif,
    upscaler: GpuUpscaler,
    *,
    target_size: int = 512,
    alpha_mode: AlphaScaleMode = "lanczos",
) -> DecodedGif:
    """Apply the verified Strategy E 2-stage Hybrid MC anti-flicker + GPU upscale pipeline.

    Pipeline stages:
      1. Stage 1 (Pre-MC, 7-frame +/-3 on 2x supersampled warp grid): Eliminates GIF local-palette
         chroma jumps and Floyd-Steinberg dithering BEFORE neural upscaling.
      2. Stage 2 (GPU Neural Upscale + aspect-preserving Lanczos resize to ``target_size``):
         Reconstructs clean anime lineart (preserving Voronoi alpha bleed & alpha scaling when
         ``decoded.has_alpha`` is True).
      3. Stage 3 (Post-MC, 5-frame +/-2 at ``target_size``): Removes residual single-frame neural
         shimmer without ghosting fast-moving props.
    """
    raw_dev = getattr(upscaler, "device", None)
    device = raw_dev if isinstance(raw_dev, torch.device) else torch.device("cuda" if torch.cuda.is_available() else "cpu")

    # Stage 1: Pre-upscale 7-frame (+/-3) supersampled MC chroma lock + de-dithering
    pre_rgbs, pre_alphas = _extract_rgb_and_alpha(decoded.frames, has_alpha=decoded.has_alpha)
    filtered_pre_rgbs = motion_compensated_antiflicker_rgb(
        pre_rgbs,
        device=device,
        radius=3,
        supersample_warp=2,
        sigma_struct_y=0.090,
        sigma_pix_y=0.125,
        sigma_struct_rgb=0.150,
        sigma_fb=1.6,
        sigma_time=2.6,
        chroma_median_mix=0.88,
        chroma_strength=0.98,
        luma_strength=0.80,
        edge_luma_protect=0.55,
        center_weight_chroma=0.52,
        center_weight_luma=0.76,
    )
    pre_frames = _recombine_frames(filtered_pre_rgbs, pre_alphas)
    pre_decoded = DecodedGif(
        frames=pre_frames,
        durations_ms=list(decoded.durations_ms),
        width=decoded.width,
        height=decoded.height,
        has_alpha=decoded.has_alpha,
    )

    # Stage 2: Neural GPU upscale + clean downsample to target_size
    custom_emoji = target_size == 100
    up_decoded, _ = upscale_decoded_gif(
        pre_decoded,
        upscaler,
        alpha_mode=alpha_mode,
        custom_emoji=custom_emoji,
    )

    # Handle non-standard target_size (anything other than 512 or 100) cleanly
    if target_size not in (512, 100):
        out_w, out_h = _compute_aspect_size(decoded.width, decoded.height, target_size)
        if (up_decoded.width, up_decoded.height) != (out_w, out_h):
            resized = [fr.resize((out_w, out_h), Image.Resampling.LANCZOS) for fr in up_decoded.frames]
            up_decoded = DecodedGif(
                frames=resized,
                durations_ms=list(decoded.durations_ms),
                width=out_w,
                height=out_h,
                has_alpha=decoded.has_alpha,
            )

    # Stage 3: Post-upscale 5-frame (+/-2) MC temporal polish at target_size
    post_rgbs, post_alphas = _extract_rgb_and_alpha(up_decoded.frames, has_alpha=decoded.has_alpha)
    filtered_post_rgbs = motion_compensated_antiflicker_rgb(
        post_rgbs,
        device=device,
        radius=2,
        supersample_warp=1,
        sigma_struct_y=0.080,
        sigma_pix_y=0.115,
        sigma_struct_rgb=0.135,
        sigma_fb=1.6,
        sigma_time=2.0,
        chroma_median_mix=0.85,
        chroma_strength=0.95,
        luma_strength=0.74,
        edge_luma_protect=0.40,
        center_weight_chroma=0.60,
        center_weight_luma=0.80,
    )
    final_frames = _recombine_frames(filtered_post_rgbs, post_alphas)

    return DecodedGif(
        frames=final_frames,
        durations_ms=list(decoded.durations_ms),
        width=up_decoded.width,
        height=up_decoded.height,
        has_alpha=decoded.has_alpha,
    )
