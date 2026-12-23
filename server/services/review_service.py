"""A2 Draft review, revision history, preview rebuild, and human-gated publishing service."""

from __future__ import annotations

from collections import Counter
import os
from pathlib import Path
from typing import Any
from urllib.parse import quote

from fastapi import HTTPException, status

from draft.db import mark_post_failed, mark_post_published
from draft.post_copy import (
    extract_telegram_html_from_draft,
    update_telegram_html_in_draft,
)
from draft.publish import publish_channel_draft
from pack.schema import load_manifest
from server.auth import require_execute_confirmation
from server.config import BackendSettings
from server.copy_reviser import revise_copy_with_llm, validate_telegram_html
from server.db import (
    add_draft_revision,
    add_review_event,
    connect_backend_db,
    decode_channel_post_row,
    get_channel_post_row,
    get_draft_revision,
    list_draft_revisions,
    list_review_events,
    update_channel_post_review_state,
    write_tx,
)
from server.jobs import JobManager
from server.schemas import (
    DraftAIReviseRequest,
    DraftAIReviseResponse,
    DraftCopyUpdateRequest,
    DraftCopyUpdateResponse,
    DraftDetailResponse,
    DraftLinkedPack,
    DraftListResponse,
    DraftMediaUrls,
    DraftPublishRequest,
    DraftPublishResponse,
    DraftRebuildPreviewRequest,
    DraftRejectRequest,
    DraftRejectResponse,
    DraftRevisionOut,
    DraftSubmitRequest,
    DraftSubmitResponse,
    DraftSummary,
    JobAcceptedResponse,
    JobOut,
    PreviewConfig,
    ReviewEventListResponse,
    ReviewEventOut,
    RevisionListResponse,
    RevisionRestoreResponse,
)
from shared.tg_client import TelegramApiError, TelegramBotClient


def _build_media_urls(row: dict[str, Any]) -> DraftMediaUrls:
    dk = quote(str(row["draft_key"]), safe="")
    anim_raw = str(row.get("animated_grid_path") or "").strip()
    grid_paths = row.get("preview_grid_paths") or []
    post_md = str(row.get("post_draft_path") or "").strip()
    return DraftMediaUrls(
        animated_grid_url=f"/api/v1/media/drafts/{dk}/preview_grid.mp4" if anim_raw else None,
        static_grid_url=f"/api/v1/media/drafts/{dk}/preview_grid.png" if grid_paths else None,
        post_draft_url=f"/api/v1/media/drafts/{dk}/post_draft.md" if post_md else None,
    )


def _normalize_preview_config(raw: dict[str, Any] | None) -> PreviewConfig:
    cfg = raw or {}
    max_tiles = cfg.get("max_tiles")
    fps = cfg.get("fps") if cfg.get("fps") is not None else cfg.get("animated_fps")
    duration_s = (
        cfg.get("duration_s")
        if cfg.get("duration_s") is not None
        else cfg.get("animated_duration_s")
    )
    return PreviewConfig(
        max_tiles=int(max_tiles) if max_tiles is not None else 20,
        fps=int(fps) if fps is not None else 15,
        duration_s=float(duration_s) if duration_s is not None else 3.0,
        pinned_item_keys=[str(k) for k in (cfg.get("pinned_item_keys") or [])],
        excluded_item_keys=[str(k) for k in (cfg.get("excluded_item_keys") or [])],
        with_animated=bool(cfg.get("with_animated", True)),
    )


def _to_draft_summary(row: dict[str, Any]) -> DraftSummary:
    raw_status = str(row.get("status") or "draft")
    valid_statuses = {"draft", "pending_review", "rejected", "revising", "published", "failed"}
    safe_status = raw_status if raw_status in valid_statuses else "draft"
    return DraftSummary(
        draft_key=str(row["draft_key"]),
        character_name=str(row.get("character_name") or ""),
        artist_name=str(row.get("artist_name") or ""),
        variant=str(row.get("variant") or ""),
        title=str(row.get("title") or ""),
        status=safe_status,  # type: ignore[arg-type]
        is_stale=bool(row.get("is_stale", False)),
        stale_reason=str(row.get("stale_reason") or ""),
        sticker_count=int(row.get("sticker_count") or 0),
        pack_names=[str(p) for p in (row.get("pack_names") or [])],
        pack_urls=[str(u) for u in (row.get("pack_urls") or [])],
        revision_count=int(row.get("revision_count") or 0),
        current_revision_id=(
            int(row["current_revision_id"]) if row.get("current_revision_id") is not None else None
        ),
        last_feedback=str(row.get("last_feedback") or ""),
        review_note=str(row.get("review_note") or ""),
        media_urls=_build_media_urls(row),
        channel_id=str(row.get("channel_id") or "@muzimi2"),
        tg_message_ids=[int(m) for m in (row.get("tg_message_ids") or [])],
        error_msg=str(row.get("error_msg") or ""),
        published_at=str(row.get("published_at") or ""),
        updated_at=str(row.get("updated_at") or ""),
    )


def _read_draft_html(post: dict[str, Any]) -> str:
    md_path_str = str(post.get("post_draft_path") or "").strip()
    if not md_path_str:
        return ""
    md_path = Path(md_path_str)
    if not md_path.is_file():
        return ""
    return extract_telegram_html_from_draft(md_path.read_text(encoding="utf-8"))


def _write_draft_html(post: dict[str, Any], new_html: str) -> None:
    md_path_str = str(post.get("post_draft_path") or "").strip()
    if not md_path_str:
        draft_dir = str(post.get("draft_dir") or "").strip()
        if not draft_dir:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail=f"Draft '{post['draft_key']}' has no post_draft_path or draft_dir.",
            )
        md_path = Path(draft_dir) / "post_draft.md"
    else:
        md_path = Path(md_path_str)

    md_path.parent.mkdir(parents=True, exist_ok=True)
    existing_md = md_path.read_text(encoding="utf-8") if md_path.is_file() else f"# {post.get('title') or ''}\n"
    updated_md = update_telegram_html_in_draft(existing_md, new_html)
    tmp_path = md_path.with_suffix(".md.tmp")
    tmp_path.write_text(updated_md, encoding="utf-8")
    os.replace(tmp_path, md_path)


def _compute_manifest_version_breakdown(manifest_paths: list[str]) -> dict[str, int]:
    counts: Counter[str] = Counter()
    for raw in manifest_paths:
        mp = Path(raw)
        if not mp.is_file():
            continue
        try:
            manifest = load_manifest(mp)
        except Exception:
            continue
        pack_ver = str((manifest.get("pack") or {}).get("version") or "").strip()
        for it in manifest.get("items") or []:
            if it.get("excluded"):
                continue
            ver = str(it.get("version") or pack_ver or "默认版").strip() or "默认版"
            counts[ver] += 1
    return dict(counts)


def _require_post(conn: Any, draft_key: str) -> dict[str, Any]:
    post = get_channel_post_row(conn, draft_key)
    if post is None:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail=f"Draft '{draft_key}' not found.",
        )
    return post


# ---------------------------------------------------------------------------
# Public Service API
# ---------------------------------------------------------------------------


def list_drafts(
    settings: BackendSettings,
    *,
    artist: str | None = None,
    character: str | None = None,
    status_filter: str | None = None,
    is_stale: bool | None = None,
    limit: int = 50,
    offset: int = 0,
) -> DraftListResponse:
    conn = connect_backend_db(settings.catalog_db)
    try:
        clauses: list[str] = []
        params: list[Any] = []
        if artist:
            clauses.append("artist_name = ?")
            params.append(artist)
        if character:
            clauses.append("character_name = ?")
            params.append(character)
        if status_filter:
            clauses.append("status = ?")
            params.append(status_filter)
        if is_stale is not None:
            clauses.append("is_stale = ?")
            params.append(1 if is_stale else 0)
        where = f"WHERE {' AND '.join(clauses)}" if clauses else ""

        total_row = conn.execute(f"SELECT COUNT(*) AS cnt FROM channel_posts {where}", params).fetchone()
        total = int(total_row["cnt"]) if total_row else 0

        rows = conn.execute(
            f"SELECT * FROM channel_posts {where} ORDER BY updated_at DESC, draft_key ASC LIMIT ? OFFSET ?",
            [*params, max(1, min(limit, 500)), max(0, offset)],
        ).fetchall()
        items = [_to_draft_summary(decode_channel_post_row(r)) for r in rows]
    finally:
        conn.close()

    return DraftListResponse(items=items, total=total, limit=limit, offset=offset)


def get_draft_detail(settings: BackendSettings, draft_key: str) -> DraftDetailResponse:
    conn = connect_backend_db(settings.catalog_db)
    try:
        post = _require_post(conn, draft_key)
        pack_names = [str(p) for p in (post.get("pack_names") or []) if p]
        linked_packs: list[DraftLinkedPack] = []
        if pack_names:
            placeholders = ",".join("?" for _ in pack_names)
            pack_rows = conn.execute(
                f"SELECT * FROM tg_packs WHERE pack_name IN ({placeholders})",
                pack_names,
            ).fetchall()
            by_name = {str(r["pack_name"]): dict(r) for r in pack_rows}
            urls = post.get("pack_urls") or []
            for idx, pname in enumerate(pack_names):
                dbp = by_name.get(pname)
                fallback_url = str(urls[idx]) if idx < len(urls) else ""
                linked_packs.append(
                    DraftLinkedPack(
                        pack_name=pname,
                        pack_title=str(dbp["pack_title"]) if dbp else pname,
                        pack_url=str(dbp["pack_url"]) if dbp else fallback_url,
                        status=str(dbp["status"]) if dbp else "planned",
                        sticker_count=int(dbp["sticker_count"] or 0) if dbp else 0,
                    )
                )

        events = [ReviewEventOut.model_validate(e) for e in list_review_events(conn, draft_key, limit=25)]
        revisions = [
            DraftRevisionOut.model_validate(r) for r in list_draft_revisions(conn, draft_key, limit=25)
        ]
    finally:
        conn.close()

    telegram_html = _read_draft_html(post)
    version_breakdown = _compute_manifest_version_breakdown(post.get("manifest_paths") or [])
    return DraftDetailResponse(
        draft=_to_draft_summary(post),
        telegram_html=telegram_html,
        preview_config=_normalize_preview_config(post.get("preview_config")),
        version_breakdown=version_breakdown,
        linked_packs=linked_packs,
        recent_events=events,
        recent_revisions=revisions,
    )


def submit_draft(
    settings: BackendSettings,
    draft_key: str,
    req: DraftSubmitRequest,
    *,
    actor: str = "user",
) -> DraftSubmitResponse:
    with write_tx(settings.catalog_db) as conn:
        post = _require_post(conn, draft_key)
        prev_status = str(post.get("status") or "draft")
        if prev_status == "published":
            raise HTTPException(
                status_code=status.HTTP_409_CONFLICT,
                detail=f"Draft '{draft_key}' is already published and cannot be submitted for review.",
            )
        updated = update_channel_post_review_state(
            conn,
            draft_key,
            status="pending_review",
            review_note=req.note if req.note else None,
        )
        assert updated is not None
        event = add_review_event(
            conn,
            draft_key=draft_key,
            event_type="submitted",
            from_status=prev_status,
            to_status="pending_review",
            feedback=req.note,
            actor=actor,
        )
    return DraftSubmitResponse(
        draft=_to_draft_summary(updated),
        event=ReviewEventOut.model_validate(event),
    )


def update_draft_copy(
    settings: BackendSettings,
    draft_key: str,
    req: DraftCopyUpdateRequest,
    *,
    actor: str = "user",
) -> DraftCopyUpdateResponse:
    validation = validate_telegram_html(req.telegram_html)
    if not validation.is_valid:
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail="; ".join(validation.errors),
        )

    conn = connect_backend_db(settings.catalog_db)
    try:
        post = _require_post(conn, draft_key)
    finally:
        conn.close()

    _write_draft_html(post, req.telegram_html)

    with write_tx(settings.catalog_db) as conn:
        post = _require_post(conn, draft_key)
        prev_status = str(post.get("status") or "draft")
        next_status = "pending_review" if prev_status in ("rejected", "revising") else prev_status
        rev = add_draft_revision(
            conn,
            draft_key=draft_key,
            source="manual_edit",
            telegram_html=req.telegram_html.strip(),
            feedback=req.note,
            preview_config=post.get("preview_config") or {},
        )
        updated = update_channel_post_review_state(
            conn,
            draft_key,
            status=next_status,
            review_note=req.note if req.note else None,
        )
        assert updated is not None
        event = add_review_event(
            conn,
            draft_key=draft_key,
            event_type="copy_edited",
            from_status=prev_status,
            to_status=next_status,
            feedback=req.note,
            scope="copy",
            actor=actor,
            payload={"revision_id": rev["revision_id"], "revision_no": rev["revision_no"]},
        )

    return DraftCopyUpdateResponse(
        draft=_to_draft_summary(updated),
        revision=DraftRevisionOut.model_validate(rev),
        event=ReviewEventOut.model_validate(event),
        warnings=validation.warnings,
    )


def ai_revise_draft_copy(
    settings: BackendSettings,
    draft_key: str,
    req: DraftAIReviseRequest,
    *,
    actor: str = "user",
) -> DraftAIReviseResponse:
    conn = connect_backend_db(settings.catalog_db)
    try:
        post = _require_post(conn, draft_key)
    finally:
        conn.close()

    original_html = _read_draft_html(post)
    result = revise_copy_with_llm(
        original_html,
        req.feedback,
        draft_meta=post,
        settings=settings,
        provider_override=req.provider,
        model_override=req.model,
    )

    if not result.is_valid:
        raise HTTPException(
            status_code=status.HTTP_422_UNPROCESSABLE_ENTITY,
            detail=f"AI revision produced invalid Telegram HTML: {'; '.join(result.errors)}",
        )

    rev_out: DraftRevisionOut | None = None
    ev_out: ReviewEventOut | None = None

    if req.apply:
        _write_draft_html(post, result.proposed_html)
        with write_tx(settings.catalog_db) as conn:
            post = _require_post(conn, draft_key)
            prev_status = str(post.get("status") or "draft")
            next_status = "pending_review" if prev_status in ("rejected", "revising") else prev_status
            rev = add_draft_revision(
                conn,
                draft_key=draft_key,
                source="ai_revision",
                telegram_html=result.proposed_html,
                feedback=req.feedback,
                preview_config=post.get("preview_config") or {},
                model_used=result.model_used,
            )
            update_channel_post_review_state(
                conn,
                draft_key,
                status=next_status,
                last_feedback=req.feedback,
            )
            ev = add_review_event(
                conn,
                draft_key=draft_key,
                event_type="copy_ai_revised",
                from_status=prev_status,
                to_status=next_status,
                feedback=req.feedback,
                scope="copy",
                actor=actor,
                payload={
                    "revision_id": rev["revision_id"],
                    "revision_no": rev["revision_no"],
                    "model_used": result.model_used,
                },
            )
            rev_out = DraftRevisionOut.model_validate(rev)
            ev_out = ReviewEventOut.model_validate(ev)

    return DraftAIReviseResponse(
        draft_key=draft_key,
        original_html=original_html,
        proposed_html=result.proposed_html,
        diff_summary=result.diff_summary,
        applied=req.apply,
        model_used=result.model_used,
        warnings=result.warnings,
        revision=rev_out,
        event=ev_out,
    )


def trigger_rebuild_preview(
    settings: BackendSettings,
    job_manager: JobManager,
    draft_key: str,
    req: DraftRebuildPreviewRequest,
    *,
    actor: str = "user",
) -> JobOut:
    with write_tx(settings.catalog_db) as conn:
        post = _require_post(conn, draft_key)
        existing_cfg = _normalize_preview_config(post.get("preview_config"))
        merged_cfg = PreviewConfig(
            max_tiles=req.max_tiles if req.max_tiles is not None else existing_cfg.max_tiles,
            fps=req.fps if req.fps is not None else existing_cfg.fps,
            duration_s=req.duration_s if req.duration_s is not None else existing_cfg.duration_s,
            pinned_item_keys=(
                list(req.pinned_item_keys)
                if req.pinned_item_keys is not None
                else list(existing_cfg.pinned_item_keys)
            ),
            excluded_item_keys=(
                list(req.excluded_item_keys)
                if req.excluded_item_keys is not None
                else list(existing_cfg.excluded_item_keys)
            ),
            with_animated=req.with_animated,
        )
        prev_status = str(post.get("status") or "draft")
        next_status = "revising" if prev_status != "published" else prev_status
        update_channel_post_review_state(
            conn,
            draft_key,
            status=next_status,
            preview_config=merged_cfg.model_dump(),
        )

    try:
        return job_manager.submit_job(
            stage="draft",
            action="rebuild_preview",
            params={
                "draft_key": draft_key,
                "max_tiles": merged_cfg.max_tiles,
                "fps": merged_cfg.fps,
                "duration_s": merged_cfg.duration_s,
                "pinned_item_keys": merged_cfg.pinned_item_keys,
                "excluded_item_keys": merged_cfg.excluded_item_keys,
                "with_animated": merged_cfg.with_animated,
                "actor": actor,
            },
            requires_gpu=False,
        )
    except KeyError as exc:
        raise HTTPException(status_code=status.HTTP_501_NOT_IMPLEMENTED, detail=str(exc)) from exc


def reject_draft(
    settings: BackendSettings,
    job_manager: JobManager,
    draft_key: str,
    req: DraftRejectRequest,
    *,
    actor: str = "user",
) -> DraftRejectResponse:
    with write_tx(settings.catalog_db) as conn:
        post = _require_post(conn, draft_key)
        prev_status = str(post.get("status") or "draft")
        target_status = "revising" if req.auto_revise else "rejected"
        updated = update_channel_post_review_state(
            conn,
            draft_key,
            status=target_status,
            last_feedback=req.feedback,
            preview_config=req.preview_config.model_dump() if req.preview_config is not None else None,
        )
        assert updated is not None
        event = add_review_event(
            conn,
            draft_key=draft_key,
            event_type="rejected",
            from_status=prev_status,
            to_status=target_status,
            feedback=req.feedback,
            scope=req.scope,
            actor=actor,
            payload={"auto_revise": req.auto_revise},
        )

    revision_out: DraftRevisionOut | None = None
    job_out: JobOut | None = None
    warnings: list[str] = []

    if req.auto_revise:
        if req.scope in ("copy", "full"):
            ai_res = ai_revise_draft_copy(
                settings,
                draft_key,
                DraftAIReviseRequest(feedback=req.feedback, apply=True),
                actor=actor,
            )
            revision_out = ai_res.revision
            warnings.extend(ai_res.warnings)

        if req.scope in ("preview", "full"):
            pc = req.preview_config or PreviewConfig()
            job_out = trigger_rebuild_preview(
                settings,
                job_manager,
                draft_key,
                DraftRebuildPreviewRequest(
                    max_tiles=pc.max_tiles,
                    fps=pc.fps,
                    duration_s=pc.duration_s,
                    pinned_item_keys=pc.pinned_item_keys,
                    excluded_item_keys=pc.excluded_item_keys,
                    with_animated=pc.with_animated,
                ),
                actor=actor,
            )

    conn = connect_backend_db(settings.catalog_db)
    try:
        latest = _require_post(conn, draft_key)
    finally:
        conn.close()

    return DraftRejectResponse(
        draft=_to_draft_summary(latest),
        event=ReviewEventOut.model_validate(event),
        revision=revision_out,
        job=job_out,
        warnings=warnings,
    )


def list_revisions(settings: BackendSettings, draft_key: str) -> RevisionListResponse:
    conn = connect_backend_db(settings.catalog_db)
    try:
        _require_post(conn, draft_key)
        rows = list_draft_revisions(conn, draft_key)
    finally:
        conn.close()
    items = [DraftRevisionOut.model_validate(r) for r in rows]
    return RevisionListResponse(items=items, total=len(items))


def list_events(settings: BackendSettings, draft_key: str) -> ReviewEventListResponse:
    conn = connect_backend_db(settings.catalog_db)
    try:
        _require_post(conn, draft_key)
        rows = list_review_events(conn, draft_key)
    finally:
        conn.close()
    items = [ReviewEventOut.model_validate(r) for r in rows]
    return ReviewEventListResponse(items=items, total=len(items))


def restore_revision(
    settings: BackendSettings,
    draft_key: str,
    revision_id: int,
    *,
    actor: str = "user",
) -> RevisionRestoreResponse:
    conn = connect_backend_db(settings.catalog_db)
    try:
        post = _require_post(conn, draft_key)
        target_rev = get_draft_revision(conn, draft_key, revision_id)
        if target_rev is None:
            raise HTTPException(
                status_code=status.HTTP_404_NOT_FOUND,
                detail=f"Revision {revision_id} not found for draft '{draft_key}'.",
            )
    finally:
        conn.close()

    _write_draft_html(post, target_rev["telegram_html"])

    with write_tx(settings.catalog_db) as conn:
        post = _require_post(conn, draft_key)
        prev_status = str(post.get("status") or "draft")
        next_status = "pending_review" if prev_status in ("rejected", "revising") else prev_status
        restored_rev = add_draft_revision(
            conn,
            draft_key=draft_key,
            source="restore",
            telegram_html=target_rev["telegram_html"],
            feedback=f"Restored from revision #{target_rev['revision_no']} (id={revision_id})",
            preview_config=target_rev.get("preview_config") or post.get("preview_config") or {},
            model_used=target_rev.get("model_used") or "",
        )
        updated = update_channel_post_review_state(
            conn,
            draft_key,
            status=next_status,
            preview_config=(
                target_rev["preview_config"] if target_rev.get("preview_config") else None
            ),
        )
        assert updated is not None
        event = add_review_event(
            conn,
            draft_key=draft_key,
            event_type="revision_restored",
            from_status=prev_status,
            to_status=next_status,
            feedback=f"Restored revision #{target_rev['revision_no']}",
            scope="copy",
            actor=actor,
            payload={
                "source_revision_id": revision_id,
                "new_revision_id": restored_rev["revision_id"],
            },
        )

    return RevisionRestoreResponse(
        draft=_to_draft_summary(updated),
        revision=DraftRevisionOut.model_validate(restored_rev),
        event=ReviewEventOut.model_validate(event),
    )


def publish_draft(
    settings: BackendSettings,
    draft_key: str,
    req: DraftPublishRequest,
    *,
    actor: str = "user",
    client: TelegramBotClient | None = None,
) -> DraftPublishResponse:
    # Hard two-flag confirmation guardrail for all remote Telegram writes
    require_execute_confirmation(
        req.execute,
        req.confirm,
        action_name=f"publish draft '{draft_key}'",
    )

    conn = connect_backend_db(settings.catalog_db)
    try:
        post = _require_post(conn, draft_key)
    finally:
        conn.close()

    target_channel = (req.channel_id or post.get("channel_id") or settings.tg_channel_id).strip()
    caption_html = _read_draft_html(post)
    validation = validate_telegram_html(caption_html)
    warnings = list(validation.warnings)

    anim_path = str(post.get("animated_grid_path") or "").strip()
    grid_paths = [str(p) for p in (post.get("preview_grid_paths") or []) if str(p).strip()]
    media_paths: list[str] = []
    if req.media_type == "animated" and anim_path:
        media_paths = [anim_path]
    elif req.media_type == "static":
        media_paths = grid_paths

    if post.get("is_stale"):
        warnings.append(
            f"Draft is marked stale ({post.get('stale_reason') or 'pack updated'}); rebuild preview before publishing."
        )

    # Dry-run path (default)
    if not req.execute:
        if req.media_type != "text":
            dry_res = publish_channel_draft(
                draft_key,
                db_path=settings.catalog_db,
                channel_id=target_channel,
                media_type=req.media_type,
                execute=False,
                disable_notification=req.disable_notification,
                force=req.force,
            )
            if not dry_res.get("ok"):
                warnings.extend(dry_res.get("errors") or [])
        with write_tx(settings.catalog_db) as tx_conn:
            add_review_event(
                tx_conn,
                draft_key=draft_key,
                event_type="dry_run_checked",
                from_status=str(post.get("status") or "draft"),
                to_status=str(post.get("status") or "draft"),
                actor=actor,
                payload={"channel_id": target_channel, "media_type": req.media_type},
            )
        return DraftPublishResponse(
            draft_key=draft_key,
            dry_run=True,
            executed=False,
            status=str(post.get("status") or "draft"),
            channel_id=target_channel,
            media_type=req.media_type,
            telegram_html=caption_html,
            media_paths=media_paths,
            message_ids=[],
            warnings=warnings + (validation.errors if not validation.is_valid else []),
            error_msg="",
        )

    # Execute path: block stale or already-published drafts unless force=True
    if post.get("is_stale") and not req.force:
        raise HTTPException(
            status_code=status.HTTP_409_CONFLICT,
            detail=(
                f"Draft '{draft_key}' is stale ({post.get('stale_reason') or 'upstream changed'}). "
                "Rebuild preview first or pass force=true."
            ),
        )
    if post.get("status") == "published" and not req.force:
        raise HTTPException(
            status_code=status.HTTP_409_CONFLICT,
            detail=f"Draft '{draft_key}' is already published. Pass force=true to re-publish.",
        )
    if not validation.is_valid:
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail=f"Invalid Telegram HTML copy: {'; '.join(validation.errors)}",
        )

    effective_client = client
    if effective_client is None:
        token = os.environ.get("TG_BOT_TOKEN", "").strip()
        if not token:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="TG_BOT_TOKEN is not configured; cannot execute live Telegram channel publish.",
            )
        effective_client = TelegramBotClient(token)

    prev_status = str(post.get("status") or "draft")

    if req.media_type == "text":
        try:
            msg = effective_client.send_message(
                target_channel,
                caption_html,
                parse_mode="HTML",
                disable_web_page_preview=True,
                disable_notification=req.disable_notification,
            )
            sent_ids = [int(msg["message_id"])] if "message_id" in msg else []
            with write_tx(settings.catalog_db) as tx_conn:
                mark_post_published(
                    tx_conn,
                    draft_key=draft_key,
                    channel_id=target_channel,
                    message_ids=sent_ids,
                )
                add_review_event(
                    tx_conn,
                    draft_key=draft_key,
                    event_type="approved_published",
                    from_status=prev_status,
                    to_status="published",
                    actor=actor,
                    payload={"channel_id": target_channel, "media_type": "text", "message_ids": sent_ids},
                )
            return DraftPublishResponse(
                draft_key=draft_key,
                dry_run=False,
                executed=True,
                status="published",
                channel_id=target_channel,
                media_type="text",
                telegram_html=caption_html,
                media_paths=[],
                message_ids=sent_ids,
                warnings=warnings,
                error_msg="",
            )
        except TelegramApiError as exc:
            with write_tx(settings.catalog_db) as tx_conn:
                mark_post_failed(tx_conn, draft_key=draft_key, error_msg=str(exc))
                add_review_event(
                    tx_conn,
                    draft_key=draft_key,
                    event_type="publish_failed",
                    from_status=prev_status,
                    to_status="failed",
                    feedback=str(exc),
                    actor=actor,
                )
            return DraftPublishResponse(
                draft_key=draft_key,
                dry_run=False,
                executed=False,
                status="failed",
                channel_id=target_channel,
                media_type="text",
                telegram_html=caption_html,
                media_paths=[],
                message_ids=[],
                warnings=warnings,
                error_msg=str(exc),
            )

    res = publish_channel_draft(
        draft_key,
        db_path=settings.catalog_db,
        client=effective_client,
        channel_id=target_channel,
        media_type=req.media_type,
        execute=True,
        disable_notification=req.disable_notification,
        force=req.force,
    )
    ok = bool(res.get("ok"))
    sent_ids = [int(m) for m in (res.get("message_ids") or [])]
    err_msg = "; ".join(res.get("errors") or [])

    with write_tx(settings.catalog_db) as tx_conn:
        add_review_event(
            tx_conn,
            draft_key=draft_key,
            event_type="approved_published" if ok else "publish_failed",
            from_status=prev_status,
            to_status="published" if ok else "failed",
            feedback=err_msg if not ok else "",
            actor=actor,
            payload={
                "channel_id": target_channel,
                "media_type": req.media_type,
                "message_ids": sent_ids,
            },
        )

    return DraftPublishResponse(
        draft_key=draft_key,
        dry_run=False,
        executed=ok,
        status="published" if ok else "failed",
        channel_id=target_channel,
        media_type=req.media_type,
        telegram_html=caption_html,
        media_paths=media_paths,
        message_ids=sent_ids,
        warnings=warnings,
        error_msg=err_msg,
    )
