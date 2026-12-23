"""Unit and mocked integration tests for Stage 4 (`draft/`): preview grids, post copy & Bot publishing."""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

import httpx
from PIL import Image, ImageDraw

from convert.vp9_encoder import convert_gif_to_webm
from draft.db import connect_draft_db, get_channel_post
from draft.post_copy import (
    build_channel_post_copy,
    extract_telegram_html_from_draft,
    render_post_draft_markdown,
    update_telegram_html_in_draft,
)
from draft.preview_grid import (
    pick_version_balanced_webms,
    render_animated_preview_grid,
    render_preview_grid,
)
from draft.publish import build_channel_drafts, publish_channel_draft
from pack.batch_pack import plan_batch_packs
from pack.db import connect_pack_db, upsert_sticker_tag
from shared.tg_client import TelegramBotClient


def _make_webm(path: Path, *, size: tuple[int, int] = (160, 120)) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    gif_path = path.with_suffix(".gif")
    frames: list[Image.Image] = []
    w, h = size
    for i in range(4):
        img = Image.new("RGBA", (w, h), (0, 0, 0, 0))
        draw = ImageDraw.Draw(img)
        draw.rounded_rectangle([12 + i * 2, 12, w - 12, h - 12], radius=16, fill=(230, 110 + i * 20, 150, 255))
        frames.append(img)
    frames[0].save(gif_path, save_all=True, append_images=frames[1:], duration=80, loop=0, disposal=2)
    convert_gif_to_webm(gif_path, path)
    gif_path.unlink(missing_ok=True)
    return path


def _seed_pack_db(lib: Path) -> Path:
    db_path = lib / "catalog.sqlite"
    conn = connect_pack_db(db_path)
    base = lib / "东方Project" / "东方红魔乡" / "芙兰朵露·斯卡蕾特" / "春也Haruya"
    specs = [
        (101, "A版", "00101_hi.webm", ["👋"], ["你好"]),
        (102, "A版", "00102_smile.webm", ["😊"], ["开心"]),
        (103, "B版", "00103_love.webm", ["🥰"], ["喜欢"]),
        (104, "圣诞主题", "00104_xmas.webm", ["🎄"], ["圣诞"]),
    ]
    for sid, ver, fname, ems, kws in specs:
        wp = _make_webm(base / ver / "webm" / fname, size=(160, 120))
        conn.execute(
            """
            INSERT INTO stickers (
                sticker_id, source_site, work_major, work, work_minor,
                character_name, artist_name, version, commissioner_name,
                action_desc, gif_url, is_duplicate, status
            ) VALUES (?, 'test', '游戏', '东方Project', '东方红魔乡', '芙兰朵露·斯卡蕾特', '春也Haruya', ?, '', '动作', 'https://example.invalid/a.gif', 0, 'organized')
            """,
            (sid, ver),
        )
        conn.execute(
            """
            INSERT INTO conversions (
                sticker_id, input_path, output_path, status, upscale_model,
                has_alpha, pix_fmt, width, height, duration_s, fps, n_frames, file_size
            ) VALUES (?, ?, ?, 'done', 'cugan_4x_d3', 1, 'yuva420p', 512, 384, 0.32, 12, 4, ?)
            """,
            (sid, str(wp), str(wp), wp.stat().st_size),
        )
        upsert_sticker_tag(
            conn,
            item_key=f"sid:{sid}",
            sticker_id=sid,
            webm_path=wp,
            emoji_list=ems,
            keywords=kws,
            tagger_provider="haruya_template_human",
            tagger_model="template_anchor_v1",
        )
    conn.commit()
    conn.close()
    plan_batch_packs(db_path=db_path, bot_username="muzimiautobot")
    return db_path


def test_post_copy_and_preview_grid(tmp_path: Path) -> None:
    copy_data = build_channel_post_copy(
        character_name="芙兰朵露·斯卡蕾特",
        artist_name="春也Haruya",
        pack_entries=[
            {
                "title": "芙兰朵露 A+B版+圣诞 @muzimi2",
                "pack_url": "https://t.me/addstickers/flandre_a_b_xmas_by_muzimiautobot",
                "sticker_count": 44,
                "version": "A+B版+圣诞",
                "version_breakdown": [("A版", 20), ("B版", 20), ("圣诞主题", 4)],
                "variant": "",
            }
        ],
    )
    assert "#东方Project" in copy_data["hashtags"]
    assert "#芙兰朵露" in copy_data["hashtags"]
    assert "包含版本：A版（20张） + B版（20张） + 圣诞主题（4张）" in copy_data["telegram_html"]
    assert "Author: 春也Haruya" in copy_data["telegram_html"]
    assert "t.me/addstickers/flandre_a_b_xmas_by_muzimiautobot" in copy_data["telegram_html"]

    md = render_post_draft_markdown(copy_data, preview_grid_relpaths=["preview_grid.png"])
    assert "芙兰朵露 A+B版+圣诞 @muzimi2" in md
    assert extract_telegram_html_from_draft(md) == copy_data["telegram_html"]

    updated_md = update_telegram_html_in_draft(md, "<b>自定义文案</b> @muzimi2")
    assert extract_telegram_html_from_draft(updated_md) == "<b>自定义文案</b> @muzimi2"

    # Non-square WebM stickers produce valid distortion-free static PNG & animated MP4 grids
    webms = [_make_webm(tmp_path / f"w_{i}.webm", size=(160, 100)) for i in range(4)]
    grid_out = render_preview_grid(webms, tmp_path / "grid.png", channel_handle="@muzimi2", artist_name="春也Haruya")
    assert grid_out.is_file()
    with Image.open(grid_out) as img:
        assert img.width > 500 and img.height > 500

    anim_out = render_animated_preview_grid(
        webms, tmp_path / "grid.mp4", channel_handle="@muzimi2", artist_name="春也Haruya", fps=10, duration_s=0.6
    )
    assert anim_out.is_file() and anim_out.stat().st_size > 1000

    # Stratified per-version sampling caps preview at 20 while showcasing every version
    pair_items = [("A版", Path(f"a_{i}.webm")) for i in range(20)] + [("B版", Path(f"b_{i}.webm")) for i in range(20)]
    picked_pair = pick_version_balanced_webms(pair_items, max_tiles=20, check_exists=False)
    assert len(picked_pair) == 20
    assert sum(1 for p in picked_pair if p.name.startswith("a_")) == 10
    assert sum(1 for p in picked_pair if p.name.startswith("b_")) == 10

    mixed_items = (
        [("DLC02", Path(f"d_{i}.webm")) for i in range(20)]
        + [("圣诞主题", Path(f"x_{i}.webm")) for i in range(4)]
        + [("快餐主题", Path(f"f_{i}.webm")) for i in range(9)]
    )
    picked_mixed = pick_version_balanced_webms(mixed_items, max_tiles=20, check_exists=False)
    assert len(picked_mixed) == 20
    assert any(p.name.startswith("d_") for p in picked_mixed)
    assert any(p.name.startswith("x_") for p in picked_mixed)
    assert any(p.name.startswith("f_") for p in picked_mixed)


def test_build_dry_run_and_execute_publish(tmp_path: Path) -> None:
    lib = tmp_path / "library"
    db_path = _seed_pack_db(lib)

    # 1. Build Stage 4 drafts (default: per-pack, full stickers, both static PNG & animated MP4)
    build_res = build_channel_drafts(
        library_root=lib,
        db_path=db_path,
        bot_username="muzimiautobot",
        animated_fps=10,
        animated_duration_s=0.6,
    )
    assert build_res["stats"]["drafts"] == 1
    assert build_res["stats"]["stickers"] == 4
    draft_info = build_res["drafts"][0]
    draft_key = draft_info["draft_key"]
    assert Path(draft_info["post_draft_path"]).is_file()
    assert Path(draft_info["preview_grid_paths"][0]).is_file()
    assert Path(draft_info["animated_grid_path"]).is_file()

    # 2. Dry-run publish makes zero Bot API calls
    called: list[str] = []

    def _tg_mock(request: httpx.Request) -> httpx.Response:
        method = request.url.path.rsplit("/", 1)[-1]
        called.append(method)
        if method == "sendPhoto":
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 777}})
        if method == "sendAnimation":
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 778}})
        if method == "sendMessage":
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 779}})
        return httpx.Response(200, json={"ok": True, "result": True})

    bot = TelegramBotClient("999:FAKE_TOKEN_SECRET", http_client=httpx.Client(transport=httpx.MockTransport(_tg_mock)))

    dry = publish_channel_draft(draft_key, db_path=db_path, client=bot, media_type="both", execute=False)
    assert dry["ok"] is True and dry["mode"] == "dry_run" and dry["has_animated"] is True
    assert called == []

    # 3. Execute live publish via mocked Bot API
    pub = publish_channel_draft(
        draft_key,
        db_path=db_path,
        client=bot,
        channel_id="@muzimi2",
        media_type="both",
        execute=True,
    )
    assert pub["ok"] is True
    assert pub["message_ids"] == [777, 778]
    assert pub["post_urls"] == ["https://t.me/muzimi2/777", "https://t.me/muzimi2/778"]
    assert called == ["sendPhoto", "sendAnimation"]

    # 4. Verify SQLite ledger archived published status & prevents duplicate publish without force=True
    conn = connect_draft_db(db_path)
    try:
        row = get_channel_post(conn, draft_key)
        assert row is not None
        assert row["status"] == "published"
        assert row["tg_message_ids"] == [777, 778]
    finally:
        conn.close()

    dup = publish_channel_draft(draft_key, db_path=db_path, client=bot, execute=True, force=False)
    assert dup["ok"] is False
