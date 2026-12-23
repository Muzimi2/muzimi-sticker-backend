---
name: gpu-pipeline-tuning
description: >-
  Performance engineering and hardware guardrail runbook for the local RTX 4060
  (8 GB VRAM, Windows WDDM) upscaling and WebM encoding pipeline. Use when
  profiling conversion speed, optimizing convert/upscaler.py or
  convert/convert_webm.py concurrency, diagnosing GPU idle gaps or VRAM/WDDM
  spills, or adding non-TTY background progress logging.
---

# GPU / CPU Pipeline Throughput & Guardrails Runbook

Use this skill when profiling bottlenecks, refactoring concurrency/memory layout in `convert/upscaler.py` or `convert/convert_webm.py`, or verifying throughput gains without regressing visual quality.

## Architectural Invariants

1. **Decoupled 3-Stage Bounded Pipeline**:
   - Never serialize CPU GIF decoding, `alpha_bleed_rgb()`, or post-resize on the GPU inference thread (doing so starves the GPU ~50% of the time).
   - Use bounded queues (to cap host RAM) separating:
     - **Stage A (CPU Prefetch Workers, e.g., 2 threads)**: `decode_gif()` + frame dedup + `alpha_bleed_rgb()`.
     - **Stage B (Single Resident GPU Thread)**: keeps `GpuUpscaler` warm in VRAM, executes neural inference + optional GPU-side downsampling, and prevents multi-thread VRAM contention. Preserve single-thread initialization/execution and clean fallback compatibility for minimal mock upscalers in unit tests.
     - **Stage C (Multi-Threaded CPU VP9 Workers, `--workers N`)**: lightweight alpha merge + 2-pass VP9 encoding + `ffprobe` validation.
   - Always drain bounded queues and call `upscaler.close()` in `finally` blocks so aborts never deadlock or leak VRAM.
2. **VRAM & Windows WDDM Discipline (RTX 4060 8 GB)**:
   - Desktop/browser processes typically hold ~1.5–2.0 GB VRAM. Keep PyTorch peak reserved VRAM comfortably below physical memory (~4.5 GB total GPU cap) to prevent Windows WDDM shared-VRAM spilling cliffs (which can slow inference >10×).
   - Prefer **FP16 + `channels_last` (NHWC)** (with safe fallback if an architecture rejects NHWC) and fast `uint8` H2D transfer (`to(device) -> permute -> half/float -> div_(255.0)`).
   - Keep **`cudnn.benchmark=False`** unless proven faster in steady-state repeats across edge resolutions (e.g., 498×498, non-square); autotuning can stall and degrade throughput.
   - Retain automatic OOM fallback (reduce batch size to 1, then fall back to 256 px tiled inference).
3. **Eliminate Wasteful Oversized CPU Resizing**:
   - Under `--alpha-mode lanczos`, resize source Alpha **directly** to target dimensions (e.g., 500 → 512)—never upscale Alpha to 4× (2000×2000) on CPU only to downsample it back.
   - Prefer GPU-side high-precision antialiased downsampling (cached separable **Lanczos-3** matmul on GPU) for upscaled RGB so D2H PCIe transfer and queue RAM drop 16× while maintaining ~57–58 dB parity with CPU PIL Lanczos. Avoid `mode="area"` (noticeably softer, ~38–42 dB).
4. **Non-TTY Background Observability**:
   - `rich.progress.Progress` goes silent when stdout is redirected to log files. Emit periodic flushed plain-text status lines (`[progress] done/total (pct%) | ok=X fail=Y | rate=Z/min | avg=Ts/img | ETA=Hh Mm`) whenever running non-interactively (and use `uv run python -u ...`).

## Mandatory Optimization Regression Gate

Before resuming any production batch after a performance refactor:

1. **Unit Tests**: `uv run pytest` must pass 100% (including single-GPU-thread invariants, prefetch/GPU error isolation, and non-TTY progress tests).
2. **Quality Parity**: Compare newly generated WebMs (written to a temp dir, never overwriting `library/`) against pre-optimization baseline WebMs on representative stickers: verify 100% `ffprobe` compliance, comparable file sizes, and high frame-level RGB/Alpha PSNR & low MAE.
3. **Live Utilization Check**: Confirm steady GPU duty cycle via `nvidia-smi` (no multi-second 1–3% idle troughs) and peak VRAM safely below WDDM spill limits.

## References

- Empirical RTX 4060 benchmark matrix & rationale: `docs/adr/0003-gpu-pipeline-throughput-optimization.md`
