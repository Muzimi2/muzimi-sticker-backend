"""Authenticated local-only idea board and publication history."""

from typing import Literal

from fastapi import APIRouter, Depends, Query, Request, Response

from server.auth import AuthContext, get_settings, require_auth
from server.media import build_range_file_response
from server.schemas import (
    IdeaCreate, IdeaListResponse, IdeaOut, IdeaPatch, IdeaStatus,
    PublicationListResponse, ReconcilePublicationRequest,
)
from server.services import publication_service as ledger

router = APIRouter(prefix="/api/v1", tags=["editorial"], dependencies=[Depends(require_auth)])


@router.get("/ideas")
def list_ideas(request: Request, q: str = "", status: IdeaStatus | None = None,
               limit: int = Query(50, ge=1, le=500), offset: int = Query(0, ge=0)) -> IdeaListResponse:
    return ledger.list_ideas(get_settings(request), status=status or "", q=q.strip(), limit=limit, offset=offset)


@router.post("/ideas")
def create_idea(request: Request, payload: IdeaCreate) -> IdeaOut:
    return ledger.save_idea(get_settings(request), payload)


@router.patch("/ideas/{idea_id}")
def patch_idea(request: Request, idea_id: str, payload: IdeaPatch) -> IdeaOut:
    return ledger.save_idea(get_settings(request), payload, idea_id)


@router.get("/publications")
def list_publications(
    request: Request,
    artist: str = "",
    character: str = "",
    draft_key: str = "",
    q: str = "",
    status: Literal["", "all", "published", "uncertain"] = Query(default=""),
    limit: int = Query(50, ge=1, le=500),
    offset: int = Query(0, ge=0),
) -> PublicationListResponse:
    return ledger.list_publications(get_settings(request), artist=artist, character=character, draft_key=draft_key,
                                    q=q.strip(), limit=limit, offset=offset, status=status)


@router.get("/publications/{publication_id}/media/{index}")
def publication_media(request: Request, publication_id: str, index: int) -> Response:
    return build_range_file_response(ledger.archive_media(get_settings(request), publication_id, index), request)


@router.post("/publications/{publication_id}/reconcile")
def reconcile_publication(request: Request, publication_id: str, payload: ReconcilePublicationRequest,
                          auth: AuthContext = Depends(require_auth)) -> dict[str, bool]:
    ledger.reconcile(get_settings(request), publication_id, payload, auth.actor)
    return {"ok": True}
