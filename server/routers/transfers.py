"""Authenticated resumable low-bandwidth uploads, separate from legacy multipart API."""

from __future__ import annotations

import anyio
from fastapi import APIRouter, Depends, HTTPException, Request, Response
from pydantic import BaseModel, Field

from server.auth import AuthContext, get_settings, require_auth
from server.db import _DB_WRITE_LOCK
from server.services.transfer_service import (
    DEFAULT_CHUNK_BYTES,
    DEFAULT_MAX_BATCH_BYTES,
    DEFAULT_TTL_SECONDS,
    TransferConfig,
    TransferError,
    TransferService,
)

router = APIRouter(prefix="/api/v1/transfers", tags=["transfers"])
_SERVICES: dict[tuple[str, str], TransferService] = {}


class TransferFile(BaseModel):
    filename: str
    size: int = Field(gt=0)
    sha256: str


class TransferCreate(BaseModel):
    files: list[TransferFile] = Field(min_length=1, max_length=500)
    options: dict[str, object] = Field(default_factory=dict)


def _service(request: Request) -> TransferService:
    settings = get_settings(request)
    chunk = int(getattr(settings, "transfer_chunk_bytes", DEFAULT_CHUNK_BYTES))
    batch = int(getattr(settings, "transfer_max_batch_bytes", DEFAULT_MAX_BATCH_BYTES))
    ttl = int(getattr(settings, "transfer_ttl_seconds", DEFAULT_TTL_SECONDS))
    key = (str(settings.library_root.resolve()), str(settings.catalog_db.resolve()))
    service = _SERVICES.get(key)
    if service is None:
        service = TransferService(TransferConfig(settings.library_root, settings.catalog_db,
            chunk_bytes=max(16 * 1024, min(chunk, 4 * 1024 * 1024)),
            max_batch_bytes=max(1, batch), ttl_seconds=max(60, ttl)))
        _SERVICES[key] = service
    return service


def _run(fn):
    try:
        return fn()
    except TransferError as exc:
        raise HTTPException(status_code=exc.status, detail=str(exc)) from exc
    except OSError as exc:
        raise HTTPException(status_code=500, detail="Unable to access the upload staging area.") from exc


@router.post("")
def create_transfer(payload: TransferCreate, request: Request,
                    auth: AuthContext = Depends(require_auth)) -> dict:
    service = _service(request)
    return _run(lambda: service.create(auth.actor, [item.model_dump() for item in payload.files], payload.options))


@router.get("/{transfer_id}")
def get_transfer(transfer_id: str, request: Request,
                 auth: AuthContext = Depends(require_auth)) -> dict:
    return _run(lambda: _service(request).status(transfer_id, auth.actor))


@router.put("/{transfer_id}/files/{index}")
async def put_transfer_chunk(transfer_id: str, index: int, request: Request,
                             offset: int, auth: AuthContext = Depends(require_auth)) -> dict:
    service = _service(request)
    # Read at most one chunk + sentinel so hostile Content-Length is never trusted.
    async def read_chunk() -> bytes:
        chunks = bytearray()
        async for part in request.stream():
            chunks.extend(part)
            if len(chunks) > service.config.chunk_bytes:
                break
        return bytes(chunks)
    chunk = await read_chunk()
    if len(chunk) > service.config.chunk_bytes:
        raise HTTPException(status_code=413, detail="Chunk exceeds the configured limit.")
    return _run(lambda: service.append(transfer_id, auth.actor, index, offset, chunk))


@router.post("/{transfer_id}/complete")
async def complete_transfer(transfer_id: str, request: Request,
                            auth: AuthContext = Depends(require_auth)) -> dict:
    service = _service(request)
    try:
        return await anyio.to_thread.run_sync(lambda: _complete(service, transfer_id, auth.actor))
    except TransferError as exc:
        raise HTTPException(status_code=exc.status, detail=str(exc)) from exc


def _complete(service: TransferService, transfer_id: str, actor: str) -> dict:
    with _DB_WRITE_LOCK:
        return service.complete(transfer_id, actor)


@router.delete("/{transfer_id}", status_code=204)
def delete_transfer(transfer_id: str, request: Request,
                    auth: AuthContext = Depends(require_auth)) -> Response:
    _run(lambda: _service(request).delete(transfer_id, auth.actor))
    return Response(status_code=204)
