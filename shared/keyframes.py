"""Keyframe contact-strip extraction and Telegram pack thumbnail generation."""

from __future__ import annotations

from pathlib import Path
import subprocess
import tempfile

from PIL import Image, ImageDraw

from shared.ffmpeg import find_binary

DEFAULT_BG_RGB = (210, 214, 220)
TELEGRAM_THUMB_SIDE = 100
TELEGRAM_THUMB_MAX_BYTES = 32 * 1024


def _decode_webm_rgba_frames(webm_path: Path, ffmpeg_bin: str | None = None) -> list[Image.Image]:
    """Decode all frames of a short VP9 WebM sticker preserving alpha channel."""
    ffmpeg = ffmpeg_bin or find_binary("ffmpeg")
    if not webm_path.is_file():
        raise FileNotFoundError(f"WebM file not found: {webm_path}")

    with tempfile.TemporaryDirectory(prefix="kf_") as tmp_dir:
        out_pattern = Path(tmp_dir) / "frame_%04d.png"
        cmd = [
            ffmpeg,
            "-v",
            "error",
            "-y",
            "-c:v",
            "libvpx-vp9",
            "-i",
            str(webm_path),
            "-fps_mode",
            "passthrough",
            str(out_pattern),
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", check=False)
        if proc.returncode != 0:
            # Fallback without forcing libvpx-vp9
            fallback = subprocess.run(
                [ffmpeg, "-v", "error", "-y", "-i", str(webm_path), "-fps_mode", "passthrough", str(out_pattern)],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                check=False,
            )
            if fallback.returncode != 0:
                raise RuntimeError(f"ffmpeg frame decode failed for {webm_path}: {(fallback.stderr or proc.stderr).strip()}")

        frame_paths = sorted(Path(tmp_dir).glob("frame_*.png"))
        if not frame_paths:
            raise RuntimeError(f"No video frames decoded from {webm_path}")

        frames: list[Image.Image] = []
        for fp in frame_paths:
            with Image.open(fp) as img:
                frames.append(img.convert("RGBA").copy())
        return frames


def select_evenly_spaced_indices(total_frames: int, num_frames: int) -> list[int]:
    """Pick up to num_frames evenly spaced indices spanning start to near-end."""
    if total_frames <= 0 or num_frames <= 0:
        return []
    if total_frames == 1 or num_frames == 1:
        return [0]
    if total_frames <= num_frames:
        return list(range(total_frames))

    last = total_frames - 1
    indices: list[int] = []
    for i in range(num_frames):
        idx = round(i * last / (num_frames - 1))
        if not indices or idx != indices[-1]:
            indices.append(idx)
    return indices


def compose_keyframe_strip(
    frames: list[Image.Image],
    *,
    tile_size: int = 256,
    bg_color: tuple[int, int, int] = DEFAULT_BG_RGB,
) -> Image.Image:
    """Composite RGBA frames onto neutral gray tiles side-by-side for VLM inspection."""
    if not frames:
        raise ValueError("frames must not be empty")

    pad = 4
    n = len(frames)
    canvas_w = n * tile_size + (n + 1) * pad
    canvas_h = tile_size + 2 * pad
    canvas = Image.new("RGB", (canvas_w, canvas_h), bg_color)
    draw = ImageDraw.Draw(canvas)

    for idx, frame in enumerate(frames):
        tile = Image.new("RGBA", (tile_size, tile_size), (*bg_color, 255))
        resized = frame.copy()
        resized.thumbnail((tile_size, tile_size), Image.Resampling.LANCZOS)
        off_x = (tile_size - resized.width) // 2
        off_y = (tile_size - resized.height) // 2
        tile.alpha_composite(resized, (off_x, off_y))

        x0 = pad + idx * (tile_size + pad)
        y0 = pad
        canvas.paste(tile.convert("RGB"), (x0, y0))
        draw.rectangle([x0, y0, x0 + tile_size - 1, y0 + tile_size - 1], outline=(150, 156, 166), width=1)

    return canvas


def extract_keyframe_strip(
    webm_path: Path,
    output_path: Path,
    *,
    num_frames: int = 4,
    tile_size: int = 256,
    bg_color: tuple[int, int, int] = DEFAULT_BG_RGB,
    ffmpeg_bin: str | None = None,
) -> Path:
    """Decode WebM sticker, select chronological keyframes, and save a neutral-gray contact strip JPEG."""
    frames = _decode_webm_rgba_frames(webm_path, ffmpeg_bin=ffmpeg_bin)
    indices = select_evenly_spaced_indices(len(frames), num_frames)
    picked = [frames[i] for i in indices]
    strip = compose_keyframe_strip(picked, tile_size=tile_size, bg_color=bg_color)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    strip.save(output_path, format="JPEG", quality=88, optimize=True)
    return output_path


def create_static_pack_thumbnail(
    webm_path: Path,
    output_path: Path,
    *,
    frame_ratio: float = 0.25,
    ffmpeg_bin: str | None = None,
) -> Path:
    """Create a Telegram-compliant 100x100 static WebP pack thumbnail (<=32 KiB)."""
    frames = _decode_webm_rgba_frames(webm_path, ffmpeg_bin=ffmpeg_bin)
    idx = min(len(frames) - 1, max(0, int(round((len(frames) - 1) * frame_ratio))))
    frame = frames[idx]

    canvas = Image.new("RGBA", (TELEGRAM_THUMB_SIDE, TELEGRAM_THUMB_SIDE), (0, 0, 0, 0))
    resized = frame.copy()
    resized.thumbnail((TELEGRAM_THUMB_SIDE, TELEGRAM_THUMB_SIDE), Image.Resampling.LANCZOS)
    off_x = (TELEGRAM_THUMB_SIDE - resized.width) // 2
    off_y = (TELEGRAM_THUMB_SIDE - resized.height) // 2
    canvas.alpha_composite(resized, (off_x, off_y))

    output_path.parent.mkdir(parents=True, exist_ok=True)
    for quality in (90, 80, 70, 55, 40):
        canvas.save(output_path, format="WEBP", quality=quality, method=6)
        if output_path.stat().st_size <= TELEGRAM_THUMB_MAX_BYTES:
            return output_path

    raise RuntimeError(f"Generated thumbnail exceeds {TELEGRAM_THUMB_MAX_BYTES} bytes: {output_path}")
