"""Authenticated safe media streaming endpoints with HTTP Range (206) support."""

from __future__ import annotations

from pathlib import Path

from fastapi import APIRouter, Depends, HTTPException, Query, Request, Response, status

from server.auth import AuthContext, get_settings, require_auth
from server.db import connect_backend_db, get_channel_post_row
from server.media import build_range_file_response, resolve_safe_library_path
from server.schemas import DraftAssetName, StickerMediaKind
from server.thumbnails import ThumbnailError, build_thumbnail_response

router = APIRouter(prefix="/api/v1/media", tags=["media"])


def _maybe_thumbnail_response(
    safe_path: Path,
    thumb: int | None,
    request: Request,
) -> Response | None:
    if thumb is None:
        return None
    try:
        return build_thumbnail_response(safe_path, thumb, request)
    except ThumbnailError as exc:
        raise HTTPException(status_code=exc.status_code, detail=exc.detail) from exc


def _resolve_or_http_error(candidate: Path | str, library_root: Path) -> Path:
    try:
        return resolve_safe_library_path(candidate, library_root)
    except PermissionError as exc:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail=str(exc)) from exc
    except FileNotFoundError as exc:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail=str(exc)) from exc


@router.get(
    "/drafts/{draft_key}/{asset}",
    summary="Stream a draft preview asset (mp4, png, or post_draft.md) with Range support",
)
def get_draft_media(
    draft_key: str,
    asset: DraftAssetName,
    request: Request,
    _auth: AuthContext = Depends(require_auth),
    thumb: int | None = Query(
        default=None,
        description="Optional static preview thumbnail longest side in pixels (320 or 640).",
    ),
) -> Response:
    settings = get_settings(request)
    conn = connect_backend_db(settings.catalog_db)
    try:
        post = get_channel_post_row(conn, draft_key)
    finally:
        conn.close()

    if post is None:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail=f"Draft '{draft_key}' not found.",
        )

    candidate: str = ""
    draft_dir = str(post.get("draft_dir") or "").strip()

    if asset == "preview_grid.mp4":
        candidate = str(post.get("animated_grid_path") or "").strip()
        if not candidate and draft_dir:
            candidate = str(Path(draft_dir) / "preview_grid.mp4")
    elif asset == "preview_grid.png":
        grid_paths = post.get("preview_grid_paths") or []
        if grid_paths:
            candidate = str(grid_paths[0]).strip()
        elif draft_dir:
            candidate = str(Path(draft_dir) / "preview_grid.png")
    elif asset == "post_draft.md":
        candidate = str(post.get("post_draft_path") or "").strip()
        if not candidate and draft_dir:
            candidate = str(Path(draft_dir) / "post_draft.md")

    if not candidate:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail=f"Asset '{asset}' is not available for draft '{draft_key}'.",
        )

    safe_path = _resolve_or_http_error(candidate, settings.library_root)
    thumbnail = _maybe_thumbnail_response(safe_path, thumb, request)
    if thumbnail is not None:
        return thumbnail
    return build_range_file_response(safe_path, request)


@router.get(
    "/stickers/{sticker_id}",
    summary="Stream a sticker media file (webm, raw gif, or keyframe strip) with Range support",
)
def get_sticker_media(
    sticker_id: int,
    request: Request,
    kind: StickerMediaKind = Query(default="webm"),
    _auth: AuthContext = Depends(require_auth),
    thumb: int | None = Query(
        default=None,
        description="Optional static preview thumbnail longest side in pixels (320 or 640).",
    ),
) -> Response:
    settings = get_settings(request)
    conn = connect_backend_db(settings.catalog_db)
    try:
        row = conn.execute(
            """
            SELECT
                s.local_path AS raw_path,
                c.output_path AS conv_webm_path,
                t.webm_path AS tag_webm_path,
                t.keyframes_path AS keyframes_path
            FROM stickers s
            LEFT JOIN conversions c ON c.sticker_id = s.sticker_id
            LEFT JOIN sticker_tags t ON t.sticker_id = s.sticker_id
            WHERE s.sticker_id = ?
            LIMIT 1
            """,
            (int(sticker_id),),
        ).fetchone()
    finally:
        conn.close()

    if row is None:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail=f"Sticker {sticker_id} not found.",
        )

    if kind == "webm":
        candidate = str(row["conv_webm_path"] or row["tag_webm_path"] or "").strip()
    elif kind == "raw":
        candidate = str(row["raw_path"] or "").strip()
    elif kind == "keyframe":
        candidate = str(row["keyframes_path"] or "").strip()
    else:  # pragma: no cover - constrained by Literal
        candidate = ""

    if not candidate:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail=f"Media kind '{kind}' is not available for sticker {sticker_id}.",
        )

    safe_path = _resolve_or_http_error(candidate, settings.library_root)
    thumbnail = _maybe_thumbnail_response(safe_path, thumb, request)
    if thumbnail is not None:
        return thumbnail
    return build_range_file_response(safe_path, request)
