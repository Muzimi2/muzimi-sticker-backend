"""Unit tests for Step 1 Haruya 214-template Emoji vocabulary and ground-truth propagation."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from pack.db import connect_pack_db
from tagger.haruya_templates import (
    SPECIAL_CUSTOM_TID,
    SPECIAL_IMITATION_TID,
    apply_synonym_merge_in_place,
    canonical_template_catalog,
    compute_progress_stats,
    export_clean_labels_and_lock_vocab,
    load_annotations,
    resolve_effective_labels,
    save_annotations,
)
from tagger.vocab import (
    DEFAULT_EMOJI_PALETTE,
    analyze_emoji_distribution,
    keywords_for_emojis,
    normalize_sticker_emojis,
    save_locked_vocab,
)


def _make_mock_pose_index(tmp_path: Path) -> dict:
    media = tmp_path / "dummy.webm"
    media.write_bytes(b"\x1a\x45\xdf\xa3mockwebm")
    return {
        "schema_version": 1,
        "artist_id": 1,
        "total_unique_stickers": 5,
        "total_templates": 2,
        "special_counts": {SPECIAL_IMITATION_TID: 1, SPECIAL_CUSTOM_TID: 0},
        "templates": [
            {
                "template_id": "A版#01",
                "version": "A版",
                "pose_index": 1,
                "seed_sticker_id": 101,
                "seed_character": "芙兰朵露",
                "seed_webm_path": str(media),
                "seed_gif_path": "",
                "member_count": 2,
                "min_raw_score": 0.72,
                "median_raw_score": 0.85,
                "sample_sticker_ids": [101, 102],
            },
            {
                "template_id": "A版#02",
                "version": "A版",
                "pose_index": 2,
                "seed_sticker_id": 103,
                "seed_character": "琪露诺",
                "seed_webm_path": str(media),
                "seed_gif_path": "",
                "member_count": 2,
                "min_raw_score": 0.61,
                "median_raw_score": 0.78,
                "sample_sticker_ids": [103, 104],
            },
        ],
        "stickers": {
            "101": {
                "sticker_id": 101,
                "character_name": "芙兰朵露",
                "artist_name": "春也Haruya",
                "version": "A版",
                "template_id": "A版#01",
                "matched_pose_seed": 101,
                "confidence": 0.95,
                "raw_score": 0.92,
                "method": "seed",
                "n_frames": 34,
                "webm_path": str(media),
                "gif_path": "",
            },
            "102": {
                "sticker_id": 102,
                "character_name": "古明地恋",
                "artist_name": "春也Haruya",
                "version": "A版",
                "template_id": "A版#01",
                "matched_pose_seed": 101,
                "confidence": 0.88,
                "raw_score": 0.72,
                "method": "centroid",
                "n_frames": 34,
                "webm_path": str(media),
                "gif_path": "",
            },
            "103": {
                "sticker_id": 103,
                "character_name": "琪露诺",
                "artist_name": "春也Haruya",
                "version": "A版",
                "template_id": "A版#02",
                "matched_pose_seed": 103,
                "confidence": 0.93,
                "raw_score": 0.88,
                "method": "seed",
                "n_frames": 34,
                "webm_path": str(media),
                "gif_path": "",
            },
            "104": {
                "sticker_id": 104,
                "character_name": "博丽灵梦",
                "artist_name": "春也Haruya",
                "version": "A版",
                "template_id": "A版#02",
                "matched_pose_seed": 103,
                "confidence": 0.65,
                "raw_score": 0.61,
                "method": "centroid",
                "n_frames": 34,
                "webm_path": str(media),
                "gif_path": "",
            },
            "105": {
                "sticker_id": 105,
                "character_name": "四季映姬",
                "artist_name": "春也Haruya",
                "version": "仿春也画风_ヤマザナドゥ",
                "template_id": SPECIAL_IMITATION_TID,
                "matched_pose_seed": 0,
                "confidence": 1.0,
                "raw_score": 0.0,
                "method": "commissioner_anchor",
                "n_frames": 30,
                "webm_path": str(media),
                "gif_path": "",
            },
        },
    }


def test_default_palette_is_deduplicated_and_valid() -> None:
    emojis = [e.emoji for e in DEFAULT_EMOJI_PALETTE]
    assert len(emojis) == len(set(emojis))
    assert len(emojis) >= 60
    for em in emojis:
        assert normalize_sticker_emojis(em, max_count=1) == [em]


def test_normalize_caps_to_two_and_merges_synonyms() -> None:
    out = normalize_sticker_emojis(["😭", "🤣", "😠"], max_count=2, merge_map={"🤣": "😆"})
    assert out == ["😭", "😆"]

    kws = keywords_for_emojis(["🍵", "😏"])
    assert "喝茶" in kws
    assert "得意" in kws


def test_canonical_template_catalog_has_214_unique_templates() -> None:
    catalog = canonical_template_catalog()
    assert len(catalog) == 214
    tids = [c["template_id"] for c in catalog]
    seeds = [c["seed_sticker_id"] for c in catalog]
    assert len(tids) == len(set(tids))
    assert len(seeds) == len(set(seeds))


def test_propagation_override_merge_and_clean_export(tmp_path: Path) -> None:
    pose_index = _make_mock_pose_index(tmp_path)
    work_dir = tmp_path / "work"
    db_path = tmp_path / "catalog.sqlite"
    connect_pack_db(db_path).close()

    ann = load_annotations(work_dir)
    ann["template_labels"]["A版#01"] = {"emojis": ["🍵", "😊"]}
    ann["template_labels"]["A版#02"] = {"emojis": ["🤣"]}
    ann["sticker_overrides"]["102"] = {"emojis": ["🖕"], "excluded": False}
    ann["sticker_overrides"]["104"] = {"emojis": ["😭"], "excluded": True}
    ann["sticker_overrides"]["105"] = {"emojis": ["🍵"], "excluded": False}
    save_annotations(ann, work_dir)

    # Merge 🤣 -> 😆
    merged = apply_synonym_merge_in_place(ann, "🤣", "😆")
    assert merged["templates_updated"] == 1
    assert ann["template_labels"]["A版#02"]["emojis"] == ["😆"]

    resolved = {r["sticker_id"]: r for r in resolve_effective_labels(pose_index, ann)}
    assert resolved[101]["emoji_list"] == ["🍵", "😊"]
    assert resolved[101]["label_source"] == "template"
    assert resolved[102]["emoji_list"] == ["🖕"]
    assert resolved[102]["label_source"] == "override"
    assert resolved[103]["emoji_list"] == ["😆"]
    assert resolved[104]["excluded"] is True
    assert resolved[105]["emoji_list"] == ["🍵"]

    res = export_clean_labels_and_lock_vocab(
        pose_index,
        ann,
        work_dir=work_dir,
        db_path=db_path,
        min_samples=2,
        include_below_min=False,
        sync_db=True,
    )
    # Only 🍵 appears >= 2 times (sid 101 and 105)
    assert res["num_classes"] == 1
    assert res["exported_stickers"] == 2
    assert res["dropped_low_freq_only"] == 2

    vocab_data = json.loads(Path(res["vocab_path"]).read_text(encoding="utf-8"))
    assert [c["emoji"] for c in vocab_data["classes"]] == ["🍵"]

    lines = [json.loads(line) for line in Path(res["jsonl_path"]).read_text(encoding="utf-8").splitlines()]
    assert len(lines) == 2
    for rec in lines:
        assert "action_desc" not in rec
        assert "emotion" not in rec
        assert "scene_tags" not in rec
        assert rec["emoji_list"] == ["🍵"]

    conn = connect_pack_db(db_path)
    try:
        rows = conn.execute("SELECT sticker_id, emoji_list, excluded, tagger_provider FROM sticker_tags").fetchall()
        assert len(rows) == 3  # 101, 105 exported + 104 excluded
        by_sid = {int(r["sticker_id"]): dict(r) for r in rows}
        assert json.loads(by_sid[101]["emoji_list"]) == ["🍵"]
        assert by_sid[104]["excluded"] == 1
        assert by_sid[101]["tagger_provider"] == "haruya_template_human"
    finally:
        conn.close()

