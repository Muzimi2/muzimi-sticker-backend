"""GIF decoding, alpha detection, timeline normalization, and high-quality resizing."""

from __future__ import annotations

from dataclasses import dataclass
import math
from pathlib import Path
from typing import Callable

from PIL import Image

from shared.ffmpeg import TELEGRAM_EMOJI_SIDE, TELEGRAM_MAX_DURATION, TELEGRAM_STICKER_SIDE

DEFAULT_FRAME_DURATION_MS = 40
# Target duration when accelerating >3.0s clips so container rounding stays safely under 3.000s
ACCELERATED_TARGET_DURATION_S = 2.96
MAX_RESAMPLED_DURATION_S = 2.99


@dataclass(frozen=True)
class DecodedGif:
    """Full-canvas RGBA frames and timing metadata extracted from a GIF."""

    frames: list[Image.Image]
    durations_ms: list[int]
    width: int
    height: int
    has_alpha: bool

    @property
    def total_duration_s(self) -> float:
        return sum(self.durations_ms) / 1000.0


@dataclass(frozen=True)
class PreparedSequence:
    """CFR-resampled, target-sized frame bytes ready to pipe into FFmpeg."""

    raw_bytes: bytes
    width: int
    height: int
    fps: int
    n_frames: int
    duration_s: float
    has_alpha: bool
    input_pix_fmt: str  # "rgba" or "rgb24"
    accelerated: bool
    source_duration_s: float


def compute_target_size(width: int, height: int, *, custom_emoji: bool = False) -> tuple[int, int]:
    """Compute Telegram-compliant output dimensions (one side exactly 512, other <=512, even)."""
    if width <= 0 or height <= 0:
        raise ValueError(f"Invalid source dimensions: {width}x{height}")
    if custom_emoji:
        return TELEGRAM_EMOJI_SIDE, TELEGRAM_EMOJI_SIDE

    if width >= height:
        out_w = TELEGRAM_STICKER_SIDE
        out_h = max(2, int(round(height * TELEGRAM_STICKER_SIDE / width)))
        if out_h % 2 == 1:
            out_h = min(TELEGRAM_STICKER_SIDE, out_h + 1)
    else:
        out_h = TELEGRAM_STICKER_SIDE
        out_w = max(2, int(round(width * TELEGRAM_STICKER_SIDE / height)))
        if out_w % 2 == 1:
            out_w = min(TELEGRAM_STICKER_SIDE, out_w + 1)
    return out_w, out_h


def decode_gif(gif_path: Path) -> DecodedGif:
    """Decode all GIF frames as full RGBA images with true transparency detection."""
    frames: list[Image.Image] = []
    durations_ms: list[int] = []
    has_alpha = False

    with Image.open(gif_path) as im:
        width, height = im.size
        n_frames = max(1, int(getattr(im, "n_frames", 1)))
        for idx in range(n_frames):
            im.seek(idx)
            raw_dur = im.info.get("duration", DEFAULT_FRAME_DURATION_MS)
            try:
                dur = int(round(float(raw_dur)))
            except (TypeError, ValueError):
                dur = DEFAULT_FRAME_DURATION_MS
            # Standard browser/GIF fallback: 0ms or invalid tiny delays default to 100ms (or 40ms if animated)
            if dur <= 0:
                dur = DEFAULT_FRAME_DURATION_MS if n_frames > 1 else 1000
            rgba = im.convert("RGBA")
            if not has_alpha:
                alpha_min, _alpha_max = rgba.getextrema()[3]
                if alpha_min < 255:
                    has_alpha = True
            frames.append(rgba)
            durations_ms.append(dur)

    return DecodedGif(
        frames=frames,
        durations_ms=durations_ms,
        width=width,
        height=height,
        has_alpha=has_alpha,
    )


def choose_native_cfr_fps(durations_ms: list[int], *, accelerated: bool, max_fps: int = 30) -> int:
    """Pick the cleanest constant frame rate <= max_fps for a GIF timeline."""
    if not durations_ms or len(durations_ms) <= 1:
        return 10

    if not accelerated:
        unique_durs = set(durations_ms)
        if len(unique_durs) == 1:
            dur = next(iter(unique_durs))
            if dur > 0 and 1000 % dur == 0:
                exact_fps = 1000 // dur
                if 1 <= exact_fps <= max_fps:
                    return exact_fps
        # Check if all frame durations are integer multiples of 40ms (25fps grid)
        if all(d % 40 == 0 for d in unique_durs) and 25 <= max_fps:
            return 25
        # Check if all frame durations are integer multiples of 50ms (20fps grid)
        if all(d % 50 == 0 for d in unique_durs) and 20 <= max_fps:
            return 20

    return max_fps


def resample_frame_indices(
    durations_ms: list[int],
    target_fps: int,
    *,
    max_duration_s: float = TELEGRAM_MAX_DURATION,
    accelerated_target_s: float = ACCELERATED_TARGET_DURATION_S,
) -> tuple[list[int], float, bool]:
    """Map variable-duration GIF frames onto a strict CFR grid (duration <= max_duration_s).

    If the source duration exceeds ``max_duration_s`` (e.g. 3.84s Christmas stickers),
    all frame durations are uniformly scaled down to ``accelerated_target_s`` (2.96s)
    so the full motion plays cleanly at a slight speedup.
    """
    n_src = len(durations_ms)
    if n_src == 0:
        raise ValueError("Cannot resample empty frame list")

    source_duration_s = sum(durations_ms) / 1000.0
    if n_src == 1:
        # Static single-frame image -> short valid 1.0s video sticker
        out_frames = max(1, target_fps)
        return [0] * out_frames, out_frames / target_fps, False

    accelerated = source_duration_s > max_duration_s
    if accelerated:
        target_dur_s = min(accelerated_target_s, max_duration_s)
        scale = target_dur_s / source_duration_s
    else:
        target_dur_s = source_duration_s
        scale = 1.0

    # Fast exact path: unaccelerated uniform-duration clip matching target_fps exactly
    if not accelerated and len(set(durations_ms)) == 1:
        dur = durations_ms[0]
        if dur > 0 and abs((1000.0 / dur) - target_fps) < 1e-6:
            max_frames = int(math.floor(max_duration_s * target_fps + 1e-9))
            n_out = min(n_src, max_frames)
            return list(range(n_out)), n_out / target_fps, False

    scaled_durs_s = [d * scale / 1000.0 for d in durations_ms]
    cum_ends: list[float] = []
    acc = 0.0
    for d_s in scaled_durs_s:
        acc += d_s
        cum_ends.append(acc)
    total_s = cum_ends[-1]

    max_allowed_frames = int(math.floor(min(max_duration_s, MAX_RESAMPLED_DURATION_S if accelerated else max_duration_s) * target_fps + 1e-9))
    n_out = max(2, min(int(round(total_s * target_fps)), max_allowed_frames))
    # Guarantee exact container duration <= 3.000s
    while n_out / target_fps > max_duration_s + 1e-9:
        n_out -= 1

    indices: list[int] = []
    src_idx = 0
    for k in range(n_out):
        t = (k + 0.5) * (total_s / n_out)
        while src_idx < n_src - 1 and cum_ends[src_idx] < t:
            src_idx += 1
        indices.append(src_idx)

    return indices, n_out / target_fps, accelerated


def resize_frame(
    frame: Image.Image,
    target_size: tuple[int, int],
    *,
    has_alpha: bool,
    frame_transform: Callable[[Image.Image], Image.Image] | None = None,
) -> bytes:
    """Transform (optional future upscaler) and resize a single frame cleanly without halo artifacts."""
    img = frame_transform(frame) if frame_transform is not None else frame

    if img.size != target_size:
        # Pillow's RGBA Lanczos resizes in premultiplied alpha space, preventing black/white edge halos
        img = img.resize(target_size, Image.Resampling.LANCZOS)

    if has_alpha:
        if img.mode != "RGBA":
            img = img.convert("RGBA")
        return img.tobytes()

    if img.mode != "RGB":
        img = img.convert("RGB")
    return img.tobytes()


def prepare_sequence(
    decoded: DecodedGif,
    target_fps: int | None = None,
    *,
    custom_emoji: bool = False,
    frame_transform: Callable[[Image.Image], Image.Image] | None = None,
) -> PreparedSequence:
    """Prepare CFR-resampled, resized raw frame bytes (with per-source-frame resize caching)."""
    source_dur_s = decoded.total_duration_s
    accelerated = source_dur_s > TELEGRAM_MAX_DURATION
    fps = target_fps if target_fps is not None else choose_native_cfr_fps(
        decoded.durations_ms, accelerated=accelerated, max_fps=30
    )
    fps = max(1, min(30, fps))

    indices, out_dur_s, accelerated = resample_frame_indices(
        decoded.durations_ms,
        fps,
        max_duration_s=TELEGRAM_MAX_DURATION,
        accelerated_target_s=ACCELERATED_TARGET_DURATION_S,
    )
    out_w, out_h = compute_target_size(decoded.width, decoded.height, custom_emoji=custom_emoji)

    # Cache resized bytes per unique source frame index so duplicated timeline samples do zero extra work
    frame_cache: dict[int, bytes] = {}
    chunks: list[bytes] = []
    for idx in indices:
        cached = frame_cache.get(idx)
        if cached is None:
            cached = resize_frame(
                decoded.frames[idx],
                (out_w, out_h),
                has_alpha=decoded.has_alpha,
                frame_transform=frame_transform,
            )
            frame_cache[idx] = cached
        chunks.append(cached)

    return PreparedSequence(
        raw_bytes=b"".join(chunks),
        width=out_w,
        height=out_h,
        fps=fps,
        n_frames=len(indices),
        duration_s=out_dur_s,
        has_alpha=decoded.has_alpha,
        input_pix_fmt="rgba" if decoded.has_alpha else "rgb24",
        accelerated=accelerated,
        source_duration_s=source_dur_s,
    )
