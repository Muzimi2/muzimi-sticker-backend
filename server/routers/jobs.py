"""Async job inspection, SSE streaming, cancellation, and 5-stage pipeline trigger endpoints."""

from __future__ import annotations

import json
from typing import Any, AsyncIterator

import anyio
from fastapi import (
    APIRouter,
    Body,
    Depends,
    File,
    Form,
    Header,
    HTTPException,
    Query,
    Request,
    UploadFile,
    status,
)
from fastapi.responses import StreamingResponse

from server.auth import AuthContext, get_settings, require_auth
from server.db import _DB_WRITE_LOCK
from server.jobs import JobManager, get_job_manager
from server.schemas import (
    CollectAction,
    CollectUploadItemOut,
    CollectUploadResponse,
    JobAcceptedResponse,
    JobCancelResponse,
    JobListResponse,
    JobOut,
    PipelineCollectRequest,
    PipelineConvertRequest,
    PipelineDraftBuildRequest,
    PipelinePackPlanRequest,
    PipelineTagRequest,
)

MAX_UPLOAD_FILE_BYTES = 50 * 1024 * 1024  # 50 MiB per uploaded file
_UPLOAD_READ_CHUNK_BYTES = 1024 * 1024  # 1 MiB streaming chunks

router = APIRouter(prefix="/api/v1", tags=["jobs", "pipeline"])


def _submit_or_501(
    job_manager: JobManager,
    *,
    stage: str,
    action: str,
    params: dict,
    requires_gpu: bool,
) -> JobAcceptedResponse:
    try:
        record = job_manager.submit_job(
            stage=stage,
            action=action,
            params=params,
            requires_gpu=requires_gpu,
        )
    except KeyError as exc:
        raise HTTPException(
            status_code=status.HTTP_501_NOT_IMPLEMENTED,
            detail=str(exc),
        ) from exc
    return JobAcceptedResponse(
        job_id=record.job_id,
        status=record.status,
        stage=record.stage,
        action=record.action,
        requires_gpu=record.requires_gpu,
    )


async def _read_upload_bytes_limited(
    upload: UploadFile,
    *,
    max_bytes: int = MAX_UPLOAD_FILE_BYTES,
) -> bytes:
    """Read an uploaded file in bounded chunks, raising HTTP 413 if it exceeds `max_bytes`."""
    chunks: list[bytes] = []
    total = 0
    try:
        while True:
            chunk = await upload.read(_UPLOAD_READ_CHUNK_BYTES)
            if not chunk:
                break
            total += len(chunk)
            if total > max_bytes:
                raise HTTPException(
                    status_code=status.HTTP_413_CONTENT_TOO_LARGE,
                    detail=(
                        f"Uploaded file '{upload.filename or 'unnamed'}' exceeds the "
                        f"{max_bytes // (1024 * 1024)} MB per-file limit."
                    ),
                )
            chunks.append(chunk)
    finally:
        await upload.close()
    return b"".join(chunks)


# ---------------------------------------------------------------------------
# 5-Stage Pipeline Trigger Endpoints
# ---------------------------------------------------------------------------


@router.post(
    "/pipeline/collect/upload",
    response_model=CollectUploadResponse,
    summary="Upload GIF/image files or ZIP bundles directly into Stage 1 (collect)",
)
async def upload_collect_files(
    request: Request,
    files: list[UploadFile] = File(..., description="GIF, WebP, PNG, JPG, APNG, or ZIP archive(s)"),
    artist: str = Form("manual"),
    character: str = Form("general"),
    work: str = Form("custom"),
    work_minor: str = Form("uploads"),
    work_major: str = Form("custom"),
    version: str = Form(""),
    collection_name: str | None = Form(None),
    keep_duplicates: bool = Form(False),
    auto_convert: bool = Form(False),
    upscale: str = Form("none"),
    antiflicker: str = Form("none"),
    _auth: AuthContext = Depends(require_auth),
) -> CollectUploadResponse:
    """Ingest user-uploaded GIF/image files or ZIP bundles into the sticker library and catalog."""
    if not files:
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail="At least one file must be provided.",
        )

    raw_files: list[tuple[str, bytes, str | None]] = []
    for upload in files:
        content = await _read_upload_bytes_limited(upload, max_bytes=MAX_UPLOAD_FILE_BYTES)
        filename = (upload.filename or "").strip() or "upload"
        raw_files.append((filename, content, upload.content_type))

    settings = get_settings(request)
    job_manager = get_job_manager(request)

    def _run_ingest() -> dict[str, Any]:
        from collect.manual_ingest import UploadedFilePayload, ingest_uploaded_files

        payloads = [
            UploadedFilePayload(filename=name, content=data, content_type=ctype)
            for name, data, ctype in raw_files
        ]
        with _DB_WRITE_LOCK:
            return ingest_uploaded_files(
                payloads,
                db_path=settings.catalog_db,
                library_root=settings.library_root,
                artist=artist,
                character=character,
                work=work,
                work_minor=work_minor,
                work_major=work_major,
                version=version,
                collection_name=collection_name or None,
                keep_duplicates=keep_duplicates,
                max_file_bytes=MAX_UPLOAD_FILE_BYTES,
            )

    raw_result = await anyio.to_thread.run_sync(_run_ingest)

    items_out: list[CollectUploadItemOut] = []
    for raw_item in raw_result.get("items") or []:
        sid = raw_item.get("sticker_id")
        sid_int = int(sid) if sid is not None else None
        dup_of = raw_item.get("duplicate_of_sticker_id")
        dup_of_int = int(dup_of) if dup_of is not None else None
        items_out.append(
            CollectUploadItemOut(
                filename=str(raw_item.get("filename") or ""),
                status=raw_item.get("status", "failed"),
                sticker_id=sid_int,
                duplicate_of_sticker_id=dup_of_int,
                local_path=str(raw_item.get("local_path") or ""),
                media_url=f"/api/v1/media/stickers/{sid_int}?kind=raw" if sid_int is not None else None,
                sha256=str(raw_item.get("sha256") or ""),
                width=int(raw_item.get("width") or 0),
                height=int(raw_item.get("height") or 0),
                is_animated=bool(raw_item.get("is_animated", False)),
                error=str(raw_item.get("error") or ""),
            )
        )

    sticker_ids = [int(s) for s in (raw_result.get("sticker_ids") or [])]

    convert_job: JobOut | None = None
    if auto_convert and sticker_ids:
        convert_params = PipelineConvertRequest(
            sticker_ids=sticker_ids,
            upscale=upscale,
            antiflicker=antiflicker,
        ).model_dump()
        requires_gpu = upscale.strip().lower() != "none"
        try:
            convert_job = job_manager.submit_job(
                stage="convert",
                action="convert",
                params=convert_params,
                requires_gpu=requires_gpu,
            )
        except KeyError as exc:
            raise HTTPException(
                status_code=status.HTTP_501_NOT_IMPLEMENTED,
                detail=str(exc),
            ) from exc

    return CollectUploadResponse(
        ok=bool(raw_result.get("ok", True)),
        uploaded_count=int(raw_result.get("uploaded_count") or 0),
        duplicate_count=int(raw_result.get("duplicate_count") or 0),
        failed_count=int(raw_result.get("failed_count") or 0),
        sticker_ids=sticker_ids,
        items=items_out,
        convert_job=convert_job,
    )


@router.post(
    "/pipeline/collect/{action}",
    response_model=JobAcceptedResponse,
    status_code=status.HTTP_202_ACCEPTED,
    summary="Trigger a Stage 1 (collect) async job",
)
def trigger_collect(
    action: CollectAction,
    request: Request,
    payload: PipelineCollectRequest = Body(default_factory=PipelineCollectRequest),
    _auth: AuthContext = Depends(require_auth),
) -> JobAcceptedResponse:
    job_manager = get_job_manager(request)
    return _submit_or_501(
        job_manager,
        stage="collect",
        action=action,
        params=payload.model_dump(),
        requires_gpu=False,
    )


@router.post(
    "/pipeline/convert",
    response_model=JobAcceptedResponse,
    status_code=status.HTTP_202_ACCEPTED,
    summary="Trigger a Stage 2 (convert) WebM batch job",
)
def trigger_convert(
    request: Request,
    payload: PipelineConvertRequest = Body(default_factory=PipelineConvertRequest),
    _auth: AuthContext = Depends(require_auth),
) -> JobAcceptedResponse:
    job_manager = get_job_manager(request)
    requires_gpu = payload.upscale.strip().lower() != "none"
    return _submit_or_501(
        job_manager,
        stage="convert",
        action="convert",
        params=payload.model_dump(),
        requires_gpu=requires_gpu,
    )


@router.post(
    "/pipeline/tag",
    response_model=JobAcceptedResponse,
    status_code=status.HTTP_202_ACCEPTED,
    summary="Trigger a Stage 3a (tag) AI tagging or Haruya GT restore job",
)
def trigger_tag(
    request: Request,
    payload: PipelineTagRequest = Body(default_factory=PipelineTagRequest),
    _auth: AuthContext = Depends(require_auth),
) -> JobAcceptedResponse:
    job_manager = get_job_manager(request)
    requires_gpu = payload.action == "tag" and payload.provider.strip().lower() == "local"
    return _submit_or_501(
        job_manager,
        stage="tag",
        action=payload.action,
        params=payload.model_dump(),
        requires_gpu=requires_gpu,
    )


@router.post(
    "/pipeline/pack/plan",
    response_model=JobAcceptedResponse,
    status_code=status.HTTP_202_ACCEPTED,
    summary="Trigger a Stage 3b (pack) planning & manifest generation job",
)
def trigger_pack_plan(
    request: Request,
    payload: PipelinePackPlanRequest = Body(default_factory=PipelinePackPlanRequest),
    _auth: AuthContext = Depends(require_auth),
) -> JobAcceptedResponse:
    job_manager = get_job_manager(request)
    requires_gpu = bool(payload.auto_tag and payload.provider.strip().lower() == "local")
    return _submit_or_501(
        job_manager,
        stage="pack",
        action="plan",
        params=payload.model_dump(),
        requires_gpu=requires_gpu,
    )


@router.post(
    "/pipeline/draft/build",
    response_model=JobAcceptedResponse,
    status_code=status.HTTP_202_ACCEPTED,
    summary="Trigger a Stage 4 (draft) preview grid & post draft build job",
)
def trigger_draft_build(
    request: Request,
    payload: PipelineDraftBuildRequest = Body(default_factory=PipelineDraftBuildRequest),
    _auth: AuthContext = Depends(require_auth),
) -> JobAcceptedResponse:
    job_manager = get_job_manager(request)
    return _submit_or_501(
        job_manager,
        stage="draft",
        action="build",
        params=payload.model_dump(),
        requires_gpu=False,
    )


# ---------------------------------------------------------------------------
# Job Query, SSE Stream & Cancellation Endpoints
# ---------------------------------------------------------------------------


@router.get("/jobs", response_model=JobListResponse, summary="List async jobs")
def list_jobs(
    request: Request,
    stage: str | None = Query(default=None),
    job_status: str | None = Query(default=None, alias="status"),
    limit: int = Query(default=50, ge=1, le=500),
    _auth: AuthContext = Depends(require_auth),
) -> JobListResponse:
    job_manager = get_job_manager(request)
    items = job_manager.list_jobs(stage=stage, status_filter=job_status, limit=limit)
    return JobListResponse(items=items, total=len(items))


@router.get("/jobs/{job_id}", response_model=JobOut, summary="Get job status and result")
def get_job(
    job_id: str,
    request: Request,
    _auth: AuthContext = Depends(require_auth),
) -> JobOut:
    job_manager = get_job_manager(request)
    record = job_manager.get_job(job_id)
    if record is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail=f"Job '{job_id}' not found.")
    return record


def _parse_last_event_id(header_val: str | None, query_val: int | None) -> int:
    if query_val is not None and query_val >= 0:
        return query_val
    if header_val:
        try:
            parsed = int(header_val.strip())
            return max(0, parsed)
        except ValueError:
            return 0
    return 0


@router.get(
    "/jobs/{job_id}/events",
    summary="Stream job progress and lifecycle events via SSE",
    responses={200: {"content": {"text/event-stream": {}}}},
)
async def stream_job_events(
    job_id: str,
    request: Request,
    last_event_id_header: str | None = Header(default=None, alias="Last-Event-ID"),
    last_event_id_query: int | None = Query(default=None, alias="last_event_id", ge=0),
    _auth: AuthContext = Depends(require_auth),
) -> StreamingResponse:
    job_manager = get_job_manager(request)
    if job_manager.get_job(job_id) is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail=f"Job '{job_id}' not found.")

    start_after = _parse_last_event_id(last_event_id_header, last_event_id_query)

    async def _event_stream() -> AsyncIterator[str]:
        async for ev in job_manager.subscribe(job_id, last_event_id=start_after):
            if await request.is_disconnected():
                break
            if ev.get("_keepalive"):
                yield ": keepalive\n\n"
                continue
            payload_json = json.dumps(ev.get("data", {}), ensure_ascii=False)
            yield (
                f"id: {ev['event_id']}\n"
                f"event: {ev['event_type']}\n"
                f"data: {payload_json}\n\n"
            )

    return StreamingResponse(
        _event_stream(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        },
    )


@router.post("/jobs/{job_id}/cancel", response_model=JobCancelResponse, summary="Cancel a queued or running job")
def cancel_job(
    job_id: str,
    request: Request,
    _auth: AuthContext = Depends(require_auth),
) -> JobCancelResponse:
    job_manager = get_job_manager(request)
    record, cancelled, message = job_manager.cancel_job(job_id)
    if record is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail=f"Job '{job_id}' not found.")
    return JobCancelResponse(
        job_id=record.job_id,
        status=record.status,
        cancelled=cancelled,
        message=message,
    )
