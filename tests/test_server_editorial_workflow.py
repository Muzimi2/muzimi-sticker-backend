"""Isolated backend tests for startup recovery, editorial ledger, workflows, and approved sync."""

from __future__ import annotations

import json
from pathlib import Path
import time
from typing import Any

from fastapi.testclient import TestClient
import pytest

from draft.db import upsert_channel_post
from pack.db import connect_pack_db, upsert_tg_pack, upsert_tg_pack_item
from pack.schema import load_manifest
from server.app import create_app
from server.auth import AuthContext, require_auth
from server.config import BackendSettings
from server.db import connect_backend_db, init_backend_db, write_tx


def _settings(tmp_path: Path, *, token: str = "") -> BackendSettings:
    lib = tmp_path / "library"
    lib.mkdir(parents=True, exist_ok=True)
    return BackendSettings(
        library_root=lib,
        catalog_db=lib / "catalog.sqlite",
        backend_host="127.0.0.1",
        api_auth_mode="bearer" if token else "",
        api_bearer_token=token,
    )


def _auth_client(app: Any) -> TestClient:
    app.dependency_overrides[require_auth] = lambda: AuthContext(True, "local-open", "test")
    return TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000))


def test_startup_transaction_creates_editorial_workflow_tables_and_recovers_approvals(tmp_path: Path) -> None:
    cfg = _settings(tmp_path, token="test-token")
    init_backend_db(cfg.catalog_db)
    now = time.time()
    with write_tx(cfg.catalog_db) as conn:
        conn.execute(
            "INSERT OR REPLACE INTO remote_approvals VALUES('publish','d1','user','fp1','pid-sending',?,'sending')",
            (now + 300,),
        )
        conn.execute(
            "INSERT OR REPLACE INTO remote_approvals VALUES('publish','d2','user','fp2','pid-ready',?,'ready')",
            (now + 300,),
        )
        conn.execute(
            "INSERT OR REPLACE INTO remote_approvals VALUES('sync','p1','user','fp3','pid-queued',?,'queued')",
            (now + 300,),
        )
        conn.execute(
            "INSERT INTO workflows(workflow_id,status,upscale,antiflicker,created_at,updated_at) "
            "VALUES('w1','running','none','none','now','now')"
        )
        conn.execute(
            "INSERT INTO workflow_items(workflow_id,sticker_id,status,stage) VALUES('w1',9,'running','convert')"
        )
    conn = connect_backend_db(cfg.catalog_db)
    try:
        names = {
            row[0]
            for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
        }
    finally:
        conn.close()
    assert {"editorial_ideas", "publications", "remote_approvals", "workflows", "workflow_items"} <= names

    # Second startup transaction converts in-flight sends to uncertain and clears ephemeral claims.
    init_backend_db(cfg.catalog_db)
    with write_tx(cfg.catalog_db) as conn:
        phases = {
            str(row["preflight_id"]): str(row["phase"])
            for row in conn.execute("SELECT preflight_id, phase FROM remote_approvals").fetchall()
        }
    assert phases == {"pid-sending": "uncertain"}

    app = create_app(cfg)
    with TestClient(app) as client:
        workflows = client.get("/api/v1/workflows", headers={"Authorization": "Bearer test-token"})
        assert workflows.status_code == 200
        body = workflows.json()
        assert body["items"][0]["status"] == "failed"
        assert body["items"][0]["items"][0]["status"] == "failed"


def _seed_publish_draft(cfg: BackendSettings, draft_key: str) -> dict[str, Path]:
    base = cfg.library_root / "Work" / "Char" / "Artist"
    draft_dir = base / "draft" / draft_key
    draft_dir.mkdir(parents=True, exist_ok=True)
    mp4 = draft_dir / "preview_grid.mp4"
    png = draft_dir / "preview_grid.png"
    md = draft_dir / "post_draft.md"
    webm = base / "A" / "webm" / "00001_wave.webm"
    webm.parent.mkdir(parents=True, exist_ok=True)
    webm.write_bytes(b"\x1a\x45\xdf\xa3" + b"WEBM" * 20)
    mp4.write_bytes(b"\x00\x00\x00\x18ftypmp42" + b"VIDEO" * 40)
    png.write_bytes(b"\x89PNG\r\n\x1a\n" + b"PNGDATA" * 20)
    md.write_text(
        "# Draft\n\n<!-- TELEGRAM_HTML_START -->\n<b>Hello @muzimi2</b>\n<!-- TELEGRAM_HTML_END -->\n",
        encoding="utf-8",
    )
    manifest = base / "pack" / "manifest.json"
    manifest.parent.mkdir(parents=True, exist_ok=True)
    manifest.write_text(
        json.dumps(
            {
                "pack": {
                    "base_slug": "char_a",
                    "title": "Char A @muzimi2",
                    "artist_name": "Artist",
                    "character_name": "Char",
                    "versions": ["A"],
                    "version": "A",
                },
                "items": [
                    {
                        "order": 1,
                        "item_key": "sid:1",
                        "sticker_id": 1,
                        "version": "A",
                        "webm_path": str(webm),
                        "emoji_list": ["😀"],
                        "keywords": ["smile"],
                        "caption": "smile",
                        "reviewed": True,
                        "excluded": False,
                    }
                ],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    conn = connect_backend_db(cfg.catalog_db)
    try:
        upsert_channel_post(
            conn,
            draft_key=draft_key,
            character_name="Char",
            artist_name="Artist",
            variant="A",
            title="Char A @muzimi2",
            pack_names=["char_a"],
            pack_urls=["https://t.me/addstickers/char_a"],
            manifest_paths=[str(manifest)],
            sticker_count=1,
            draft_dir=draft_dir,
            post_draft_path=md,
            preview_grid_paths=[png],
            animated_grid_path=mp4,
            channel_id="@muzimi2",
        )
        conn.commit()
    finally:
        conn.close()
    return {"mp4": mp4, "png": png, "md": md, "manifest": manifest}


def test_editorial_routes_ideas_publications_archive_and_uncertain_reconcile(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("TG_BOT_TOKEN", "99999999:FAKE_TOKEN_FOR_TEST_ONLY")
    cfg = _settings(tmp_path, token="test-token")
    init_backend_db(cfg.catalog_db)
    fx = _seed_publish_draft(cfg, "draft_ok")
    fx2 = _seed_publish_draft(cfg, "draft_uncertain")

    app = create_app(cfg)
    headers = {"Authorization": "Bearer test-token"}
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        for path in ("/api/v1/ideas", "/api/v1/publications", "/api/v1/workflows", "/api/v1/transfers/x"):
            assert client.get(path).status_code == 401

        created = client.post(
            "/api/v1/ideas",
            headers=headers,
            json={"title": "Make a pack", "feedback": "from review", "priority": "high", "batch_id": "b1"},
        )
        assert created.status_code == 200, created.text
        idea = created.json()
        assert idea["status"] == "planned" and idea["completed_at"] == ""
        patched = client.patch(
            f"/api/v1/ideas/{idea['idea_id']}",
            headers=headers,
            json={"status": "done", "completion_note": "done"},
        )
        assert patched.status_code == 200 and patched.json()["completed_at"] != ""
        assert client.patch("/api/v1/ideas/missing", headers=headers, json={"title": "x"}).status_code == 404
        assert client.post("/api/v1/ideas", headers=headers, json={"title": ""}).status_code == 422
        listed = client.get("/api/v1/ideas?status=done&q=pack", headers=headers)
        assert listed.status_code == 200 and listed.json()["total"] == 1

        from shared.tg_client import TelegramBotClient

        sent: list[dict[str, Any]] = []

        def fake_send_animation(self: Any, chat_id: str, video_path: Path, **kw: Any) -> dict[str, Any]:
            sent.append({"chat_id": chat_id, "path": str(video_path), **kw})
            return {"message_id": 9001}

        monkeypatch.setattr(TelegramBotClient, "send_animation", fake_send_animation)

        dry = client.post("/api/v1/drafts/draft_ok/publish", headers=headers, json={})
        assert dry.status_code == 200 and dry.json()["valid"] is True
        preflight_id = dry.json()["preflight_id"]
        assert preflight_id
        assert sent == []
        published = client.post(
            "/api/v1/drafts/draft_ok/publish",
            headers=headers,
            json={"execute": True, "confirm": True, "preflight_id": preflight_id},
        )
        assert published.status_code == 200, published.text
        assert published.json()["executed"] is True
        assert published.json()["message_ids"] == [9001]
        pub_id = published.json()["publication_id"]
        assert pub_id

        pubs = client.get("/api/v1/publications?draft_key=draft_ok", headers=headers)
        assert pubs.status_code == 200
        item = pubs.json()["items"][0]
        assert item["publication_id"] == pub_id and item["legacy"] is False
        assert item["telegram_html"].startswith("<b>Hello")
        assert item["media_urls"] == [f"/api/v1/publications/{pub_id}/media/0"]

        # Snapshot copy is immutable after publication even if draft markdown changes.
        fx["md"].write_text(
            "# Draft\n\n<!-- TELEGRAM_HTML_START -->\n<b>Changed later</b>\n<!-- TELEGRAM_HTML_END -->\n",
            encoding="utf-8",
        )
        pubs_again = client.get("/api/v1/publications?draft_key=draft_ok", headers=headers).json()
        assert pubs_again["items"][0]["telegram_html"] == item["telegram_html"]

        ranged = client.get(
            f"/api/v1/publications/{pub_id}/media/0",
            headers={**headers, "Range": "bytes=0-3"},
        )
        assert ranged.status_code == 206
        assert ranged.headers["content-range"].startswith("bytes 0-3/")
        assert ranged.content == fx["mp4"].read_bytes()[:4]

        # Uncertain network outcome must stay blocked until explicit manual reconcile.
        def timeout_send(self: Any, chat_id: str, video_path: Path, **kw: Any) -> dict[str, Any]:
            raise TimeoutError("socket timed out")

        monkeypatch.setattr(TelegramBotClient, "send_animation", timeout_send)
        other_dry = client.post("/api/v1/drafts/draft_uncertain/publish", headers=headers, json={})
        assert other_dry.status_code == 200
        uncertain = client.post(
            "/api/v1/drafts/draft_uncertain/publish",
            headers=headers,
            json={"execute": True, "confirm": True, "preflight_id": other_dry.json()["preflight_id"]},
        )
        assert uncertain.status_code == 200, uncertain.text
        assert uncertain.json()["status"] == "uncertain"
        assert "uncertain" in uncertain.json()["error_msg"].lower()
        assert client.post("/api/v1/drafts/draft_uncertain/publish", headers=headers, json={}).status_code == 409
        pub2 = client.get("/api/v1/publications?draft_key=draft_uncertain", headers=headers).json()["items"][0]
        assert pub2["status"] == "uncertain"
        assert client.post(
            f"/api/v1/publications/{pub2['publication_id']}/reconcile",
            headers=headers,
            json={"confirm": False, "published": True, "message_ids": [777]},
        ).status_code == 400
        reconciled = client.post(
            f"/api/v1/publications/{pub2['publication_id']}/reconcile",
            headers=headers,
            json={"confirm": True, "published": True, "message_ids": [777]},
        )
        assert reconciled.status_code == 200
        assert client.get("/api/v1/publications?draft_key=draft_uncertain", headers=headers).json()["items"][0]["message_ids"] == [777]
        assert client.post(
            f"/api/v1/publications/{pub2['publication_id']}/reconcile",
            headers=headers,
            json={"confirm": True, "published": False, "message_ids": []},
        ).status_code == 409


def _seed_workflow_sticker(db_path: Path, sid: int, *, artist: str, character: str, version: str = "A") -> None:
    init_backend_db(db_path)
    from shared.catalog import connect_catalog

    conn = connect_catalog(db_path)
    try:
        conn.execute(
            "INSERT INTO stickers(sticker_id,source_site,work,work_minor,character_name,artist_name,version,"
            "gif_url,local_path,status,width,height,n_frames,sha256) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (sid, "manual_upload", "Work", "Minor", character, artist, version,
             f"manual://{sid}", f"raw/{sid}.gif", "organized", 8, 8, 1, str(sid)),
        )
        conn.commit()
    finally:
        conn.close()


def test_workflow_mounts_draft_mapping_and_confirm_resume(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    cfg = _settings(tmp_path)
    _seed_workflow_sticker(cfg.catalog_db, 1, artist="ArtistA", character="CharA")
    _seed_workflow_sticker(cfg.catalog_db, 2, artist="ArtistB", character="CharB")
    _seed_workflow_sticker(cfg.catalog_db, 3, artist="manual", character="general")

    manifests: dict[int, Path] = {}
    for sid in (1, 2, 3):
        mpath = cfg.library_root / f"auto/sid{sid}/pack/manifest.json"
        mpath.parent.mkdir(parents=True, exist_ok=True)
        mpath.write_text(
            json.dumps(
                {
                    "pack": {
                        "base_slug": f"pack{sid}",
                        "title": f"Pack {sid}",
                        "artist_name": f"Artist{sid}",
                        "character_name": f"Char{sid}",
                        "versions": ["A"],
                    },
                    "items": [{"order": 1, "item_key": f"sid:{sid}", "sticker_id": sid, "version": "A"}],
                },
                ensure_ascii=False,
            ),
            encoding="utf-8",
        )
        manifests[sid] = mpath

    def fake_convert(**kw: Any) -> dict[str, Any]:
        return {"ok": True, "failed": 0, "cancelled": False, "failures": [], "succeeded": len(kw["sticker_ids"])}

    def fake_plan(**kw: Any) -> dict[str, Any]:
        return {
            "packs": [
                {"manifest_path": str(manifests[sid]), "base_slug": f"pack{sid}"}
                for sid in kw["sticker_ids"]
                if sid in manifests
            ]
        }

    def fake_build(**kw: Any) -> dict[str, Any]:
        drafts = []
        conn = connect_backend_db(cfg.catalog_db)
        try:
            for mpath in kw["manifests"]:
                manifest = load_manifest(Path(mpath))
                base_slug = str((manifest.get("pack") or {}).get("base_slug") or "pack")
                draft_key = f"draft_{base_slug}"
                draft_dir = cfg.library_root / base_slug / "draft" / base_slug
                draft_dir.mkdir(parents=True, exist_ok=True)
                md = draft_dir / "post_draft.md"
                md.write_text("# Draft\n\n```html\n<b>Draft</b>\n```\n", encoding="utf-8")
                upsert_channel_post(
                    conn,
                    draft_key=draft_key,
                    character_name=str((manifest.get("pack") or {}).get("character_name") or ""),
                    artist_name=str((manifest.get("pack") or {}).get("artist_name") or ""),
                    title=f"Pack {base_slug}",
                    pack_names=[base_slug],
                    pack_urls=[],
                    manifest_paths=[str(mpath)],
                    sticker_count=1,
                    draft_dir=draft_dir,
                    post_draft_path=md,
                    preview_grid_paths=[draft_dir / "preview_grid.png"],
                    animated_grid_path=None,
                    channel_id="@muzimi2",
                )
                drafts.append({"draft_key": draft_key, "manifest_path": str(mpath)})
            conn.commit()
        finally:
            conn.close()
        return {"drafts": drafts, "stats": {"cancelled": False}}

    monkeypatch.setattr("convert.convert_webm.run_conversion_batch", fake_convert)
    monkeypatch.setattr("pack.batch_pack.plan_batch_packs", fake_plan)
    monkeypatch.setattr("draft.publish.build_channel_drafts", fake_build)

    app = create_app(cfg)
    with _auth_client(app) as client:
        created = client.post("/api/v1/workflows", json={"sticker_ids": [1, 2, 3]})
        assert created.status_code == 202, created.text
        wid = created.json()["workflow_id"]
        deadline = time.monotonic() + 10
        obj: dict[str, Any] = {}
        while time.monotonic() < deadline:
            obj = client.get(f"/api/v1/workflows/{wid}").json()
            job = client.get(f"/api/v1/jobs/{obj['job_id']}").json()
            if job["status"] in {"succeeded", "failed", "cancelled"}:
                break
            time.sleep(0.02)
        assert job["status"] == "succeeded", job
        obj = client.get(f"/api/v1/workflows/{wid}").json()
        items = {x["sticker_id"]: x for x in obj["items"]}
        assert obj["status"] == "needs_confirmation"
        assert items[1]["status"] == "completed" and items[1]["draft_key"] == "draft_pack1"
        assert items[2]["status"] == "completed" and items[2]["draft_key"] == "draft_pack2"
        assert items[3]["status"] == "needs_confirmation"

        confirmed = client.post(
            f"/api/v1/workflows/{wid}/confirm",
            json={"sticker_ids": [3], "artist": "ArtistC", "character": "CharC", "version": "A"},
        )
        assert confirmed.status_code == 202, confirmed.text
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            obj = client.get(f"/api/v1/workflows/{wid}").json()
            job = client.get(f"/api/v1/jobs/{obj['job_id']}").json()
            if job["status"] in {"succeeded", "failed", "cancelled"}:
                break
            time.sleep(0.02)
        assert job["status"] == "succeeded", job
        obj = client.get(f"/api/v1/workflows/{wid}").json()
        items = {x["sticker_id"]: x for x in obj["items"]}
        assert items[3]["artist"] == "ArtistC" and items[3]["status"] == "completed"
        assert items[3]["draft_key"] == "draft_pack3"
        assert obj["status"] == "completed"
        with connect_backend_db(cfg.catalog_db) as conn:
            assert conn.execute("SELECT COUNT(*) FROM publications").fetchone()[0] == 0


def test_workflow_conversion_failure_tuple_is_reported_without_stuck_items(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    cfg = _settings(tmp_path)
    _seed_workflow_sticker(cfg.catalog_db, 4, artist="ArtistD", character="CharD")
    monkeypatch.setattr(
        "convert.convert_webm.run_conversion_batch",
        lambda **kw: {"ok": False, "failed": 1, "cancelled": False, "failures": [(4, "bad gif")]},
    )
    app = create_app(cfg)
    with _auth_client(app) as client:
        created = client.post("/api/v1/workflows", json={"sticker_ids": [4]})
        assert created.status_code == 202
        wid = created.json()["workflow_id"]
        deadline = time.monotonic() + 10
        obj: dict[str, Any] = {}
        while time.monotonic() < deadline:
            obj = client.get(f"/api/v1/workflows/{wid}").json()
            job = client.get(f"/api/v1/jobs/{obj['job_id']}").json()
            if job["status"] in {"succeeded", "failed", "cancelled"}:
                break
            time.sleep(0.02)
        assert job["status"] == "failed"
        obj = client.get(f"/api/v1/workflows/{wid}").json()
        assert obj["status"] == "failed"
        assert obj["items"][0]["status"] == "failed"
        assert "bad gif" in obj["items"][0]["error_msg"]
        # Failed item can be retried explicitly.
        retry = client.post(f"/api/v1/workflows/{wid}/retry", json={"sticker_ids": [4]})
        assert retry.status_code == 202


def _seed_sync_pack(cfg: BackendSettings) -> dict[str, Any]:
    init_backend_db(cfg.catalog_db)
    base = cfg.library_root / "Work" / "Char" / "Artist" / "A"
    webm = base / "webm" / "00001_wave.webm"
    webm.parent.mkdir(parents=True, exist_ok=True)
    webm.write_bytes(b"\x1a\x45\xdf\xa3" + b"SYNCWEBM" * 32)
    manifest_path = base / "pack" / "reimu_a" / "manifest.json"
    manifest_path.parent.mkdir(parents=True, exist_ok=True)
    manifest = {
        "pack": {
            "title": "Char A @muzimi2",
            "base_slug": "reimu_a",
            "bot_username": "muzimiautobot",
            "artist_name": "Artist",
            "character_name": "Char",
            "versions": ["A"],
        },
        "items": [
            {
                "order": 1,
                "item_key": "sid:1",
                "sticker_id": 1,
                "version": "A",
                "webm_path": str(webm),
                "emoji_list": ["👋"],
                "keywords": ["hi"],
                "caption": "wave",
                "reviewed": True,
                "excluded": False,
            }
        ],
    }
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False), encoding="utf-8")
    conn = connect_pack_db(cfg.catalog_db)
    conn.close()
    return {"manifest": manifest_path, "webm": webm}


def _wait_job(client: TestClient, job_id: str) -> dict[str, Any]:
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        job = client.get(f"/api/v1/jobs/{job_id}").json()
        if job["status"] in {"succeeded", "failed", "cancelled"}:
            return job
        time.sleep(0.02)
    raise AssertionError("job did not finish")


def test_execute_approved_sync_restores_paths_and_blocks_resend_after_uncertainty(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.delenv("TG_BOT_TOKEN", raising=False)
    cfg = _settings(tmp_path)
    fx = _seed_sync_pack(cfg)
    import server.services.pack_service as pack_service

    volume = {"short_name": "reimu_a_by_muzimiautobot", "failed": 0}
    stored: dict[str, Any] = {}

    def fake_sync(mpath: Path, **kw: Any) -> dict[str, Any]:
        if not kw.get("execute"):
            return {"ok": True, "errors": [], "volumes": [{"short_name": volume["short_name"]}]}
        load_manifest(mpath)
        manifest = json.loads(Path(mpath).read_text(encoding="utf-8"))
        conn = connect_pack_db(cfg.catalog_db)
        try:
            upsert_tg_pack(
                conn,
                pack_name=volume["short_name"],
                pack_title="Char A",
                pack_url="https://t.me/addstickers/reimu_a_by_muzimiautobot",
                manifest_path=mpath,
                status="synced",
                sticker_count=1,
            )
            for idx, item in enumerate(manifest["items"]):
                upsert_tg_pack_item(
                    conn,
                    pack_name=volume["short_name"],
                    item_key=item["item_key"],
                    sticker_id=item.get("sticker_id"),
                    webm_path=Path(item["webm_path"]),
                    position=idx,
                    status="uploaded",
                )
            conn.commit()
        finally:
            conn.close()
        stored["mpath"] = mpath
        return {"ok": True, "execute": True, "errors": [], "volumes": [volume]}

    monkeypatch.setattr(pack_service, "sync_manifest_to_telegram", fake_sync)
    app = create_app(cfg)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        dry = client.post("/api/v1/packs/reimu_a/sync", json={"skip_ffprobe": True})
        assert dry.status_code == 200, dry.text
        assert dry.json()["valid"] is True and dry.json()["preflight_id"]
        preflight_id = dry.json()["preflight_id"]
        execute = client.post(
            "/api/v1/packs/reimu_a/sync",
            json={"execute": True, "confirm": True, "skip_ffprobe": True, "preflight_id": preflight_id},
        )
        assert execute.status_code == 200, execute.text
        job = _wait_job(client, execute.json()["job"]["job_id"])
        assert job["status"] == "succeeded", job
        assert stored["mpath"].parent != fx["manifest"].parent
        conn = connect_pack_db(cfg.catalog_db)
        try:
            pack_row = conn.execute("SELECT manifest_path FROM tg_packs").fetchone()
            item_row = conn.execute("SELECT webm_path FROM tg_pack_items").fetchone()
            assert Path(pack_row["manifest_path"]).resolve() == fx["manifest"].resolve()
            assert Path(item_row["webm_path"]).resolve() == fx["webm"].resolve()
            approvals = conn.execute("SELECT COUNT(*) FROM remote_approvals").fetchone()[0]
            assert approvals == 0
        finally:
            conn.close()

        # A second execute without a new preflight is rejected.
        again = client.post("/api/v1/packs/reimu_a/sync", json={"execute": True, "confirm": True, "skip_ffprobe": True})
        assert again.status_code == 409

        # Uncertain in-flight failure latches as uncertain and blocks new preflight until reconciled.
        def uncertain_sync(mpath: Path, **kw: Any) -> dict[str, Any]:
            if not kw.get("execute"):
                return {"ok": True, "errors": [], "volumes": [{"short_name": volume["short_name"]}]}
            raise RuntimeError("network connection lost after request")

        monkeypatch.setattr(pack_service, "sync_manifest_to_telegram", uncertain_sync)
        dry2 = client.post("/api/v1/packs/reimu_a/sync", json={"skip_ffprobe": True})
        assert dry2.status_code == 200 and dry2.json()["preflight_id"]
        exec2 = client.post(
            "/api/v1/packs/reimu_a/sync",
            json={"execute": True, "confirm": True, "skip_ffprobe": True, "preflight_id": dry2.json()["preflight_id"]},
        )
        assert exec2.status_code == 200, exec2.text
        job2 = _wait_job(client, exec2.json()["job"]["job_id"])
        assert job2["status"] == "failed"
        assert "uncertain" in job2["error_msg"].lower()
        assert client.post("/api/v1/packs/reimu_a/sync", json={"skip_ffprobe": True}).status_code == 409
        assert client.post(
            "/api/v1/packs/reimu_a/reconcile",
            json={"confirm": False, "checked": True},
        ).status_code == 400
        reconciled = client.post(
            "/api/v1/packs/reimu_a/reconcile",
            json={"confirm": True, "checked": True},
        )
        assert reconciled.status_code == 200
        assert client.post("/api/v1/packs/reimu_a/sync", json={"skip_ffprobe": True}).status_code == 200

        # Pre-send validation errors release the claim because no Telegram write happened.
        def invalid_sync(mpath: Path, **kw: Any) -> dict[str, Any]:
            if not kw.get("execute"):
                return {"ok": True, "errors": [], "volumes": [{"short_name": volume["short_name"]}]}
            return {"ok": False, "errors": ["invalid manifest"], "volumes": []}

        monkeypatch.setattr(pack_service, "sync_manifest_to_telegram", invalid_sync)
        dry3 = client.post("/api/v1/packs/reimu_a/sync", json={"skip_ffprobe": True})
        assert dry3.status_code == 200 and dry3.json()["preflight_id"]
        exec3 = client.post(
            "/api/v1/packs/reimu_a/sync",
            json={"execute": True, "confirm": True, "skip_ffprobe": True, "preflight_id": dry3.json()["preflight_id"]},
        )
        assert exec3.status_code == 200, exec3.text
        job3 = _wait_job(client, exec3.json()["job"]["job_id"])
        assert job3["status"] == "failed"
        assert "invalid manifest" in job3["error_msg"]
        assert client.post("/api/v1/packs/reimu_a/sync", json={"skip_ffprobe": True}).status_code == 200
