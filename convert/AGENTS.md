# convert/AGENTS.md

Owns **"Upscaling, Anti-Flicker & WebM Encoding"**. Scripts and configs only—never media files or model weights (`models/upscale/`). Inherits all root `AGENTS.md` prohibitions (including no arbitrary `AGENTS.md` edits).

## Hard Limits

- **Non-Destructive & Isolated**: Map `.../raw/<stem>.*` → sibling `.../webm/<stem>.webm`; never modify/delete `raw/`, and put all benchmark/experimental artifacts under `library/_inbox/`.
- **Telegram Video Sticker Spec (100% `ffprobe -c:v libvpx-vp9` Gate Before Atomic Commit)**: `.webm` + `VP9`, `yuva420p` (`alpha_mode=1`) for transparent / `yuv420p` for opaque, one side `512 px` & other `≤512 px` (or `100×100 px` Custom Emoji), duration `≤3.0 s`, CFR `≤30 fps`, no audio (`-an`), strictly `≤256 KiB` (`262,144 B`).

> Load on-demand skills: `sticker-convert-webm` (production batch & resume), `sticker-upscale-lab` (A/B upscaling & anti-flicker), `gpu-pipeline-tuning` (GPU/VRAM throughput & regression gate). ADRs: `docs/adr/0002-*.md`, `docs/adr/0003-*.md`.
