---
name: sticker-convert-webm
description: >-
  Operational runbook for production GIF-to-WebM (VP9) batch conversion,
  timeline normalization, Telegram compliance gating, and model-aware SQLite
  resume. Use when running convert/convert_webm.py, encoding stickers to WebM,
  retrying failed conversions, or maintaining decoding/encoding/ffprobe logic.
---

# Production WebM Conversion & Compliance Runbook

Use this skill for routine production conversion, batch resumption, and maintaining `convert/convert_webm.py`, `convert/gif_frames.py`, `convert/vp9_encoder.py`, `shared/ffmpeg.py`, and `convert/db.py`.

> For new-artist model selection, A/B upscaling benchmarks, or anti-flicker R&D, load `sticker-upscale-lab`. For GPU/VRAM throughput profiling or pipeline refactoring, load `gpu-pipeline-tuning`.

## End-to-End Processing Invariants

1. **Sibling Path Derivation**: Map any `.../raw/<stem>.<ext>` to `.../webm/<stem>.webm` via `convert.db.derive_webm_output_path()`. Never modify or delete `raw/`.
2. **Full-Canvas RGBA Decoding & Auto Alpha**: Decode GIFs via Pillow (`convert.gif_frames.decode_gif()`) to avoid FFmpeg GIF disposal/ghosting bugs. Detect true alpha (`alpha_min < 255`): encode transparent clips as `yuva420p` (`alpha_mode=1`) and opaque clips as `yuv420p` to save bitrate.
3. **Timeline Normalization (CFR & Over-Length)**:
   - Resample variable-delay or >30 fps GIFs onto clean CFR grids (`≤30 fps`, e.g., uniform 40 ms → 25 fps, mixed 30/60 ms → 30 fps).
   - For moderately over-length clips (~3.1–4.0 s, e.g., 3.84 s Christmas pack), smoothly accelerate to `≤2.96 s` (`ACCELERATED_TARGET_DURATION_S`) to preserve the full motion. For much longer clips or obvious repeated loops, evaluate loop deduplication or trimming first.
4. **2-Pass VP9 Rate Control & Atomic Commit**:
   - Encode with 2-pass constrained-quality `libvpx-vp9` targeting ~246,000 B (safety margin under 262,144 B / 256 KiB).
   - On oversize, apply proportional bitrate feedback; when bitrate would drop below the visual floor (`140 kbps`), step down FPS along `24 → 20 → 15 → 12 fps`.
   - Write to a temporary file and move to `webm/` only after passing `validate_telegram_webm()` (`ffprobe -c:v libvpx-vp9`).
5. **Model-Aware Resume (`conversions` Table)**:
   - Track outcomes in `library/catalog.sqlite` (`conversions` table) keyed by `upscale_model` (`""`, `cugan_4x_d3`, `cugan_2x_d3+hybrid_mc`, etc.).
   - Skip a sticker only if `status='done'`, the `.webm` file exists, and `upscale_model` matches the requested model+antiflicker tag; switching models automatically upgrades prior outputs.

## Production CLI Commands

```powershell
# Preview matched counts and version breakdown before encoding
uv run python -m convert.convert_webm --artist 春也Haruya --exclude-version 仿春也画风_ヤマザナドゥ --upscale cugan_4x_d3 --dry-run

# Diverse sample run (verify visual quality before full batch)
uv run python -m convert.convert_webm --artist 春也Haruya --sample 12 --upscale cugan_4x_d3

# Full production batch (official bilibili Real-CUGAN 4x denoise3x, resumable)
uv run python -u -m convert.convert_webm --artist 春也Haruya --exclude-version 仿春也画风_ヤマザナドゥ --upscale cugan_4x_d3 --alpha-mode lanczos --workers 4

# Low-res flickering batch (Real-CUGAN 2x denoise3x + hybrid_mc temporal anti-flicker)
uv run python -u -m convert.convert_webm --artist 春也Haruya --version 仿春也画风_ヤマザナドゥ --upscale cugan_2x_d3 --antiflicker hybrid_mc --workers 4

# Retry previously failed items only
uv run python -u -m convert.convert_webm --artist 春也Haruya --upscale cugan_4x_d3 --retry-failed
```

## Verification Checklist

1. Confirm all outputs pass 7-point `ffprobe -c:v libvpx-vp9` validation (container, VP9, `yuva420p`+`alpha_mode=1` or `yuv420p`, exact 512 px max side / even dims, `≤3.0 s`, `avg_fps & r_fps ≤30`, 0 audio streams, `≤262,144 B`).
2. Check SQLite ledger counts (`SELECT status, upscale_model, COUNT(*) FROM conversions GROUP BY status, upscale_model`) with zero unexpected failures.
3. Run `uv run pytest tests/test_convert_webm.py` after any code edit.
