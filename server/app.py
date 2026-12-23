"""FastAPI application factory with fail-fast security, lifespan management, and secret redaction."""

from __future__ import annotations

from contextlib import asynccontextmanager
import logging
from typing import AsyncIterator

from fastapi import FastAPI, HTTPException, Request, status
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse

from server import __version__
from server.config import BackendSettings, load_settings
from server.db import init_backend_db
from server.jobs import JobManager
from server.routers import (
    analytics,
    drafts,
    editorial,
    health,
    jobs,
    media,
    packs,
    transfers,
)
from server.services.pipeline_service import register_pipeline_handlers
from server.workflow import recover_interrupted_workflows, router as workflow_router
from shared.env import redact_secret

logger = logging.getLogger(__name__)


def create_app(settings: BackendSettings | None = None) -> FastAPI:
    """Create and configure the pure-backend FastAPI application.

    Enforces `settings.validate_runtime_security()` immediately (fail-fast) so a
    misconfigured non-loopback server refuses to boot without Bearer authentication.
    """
    effective_settings = settings if settings is not None else load_settings()
    effective_settings.validate_runtime_security()

    def _redact(text: str) -> str:
        return redact_secret(text, *effective_settings.secret_values())

    job_manager = JobManager(
        effective_settings.catalog_db,
        secret_redactor=_redact,
    )
    register_pipeline_handlers(job_manager, effective_settings)

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        init_backend_db(effective_settings.catalog_db)
        job_manager.recover_interrupted_jobs()
        recover_interrupted_workflows(effective_settings.catalog_db)
        logger.info("Backend initialized: %s", effective_settings.safe_summary())
        try:
            yield
        finally:
            job_manager.shutdown(wait=True)

    app = FastAPI(
        title="Muzimi2 Telegram Sticker Pipeline API",
        version=__version__,
        description=(
            "Pure REST + SSE + HTTP Range backend for the @muzimi2 Telegram video sticker "
            "production, review, AI copy revision, and Bot-assisted publishing pipeline."
        ),
        lifespan=lifespan,
    )

    app.state.settings = effective_settings
    app.state.job_manager = job_manager

    if effective_settings.cors_origins:
        app.add_middleware(
            CORSMiddleware,
            allow_origins=effective_settings.cors_origins,
            allow_credentials=True,
            allow_methods=["*"],
            allow_headers=["*"],
            expose_headers=["Accept-Ranges", "Content-Range", "ETag", "Content-Disposition"],
        )

    @app.exception_handler(HTTPException)
    async def redacted_http_exception_handler(
        request: Request,
        exc: HTTPException,
    ) -> JSONResponse:
        detail = _redact(str(exc.detail)) if isinstance(exc.detail, str) else exc.detail
        return JSONResponse(
            status_code=exc.status_code,
            content={"detail": detail},
            headers=exc.headers,
        )

    @app.exception_handler(Exception)
    async def redacted_unhandled_exception_handler(
        request: Request,
        exc: Exception,
    ) -> JSONResponse:
        safe_err = _redact(f"{type(exc).__name__}: {exc}")
        logger.error("Unhandled error on %s %s: %s", request.method, request.url.path, safe_err)
        return JSONResponse(
            status_code=status.HTTP_500_INTERNAL_SERVER_ERROR,
            content={"detail": "Internal server error."},
        )

    app.include_router(health.router)
    app.include_router(jobs.router)
    app.include_router(media.router)
    app.include_router(drafts.router)
    app.include_router(packs.router)
    app.include_router(analytics.router)
    app.include_router(transfers.router)
    app.include_router(editorial.router)
    app.include_router(workflow_router)

    return app
