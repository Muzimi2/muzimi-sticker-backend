"""A2 Draft review, revision history, preview rebuild, and human-gated publishing service."""

from __future__ import annotations

from collections import Counter
import os
from pathlib import Path
from typing import Any
from urllib.parse import quote

from fastapi import HTTPException, status

from hashlib import sha256
import json
import re

from server.media import resolve_safe_library_path
from server.services import publication_service as ledger
from draft.post_copy import (
    extract_telegram_html_from_draft,
    update_telegram_html_in_draft,
)
from draft.publish import _send_single_variant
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
    PublicationOut,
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
    require_execute_confirmation(req.execute, req.confirm, action_name="publish draft")
    if not req.execute and req.confirm:
        raise HTTPException(400, "Review with execute=false and confirm=false first.")

    # Finish local checks, claim exactly one approval and persist the reviewed bytes
    # before any network I/O. Never re-open the mutable draft to send it.
    archived: list[Path] = []
    with write_tx(settings.catalog_db) as conn:
        if not conn.in_transaction:
            conn.execute("BEGIN IMMEDIATE")
        post = _require_post(conn, draft_key)
        ledger.check_available(conn, "publish", draft_key)
        channel = (req.channel_id or post.get("channel_id") or settings.tg_channel_id).strip()
        errors: list[str] = []
        warnings: list[str] = []
        if channel != settings.tg_channel_id.strip() or not re.fullmatch(r"@[A-Za-z0-9_]+|-[0-9]+", channel):
            errors.append("Target differs from the configured channel.")
        if post.get("status") in ("rejected", "revising"):
            errors.append("Draft requires review before publishing.")
        if post.get("is_stale"):
            (warnings if req.force else errors).append("Draft is stale; rebuild preview first.")
        if post.get("status") == "published" or post.get("tg_message_ids") or conn.execute(
            "SELECT 1 FROM publications WHERE draft_key=? AND status='published'", (draft_key,)
        ).fetchone():
            (warnings if req.force else errors).append("Already published. Re-publishing requires force=true.")
        if len(post["pack_names"]) != 1:
            errors.append("A channel post must contain exactly one sticker pack.")
        paths = []
        if req.media_type == "animated":
            paths = [post.get("animated_grid_path") or ""]
        elif req.media_type == "static":
            paths = post["preview_grid_paths"]
            if not 1 <= len(paths) <= 10:
                errors.append("Expected 1 to 10 static previews.")

        caption = ""
        media: list[bytes] = []
        hashes = []
        manifests = []
        try:
            md = resolve_safe_library_path(post["post_draft_path"], settings.library_root)
            if md.name != "post_draft.md":
                raise PermissionError
            caption = extract_telegram_html_from_draft(md.read_text(encoding="utf-8"))
            manifests = [ledger.manifest_digest(settings, Path(p)) for p in post["manifest_paths"]]
            for raw in paths[:10]:
                path = resolve_safe_library_path(raw, settings.library_root)
                suffix = ".mp4" if req.media_type == "animated" else ".png"
                if path.suffix.lower() != suffix or not 0 < path.stat().st_size <= 50 * 1024**2:
                    raise ValueError
                data = path.read_bytes()
                media.append(data)
                hashes.append((suffix, sha256(data).hexdigest()))
        except (ValueError, OSError):
            errors.append("Copy, manifest or requested preview unavailable or unsafe. Rebuild first.")
        validation = validate_telegram_html(caption, max_caption_len=4096 if req.media_type == "text" else 1024)
        errors.extend(validation.errors)
        if validation.warnings:
            errors.append("Shorten media caption to 1024 characters; no unreviewed second post will be sent.")
        fingerprint = ledger.digest([post, channel, caption, hashes, manifests, req.media_type,
                                     req.disable_notification, req.force])
        result = DraftPublishResponse(
            draft_key=draft_key, dry_run=not req.execute, executed=False, valid=not errors,
            status=post["status"], channel_id=channel, media_type=req.media_type, telegram_html=caption,
            media_paths=paths, warnings=warnings + errors, error_msg="; ".join(errors),
        )
        if not req.execute:
            result.preflight_id = ledger.record_check(conn, "publish", draft_key, actor,
                                                      "" if errors else fingerprint)
            add_review_event(conn, draft_key=draft_key, event_type="dry_run_checked", actor=actor,
                             from_status=post["status"], to_status=post["status"],
                             payload={"channel_id": channel, "media_type": req.media_type,
                                      "valid": not errors, "content_hash": fingerprint})
            return result
        if errors:
            raise HTTPException(409, result.error_msg)
        pid = ledger.consume(conn, "publish", draft_key, actor, fingerprint, req.preflight_id)
        if client is None:
            token = os.environ.get("TG_BOT_TOKEN", "").strip()
            if not token:
                raise HTTPException(400, "Publishing bot not configured.")
            client = TelegramBotClient(token, max_retries=1)
        if media:
            directory = ledger.archive_directory(settings, pid)
            directory.mkdir(parents=True, exist_ok=False)
            for i, data in enumerate(media):
                path = directory / f"{i}{hashes[i][0]}"
                with path.open("xb") as stream:
                    stream.write(data)
                archived.append(path)
        urls = [f"/api/v1/publications/{pid}/media/{i}" for i in range(len(media))]
        snapshot = PublicationOut(
            publication_id=pid, draft_key=draft_key, title=post["title"], artist_name=post["artist_name"],
            character_name=post["character_name"], sticker_count=post["sticker_count"],
            pack_names=post["pack_names"], pack_urls=post["pack_urls"], channel_id=channel,
            media_type=req.media_type, telegram_html=caption, media_urls=urls, media_url=urls[0] if urls else None,
            published_at="", status="uncertain", legacy=False, revision_id=post["current_revision_id"],
            version_breakdown=_compute_manifest_version_breakdown(post["manifest_paths"]), content_hash=fingerprint,
        )
        conn.execute("INSERT INTO publications VALUES(?,?,'uncertain',?,?,'[]',?,'')",
                     (pid, draft_key, snapshot.model_dump_json(), json.dumps(hashes), ledger.now()))

    result.publication_id = pid
    outcome = "uncertain"
    try:
        if req.media_type == "text":
            msg = client.send_message(channel, caption, parse_mode="HTML", disable_web_page_preview=True,
                                      disable_notification=req.disable_notification)
            ids = [msg["message_id"]]
        else:
            ids = _send_single_variant(client, target_channel=channel, caption_html=caption,
                                       grid_paths=archived, anim_path=archived[0], media_type=req.media_type,
                                       disable_notification=req.disable_notification)
        if (len(ids) == max(1, len(archived)) and len(set(ids)) == len(ids)
                and all(type(mid) is int and mid > 0 for mid in ids)):
            outcome = "published"
            result.message_ids = ids
    except TelegramApiError as exc:
        if exc.error_code in (400, 401, 403, 404, 429):
            outcome = "failed"
    except Exception:
        # A timeout, lost response or malformed success cannot safely be retried.
        outcome = "uncertain"
    with write_tx(settings.catalog_db) as conn:
        ledger.finish_publication(conn, pid, outcome, result.message_ids, actor)
    result.executed = outcome == "published"
    result.status = outcome
    if not result.executed:
        result.error_msg = ledger.UNCERTAIN if outcome == "uncertain" else "Telegram rejected this post."
    return result
