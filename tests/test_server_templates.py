"""Isolated tests for read-only server-locked draft template preview (Phase 6b extension B)."""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

from fastapi.testclient import TestClient
import pytest

from draft.post_copy import render_post_draft_markdown
from server.app import create_app
from server.config import BackendSettings
from server.db import add_draft_revision, connect_backend_db, init_backend_db, write_tx

AUTH_TOKEN = "fake-template-test-token"
AUTH_HEADERS = {"Authorization": f"Bearer {AUTH_TOKEN}"}


def _make_settings(
    tmp_path: Path,
    *,
    bearer: bool = True,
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
        api_auth_mode="bearer" if bearer else "",
        api_bearer_token=AUTH_TOKEN if bearer else "",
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


def _seed_fixture(settings: BackendSettings) -> dict[str, Any]:
    init_backend_db(settings.catalog_db)
    base = settings.library_root / "东方Project" / "东方红魔乡" / "芙兰朵露·斯卡蕾特" / "春也Haruya"
    draft_dir = base / "draft" / "flandre_core"
    draft_dir.mkdir(parents=True, exist_ok=True)
    pack1 = base / "pack" / "flandre_a_b"
    pack2 = base / "pack" / "flandre_xmas"
    pack1.mkdir(parents=True, exist_ok=True)
    pack2.mkdir(parents=True, exist_ok=True)

    initial_html = (
        "<b>芙兰朵露·斯卡蕾特 动态表情包</b>\n"
        "包含版本：A版（2张）+ B版（1张）+ 圣诞主题（1张）\n"
        "共 4 张动态贴纸 ｜ Author: 春也Haruya\n"
        '<a href="https://t.me/addstickers/flandre_ab_by_testbot">贴纸包 A+B</a>\n'
        '<a href="https://t.me/addstickers/flandre_xmas_by_testbot">贴纸包 圣诞</a>\n'
        "#东方Project #芙兰朵露 #春也Haruya"
    )
    copy_data = {
        "header_title": "芙兰朵露 精选 @muzimi2",
        "telegram_html": initial_html,
        "hashtags": ["#东方Project", "#芙兰朵露"],
        "character_name": "芙兰朵露·斯卡蕾特",
        "artist_name": "春也Haruya",
        "versions_summary": ["A版", "B版", "圣诞主题"],
        "pack_count": 2,
        "total_stickers": 4,
        "pack_lines_md": ["- 贴纸包 A+B", "- 贴纸包 圣诞"],
        "channel_id": "@muzimi2",
    }
    md_path = draft_dir / "post_draft.md"
    md_path.write_text(
        render_post_draft_markdown(copy_data, preview_grid_relpaths=["preview_grid.png"]),
        encoding="utf-8",
    )

    m1 = pack1 / "manifest.json"
    m1.write_text(
        json.dumps(
            {
                "pack": {"title": "贴纸包 A+B", "base_slug": "flandre_ab", "version": ""},
                "items": [
                    {"item_key": "sid:1", "sticker_id": 1, "version": "A版", "excluded": False},
                    {"item_key": "sid:2", "sticker_id": 2, "version": "A版", "excluded": False},
                    {"item_key": "sid:3", "sticker_id": 3, "version": "B版", "excluded": False},
                    {"item_key": "sid:4", "sticker_id": 4, "version": "B版", "excluded": True},
                ],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    m2 = pack2 / "manifest.json"
    m2.write_text(
        json.dumps(
            {
                "pack": {"title": "贴纸包 圣诞", "base_slug": "flandre_xmas", "version": "圣诞主题"},
                "items": [
                    {"item_key": "sid:5", "sticker_id": 5, "version": "圣诞主题", "excluded": False},
                ],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    draft_key = "haruya__flandre__core"
    url1 = "https://t.me/addstickers/flandre_ab_by_testbot"
    url2 = "https://t.me/addstickers/flandre_xmas_by_testbot"
    with write_tx(settings.catalog_db) as conn:
        conn.execute(
            "INSERT INTO tg_packs (pack_name, pack_title, pack_url, manifest_path, sticker_count, status) "
            "VALUES (?, ?, ?, ?, ?, 'synced')",
            ("flandre_ab_by_testbot", "贴纸包 A+B", url1, str(m1), 3),
        )
        conn.execute(
            "INSERT INTO tg_packs (pack_name, pack_title, pack_url, manifest_path, sticker_count, status) "
            "VALUES (?, ?, ?, ?, ?, 'synced')",
            ("flandre_xmas_by_testbot", "贴纸包 圣诞", url2, str(m2), 1),
        )
        conn.execute(
            """
            INSERT INTO channel_posts (
                draft_key, character_name, artist_name, variant, title,
                pack_names_json, pack_urls_json, manifest_paths_json,
                sticker_count, draft_dir, post_draft_path, channel_id, status
            ) VALUES (?, '芙兰朵露·斯卡蕾特', '春也Haruya', '', '芙兰朵露 精选 @muzimi2',
                      ?, ?, ?, 4, ?, ?, '@muzimi2', 'pending_review')
            """,
            (
                draft_key,
                json.dumps(["flandre_ab_by_testbot", "flandre_xmas_by_testbot"]),
                json.dumps([url1, url2]),
                json.dumps([str(m1), str(m2)]),
                str(draft_dir),
                str(md_path),
            ),
        )
        rev = add_draft_revision(
            conn,
            draft_key=draft_key,
            source="initial_build",
            telegram_html=initial_html,
            preview_config={},
        )
    return {
        "draft_key": draft_key,
        "md_path": md_path,
        "initial_html": initial_html,
        "revision_id": rev["revision_id"],
        "urls": [url1, url2],
    }


def _db_snapshot(settings: BackendSettings, draft_key: str) -> dict[str, Any]:
    conn = connect_backend_db(settings.catalog_db)
    try:
        post = dict(conn.execute("SELECT * FROM channel_posts WHERE draft_key = ?", (draft_key,)).fetchone())
        rev_count = conn.execute(
            "SELECT COUNT(*) AS c FROM draft_revisions WHERE draft_key = ?", (draft_key,)
        ).fetchone()["c"]
        ev_count = conn.execute(
            "SELECT COUNT(*) AS c FROM review_events WHERE draft_key = ?", (draft_key,)
        ).fetchone()["c"]
    finally:
        conn.close()
    return {"post": post, "rev_count": int(rev_count), "ev_count": int(ev_count)}


def test_template_preview_auth_and_strict_templates_zero_model_calls(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    settings = _make_settings(tmp_path)
    fx = _seed_fixture(settings)
    dk = fx["draft_key"]

    import server.copy_reviser as copy_reviser

    def _forbidden(*args: Any, **kwargs: Any) -> Any:
        raise AssertionError("strict mode must not invoke any model adapter")

    monkeypatch.setattr(copy_reviser, "revise_copy_with_llm", _forbidden)
    monkeypatch.setattr(copy_reviser, "_call_gemini_copy_api", _forbidden)
    monkeypatch.setattr(copy_reviser, "_call_openai_compat_copy_api", _forbidden)

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        assert client.post(f"/api/v1/drafts/{dk}/template-preview", json={}).status_code == 401
        assert (
            client.post(
                f"/api/v1/drafts/{dk}/template-preview",
                json={},
                headers={"Authorization": "Bearer wrong-token"},
            ).status_code
            == 401
        )

        for template in ("standard", "minimal", "collection"):
            r = client.post(
                f"/api/v1/drafts/{dk}/template-preview",
                json={"template": template, "mode": "strict"},
                headers=AUTH_HEADERS,
            )
            assert r.status_code == 200, r.text
            data = r.json()
            assert data["draft_key"] == dk
            assert data["template"] == template
            assert data["mode"] == "strict"
            assert data["applied"] is False
            assert data["model_used"] == "none"
            assert data["original_html"] == fx["initial_html"]
            assert data["current_revision_id"] == fx["revision_id"]

            locked = data["locked_fields"]
            assert locked["character_name"] == "芙兰朵露·斯卡蕾特"
            assert locked["artist_name"] == "春也Haruya"
            assert locked["total_stickers"] == 4
            assert locked["version_counts"] == {"A版": 2, "B版": 1, "圣诞主题": 1}
            assert locked["pack_links"] == fx["urls"]
            assert "#芙兰朵露" in locked["hashtags"]

            html = data["proposed_html"]
            assert "芙兰朵露·斯卡蕾特" in html
            assert "春也Haruya" in html
            assert "A版（2张）" in html and "B版（1张）" in html and "圣诞主题（1张）" in html
            assert "4" in html
            for url in fx["urls"]:
                assert f'href="{url}"' in html
            for tag in locked["hashtags"]:
                assert tag in html
            assert data["diff_summary"]


def test_template_preview_is_read_only(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.delenv("TG_BOT_TOKEN", raising=False)
    settings = _make_settings(tmp_path)
    fx = _seed_fixture(settings)
    dk = fx["draft_key"]
    before_md = fx["md_path"].read_text(encoding="utf-8")
    before_db = _db_snapshot(settings, dk)

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        r = client.post(
            f"/api/v1/drafts/{dk}/template-preview",
            json={"template": "collection", "mode": "strict"},
            headers=AUTH_HEADERS,
        )
        assert r.status_code == 200
        assert r.json()["applied"] is False

    after_db = _db_snapshot(settings, dk)
    assert fx["md_path"].read_text(encoding="utf-8") == before_md
    assert after_db["rev_count"] == before_db["rev_count"]
    assert after_db["ev_count"] == before_db["ev_count"]
    assert after_db["post"] == before_db["post"]


def test_template_preview_missing_metadata_returns_422(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.delenv("TG_BOT_TOKEN", raising=False)
    settings = _make_settings(tmp_path)
    fx = _seed_fixture(settings)
    dk = fx["draft_key"]
    with write_tx(settings.catalog_db) as conn:
        conn.execute(
            "UPDATE channel_posts SET artist_name = '', pack_urls_json = '[]', manifest_paths_json = '[]' "
            "WHERE draft_key = ?",
            (dk,),
        )
        conn.execute("UPDATE tg_packs SET pack_url = ''")

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        r = client.post(
            f"/api/v1/drafts/{dk}/template-preview",
            json={"template": "standard", "mode": "strict"},
            headers=AUTH_HEADERS,
        )
        assert r.status_code == 422
        detail = r.json()["detail"]
        assert "artist_name" in detail
        assert "version_counts" in detail
        assert "pack_links" in detail
        assert "proposed_html" not in r.json()

        # validation / not-found errors
        assert (
            client.post(
                f"/api/v1/drafts/missing_draft/template-preview",
                json={},
                headers=AUTH_HEADERS,
            ).status_code
            == 404
        )
        assert (
            client.post(
                f"/api/v1/drafts/{dk}/template-preview",
                json={"template": "unknown"},
                headers=AUTH_HEADERS,
            ).status_code
            == 422
        )
        assert (
            client.post(
                f"/api/v1/drafts/{dk}/template-preview",
                json={"mode": "polish", "feedback": "  "},
                headers=AUTH_HEADERS,
            ).status_code
            == 422
        )


def test_template_preview_polish_uses_fake_model_and_escapes_output(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    settings = _make_settings(
        tmp_path,
        llm_copy_provider="gemini",
        llm_copy_model="gemini-2.5-flash",
        llm_copy_api_key="fake-gemini-key-for-template-test",
    )
    fx = _seed_fixture(settings)
    dk = fx["draft_key"]

    import server.copy_reviser as copy_reviser

    calls: list[dict[str, Any]] = []

    def fake_gemini(**kw: Any) -> str:
        calls.append(kw)
        return (
            "```html\n"
            "<b>甜到融化</b> <script>alert(1)</script><div>  软乎乎 的第二段 A&B </div>\n"
            "```"
        )

    monkeypatch.setattr(copy_reviser, "_call_gemini_copy_api", fake_gemini)
    before_md = fx["md_path"].read_text(encoding="utf-8")
    before_db = _db_snapshot(settings, dk)

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        r = client.post(
            f"/api/v1/drafts/{dk}/template-preview",
            json={
                "template": "minimal",
                "mode": "polish",
                "feedback": "加一句温柔短句",
            },
            headers=AUTH_HEADERS,
        )
        assert r.status_code == 200, r.text
        data = r.json()
        assert len(calls) == 1
        assert calls[0]["system_prompt"] == copy_reviser.PARAGRAPH_POLISH_SYSTEM_PROMPT
        assert data["mode"] == "polish"
        assert data["model_used"] == "gemini/gemini-2.5-flash"
        assert data["applied"] is False
        html = data["proposed_html"]
        assert "甜到融化" in html
        assert "软乎乎 的第二段 A&amp;B" in html
        assert "<script" not in html
        assert "<div" not in html
        assert html.count("<i>") == 1
        # locked fields still server-rendered
        assert "A版（2张）" in html and "B版（1张）" in html and "圣诞主题（1张）" in html
        assert "春也Haruya" in html and "芙兰朵露·斯卡蕾特" in html
        for url in fx["urls"]:
            assert f'href="{url}"' in html
        assert "#东方Project" in html

    after_db = _db_snapshot(settings, dk)
    assert fx["md_path"].read_text(encoding="utf-8") == before_md
    assert after_db["rev_count"] == before_db["rev_count"]
    assert after_db["ev_count"] == before_db["ev_count"]
    assert after_db["post"] == before_db["post"]


def test_template_preview_polish_model_failure_returns_502_and_no_writes(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    fake_key = "fake-gemini-key-for-template-failure"
    settings = _make_settings(
        tmp_path,
        llm_copy_provider="gemini",
        llm_copy_model="gemini-2.5-flash",
        llm_copy_api_key=fake_key,
    )
    fx = _seed_fixture(settings)
    dk = fx["draft_key"]

    import server.copy_reviser as copy_reviser

    def boom(**kw: Any) -> str:
        raise RuntimeError(f"simulated model failure with key {fake_key}")

    monkeypatch.setattr(copy_reviser, "_call_gemini_copy_api", boom)
    before_md = fx["md_path"].read_text(encoding="utf-8")
    before_db = _db_snapshot(settings, dk)

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        r = client.post(
            f"/api/v1/drafts/{dk}/template-preview",
            json={"template": "standard", "mode": "polish", "feedback": "更活泼"},
            headers=AUTH_HEADERS,
        )
        assert r.status_code == 502
        assert fake_key not in r.text

    after_db = _db_snapshot(settings, dk)
    assert fx["md_path"].read_text(encoding="utf-8") == before_md
    assert after_db == before_db


def _manifest_paths(settings: BackendSettings, draft_key: str) -> list[Path]:
    conn = connect_backend_db(settings.catalog_db)
    try:
        row = conn.execute(
            "SELECT manifest_paths_json FROM channel_posts WHERE draft_key = ?", (draft_key,)
        ).fetchone()
    finally:
        conn.close()
    return [Path(p) for p in json.loads(row["manifest_paths_json"])]


def test_template_preview_counts_match_review_service_with_default_version(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.delenv("TG_BOT_TOKEN", raising=False)
    settings = _make_settings(tmp_path)
    fx = _seed_fixture(settings)
    dk = fx["draft_key"]
    m1, m2 = _manifest_paths(settings, dk)
    manifest = json.loads(m1.read_text(encoding="utf-8"))
    manifest["pack"]["version"] = ""
    manifest["items"].append(
        {"item_key": "sid:6", "sticker_id": 6, "version": "", "excluded": False}
    )
    m1.write_text(json.dumps(manifest, ensure_ascii=False), encoding="utf-8")

    from server.services.review_service import _compute_manifest_version_breakdown

    expected = _compute_manifest_version_breakdown([str(m1), str(m2)])
    assert expected == {"A版": 2, "B版": 1, "默认版": 1, "圣诞主题": 1}

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        r = client.post(
            f"/api/v1/drafts/{dk}/template-preview",
            json={"template": "minimal", "mode": "strict"},
            headers=AUTH_HEADERS,
        )
        assert r.status_code == 200, r.text
        data = r.json()
        assert data["locked_fields"]["version_counts"] == expected
        assert data["locked_fields"]["total_stickers"] == 5
        assert "默认版（1张）" in data["proposed_html"]


@pytest.mark.parametrize("damage", ["missing", "corrupt"])
def test_template_preview_missing_or_corrupt_manifest_returns_422(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    damage: str,
) -> None:
    monkeypatch.delenv("TG_BOT_TOKEN", raising=False)
    settings = _make_settings(tmp_path)
    fx = _seed_fixture(settings)
    dk = fx["draft_key"]
    _, m2 = _manifest_paths(settings, dk)
    if damage == "missing":
        m2.unlink()
    else:
        m2.write_text("{not valid json", encoding="utf-8")

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        r = client.post(
            f"/api/v1/drafts/{dk}/template-preview",
            json={"template": "standard", "mode": "strict"},
            headers=AUTH_HEADERS,
        )
        assert r.status_code == 422, r.text
        detail = r.json()["detail"]
        assert "manifest:" in detail
        assert m2.name in detail
        assert "proposed_html" not in r.json()


def test_template_preview_polish_rejects_whole_post_output(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    settings = _make_settings(
        tmp_path,
        llm_copy_provider="gemini",
        llm_copy_model="gemini-2.5-flash",
        llm_copy_api_key="fake-gemini-key-for-whole-post-test",
    )
    fx = _seed_fixture(settings)
    dk = fx["draft_key"]

    import server.copy_reviser as copy_reviser

    calls: list[dict[str, Any]] = []

    def fake_gemini(**kw: Any) -> str:
        calls.append(kw)
        return fx["initial_html"]

    monkeypatch.setattr(copy_reviser, "_call_gemini_copy_api", fake_gemini)
    before_db = _db_snapshot(settings, dk)
    before_md = fx["md_path"].read_text(encoding="utf-8")

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        r = client.post(
            f"/api/v1/drafts/{dk}/template-preview",
            json={"template": "standard", "mode": "polish", "feedback": "更温柔"},
            headers=AUTH_HEADERS,
        )
        assert r.status_code == 422, r.text
        assert r.json()["detail"].startswith("Template polish output rejected:")
        assert "proposed_html" not in r.json()
        assert len(calls) == 1
        assert calls[0]["system_prompt"] == copy_reviser.PARAGRAPH_POLISH_SYSTEM_PROMPT

    assert fx["md_path"].read_text(encoding="utf-8") == before_md
    assert _db_snapshot(settings, dk) == before_db


def test_template_preview_polish_rejects_forbidden_paragraph_content(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    settings = _make_settings(
        tmp_path,
        llm_copy_provider="gemini",
        llm_copy_model="gemini-2.5-flash",
        llm_copy_api_key="fake-gemini-key-for-violation-test",
    )
    fx = _seed_fixture(settings)
    dk = fx["draft_key"]

    import server.copy_reviser as copy_reviser

    current = {"value": ""}

    def fake_gemini(**kw: Any) -> str:
        return current["value"]

    monkeypatch.setattr(copy_reviser, "_call_gemini_copy_api", fake_gemini)
    bad_outputs = [
        "看看 https://t.me/addstickers/flandre_ab_by_testbot 超可爱",
        "关注 @muzimi2 超可爱",
        "超可爱 #芙兰朵露",
        "一共 4 张超可爱",
        "第一段\n第二段",
        '<a href="https://t.me/addstickers/x">超可爱</a>',
        "包含版本 超可爱",
        "甜" * 161,
    ]

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        for bad in bad_outputs:
            current["value"] = bad
            r = client.post(
                f"/api/v1/drafts/{dk}/template-preview",
                json={"template": "minimal", "mode": "polish", "feedback": "更可爱"},
                headers=AUTH_HEADERS,
            )
            assert r.status_code == 422, (bad, r.text)
            detail = r.json()["detail"]
            assert detail.startswith("Template polish output rejected:"), detail
            assert "proposed_html" not in r.json()
