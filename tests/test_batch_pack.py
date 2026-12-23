"""Unit and mocked integration tests for Stage 3 ADR-0006 naming, batch planning, sync & overview."""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

import httpx
from PIL import Image, ImageDraw

from convert.vp9_encoder import convert_gif_to_webm
from pack.batch_pack import (
    collect_overview_records,
    discover_pack_manifests,
    plan_batch_packs,
    restore_haruya_ground_truth,
    sync_batch_packs,
    write_packs_csv,
)
from pack.db import connect_pack_db, upsert_sticker_tag
from pack.naming import (
    build_channel_pack_slug,
    build_channel_pack_title,
    enrich_keywords_with_character,
    format_versions_display_and_slug,
    pack_version_bundles,
    resolve_group_variants,
    sort_pack_items_by_emotion,
)
from pack.schema import TELEGRAM_MAX_KEYWORDS_TOTAL_CHARS, build_pack_title, load_manifest
from shared.tg_client import TelegramStickerBotClient


def _make_webm(path: Path) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    gif_path = path.with_suffix(".gif")
    frames: list[Image.Image] = []
    for i in range(4):
        img = Image.new("RGBA", (128, 128), (0, 0, 0, 0))
        draw = ImageDraw.Draw(img)
        draw.ellipse([24 + i * 3, 24, 96 + i * 3, 96], fill=(220, 100 + i * 20, 150, 255))
        frames.append(img)
    frames[0].save(gif_path, save_all=True, append_images=frames[1:], duration=80, loop=0, disposal=2)
    convert_gif_to_webm(gif_path, path)
    gif_path.unlink(missing_ok=True)
    return path


def _seed_sticker_and_conversion(
    conn,
    *,
    sticker_id: int,
    character_name: str,
    artist_name: str,
    version: str,
    commissioner_name: str,
    webm_path: Path,
    emoji_list: list[str] | None = None,
    keywords: list[str] | None = None,
    provider: str = "haruya_template_human",
) -> None:
    conn.execute(
        """
        INSERT INTO stickers (
            sticker_id, source_site, work_major, work, work_minor,
            character_name, artist_name, version, commissioner_name,
            action_desc, gif_url, is_duplicate, status
        ) VALUES (?, 'test', '游戏', '东方Project', '东方红魔乡(th06)', ?, ?, ?, ?, '动作', 'https://example.invalid/a.gif', 0, 'organized')
        """,
        (sticker_id, character_name, artist_name, version, commissioner_name),
    )
    conn.execute(
        """
        INSERT INTO conversions (
            sticker_id, input_path, output_path, status, upscale_model,
            has_alpha, pix_fmt, width, height, duration_s, fps, n_frames, file_size
        ) VALUES (?, ?, ?, 'done', 'cugan_4x_d3', 1, 'yuva420p', 512, 512, 0.32, 12, 4, ?)
        """,
        (sticker_id, str(webm_path), str(webm_path), webm_path.stat().st_size),
    )
    if emoji_list:
        upsert_sticker_tag(
            conn,
            item_key=f"sid:{sticker_id}",
            sticker_id=sticker_id,
            webm_path=webm_path,
            emoji_list=emoji_list,
            keywords=keywords or [],
            tagger_provider=provider,
            tagger_model="template_anchor_v1",
            reviewed=False,
        )


def test_title_slug_variant_keywords_and_emotion_sorting() -> None:
    # Channel title format + volume insertion before @muzimi2
    assert build_channel_pack_title("芙兰朵露·斯卡蕾特", version="A版") == "芙兰朵露 A版 @muzimi2"
    assert build_channel_pack_title("魂魄妖梦", variant="黑妖梦", version="A版") == "魂魄妖梦·黑妖梦 A版 @muzimi2"
    base_title = build_channel_pack_title("芙兰朵露·斯卡蕾特")
    assert base_title == "芙兰朵露 @muzimi2"
    assert build_pack_title(base_title, volume_index=2, total_volumes=5) == "芙兰朵露 Vol.2 @muzimi2"

    # Slug format: {char_en}[_{variant}][_{version}] (artist only on collision)
    assert build_channel_pack_slug("芙兰朵露·斯卡蕾特", version="A版") == "flandre_a"
    assert build_channel_pack_slug("魂魄妖梦", variant_slug="black", version="A版") == "youmu_black_a"
    assert build_channel_pack_slug("古明地恋", artist_name="EmoteLab", include_artist=True) == "koishi_emotelab"

    # Variant resolution: explicit tags split, 1-sticker commissioner noise stays merged, multi-major sets split
    youmu_rows = [
        {"commissioner_name": "借过（原设）"},
        {"commissioner_name": "魂魄静树（黑妖梦）"},
        {"commissioner_name": "妖梦的舔狗（月战）"},
    ]
    vmap = resolve_group_variants(youmu_rows)
    assert vmap[0].label == ""
    assert vmap[1].label == "黑妖梦" and vmap[1].slug == "black"
    assert vmap[2].label == "月战" and vmap[2].slug == "lunar"

    cirno_noise = [{"commissioner_name": "铃兰"} for _ in range(19)] + [{"commissioner_name": "琪露诺众筹（新春）"}]
    cmap = resolve_group_variants(cirno_noise)
    assert all(v.label == "" for v in cmap.values())

    koishi_b = (
        [{"commissioner_name": "Reisen.Yuu.Inaba"} for _ in range(20)]
        + [{"commissioner_name": "古明地 恋（原设）"} for _ in range(15)]
        + [{"commissioner_name": "零教授（《东方恋迷踪》）"} for _ in range(12)]
    )
    kmap = resolve_group_variants(koishi_b)
    assert kmap[0].label == ""
    assert kmap[20].label == "原设" and kmap[20].slug == "orig"
    assert kmap[35].label == "恋迷踪" and kmap[35].slug == "meizong"

    # Keywords enrichment respects 64-char limit while guaranteeing character short name
    enriched = enrich_keywords_with_character(["开心", "大笑", "happy"], "芙兰朵露·斯卡蕾特")
    assert "芙兰朵露" in enriched
    assert sum(len(k) for k in enriched) <= TELEGRAM_MAX_KEYWORDS_TOTAL_CHARS

    # Emotion-group sorting pins friendly greeting/smile first for animated cover
    unsorted = [
        {"item_key": "sid:1", "sticker_id": 1, "emoji_list": ["😭"]},
        {"item_key": "sid:2", "sticker_id": 2, "emoji_list": ["🍔"]},
        {"item_key": "sid:3", "sticker_id": 3, "emoji_list": ["👋"]},
        {"item_key": "sid:4", "sticker_id": 4, "emoji_list": ["😊"]},
    ]
    sorted_items = sort_pack_items_by_emotion(unsorted)
    assert [it["item_key"] for it in sorted_items] == ["sid:3", "sid:4", "sid:1", "sid:2"]
    assert [it["order"] for it in sorted_items] == [1, 2, 3, 4]


def test_batch_plan_restore_gt_sync_and_overview(tmp_path: Path) -> None:
    lib = tmp_path / "library"
    db_path = lib / "catalog.sqlite"
    conn = connect_pack_db(db_path)

    # Seed Youmu A版 (2 forms: default + 黑妖梦) + two versionless artists colliding on Koishi
    w1 = _make_webm(lib / "东方Project" / "东方妖妖梦" / "魂魄妖梦" / "春也Haruya" / "A版" / "webm" / "00001_cry.webm")
    w2 = _make_webm(lib / "东方Project" / "东方妖妖梦" / "魂魄妖梦" / "春也Haruya" / "A版" / "webm" / "00002_hi.webm")
    w3 = _make_webm(lib / "东方Project" / "东方妖妖梦" / "魂魄妖梦" / "春也Haruya" / "A版" / "webm" / "00003_black.webm")
    w4 = _make_webm(lib / "东方Project" / "东方地灵殿" / "古明地恋" / "EmoteLab" / "webm" / "00004_k1.webm")
    w5 = _make_webm(lib / "东方Project" / "东方地灵殿" / "古明地恋" / "可以叫我云大人" / "webm" / "00005_k2.webm")

    _seed_sticker_and_conversion(
        conn, sticker_id=1, character_name="魂魄妖梦", artist_name="春也Haruya", version="A版",
        commissioner_name="借过（原设）", webm_path=w1, emoji_list=["😭"], keywords=["大哭"], provider="local",
    )
    _seed_sticker_and_conversion(
        conn, sticker_id=2, character_name="魂魄妖梦", artist_name="春也Haruya", version="A版",
        commissioner_name="借过（原设）", webm_path=w2, emoji_list=["👋"], keywords=["挥手"],
    )
    _seed_sticker_and_conversion(
        conn, sticker_id=3, character_name="魂魄妖梦", artist_name="春也Haruya", version="A版",
        commissioner_name="魂魄静树（黑妖梦）", webm_path=w3, emoji_list=["😎"], keywords=["墨镜"],
    )
    _seed_sticker_and_conversion(
        conn, sticker_id=4, character_name="古明地恋", artist_name="EmoteLab", version="",
        commissioner_name="", webm_path=w4, emoji_list=["❤️"], keywords=["爱心"],
    )
    _seed_sticker_and_conversion(
        conn, sticker_id=5, character_name="古明地恋", artist_name="可以叫我云大人", version="",
        commissioner_name="", webm_path=w5, emoji_list=["😄"], keywords=["开心"],
    )
    conn.commit()
    conn.close()

    # 1. Ground-truth restore should overwrite sid:1 (provider='local', reviewed=0) back to human GT
    gt_jsonl = tmp_path / "haruya_clean_labels.jsonl"
    gt_jsonl.write_text(
        json.dumps({"sticker_id": 1, "webm_path": str(w1), "emoji_list": ["🥺"], "keywords": ["委屈"], "reviewed": False}, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    gt_stats = restore_haruya_ground_truth(db_path=db_path, labels_jsonl_path=gt_jsonl)
    assert gt_stats["updated"] == 1

    # 2. Batch plan creates sibling manifests (including variant subfolder & collision-free slugs)
    plan_res = plan_batch_packs(db_path=db_path, bot_username="muzimiautobot")
    assert plan_res["stats"]["packs"] == 4
    by_title = {p["title"]: p for p in plan_res["packs"]}
    assert "魂魄妖梦 A版 @muzimi2" in by_title
    assert "魂魄妖梦·黑妖梦 A版 @muzimi2" in by_title

    youmu_default_m = load_manifest(Path(by_title["魂魄妖梦 A版 @muzimi2"]["manifest_path"]))
    # sid:2 (👋) pinned ahead of sid:1 (🥺); sid:1 restored to 🥺 + enriched with 妖梦
    assert [it["sticker_id"] for it in youmu_default_m["items"]] == [2, 1]
    assert youmu_default_m["items"][1]["emoji_list"] == ["🥺"]
    assert "妖梦" in youmu_default_m["items"][1]["keywords"]
    # Lightweight manifest: no redundant preview.html created by default
    assert not (Path(by_title["魂魄妖梦 A版 @muzimi2"]["manifest_path"]).parent / "preview.html").exists()
    # Multi-variant path sits cleanly in .../pack/黑妖梦/manifest.json
    assert Path(by_title["魂魄妖梦·黑妖梦 A版 @muzimi2"]["manifest_path"]).parent.name == "黑妖梦"

    # Versionless Koishi collision automatically resolved with artist slugs
    koishi_slugs = {p["base_slug"] for p in plan_res["packs"] if p["character_name"] == "古明地恋"}
    assert koishi_slugs == {"koishi_emotelab", "koishi_yundaren"}

    # 3. Discover manifests & batch sync (default animated cover => zero setStickerSetThumbnail calls!)
    manifests = discover_pack_manifests(lib)
    assert len(manifests) == 4

    remote_sets: dict[str, list[dict[str, Any]]] = {}
    called_methods: list[str] = []
    uid_seq = 0

    def _tg_mock(request: httpx.Request) -> httpx.Response:
        nonlocal uid_seq
        method = request.url.path.rsplit("/", 1)[-1]
        called_methods.append(method)
        if method == "getMe":
            return httpx.Response(200, json={"ok": True, "result": {"id": 1, "is_bot": True, "username": "muzimiautobot"}})
        body = request.content.decode("utf-8", errors="ignore")
        if method == "getStickerSet":
            name = ""
            for pair in body.split("&"):
                if pair.startswith("name="):
                    name = pair.split("=", 1)[1]
            if name not in remote_sets:
                return httpx.Response(400, json={"ok": False, "error_code": 400, "description": "STICKERSET_INVALID"})
            return httpx.Response(200, json={"ok": True, "result": {"name": name, "stickers": remote_sets[name]}})
        if method == "createNewStickerSet":
            # Extract `name` field from multipart body
            marker = 'name="name"\r\n\r\n'
            start = body.index(marker) + len(marker)
            pack_name = body[start : body.index("\r\n", start)]
            uid_seq += 1
            remote_sets[pack_name] = [{"file_id": f"fid_{uid_seq}", "file_unique_id": f"uid_{uid_seq}"}]
            return httpx.Response(200, json={"ok": True, "result": True})
        if method == "addStickerToSet":
            marker = 'name="name"\r\n\r\n'
            start = body.index(marker) + len(marker)
            pack_name = body[start : body.index("\r\n", start)]
            uid_seq += 1
            remote_sets[pack_name].append({"file_id": f"fid_{uid_seq}", "file_unique_id": f"uid_{uid_seq}"})
            return httpx.Response(200, json={"ok": True, "result": True})
        return httpx.Response(404, json={"ok": False, "error_code": 404, "description": f"Unexpected {method}"})

    bot = TelegramStickerBotClient("999:FAKE", http_client=httpx.Client(transport=httpx.MockTransport(_tg_mock)))

    # Dry-run first
    dry = sync_batch_packs(manifests, client=bot, owner_user_id=42, db_path=db_path, execute=False)
    assert dry["ok"] is True and dry["mode"] == "dry_run"
    assert "createNewStickerSet" not in called_methods

    # Execute batch upload
    exe = sync_batch_packs(manifests, client=bot, owner_user_id=42, db_path=db_path, execute=True)
    assert exe["ok"] is True
    assert "setStickerSetThumbnail" not in called_methods  # Animated 1st sticker cover by default!
    assert len(remote_sets) == 4

    # 4. Generate CSV index from overview records
    ov_records = collect_overview_records(library_root=lib, db_path=db_path, bot_username="muzimiautobot")
    assert len(ov_records) == 4
    assert all(r["status"] == "synced" for r in ov_records)
    csv_file = write_packs_csv(ov_records, lib / "tg_packs_index.csv")
    assert csv_file.is_file() and "youmu_black_a_by_muzimiautobot" in csv_file.read_text(encoding="utf-8-sig")


def test_pairwise_core_versions_and_atomic_theme_bundling(tmp_path: Path) -> None:
    # 1. Pure unit test on pack_version_bundles:
    # Kaguya-like: A(20)+B(20)=40, C(20)+DLC01(20)=40, DLC02(20)+DLC03(20)=40,
    # then 圣诞(4) fits into tail (44<=50), 快餐(9) does NOT split (44+9=53>50 -> new pack),
    # 地雷系(12)+幼儿园(12)+游戏社区(12)+定制(1) all pack into pack 4 (46<=50).
    def _rows(ver: str, n: int) -> list[dict[str, Any]]:
        return [{"version": ver, "id": f"{ver}_{i}"} for i in range(n)]

    kaguya_bundles = pack_version_bundles(
        {
            "A版": _rows("A版", 20),
            "B版": _rows("B版", 20),
            "C版": _rows("C版", 20),
            "升级DLC01": _rows("升级DLC01", 20),
            "DLC02": _rows("DLC02", 20),
            "DLC03": _rows("DLC03", 20),
            "圣诞主题": _rows("圣诞主题", 4),
            "快餐主题": _rows("快餐主题", 9),
            "地雷系主题": _rows("地雷系主题", 12),
            "幼儿园主题": _rows("幼儿园主题", 12),
            "游戏社区主题": _rows("游戏社区主题", 12),
            "其他或单张定制": _rows("其他或单张定制", 1),
        }
    )
    assert len(kaguya_bundles) == 4
    assert [b["versions"] for b in kaguya_bundles] == [
        ["A版", "B版"],
        ["C版", "升级DLC01"],
        ["DLC02", "DLC03", "圣诞主题"],
        ["快餐主题", "地雷系主题", "幼儿园主题", "游戏社区主题", "其他或单张定制"],
    ]
    assert [len(b["rows"]) for b in kaguya_bundles] == [40, 40, 44, 46]
    # Verify no core pack has >2 core versions and every pack is <=50
    assert all(len(b["core_versions"]) <= 2 for b in kaguya_bundles)
    assert all(len(b["rows"]) <= 50 for b in kaguya_bundles)

    # 2. Flandre-like: A(40) cannot pair with B(20) (40+20=60>50), so A stays 1 version,
    # B(20)+DLC01(20)=40, DLC02(20)+圣诞(4)+快餐(9)=33.
    flandre_bundles = pack_version_bundles(
        {
            "A版": _rows("A版", 40),
            "B版": _rows("B版", 20),
            "升级DLC01": _rows("升级DLC01", 20),
            "DLC02": _rows("DLC02", 20),
            "圣诞主题": _rows("圣诞主题", 4),
            "快餐主题": _rows("快餐主题", 9),
        }
    )
    assert [b["versions"] for b in flandre_bundles] == [
        ["A版"],
        ["B版", "升级DLC01"],
        ["DLC02", "圣诞主题", "快餐主题"],
    ]
    assert [len(b["rows"]) for b in flandre_bundles] == [40, 40, 33]

    # 3. Title & slug formatting for combined bundles
    assert format_versions_display_and_slug(["A版", "B版"]) == ("A+B版", "a_b")
    assert format_versions_display_and_slug(["B版", "升级DLC01"]) == ("B+DLC01", "b_dlc01")
    assert format_versions_display_and_slug(["DLC02", "DLC03", "圣诞主题"]) == ("DLC02+03+圣诞", "dlc02_03_xmas")
    assert format_versions_display_and_slug(["快餐主题", "地雷系主题", "幼儿园主题"]) == ("主题合集", "themes")

    # 4. End-to-end plan_batch_packs writes combined multi-version manifest at artist pack dir & cleans stale
    lib = tmp_path / "library"
    db_path = lib / "catalog.sqlite"
    conn = connect_pack_db(db_path)
    base = lib / "游戏" / "东方Project" / "东方红魔乡" / "芙兰朵露·斯卡蕾特" / "春也Haruya"
    wa = _make_webm(base / "A版" / "webm" / "00010_a.webm")
    wb = _make_webm(base / "B版" / "webm" / "00011_b.webm")
    wx = _make_webm(base / "圣诞主题" / "webm" / "00012_x.webm")
    _seed_sticker_and_conversion(
        conn, sticker_id=10, character_name="芙兰朵露·斯卡蕾特", artist_name="春也Haruya",
        version="A版", commissioner_name="", webm_path=wa, emoji_list=["👋"], keywords=["你好"],
    )
    _seed_sticker_and_conversion(
        conn, sticker_id=11, character_name="芙兰朵露·斯卡蕾特", artist_name="春也Haruya",
        version="B版", commissioner_name="", webm_path=wb, emoji_list=["😊"], keywords=["开心"],
    )
    _seed_sticker_and_conversion(
        conn, sticker_id=12, character_name="芙兰朵露·斯卡蕾特", artist_name="春也Haruya",
        version="圣诞主题", commissioner_name="", webm_path=wx, emoji_list=["🎄"], keywords=["圣诞"],
    )
    conn.commit()
    conn.close()

    # Seed a stale single-version manifest to verify --clean-stale removes it
    stale_m = base / "A版" / "pack" / "manifest.json"
    stale_m.parent.mkdir(parents=True, exist_ok=True)
    stale_m.write_text(
        json.dumps({"pack": {"artist_name": "春也Haruya", "character_name": "芙兰朵露·斯卡蕾特", "title": "old", "base_slug": "old"}, "items": []}),
        encoding="utf-8",
    )

    res = plan_batch_packs(
        db_path=db_path,
        artist="春也Haruya",
        bot_username="muzimiautobot",
        clean_stale=True,
        library_root=lib,
    )
    assert res["stats"]["packs"] == 1
    assert res["stats"]["stickers"] == 3
    assert res["stats"]["cleaned_stale"] == 1
    assert not stale_m.exists()

    p0 = res["packs"][0]
    assert p0["title"] == "芙兰朵露 A+B版+圣诞 @muzimi2"
    assert p0["base_slug"] == "flandre_a_b_xmas"
    assert p0["versions"] == ["A版", "B版", "圣诞主题"]
    assert Path(p0["manifest_path"]).is_file()
    assert Path(p0["manifest_path"]).parent.parent == (base / "pack").resolve()
