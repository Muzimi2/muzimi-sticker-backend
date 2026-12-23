"""Health and authenticated runtime status endpoints."""

from __future__ import annotations

from fastapi import APIRouter, Depends, Request

from server import __version__
from server.auth import AuthContext, get_settings, require_auth
from server.db import connect_backend_db, get_db_status_counts
from server.jobs import get_job_manager
from server.schemas import HealthResponse, StatusCounts, StatusResponse

router = APIRouter(prefix="/api/v1", tags=["health"])


@router.get("/health", response_model=HealthResponse, summary="Public liveness check")
def health_check() -> HealthResponse:
    """Public unauthenticated liveness endpoint for load balancers and client discovery."""
    return HealthResponse(status="ok", service="muzimi2-sticker-backend", version=__version__)


@router.get("/status", response_model=StatusResponse, summary="Authenticated backend status")
def backend_status(
    request: Request,
    _auth: AuthContext = Depends(require_auth),
) -> StatusResponse:
    """Return catalog/draft/job counts, GPU lock state, and capability flags (zero secrets)."""
    settings = get_settings(request)
    job_manager = get_job_manager(request)

    conn = connect_backend_db(settings.catalog_db)
    try:
        raw_counts = get_db_status_counts(conn)
    finally:
        conn.close()

    active_jobs, queued_jobs = job_manager.active_and_queued_counts()

    return StatusResponse(
        status="ok",
        auth_mode=settings.auth_mode,
        instance_id=settings.api_instance_id,
        gpu_busy=job_manager.gpu_busy,
        bot_configured=settings.bot_configured,
        llm_configured=settings.llm_configured,
        active_jobs=active_jobs,
        queued_jobs=queued_jobs,
        counts=StatusCounts.model_validate(raw_counts),
    )
