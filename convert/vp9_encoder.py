"""Adaptive 2-pass VP9 WebM encoder with strict <=256 KiB size control and ffprobe gate."""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
from typing import Callable

from PIL import Image

from shared.ffmpeg import (
    ProbeResult,
    TELEGRAM_MAX_BYTES,
    find_binary,
    validate_telegram_webm,
)
from convert.gif_frames import DecodedGif, PreparedSequence, decode_gif, prepare_sequence

# Target byte budget for 2-pass bitrate calculation (leaves ~16 KiB safety margin under 262,144 B)
TARGET_BUDGET_BYTES = 246_000
MIN_REASONABLE_KBPS = 140
MAX_INITIAL_KBPS = 2600
CONSTRAINED_CRF = 18
FPS_FALLBACK_LADDER: tuple[int, ...] = (24, 20, 15, 12)


@dataclass(frozen=True)
class EncodeResult:
    """Outcome of converting a single GIF to a validated Telegram WebM sticker."""

    input_path: Path
    output_path: Path
    strategy: str
    has_alpha: bool
    pix_fmt: str
    width: int
    height: int
    duration_s: float
    source_duration_s: float
    fps: int
    n_frames: int
    file_size: int
    target_kbps: int
    accelerated: bool
    attempts: int
    elapsed_ms: int
    probe: ProbeResult


def _run_vp9_2pass(
    seq: PreparedSequence,
    target_kbps: int,
    out_path: Path,
    work_dir: Path,
    *,
    ffmpeg_bin: str,
    cpu_used_pass2: int = 2,
) -> int:
    """Encode a PreparedSequence using constrained-quality 2-pass libvpx-vp9."""
    out_pix_fmt = "yuva420p" if seq.has_alpha else "yuv420p"
    passlog = str(work_dir / "vpx2pass")
    maxrate = max(target_kbps + 20, int(round(target_kbps * 1.35)))
    bufsize = max(target_kbps * 2, int(round(target_kbps * 2.0)))

    common = [
        ffmpeg_bin,
        "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-f",
        "rawvideo",
        "-pix_fmt",
        seq.input_pix_fmt,
        "-s",
        f"{seq.width}x{seq.height}",
        "-r",
        str(seq.fps),
        "-i",
        "pipe:0",
        "-c:v",
        "libvpx-vp9",
        "-pix_fmt",
        out_pix_fmt,
        "-b:v",
        f"{target_kbps}k",
        "-crf",
        str(CONSTRAINED_CRF),
        "-maxrate",
        f"{maxrate}k",
        "-bufsize",
        f"{bufsize}k",
        "-deadline",
        "good",
        "-row-mt",
        "1",
        "-auto-alt-ref",
        "0",
        "-an",
    ]

    null_sink = "NUL" if Path("C:/").exists() else "/dev/null"
    pass1 = subprocess.run(
        [*common, "-pass", "1", "-passlogfile", passlog, "-cpu-used", "4", "-f", "null", null_sink],
        input=seq.raw_bytes,
        capture_output=True,
        check=False,
    )
    if pass1.returncode != 0:
        raise RuntimeError(f"FFmpeg pass 1 failed: {pass1.stderr.decode('utf-8', 'replace').strip()}")

    pass2 = subprocess.run(
        [*common, "-pass", "2", "-passlogfile", passlog, "-cpu-used", str(cpu_used_pass2), str(out_path)],
        input=seq.raw_bytes,
        capture_output=True,
        check=False,
    )
    if pass2.returncode != 0:
        raise RuntimeError(f"FFmpeg pass 2 failed: {pass2.stderr.decode('utf-8', 'replace').strip()}")

    return out_path.stat().st_size


def _estimate_initial_kbps(seq: PreparedSequence) -> int:
    """Estimate a high-quality starting bitrate accounting for VP9 alpha-plane overhead."""
    dur = max(0.25, seq.duration_s)
    # Raw total bitrate budget for TARGET_BUDGET_BYTES
    raw_kbps = (TARGET_BUDGET_BYTES * 8.0) / dur / 1000.0
    # Alpha plane adds ~10-40% extra bytes on top of color plane depending on motion
    alpha_factor = 0.78 if seq.has_alpha else 0.94
    est = int(round(raw_kbps * alpha_factor))
    return max(MIN_REASONABLE_KBPS, min(MAX_INITIAL_KBPS, est))


def convert_gif_to_webm(
    input_path: Path,
    output_path: Path,
    *,
    custom_emoji: bool = False,
    cpu_used: int = 2,
    frame_transform: Callable[[Image.Image], Image.Image] | None = None,
    ffmpeg_bin: str | None = None,
    ffprobe_bin: str | None = None,
    decoded: DecodedGif | None = None,
) -> EncodeResult:
    """Convert a GIF into a strictly validated Telegram WebM sticker.

    Writes to a temporary file and atomically commits to ``output_path`` ONLY after
    size <= 256 KiB and all 7 ffprobe compliance checks pass.
    """
    t0 = time.perf_counter()
    ffmpeg = ffmpeg_bin or find_binary("ffmpeg")
    ffprobe = ffprobe_bin or find_binary("ffprobe")
    gif = decoded if decoded is not None else decode_gif(input_path)

    base_seq = prepare_sequence(gif, target_fps=None, custom_emoji=custom_emoji, frame_transform=frame_transform)
    fps_candidates: list[int] = [base_seq.fps]
    for step_fps in FPS_FALLBACK_LADDER:
        if step_fps < base_seq.fps:
            fps_candidates.append(step_fps)

    attempts = 0
    last_size = 0
    last_errors: list[str] = []

    with tempfile.TemporaryDirectory(prefix="tg_webm_") as td:
        td_path = Path(td)
        tmp_out = td_path / "candidate.webm"

        for fps_idx, fps in enumerate(fps_candidates):
            seq = (
                base_seq
                if fps_idx == 0
                else prepare_sequence(gif, target_fps=fps, custom_emoji=custom_emoji, frame_transform=frame_transform)
            )
            kbps = _estimate_initial_kbps(seq)
            strategy = "2pass_base" if fps_idx == 0 else f"2pass_downfps_{fps}"

            # Up to 3 proportional bitrate adjustments per FPS tier
            for retry in range(3):
                attempts += 1
                size = _run_vp9_2pass(
                    seq,
                    kbps,
                    tmp_out,
                    td_path,
                    ffmpeg_bin=ffmpeg,
                    cpu_used_pass2=cpu_used,
                )
                last_size = size

                if size <= TELEGRAM_MAX_BYTES:
                    ok, errors, probe = validate_telegram_webm(
                        tmp_out,
                        expect_alpha=seq.has_alpha,
                        custom_emoji=custom_emoji,
                        ffprobe_bin=ffprobe,
                    )
                    if ok:
                        output_path.parent.mkdir(parents=True, exist_ok=True)
                        staged = output_path.with_suffix(".webm.tmp")
                        shutil.copy2(tmp_out, staged)
                        staged.replace(output_path)
                        elapsed_ms = int(round((time.perf_counter() - t0) * 1000))
                        return EncodeResult(
                            input_path=input_path,
                            output_path=output_path,
                            strategy=strategy if retry == 0 else f"{strategy}_r{retry}",
                            has_alpha=seq.has_alpha,
                            pix_fmt=probe.pix_fmt,
                            width=probe.width,
                            height=probe.height,
                            duration_s=probe.duration_s,
                            source_duration_s=seq.source_duration_s,
                            fps=seq.fps,
                            n_frames=seq.n_frames,
                            file_size=probe.file_size,
                            target_kbps=kbps,
                            accelerated=seq.accelerated,
                            attempts=attempts,
                            elapsed_ms=elapsed_ms,
                            probe=probe,
                        )
                    last_errors = errors
                    raise RuntimeError(f"ffprobe compliance failed for {input_path.name}: {'; '.join(errors)}")

                # Oversized: proportional feedback step to land cleanly near TARGET_BUDGET_BYTES
                ratio = (TARGET_BUDGET_BYTES / float(size)) * 0.93
                next_kbps = int(round(kbps * ratio))
                if next_kbps >= kbps:
                    next_kbps = kbps - 30

                # If bitrate would drop below visual quality floor and we still have lower FPS tiers, step down FPS
                has_lower_fps = fps_idx < len(fps_candidates) - 1
                if next_kbps < MIN_REASONABLE_KBPS and has_lower_fps:
                    break
                kbps = max(40, next_kbps)

    raise RuntimeError(
        f"Failed to compress {input_path.name} within {TELEGRAM_MAX_BYTES} bytes "
        f"(last_size={last_size}, attempts={attempts}, errors={last_errors})"
    )
