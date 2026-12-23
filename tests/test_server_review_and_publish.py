"""Verification tests for the complete A2 draft review, copy revision, preview rebuild, and human-gated publish workflow."""

from __future__ import annotations

import json
from pathlib import Path
import time
from typing import Any

from fastapi.testclient import TestClient
import pytest

from draft.post_copy import extract_telegram_html_from_draft, render_post_draft_markdown
from server.app import create_app
from server.config import BackendSettings
from server.db import connect_backend_db, init_backend_db, update_channel_post_review_state, write_tx
from shared.tg_client import TelegramBotClient


def _make_settings(
    tmp_path: Path,
    *,
    llm_copy_provider: str = "",
    llm_copy_model: str = "",
    llm_copy_base_url: str = "",
    llm_copy_api_key: str = "",
) -> BackendSettings:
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
        llm_copy_provider=llm_copy_provider,
        llm_copy_model=llm_copy_model,
        llm_copy_base_url=llm_copy_base_url,
        llm_copy_api_key=llm_copy_api_key,
        vlm_provider="",
        vlm_model="",
        vlm_base_url="",
        vlm_api_key="",
    )


def _seed_draft_fixture(settings: BackendSettings) -> dict[str, Any]:
    init_backend_db(settings.catalog_db)
    base = settings.library_root / "东方Project" / "东方红魔乡" / "芙兰朵露·斯卡蕾特" / "春也Haruya"
    draft_dir = base / "draft" / "flandre_core"
    draft_dir.mkdir(parents=True, exist_ok=True)
    pack_dir = base / "pack" / "flandre_a_b"
    pack_dir.mkdir(parents=True, exist_ok=True)

    initial_html = (
        "<b>芙兰朵露·斯卡蕾特 A+B版 动态表情包</b>\n"
        "Author: 春也Haruya\n"
        '<a href="https://t.me/addstickers/flandre_ab_by_muzimiautobot">点击添加贴纸包</a>\n'
        "#东方Project #芙兰朵露"
    )
    copy_data = {
        "header_title": "芙兰朵露 A+B版 @muzimi2",
        "telegram_html": initial_html,
        "hashtags": ["#东方Project", "#芙兰朵露"],
        "character_name": "芙兰朵露·斯卡蕾特",
        "artist_name": "春也Haruya",
        "versions_summary": ["A版", "B版"],
        "pack_count": 1,
        "total_stickers": 2,
        "pack_lines_md": ["- 芙兰朵露 A+B版 @muzimi2"],
        "channel_id": "@muzimi2",
    }
    md_text = render_post_draft_markdown(copy_data, preview_grid_relpaths=["preview_grid.png"])
    md_path = draft_dir / "post_draft.md"
    md_path.write_text(md_text, encoding="utf-8")

    png_path = draft_dir / "preview_grid.png"
    png_path.write_bytes(b"\x89PNG\r\n\x1a\n" + b"PNG" * 30)
    mp4_path = draft_dir / "preview_grid.mp4"
    mp4_path.write_bytes(b"\x00\x00\x00\x18ftypmp42" + b"MP4" * 30)

    manifest_path = pack_dir / "manifest.json"
    manifest_data = {
        "pack": {
            "title": "芙兰朵露 A+B版 @muzimi2",
            "base_slug": "flandre_ab",
            "bot_username": "muzimiautobot",
            "artist_name": "春也Haruya",
            "character_name": "芙兰朵露·斯卡蕾特",
            "versions": ["A版", "B版"],
        },
        "items": [
            {"item_key": "sid:101", "sticker_id": 101, "version": "A版", "excluded": False},
            {"item_key": "sid:102", "sticker_id": 102, "version": "B版", "excluded": False},
        ],
    }
    manifest_path.write_text(json.dumps(manifest_data, ensure_ascii=False, indent=2), encoding="utf-8")

    draft_key = "haruya__flandre__core"
    with write_tx(settings.catalog_db) as conn:
        conn.execute(
            """
            INSERT INTO tg_packs (
                pack_name, pack_title, pack_url, manifest_path, sticker_count, status
            ) VALUES ('flandre_ab_by_muzimiautobot', '芙兰朵露 A+B版 @muzimi2',
                      'https://t.me/addstickers/flandre_ab_by_muzimiautobot', ?, 2, 'synced')
            """,
            (str(manifest_path),),
        )
        conn.execute(
            """
            INSERT INTO channel_posts (
                draft_key, character_name, artist_name, variant, title,
                pack_names_json, pack_urls_json, manifest_paths_json,
                sticker_count, draft_dir, post_draft_path,
                preview_grid_paths_json, animated_grid_path, channel_id, status
            ) VALUES (?, '芙兰朵露·斯卡蕾特', '春也Haruya', '', '芙兰朵露 A+B版 @muzimi2',
                      ?, ?, ?, 2, ?, ?, ?, ?, '@muzimi2', 'draft')
            """,
            (
                draft_key,
                json.dumps(["flandre_ab_by_muzimiautobot"]),
                json.dumps(["https://t.me/addstickers/flandre_ab_by_muzimiautobot"]),
                json.dumps([str(manifest_path)]),
                str(draft_dir),
                str(md_path),
                json.dumps([str(png_path)]),
                str(mp4_path),
            ),
        )

    return {
        "draft_key": draft_key,
        "md_path": md_path,
        "png_path": png_path,
        "mp4_path": mp4_path,
        "initial_html": initial_html,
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


def test_complete_a2_review_revision_and_restore_workflow(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Test list/detail, submit, reject (+auto_revise), manual edit (valid & 400 invalid), AI revise, and revision restore."""
    monkeypatch.delenv("TG_BOT_TOKEN", raising=False)
    settings = _make_settings(tmp_path)
    fx = _seed_draft_fixture(settings)
    dk = fx["draft_key"]

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        # 1. List drafts & get detail
        r_list = client.get("/api/v1/drafts?artist=春也Haruya&status=draft&is_stale=false")
        assert r_list.status_code == 200
        assert r_list.json()["total"] == 1
        assert r_list.json()["items"][0]["draft_key"] == dk

        r_detail = client.get(f"/api/v1/drafts/{dk}")
        assert r_detail.status_code == 200
        detail = r_detail.json()
        assert detail["draft"]["status"] == "draft"
        assert detail["telegram_html"] == fx["initial_html"]
        assert detail["version_breakdown"] == {"A版": 1, "B版": 1}
        assert len(detail["linked_packs"]) == 1
        assert detail["draft"]["media_urls"]["animated_grid_url"].endswith("/preview_grid.mp4")

        assert client.get("/api/v1/drafts/missing_draft").status_code == 404

        # 2. Submit for review
        r_sub = client.post(f"/api/v1/drafts/{dk}/submit", json={"note": "ready for review"})
        assert r_sub.status_code == 200
        assert r_sub.json()["draft"]["status"] == "pending_review"
        assert r_sub.json()["event"]["event_type"] == "submitted"

        # 3. Reject without auto_revise
        r_rej = client.post(
            f"/api/v1/drafts/{dk}/reject",
            json={"feedback": "文案缺少标签", "scope": "copy", "auto_revise": False},
        )
        assert r_rej.status_code == 200
        assert r_rej.json()["draft"]["status"] == "rejected"
        assert r_rej.json()["draft"]["last_feedback"] == "文案缺少标签"
        assert r_rej.json()["event"]["event_type"] == "rejected"
        assert r_rej.json()["revision"] is None

        # 4. Reject WITH auto_revise=True (uses deterministic offline heuristic since no LLM key)
        r_rej_auto = client.post(
            f"/api/v1/drafts/{dk}/reject",
            json={"feedback": "加上 #红魔乡 标签", "scope": "copy", "auto_revise": True},
        )
        assert r_rej_auto.status_code == 200
        body_auto = r_rej_auto.json()
        assert body_auto["draft"]["status"] == "pending_review"
        assert body_auto["revision"] is not None
        assert body_auto["revision"]["source"] == "ai_revision"
        assert "#红魔乡" in body_auto["revision"]["telegram_html"]
        rev1_id = body_auto["revision"]["revision_id"]
        rev1_html = body_auto["revision"]["telegram_html"]
        assert extract_telegram_html_from_draft(fx["md_path"].read_text(encoding="utf-8")) == rev1_html

        # 5. PUT /copy with INVALID Telegram HTML -> 400 (file untouched)
        for bad_html in (
            "<script>alert(1)</script>",
            "<b>unclosed bold tag",
            '<a href="javascript:evil()">bad link</a>',
            "<div>unsupported div</div>",
        ):
            r_bad = client.put(f"/api/v1/drafts/{dk}/copy", json={"telegram_html": bad_html})
            assert r_bad.status_code == 400
        assert extract_telegram_html_from_draft(fx["md_path"].read_text(encoding="utf-8")) == rev1_html

        # 6. PUT /copy with VALID Telegram HTML -> updates post_draft.md + saves manual_edit revision
        manual_html = (
            "<b>芙兰朵露·斯卡蕾特 精选版</b>\n"
            '<a href="https://t.me/addstickers/flandre_ab_by_muzimiautobot">一键添加</a>\n'
            "#东方Project #芙兰朵露"
        )
        r_put = client.put(
            f"/api/v1/drafts/{dk}/copy",
            json={"telegram_html": manual_html, "note": "manual polish"},
        )
        assert r_put.status_code == 200
        assert r_put.json()["revision"]["source"] == "manual_edit"
        assert r_put.json()["event"]["event_type"] == "copy_edited"
        assert extract_telegram_html_from_draft(fx["md_path"].read_text(encoding="utf-8")) == manual_html

        # 7. POST /revise-copy (fallback heuristic preview-only apply=False)
        r_prev = client.post(
            f"/api/v1/drafts/{dk}/revise-copy",
            json={"feedback": "补充 #动态表情", "apply": False},
        )
        assert r_prev.status_code == 200
        prev_data = r_prev.json()
        assert prev_data["applied"] is False
        assert prev_data["revision"] is None
        assert prev_data["model_used"] == "heuristic-offline"
        assert "#动态表情" in prev_data["proposed_html"]
        # File still holds manual_html because apply=False
        assert extract_telegram_html_from_draft(fx["md_path"].read_text(encoding="utf-8")) == manual_html

        # 8. List revisions & restore revision #1
        r_revs = client.get(f"/api/v1/drafts/{dk}/revisions")
        assert r_revs.status_code == 200
        assert r_revs.json()["total"] == 2

        r_restore = client.post(f"/api/v1/drafts/{dk}/revisions/{rev1_id}/restore")
        assert r_restore.status_code == 200
        restored = r_restore.json()
        assert restored["revision"]["source"] == "restore"
        assert restored["revision"]["telegram_html"] == rev1_html
        assert restored["event"]["event_type"] == "revision_restored"
        assert extract_telegram_html_from_draft(fx["md_path"].read_text(encoding="utf-8")) == rev1_html

        # Audit log contains the complete sequence of events
        r_events = client.get(f"/api/v1/drafts/{dk}/events")
        assert r_events.status_code == 200
        ev_types = {e["event_type"] for e in r_events.json()["items"]}
        assert {"submitted", "rejected", "copy_ai_revised", "copy_edited", "revision_restored"} <= ev_types


def test_ai_revise_copy_with_mocked_llm(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Verify POST /revise-copy invokes mocked Gemini/OpenAI LLM and sanitizes fenced/disallowed tags."""
    settings = _make_settings(
        tmp_path,
        llm_copy_provider="gemini",
        llm_copy_model="gemini-2.5-flash",
        llm_copy_api_key="fake-gemini-key-for-test",
    )
    fx = _seed_draft_fixture(settings)
    dk = fx["draft_key"]

    import server.copy_reviser as copy_reviser

    called: dict[str, Any] = {}

    def fake_gemini(**kw: Any) -> str:
        called.update(kw)
        return (
            "```html\n"
            "<b>芙兰朵露 AI 精修版</b><br/>"
            "<i>画师：春也Haruya</i>\n"
            '<a href="https://t.me/addstickers/flandre_ab_by_muzimiautobot">点击添加</a>\n'
            "```"
        )

    monkeypatch.setattr(copy_reviser, "_call_gemini_copy_api", fake_gemini)

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        r = client.post(
            f"/api/v1/drafts/{dk}/revise-copy",
            json={"feedback": "语气更活泼一点", "apply": True},
        )
        assert r.status_code == 200
        data = r.json()
        assert called["model"] == "gemini-2.5-flash"
        assert data["model_used"] == "gemini/gemini-2.5-flash"
        assert data["applied"] is True
        assert "<br" not in data["proposed_html"]
        assert "```" not in data["proposed_html"]
        assert "<b>芙兰朵露 AI 精修版</b>" in data["proposed_html"]
        assert data["revision"]["source"] == "ai_revision"
        assert data["event"]["event_type"] == "copy_ai_revised"


def test_rebuild_preview_clears_stale_and_publish_guardrails(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Verify rebuild-preview clears is_stale, and publish enforces dry-run, confirm=true, 409 stale/published, and mocked execute."""
    monkeypatch.delenv("TG_BOT_TOKEN", raising=False)
    settings = _make_settings(tmp_path)
    fx = _seed_draft_fixture(settings)
    dk = fx["draft_key"]

    # Mark draft stale initially
    with write_tx(settings.catalog_db) as conn:
        update_channel_post_review_state(
            conn,
            dk,
            status="revising",
            is_stale=True,
            stale_reason="pack items changed",
        )

    import draft.publish as draft_publish

    def fake_rebuild(conn, draft_key: str, **kw: Any) -> dict[str, Any]:
        kw["progress_cb"](1, 1, "rebuilt preview")
        return {
            "ok": True,
            "draft_key": draft_key,
            "tile_count": 12,
            "preview_config": {
                "max_tiles": kw["max_tiles"],
                "fps": kw["animated_fps"],
                "duration_s": kw["animated_duration_s"],
                "pinned_item_keys": kw["pinned_item_keys"] or [],
                "excluded_item_keys": kw["excluded_item_keys"] or [],
                "with_animated": kw["with_animated"],
            },
        }

    monkeypatch.setattr(draft_publish, "rebuild_single_draft_preview", fake_rebuild)

    # Spy on TelegramBotClient so any accidental live network call during dry-run fails loudly
    tg_calls: list[dict[str, Any]] = []

    def fake_send_animation(self, chat_id: str, video_path: Path, **kw: Any) -> dict[str, Any]:
        tg_calls.append({"method": "sendAnimation", "chat_id": chat_id, "path": str(video_path), **kw})
        return {"message_id": 88001}

    def fake_send_message(self, chat_id: str, text: str, **kw: Any) -> dict[str, Any]:
        tg_calls.append({"method": "sendMessage", "chat_id": chat_id, "text": text, **kw})
        return {"message_id": 88002}

    monkeypatch.setattr(TelegramBotClient, "send_animation", fake_send_animation)
    monkeypatch.setattr(TelegramBotClient, "send_message", fake_send_message)

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        # 1. Default publish is dry-run -> zero Telegram calls, warns about stale
        r_dry = client.post(f"/api/v1/drafts/{dk}/publish", json={})
        assert r_dry.status_code == 200
        dry_data = r_dry.json()
        assert dry_data["dry_run"] is True
        assert dry_data["executed"] is False
        assert any("stale" in w.lower() for w in dry_data["warnings"])
        assert tg_calls == []

        # 2. execute=True without confirm=True -> 400 Bad Request
        r_no_confirm = client.post(
            f"/api/v1/drafts/{dk}/publish",
            json={"execute": True, "confirm": False},
        )
        assert r_no_confirm.status_code == 400
        assert tg_calls == []

        # 3. Stale draft with execute=True, confirm=True, force=False -> 409 Conflict
        monkeypatch.setenv("TG_BOT_TOKEN", "99999999:FAKE_TOKEN_FOR_TEST_ONLY")
        r_stale_409 = client.post(
            f"/api/v1/drafts/{dk}/publish",
            json={"execute": True, "confirm": True, "force": False},
        )
        assert r_stale_409.status_code == 409
        assert tg_calls == []

        # 4. Trigger rebuild-preview (202) -> clears is_stale & moves revising -> pending_review
        r_rebuild = client.post(
            f"/api/v1/drafts/{dk}/rebuild-preview",
            json={"max_tiles": 12, "fps": 12, "duration_s": 2.5, "pinned_item_keys": ["sid:101"]},
        )
        assert r_rebuild.status_code == 202
        done_rebuild = _wait_for_job(client, r_rebuild.json()["job_id"])
        assert done_rebuild["status"] == "succeeded"

        after_rebuild = client.get(f"/api/v1/drafts/{dk}").json()
        assert after_rebuild["draft"]["is_stale"] is False
        assert after_rebuild["draft"]["status"] == "pending_review"
        assert after_rebuild["preview_config"]["max_tiles"] == 12
        assert after_rebuild["preview_config"]["pinned_item_keys"] == ["sid:101"]

        # 5. Live publish (mocked TelegramBotClient) requires the exact fresh preflight id.
        assert client.post(f"/api/v1/drafts/{dk}/publish", json={"execute": True, "confirm": True}).status_code == 409
        dry_ok = client.post(f"/api/v1/drafts/{dk}/publish", json={})
        assert dry_ok.json()["valid"]
        preflight_id = dry_ok.json()["preflight_id"]
        assert preflight_id
        assert tg_calls == []

        # Missing and wrong preflight ids are rejected without sending or consuming the approval.
        r_missing = client.post(
            f"/api/v1/drafts/{dk}/publish",
            json={"execute": True, "confirm": True, "media_type": "animated"},
        )
        assert r_missing.status_code == 409
        assert tg_calls == []
        r_wrong = client.post(
            f"/api/v1/drafts/{dk}/publish",
            json={"execute": True, "confirm": True, "media_type": "animated",
                  "preflight_id": "wrong-preflight-id"},
        )
        assert r_wrong.status_code == 409
        assert tg_calls == []

        r_pub = client.post(
            f"/api/v1/drafts/{dk}/publish",
            json={"execute": True, "confirm": True, "media_type": "animated",
                  "preflight_id": preflight_id},
        )
        assert r_pub.status_code == 200
        pub_data = r_pub.json()
        assert pub_data["dry_run"] is False
        assert pub_data["executed"] is True
        assert pub_data["status"] == "published"
        assert pub_data["message_ids"] == [88001]
        assert len(tg_calls) == 1
        assert tg_calls[0]["method"] == "sendAnimation"

        events = client.get(f"/api/v1/drafts/{dk}/events").json()["items"]
        assert any(e["event_type"] == "approved_published" for e in events)
        assert any(e["event_type"] == "preview_rebuilt" for e in events)

        # 6. Publishing an already-published draft without force=True -> 409 Conflict
        r_dup = client.post(
            f"/api/v1/drafts/{dk}/publish",
            json={"execute": True, "confirm": True, "force": False},
        )
        assert r_dup.status_code == 409

        # 7. force=True allows explicit re-publish only with its own fresh preflight id;
        # reusing the old preflight id is rejected.
        dry_force = client.post(f"/api/v1/drafts/{dk}/publish", json={"media_type": "text", "force": True})
        assert dry_force.json()["valid"]
        force_preflight_id = dry_force.json()["preflight_id"]
        assert force_preflight_id and force_preflight_id != preflight_id
        assert len(tg_calls) == 1
        r_reuse = client.post(
            f"/api/v1/drafts/{dk}/publish",
            json={"execute": True, "confirm": True, "media_type": "text", "force": True,
                  "preflight_id": preflight_id},
        )
        assert r_reuse.status_code == 409
        assert len(tg_calls) == 1
        r_force = client.post(
            f"/api/v1/drafts/{dk}/publish",
            json={"execute": True, "confirm": True, "media_type": "text", "force": True,
                  "preflight_id": force_preflight_id},
        )
        assert r_force.status_code == 200
        assert r_force.json()["executed"] is True
        assert r_force.json()["message_ids"] == [88002]
