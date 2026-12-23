"""Batch CLI for converting collected GIF stickers to Telegram-compliant WebM (VP9)."""

from __future__ import annotations

import argparse
from collections import Counter
from collections.abc import Callable, Iterator
from concurrent.futures import ThreadPoolExecutor, as_completed
import gc
import json
from pathlib import Path
import queue
import threading
import time
from typing import Any

from rich.console import Console
from rich.progress import (
    BarColumn,
    MofNCompleteColumn,
    Progress,
    SpinnerColumn,
    TextColumn,
    TimeElapsedColumn,
    TimeRemainingColumn,
)
from rich.table import Table

from convert.antiflicker import (
    ANTIFLICKER_MODES,
    AntiflickerMode,
    apply_hybrid_mc_upscale,
    format_upscale_model_tag,
)
from convert.db import (
    connect_convert_db,
    derive_webm_output_path,
    query_conversion_targets,
    record_conversion_failure,
    record_conversion_success,
)
from shared.ffmpeg import (
    TELEGRAM_EMOJI_SIDE,
    TELEGRAM_MAX_BYTES,
    TELEGRAM_STICKER_SIDE,
    find_binary,
)
from convert.gif_frames import DecodedGif, decode_gif
from convert.upscaler import (
    MODELS_DIR,
    MODEL_SPECS,
    AlphaScaleMode,
    GpuUpscaler,
    PreparedUpscaleInput,
    UpscaledFramesPayload,
    finalize_upscaled_gif,
    prepare_gif_for_upscale,
    run_gpu_upscale_prepared,
    upscale_decoded_gif,
)
from convert.vp9_encoder import EncodeResult, convert_gif_to_webm
from shared.paths import CATALOG_DB

console = Console()

ConversionItem = tuple[dict[str, Any], Path, Path]
ConversionOutcome = tuple[dict[str, Any], Path, Path, EncodeResult | None, str]
ProgressCallback = Callable[[int, int, str], None]


def should_skip_converted(
    row: dict[str, Any],
    out_path: Path,
    *,
    requested_model: str,
    force: bool = False,
) -> bool:
    """Return True if sticker is already done with the requested upscale model and output exists."""
    if force:
        return False
    if row.get("conv_status") != "done":
        return False
    if not out_path.is_file():
        return False
    recorded_model = str(row.get("conv_upscale_model") or "")
    return recorded_model == requested_model


def _select_diverse_sample(rows: list[dict[str, Any]], limit: int) -> list[dict[str, Any]]:
    """Pick a diverse sample covering >3s clips, 498px edge cases, 25fps, 30/60ms mixed, and multiple versions."""
    if len(rows) <= limit:
        return rows

    chosen: list[dict[str, Any]] = []
    chosen_ids: set[int] = set()

    def _add(row: dict[str, Any]) -> None:
        sid = int(row["sticker_id"])
        if sid not in chosen_ids and len(chosen) < limit:
            chosen.append(row)
            chosen_ids.add(sid)

    # 1. Include up to 2 long (>3s) clips (e.g. Christmas 3.84s)
    long_rows = []
    for r in rows:
        durs = json.loads(r.get("durations_json") or "[]")
        if sum(durs) / 1000.0 > 3.0:
            long_rows.append(r)
    for r in long_rows[:2]:
        _add(r)

    # 2. Include 1 non-500px edge case (e.g. 498x498)
    for r in rows:
        if (r["width"], r["height"]) != (500, 500):
            _add(r)
            break

    # 3. Include 2 uniform 40ms (25fps) high-frame clips
    added_40 = 0
    for r in rows:
        durs = json.loads(r.get("durations_json") or "[]")
        if durs and set(durs) == {40} and r["n_frames"] >= 36:
            _add(r)
            added_40 += 1
            if added_40 >= 2:
                break

    # 4. Fill remaining across distinct versions
    seen_vers: set[str] = {str(r.get("version") or "") for r in chosen}
    for r in rows:
        ver = str(r.get("version") or "")
        if ver not in seen_vers:
            _add(r)
            seen_vers.add(ver)
            if len(chosen) >= limit:
                break

    for r in rows:
        _add(r)
        if len(chosen) >= limit:
            break

    return chosen


def _build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Convert collected GIF stickers to Telegram-compliant VP9 WebM.")
    p.add_argument("--artist", default="春也Haruya", help="Filter by artist_name (pass '' for all artists)")
    p.add_argument("--version", action="append", dest="versions", help="Only include specific version(s) (repeatable)")
    p.add_argument(
        "--exclude-version",
        action="append",
        dest="exclude_versions",
        help="Exclude specific version(s) (repeatable)",
    )
    p.add_argument("--character", help="Filter by character_name")
    p.add_argument("--sticker-ids", help="Comma-separated sticker IDs to convert")
    p.add_argument("--min-side", type=int, help="Only include stickers with max(w,h) >= N")
    p.add_argument("--max-side", type=int, help="Only include stickers with max(w,h) <= N")
    p.add_argument("--sample", type=int, default=0, help="Convert only a diverse sample of N stickers")
    p.add_argument(
        "--upscale",
        default="none",
        choices=["none", *MODEL_SPECS.keys()],
        help="GPU anime upscaling model key from convert.upscaler.MODEL_SPECS, or 'none' (default: none)",
    )
    p.add_argument(
        "--antiflicker",
        default="none",
        choices=list(ANTIFLICKER_MODES),
        help="Temporal anti-flicker pipeline when --upscale is enabled (default: none)",
    )
    p.add_argument(
        "--alpha-mode",
        default="lanczos",
        choices=["lanczos", "nn"],
        help="Alpha channel upscaling strategy when --upscale is enabled (default: lanczos)",
    )
    p.add_argument("--workers", type=int, default=4, help="Parallel FFmpeg worker threads (default: 4)")
    p.add_argument("--cpu-used", type=int, default=2, help="VP9 pass-2 cpu-used speed/quality tradeoff (0-5, default: 2)")
    p.add_argument("--force", action="store_true", help="Re-encode even if already done and output exists")
    p.add_argument("--retry-failed", action="store_true", help="Only re-run stickers previously marked failed")
    p.add_argument("--custom-emoji", action="store_true", help="Encode as 100x100 Telegram Custom Emoji")
    p.add_argument("--db", type=Path, default=CATALOG_DB, help="Path to catalog.sqlite")
    p.add_argument("--dry-run", action="store_true", help="List matched counts without encoding")
    return p


def _iter_cpu_results(
    pending: list[ConversionItem],
    *,
    workers: int,
    custom_emoji: bool,
    cpu_used: int,
    ffmpeg_bin: str,
    ffprobe_bin: str,
    cancel_event: threading.Event | None = None,
) -> Iterator[ConversionOutcome]:
    """Encode pending GIFs directly on CPU threads without neural upscaling."""

    def _job(item: ConversionItem) -> ConversionOutcome | None:
        if cancel_event is not None and cancel_event.is_set():
            return None
        row, raw_path, out_path = item
        try:
            res = convert_gif_to_webm(
                raw_path,
                out_path,
                custom_emoji=custom_emoji,
                cpu_used=cpu_used,
                ffmpeg_bin=ffmpeg_bin,
                ffprobe_bin=ffprobe_bin,
            )
            return row, raw_path, out_path, res, ""
        except Exception as exc:  # noqa: BLE001
            return row, raw_path, out_path, None, str(exc)

    n_workers = max(1, min(workers, len(pending)))
    with ThreadPoolExecutor(max_workers=n_workers) as pool:
        futures = [pool.submit(_job, item) for item in pending]
        for fut in as_completed(futures):
            if cancel_event is not None and cancel_event.is_set():
                for pending_fut in futures:
                    pending_fut.cancel()
                break
            outcome = fut.result()
            if outcome is not None:
                yield outcome


def _format_progress_line(
    done_n: int,
    total_n: int,
    *,
    succeeded: int,
    failed: int,
    elapsed_s: float,
) -> str:
    """Format a flushed single-line non-TTY progress status message."""
    pct = (100.0 * done_n / total_n) if total_n > 0 else 100.0
    elapsed_safe = max(elapsed_s, 1e-6)
    rate_per_s = done_n / elapsed_safe
    rate_per_min = rate_per_s * 60.0
    avg_s = (elapsed_safe / done_n) if done_n > 0 else 0.0
    remaining_s = max(0.0, (total_n - done_n) / max(rate_per_s, 1e-9)) if done_n > 0 else 0.0
    eta_total_min = int(round(remaining_s / 60.0))
    eta_h, eta_m = divmod(eta_total_min, 60)
    return (
        f"[progress] {done_n}/{total_n} ({pct:.1f}%) | "
        f"ok={succeeded} fail={failed} | "
        f"rate={rate_per_min:.1f}/min | avg={avg_s:.2f}s/img | "
        f"ETA={eta_h}h {eta_m:02d}m"
    )


def _iter_upscaled_results(
    pending: list[ConversionItem],
    *,
    weight_path: Path,
    alpha_mode: AlphaScaleMode,
    antiflicker: AntiflickerMode = "none",
    workers: int,
    custom_emoji: bool,
    cpu_used: int,
    ffmpeg_bin: str,
    ffprobe_bin: str,
    upscaler_factory: Callable[[Path], Any] | None = None,
    queue_maxsize: int | None = None,
    prefetch_workers: int | None = None,
    prefetch_maxsize: int | None = None,
) -> Iterator[ConversionOutcome]:
    """3-stage pipeline: CPU prefetch (decode+dedup+bleed) -> 1 resident GPU thread -> N CPU VP9 workers."""
    if not pending:
        return

    n_workers = max(1, min(workers, len(pending)))
    n_prefetch = max(1, min(prefetch_workers if prefetch_workers is not None else 2, len(pending)))
    work_maxsize = max(1, queue_maxsize if queue_maxsize is not None else max(1, workers) * 2)
    pref_maxsize = max(1, prefetch_maxsize if prefetch_maxsize is not None else max(2, n_prefetch + 1))

    prefetch_queue: queue.Queue[
        tuple[dict[str, Any], Path, Path, PreparedUpscaleInput | DecodedGif | None, str] | None
    ] = queue.Queue(maxsize=pref_maxsize)
    work_queue: queue.Queue[
        tuple[dict[str, Any], Path, Path, UpscaledFramesPayload | DecodedGif | None, str] | None
    ] = queue.Queue(maxsize=work_maxsize)
    result_queue: queue.Queue[ConversionOutcome | None] = queue.Queue()

    stop_event = threading.Event()
    prefetch_stop = threading.Event()
    producer_error: list[BaseException] = []
    factory = upscaler_factory or GpuUpscaler
    prefetchers: list[threading.Thread] = []
    consumers: list[threading.Thread] = []
    target_side = TELEGRAM_EMOJI_SIDE if custom_emoji else TELEGRAM_STICKER_SIDE

    pending_iter = iter(pending)
    pending_lock = threading.Lock()

    def _put_prefetch(
        payload: tuple[dict[str, Any], Path, Path, PreparedUpscaleInput | DecodedGif | None, str],
    ) -> bool:
        while not (stop_event.is_set() or prefetch_stop.is_set()):
            try:
                prefetch_queue.put(payload, timeout=0.1)
                return True
            except queue.Full:
                continue
        return False

    def _put_work(
        payload: tuple[dict[str, Any], Path, Path, UpscaledFramesPayload | DecodedGif | None, str],
    ) -> bool:
        while not stop_event.is_set():
            try:
                work_queue.put(payload, timeout=0.2)
                return True
            except queue.Full:
                continue
        return False

    def _prefetcher() -> None:
        try:
            while not (stop_event.is_set() or prefetch_stop.is_set()):
                with pending_lock:
                    item = next(pending_iter, None)
                if item is None:
                    break
                row, raw_path, out_path = item
                try:
                    decoded = decode_gif(raw_path)
                    if antiflicker == "hybrid_mc":
                        prepared: PreparedUpscaleInput | DecodedGif = decoded
                    else:
                        prepared = prepare_gif_for_upscale(decoded, custom_emoji=custom_emoji)
                        del decoded
                    if not _put_prefetch((row, raw_path, out_path, prepared, "")):
                        del prepared
                        break
                except Exception as exc:  # noqa: BLE001
                    if not _put_prefetch((row, raw_path, out_path, None, f"GPU upscale failed: {exc}")):
                        break
        finally:
            while not (stop_event.is_set() or prefetch_stop.is_set()):
                try:
                    prefetch_queue.put(None, timeout=0.1)
                    break
                except queue.Full:
                    continue

    def _producer() -> None:
        upscaler: Any | None = None
        try:
            upscaler = factory(weight_path)
            finished_prefetchers = 0
            while finished_prefetchers < n_prefetch:
                if stop_event.is_set():
                    break
                try:
                    pref_packet = prefetch_queue.get(timeout=0.2)
                except queue.Empty:
                    if not any(t.is_alive() for t in prefetchers):
                        break
                    continue
                try:
                    if pref_packet is None:
                        finished_prefetchers += 1
                        continue
                    row, raw_path, out_path, prepared, pre_err = pref_packet
                    if pre_err or prepared is None:
                        if not _put_work((row, raw_path, out_path, None, pre_err or "Missing prefetched frames")):
                            break
                        continue
                    try:
                        if antiflicker == "hybrid_mc":
                            assert isinstance(prepared, DecodedGif)
                            work_data: UpscaledFramesPayload | DecodedGif = apply_hybrid_mc_upscale(
                                prepared,
                                upscaler,
                                target_size=target_side,
                                alpha_mode=alpha_mode,
                            )
                        else:
                            assert isinstance(prepared, PreparedUpscaleInput)
                            work_data = run_gpu_upscale_prepared(
                                prepared,
                                upscaler,
                                alpha_mode=alpha_mode,
                            )
                        del prepared
                        if not _put_work((row, raw_path, out_path, work_data, "")):
                            del work_data
                            break
                    except Exception as exc:  # noqa: BLE001
                        if not _put_work((row, raw_path, out_path, None, f"GPU upscale failed: {exc}")):
                            break
                finally:
                    prefetch_queue.task_done()
        except BaseException as exc:  # noqa: BLE001
            producer_error.append(exc)
        finally:
            prefetch_stop.set()
            if upscaler is not None:
                try:
                    upscaler.close()
                finally:
                    upscaler = None
                    gc.collect()
            for _ in range(n_workers):
                while True:
                    try:
                        work_queue.put(None, timeout=0.2)
                        break
                    except queue.Full:
                        if not any(t.is_alive() for t in consumers):
                            break

    def _consumer() -> None:
        try:
            while True:
                try:
                    packet = work_queue.get(timeout=0.2)
                except queue.Empty:
                    if stop_event.is_set() and not producer.is_alive():
                        return
                    continue
                try:
                    if packet is None:
                        return
                    row, raw_path, out_path, work_data, pre_err = packet
                    if pre_err or work_data is None:
                        result_queue.put((row, raw_path, out_path, None, pre_err or "Missing upscaled frames"))
                        continue
                    upscaled: DecodedGif | None = None
                    try:
                        upscaled = (
                            finalize_upscaled_gif(work_data)
                            if isinstance(work_data, UpscaledFramesPayload)
                            else work_data
                        )
                        work_data = None
                        res = convert_gif_to_webm(
                            raw_path,
                            out_path,
                            custom_emoji=custom_emoji,
                            cpu_used=cpu_used,
                            ffmpeg_bin=ffmpeg_bin,
                            ffprobe_bin=ffprobe_bin,
                            decoded=upscaled,
                        )
                        result_queue.put((row, raw_path, out_path, res, ""))
                    except Exception as exc:  # noqa: BLE001
                        result_queue.put((row, raw_path, out_path, None, str(exc)))
                    finally:
                        work_data = None
                        upscaled = None
                finally:
                    work_queue.task_done()
        finally:
            result_queue.put(None)

    producer = threading.Thread(target=_producer, name="gpu-upscaler", daemon=True)
    for idx in range(n_workers):
        t = threading.Thread(target=_consumer, name=f"vp9-worker-{idx}", daemon=True)
        consumers.append(t)
        t.start()
    for idx in range(n_prefetch):
        pt = threading.Thread(target=_prefetcher, name=f"cpu-prefetch-{idx}", daemon=True)
        prefetchers.append(pt)
        pt.start()
    producer.start()

    try:
        finished_consumers = 0
        while finished_consumers < n_workers:
            outcome = result_queue.get()
            if outcome is None:
                finished_consumers += 1
                continue
            yield outcome
    finally:
        stop_event.set()
        prefetch_stop.set()
        # Drain bounded queues so prefetchers and GPU producer can never block on put if consumer aborted early
        while any(t.is_alive() for t in prefetchers) or producer.is_alive():
            drained = False
            try:
                item = work_queue.get_nowait()
                work_queue.task_done()
                del item
                drained = True
            except queue.Empty:
                pass
            try:
                pitem = prefetch_queue.get_nowait()
                prefetch_queue.task_done()
                del pitem
                drained = True
            except queue.Empty:
                pass
            if not drained:
                producer.join(timeout=0.05)
                for pt in prefetchers:
                    pt.join(timeout=0.05)
        for pt in prefetchers:
            pt.join()
        producer.join()
        for t in consumers:
            t.join()

    if producer_error:
        raise producer_error[0]


def run_conversion_batch(
    *,
    db_path: Path = CATALOG_DB,
    artist: str | None = None,
    versions: list[str] | None = None,
    exclude_versions: list[str] | None = None,
    character: str | None = None,
    sticker_ids: list[int] | None = None,
    min_side: int | None = None,
    max_side: int | None = None,
    sample: int = 0,
    upscale: str = "none",
    antiflicker: AntiflickerMode = "none",
    alpha_mode: AlphaScaleMode = "lanczos",
    workers: int = 4,
    cpu_used: int = 2,
    force: bool = False,
    retry_failed: bool = False,
    custom_emoji: bool = False,
    dry_run: bool = False,
    progress_cb: ProgressCallback | None = None,
    cancel_event: threading.Event | None = None,
    ffmpeg_bin: str | None = None,
    ffprobe_bin: str | None = None,
    show_progress: bool = False,
) -> dict[str, Any]:
    """Run batch GIF-to-WebM conversion as a callable library function with progress & cancellation."""
    if antiflicker != "none" and upscale == "none":
        raise ValueError(f"antiflicker={antiflicker!r} requires upscale != 'none'")
    if upscale != "none" and upscale not in MODEL_SPECS:
        raise ValueError(f"Unknown upscale model key: {upscale!r}")

    resolved_ffmpeg = ffmpeg_bin or find_binary("ffmpeg")
    resolved_ffprobe = ffprobe_bin or find_binary("ffprobe")

    upscale_key = "" if upscale == "none" else str(upscale)
    requested_model_tag = format_upscale_model_tag(upscale, antiflicker)
    use_upscale = bool(upscale_key)

    conn = connect_convert_db(Path(db_path))
    try:
        artist_filter = artist if artist else None
        rows = query_conversion_targets(
            conn,
            artist=artist_filter,
            versions=versions,
            exclude_versions=exclude_versions,
            character=character,
            sticker_ids=sticker_ids,
            min_side=min_side,
            max_side=max_side,
            only_failed=retry_failed,
        )

        if sample > 0:
            rows = _select_diverse_sample(rows, sample)

        pending: list[ConversionItem] = []
        skipped_done = 0
        upgrading = 0
        for r in rows:
            raw_path = Path(r["local_path"])
            out_path = derive_webm_output_path(raw_path)
            if should_skip_converted(r, out_path, requested_model=requested_model_tag, force=force):
                skipped_done += 1
                continue
            if not force and r.get("conv_status") == "done" and out_path.is_file():
                upgrading += 1
            pending.append((r, raw_path, out_path))

        ver_counts = Counter(r.get("version") or "(无版本)" for r, _, _ in pending)
        if dry_run or not pending:
            if progress_cb is not None:
                progress_cb(0, len(pending), "Dry-run complete" if dry_run else "No stickers pending conversion")
            return {
                "ok": True,
                "cancelled": False,
                "dry_run": dry_run,
                "matched": len(rows),
                "skipped": skipped_done,
                "pending": len(pending),
                "upgrading": upgrading,
                "succeeded": 0,
                "failed": 0,
                "upscale_model": requested_model_tag,
                "alpha_mode": alpha_mode,
                "elapsed_s": 0.0,
                "version_counts": dict(ver_counts),
                "strategies": {},
                "size_stats": {},
                "failures": [],
            }

        t0 = time.perf_counter()
        succeeded = 0
        failed = 0
        cancelled = False
        sizes: list[int] = []
        strategies: Counter[str] = Counter()
        failures: list[tuple[int, str]] = []

        if use_upscale:
            weight_path = MODELS_DIR / MODEL_SPECS[upscale_key].filename
            result_iter = _iter_upscaled_results(
                pending,
                weight_path=weight_path,
                alpha_mode=alpha_mode,
                antiflicker=antiflicker,
                workers=workers,
                custom_emoji=custom_emoji,
                cpu_used=cpu_used,
                ffmpeg_bin=resolved_ffmpeg,
                ffprobe_bin=resolved_ffprobe,
            )
            progress_label = f"GPU 超分 ({requested_model_tag}) + WebM (VP9)"
        else:
            result_iter = _iter_cpu_results(
                pending,
                workers=workers,
                custom_emoji=custom_emoji,
                cpu_used=cpu_used,
                ffmpeg_bin=resolved_ffmpeg,
                ffprobe_bin=resolved_ffprobe,
                cancel_event=cancel_event,
            )
            progress_label = "转换 WebM (VP9)"

        progress = Progress(
            SpinnerColumn(),
            TextColumn("[progress.description]{task.description}"),
            BarColumn(),
            MofNCompleteColumn(),
            TimeElapsedColumn(),
            TimeRemainingColumn(),
            console=console,
            disable=(not show_progress) or (not console.is_terminal),
        )

        last_progress_log = t0
        with progress:
            task_id = progress.add_task(progress_label, total=len(pending))
            batch_dirty = 0
            try:
                for row, raw_path, out_path, res, err in result_iter:
                    sid = int(row["sticker_id"])
                    if res is not None:
                        record_conversion_success(
                            conn,
                            sid,
                            res,
                            upscaled=use_upscale,
                            upscale_model=requested_model_tag,
                        )
                        succeeded += 1
                        sizes.append(res.file_size)
                        strategies[res.strategy] += 1
                    else:
                        record_conversion_failure(conn, sid, raw_path, out_path, err)
                        failed += 1
                        failures.append((sid, err))
                    batch_dirty += 1
                    done_n = succeeded + failed
                    committed = False
                    if batch_dirty >= 20:
                        conn.commit()
                        batch_dirty = 0
                        committed = True
                    now = time.perf_counter()
                    if progress_cb is not None:
                        progress_cb(
                            done_n,
                            len(pending),
                            f"Converted {done_n}/{len(pending)} (ok={succeeded}, fail={failed})",
                        )
                    if show_progress and not console.is_terminal:
                        if committed or (now - last_progress_log) >= 30.0 or done_n == len(pending):
                            print(
                                _format_progress_line(
                                    done_n,
                                    len(pending),
                                    succeeded=succeeded,
                                    failed=failed,
                                    elapsed_s=now - t0,
                                ),
                                flush=True,
                            )
                            last_progress_log = now
                    progress.advance(task_id)
                    if cancel_event is not None and cancel_event.is_set():
                        cancelled = True
                        break
            finally:
                close_fn = getattr(result_iter, "close", None)
                if callable(close_fn):
                    close_fn()
                conn.commit()

        elapsed_s = time.perf_counter() - t0
        assert all(sz <= TELEGRAM_MAX_BYTES for sz in sizes), "Output exceeded 256 KiB limit!"

        size_stats: dict[str, Any] = {}
        if sizes:
            size_stats = {
                "min_bytes": min(sizes),
                "avg_bytes": int(round(sum(sizes) / len(sizes))),
                "max_bytes": max(sizes),
            }

        return {
            "ok": failed == 0 and not cancelled,
            "cancelled": cancelled,
            "dry_run": False,
            "matched": len(rows),
            "skipped": skipped_done,
            "pending": len(pending),
            "upgrading": upgrading,
            "succeeded": succeeded,
            "failed": failed,
            "upscale_model": requested_model_tag,
            "alpha_mode": alpha_mode,
            "elapsed_s": round(elapsed_s, 3),
            "version_counts": dict(ver_counts),
            "strategies": dict(strategies),
            "size_stats": size_stats,
            "failures": [{"sticker_id": sid, "error": err} for sid, err in failures],
        }
    finally:
        conn.close()


def main(argv: list[str] | None = None) -> int:
    parser = _build_parser()
    args = parser.parse_args(argv)
    if args.antiflicker != "none" and args.upscale == "none":
        parser.error(f"--antiflicker {args.antiflicker} requires --upscale <model_key> (cannot be 'none')")

    sticker_ids: list[int] | None = None
    if args.sticker_ids:
        sticker_ids = [int(x.strip()) for x in args.sticker_ids.split(",") if x.strip()]

    res = run_conversion_batch(
        db_path=args.db,
        artist=args.artist if args.artist else None,
        versions=args.versions,
        exclude_versions=args.exclude_versions,
        character=args.character,
        sticker_ids=sticker_ids,
        min_side=args.min_side,
        max_side=args.max_side,
        sample=args.sample,
        upscale=args.upscale,
        antiflicker=args.antiflicker,
        alpha_mode=args.alpha_mode,
        workers=args.workers,
        cpu_used=args.cpu_used,
        force=args.force,
        retry_failed=args.retry_failed,
        custom_emoji=args.custom_emoji,
        dry_run=args.dry_run,
        show_progress=True,
    )

    upscale_label = (
        f"{res['upscale_model']} (alpha={res['alpha_mode']})"
        if res["upscale_model"]
        else "none (Lanczos)"
    )
    upgrade_note = f" (含模型升级重转: [yellow]{res['upgrading']}[/yellow])" if res["upgrading"] else ""
    console.print(
        f"匹配素材: [bold]{res['matched']}[/bold] | 已完成跳过: [green]{res['skipped']}[/green] | "
        f"本次待转换: [cyan]{res['pending']}[/cyan]{upgrade_note} | 超分: [magenta]{upscale_label}[/magenta]"
    )
    if args.dry_run:
        for ver, cnt in Counter(res["version_counts"]).most_common():
            console.print(f"  {ver}: {cnt}")
        return 0

    if res["pending"] == 0:
        console.print("[green]没有需要转换的素材。[/green]")
        return 0

    elapsed_s = float(res["elapsed_s"])
    succeeded = int(res["succeeded"])
    failed = int(res["failed"])
    table = Table(title="WebM 转换汇总")
    table.add_column("指标", style="cyan")
    table.add_column("数值")
    table.add_row("超分配置", upscale_label)
    table.add_row("成功 / 失败", f"[green]{succeeded}[/green] / [{'red' if failed else 'green'}]{failed}[/]")
    table.add_row("总耗时 / 平均速度", f"{elapsed_s:.1f}s ({res['pending'] / max(elapsed_s, 0.01):.2f} 个/秒)")
    if res["size_stats"]:
        st = res["size_stats"]
        table.add_row(
            "体积分布 (KB)",
            f"最小 {st['min_bytes']/1024:.1f} | 平均 {st['avg_bytes']/1024:.1f} | 最大 {st['max_bytes']/1024:.1f} / 256.0",
        )
        table.add_row("策略分布", ", ".join(f"{k}={v}" for k, v in Counter(res["strategies"]).most_common()))
    console.print(table)

    if res["failures"]:
        console.print("[red]失败列表（前 10 条）：[/red]")
        for item in res["failures"][:10]:
            console.print(f"  #{item['sticker_id']}: {item['error']}")

    return 0 if failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
