---
name: sticker-upscale-lab
description: >-
  Operational runbook for quality-first upscaling model selection, Voronoi Alpha
  Bleeding, and GPU motion-compensated temporal anti-flicker (hybrid_mc).
  Use when evaluating visual quality, diagnosing halos/flicker/shimmer, or
  maintaining convert/upscaler.py and convert/antiflicker.py.
---

# Upscaling & Temporal Anti-Flicker Lab Runbook

Use this skill whenever evaluating visual quality, choosing upscaling models for a new artist/batch, or diagnosing alpha halos, 256-color dithering, or frame-to-frame shimmer.

## Quality-First Selection Protocol

1. **Never Skip Upscaling by Resolution Alone**: Even 500×500 GIFs often benefit noticeably from neural 256-color dither removal and edge cleanup. Always decide via small-sample visual A/B benchmarking on the full end-to-end WebM (≤256 KiB) output—never compare raw unencoded PNGs alone.
2. **Isolate Experimental Artifacts**: Write any experimental WebMs, diagnostic strips, or extracted frames under `library/_inbox/<experiment_name>/`. Never overwrite production `webm/` files during experiments.

## Mandatory Visual Hygiene & Proven Defaults

- **Weight Storage & Loader**: Store neural weights under gitignored `models/upscale/` (registered in `convert.upscaler.MODEL_SPECS`) and load via `spandrel` + PyTorch CUDA FP16.
- **Voronoi Alpha Bleeding**: Always run exact Euclidean distance transform (`scipy.ndimage.distance_transform_edt` in `alpha_bleed_rgb()`) on transparent pixels prior to neural RGB upscaling so convolutions never bleed dark/white edge halos.
- **Intra-GIF Frame Deduplication**: Hash RGBA frames (`blake2b`) before GPU inference so static/reused frames run neural upscaling only once.
- **2D / Anime Default**: Prefer official bilibili **Real-CUGAN** weights (`cugan_4x_d3` / `up4x-latest-denoise3x.pth` for crisp line restoration + GIF dither removal; `cugan_2x_d3` / `cugan_2x_cons` for lighter touch). Avoid unverified third-party fine-tunes (e.g., `2xHFA2kReal-CUGAN` caused green edge fringes) and watch `RealESRGAN_x4plus_anime_6B` for over-sharpening shimmer on thin outlines.
- **Live-Action / Pet Footage**: Prefer realistic models (e.g., Real-ESRGAN) rather than anime line-art models.
- **Low-Res Palette-Jitter / Flickering GIFs (`hybrid_mc`)**: When single-frame upscalers amplify 1 px GIF palette color jumps (e.g., 200×200 mouth/outline black↔red flicker), enable Strategy E (`--upscale cugan_2x_d3 --antiflicker hybrid_mc` in `convert/antiflicker.py`): 7-frame pre-upscale motion-compensated temporal stabilization → Real-CUGAN 2x denoise3x → 512 px post-MC with dense RGB optical flow + occlusion gating (zero ghosting on fast-moving props).

## Verification Checklist

1. Inspect transparent edges on **both** pure-white and Telegram-dark backgrounds for black/white/green fringes.
2. Inspect animated loops (including 0.25× slow-motion if flicker-prone) for mouth/eye shimmer and fast-prop ghosting.
3. Verify all benchmark WebMs pass `validate_telegram_webm()` (`≤256 KiB`, `yuva420p`/`yuv420p`) and leave `library/.../webm/` untouched until the user locks the winning model.

## References

- Benchmark data and rejected alternatives: `docs/adr/0002-upscale-and-antiflicker-strategy.md`
- Local model catalog: `docs/environment.md`
