"""Pack inspection, item/tag editing, Bot API sync, CSV export, and sticker endpoints."""

from __future__ import annotations

from fastapi import APIRouter, Body, Depends, Query, Request, Response

from server.auth import AuthContext, get_settings, require_auth
from server.jobs import get_job_manager
from server.schemas import (
    PackDetailResponse,
    PackItemsPatchRequest,
    PackItemsPatchResponse,
    PackListResponse,
    PackSyncRequest,
    PackSyncResponse,
    ReconcilePackRequest,
    StickerListResponse,
    StickerTagPatchRequest,
    StickerTagPatchResponse,
)
from server.services import pack_service

router = APIRouter(prefix="/api/v1", tags=["packs", "stickers"])


@router.get("/packs", response_model=PackListResponse, summary="List planned and synced Telegram sticker packs")
def list_packs(
    request: Request,
    artist: str | None = Query(default=None),
    character: str | None = Query(default=None),
    pack_status: str | None = Query(default=None, alias="status"),
    _auth: AuthContext = Depends(require_auth),
) -> PackListResponse:
    settings = get_settings(request)
    return pack_service.list_packs(
        settings,
        artist=artist,
        character=character,
        status_filter=pack_status,
    )


@router.get(
    "/packs/export/csv",
    summary="Export pack index and Telegram links as UTF-8 CSV",
    responses={200: {"content": {"text/csv": {}}}},
)
def export_packs_csv(
    request: Request,
    artist: str | None = Query(default=None),
    character: str | None = Query(default=None),
    _auth: AuthContext = Depends(require_auth),
) -> Response:
    settings = get_settings(request)
    csv_text = pack_service.export_packs_csv_text(settings, artist=artist, character=character)
    return Response(
        content=csv_text.encode("utf-8-sig"),
        media_type="text/csv; charset=utf-8",
        headers={"Content-Disposition": 'attachment; filename="tg_packs_index.csv"'},
    )


@router.get("/packs/{pack_id}", response_model=PackDetailResponse, summary="Get detailed pack manifest and remote sync state")
def get_pack_detail(
    pack_id: str,
    request: Request,
    _auth: AuthContext = Depends(require_auth),
) -> PackDetailResponse:
    settings = get_settings(request)
    return pack_service.get_pack_detail(settings, pack_id)


@router.patch("/packs/{pack_id}/items", response_model=PackItemsPatchResponse, summary="Edit pack title, cover, item order, and tags")
def patch_pack_items(
    pack_id: str,
    request: Request,
    payload: PackItemsPatchRequest = Body(...),
    auth: AuthContext = Depends(require_auth),
) -> PackItemsPatchResponse:
    settings = get_settings(request)
    return pack_service.patch_pack_items(settings, pack_id, payload, actor=auth.actor)


@router.post(
    "/packs/{pack_id}/sync",
    response_model=PackSyncResponse,
    summary="Dry-run validate or enqueue Telegram Bot API pack sync (requires execute=true & confirm=true)",
)
def sync_pack(
    pack_id: str,
    request: Request,
    payload: PackSyncRequest = Body(default_factory=PackSyncRequest),
    _auth: AuthContext = Depends(require_auth),
) -> PackSyncResponse:
    settings = get_settings(request)
    job_manager = get_job_manager(request)
    return pack_service.sync_pack(settings, job_manager, pack_id, payload, actor=_auth.actor)


@router.post("/packs/{pack_id}/reconcile", summary="Record manual verification without re-running a sync")
def reconcile_sync(pack_id: str, request: Request, payload: ReconcilePackRequest,
                   auth: AuthContext = Depends(require_auth)) -> dict[str, bool]:
    pack_service.reconcile_sync(get_settings(request), pack_id, payload, actor=auth.actor)
    return {"ok": True}


@router.get("/stickers", response_model=StickerListResponse, summary="List catalog stickers and tag review status")
def list_stickers(
    request: Request,
    artist: str | None = Query(default=None),
    character: str | None = Query(default=None),
    version: str | None = Query(default=None),
    reviewed: bool | None = Query(default=None),
    limit: int = Query(default=50, ge=1, le=500),
    offset: int = Query(default=0, ge=0),
    _auth: AuthContext = Depends(require_auth),
) -> StickerListResponse:
    settings = get_settings(request)
    return pack_service.list_stickers(
        settings,
        artist=artist,
        character=character,
        version=version,
        reviewed=reviewed,
        limit=limit,
        offset=offset,
    )


@router.patch("/stickers/{item_key}/tags", response_model=StickerTagPatchResponse, summary="Update tags for a single sticker item")
def patch_sticker_tags(
    item_key: str,
    request: Request,
    payload: StickerTagPatchRequest = Body(...),
    auth: AuthContext = Depends(require_auth),
) -> StickerTagPatchResponse:
    settings = get_settings(request)
    return pack_service.patch_sticker_tags(settings, item_key, payload, actor=auth.actor)
