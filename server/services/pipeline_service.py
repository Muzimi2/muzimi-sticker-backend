"""5-stage pipeline handler registration for `JobManager`.

Heavy stage modules (`collect`, `convert`, `pack`, `draft`) are imported lazily
inside each handler so backend startup and `--export-openapi` stay fast without
loading PyTorch/CUDA upfront, and test monkeypatches on stage modules take
effect cleanly at call time.
"""

from __future__ import annotations

from collections import defaultdict
import os
from pathlib import Path
import threading
from typing import Any

from server.config import BackendSettings
from server.db import (
    add_review_event,
    connect_backend_db,
    get_channel_post_row,
    update_channel_post_review_state,
    write_tx,
)
from server.jobs import JobCancelledError, JobManager, ProgressCallback


def _check_cancel(cancel_event: threading.Event) -> None:
    if cancel_event.is_set():
        raise JobCancelledError("Job cancelled by user request.")


def register_pipeline_handlers(job_manager: JobManager, settings: BackendSettings) -> None:
    """Register all 5-stage pipeline, pack sync, and preview rebuild handlers."""

    # -----------------------------------------------------------------------
    # Stage 1: Collect
    # -----------------------------------------------------------------------

    def handle_collect_fetch_metadata(
        params: dict[str, Any],
        progress_cb: ProgressCallback,
        cancel_event: threading.Event,
    ) -> dict[str, Any]:
        from collect import touhou_crawler

        extra = params.get("extra_args") or {}
        from_json = Path(extra["from_json"]) if extra.get("from_json") else None
        save_json = Path(extra["save_json"]) if extra.get("save_json") else None
        delay = float(extra.get("delay", 0.35))
        return touhou_crawler.fetch_metadata(
            db_path=settings.catalog_db,
            from_json=from_json,
            save_json=save_json,
            delay=delay,
            progress_cb=progress_cb,
            cancel_event=cancel_event,
        )

    def handle_collect_download(
        params: dict[str, Any],
        progress_cb: ProgressCallback,
        cancel_event: threading.Event,
    ) -> dict[str, Any]:
        from collect import touhou_crawler

        extra = params.get("extra_args") or {}
        staging_dir = Path(extra["staging_dir"]) if extra.get("staging_dir") else None
        artist_id = int(extra["artist_id"]) if extra.get("artist_id") is not None else None
        exclude_artist_id = (
            int(extra["exclude_artist_id"]) if extra.get("exclude_artist_id") is not None else None
        )
        workers = int(extra.get("workers", 8))
        return touhou_crawler.download_stickers(
            db_path=settings.catalog_db,
            staging_dir=staging_dir,
            artist_id=artist_id,
            exclude_artist_id=exclude_artist_id,
            workers=workers,
            limit=params.get("limit"),
            progress_cb=progress_cb,
            cancel_event=cancel_event,
            show_progress=False,
        )

    def handle_collect_organize(
        params: dict[str, Any],
        progress_cb: ProgressCallback,
        cancel_event: threading.Event,
    ) -> dict[str, Any]:
        from collect import touhou_crawler

        extra = params.get("extra_args") or {}
        artist_id = int(extra["artist_id"]) if extra.get("artist_id") is not None else None
        return touhou_crawler.organize_stickers(
            db_path=settings.catalog_db,
            artist_id=artist_id,
            keep_duplicates=bool(extra.get("keep_duplicates", False)),
            prune_empty=bool(extra.get("prune_empty", False)),
            progress_cb=progress_cb,
            cancel_event=cancel_event,
        )

    def handle_collect_classify_haruya(
        params: dict[str, Any],
        progress_cb: ProgressCallback,
        cancel_event: threading.Event,
    ) -> dict[str, Any]:
        from collect import classify_haruya

        _check_cancel(cancel_event)
        extra = params.get("extra_args") or {}
        cache_path = Path(extra["cache_path"]) if extra.get("cache_path") else None
        sheets_dir = Path(extra["sheets_dir"]) if extra.get("sheets_dir") else None
        dry_run = bool(params.get("dry_run", False))
        progress_cb(0, 1, "Classifying 春也Haruya stickers...")
        results = classify_haruya.classify_haruya_catalog(
            db_path=settings.catalog_db,
            cache_path=cache_path,
            dry_run=dry_run,
            sheets_dir=sheets_dir,
        )
        _check_cancel(cancel_event)
        progress_cb(1, 1, f"Classified {len(results)} stickers")
        return {
            "ok": True,
            "classified": len(results),
            "dry_run": dry_run,
        }

    # -----------------------------------------------------------------------
    # Stage 2: Convert (WebM + optional GPU upscaling)
    # -----------------------------------------------------------------------

    def handle_convert(
        params: dict[str, Any],
        progress_cb: ProgressCallback,
        cancel_event: threading.Event,
    ) -> dict[str, Any]:
        import convert.convert_webm as convert_webm

        return convert_webm.run_conversion_batch(
            db_path=settings.catalog_db,
            artist=params.get("artist"),
            character=params.get("character"),
            versions=params.get("versions"),
            exclude_versions=params.get("exclude_versions"),
            sticker_ids=params.get("sticker_ids"),
            upscale=str(params.get("upscale") or "none"),
            antiflicker=str(params.get("antiflicker") or "none"),  # type: ignore[arg-type]
            alpha_mode=str(params.get("alpha_mode") or "lanczos"),  # type: ignore[arg-type]
            workers=int(params.get("workers", 4)),
            cpu_used=int(params.get("cpu_used", 2)),
            force=bool(params.get("force", False)),
            retry_failed=bool(params.get("retry_failed", False)),
            dry_run=bool(params.get("dry_run", False)),
            progress_cb=progress_cb,
            cancel_event=cancel_event,
            show_progress=False,
        )

    # -----------------------------------------------------------------------
    # Stage 3a: Tagging & Haruya GT Restore
    # -----------------------------------------------------------------------

    def handle_tag(
        params: dict[str, Any],
        progress_cb: ProgressCallback,
        cancel_event: threading.Event,
    ) -> dict[str, Any]:
        import pack.db as pack_db
        import pack.tag_stickers as tag_stickers
        import pack.vlm as pack_vlm

        _check_cancel(cancel_event)
        conn = pack_db.connect_pack_db(settings.catalog_db)
        try:
            targets = pack_db.query_packable_stickers(
                conn,
                artist=params.get("artist"),
                character=params.get("character"),
                versions=params.get("versions"),
            )
        finally:
            conn.close()

        if not targets:
            return {"ok": True, "total": 0, "tagged": 0, "skipped": 0, "failed": 0, "manifests": []}

        grouped: dict[Path, list[dict[str, Any]]] = defaultdict(list)
        for row in targets:
            wp = Path(str(row["webm_path"])).resolve()
            pack_dir = (wp.parent.parent / "pack") if wp.parent.name.lower() == "webm" else (wp.parent / "pack")
            grouped[pack_dir].append(row)

        tagger = pack_vlm.create_tagger_from_env(
            provider=params.get("provider") or "local",
            model=params.get("model"),
        )
        total_groups = len(grouped)
        agg: dict[str, Any] = {
            "ok": True,
            "total": 0,
            "tagged": 0,
            "skipped": 0,
            "failed": 0,
            "manifests": [],
        }

        for idx, (pack_dir, grp_targets) in enumerate(sorted(grouped.items()), start=1):
            _check_cancel(cancel_event)
            progress_cb(idx - 1, total_groups, f"Tagging group {idx}/{total_groups}: {pack_dir.parent.name}")
            manifest_path, stats = tag_stickers.run_tagging_pipeline(
                grp_targets,
                pack_dir=pack_dir,
                tagger=tagger,
                db_path=settings.catalog_db,
                force=bool(params.get("force", False)),
                retag_unreviewed=bool(params.get("retag_unreviewed", False)),
            )
            agg["total"] += int(stats.get("total", 0))
            agg["tagged"] += int(stats.get("tagged", 0))
            agg["skipped"] += int(stats.get("skipped", 0))
            agg["failed"] += int(stats.get("failed", 0))
            agg["manifests"].append(str(manifest_path))
            progress_cb(idx, total_groups, f"Tagged group {idx}/{total_groups}")

        return agg

    def handle_restore_haruya_gt(
        params: dict[str, Any],
        progress_cb: ProgressCallback,
        cancel_event: threading.Event,
    ) -> dict[str, Any]:
        import pack.batch_pack as batch_pack

        _check_cancel(cancel_event)
        progress_cb(0, 1, "Restoring Haruya ground-truth tags...")
        stats = batch_pack.restore_haruya_ground_truth(
            db_path=settings.catalog_db,
            overwrite_reviewed=bool(params.get("force", False)),
        )
        progress_cb(1, 1, f"Restored {stats.get('updated', 0)} Haruya GT rows")
        return {"ok": True, **stats}

    # -----------------------------------------------------------------------
    # Stage 3b: Pack Planning & Bot API Sync
    # -----------------------------------------------------------------------

    def handle_pack_plan(
        params: dict[str, Any],
        progress_cb: ProgressCallback,
        cancel_event: threading.Event,
    ) -> dict[str, Any]:
        import pack.batch_pack as batch_pack
        import pack.vlm as pack_vlm

        _check_cancel(cancel_event)
        dry_run = bool(params.get("dry_run", False))
        auto_tag = bool(params.get("auto_tag", False))
        tagger = (
            pack_vlm.create_tagger_from_env(provider=params.get("provider") or "local")
            if auto_tag and not dry_run
            else None
        )
        progress_cb(0, 1, "Planning sticker packs...")
        res = batch_pack.plan_batch_packs(
            db_path=settings.catalog_db,
            library_root=settings.library_root,
            artist=params.get("artist"),
            character=params.get("character"),
            versions=params.get("versions"),
            work_minor=params.get("work_minor"),
            auto_tag=auto_tag,
            tagger=tagger,
            clean_stale=bool(params.get("clean_stale", False)),
            dry_run=dry_run,
        )
        _check_cancel(cancel_event)
        stats = res.get("stats") or {}
        progress_cb(1, 1, f"Planned {stats.get('packs', 0)} pack(s)")
        return {"ok": True, "stats": stats, "pack_count": len(res.get("packs") or [])}

    def handle_pack_sync(
        params: dict[str, Any],
        progress_cb: ProgressCallback,
        cancel_event: threading.Event,
    ) -> dict[str, Any]:
        import pack.upload_tg as upload_tg
        from shared.tg_client import TelegramStickerBotClient

        _check_cancel(cancel_event)
        manifest_raw = params.get("manifest_path")
        manifest_paths = (
            [Path(manifest_raw)]
            if manifest_raw
            else [Path(p) for p in (params.get("manifest_paths") or [])]
        )
        if not manifest_paths:
            raise ValueError("pack/sync_packs job requires 'manifest_path' or 'manifest_paths'.")

        execute = bool(params.get("execute", False))
        if execute:
            from server.services.pack_service import execute_approved_sync

            return execute_approved_sync(settings, params, progress_cb, cancel_event)

        token = os.environ.get("TG_BOT_TOKEN", "").strip()
        owner_raw = params.get("owner_user_id") or os.environ.get("TG_OWNER_USER_ID") or "0"
        try:
            owner_id = int(owner_raw)
        except (TypeError, ValueError):
            owner_id = 0

        client = TelegramStickerBotClient(token) if (execute and token) else None
        results: list[dict[str, Any]] = []
        total = len(manifest_paths)
        all_ok = True

        for idx, mpath in enumerate(manifest_paths, start=1):
            _check_cancel(cancel_event)
            progress_cb(idx - 1, total, f"Syncing pack {idx}/{total}: {mpath.parent.name}")
            res = upload_tg.sync_manifest_to_telegram(
                mpath,
                client=client,
                owner_user_id=owner_id if owner_id > 0 else None,
                bot_username=params.get("bot_username"),
                db_path=settings.catalog_db,
                execute=execute,
                sync_updates=bool(params.get("sync_updates", True)),
                upload_thumbnail=bool(params.get("upload_thumbnail", False)),
                require_reviewed=bool(params.get("require_reviewed", False)),
                skip_ffprobe=bool(params.get("skip_ffprobe", False)),
            )
            results.append(res)
            if not res.get("ok"):
                all_ok = False
            progress_cb(idx, total, f"Synced pack {idx}/{total} (ok={res.get('ok')})")

        return {"ok": all_ok, "execute": execute, "results": results}

    # -----------------------------------------------------------------------
    # Stage 4: Draft Build & Single-Draft Preview Rebuild
    # -----------------------------------------------------------------------

    def handle_draft_build(
        params: dict[str, Any],
        progress_cb: ProgressCallback,
        cancel_event: threading.Event,
    ) -> dict[str, Any]:
        import draft.publish as draft_publish

        return draft_publish.build_channel_drafts(
            library_root=settings.library_root,
            db_path=settings.catalog_db,
            artist=params.get("artist"),
            character=params.get("character"),
            versions=params.get("versions"),
            mode=str(params.get("mode") or "per-pack"),
            channel_id=str(params.get("channel_id") or settings.tg_channel_id),
            max_tiles=params.get("max_tiles", 20),
            with_animated=bool(params.get("with_animated", True)),
            animated_fps=int(params.get("animated_fps", 15)),
            animated_duration_s=float(params.get("animated_duration_s", 3.0)),
            clean_stale=bool(params.get("clean_stale", False)),
            dry_run=bool(params.get("dry_run", False)),
            progress_cb=progress_cb,
            cancel_event=cancel_event,
        )

    def handle_draft_rebuild_preview(
        params: dict[str, Any],
        progress_cb: ProgressCallback,
        cancel_event: threading.Event,
    ) -> dict[str, Any]:
        import draft.publish as draft_publish

        _check_cancel(cancel_event)
        draft_key = str(params.get("draft_key") or "").strip()
        if not draft_key:
            raise ValueError("draft/rebuild_preview requires 'draft_key'.")

        conn = connect_backend_db(settings.catalog_db)
        try:
            result = draft_publish.rebuild_single_draft_preview(
                conn,
                draft_key,
                max_tiles=params.get("max_tiles", 20),
                with_animated=bool(params.get("with_animated", True)),
                animated_fps=int(params.get("fps", params.get("animated_fps", 15))),
                animated_duration_s=float(
                    params.get("duration_s", params.get("animated_duration_s", 3.0))
                ),
                pinned_item_keys=params.get("pinned_item_keys"),
                excluded_item_keys=params.get("excluded_item_keys"),
                channel_id=params.get("channel_id") or settings.tg_channel_id,
                progress_cb=progress_cb,
                cancel_event=cancel_event,
                commit=True,
            )
        finally:
            conn.close()

        if result.get("cancelled"):
            raise JobCancelledError(f"Preview rebuild cancelled for {draft_key}")

        with write_tx(settings.catalog_db) as tx_conn:
            post = get_channel_post_row(tx_conn, draft_key)
            if post is not None:
                prev_status = str(post.get("status") or "draft")
                next_status = "pending_review" if prev_status == "revising" else prev_status
                update_channel_post_review_state(
                    tx_conn,
                    draft_key,
                    status=next_status,
                    is_stale=False,
                    stale_reason="",
                    preview_config=result.get("preview_config"),
                )
                add_review_event(
                    tx_conn,
                    draft_key=draft_key,
                    event_type="preview_rebuilt",
                    from_status=prev_status,
                    to_status=next_status,
                    scope="preview",
                    actor=str(params.get("actor") or "system"),
                    payload={
                        "tile_count": result.get("tile_count", 0),
                        "with_animated": bool(params.get("with_animated", True)),
                    },
                )
        return result

    # Register every handler on JobManager
    job_manager.register_handler("collect", "fetch-metadata", handle_collect_fetch_metadata)
    job_manager.register_handler("collect", "download", handle_collect_download)
    job_manager.register_handler("collect", "organize", handle_collect_organize)
    job_manager.register_handler("collect", "classify-haruya", handle_collect_classify_haruya)
    job_manager.register_handler("convert", "convert", handle_convert)
    job_manager.register_handler("tag", "tag", handle_tag)
    job_manager.register_handler("tag", "restore-haruya-gt", handle_restore_haruya_gt)
    job_manager.register_handler("pack", "plan", handle_pack_plan)
    job_manager.register_handler("pack", "sync_packs", handle_pack_sync)
    job_manager.register_handler("draft", "build", handle_draft_build)
    job_manager.register_handler("draft", "rebuild_preview", handle_draft_rebuild_preview)

    # Local batch workflow orchestration shares the persistent JobManager lifecycle.
    from server.workflow import register_workflow_handler

    register_workflow_handler(job_manager, settings)
