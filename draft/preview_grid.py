"""Distortion-free full-pack static & animated preview grid generators for Telegram channel posts."""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import math
import os
from pathlib import Path
import subprocess
from typing import Sequence

import numpy as np
from PIL import Image, ImageDraw, ImageFont

from shared.ffmpeg import find_binary
from shared.keyframes import _decode_webm_rgba_frames, select_evenly_spaced_indices

DEFAULT_BG_RGB = (245, 247, 251)
DEFAULT_CARD_RGB = (255, 255, 255)
DEFAULT_BORDER_RGB = (224, 230, 240)
DEFAULT_TEXT_RGB = (30, 41, 59)
DEFAULT_SUBTEXT_RGB = (100, 116, 139)
DEFAULT_PREVIEW_MAX_TILES = 20

_WINDOWS_CJK_FONT_CANDIDATES = (
    Path("C:/Windows/Fonts/msyhbd.ttc"),
    Path("C:/Windows/Fonts/msyh.ttc"),
    Path("C:/Windows/Fonts/simhei.ttf"),
    Path("C:/Windows/Fonts/segoeui.ttf"),
)


def _load_font(size: int) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    for font_path in _WINDOWS_CJK_FONT_CANDIDATES:
        if font_path.is_file():
            try:
                return ImageFont.truetype(str(font_path), size=size)
            except Exception:
                continue
    return ImageFont.load_default()


def pick_representative_webms(
    webm_paths: Sequence[Path],
    max_tiles: int | None = DEFAULT_PREVIEW_MAX_TILES,
) -> list[Path]:
    """Return existing `.webm` files, evenly sampled down to `max_tiles` (default 20)."""
    existing = [p for p in webm_paths if p.is_file()]
    if max_tiles is None or len(existing) <= max_tiles:
        return existing
    indices = select_evenly_spaced_indices(len(existing), max_tiles)
    return [existing[i] for i in indices]


def pick_version_balanced_webms(
    versioned_webms: Sequence[tuple[str, Path]],
    max_tiles: int | None = DEFAULT_PREVIEW_MAX_TILES,
    *,
    check_exists: bool = True,
    item_keys: Sequence[str] | None = None,
    pinned_item_keys: Sequence[str] | None = None,
    excluded_item_keys: Sequence[str] | None = None,
) -> list[Path]:
    """Select up to `max_tiles` stickers (default 20) stratified across every included version.

    - Supports optional `pinned_item_keys` (placed first in requested order) and `excluded_item_keys`
      (removed from selection). Matches against `item_keys` when supplied, falling back to `path.stem`
      or `str(path)` if `item_keys` is omitted.
    - If total items <= max_tiles, returns all items preserving pinned-first then input version order.
    - If total items > max_tiles, allocates remaining slots proportionally (Largest-Remainder with
      min 1 per version) so every included version/theme is showcased, sampling evenly within each version.
    """
    if item_keys is not None and len(item_keys) != len(versioned_webms):
        raise ValueError(f"item_keys length ({len(item_keys)}) must match versioned_webms ({len(versioned_webms)})")

    excluded_set = {str(k).strip() for k in (excluded_item_keys or []) if str(k).strip()}
    pinned_order = [str(k).strip() for k in (pinned_item_keys or []) if str(k).strip()]
    pinned_set = set(pinned_order)

    def _matches(key: str, path: Path, target_set: set[str]) -> bool:
        return key in target_set or path.stem in target_set or str(path) in target_set

    entries: list[tuple[str, str, Path]] = []
    for idx, (ver, p) in enumerate(versioned_webms):
        if check_exists and not p.is_file():
            continue
        k = str(item_keys[idx]).strip() if item_keys is not None else p.stem
        if excluded_set and _matches(k, p, excluded_set):
            continue
        entries.append((k, str(ver or "").strip(), p))

    if not entries:
        return []

    pinned_paths: list[Path] = []
    pinned_indices: set[int] = set()
    if pinned_set:
        for pin_k in pinned_order:
            for idx, (k, _ver, p) in enumerate(entries):
                if idx in pinned_indices:
                    continue
                if k == pin_k or p.stem == pin_k or str(p) == pin_k:
                    pinned_paths.append(p)
                    pinned_indices.add(idx)
                    break

    if max_tiles is not None and len(pinned_paths) >= max_tiles:
        return pinned_paths[:max_tiles]

    remaining_entries = [(ver, p) for idx, (_k, ver, p) in enumerate(entries) if idx not in pinned_indices]
    rem_budget = None if max_tiles is None else max(0, max_tiles - len(pinned_paths))
    if not remaining_entries or rem_budget == 0:
        return pinned_paths
    if rem_budget is None or len(remaining_entries) <= rem_budget:
        return pinned_paths + [p for _, p in remaining_entries]

    # Preserve first-seen version order
    buckets: dict[str, list[Path]] = {}
    for ver, p in remaining_entries:
        buckets.setdefault(ver, []).append(p)

    versions = list(buckets.keys())
    if len(versions) == 1:
        paths = buckets[versions[0]]
        return pinned_paths + [paths[i] for i in select_evenly_spaced_indices(len(paths), rem_budget)]

    n_vers = len(versions)

    # Edge case: more versions than remaining budget -> 1 from each of first rem_budget versions
    if n_vers >= rem_budget:
        return pinned_paths + [buckets[v][0] for v in versions[:rem_budget]]

    # Reserve at least 1 slot per version, then distribute remaining slots proportionally by capacity
    alloc: dict[str, int] = {v: 1 for v in versions}
    remaining = rem_budget - n_vers
    capacities = {v: len(buckets[v]) - 1 for v in versions}
    total_cap = sum(capacities.values())

    if remaining > 0 and total_cap > 0:
        exact = {v: remaining * (capacities[v] / total_cap) for v in versions}
        floors = {v: min(capacities[v], int(math.floor(exact[v]))) for v in versions}
        for v in versions:
            alloc[v] += floors[v]
        leftover = rem_budget - sum(alloc.values())
        # Largest remainder tie-broken by bucket size descending
        order = sorted(
            versions,
            key=lambda v: (exact[v] - floors[v], capacities[v]),
            reverse=True,
        )
        for v in order:
            if leftover <= 0:
                break
            if alloc[v] < len(buckets[v]):
                alloc[v] += 1
                leftover -= 1

    picked: list[Path] = list(pinned_paths)
    for v in versions:
        paths = buckets[v]
        k = alloc[v]
        for idx in select_evenly_spaced_indices(len(paths), k):
            picked.append(paths[idx])
    return picked


def compute_adaptive_grid_layout(
    tile_count: int,
    *,
    animated: bool = False,
    max_cols: int | None = None,
    cell_size: int | None = None,
) -> tuple[int, int, int, int]:
    """Return (cols, rows, cell_size, padding) tuned for readable full-pack grids (1..50 stickers)."""
    if tile_count <= 0:
        raise ValueError("tile_count must be >= 1")

    if tile_count <= 2:
        auto_cols = tile_count
        auto_cell = 280 if animated else 340
    elif tile_count <= 4:
        auto_cols = 2
        auto_cell = 260 if animated else 320
    elif tile_count <= 9:
        auto_cols = 3
        auto_cell = 220 if animated else 280
    elif tile_count <= 16:
        auto_cols = 4
        auto_cell = 190 if animated else 250
    elif tile_count <= 25:
        auto_cols = 5
        auto_cell = 172 if animated else 230
    elif tile_count <= 36:
        auto_cols = 6
        auto_cell = 156 if animated else 210
    else:
        auto_cols = 7
        auto_cell = 144 if animated else 196

    cols = min(max_cols, tile_count) if max_cols else auto_cols
    rows = math.ceil(tile_count / cols)
    final_cell = cell_size if cell_size else auto_cell
    padding = 14 if final_cell <= 180 else 20
    return cols, rows, final_cell, padding


def _build_base_canvas(
    *,
    tile_count: int,
    cols: int,
    rows: int,
    cell_size: int,
    padding: int,
    channel_handle: str,
    artist_name: str = "",
) -> tuple[Image.Image, list[tuple[int, int]]]:
    """Draw clean borderless-top grid canvas with ONLY a minimal bottom-left `Telegram @xx  Author: xxxx` line."""
    footer_h = 34
    canvas_w = cols * cell_size + (cols + 1) * padding
    canvas_h = rows * cell_size + (rows + 1) * padding + footer_h

    # Ensure even dimensions (required by yuv420p H.264 MP4)
    if canvas_w % 2 != 0:
        canvas_w += 1
    if canvas_h % 2 != 0:
        canvas_h += 1

    canvas = Image.new("RGBA", (canvas_w, canvas_h), (*DEFAULT_BG_RGB, 255))
    draw = ImageDraw.Draw(canvas)

    radius = max(10, cell_size // 16)
    coords: list[tuple[int, int]] = []
    for idx in range(tile_count):
        r = idx // cols
        c = idx % cols
        x0 = padding + c * (cell_size + padding)
        y0 = padding + r * (cell_size + padding)
        x1 = x0 + cell_size
        y1 = y0 + cell_size
        draw.rounded_rectangle(
            [x0, y0, x1, y1],
            radius=radius,
            fill=(*DEFAULT_CARD_RGB, 255),
            outline=(*DEFAULT_BORDER_RGB, 255),
            width=2,
        )
        coords.append((x0, y0))

    footer_font = _load_font(16)
    handle = channel_handle.strip() or "@muzimi2"
    author = artist_name.strip()
    footer_text = f"Telegram {handle}   Author: {author}" if author else f"Telegram {handle}"
    draw.text((padding, canvas_h - footer_h + 6), footer_text, fill=DEFAULT_SUBTEXT_RGB, font=footer_font)
    return canvas, coords


def _composite_tile_rgb(frame: Image.Image, cell_size: int, margin: int) -> Image.Image:
    """Resize a single RGBA sticker frame preserving aspect ratio and composite onto a clean white tile."""
    max_sprite = max(16, cell_size - margin * 2)
    sprite = frame.copy()
    sprite.thumbnail((max_sprite, max_sprite), Image.Resampling.LANCZOS)
    tile = Image.new("RGBA", (cell_size, cell_size), (*DEFAULT_CARD_RGB, 255))
    off_x = (cell_size - sprite.width) // 2
    off_y = (cell_size - sprite.height) // 2
    tile.alpha_composite(sprite, (off_x, off_y))
    return tile


def _decode_sticker_static_frame(
    webm_path: Path,
    *,
    frame_ratio: float = 0.25,
    ffmpeg_bin: str | None = None,
) -> Image.Image:
    frames = _decode_webm_rgba_frames(webm_path, ffmpeg_bin=ffmpeg_bin)
    idx = min(len(frames) - 1, max(0, int(round((len(frames) - 1) * frame_ratio))))
    return frames[idx]


def _decode_sticker_animated_tiles(
    webm_path: Path,
    *,
    cell_size: int,
    margin: int,
    target_fps: int,
    target_frames: int,
    ffmpeg_bin: str,
) -> list[np.ndarray]:
    """Decode one VP9 WebM sticker via ffmpeg raw RGBA pipe into resampled RGB tile arrays."""
    max_sprite = max(16, cell_size - margin * 2)
    # Use ffmpeg libvpx-vp9 decoder + fps filter + aspect-preserving scale + pad onto white card!
    # Zero temp files on disk and preserves transparency accurately over white card.
    vf = (
        f"fps={target_fps},"
        f"scale={max_sprite}:{max_sprite}:force_original_aspect_ratio=decrease:flags=lanczos,"
        f"pad={cell_size}:{cell_size}:(ow-iw)/2:(oh-ih)/2:color=0x00000000"
    )
    cmd = [
        ffmpeg_bin,
        "-v",
        "error",
        "-c:v",
        "libvpx-vp9",
        "-i",
        str(webm_path),
        "-vf",
        vf,
        "-f",
        "rawvideo",
        "-pix_fmt",
        "rgba",
        "-",
    ]
    proc = subprocess.run(cmd, capture_output=True, check=False)
    if proc.returncode != 0 or not proc.stdout:
        # Fallback to Pillow decode path
        frames = _decode_webm_rgba_frames(webm_path, ffmpeg_bin=ffmpeg_bin)
        tiles: list[np.ndarray] = []
        for f in frames[:target_frames]:
            tiles.append(np.asarray(_composite_tile_rgb(f, cell_size, margin).convert("RGB"), dtype=np.uint8))
        return tiles

    frame_bytes = cell_size * cell_size * 4
    n_decoded = len(proc.stdout) // frame_bytes
    if n_decoded <= 0:
        frames = _decode_webm_rgba_frames(webm_path, ffmpeg_bin=ffmpeg_bin)
        return [np.asarray(_composite_tile_rgb(frames[0], cell_size, margin).convert("RGB"), dtype=np.uint8)]

    raw = np.frombuffer(proc.stdout[: n_decoded * frame_bytes], dtype=np.uint8).reshape(
        (n_decoded, cell_size, cell_size, 4)
    )
    # Alpha-composite over DEFAULT_CARD_RGB (white) in vectorized NumPy
    rgb = raw[..., :3].astype(np.float32)
    alpha = raw[..., 3:4].astype(np.float32) / 255.0
    bg = np.array(DEFAULT_CARD_RGB, dtype=np.float32).reshape((1, 1, 1, 3))
    comp = np.clip(rgb * alpha + bg * (1.0 - alpha) + 0.5, 0, 255).astype(np.uint8)
    return [comp[i] for i in range(n_decoded)]


def render_preview_grid(
    webm_paths: Sequence[Path],
    output_path: Path,
    *,
    channel_handle: str = "@muzimi2",
    artist_name: str = "",
    max_tiles: int | None = DEFAULT_PREVIEW_MAX_TILES,
    max_cols: int | None = None,
    cell_size: int | None = None,
    ffmpeg_bin: str | None = None,
    workers: int = 6,
) -> Path:
    """Compose a clean distortion-free static preview grid showing ALL stickers with minimal bottom-left credit."""
    picked = pick_representative_webms(webm_paths, max_tiles=max_tiles)
    if not picked:
        raise ValueError("No existing WebM files provided for preview grid")

    ffmpeg = ffmpeg_bin or find_binary("ffmpeg")
    cols, rows, final_cell, padding = compute_adaptive_grid_layout(
        len(picked), animated=False, max_cols=max_cols, cell_size=cell_size
    )
    margin = max(8, final_cell // 18)

    with ThreadPoolExecutor(max_workers=min(workers, len(picked))) as pool:
        frames = list(pool.map(lambda p: _decode_sticker_static_frame(p, ffmpeg_bin=ffmpeg), picked))

    canvas, coords = _build_base_canvas(
        tile_count=len(frames),
        cols=cols,
        rows=rows,
        cell_size=final_cell,
        padding=padding,
        channel_handle=channel_handle,
        artist_name=artist_name,
    )

    inner = max(16, final_cell - margin * 2)
    for (x0, y0), frame in zip(coords, frames):
        sprite = frame.copy()
        sprite.thumbnail((inner, inner), Image.Resampling.LANCZOS)
        off_x = x0 + (final_cell - sprite.width) // 2
        off_y = y0 + (final_cell - sprite.height) // 2
        canvas.alpha_composite(sprite, (off_x, off_y))

    output_path.parent.mkdir(parents=True, exist_ok=True)
    rgb = canvas.convert("RGB")
    tmp = output_path.with_suffix(output_path.suffix + ".tmp")
    ext = output_path.suffix.lower()
    if ext in (".jpg", ".jpeg"):
        rgb.save(tmp, format="JPEG", quality=92, optimize=True)
    else:
        rgb.save(tmp, format="PNG", optimize=True)
    os.replace(tmp, output_path)
    return output_path


def render_animated_preview_grid(
    webm_paths: Sequence[Path],
    output_path: Path,
    *,
    channel_handle: str = "@muzimi2",
    artist_name: str = "",
    max_tiles: int | None = DEFAULT_PREVIEW_MAX_TILES,
    max_cols: int | None = None,
    cell_size: int | None = None,
    fps: int = 15,
    duration_s: float = 3.0,
    ffmpeg_bin: str | None = None,
    workers: int = 6,
) -> Path:
    """Compose a clean looping silent H.264 MP4 preview grid displaying ALL stickers with minimal bottom-left credit."""
    picked = pick_representative_webms(webm_paths, max_tiles=max_tiles)
    if not picked:
        raise ValueError("No existing WebM files provided for animated preview grid")

    ffmpeg = ffmpeg_bin or find_binary("ffmpeg")
    cols, rows, final_cell, padding = compute_adaptive_grid_layout(
        len(picked), animated=True, max_cols=max_cols, cell_size=cell_size
    )
    margin = max(8, final_cell // 18)
    total_frames = max(1, int(round(fps * duration_s)))

    with ThreadPoolExecutor(max_workers=min(workers, len(picked))) as pool:
        sticker_sequences = list(
            pool.map(
                lambda p: _decode_sticker_animated_tiles(
                    p,
                    cell_size=final_cell,
                    margin=margin,
                    target_fps=fps,
                    target_frames=total_frames,
                    ffmpeg_bin=ffmpeg,
                ),
                picked,
            )
        )

    base_canvas, coords = _build_base_canvas(
        tile_count=len(picked),
        cols=cols,
        rows=rows,
        cell_size=final_cell,
        padding=padding,
        channel_handle=channel_handle,
        artist_name=artist_name,
    )
    base_rgb = np.asarray(base_canvas.convert("RGB"), dtype=np.uint8)
    canvas_h, canvas_w = base_rgb.shape[:2]

    # Rounded corner inset so we preserve the crisp rounded border around each animated tile
    inset = max(2, min(margin, 6))
    inner_slice = slice(inset, final_cell - inset)

    output_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_mp4 = output_path.with_name(output_path.stem + ".tmp.mp4")

    encode_cmd = [
        ffmpeg,
        "-v",
        "error",
        "-y",
        "-f",
        "rawvideo",
        "-pix_fmt",
        "rgb24",
        "-s",
        f"{canvas_w}x{canvas_h}",
        "-r",
        str(fps),
        "-i",
        "-",
        "-an",
        "-c:v",
        "libx264",
        "-pix_fmt",
        "yuv420p",
        "-preset",
        "veryfast",
        "-crf",
        "23",
        "-movflags",
        "+faststart",
        str(tmp_mp4),
    ]
    proc = subprocess.Popen(
        encode_cmd,
        stdin=subprocess.PIPE,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
    )
    assert proc.stdin is not None
    try:
        frame_buf = base_rgb.copy()
        for f_idx in range(total_frames):
            for (x0, y0), seq in zip(coords, sticker_sequences):
                tile = seq[f_idx % len(seq)]
                frame_buf[y0 + inset : y0 + final_cell - inset, x0 + inset : x0 + final_cell - inset] = tile[
                    inner_slice, inner_slice
                ]
            proc.stdin.write(frame_buf.tobytes())
        proc.stdin.close()
        stderr = proc.stderr.read().decode("utf-8", errors="replace") if proc.stderr else ""
        ret = proc.wait()
        if ret != 0:
            raise RuntimeError(f"ffmpeg animated preview encode failed ({ret}): {stderr.strip()}")
    except Exception:
        try:
            proc.kill()
        except Exception:
            pass
        tmp_mp4.unlink(missing_ok=True)
        raise

    os.replace(tmp_mp4, output_path)
    return output_path
