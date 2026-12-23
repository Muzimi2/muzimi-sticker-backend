"""Verification tests for backend auth, fail-fast security, status redaction, and safe HTTP Range media streaming."""

from __future__ import annotations

import json
import os
from pathlib import Path

from fastapi import Depends
from fastapi.testclient import TestClient
import pytest

from server.app import create_app
from server.auth import AuthContext, require_auth
from server.config import BackendSettings
from server.db import connect_backend_db, init_backend_db
from server.media import resolve_safe_library_path


def _make_settings(
    tmp_path: Path,
    *,
    backend_host: str = "127.0.0.1",
    api_auth_mode: str = "",
    api_bearer_token: str = "",
    api_bearer_tokens: str = "",
    llm_copy_api_key: str = "",
    vlm_api_key: str = "",
) -> BackendSettings:
    lib_root = tmp_path / "library"
    lib_root.mkdir(parents=True, exist_ok=True)
    db_path = lib_root / "catalog.sqlite"
    return BackendSettings(
        backend_host=backend_host,
        backend_port=8000,
        api_auth_mode=api_auth_mode,
        api_bearer_token=api_bearer_token,
        api_bearer_tokens=api_bearer_tokens,
        cors_allow_origins="",
        library_root=lib_root,
        catalog_db=db_path,
        tg_channel_id="@muzimi2",
        llm_copy_provider="",
        llm_copy_model="",
        llm_copy_base_url="",
        llm_copy_api_key=llm_copy_api_key,
        vlm_provider="",
        vlm_model="",
        vlm_base_url="",
        vlm_api_key=vlm_api_key,
    )


def _seed_media_fixtures(lib_root: Path, db_path: Path) -> dict[str, Path]:
    init_backend_db(db_path)

    base = lib_root / "东方Project" / "东方红魔乡" / "博丽灵梦" / "春也Haruya"
    draft_dir = base / "draft" / "reimu_test"
    draft_dir.mkdir(parents=True, exist_ok=True)
    webm_dir = base / "A版" / "webm"
    webm_dir.mkdir(parents=True, exist_ok=True)
    raw_dir = base / "A版" / "raw"
    raw_dir.mkdir(parents=True, exist_ok=True)
    kf_dir = base / "A版" / "pack" / "keyframes"
    kf_dir.mkdir(parents=True, exist_ok=True)

    mp4_bytes = bytes(range(256)) * 4  # 1024 bytes deterministic payload
    png_bytes = b"\x89PNG\r\n\x1a\n" + b"PNGDATA" * 20
    md_bytes = "# Draft\n\n```html\n<b>Hello @muzimi2</b>\n```\n".encode("utf-8")
    webm_bytes = b"\x1a\x45\xdf\xa3" + b"WEBM" * 64
    gif_bytes = b"GIF89a" + b"GIFDATA" * 32
    kf_bytes = b"\x89PNG\r\n\x1a\n" + b"KEYFRAME" * 16

    mp4_path = draft_dir / "preview_grid.mp4"
    png_path = draft_dir / "preview_grid.png"
    md_path = draft_dir / "post_draft.md"
    webm_path = webm_dir / "00101_wave.webm"
    raw_path = raw_dir / "00101_wave.gif"
    kf_path = kf_dir / "sid_101.png"

    mp4_path.write_bytes(mp4_bytes)
    png_path.write_bytes(png_bytes)
    md_path.write_bytes(md_bytes)
    webm_path.write_bytes(webm_bytes)
    raw_path.write_bytes(gif_bytes)
    kf_path.write_bytes(kf_bytes)

    # Disallowed / out-of-bounds test files
    inbox_file = lib_root / "_inbox" / "staged_preview.mp4"
    inbox_file.parent.mkdir(parents=True, exist_ok=True)
    inbox_file.write_bytes(b"INBOX_SECRET_DATA")

    outside_file = lib_root.parent / "outside_secret.png"
    outside_file.write_bytes(b"OUTSIDE_SECRET_DATA")

    disallowed_ext = draft_dir / "notes.txt"
    disallowed_ext.write_text("not allowed", encoding="utf-8")

    conn = connect_backend_db(db_path)
    try:
        conn.execute(
            """
            INSERT INTO stickers (
                sticker_id, source_site, work_major, work, work_minor,
                character_name, artist_name, version, gif_url, local_path, is_duplicate, status
            ) VALUES (101, 'test', '游戏', '东方Project', '东方红魔乡', '博丽灵梦', '春也Haruya', 'A版', 'https://example.invalid/101.gif', ?, 0, 'organized')
            """,
            (str(raw_path),),
        )
        conn.execute(
            """
            INSERT INTO conversions (
                sticker_id, input_path, output_path, status, file_size
            ) VALUES (101, ?, ?, 'done', ?)
            """,
            (str(raw_path), str(webm_path), len(webm_bytes)),
        )
        conn.execute(
            """
            INSERT INTO sticker_tags (
                item_key, sticker_id, webm_path, keyframes_path, emoji_list, keywords, caption, reviewed
            ) VALUES ('sid:101', 101, ?, ?, '["👋"]', '["你好"]', '招手', 1)
            """,
            (str(webm_path), str(kf_path)),
        )

        # Sticker pointing at _inbox (must be forbidden)
        conn.execute(
            """
            INSERT INTO stickers (
                sticker_id, source_site, work_major, work, work_minor, character_name, artist_name, gif_url, local_path, is_duplicate, status
            ) VALUES (202, 'test', '游戏', '东方Project', '东方红魔乡', '博丽灵梦', '春也Haruya', 'https://example.invalid/202.gif', ?, 0, 'organized')
            """,
            (str(inbox_file),),
        )
        conn.execute(
            """
            INSERT INTO conversions (sticker_id, input_path, output_path, status)
            VALUES (202, ?, ?, 'done')
            """,
            (str(inbox_file), str(inbox_file)),
        )

        # Sticker pointing outside LIBRARY_ROOT (must be forbidden)
        conn.execute(
            """
            INSERT INTO stickers (
                sticker_id, source_site, work_major, work, work_minor, character_name, artist_name, gif_url, local_path, is_duplicate, status
            ) VALUES (303, 'test', '游戏', '东方Project', '东方红魔乡', '博丽灵梦', '春也Haruya', 'https://example.invalid/303.gif', ?, 0, 'organized')
            """,
            (str(outside_file),),
        )
        conn.execute(
            """
            INSERT INTO conversions (sticker_id, input_path, output_path, status)
            VALUES (303, ?, ?, 'done')
            """,
            (str(outside_file), str(outside_file)),
        )

        # Valid draft
        conn.execute(
            """
            INSERT INTO channel_posts (
                draft_key, character_name, artist_name, title,
                draft_dir, post_draft_path, preview_grid_paths_json, animated_grid_path, status
            ) VALUES (?, '博丽灵梦', '春也Haruya', '灵梦测试包', ?, ?, ?, ?, 'draft')
            """,
            (
                "reimu_valid",
                str(draft_dir),
                str(md_path),
                json.dumps([str(png_path)]),
                str(mp4_path),
            ),
        )

        # Draft attempting traversal to outside file and _inbox
        conn.execute(
            """
            INSERT INTO channel_posts (
                draft_key, character_name, artist_name, title,
                draft_dir, post_draft_path, preview_grid_paths_json, animated_grid_path, status
            ) VALUES (?, '博丽灵梦', '春也Haruya', '恶意草稿', ?, ?, ?, ?, 'draft')
            """,
            (
                "reimu_escape",
                str(draft_dir),
                str(disallowed_ext),
                json.dumps([str(lib_root / ".." / "outside_secret.png")]),
                str(inbox_file),
            ),
        )
        conn.commit()
    finally:
        conn.close()

    return {
        "mp4": mp4_path,
        "png": png_path,
        "md": md_path,
        "webm": webm_path,
        "raw": raw_path,
        "keyframe": kf_path,
        "inbox": inbox_file,
        "outside": outside_file,
        "disallowed_ext": disallowed_ext,
    }


def test_fail_fast_non_loopback_without_bearer_token(tmp_path: Path) -> None:
    """Non-loopback host bindings without Bearer token MUST fail fast with ValueError."""
    for host in ("0.0.0.0", "192.168.1.25", "100.64.0.5"):
        settings = _make_settings(tmp_path, backend_host=host, api_bearer_token="")
        with pytest.raises(ValueError, match="non-loopback"):
            settings.validate_runtime_security()
        with pytest.raises(ValueError, match="non-loopback"):
            create_app(settings)

    # Explicit bearer mode with no token also fails fast even on loopback
    bearer_missing = _make_settings(tmp_path, backend_host="127.0.0.1", api_auth_mode="bearer")
    with pytest.raises(ValueError, match="API_AUTH_MODE=bearer"):
        bearer_missing.validate_runtime_security()

    # Non-loopback with disabled auth mode fails fast even if token is set
    disabled_lan = _make_settings(
        tmp_path,
        backend_host="0.0.0.0",
        api_auth_mode="disabled",
        api_bearer_token="tok-123",
    )
    with pytest.raises(ValueError, match="auth disabled"):
        disabled_lan.validate_runtime_security()

    # Non-loopback WITH token succeeds cleanly
    lan_ok = _make_settings(tmp_path, backend_host="0.0.0.0", api_bearer_token="strong-lan-token-xyz")
    assert lan_ok.validate_runtime_security() == "bearer"
    app = create_app(lan_ok)
    with TestClient(app) as client:
        assert client.get("/api/v1/health").status_code == 200


def test_bearer_auth_local_open_and_secret_redaction(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Verify Bearer auth (401/200), loopback local-open, public /health, and zero secrets in /status."""
    fake_bearer_1 = "test-bearer-primary-987654321"
    fake_bearer_2 = "test-bearer-secondary-abcdef"
    fake_tg_token = "123456789:FAKE_TELEGRAM_BOT_SECRET_TOKEN_VALUE"
    fake_llm_key = "fake-llm-copy-secret-key-xyz"

    monkeypatch.setenv("TG_BOT_TOKEN", fake_tg_token)

    settings = _make_settings(
        tmp_path,
        backend_host="0.0.0.0",
        api_bearer_token=fake_bearer_1,
        api_bearer_tokens=f"{fake_bearer_2}",
        llm_copy_api_key=fake_llm_key,
    )
    _seed_media_fixtures(settings.library_root, settings.catalog_db)

    # repr() and safe_summary() must never leak secrets
    settings_repr = repr(settings)
    summary_json = json.dumps(settings.safe_summary())
    for secret in (fake_bearer_1, fake_bearer_2, fake_tg_token, fake_llm_key):
        assert secret not in settings_repr
        assert secret not in summary_json

    app = create_app(settings)
    with TestClient(app) as client:
        # /health is always public
        r_health = client.get("/api/v1/health")
        assert r_health.status_code == 200
        assert r_health.json()["status"] == "ok"

        # /status without token -> 401 + WWW-Authenticate: Bearer
        r_no_auth = client.get("/api/v1/status")
        assert r_no_auth.status_code == 401
        assert r_no_auth.headers.get("www-authenticate") == "Bearer"

        # /status with wrong token or wrong scheme -> 401
        assert client.get("/api/v1/status", headers={"Authorization": "Bearer wrong"}).status_code == 401
        assert client.get("/api/v1/status", headers={"Authorization": f"Basic {fake_bearer_1}"}).status_code == 401

        # /status with either configured Bearer token -> 200
        for tok in (fake_bearer_1, fake_bearer_2):
            r_ok = client.get("/api/v1/status", headers={"Authorization": f"Bearer {tok}"})
            assert r_ok.status_code == 200
            body = r_ok.json()
            assert body["status"] == "ok"
            assert body["auth_mode"] == "bearer"
            assert body["gpu_busy"] is False
            assert body["bot_configured"] is True
            assert body["llm_configured"] is True
            assert body["counts"]["stickers_total"] == 3
            assert body["counts"]["channel_posts_total"] == 2
            # Zero secret strings anywhere in response
            raw_text = r_ok.text
            for secret in (fake_bearer_1, fake_bearer_2, fake_tg_token, fake_llm_key):
                assert secret not in raw_text

    # Loopback local-open mode (no Bearer token, no TG/LLM secrets)
    monkeypatch.delenv("TG_BOT_TOKEN", raising=False)
    local_settings = _make_settings(tmp_path / "local_open", backend_host="127.0.0.1")
    init_backend_db(local_settings.catalog_db)
    local_app = create_app(local_settings)
    with TestClient(local_app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        r_local = client.get("/api/v1/status")
        assert r_local.status_code == 200
        data = r_local.json()
        assert data["auth_mode"] == "local-open"
        assert data["bot_configured"] is False
        assert data["llm_configured"] is False


def test_media_streaming_range_etag_and_security_guards(tmp_path: Path) -> None:
    """Verify 200, 206 Partial Content, 304 ETag, 416 Range errors, and traversal/_inbox/out-of-root rejections."""
    token = "media-test-token-123"
    settings = _make_settings(tmp_path, backend_host="127.0.0.1", api_bearer_token=token)
    files = _seed_media_fixtures(settings.library_root, settings.catalog_db)
    headers = {"Authorization": f"Bearer {token}"}

    app = create_app(settings)
    with TestClient(app) as client:
        # Media routes require auth when Bearer mode is enabled
        assert client.get("/api/v1/media/drafts/reimu_valid/preview_grid.mp4").status_code == 401

        # 1. Full 200 response with Accept-Ranges + ETag
        mp4_expected = files["mp4"].read_bytes()
        r_full = client.get("/api/v1/media/drafts/reimu_valid/preview_grid.mp4", headers=headers)
        assert r_full.status_code == 200
        assert r_full.headers["accept-ranges"] == "bytes"
        assert r_full.headers["content-type"].startswith("video/mp4")
        assert int(r_full.headers["content-length"]) == len(mp4_expected)
        etag = r_full.headers["etag"]
        assert etag
        assert r_full.content == mp4_expected

        # 2. Conditional ETag -> 304 Not Modified
        r_304 = client.get(
            "/api/v1/media/drafts/reimu_valid/preview_grid.mp4",
            headers={**headers, "If-None-Match": etag},
        )
        assert r_304.status_code == 304

        # 3. HTTP 206 Partial Content: explicit range, open-ended range, suffix range
        r_part = client.get(
            "/api/v1/media/drafts/reimu_valid/preview_grid.mp4",
            headers={**headers, "Range": "bytes=10-25"},
        )
        assert r_part.status_code == 206
        assert r_part.headers["content-range"] == f"bytes 10-25/{len(mp4_expected)}"
        assert int(r_part.headers["content-length"]) == 16
        assert r_part.content == mp4_expected[10:26]

        r_open = client.get(
            "/api/v1/media/drafts/reimu_valid/preview_grid.mp4",
            headers={**headers, "Range": "bytes=1000-"},
        )
        assert r_open.status_code == 206
        assert r_open.headers["content-range"] == f"bytes 1000-1023/{len(mp4_expected)}"
        assert r_open.content == mp4_expected[1000:]

        r_suffix = client.get(
            "/api/v1/media/drafts/reimu_valid/preview_grid.mp4",
            headers={**headers, "Range": "bytes=-12"},
        )
        assert r_suffix.status_code == 206
        assert r_suffix.headers["content-range"] == f"bytes 1012-1023/{len(mp4_expected)}"
        assert r_suffix.content == mp4_expected[-12:]

        # 4. Invalid / unsatisfiable ranges -> 416
        for bad_range in ("bytes=5000-6000", "bytes=50-10", "bytes=0-1,2-3", "items=0-5", "bytes=-0"):
            r_416 = client.get(
                "/api/v1/media/drafts/reimu_valid/preview_grid.mp4",
                headers={**headers, "Range": bad_range},
            )
            assert r_416.status_code == 416, f"Expected 416 for Range={bad_range!r}"
            assert r_416.headers["content-range"] == f"bytes */{len(mp4_expected)}"

        # 5. PNG and Markdown draft assets
        r_png = client.get("/api/v1/media/drafts/reimu_valid/preview_grid.png", headers=headers)
        assert r_png.status_code == 200
        assert r_png.headers["content-type"].startswith("image/png")
        assert r_png.content == files["png"].read_bytes()

        r_md = client.get("/api/v1/media/drafts/reimu_valid/post_draft.md", headers=headers)
        assert r_md.status_code == 200
        assert "text/markdown" in r_md.headers["content-type"]
        assert b"Hello @muzimi2" in r_md.content

        # 6. Sticker media streaming (webm, raw, keyframe) + Range 206
        r_webm = client.get("/api/v1/media/stickers/101?kind=webm", headers={**headers, "Range": "bytes=0-15"})
        assert r_webm.status_code == 206
        assert r_webm.headers["content-type"].startswith("video/webm")
        assert r_webm.content == files["webm"].read_bytes()[:16]

        r_raw = client.get("/api/v1/media/stickers/101?kind=raw", headers=headers)
        assert r_raw.status_code == 200
        assert r_raw.headers["content-type"].startswith("image/gif")
        assert r_raw.content == files["raw"].read_bytes()

        r_kf = client.get("/api/v1/media/stickers/101?kind=keyframe", headers=headers)
        assert r_kf.status_code == 200
        assert r_kf.headers["content-type"].startswith("image/png")
        assert r_kf.content == files["keyframe"].read_bytes()

        # 7. Security rejections: _inbox, traversal/out-of-root, disallowed extension, unknown asset
        r_inbox_draft = client.get("/api/v1/media/drafts/reimu_escape/preview_grid.mp4", headers=headers)
        assert r_inbox_draft.status_code == 403

        r_traversal_draft = client.get("/api/v1/media/drafts/reimu_escape/preview_grid.png", headers=headers)
        assert r_traversal_draft.status_code == 403

        r_bad_ext = client.get("/api/v1/media/drafts/reimu_escape/post_draft.md", headers=headers)
        assert r_bad_ext.status_code == 403

        r_inbox_sticker = client.get("/api/v1/media/stickers/202?kind=webm", headers=headers)
        assert r_inbox_sticker.status_code == 403

        r_outside_sticker = client.get("/api/v1/media/stickers/303?kind=webm", headers=headers)
        assert r_outside_sticker.status_code == 403

        r_unknown_asset = client.get("/api/v1/media/drafts/reimu_valid/catalog.sqlite", headers=headers)
        assert r_unknown_asset.status_code in (400, 403, 404, 422)

        r_missing_sticker = client.get("/api/v1/media/stickers/999999?kind=webm", headers=headers)
        assert r_missing_sticker.status_code == 404


def test_resolve_safe_library_path_direct_guards(tmp_path: Path) -> None:
    """Directly verify resolve_safe_library_path blocks traversal, _inbox, non-media, and symlinks."""
    lib_root = tmp_path / "library"
    lib_root.mkdir()
    outside = tmp_path / "secret.png"
    outside.write_bytes(b"SECRET")
    inbox = lib_root / "_inbox" / "tmp.png"
    inbox.parent.mkdir(parents=True)
    inbox.write_bytes(b"INBOX")
    sqlite_file = lib_root / "catalog.sqlite"
    sqlite_file.write_bytes(b"SQLITE")

    with pytest.raises(PermissionError):
        resolve_safe_library_path("../secret.png", lib_root)
    with pytest.raises(PermissionError):
        resolve_safe_library_path(outside, lib_root)
    with pytest.raises(PermissionError):
        resolve_safe_library_path(inbox, lib_root)
    with pytest.raises(PermissionError):
        resolve_safe_library_path(sqlite_file, lib_root)
    with pytest.raises(FileNotFoundError):
        resolve_safe_library_path(lib_root / "missing.png", lib_root)

    # Attempt symlink escape check if OS permits symlink creation
    link_path = lib_root / "escape_link.png"
    try:
        os.symlink(outside, link_path)
    except (OSError, NotImplementedError):
        pass
    else:
        with pytest.raises(PermissionError):
            resolve_safe_library_path(link_path, lib_root)
