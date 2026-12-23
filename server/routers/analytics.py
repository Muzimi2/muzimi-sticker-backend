"""Authenticated analytics import, query, and read-only suggestion endpoints (Extension B)."""

from __future__ import annotations

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status

from server.auth import AuthContext, get_settings, require_auth
from server.schemas import (
    ANALYTICS_ENTITY_KEY_PATTERN,
    AnalyticsEntityType,
    AnalyticsImportRequest,
    AnalyticsImportResponse,
    AnalyticsQueryResponse,
    AnalyticsSemantics,
    AnalyticsSource,
    AnalyticsSuggestRequest,
    AnalyticsSuggestResponse,
)
from server.services.analytics_service import (
    AnalyticsConflictError,
    import_snapshots,
    query_analytics,
    suggest_analytics,
)

router = APIRouter(prefix="/api/v1/analytics", tags=["analytics"])


@router.post(
    "/import",
    response_model=AnalyticsImportResponse,
    summary="Transactionally import sanitized aggregate analytics snapshots",
)
def analytics_import(
    payload: AnalyticsImportRequest,
    request: Request,
    _auth: AuthContext = Depends(require_auth),
) -> AnalyticsImportResponse:
    """Import user-owned aggregate snapshots with idempotent dedupe and conflict rejection."""
    settings = get_settings(request)
    try:
        return import_snapshots(settings.catalog_db, payload)
    except AnalyticsConflictError as exc:
        raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail=str(exc)) from exc


@router.get(
    "",
    response_model=AnalyticsQueryResponse,
    summary="Query stored aggregate analytics history and rule-based suggestions",
)
def analytics_query(
    request: Request,
    entity_type: AnalyticsEntityType | None = None,
    entity_key: str | None = Query(
        default=None,
        min_length=1,
        max_length=128,
        pattern=ANALYTICS_ENTITY_KEY_PATTERN,
    ),
    source: AnalyticsSource | None = None,
    semantics: AnalyticsSemantics | None = None,
    from_utc: str | None = None,
    to_utc: str | None = None,
    limit: int = Query(default=100, ge=1, le=500),
    offset: int = Query(default=0, ge=0),
    _auth: AuthContext = Depends(require_auth),
) -> AnalyticsQueryResponse:
    """Read-only query over stored snapshots; missing metrics stay null and history is preserved."""
    settings = get_settings(request)
    try:
        return query_analytics(
            settings.catalog_db,
            entity_type=entity_type,
            entity_key=entity_key,
            source=source,
            semantics=semantics,
            from_utc=from_utc,
            to_utc=to_utc,
            limit=limit,
            offset=offset,
        )
    except ValueError as exc:
        raise HTTPException(
            status_code=status.HTTP_422_UNPROCESSABLE_CONTENT,
            detail=str(exc),
        ) from exc


@router.post(
    "/suggest",
    response_model=AnalyticsSuggestResponse,
    summary="Read-only suggestions with explicit optional AI and verifiable evidence",
)
def analytics_suggest(
    payload: AnalyticsSuggestRequest,
    request: Request,
    _auth: AuthContext = Depends(require_auth),
) -> AnalyticsSuggestResponse:
    """Return auditable rule suggestions; call a configured model only on explicit `use_ai=true`."""
    settings = get_settings(request)
    return suggest_analytics(settings.catalog_db, payload, settings)
