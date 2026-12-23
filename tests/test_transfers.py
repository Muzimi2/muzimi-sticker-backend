"""Isolated in-memory-client tests for resumable private uploads."""

from __future__ import annotations

import hashlib
import io
from pathlib import Path

from fastapi.testclient import TestClient
from PIL import Image
import pytest

from server.app import create_app
from server.config import BackendSettings
from server.db import init_backend_db
from server.routers.transfers import _SERVICES
from server.services.transfer_service import TransferError


def _settings(tmp_path: Path) -> BackendSettings:
    library = tmp_path / "isolated-library"
    library.mkdir()
    return BackendSettings(
        library_root=library,
        catalog_db=library / "catalog.sqlite",
        api_bearer_token="test-token",
    )


def _png() -> bytes:
    buffer = io.BytesIO()
    Image.new("RGB", (96, 72), (80, 120, 210)).save(buffer, format="PNG")
    return buffer.getvalue()


def _begin(client: TestClient, data: bytes) -> str:
    response = client.post("/api/v1/transfers", json={"files": [{
        "filename": "smile.png", "size": len(data), "sha256": hashlib.sha256(data).hexdigest(),
    }], "options": {"collection_name": "test-transfer"}})
    assert response.status_code == 200, response.text
    return response.json()["transfer_id"]


def test_chunks_resume_after_disconnect_and_complete_to_manual_ingest(tmp_path: Path) -> None:
    settings = _settings(tmp_path)
    init_backend_db(settings.catalog_db)
    _SERVICES.clear()
    data = _png()
    app = create_app(settings)
    with TestClient(app, headers={"Authorization": "Bearer test-token"}) as client:
        transfer_id = _begin(client, data)
        state = client.get(f"/api/v1/transfers/{transfer_id}").json()
        chunk_bytes = state["chunk_bytes"]
        first = data[:chunk_bytes]
        acknowledged = client.put(f"/api/v1/transfers/{transfer_id}/files/0?offset=0", content=first)
        assert acknowledged.status_code == 200
        assert acknowledged.json()["offset"] == len(first)
        # A stale retransmission is harmless and reports the durable expected offset.
        retry = client.put(f"/api/v1/transfers/{transfer_id}/files/0?offset=0", content=first)
        assert retry.json() == {"offset": len(first), "accepted": 0}
        assert client.get(f"/api/v1/transfers/{transfer_id}").json()["offsets"] == [len(first)]

        offset = len(first)
        while offset < len(data):
            chunk = data[offset:offset + chunk_bytes]
            response = client.put(f"/api/v1/transfers/{transfer_id}/files/0?offset={offset}", content=chunk)
            assert response.status_code == 200, response.text
            offset = response.json()["offset"]
        result = client.post(f"/api/v1/transfers/{transfer_id}/complete")
        assert result.status_code == 200, result.text
        assert len(result.json()["sticker_ids"]) == 1
        assert result.json()["items"][0]["status"] == "organized"
        assert client.post(f"/api/v1/transfers/{transfer_id}/complete").json() == result.json()


def test_actor_isolation_and_hash_validation(tmp_path: Path) -> None:
    settings = _settings(tmp_path)
    init_backend_db(settings.catalog_db)
    _SERVICES.clear()
    app = create_app(settings)
    data = _png()
    with TestClient(app, headers={"Authorization": "Bearer test-token"}) as client:
        transfer_id = _begin(client, data)
        service = next(iter(_SERVICES.values()))
        try:
            service.status(transfer_id, "different-device")
            assert False, "another actor must not find this transfer"
        except TransferError as exc:
            assert exc.status == 404
        bad = client.post("/api/v1/transfers", json={"files": [{
            "filename": "smile.png", "size": len(data), "sha256": "a" * 64,
        }]})
        assert bad.status_code == 200
        bad_id = bad.json()["transfer_id"]
        assert client.put(f"/api/v1/transfers/{bad_id}/files/0?offset=0", content=data).status_code == 200
        mismatch = client.post(f"/api/v1/transfers/{bad_id}/complete")
        assert mismatch.status_code == 422
        with pytest.raises(TransferError) as denied:
            service.status(transfer_id, "different-device")
        assert denied.value.status == 404
