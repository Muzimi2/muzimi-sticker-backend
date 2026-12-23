"""Isolated V2 tests for remote media auth and bounded low-bandwidth thumbnails."""

from __future__ import annotations

import io
import json
from pathlib import Path
import random
import subprocess

from fastapi.testclient import TestClient
from PIL import Image
import pytest

from server import thumbnails
from server.app import create_app
from server.config import BackendSettings
from server.db import connect_backend_db, init_backend_db
from shared.ffmpeg import find_binary


def _make_settings(
    tmp_path: Path,
    *,
    backend_host: str = "127.0.0.1",
    api_auth_mode: str = "",
    api_bearer_token: str = "",
    api_bearer_tokens: str = "",
    api_device_tokens: str = "",
    api_remote_enabled: bool = False,
    llm_copy_api_key: str = "",
    vlm_api_key: str = "",
) -> BackendSettings:
    lib_root = tmp_path / "library"
    lib_root.mkdir(parents=True, exist_ok=True)
    return BackendSettings(
        backend_host=backend_host,
        backend_port=8000,
        api_auth_mode=api_auth_mode,
        api_bearer_token=api_bearer_token,
        api_bearer_tokens=api_bearer_tokens,
        api_device_tokens=api_device_tokens,
        api_remote_enabled=api_remote_enabled,
        api_instance_id="remote-media-v2-test",
        cors_allow_origins="",
        library_root=lib_root,
        catalog_db=lib_root / "catalog.sqlite",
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


def _noise_png_bytes(width: int, height: int, *, mode: str = "RGB", seed: int = 7) -> bytes:
    rng = random.Random(seed)
    channels = 4 if mode == "RGBA" else 3
    data = rng.randbytes(width * height * channels)
    image = Image.frombytes(mode, (width, height), data)
    buffer = io.BytesIO()
    image.save(buffer, format="PNG")
    return buffer.getvalue()


def _animated_gif_bytes() -> bytes:
    frames = [
        Image.new("RGB", (640, 480), (220, 20, 20)),
        Image.new("RGB", (640, 480), (20, 180, 20)),
    ]
    buffer = io.BytesIO()
    frames[0].save(
        buffer,
        format="GIF",
        save_all=True,
        append_images=frames[1:],
        duration=120,
        loop=0,
    )
    return buffer.getvalue()


def _seed_library(library_root: Path, db_path: Path) -> dict[str, Path]:
    init_backend_db(db_path)
    base = library_root / "work" / "char" / "artist" / "A"
    draft_dir = base / "draft" / "v2"
    raw_dir = base / "raw"
    webm_dir = base / "webm"
    pack_dir = base / "pack"
    corrupt_dir = base / "draft" / "corrupt"
    for directory in (draft_dir, raw_dir, webm_dir, pack_dir, corrupt_dir):
        directory.mkdir(parents=True, exist_ok=True)

    draft_png = draft_dir / "preview_grid.png"
    draft_md = draft_dir / "post_draft.md"
    draft_mp4 = draft_dir / "preview_grid.mp4"
    raw_gif = raw_dir / "101.gif"
    webm_file = webm_dir / "101.webm"
    keyframe_png = pack_dir / "101_keyframe.png"
    corrupt_png = corrupt_dir / "preview_grid.png"

    draft_png.write_bytes(_noise_png_bytes(1200, 800, seed=11))
    draft_md.write_text("# Draft\n\nThumbnail test draft.\n", encoding="utf-8")
    draft_mp4.write_bytes(b"\x00\x00\x00\x18ftypmp42" + bytes(range(256)) * 2)
    raw_gif.write_bytes(_animated_gif_bytes())
    webm_file.write_bytes(b"\x1a\x45\xdf\xa3" + b"WEBMDATA" * 16)
    keyframe_png.write_bytes(_noise_png_bytes(900, 600, mode="RGBA", seed=13))
    corrupt_png.write_bytes(b"\x89PNG\r\n\x1a\nnot-a-valid-image")

    inbox_file = library_root / "_inbox" / "staged_secret.png"
    inbox_file.parent.mkdir(parents=True, exist_ok=True)
    inbox_file.write_bytes(_noise_png_bytes(32, 32, seed=3))
    outside_file = library_root.parent / "outside_secret.png"
    outside_file.write_bytes(_noise_png_bytes(32, 32, seed=4))

    conn = connect_backend_db(db_path)
    try:
        conn.execute(
            """
            INSERT INTO stickers (
                sticker_id, source_site, work_major, work, work_minor,
                character_name, artist_name, version, gif_url, local_path, is_duplicate, status
            ) VALUES (101, 'test', '游戏', '东方Project', '东方红魔乡', '博丽灵梦', '春也Haruya', 'A版', 'https://example.invalid/101.gif', ?, 0, 'organized')
            """,
            (str(raw_gif),),
        )
        conn.execute(
            """
            INSERT INTO conversions (sticker_id, input_path, output_path, status, file_size)
            VALUES (101, ?, ?, 'done', ?)
            """,
            (str(raw_gif), str(webm_file), webm_file.stat().st_size),
        )
        conn.execute(
            """
            INSERT INTO sticker_tags (
                item_key, sticker_id, webm_path, keyframes_path, emoji_list, keywords, caption, reviewed
            ) VALUES ('sid:101', 101, ?, ?, '["👋"]', '["你好"]', '招手', 1)
            """,
            (str(webm_file), str(keyframe_png)),
        )
        conn.execute(
            """
            INSERT INTO channel_posts (
                draft_key, character_name, artist_name, title,
                draft_dir, post_draft_path, preview_grid_paths_json, animated_grid_path, status
            ) VALUES (?, '博丽灵梦', '春也Haruya', '媒体缩略图测试', ?, ?, ?, ?, 'draft')
            """,
            (
                "v2_draft",
                str(draft_dir),
                str(draft_md),
                json.dumps([str(draft_png)]),
                str(draft_mp4),
            ),
        )
        conn.execute(
            """
            INSERT INTO channel_posts (
                draft_key, character_name, artist_name, title,
                draft_dir, post_draft_path, preview_grid_paths_json, animated_grid_path, status
            ) VALUES (?, '博丽灵梦', '春也Haruya', '损坏图片测试', ?, ?, ?, '', 'draft')
            """,
            (
                "v2_corrupt",
                str(corrupt_dir),
                str(draft_md),
                json.dumps([str(corrupt_png)]),
            ),
        )
        conn.execute(
            """
            INSERT INTO channel_posts (
                draft_key, character_name, artist_name, title,
                draft_dir, post_draft_path, preview_grid_paths_json, animated_grid_path, status
            ) VALUES (?, '博丽灵梦', '春也Haruya', '越权路径测试', ?, ?, ?, ?, 'draft')
            """,
            (
                "v2_forbidden",
                str(draft_dir),
                str(draft_md),
                json.dumps([str(outside_file)]),
                str(inbox_file),
            ),
        )
        conn.commit()
    finally:
        conn.close()

    return {
        "draft_dir": draft_dir,
        "draft_png": draft_png,
        "draft_md": draft_md,
        "draft_mp4": draft_mp4,
        "raw_gif": raw_gif,
        "webm": webm_file,
        "keyframe": keyframe_png,
        "corrupt_png": corrupt_png,
        "inbox": inbox_file,
        "outside": outside_file,
    }


def _write_tiny_video(path: Path, *, codec: str) -> None:
    ffmpeg = find_binary("ffmpeg")
    command = [
        ffmpeg,
        "-nostdin",
        "-hide_banner",
        "-loglevel",
        "error",
        "-y",
        "-f",
        "lavfi",
        "-i",
        "color=c=red:s=64x48:r=5:d=0.2",
        "-frames:v",
        "1",
        "-c:v",
        codec,
        "-pix_fmt",
        "yuv420p",
    ]
    if codec == "libvpx-vp9":
        command.extend(["-b:v", "50k"])
    elif codec == "mpeg4":
        command.extend(["-q:v", "5"])
    command.append(str(path))
    proc = subprocess.run(
        command,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=20,
        check=False,
    )
    assert proc.returncode == 0, proc.stderr.decode("utf-8", "replace")


def _assert_no_secret_echo(response, secrets: tuple[str, ...]) -> None:
    header_text = " ".join(f"{name}:{value}" for name, value in response.headers.items())
    for secret in secrets:
        assert secret not in response.text
        assert secret not in header_text


def test_thumbnail_low_bandwidth_static_images_and_legacy_range(tmp_path: Path) -> None:
    token = "v2-static-media-token-123"
    settings = _make_settings(tmp_path, api_auth_mode="bearer", api_bearer_token=token)
    files = _seed_library(settings.library_root, settings.catalog_db)
    headers = {"Authorization": f"Bearer {token}"}
    original_bytes = files["draft_png"].read_bytes()

    app = create_app(settings)
    with TestClient(app) as client:
        # Legacy behavior without thumb is unchanged: 200, ETag/304, 206 Range, private cache.
        r_original = client.get("/api/v1/media/drafts/v2_draft/preview_grid.png", headers=headers)
        assert r_original.status_code == 200
        assert r_original.content == original_bytes
        assert r_original.headers["content-type"].startswith("image/png")
        assert r_original.headers["accept-ranges"] == "bytes"
        assert r_original.headers["cache-control"] == "private, max-age=60"
        assert r_original.headers["etag"]
        r_original_range = client.get(
            "/api/v1/media/drafts/v2_draft/preview_grid.png",
            headers={**headers, "Range": "bytes=10-25"},
        )
        assert r_original_range.status_code == 206
        assert r_original_range.content == original_bytes[10:26]
        assert r_original_range.headers["content-range"].startswith("bytes 10-25/")
        r_original_304 = client.get(
            "/api/v1/media/drafts/v2_draft/preview_grid.png",
            headers={**headers, "If-None-Match": r_original.headers["etag"]},
        )
        assert r_original_304.status_code == 304

        # 320px low-bandwidth thumbnail: static JPEG, much smaller, private cache.
        thumb_url = "/api/v1/media/drafts/v2_draft/preview_grid.png?thumb=320"
        r_320 = client.get(thumb_url, headers=headers)
        assert r_320.status_code == 200, r_320.text
        assert r_320.headers["content-type"].startswith("image/jpeg")
        assert int(r_320.headers["content-length"]) == len(r_320.content)
        assert len(r_320.content) < len(original_bytes) // 5
        assert r_320.headers["cache-control"] == "private, max-age=300"
        assert "public" not in r_320.headers["cache-control"].lower()
        assert r_320.headers["vary"] == "Authorization"
        assert r_320.headers["accept-ranges"] == "bytes"
        assert r_320.headers["x-content-type-options"] == "nosniff"
        with Image.open(io.BytesIO(r_320.content)) as thumb:
            assert thumb.format == "JPEG"
            assert max(thumb.size) == 320
            width, height = thumb.size
            assert abs(width * 800 - height * 1200) <= 1200

        # Conditional GET and Range on the thumbnail avoid re-downloading over low bandwidth.
        r_thumb_304 = client.get(
            thumb_url,
            headers={**headers, "If-None-Match": r_320.headers["etag"]},
        )
        assert r_thumb_304.status_code == 304
        assert r_thumb_304.content == b""
        assert r_thumb_304.headers["cache-control"] == "private, max-age=300"
        assert r_thumb_304.headers["etag"] == r_320.headers["etag"]
        r_thumb_range = client.get(thumb_url, headers={**headers, "Range": "bytes=0-31"})
        assert r_thumb_range.status_code == 206
        assert r_thumb_range.content == r_320.content[:32]
        assert r_thumb_range.headers["content-range"] == f"bytes 0-31/{len(r_320.content)}"

        # Simulate a bandwidth-constrained consumer reading small chunks.
        with client.stream("GET", thumb_url, headers=headers) as stream_response:
            assert stream_response.status_code == 200
            received = b"".join(stream_response.iter_bytes(chunk_size=64))
        assert received == r_320.content
        assert len(received) < len(original_bytes) // 5

        # 640px variant is distinct and still bounded below the original payload.
        r_640 = client.get("/api/v1/media/drafts/v2_draft/preview_grid.png?thumb=640", headers=headers)
        assert r_640.status_code == 200
        assert r_640.headers["cache-control"] == "private, max-age=300"
        assert len(r_640.content) < len(original_bytes)
        with Image.open(io.BytesIO(r_640.content)) as thumb:
            assert thumb.format == "JPEG"
            assert max(thumb.size) == 640
        assert r_320.headers["etag"] != r_640.headers["etag"]
        assert r_320.headers["etag"] != r_original.headers["etag"]

        # Sticker keyframe with alpha keeps transparency as PNG.
        r_keyframe = client.get(
            "/api/v1/media/stickers/101?kind=keyframe&thumb=320",
            headers=headers,
        )
        assert r_keyframe.status_code == 200, r_keyframe.text
        assert r_keyframe.headers["content-type"].startswith("image/png")
        assert r_keyframe.headers["cache-control"] == "private, max-age=300"
        with Image.open(io.BytesIO(r_keyframe.content)) as thumb:
            assert thumb.format == "PNG"
            assert max(thumb.size) <= 320
            assert thumb.mode == "RGBA"
            alpha_min, _ = thumb.getchannel("A").getextrema()
            assert alpha_min < 255

        # Sticker raw GIF uses the first frame as a static preview.
        r_gif = client.get("/api/v1/media/stickers/101?kind=raw&thumb=320", headers=headers)
        assert r_gif.status_code == 200, r_gif.text
        with Image.open(io.BytesIO(r_gif.content)) as thumb:
            assert max(thumb.size) == 320
            assert thumb.size == (320, 240)
        assert len(r_gif.content) < files["raw_gif"].stat().st_size * 2

        # Legacy sticker Range behavior is unchanged without thumb.
        r_webm_range = client.get(
            "/api/v1/media/stickers/101?kind=webm",
            headers={**headers, "Range": "bytes=0-7"},
        )
        assert r_webm_range.status_code == 206
        assert r_webm_range.content == files["webm"].read_bytes()[:8]
        assert r_webm_range.headers["content-type"].startswith("video/webm")
        assert r_webm_range.headers["cache-control"] == "private, max-age=60"

        # Invalid sizes are rejected by validation; markdown is not thumbnailable.
        for bad in ("128", "1024", "0", "abc"):
            assert client.get(
                f"/api/v1/media/drafts/v2_draft/preview_grid.png?thumb={bad}",
                headers=headers,
            ).status_code == 422
        r_md = client.get("/api/v1/media/drafts/v2_draft/post_draft.md?thumb=320", headers=headers)
        assert r_md.status_code == 415
        assert token not in r_md.text


def test_remote_mode_auth_device_isolation_and_no_secret_echo(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    device_phone = "v2-device-phone-token-Aa11"
    device_desktop = "v2-device-desktop-token-Bb22"
    legacy = "v2-legacy-shared-token-Cc33"
    fake_tg = "123456789:FAKE_TELEGRAM_BOT_SECRET_V2"
    fake_llm = "fake-llm-secret-key-v2"
    fake_vlm = "fake-vlm-secret-key-v2"
    secrets = (device_phone, device_desktop, legacy, fake_tg, fake_llm, fake_vlm)

    monkeypatch.setenv("TG_BOT_TOKEN", fake_tg)
    settings = _make_settings(
        tmp_path,
        backend_host="127.0.0.1",
        api_remote_enabled=True,
        api_auth_mode="bearer",
        api_bearer_token=legacy,
        api_device_tokens=f"phone={device_phone},desktop={device_desktop}",
        llm_copy_api_key=fake_llm,
        vlm_api_key=fake_vlm,
    )
    assert settings.validate_runtime_security() == "bearer"
    assert all(secret not in repr(settings) for secret in secrets)
    summary_text = json.dumps(settings.safe_summary())
    assert all(secret not in summary_text for secret in secrets)
    _seed_library(settings.library_root, settings.catalog_db)

    app = create_app(settings)
    thumb_url = "/api/v1/media/drafts/v2_draft/preview_grid.png?thumb=320"
    sticker_url = "/api/v1/media/stickers/101?kind=keyframe&thumb=320"
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        # Remote-enabled loopback is never local-open.
        for url in (thumb_url, sticker_url, "/api/v1/media/drafts/v2_draft/preview_grid.png"):
            r_noauth = client.get(url)
            assert r_noauth.status_code == 401
            assert r_noauth.headers.get("www-authenticate") == "Bearer"
            _assert_no_secret_echo(r_noauth, secrets)

        # Proxy headers from loopback do not bypass Bearer in remote mode.
        r_proxy = client.get(
            thumb_url,
            headers={
                "X-Forwarded-For": "127.0.0.1",
                "X-Forwarded-Proto": "https",
                "Forwarded": "for=127.0.0.1;proto=https",
                "Host": "localhost",
            },
        )
        assert r_proxy.status_code == 401
        _assert_no_secret_echo(r_proxy, secrets)

        # Wrong or legacy malformed tokens are rejected; token text is never echoed.
        r_wrong = client.get(thumb_url, headers={"Authorization": "Bearer wrong-device-token"})
        assert r_wrong.status_code == 401
        assert "wrong-device-token" not in r_wrong.text
        _assert_no_secret_echo(r_wrong, secrets)

        # Each distinct device grant authenticates independently; legacy token remains compatible.
        for token in (device_phone, device_desktop, legacy):
            for url in (thumb_url, sticker_url):
                r_ok = client.get(url, headers={"Authorization": f"Bearer {token}"})
                assert r_ok.status_code == 200, r_ok.text
                assert r_ok.headers["cache-control"] == "private, max-age=300"
                _assert_no_secret_echo(r_ok, secrets)

        # Error paths must not echo any configured secret.
        error_responses = [
            client.get(
                "/api/v1/media/drafts/v2_draft/post_draft.md?thumb=320",
                headers={"Authorization": f"Bearer {device_phone}"},
            ),
            client.get(
                "/api/v1/media/drafts/v2_draft/preview_grid.png?thumb=999",
                headers={"Authorization": f"Bearer {device_phone}"},
            ),
            client.get(
                "/api/v1/media/stickers/999999?kind=keyframe&thumb=320",
                headers={"Authorization": f"Bearer {device_phone}"},
            ),
            client.get(
                "/api/v1/media/drafts/v2_forbidden/preview_grid.png?thumb=320",
                headers={"Authorization": f"Bearer {device_phone}"},
            ),
        ]
        assert [resp.status_code for resp in error_responses] == [415, 422, 404, 403]
        for response in error_responses:
            _assert_no_secret_echo(response, secrets)

    # Remote mode without any grant must fail fast; local-open/disabled conflict with remote mode.
    with pytest.raises(ValueError, match="API_REMOTE_ENABLED"):
        _make_settings(tmp_path / "remote-no-token", api_remote_enabled=True).validate_runtime_security()
    with pytest.raises(ValueError, match="API_REMOTE_ENABLED"):
        _make_settings(
            tmp_path / "remote-local-open",
            api_remote_enabled=True,
            api_auth_mode="local-open",
            api_bearer_token=legacy,
        ).validate_runtime_security()

    # Device isolation configuration rules: unique names, unique tokens, no reuse of legacy grants.
    for subdir, kwargs in (
        ("dup-name", {"api_device_tokens": f"phone={device_phone},phone={device_desktop}"}),
        ("dup-token", {"api_device_tokens": f"phone={device_phone},desktop={device_phone}"}),
        (
            "reuse-legacy",
            {
                "api_bearer_token": legacy,
                "api_device_tokens": f"phone={legacy}",
            },
        ),
    ):
        bad_settings = _make_settings(tmp_path / subdir, **kwargs)
        with pytest.raises(ValueError, match="API_DEVICE_TOKENS"):
            bad_settings.validate_runtime_security()


def test_loopback_local_open_rejects_proxy_headers_for_media(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.delenv("TG_BOT_TOKEN", raising=False)
    settings = _make_settings(tmp_path, backend_host="127.0.0.1")
    _seed_library(settings.library_root, settings.catalog_db)
    thumb_url = "/api/v1/media/drafts/v2_draft/preview_grid.png?thumb=320"
    sticker_url = "/api/v1/media/stickers/101?kind=keyframe"

    app = create_app(settings)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as client:
        # Baseline direct loopback local-open still works.
        assert client.get(thumb_url).status_code == 200
        assert client.get(sticker_url).status_code == 200

        proxy_headers = (
            {"X-Forwarded-For": "127.0.0.1"},
            {"X-Forwarded-Proto": "https"},
            {"X-Forwarded-Host": "localhost"},
            {"Forwarded": "for=127.0.0.1;proto=https"},
            {"Via": "1.1 local-proxy"},
            {"X-Real-IP": "127.0.0.1"},
            {"CF-Connecting-IP": "127.0.0.1"},
        )
        for header in proxy_headers:
            for url in (thumb_url, sticker_url):
                r_proxy = client.get(url, headers=header)
                assert r_proxy.status_code == 401, (header, url)
                assert r_proxy.headers.get("www-authenticate") == "Bearer"

        # A non-loopback Host header is also not local-open.
        r_host = client.get(thumb_url, headers={"Host": "studio.example"})
        assert r_host.status_code == 401
        assert r_host.headers.get("www-authenticate") == "Bearer"

    # Direct non-loopback source address is rejected even with a loopback Host header.
    with TestClient(
        app,
        base_url="http://127.0.0.1",
        client=("192.168.1.50", 50000),
    ) as remote_source_client:
        r_remote_source = remote_source_client.get(
            thumb_url,
            headers={"Host": "127.0.0.1"},
        )
        assert r_remote_source.status_code == 401
        assert r_remote_source.headers.get("www-authenticate") == "Bearer"


def test_thumbnail_resource_and_safe_path_guards(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    token = "v2-guard-token-123"
    settings = _make_settings(tmp_path, api_auth_mode="bearer", api_bearer_token=token)
    _seed_library(settings.library_root, settings.catalog_db)
    headers = {"Authorization": f"Bearer {token}"}
    thumb_url = "/api/v1/media/drafts/v2_draft/preview_grid.png?thumb=320"

    app = create_app(settings)
    with TestClient(app) as client:
        # Corrupt image data and forbidden paths are rejected before decoding.
        r_corrupt = client.get(
            "/api/v1/media/drafts/v2_corrupt/preview_grid.png?thumb=320",
            headers=headers,
        )
        assert r_corrupt.status_code == 422
        r_forbidden_png = client.get(
            "/api/v1/media/drafts/v2_forbidden/preview_grid.png?thumb=320",
            headers=headers,
        )
        assert r_forbidden_png.status_code == 403
        r_forbidden_mp4 = client.get(
            "/api/v1/media/drafts/v2_forbidden/preview_grid.mp4?thumb=320",
            headers=headers,
        )
        assert r_forbidden_mp4.status_code == 403

        # Oversized source file.
        with monkeypatch.context() as patch:
            patch.setattr(thumbnails, "MAX_SOURCE_BYTES", 16)
            r_large_file = client.get(thumb_url, headers=headers)
        assert r_large_file.status_code == 413

        # Oversized pixel count (decompression-bomb style guard).
        with monkeypatch.context() as patch:
            patch.setattr(thumbnails, "MAX_IMAGE_PIXELS", 1000)
            r_large_pixels = client.get(thumb_url, headers=headers)
        assert r_large_pixels.status_code == 413

        # Output byte cap.
        with monkeypatch.context() as patch:
            patch.setattr(thumbnails, "MAX_OUTPUT_BYTES", 10)
            r_large_output = client.get(thumb_url, headers=headers)
        assert r_large_output.status_code == 413

        # Video decoding explicitly reports unsupported when the verified toolchain is unavailable.
        with monkeypatch.context() as patch:
            patch.setattr(
                thumbnails,
                "find_binary",
                lambda name: (_ for _ in ()).throw(FileNotFoundError(name)),
            )
            r_no_video_tool = client.get(
                "/api/v1/media/stickers/101?kind=webm&thumb=320",
                headers=headers,
            )
        assert r_no_video_tool.status_code == 415
        assert "/api" not in r_no_video_tool.text


def test_video_first_frame_thumbnails_and_legacy_range(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    try:
        find_binary("ffmpeg")
        find_binary("ffprobe")
    except (FileNotFoundError, OSError):
        pytest.skip("FFmpeg/FFprobe toolchain unavailable")

    token = "v2-video-token-123"
    settings = _make_settings(tmp_path, api_auth_mode="bearer", api_bearer_token=token)
    files = _seed_library(settings.library_root, settings.catalog_db)
    headers = {"Authorization": f"Bearer {token}"}
    _write_tiny_video(files["draft_mp4"], codec="mpeg4")
    _write_tiny_video(files["webm"], codec="libvpx-vp9")
    mp4_bytes = files["draft_mp4"].read_bytes()

    app = create_app(settings)
    with TestClient(app) as client:
        # Legacy video Range behavior remains intact without thumb.
        r_legacy = client.get(
            "/api/v1/media/drafts/v2_draft/preview_grid.mp4",
            headers={**headers, "Range": "bytes=0-15"},
        )
        assert r_legacy.status_code == 206
        assert r_legacy.content == mp4_bytes[:16]
        assert r_legacy.headers["content-type"].startswith("video/mp4")
        assert r_legacy.headers["cache-control"] == "private, max-age=60"

        # Draft MP4 first frame, bounded and never upscaled beyond source size.
        r_mp4_thumb = client.get(
            "/api/v1/media/drafts/v2_draft/preview_grid.mp4?thumb=320",
            headers=headers,
        )
        assert r_mp4_thumb.status_code == 200, r_mp4_thumb.text
        assert r_mp4_thumb.headers["cache-control"] == "private, max-age=300"
        with Image.open(io.BytesIO(r_mp4_thumb.content)) as thumb:
            assert thumb.format == "JPEG"
            assert thumb.size == (64, 48)
            red, green, blue = thumb.convert("RGB").getpixel((32, 24))
            assert red > 150 and green < 100 and blue < 100

        # Sticker WebM first frame via repository FFmpeg toolchain.
        r_webm_thumb = client.get(
            "/api/v1/media/stickers/101?kind=webm&thumb=640",
            headers=headers,
        )
        assert r_webm_thumb.status_code == 200, r_webm_thumb.text
        with Image.open(io.BytesIO(r_webm_thumb.content)) as thumb:
            assert max(thumb.size) <= 640
            assert thumb.size == (64, 48)

        # Oversized video dimensions are rejected (320 variant is not cached yet).
        with monkeypatch.context() as patch:
            patch.setattr(thumbnails, "MAX_VIDEO_PIXELS", 100)
            r_video_large = client.get(
                "/api/v1/media/stickers/101?kind=webm&thumb=320",
                headers=headers,
            )
        assert r_video_large.status_code == 413
