"""FFmpeg / FFprobe discovery and Telegram video sticker compliance validation."""

from __future__ import annotations

from dataclasses import dataclass
from fractions import Fraction
import json
import os
from pathlib import Path
import shutil
import subprocess
from typing import Any

from shared.paths import TOOLS_DIR

TELEGRAM_MAX_BYTES = 256 * 1024  # 262,144 bytes strict hard limit
TELEGRAM_MAX_DURATION = 3.0
TELEGRAM_MAX_FPS = 30.0
TELEGRAM_STICKER_SIDE = 512
TELEGRAM_EMOJI_SIDE = 100


@dataclass(frozen=True)
class ProbeResult:
    """Structured ffprobe inspection result for a WebM sticker."""

    path: Path
    file_size: int
    format_name: str
    duration_s: float
    video_streams: int
    audio_streams: int
    codec_name: str
    pix_fmt: str
    alpha_mode: str
    width: int
    height: int
    avg_fps: float
    r_fps: float


def find_binary(name: str) -> str:
    """Locate ffmpeg/ffprobe on PATH, WinGet Links, or project tools/."""
    found = shutil.which(name)
    if found:
        return found

    winget_links = Path(os.environ.get("LOCALAPPDATA", "")) / "Microsoft" / "WinGet" / "Links"
    for candidate in (
        winget_links / f"{name}.exe",
        winget_links / name,
        TOOLS_DIR / "ffmpeg" / "bin" / f"{name}.exe",
        TOOLS_DIR / "ffmpeg" / "bin" / name,
    ):
        if candidate.is_file():
            return str(candidate)
    raise FileNotFoundError(f"Required executable not found: {name}")


def _parse_fps(rate_str: str | None) -> float:
    if not rate_str or rate_str in ("0/0", "N/A"):
        return 0.0
    try:
        return float(Fraction(rate_str))
    except (ValueError, ZeroDivisionError):
        return 0.0


def _parse_duration(fmt: dict[str, Any], vstream: dict[str, Any]) -> float:
    for raw in (fmt.get("duration"), vstream.get("duration")):
        if raw not in (None, "", "N/A"):
            try:
                return float(raw)
            except (TypeError, ValueError):
                pass
    # Fallback: Matroska/WebM stream tag DURATION = "00:00:01.200000000"
    tags = vstream.get("tags") or {}
    tag_dur = tags.get("DURATION") or tags.get("duration")
    if isinstance(tag_dur, str) and ":" in tag_dur:
        parts = tag_dur.split(":")
        if len(parts) == 3:
            try:
                return float(parts[0]) * 3600.0 + float(parts[1]) * 60.0 + float(parts[2])
            except ValueError:
                pass
    return 0.0


def probe_webm(path: Path, ffprobe_bin: str | None = None) -> ProbeResult:
    """Probe a WebM file using libvpx-vp9 decoder so alpha pix_fmt (yuva420p) is accurately reported."""
    ffprobe = ffprobe_bin or find_binary("ffprobe")
    if not path.is_file():
        raise FileNotFoundError(f"WebM file does not exist: {path}")

    cmd = [
        ffprobe,
        "-v",
        "error",
        "-c:v",
        "libvpx-vp9",
        "-print_format",
        "json",
        "-show_format",
        "-show_streams",
        str(path),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", check=False)
    if proc.returncode != 0:
        # Retry without forcing decoder (e.g. if file is not VP9) so validator reports exact codec mismatch
        fallback = subprocess.run(
            [ffprobe, "-v", "error", "-print_format", "json", "-show_format", "-show_streams", str(path)],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
        if fallback.returncode != 0:
            raise RuntimeError(f"ffprobe failed on {path}: {(fallback.stderr or proc.stderr).strip()}")
        data = json.loads(fallback.stdout)
    else:
        data = json.loads(proc.stdout)

    fmt = data.get("format") or {}
    streams = data.get("streams") or []
    vstreams = [s for s in streams if s.get("codec_type") == "video"]
    astreams = [s for s in streams if s.get("codec_type") == "audio"]
    vs = vstreams[0] if vstreams else {}
    tags = vs.get("tags") or {}

    return ProbeResult(
        path=path,
        file_size=path.stat().st_size,
        format_name=str(fmt.get("format_name") or ""),
        duration_s=_parse_duration(fmt, vs),
        video_streams=len(vstreams),
        audio_streams=len(astreams),
        codec_name=str(vs.get("codec_name") or ""),
        pix_fmt=str(vs.get("pix_fmt") or ""),
        alpha_mode=str(tags.get("alpha_mode") or ""),
        width=int(vs.get("width") or 0),
        height=int(vs.get("height") or 0),
        avg_fps=_parse_fps(vs.get("avg_frame_rate")),
        r_fps=_parse_fps(vs.get("r_frame_rate")),
    )


def validate_telegram_webm(
    path: Path,
    *,
    expect_alpha: bool | None = None,
    custom_emoji: bool = False,
    ffprobe_bin: str | None = None,
) -> tuple[bool, list[str], ProbeResult]:
    """Validate a WebM file against all Telegram video sticker hard limits."""
    probe = probe_webm(path, ffprobe_bin=ffprobe_bin)
    errors: list[str] = []

    if probe.file_size <= 0:
        errors.append("file is empty")
    elif probe.file_size > TELEGRAM_MAX_BYTES:
        errors.append(f"file_size {probe.file_size} > {TELEGRAM_MAX_BYTES} bytes (256 KiB)")

    if "webm" not in probe.format_name.lower():
        errors.append(f"container '{probe.format_name}' is not webm")

    if probe.video_streams != 1:
        errors.append(f"expected 1 video stream, got {probe.video_streams}")

    if probe.audio_streams != 0:
        errors.append(f"audio streams must be 0, got {probe.audio_streams}")

    if probe.codec_name != "vp9":
        errors.append(f"video codec '{probe.codec_name}' != 'vp9'")

    if expect_alpha is True:
        if probe.pix_fmt != "yuva420p" or probe.alpha_mode != "1":
            errors.append(f"expected transparent yuva420p (alpha_mode=1), got pix_fmt={probe.pix_fmt!r}, alpha_mode={probe.alpha_mode!r}")
    elif expect_alpha is False:
        if probe.pix_fmt != "yuv420p":
            errors.append(f"expected opaque yuv420p, got pix_fmt={probe.pix_fmt!r}")
    else:
        if probe.pix_fmt not in ("yuva420p", "yuv420p"):
            errors.append(f"unsupported pix_fmt '{probe.pix_fmt}'")

    if custom_emoji:
        if probe.width != TELEGRAM_EMOJI_SIDE or probe.height != TELEGRAM_EMOJI_SIDE:
            errors.append(f"custom emoji dimensions {probe.width}x{probe.height} != 100x100")
    else:
        max_side = max(probe.width, probe.height)
        min_side = min(probe.width, probe.height)
        if max_side != TELEGRAM_STICKER_SIDE or min_side <= 0 or min_side > TELEGRAM_STICKER_SIDE:
            errors.append(f"sticker dimensions {probe.width}x{probe.height} violate 512px rule")

    if probe.duration_s <= 0.0:
        errors.append(f"invalid duration {probe.duration_s:.3f}s")
    elif probe.duration_s > TELEGRAM_MAX_DURATION + 1e-6:
        errors.append(f"duration {probe.duration_s:.3f}s > {TELEGRAM_MAX_DURATION:.1f}s")

    if probe.avg_fps <= 0.0 or probe.avg_fps > TELEGRAM_MAX_FPS + 1e-3:
        errors.append(f"avg_fps {probe.avg_fps:.2f} violates (0, 30]")
    if probe.r_fps > TELEGRAM_MAX_FPS + 1e-3:
        errors.append(f"r_fps {probe.r_fps:.2f} > 30")

    return (len(errors) == 0), errors, probe
