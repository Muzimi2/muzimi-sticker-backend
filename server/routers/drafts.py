"""Draft review, manual/AI copy revision, preview rebuild, and publishing endpoints."""

from __future__ import annotations

from fastapi import APIRouter, Body, Depends, Query, Request, status

from server.auth import AuthContext, get_settings, require_auth
from server.jobs import get_job_manager
from server.schemas import (
    DraftAIReviseRequest,
    DraftAIReviseResponse,
    DraftCopyUpdateRequest,
    DraftCopyUpdateResponse,
    DraftDetailResponse,
    DraftListResponse,
    DraftPublishRequest,
    DraftPublishResponse,
    DraftRebuildPreviewRequest,
    DraftRejectRequest,
    DraftRejectResponse,
    DraftSubmitRequest,
    DraftSubmitResponse,
    DraftTemplatePreviewRequest,
    DraftTemplatePreviewResponse,
    JobAcceptedResponse,
    ReviewEventListResponse,
    RevisionListResponse,
    RevisionRestoreResponse,
)
from server.services import review_service, template_service

router = APIRouter(prefix="/api/v1/drafts", tags=["drafts"])


@router.get("", response_model=DraftListResponse, summary="List channel post drafts")
def list_drafts(
    request: Request,
    artist: str | None = Query(default=None),
    character: str | None = Query(default=None),
    draft_status: str | None = Query(default=None, alias="status"),
    is_stale: bool | None = Query(default=None),
    limit: int = Query(default=50, ge=1, le=500),
    offset: int = Query(default=0, ge=0),
    _auth: AuthContext = Depends(require_auth),
) -> DraftListResponse:
    settings = get_settings(request)
    return review_service.list_drafts(
        settings,
        artist=artist,
        character=character,
        status_filter=draft_status,
        is_stale=is_stale,
        limit=limit,
        offset=offset,
    )


@router.get("/{draft_key}", response_model=DraftDetailResponse, summary="Get draft detail, copy, media URLs, and history")
def get_draft_detail(
    draft_key: str,
    request: Request,
    _auth: AuthContext = Depends(require_auth),
) -> DraftDetailResponse:
    settings = get_settings(request)
    return review_service.get_draft_detail(settings, draft_key)


@router.post("/{draft_key}/submit", response_model=DraftSubmitResponse, summary="Submit a draft for human review")
def submit_draft(
    draft_key: str,
    request: Request,
    payload: DraftSubmitRequest = Body(default_factory=DraftSubmitRequest),
    auth: AuthContext = Depends(require_auth),
) -> DraftSubmitResponse:
    settings = get_settings(request)
    return review_service.submit_draft(settings, draft_key, payload, actor=auth.actor)


@router.post("/{draft_key}/reject", response_model=DraftRejectResponse, summary="Reject a draft with feedback and optional auto-revise")
def reject_draft(
    draft_key: str,
    request: Request,
    payload: DraftRejectRequest = Body(...),
    auth: AuthContext = Depends(require_auth),
) -> DraftRejectResponse:
    settings = get_settings(request)
    job_manager = get_job_manager(request)
    return review_service.reject_draft(settings, job_manager, draft_key, payload, actor=auth.actor)


@router.put("/{draft_key}/copy", response_model=DraftCopyUpdateResponse, summary="Directly update a draft's Telegram HTML copy")
def update_draft_copy(
    draft_key: str,
    request: Request,
    payload: DraftCopyUpdateRequest = Body(...),
    auth: AuthContext = Depends(require_auth),
) -> DraftCopyUpdateResponse:
    settings = get_settings(request)
    return review_service.update_draft_copy(settings, draft_key, payload, actor=auth.actor)


@router.post("/{draft_key}/revise-copy", response_model=DraftAIReviseResponse, summary="Run AI-assisted copy revision")
def revise_draft_copy(
    draft_key: str,
    request: Request,
    payload: DraftAIReviseRequest = Body(...),
    auth: AuthContext = Depends(require_auth),
) -> DraftAIReviseResponse:
    settings = get_settings(request)
    return review_service.ai_revise_draft_copy(settings, draft_key, payload, actor=auth.actor)


@router.post(
    "/{draft_key}/template-preview",
    response_model=DraftTemplatePreviewResponse,
    summary="Read-only server-locked template preview (strict or polish; never saves)",
)
def template_preview_draft(
    draft_key: str,
    request: Request,
    payload: DraftTemplatePreviewRequest = Body(default_factory=DraftTemplatePreviewRequest),
    _auth: AuthContext = Depends(require_auth),
) -> DraftTemplatePreviewResponse:
    settings = get_settings(request)
    return template_service.preview_draft_template(settings, draft_key, payload)


@router.post(
    "/{draft_key}/rebuild-preview",
    response_model=JobAcceptedResponse,
    status_code=status.HTTP_202_ACCEPTED,
    summary="Enqueue a single-draft preview grid rebuild job",
)
def rebuild_draft_preview(
    draft_key: str,
    request: Request,
    payload: DraftRebuildPreviewRequest = Body(default_factory=DraftRebuildPreviewRequest),
    auth: AuthContext = Depends(require_auth),
) -> JobAcceptedResponse:
    settings = get_settings(request)
    job_manager = get_job_manager(request)
    record = review_service.trigger_rebuild_preview(
        settings, job_manager, draft_key, payload, actor=auth.actor
    )
    return JobAcceptedResponse(
        job_id=record.job_id,
        status=record.status,
        stage=record.stage,
        action=record.action,
        requires_gpu=record.requires_gpu,
    )


@router.get("/{draft_key}/revisions", response_model=RevisionListResponse, summary="List copy/config revisions for a draft")
def list_draft_revisions(
    draft_key: str,
    request: Request,
    _auth: AuthContext = Depends(require_auth),
) -> RevisionListResponse:
    settings = get_settings(request)
    return review_service.list_revisions(settings, draft_key)


@router.get("/{draft_key}/events", response_model=ReviewEventListResponse, summary="List review/publish audit events for a draft")
def list_draft_events(
    draft_key: str,
    request: Request,
    _auth: AuthContext = Depends(require_auth),
) -> ReviewEventListResponse:
    settings = get_settings(request)
    return review_service.list_events(settings, draft_key)


@router.post(
    "/{draft_key}/revisions/{revision_id}/restore",
    response_model=RevisionRestoreResponse,
    summary="Restore an earlier draft copy revision",
)
def restore_draft_revision(
    draft_key: str,
    revision_id: int,
    request: Request,
    auth: AuthContext = Depends(require_auth),
) -> RevisionRestoreResponse:
    settings = get_settings(request)
    return review_service.restore_revision(settings, draft_key, revision_id, actor=auth.actor)


@router.post(
    "/{draft_key}/publish",
    response_model=DraftPublishResponse,
    summary="Dry-run validate or publish a draft to Telegram channel (requires execute=true & confirm=true)",
)
def publish_draft(
    draft_key: str,
    request: Request,
    payload: DraftPublishRequest = Body(default_factory=DraftPublishRequest),
    auth: AuthContext = Depends(require_auth),
) -> DraftPublishResponse:
    settings = get_settings(request)
    return review_service.publish_draft(settings, draft_key, payload, actor=auth.actor)
