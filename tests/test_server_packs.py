"""Verification tests for packs listing/detail, manifest item edits + stale cascade, Bot sync guardrails, CSV export, and sticker tags."""

from __future__ import annotations

import csv
import io
import json
from pathlib import Path
import time
from typing import Any

from fastapi.testclient import TestClient
import pytest

from pack.schema import load_manifest, save_manifest
from server.app import create_app
from server.config import BackendSettings
from server.db import connect_backend_db, init_backend_db, write_tx


def _make_settings(tmp_path: Path) -> BackendSettings:
    lib_root = tmp_path / "library"
    lib_root.mkdir(parents=True, exist_ok=True)
    return BackendSettings(
        backend_host="127.0.0.1",
        backend_port=8000,
        api_auth_mode="",
        api_bearer_token="",
        api_bearer_tokens="",
        library_root=lib_root,
        catalog_db=lib_root / "catalog.sqlite",
        tg_channel_id="@muzimi2",
        llm_copy_provider="",
        llm_copy_api_key="",
        vlm_provider="",
        vlm_api_key="",
    )


def _seed_packs_fixture(settings: BackendSettings) -> dict[str, Any]:
    init_backend_db(settings.catalog_db)
    base_reimu = settings.library_root / "东方Project" / "东方红魔乡" / "博丽灵梦" / "春也Haruya"
    base_marisa = settings.library_root / "东方Project" / "东方红魔乡" / "雾雨魔理沙" / "春也Haruya"

    w1 = base_reimu / "A版" / "webm" / "00101_wave.webm"
    w2 = base_reimu / "A版" / "webm" / "00102_smile.webm"
    w3 = base_marisa / "A版" / "webm" / "00201_star.webm"
    r1 = base_reimu / "A版" / "raw" / "00101_wave.gif"
    for p in (w1, w2, w3, r1):
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(b"\x1a\x45\xdf\xa3TESTMEDIA")

    # Pack 1: synced in tg_packs + linked to a channel_posts draft
    manifest_1_path = base_reimu / "pack" / "reimu_a" / "manifest.json"
    manifest_1 = {
        "pack": {
            "title": "博丽灵梦 A版 @muzimi2",
            "base_slug": "reimu_a",
            "bot_username": "muzimiautobot",
            "artist_name": "春也Haruya",
            "character_name": "博丽灵梦",
            "versions": ["A版"],
        },
        "items": [
            {
                "order": 1,
                "item_key": "sid:101",
                "sticker_id": 101,
                "version": "A版",
                "webm_path": str(w1),
                "emoji_list": ["👋"],
                "keywords": ["你好"],
                "caption": "挥手",
                "reviewed": True,
                "excluded": False,
            },
            {
                "order": 2,
                "item_key": "sid:102",
                "sticker_id": 102,
                "version": "A版",
                "webm_path": str(w2),
                "emoji_list": ["😊"],
                "keywords": ["开心"],
                "caption": "微笑",
                "reviewed": False,
                "excluded": False,
            },
        ],
    }
    save_manifest(manifest_1, manifest_1_path)

    # Pack 2: planned only (no row in tg_packs yet)
    manifest_2_path = base_marisa / "pack" / "marisa_a" / "manifest.json"
    manifest_2 = {
        "pack": {
            "title": "雾雨魔理沙 A版 @muzimi2",
            "base_slug": "marisa_a",
            "bot_username": "muzimiautobot",
            "artist_name": "春也Haruya",
            "character_name": "雾雨魔理沙",
            "versions": ["A版"],
        },
        "items": [
            {
                "order": 1,
                "item_key": "sid:201",
                "sticker_id": 201,
                "version": "A版",
                "webm_path": str(w3),
                "emoji_list": ["⭐"],
                "keywords": ["星星"],
                "caption": "魔法",
                "reviewed": False,
                "excluded": False,
            },
        ],
    }
    save_manifest(manifest_2, manifest_2_path)

    draft_key = "haruya__reimu__a"
    with write_tx(settings.catalog_db) as conn:
        for sid, char, raw_p, webm_p, ems, kws, rev in (
            (101, "博丽灵梦", str(r1), str(w1), '["👋"]', '["你好"]', 1),
            (102, "博丽灵梦", "", str(w2), '["😊"]', '["开心"]', 0),
            (201, "雾雨魔理沙", "", str(w3), '["⭐"]', '["星星"]', 0),
        ):
            conn.execute(
                """
                INSERT INTO stickers (
                    sticker_id, source_site, work_major, work, work_minor,
                    character_name, artist_name, version, gif_url, local_path, is_duplicate, status
                ) VALUES (?, 'test', '游戏', '东方Project', '东方红魔乡', ?, '春也Haruya', 'A版', 'https://example.invalid/s.gif', ?, 0, 'organized')
                """,
                (sid, char, raw_p),
            )
            conn.execute(
                """
                INSERT INTO conversions (sticker_id, input_path, output_path, status)
                VALUES (?, ?, ?, 'done')
                """,
                (sid, webm_p, webm_p),
            )
            conn.execute(
                """
                INSERT INTO sticker_tags (
                    item_key, sticker_id, webm_path, emoji_list, keywords, caption, reviewed
                ) VALUES (?, ?, ?, ?, ?, '', ?)
                """,
                (f"sid:{sid}", sid, webm_p, ems, kws, rev),
            )

        conn.execute(
            """
            INSERT INTO tg_packs (
                pack_name, pack_title, pack_url, manifest_path, sticker_count, status
            ) VALUES (
                'reimu_a_by_muzimiautobot', '博丽灵梦 A版 @muzimi2',
                'https://t.me/addstickers/reimu_a_by_muzimiautobot', ?, 2, 'synced'
            )
            """,
            (str(manifest_1_path),),
        )
        conn.execute(
            """
            INSERT INTO tg_pack_items (
                pack_name, item_key, sticker_id, webm_path, tg_file_id, position, status
            ) VALUES ('reimu_a_by_muzimiautobot', 'sid:101', 101, ?, 'CAAC_FAKE_FILE_ID_101', 0, 'uploaded')
            """,
            (str(w1),),
        )
        conn.execute(
            """
            INSERT INTO channel_posts (
                draft_key, character_name, artist_name, title,
                pack_names_json, pack_urls_json, manifest_paths_json,
                sticker_count, status, is_stale
            ) VALUES (?, '博丽灵梦', '春也Haruya', '灵梦 A版',
                      ?, ?, ?, 2, 'pending_review', 0)
            """,
            (
                draft_key,
                json.dumps(["reimu_a_by_muzimiautobot"]),
                json.dumps(["https://t.me/addstickers/reimu_a_by_muzimiautobot"]),
                json.dumps([str(manifest_1_path)]),
            ),
        )

    return {
        "manifest_1_path": manifest_1_path,
        "manifest_2_path": manifest_2_path,
        "draft_key": draft_key,
    }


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


def test_packs_list_merge_and_detail_resolution(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """GET /packs merges planned manifests + DB tg_packs; GET /packs/{pack_id} resolves by slug or short_name."""
    monkeypatch.delenv("TG_BOT_USERNAME", raising=False)
    settings = _make_settings(tmp_path)
    _seed_packs_fixture(settings)

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        r_all = client.get("/api/v1/packs")
        assert r_all.status_code == 200
        packs = {p["base_slug"]: p for p in r_all.json()["items"]}
        assert set(packs.keys()) == {"reimu_a", "marisa_a"}
        assert packs["reimu_a"]["status"] == "synced"
        assert packs["reimu_a"]["short_name"] == "reimu_a_by_muzimiautobot"
        assert packs["marisa_a"]["status"] == "planned"
        assert packs["marisa_a"]["short_name"] == "marisa_a_by_muzimiautobot"

        # Status and character filters
        assert client.get("/api/v1/packs?status=planned").json()["total"] == 1
        assert client.get("/api/v1/packs?status=synced").json()["total"] == 1
        assert client.get("/api/v1/packs?character=博丽灵梦").json()["total"] == 1

        # Resolve by base_slug AND by full short_name
        d_slug = client.get("/api/v1/packs/reimu_a")
        d_short = client.get("/api/v1/packs/reimu_a_by_muzimiautobot")
        assert d_slug.status_code == 200
        assert d_short.status_code == 200
        assert d_slug.json()["pack"]["pack_id"] == d_short.json()["pack"]["pack_id"]

        items = {it["item_key"]: it for it in d_slug.json()["items"]}
        assert items["sid:101"]["remote_status"] == "uploaded"
        assert items["sid:101"]["tg_file_id"] == "CAAC_FAKE_FILE_ID_101"
        assert items["sid:101"]["media_url"] == "/api/v1/media/stickers/101?kind=webm"
        assert items["sid:102"]["remote_status"] == "pending"

        assert client.get("/api/v1/packs/nonexistent_pack").status_code == 404


def test_patch_pack_items_persists_and_cascades_stale(tmp_path: Path) -> None:
    """PATCH /packs/{pack_id}/items updates manifest + DB tags and marks linked drafts stale with audit events."""
    settings = _make_settings(tmp_path)
    fx = _seed_packs_fixture(settings)
    dk = fx["draft_key"]

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        # Unknown item_key returns 404
        r_missing = client.patch(
            "/api/v1/packs/reimu_a/items",
            json={"items": [{"item_key": "sid:9999"}]},
        )
        assert r_missing.status_code == 404

        # Patch title, cover, reorder items, and update tags
        r_patch = client.patch(
            "/api/v1/packs/reimu_a/items",
            json={
                "title": "博丽灵梦 A版 精修 @muzimi2",
                "cover_item_key": "sid:102",
                "items": [
                    {
                        "item_key": "sid:102",
                        "order": 1,
                        "emoji_list": ["😍", "✨"],
                        "keywords": ["喜欢", "灵梦"],
                        "caption": "超级开心",
                        "reviewed": True,
                    },
                    {
                        "item_key": "sid:101",
                        "order": 2,
                    },
                ],
            },
        )
        assert r_patch.status_code == 200
        body = r_patch.json()
        assert body["pack"]["title"] == "博丽灵梦 A版 精修 @muzimi2"
        assert body["updated_count"] == 4
        assert dk in body["stale_draft_keys"]

        # Verify manifest.json persisted new title, cover, order, and tags
        manifest = load_manifest(fx["manifest_1_path"])
        assert manifest["pack"]["title"] == "博丽灵梦 A版 精修 @muzimi2"
        assert manifest["pack"]["cover_item_key"] == "sid:102"
        assert [it["item_key"] for it in manifest["items"]] == ["sid:102", "sid:101"]
        assert manifest["items"][0]["emoji_list"] == ["😍", "✨"]
        assert manifest["items"][0]["reviewed"] is True

        # Verify dependent draft is marked stale AND both stale_marked + pack_updated events logged
        draft_detail = client.get(f"/api/v1/drafts/{dk}").json()
        assert draft_detail["draft"]["is_stale"] is True
        ev_types = {e["event_type"] for e in draft_detail["recent_events"]}
        assert "stale_marked" in ev_types
        assert "pack_updated" in ev_types


def test_pack_sync_dry_run_guardrails_and_mocked_execute(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """POST /packs/{pack_id}/sync defaults to safe dry-run, blocks confirm=false (400), and enqueues job on execute+confirm."""
    monkeypatch.delenv("TG_BOT_TOKEN", raising=False)
    settings = _make_settings(tmp_path)
    _seed_packs_fixture(settings)

    import pack.upload_tg as upload_tg
    import server.services.pack_service as pack_service

    sync_calls: list[dict[str, Any]] = []

    def fake_sync(mpath: Path, **kw: Any) -> dict[str, Any]:
        sync_calls.append({"manifest": str(mpath), "execute": kw.get("execute")})
        return {"ok": True, "execute": kw.get("execute"), "volumes": [{"short_name": "reimu_a_by_muzimiautobot"}]}

    monkeypatch.setattr(pack_service, "sync_manifest_to_telegram", fake_sync)
    monkeypatch.setattr(upload_tg, "sync_manifest_to_telegram", fake_sync)

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        # 1. Default dry-run
        r_dry = client.post("/api/v1/packs/reimu_a/sync", json={"skip_ffprobe": True})
        assert r_dry.status_code == 200
        dry_body = r_dry.json()
        assert dry_body["dry_run"] is True
        assert dry_body["executed"] is False
        assert dry_body["valid"] is True
        assert dry_body["job"] is None
        assert len(sync_calls) == 1 and sync_calls[0]["execute"] is False

        # 2. execute=True, confirm=False -> 400
        r_400 = client.post(
            "/api/v1/packs/reimu_a/sync",
            json={"execute": True, "confirm": False},
        )
        assert r_400.status_code == 400
        assert len(sync_calls) == 1

        # 3. execute requires the exact fresh preflight id; missing/wrong ids are rejected.
        preflight_id = dry_body["preflight_id"]
        assert preflight_id
        r_missing = client.post(
            "/api/v1/packs/reimu_a/sync",
            json={"execute": True, "confirm": True, "skip_ffprobe": True},
        )
        assert r_missing.status_code == 409
        r_wrong = client.post(
            "/api/v1/packs/reimu_a/sync",
            json={"execute": True, "confirm": True, "skip_ffprobe": True,
                  "preflight_id": "wrong-preflight-id"},
        )
        assert r_wrong.status_code == 409
        assert len(sync_calls) == 1

        # 4. execute=True, confirm=True with matching preflight -> enqueues async job
        r_exec = client.post(
            "/api/v1/packs/reimu_a/sync",
            json={"execute": True, "confirm": True, "skip_ffprobe": True,
                  "preflight_id": preflight_id},
        )
        assert r_exec.status_code == 200
        exec_body = r_exec.json()
        assert exec_body["dry_run"] is False
        assert exec_body["executed"] is True
        assert exec_body["job"] is not None
        done = _wait_for_job(client, exec_body["job"]["job_id"])
        assert done["status"] == "succeeded"
        assert done["result"]["ok"] is True
        assert len(sync_calls) == 2 and sync_calls[1]["execute"] is True

        # 5. Reusing the consumed preflight id is rejected after a fresh dry-run.
        dry_again = client.post("/api/v1/packs/reimu_a/sync", json={"skip_ffprobe": True})
        assert dry_again.status_code == 200
        assert dry_again.json()["preflight_id"]
        r_reuse = client.post(
            "/api/v1/packs/reimu_a/sync",
            json={"execute": True, "confirm": True, "skip_ffprobe": True,
                  "preflight_id": preflight_id},
        )
        assert r_reuse.status_code == 409
        assert len(sync_calls) == 3
        r_exec_again = client.post(
            "/api/v1/packs/reimu_a/sync",
            json={"execute": True, "confirm": True, "skip_ffprobe": True,
                  "preflight_id": dry_again.json()["preflight_id"]},
        )
        assert r_exec_again.status_code == 200
        done_again = _wait_for_job(client, r_exec_again.json()["job"]["job_id"])
        assert done_again["status"] == "succeeded"
        assert len(sync_calls) == 4 and sync_calls[3]["execute"] is True


def test_csv_export_stickers_list_and_sticker_tag_patch(tmp_path: Path) -> None:
    """Verify GET /packs/export/csv, GET /stickers, and PATCH /stickers/{item_key}/tags with stale cascade."""
    settings = _make_settings(tmp_path)
    fx = _seed_packs_fixture(settings)
    dk = fx["draft_key"]

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        # 1. CSV export
        r_csv = client.get("/api/v1/packs/export/csv")
        assert r_csv.status_code == 200
        assert "text/csv" in r_csv.headers["content-type"]
        assert "tg_packs_index.csv" in r_csv.headers["content-disposition"]
        csv_text = r_csv.content.decode("utf-8-sig")
        rows = list(csv.DictReader(io.StringIO(csv_text)))
        assert len(rows) == 2
        assert {r["short_name"] for r in rows} == {
            "reimu_a_by_muzimiautobot",
            "marisa_a_by_muzimiautobot",
        }

        # Filtered CSV export
        r_csv_char = client.get("/api/v1/packs/export/csv?character=雾雨魔理沙")
        assert r_csv_char.status_code == 200
        rows_char = list(csv.DictReader(io.StringIO(r_csv_char.content.decode("utf-8-sig"))))
        assert len(rows_char) == 1
        assert rows_char[0]["character_name"] == "雾雨魔理沙"

        # 2. List stickers with filters
        r_st = client.get("/api/v1/stickers?artist=春也Haruya&reviewed=true")
        assert r_st.status_code == 200
        st_data = r_st.json()
        assert st_data["total"] == 1
        assert st_data["items"][0]["item_key"] == "sid:101"
        assert st_data["items"][0]["media_urls"]["webm_url"] == "/api/v1/media/stickers/101?kind=webm"
        assert st_data["items"][0]["media_urls"]["raw_url"] == "/api/v1/media/stickers/101?kind=raw"

        # 3. PATCH sticker tags -> updates SQLite + manifest + marks dependent draft stale
        r_tag = client.patch(
            "/api/v1/stickers/sid:102/tags",
            json={
                "emoji_list": ["😄", "🌸"],
                "keywords": ["微笑", "花"],
                "caption": "灵梦微笑",
                "reviewed": True,
            },
        )
        assert r_tag.status_code == 200
        tag_body = r_tag.json()
        assert tag_body["sticker"]["emoji_list"] == ["😄", "🌸"]
        assert tag_body["sticker"]["keywords"] == ["微笑", "花"]
        assert tag_body["sticker"]["caption"] == "灵梦微笑"
        assert tag_body["sticker"]["reviewed"] is True
        assert dk in tag_body["stale_draft_keys"]

        # Verify manifest updated by sticker tag patch
        m1 = load_manifest(fx["manifest_1_path"])
        it102 = next(it for it in m1["items"] if it["item_key"] == "sid:102")
        assert it102["emoji_list"] == ["😄", "🌸"]
        assert it102["reviewed"] is True

        # Verify draft marked stale
        assert client.get(f"/api/v1/drafts/{dk}").json()["draft"]["is_stale"] is True

        # Unknown sticker returns 404
        assert client.patch("/api/v1/stickers/sid:999999/tags", json={"reviewed": True}).status_code == 404
