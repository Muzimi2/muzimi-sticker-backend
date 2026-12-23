"""Unit and mocked integration tests for the pack/ tagging, review, and Bot API sync pipeline."""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

import httpx
from PIL import Image, ImageDraw
import pytest

from convert.vp9_encoder import convert_gif_to_webm
from pack.db import connect_pack_db, export_training_jsonl
from shared.env import load_dotenv, redact_secret
from shared.keyframes import (
    TELEGRAM_THUMB_MAX_BYTES,
    TELEGRAM_THUMB_SIDE,
    create_static_pack_thumbnail,
    extract_keyframe_strip,
    select_evenly_spaced_indices,
)
from pack.schema import (
    TELEGRAM_MAX_KEYWORDS_TOTAL_CHARS,
    TELEGRAM_MAX_PACK_NAME_LEN,
    build_pack_short_name,
    build_pack_title,
    load_manifest,
    normalize_emoji_list,
    normalize_keywords,
    plan_pack_volumes,
    save_manifest,
    validate_manifest,
)
from pack.tag_stickers import run_tagging_pipeline, sync_manifest_edits
from shared.tg_client import TelegramApiError, TelegramStickerBotClient
from pack.upload_tg import sync_manifest_to_telegram
from pack.vlm import HeuristicFallbackTagger, parse_tag_response


def _make_sample_webm(tmp_path: Path, name: str = "sample.webm") -> Path:
    """Create a tiny Telegram-compliant VP9 WebM sticker for local integration tests."""
    tmp_path.mkdir(parents=True, exist_ok=True)
    gif_path = tmp_path / f"{Path(name).stem}.gif"
    frames: list[Image.Image] = []
    for i in range(6):
        img = Image.new("RGBA", (128, 128), (0, 0, 0, 0))
        draw = ImageDraw.Draw(img)
        draw.ellipse([20 + i * 4, 24, 96 + i * 4, 100], fill=(240, 120 + i * 15, 160, 255))
        frames.append(img)
    frames[0].save(gif_path, save_all=True, append_images=frames[1:], duration=80, loop=0, disposal=2)

    webm_path = tmp_path / name
    convert_gif_to_webm(gif_path, webm_path)
    return webm_path


def test_emoji_and_keyword_normalization() -> None:
    assert normalize_emoji_list(["😂", "not-emoji", "😂", "❤️ hello 🤣"]) == ["😂", "❤️", "🤣"]
    assert normalize_emoji_list("no emoji here", fallback="✨") == ["✨"]
    assert normalize_emoji_list("no emoji here", fallback=None) == []

    kws = normalize_keywords("大笑，哈哈, Laugh, laugh, 开心; " + ",".join(f"词{i:02d}" for i in range(30)))
    assert kws[:4] == ["大笑", "哈哈", "Laugh", "开心"]
    assert len(kws) <= 20
    assert sum(len(k) for k in kws) <= TELEGRAM_MAX_KEYWORDS_TOTAL_CHARS


def test_pack_short_name_and_volume_splitting() -> None:
    name = build_pack_short_name("123---Haruya__Reimu!!", "@MuzimiPackBot")
    assert name == "p_123_haruya_reimu_by_MuzimiPackBot"
    assert len(name) <= TELEGRAM_MAX_PACK_NAME_LEN

    long_name = build_pack_short_name("a" * 80, "muzimi_bot", volume_index=2)
    assert long_name.endswith("_v2_by_muzimi_bot")
    assert len(long_name) <= TELEGRAM_MAX_PACK_NAME_LEN

    assert build_pack_title("博丽灵梦 春也Haruya", volume_index=2, total_volumes=3).endswith(" Vol.2")

    with pytest.raises(ValueError):
        build_pack_short_name("valid", "123invalid")

    items = [
        {
            "order": i,
            "item_key": f"sid:{i}",
            "webm_path": f"/fake/{i}.webm",
            "emoji_list": ["😄"],
            "keywords": ["笑"],
            "excluded": (i == 10),
        }
        for i in range(1, 64)
    ]
    manifest = {"pack": {"title": "测试包", "base_slug": "test_pack", "bot_username": "muzimi_bot"}, "items": items}
    vols = plan_pack_volumes(manifest)
    assert len(vols) == 2
    assert len(vols[0]["items"]) == 50
    assert len(vols[1]["items"]) == 12
    assert vols[0]["short_name"] == "test_pack_v1_by_muzimi_bot"
    assert vols[1]["short_name"] == "test_pack_v2_by_muzimi_bot"
    assert vols[0]["title"] == "测试包 Vol.1"

    ok, errs = validate_manifest(manifest, check_files=False)
    assert ok, errs


def test_parse_vlm_response_and_env_redaction(tmp_path: Path) -> None:
    fenced = '```json\n{"emoji_list": ["😭", "invalid", "🥺"], "keywords": ["委屈", "哭", "cry"], "caption": "角色委屈哭泣"}\n```'
    res = parse_tag_response(fenced, provider="gemini", model="gemini-2.5-flash")
    assert res.emoji_list == ["😭", "🥺"]
    assert res.keywords == ["委屈", "哭", "cry"]
    assert res.caption == "角色委屈哭泣"

    env_file = tmp_path / ".env"
    env_file.write_text('TEST_PACK_SECRET="super-secret-123"\n', encoding="utf-8")
    assert load_dotenv(env_file, override=True) is True
    assert redact_secret("Error calling https://api/super-secret-123/x", "super-secret-123") == (
        "Error calling https://api/***REDACTED***/x"
    )


def test_bot_api_channel_publishing_and_token_redaction(tmp_path: Path) -> None:
    token = "123456:SECRET_TOKEN_VALUE"
    called: list[str] = []

    def _handler(request: httpx.Request) -> httpx.Response:
        method = request.url.path.rsplit("/", 1)[-1]
        called.append(method)
        if method == "getChat":
            return httpx.Response(200, json={"ok": True, "result": {"id": -1001, "username": "muzimi2"}})
        if method == "sendMessage":
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 101}})
        if method == "sendPhoto":
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 102}})
        if method == "sendMediaGroup":
            return httpx.Response(200, json={"ok": True, "result": [{"message_id": 103}, {"message_id": 104}]})
        if method == "getMe":
            return httpx.Response(500, json={"ok": False, "error_code": 500, "description": f"boom {token}"})
        return httpx.Response(200, json={"ok": True, "result": True})

    http_client = httpx.Client(transport=httpx.MockTransport(_handler))
    bot = TelegramStickerBotClient(token, max_retries=1, http_client=http_client)

    assert bot.get_chat("@muzimi2")["username"] == "muzimi2"
    assert bot.send_message("@muzimi2", "<b>hello</b>")["message_id"] == 101

    p1 = tmp_path / "g1.png"
    p2 = tmp_path / "g2.png"
    Image.new("RGB", (64, 64), (255, 255, 255)).save(p1)
    Image.new("RGB", (64, 64), (200, 220, 255)).save(p2)
    assert bot.send_photo("@muzimi2", p1, caption="cap")["message_id"] == 102
    album = bot.send_media_group("@muzimi2", [p1, p2], caption="album")
    assert [m["message_id"] for m in album] == [103, 104]
    assert called == ["getChat", "sendMessage", "sendPhoto", "sendMediaGroup"]

    with pytest.raises(TelegramApiError) as exc_info:
        bot.get_me()
    assert token not in str(exc_info.value)
    assert "***REDACTED***" in str(exc_info.value)


def test_end_to_end_tag_review_dataset_and_mocked_tg_sync(tmp_path: Path) -> None:
    assert select_evenly_spaced_indices(10, 4) == [0, 3, 6, 9]
    assert select_evenly_spaced_indices(2, 4) == [0, 1]

    webm1 = _make_sample_webm(tmp_path / "webm", "00001_happy.webm")
    webm2 = _make_sample_webm(tmp_path / "webm", "00002_cry.webm")
    pack_dir = tmp_path / "pack"
    db_path = tmp_path / "catalog.sqlite"

    # Keyframe strip & 100x100 static WebP thumbnail
    strip_path = extract_keyframe_strip(webm1, pack_dir / "keyframes" / "test_strip.jpg", num_frames=4, tile_size=128)
    assert strip_path.is_file()
    with Image.open(strip_path) as img:
        assert img.width > img.height

    thumb_path = create_static_pack_thumbnail(webm1, pack_dir / "cover_test.webp")
    assert thumb_path.is_file()
    assert thumb_path.stat().st_size <= TELEGRAM_THUMB_MAX_BYTES
    with Image.open(thumb_path) as timg:
        assert timg.size == (TELEGRAM_THUMB_SIDE, TELEGRAM_THUMB_SIDE)

    # Run tagging pipeline with offline heuristic tagger
    targets = [
        {
            "sticker_id": 1,
            "character_name": "博丽灵梦",
            "artist_name": "春也Haruya",
            "version": "1.0版",
            "action_desc": "开心大笑",
            "emotion": "开心",
            "scene_tags": "[]",
            "webm_path": str(webm1),
            "webm_size": webm1.stat().st_size,
            "duration_s": 0.48,
        },
        {
            "sticker_id": 2,
            "character_name": "博丽灵梦",
            "artist_name": "春也Haruya",
            "version": "1.0版",
            "action_desc": "委屈哭泣",
            "emotion": "哭",
            "scene_tags": "[]",
            "webm_path": str(webm2),
            "webm_size": webm2.stat().st_size,
            "duration_s": 0.48,
        },
    ]
    manifest_path, stats = run_tagging_pipeline(
        targets,
        pack_dir=pack_dir,
        tagger=HeuristicFallbackTagger(),
        db_path=db_path,
        title="灵梦测试包",
        base_slug="reimu_test",
        bot_username="muzimi_test_bot",
        workers=2,
    )
    assert stats["tagged"] == 2 and stats["failed"] == 0
    assert manifest_path.is_file()

    # Simulate human review edit & training JSONL export
    manifest = load_manifest(manifest_path)
    manifest["items"][0]["emoji_list"] = ["🤣", "😄"]
    manifest["items"][0]["keywords"] = ["爆笑", "灵梦", "laugh"]
    manifest["items"][0]["reviewed"] = True
    manifest["items"][1]["reviewed"] = True
    edit_res = sync_manifest_edits(manifest_path, manifest, db_path=db_path)
    assert edit_res["ok"] is True and edit_res["reviewed_count"] == 2

    jsonl_path = tmp_path / "train.jsonl"
    conn = connect_pack_db(db_path)
    try:
        exported = export_training_jsonl(conn, jsonl_path, only_reviewed=True)
    finally:
        conn.close()
    assert exported == 2
    rows = [json.loads(line) for line in jsonl_path.read_text(encoding="utf-8").splitlines()]
    assert rows[0]["emoji_list"] == ["🤣", "😄"]
    assert rows[0]["ai_emoji_list"] == ["😄"]  # Preserved original AI prediction for diff/training!

    # Mocked Telegram Bot API server state
    remote_sets: dict[str, list[dict[str, Any]]] = {}
    called_methods: list[str] = []
    next_uid = 100

    def _tg_mock(request: httpx.Request) -> httpx.Response:
        nonlocal next_uid
        method = request.url.path.rsplit("/", 1)[-1]
        called_methods.append(method)

        if method == "getMe":
            return httpx.Response(200, json={"ok": True, "result": {"id": 999, "is_bot": True, "username": "muzimi_test_bot"}})

        body_text = request.content.decode("utf-8", errors="ignore")
        if method == "getStickerSet":
            # Parse form data `name=...`
            name = ""
            for pair in body_text.split("&"):
                if pair.startswith("name="):
                    name = pair.split("=", 1)[1]
            if name not in remote_sets:
                return httpx.Response(400, json={"ok": False, "error_code": 400, "description": "Bad Request: STICKERSET_INVALID"})
            return httpx.Response(200, json={"ok": True, "result": {"name": name, "stickers": remote_sets[name]}})

        if method == "createNewStickerSet":
            next_uid += 1
            remote_sets["reimu_test_by_muzimi_test_bot"] = [
                {"file_id": f"fid_{next_uid}", "file_unique_id": f"uid_{next_uid}"}
            ]
            return httpx.Response(200, json={"ok": True, "result": True})

        if method == "addStickerToSet":
            next_uid += 1
            remote_sets["reimu_test_by_muzimi_test_bot"].append(
                {"file_id": f"fid_{next_uid}", "file_unique_id": f"uid_{next_uid}"}
            )
            return httpx.Response(200, json={"ok": True, "result": True})

        if method in ("setStickerEmojiList", "setStickerKeywords", "setStickerSetThumbnail", "deleteStickerFromSet"):
            return httpx.Response(200, json={"ok": True, "result": True})

        return httpx.Response(404, json={"ok": False, "error_code": 404, "description": f"Unexpected {method}"})

    bot = TelegramStickerBotClient("999:FAKE_TOKEN", http_client=httpx.Client(transport=httpx.MockTransport(_tg_mock)))

    # 1. Dry-run makes zero write API calls
    dry_res = sync_manifest_to_telegram(
        manifest_path,
        client=bot,
        owner_user_id=12345678,
        db_path=db_path,
        execute=False,
        require_reviewed=True,
    )
    assert dry_res["ok"] is True and dry_res["mode"] == "dry_run"
    assert "createNewStickerSet" not in called_methods

    # 2. First execute creates pack + adds 2nd sticker + uploads static thumbnail when opted in
    exec_res = sync_manifest_to_telegram(
        manifest_path,
        client=bot,
        owner_user_id=12345678,
        db_path=db_path,
        execute=True,
        upload_thumbnail=True,
        require_reviewed=True,
    )
    assert exec_res["ok"] is True
    assert exec_res["volumes"][0]["uploaded"] == 2
    assert exec_res["volumes"][0]["pack_url"] == "https://t.me/addstickers/reimu_test_by_muzimi_test_bot"
    assert "createNewStickerSet" in called_methods
    assert "addStickerToSet" in called_methods
    assert "setStickerSetThumbnail" in called_methods

    # 3. Second execute resumes idempotently without re-uploading
    called_methods.clear()
    resume_res = sync_manifest_to_telegram(
        manifest_path,
        client=bot,
        owner_user_id=12345678,
        db_path=db_path,
        execute=True,
        upload_thumbnail=False,
    )
    assert resume_res["ok"] is True
    assert resume_res["volumes"][0]["uploaded"] == 0
    assert resume_res["volumes"][0]["skipped"] == 2
    assert "createNewStickerSet" not in called_methods
    assert "addStickerToSet" not in called_methods

    # 4. Sync mode pushes updated Emoji/keywords & deletes excluded sticker
    m2 = load_manifest(manifest_path)
    m2["items"][0]["emoji_list"] = ["😂"]
    m2["items"][0]["keywords"] = ["大笑"]
    m2["items"][1]["excluded"] = True
    save_manifest(m2, manifest_path)

    called_methods.clear()
    sync_res = sync_manifest_to_telegram(
        manifest_path,
        client=bot,
        owner_user_id=12345678,
        db_path=db_path,
        execute=True,
        sync_updates=True,
        upload_thumbnail=False,
    )
    assert sync_res["ok"] is True
    assert sync_res["volumes"][0]["updated"] == 1
    assert sync_res["volumes"][0]["deleted"] == 1
    assert "setStickerEmojiList" in called_methods
    assert "setStickerKeywords" in called_methods
    assert "deleteStickerFromSet" in called_methods
