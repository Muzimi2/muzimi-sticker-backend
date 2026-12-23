"""Verification tests for Stage 1 direct GIF/image/ZIP upload (`POST /api/v1/pipeline/collect/upload`)."""

from __future__ import annotations

import io
from pathlib import Path
import time
from typing import Any
import zipfile

from fastapi.testclient import TestClient
from PIL import Image, ImageDraw
import pytest

from server.app import create_app
from server.config import BackendSettings
from server.db import connect_backend_db, init_backend_db


def _make_settings(
    tmp_path: Path,
    *,
    api_bearer_token: str = "",
) -> BackendSettings:
    lib_root = tmp_path / "library"
    lib_root.mkdir(parents=True, exist_ok=True)
    return BackendSettings(
        backend_host="127.0.0.1",
        backend_port=8000,
        api_auth_mode="",
        api_bearer_token=api_bearer_token,
        api_bearer_tokens="",
        library_root=lib_root,
        catalog_db=lib_root / "catalog.sqlite",
        tg_channel_id="@muzimi2",
        llm_copy_provider="",
        llm_copy_api_key="",
        vlm_provider="",
        vlm_api_key="",
    )


def _make_animated_gif_bytes(color: tuple[int, int, int] = (230, 80, 120)) -> bytes:
    frames: list[Image.Image] = []
    for i in range(3):
        im = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
        draw = ImageDraw.Draw(im)
        draw.ellipse([8 + i * 4, 8, 48 + i * 4, 48], fill=(*color, 255))
        frames.append(im)
    buf = io.BytesIO()
    frames[0].save(buf, format="GIF", save_all=True, append_images=frames[1:], duration=90, loop=0)
    return buf.getvalue()


def _make_png_bytes(color: tuple[int, int, int] = (60, 180, 240)) -> bytes:
    im = Image.new("RGBA", (80, 60), (*color, 255))
    buf = io.BytesIO()
    im.save(buf, format="PNG")
    return buf.getvalue()


def _make_webp_bytes(color: tuple[int, int, int] = (120, 220, 90)) -> bytes:
    im = Image.new("RGBA", (72, 72), (*color, 255))
    buf = io.BytesIO()
    im.save(buf, format="WEBP")
    return buf.getvalue()


def _wait_for_job(client: TestClient, job_id: str, timeout_s: float = 10.0) -> dict[str, Any]:
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        r = client.get(f"/api/v1/jobs/{job_id}")
        assert r.status_code == 200
        data = r.json()
        if data["status"] in ("succeeded", "failed", "cancelled"):
            return data
        time.sleep(0.03)
    raise AssertionError(f"Job {job_id} timed out")


def test_single_and_multi_file_upload_persists_catalog_and_streams_media(tmp_path: Path) -> None:
    """Upload synthetic animated GIF, static PNG, and WebP; verify library layout, DB rows, and 200 media streaming."""
    settings = _make_settings(tmp_path)
    init_backend_db(settings.catalog_db)

    gif_bytes = _make_animated_gif_bytes()
    png_bytes = _make_png_bytes()
    webp_bytes = _make_webp_bytes()

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        resp = client.post(
            "/api/v1/pipeline/collect/upload",
            files=[
                ("files", ("wave.gif", gif_bytes, "image/gif")),
                ("files", ("smile.png", png_bytes, "image/png")),
                ("files", ("sparkle.webp", webp_bytes, "image/webp")),
            ],
            data={
                "work": "东方Project",
                "work_minor": "东方红魔乡",
                "character": "博丽灵梦",
                "artist": "TestArtist",
                "version": "A版",
            },
        )
        assert resp.status_code == 200, resp.text
        body = resp.json()
        assert body["ok"] is True
        assert body["uploaded_count"] == 3
        assert body["duplicate_count"] == 0
        assert body["failed_count"] == 0
        assert len(body["sticker_ids"]) == 3
        assert body["convert_job"] is None

        items_by_name = {it["filename"]: it for it in body["items"]}
        assert items_by_name["wave.gif"]["is_animated"] is True
        assert items_by_name["wave.gif"]["width"] == 64
        assert items_by_name["wave.gif"]["height"] == 64
        assert items_by_name["smile.png"]["is_animated"] is False
        assert items_by_name["smile.png"]["width"] == 80
        assert items_by_name["smile.png"]["height"] == 60
        assert items_by_name["sparkle.webp"]["width"] == 72

        expected_bytes = {
            "wave.gif": gif_bytes,
            "smile.png": png_bytes,
            "sparkle.webp": webp_bytes,
        }
        for name, item in items_by_name.items():
            assert item["status"] == "organized"
            assert item["sticker_id"] is not None
            assert "/A版/raw/" in item["local_path"]
            saved_file = settings.library_root / item["local_path"]
            assert saved_file.is_file()
            assert saved_file.read_bytes() == expected_bytes[name]

            # Media streaming URL works with HTTP 200
            media_url = item["media_url"]
            assert media_url == f"/api/v1/media/stickers/{item['sticker_id']}?kind=raw"
            r_media = client.get(media_url)
            assert r_media.status_code == 200
            assert r_media.content == expected_bytes[name]

        # Verify SQLite rows
        conn = connect_backend_db(settings.catalog_db)
        try:
            rows = conn.execute(
                "SELECT sticker_id, source_site, status, sha256, dhash FROM stickers ORDER BY sticker_id ASC"
            ).fetchall()
            assert len(rows) == 3
            assert all(r["source_site"] == "manual_upload" for r in rows)
            assert all(r["status"] == "organized" for r in rows)
            assert all(r["sha256"] and r["dhash"] for r in rows)
        finally:
            conn.close()


def test_zip_upload_extracts_valid_skips_macosx_and_rejects_zip_slip(tmp_path: Path) -> None:
    """ZIP archive extracts valid GIF/PNG, skips __MACOSX junk, and rejects ../../evil.gif per-item."""
    settings = _make_settings(tmp_path)
    init_backend_db(settings.catalog_db)

    gif_bytes = _make_animated_gif_bytes((200, 100, 50))
    png_bytes = _make_png_bytes((50, 200, 150))

    zip_buf = io.BytesIO()
    with zipfile.ZipFile(zip_buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("pack/good_anim.gif", gif_bytes)
        zf.writestr("pack/good_static.png", png_bytes)
        zf.writestr("__MACOSX/pack/._good_anim.gif", b"mac-resource-fork")
        zf.writestr("pack/.DS_Store", b"finder-junk")
        zf.writestr("../../evil.gif", gif_bytes)
    zip_bytes = zip_buf.getvalue()

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        resp = client.post(
            "/api/v1/pipeline/collect/upload",
            files=[("files", ("bundle.zip", zip_bytes, "application/zip"))],
            data={"collection_name": "my_zip_bundle"},
        )
        assert resp.status_code == 200, resp.text
        body = resp.json()
        assert body["uploaded_count"] == 2
        assert body["failed_count"] == 1
        assert body["ok"] is False  # failed_count > 0

        items_by_name = {it["filename"]: it for it in body["items"]}
        assert set(items_by_name.keys()) == {
            "bundle.zip/pack/good_anim.gif",
            "bundle.zip/pack/good_static.png",
            "bundle.zip/../../evil.gif",
        }
        assert items_by_name["bundle.zip/pack/good_anim.gif"]["status"] == "organized"
        assert items_by_name["bundle.zip/pack/good_anim.gif"]["local_path"].startswith(
            "_collections/my_zip_bundle/raw/"
        )
        assert items_by_name["bundle.zip/pack/good_static.png"]["status"] == "organized"
        assert items_by_name["bundle.zip/pack/good_static.png"]["local_path"].startswith(
            "_collections/my_zip_bundle/raw/"
        )

        evil_item = items_by_name["bundle.zip/../../evil.gif"]
        assert evil_item["status"] == "failed"
        assert "zip-slip" in evil_item["error"].lower()
        assert not (tmp_path / "evil.gif").exists()
        assert not (settings.library_root.parent / "evil.gif").exists()


def test_deduplication_keep_duplicates_and_corrupt_file_isolation(tmp_path: Path) -> None:
    """Verify SHA-256 deduplication vs keep_duplicates=true and per-item corrupt file isolation."""
    settings = _make_settings(tmp_path)
    init_backend_db(settings.catalog_db)

    gif_bytes = _make_animated_gif_bytes((150, 90, 220))
    corrupt_bytes = b"NOT_A_VALID_GIF_PAYLOAD_123456"

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        # 1. Mixed batch: valid GIF + identical duplicate in same batch + corrupt GIF
        r1 = client.post(
            "/api/v1/pipeline/collect/upload",
            files=[
                ("files", ("first.gif", gif_bytes, "image/gif")),
                ("files", ("dup_in_batch.gif", gif_bytes, "image/gif")),
                ("files", ("broken.gif", corrupt_bytes, "image/gif")),
            ],
            data={"collection_name": "dedup_test"},
        )
        assert r1.status_code == 200
        b1 = r1.json()
        assert b1["uploaded_count"] == 1
        assert b1["duplicate_count"] == 1
        assert b1["failed_count"] == 1
        first_sid = b1["sticker_ids"][0]

        by_name_1 = {it["filename"]: it for it in b1["items"]}
        assert by_name_1["first.gif"]["status"] == "organized"
        assert by_name_1["first.gif"]["local_path"] == "_collections/dedup_test/raw/first.gif"
        assert by_name_1["dup_in_batch.gif"]["status"] == "duplicate_skipped"
        assert by_name_1["dup_in_batch.gif"]["duplicate_of_sticker_id"] == first_sid
        assert by_name_1["dup_in_batch.gif"]["sticker_id"] is None
        assert by_name_1["broken.gif"]["status"] == "failed"
        assert by_name_1["broken.gif"]["error"]

        # 2. Cross-request duplicate skipped when keep_duplicates=false
        r2 = client.post(
            "/api/v1/pipeline/collect/upload",
            files=[("files", ("first.gif", gif_bytes, "image/gif"))],
            data={"collection_name": "dedup_test", "keep_duplicates": "false"},
        )
        assert r2.status_code == 200
        b2 = r2.json()
        assert b2["uploaded_count"] == 0
        assert b2["duplicate_count"] == 1
        assert b2["items"][0]["status"] == "duplicate_skipped"
        assert b2["items"][0]["duplicate_of_sticker_id"] == first_sid

        # 3. keep_duplicates=true stores with hash-suffixed filename & allocates new sticker_id
        r3 = client.post(
            "/api/v1/pipeline/collect/upload",
            files=[("files", ("first.gif", gif_bytes, "image/gif"))],
            data={"collection_name": "dedup_test", "keep_duplicates": "true"},
        )
        assert r3.status_code == 200
        b3 = r3.json()
        assert b3["uploaded_count"] == 1
        assert b3["duplicate_count"] == 0
        new_sid = b3["sticker_ids"][0]
        assert new_sid != first_sid
        new_rel = b3["items"][0]["local_path"]
        assert new_rel.startswith("_collections/dedup_test/raw/first_")
        assert (settings.library_root / new_rel).is_file()


def test_auto_convert_enqueues_job_with_sticker_ids_and_gpu_flag(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """auto_convert=true dispatches ('convert', 'convert') with uploaded sticker_ids and accurate requires_gpu."""
    settings = _make_settings(tmp_path)
    init_backend_db(settings.catalog_db)

    recorded_calls: list[dict[str, Any]] = []

    def fake_convert_handler(params: dict[str, Any], progress_cb, cancel_event) -> dict[str, Any]:
        recorded_calls.append(dict(params))
        progress_cb(1, 1, "mock converted")
        return {"ok": True, "converted_ids": params.get("sticker_ids")}

    app = create_app(settings)
    app.state.job_manager.register_handler("convert", "convert", fake_convert_handler)

    gif_cpu = _make_animated_gif_bytes((10, 120, 230))
    gif_gpu = _make_animated_gif_bytes((240, 180, 20))

    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        # 1. CPU auto_convert (upscale="none" -> requires_gpu=False)
        r_cpu = client.post(
            "/api/v1/pipeline/collect/upload",
            files=[("files", ("cpu.gif", gif_cpu, "image/gif"))],
            data={"auto_convert": "true", "upscale": "none"},
        )
        assert r_cpu.status_code == 200
        b_cpu = r_cpu.json()
        assert b_cpu["convert_job"] is not None
        assert b_cpu["convert_job"]["stage"] == "convert"
        assert b_cpu["convert_job"]["action"] == "convert"
        assert b_cpu["convert_job"]["requires_gpu"] is False
        assert b_cpu["convert_job"]["params"]["sticker_ids"] == b_cpu["sticker_ids"]
        done_cpu = _wait_for_job(client, b_cpu["convert_job"]["job_id"])
        assert done_cpu["status"] == "succeeded"
        assert done_cpu["result"]["converted_ids"] == b_cpu["sticker_ids"]

        # 2. GPU auto_convert (upscale="cugan_4x_d3" -> requires_gpu=True)
        r_gpu = client.post(
            "/api/v1/pipeline/collect/upload",
            files=[("files", ("gpu.gif", gif_gpu, "image/gif"))],
            data={"auto_convert": "true", "upscale": "cugan_4x_d3", "antiflicker": "hybrid_mc"},
        )
        assert r_gpu.status_code == 200
        b_gpu = r_gpu.json()
        assert b_gpu["convert_job"] is not None
        assert b_gpu["convert_job"]["requires_gpu"] is True
        assert b_gpu["convert_job"]["params"]["sticker_ids"] == b_gpu["sticker_ids"]
        assert b_gpu["convert_job"]["params"]["upscale"] == "cugan_4x_d3"
        assert b_gpu["convert_job"]["params"]["antiflicker"] == "hybrid_mc"
        done_gpu = _wait_for_job(client, b_gpu["convert_job"]["job_id"])
        assert done_gpu["status"] == "succeeded"

    assert len(recorded_calls) == 2


def test_upload_auth_401_and_oversize_413(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Verify Bearer auth returns 401 when missing/wrong and oversize upload returns 413."""
    token = "upload-secret-bearer-token-456"
    settings = _make_settings(tmp_path, api_bearer_token=token)
    init_backend_db(settings.catalog_db)

    png_bytes = _make_png_bytes((200, 50, 200))
    app = create_app(settings)

    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        # Missing Bearer token -> 401
        r_no_auth = client.post(
            "/api/v1/pipeline/collect/upload",
            files=[("files", ("a.png", png_bytes, "image/png"))],
        )
        assert r_no_auth.status_code == 401

        # Wrong Bearer token -> 401
        r_wrong = client.post(
            "/api/v1/pipeline/collect/upload",
            files=[("files", ("a.png", png_bytes, "image/png"))],
            headers={"Authorization": "Bearer wrong-token"},
        )
        assert r_wrong.status_code == 401

        # Valid Bearer token -> 200
        r_ok = client.post(
            "/api/v1/pipeline/collect/upload",
            files=[("files", ("a.png", png_bytes, "image/png"))],
            headers={"Authorization": f"Bearer {token}"},
        )
        assert r_ok.status_code == 200
        assert r_ok.json()["uploaded_count"] == 1

        # Exceeding per-file limit -> 413
        import server.routers.jobs as jobs_router

        monkeypatch.setattr(jobs_router, "MAX_UPLOAD_FILE_BYTES", 32)
        r_big = client.post(
            "/api/v1/pipeline/collect/upload",
            files=[("files", ("big.png", png_bytes, "image/png"))],
            headers={"Authorization": f"Bearer {token}"},
        )
        assert r_big.status_code == 413
