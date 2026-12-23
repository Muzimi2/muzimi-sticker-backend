"""Unit and integration tests for Step 2 & Step 3 tagger dataset, model, notebook, and local inference."""

from __future__ import annotations

import ast
import json
from pathlib import Path

from PIL import Image
import pytest
from safetensors.torch import save_file
import torch

from shared.keyframes import compose_keyframe_strip
from pack.vlm import LocalEmojiTagger, TagResult, create_tagger_from_env
from tagger.export_dataset import assign_dual_splits
from tagger.haruya_templates import SPECIAL_CUSTOM_TID, SPECIAL_IMITATION_TID
from tagger.model import (
    AsymmetricLoss,
    MultiFrameEmojiClassifier,
    decode_top_emojis,
    slice_keyframe_strip,
)


def _build_synthetic_records() -> tuple[list[dict], list[str]]:
    vocab_emojis = ["😂", "😭", "😠", "😴", "🍵", "🥰"]
    records: list[dict] = []
    sid = 1

    # 20 characters x 12 canonical templates = 240 stickers with balanced class spread
    for c_idx in range(20):
        cname = f"char_{c_idx:02d}"
        for p_idx in range(12):
            tid = f"A版#{(c_idx + p_idx) % 20 + 1:02d}"
            em1 = vocab_emojis[(c_idx + p_idx) % len(vocab_emojis)]
            em2 = vocab_emojis[(c_idx + p_idx + 1) % len(vocab_emojis)]
            emojis = [em1, em2] if (p_idx % 3 == 0) else [em1]
            records.append(
                {
                    "sticker_id": sid,
                    "character_name": cname,
                    "version": "A版" if p_idx < 6 else "B版",
                    "template_id": tid,
                    "emoji_list": emojis,
                }
            )
            sid += 1

    # Add special imitation & custom stickers
    for s_idx, special_tid in enumerate(
        [SPECIAL_IMITATION_TID, SPECIAL_IMITATION_TID, SPECIAL_CUSTOM_TID, SPECIAL_CUSTOM_TID]
    ):
        records.append(
            {
                "sticker_id": sid,
                "character_name": f"char_{s_idx:02d}",
                "version": "仿春也画风" if special_tid == SPECIAL_IMITATION_TID else "特殊定制",
                "template_id": special_tid,
                "emoji_list": [vocab_emojis[s_idx % len(vocab_emojis)]],
            }
        )
        sid += 1

    return records, vocab_emojis


def test_assign_dual_splits_strict_disjoint_and_full_coverage() -> None:
    records, vocab_emojis = _build_synthetic_records()

    split_by_sid, report = assign_dual_splits(
        records,
        vocab_emojis,
        val_char_ratio=0.15,
        val_pose_ratio=0.08,
        min_train_per_class=6,
        seed=42,
    )

    assert len(split_by_sid) == len(records)
    assert set(split_by_sid.values()) == {"train", "val_unseen_char", "val_unseen_pose"}
    assert report["counts"]["train"] > 0
    assert report["counts"]["val_unseen_char"] > 0
    assert report["counts"]["val_unseen_pose"] > 0

    train_chars = {
        r["character_name"] for r in records if split_by_sid[r["sticker_id"]] == "train"
    }
    val_char_chars = {
        r["character_name"] for r in records if split_by_sid[r["sticker_id"]] == "val_unseen_char"
    }
    assert train_chars.isdisjoint(val_char_chars)
    assert report["character_leak_count"] == 0

    train_tids = {
        r["template_id"]
        for r in records
        if split_by_sid[r["sticker_id"]] == "train"
        and r["template_id"] not in (SPECIAL_IMITATION_TID, SPECIAL_CUSTOM_TID)
    }
    val_pose_tids = {
        r["template_id"]
        for r in records
        if split_by_sid[r["sticker_id"]] == "val_unseen_pose"
        and r["template_id"] not in (SPECIAL_IMITATION_TID, SPECIAL_CUSTOM_TID)
    }
    assert len(val_pose_tids) > 0
    assert train_tids.isdisjoint(val_pose_tids)
    assert report["template_leak_count"] == 0

    assert report["train_classes_covered"] == len(vocab_emojis)
    assert report["missing_in_train"] == []
    assert report["min_train_class_count"] >= 1

    # Deterministic given same seed
    split_again, _ = assign_dual_splits(
        records,
        vocab_emojis,
        val_char_ratio=0.15,
        val_pose_ratio=0.08,
        min_train_per_class=6,
        seed=42,
    )
    assert split_again == split_by_sid


def test_multiframe_classifier_forward_and_asl_backward() -> None:
    torch.manual_seed(0)
    num_classes = 7
    model = MultiFrameEmojiClassifier(
        backbone_name="resnet18",
        num_classes=num_classes,
        num_frames=4,
        img_size=64,
        pretrained=False,
        temporal_heads=4,
        temporal_layers=1,
    )
    model.train()

    x = torch.randn(2, 4, 3, 64, 64)
    logits = model(x)
    assert logits.shape == (2, num_classes)
    assert torch.isfinite(logits).all()

    targets = torch.zeros(2, num_classes, dtype=torch.float32)
    targets[0, 1] = 1.0
    targets[1, 2] = 1.0
    targets[1, 5] = 1.0

    criterion = AsymmetricLoss(gamma_neg=4.0, gamma_pos=0.0, clip=0.05)
    loss = criterion(logits, targets)
    assert loss.ndim == 0
    assert torch.isfinite(loss)
    assert float(loss.item()) > 0.0

    loss.backward()
    assert model.frame_pos.grad is not None and torch.isfinite(model.frame_pos.grad).all()
    assert model.attn_w.weight.grad is not None and torch.isfinite(model.attn_w.weight.grad).all()
    assert model.head[-1].weight.grad is not None and torch.isfinite(model.head[-1].weight.grad).all()
    backbone_grads = [p.grad for p in model.backbone.parameters() if p.grad is not None]
    assert len(backbone_grads) > 0
    assert all(torch.isfinite(g).all() for g in backbone_grads)


def test_decode_top_emojis_bounds_thresholds_and_second_ratio() -> None:
    vocab = ["😂", "😭", "😠", "🍵", "🥰"]
    ths = [0.5, 0.5, 0.5, 0.5, 0.5]

    # All below threshold -> still returns strictly 1 emoji (never 0)
    low_out = decode_top_emojis([0.01, 0.02, 0.09, 0.03, 0.04], vocab, ths, second_ratio=0.55)
    assert low_out == ["😠"]

    # Many above threshold -> capped strictly at 2 emojis (never >2)
    high_out = decode_top_emojis([0.92, 0.70, 0.85, 0.80, 0.75], vocab, ths, second_ratio=0.55)
    assert high_out == ["😂", "😠"]
    assert len(decode_top_emojis([0.92, 0.70, 0.85, 0.80, 0.75], vocab, ths, max_emojis=3)) == 2

    # Second exceeds its own threshold (0.40 >= 0.35), but fails second_ratio (0.40 < 0.55 * 0.90 = 0.495)
    ratio_blocked = decode_top_emojis(
        [0.90, 0.40, 0.10, 0.10, 0.10],
        vocab,
        [0.50, 0.35, 0.50, 0.50, 0.50],
        second_ratio=0.55,
    )
    assert ratio_blocked == ["😂"]

    # Second passes second_ratio (0.48 >= 0.55 * 0.60), but fails its own threshold (0.48 < 0.50)
    th_blocked = decode_top_emojis(
        [0.60, 0.48, 0.10, 0.10, 0.10],
        vocab,
        [0.50, 0.50, 0.50, 0.50, 0.50],
        second_ratio=0.55,
    )
    assert th_blocked == ["😂"]

    # Per-class threshold margin determines ordering
    margin_out = decode_top_emojis(
        [0.65, 0.70, 0.10, 0.10, 0.10],
        vocab,
        [0.30, 0.60, 0.50, 0.50, 0.50],
        second_ratio=0.55,
    )
    assert margin_out == ["😂", "😭"]


def test_slice_keyframe_strip_recovers_four_tiles() -> None:
    colors = [
        (220, 30, 30),
        (30, 200, 30),
        (30, 60, 220),
        (230, 210, 30),
    ]
    frames = [Image.new("RGBA", (64, 64), (*rgb, 255)) for rgb in colors]
    strip = compose_keyframe_strip(frames, tile_size=64)

    tiles = slice_keyframe_strip(strip, num_frames=4, img_size=64)
    assert len(tiles) == 4
    for tile, expected_rgb in zip(tiles, colors):
        assert tile.size == (64, 64)
        assert tile.mode == "RGB"
        center_px = tile.getpixel((32, 32))
        for ch_got, ch_exp in zip(center_px, expected_rgb):
            assert abs(ch_got - ch_exp) <= 5


def test_local_emoji_tagger_end_to_end_ignores_text_context(tmp_path: Path) -> None:
    torch.manual_seed(7)
    vocab = {
        "schema_version": 1,
        "classes": [
            {"id": 0, "emoji": "🍵", "label": "喝茶", "keywords": ["喝茶", "吃瓜", "tea"]},
            {"id": 1, "emoji": "😂", "label": "大笑", "keywords": ["大笑", "哈哈", "laugh"]},
            {"id": 2, "emoji": "😭", "label": "大哭", "keywords": ["哭", "委屈", "cry"]},
            {"id": 3, "emoji": "😠", "label": "生气", "keywords": ["生气", "怒", "angry"]},
        ],
    }

    model = MultiFrameEmojiClassifier(
        backbone_name="resnet18",
        num_classes=len(vocab["classes"]),
        num_frames=4,
        img_size=64,
        pretrained=False,
        temporal_heads=4,
        temporal_layers=1,
    )
    model.eval()

    bundle_dir = tmp_path / "bundle_test"
    bundle_dir.mkdir(parents=True, exist_ok=True)
    # Export FP16 safetensors matching the Colab training notebook export format
    state_fp16 = {
        k: (v.detach().cpu().half() if v.is_floating_point() else v.detach().cpu())
        for k, v in model.state_dict().items()
    }
    save_file(state_fp16, str(bundle_dir / "model.safetensors"))
    config = model.export_config(
        mean=(0.5, 0.5, 0.5),
        std=(0.5, 0.5, 0.5),
        thresholds=[0.5] * len(vocab["classes"]),
        second_ratio=0.55,
    )
    (bundle_dir / "config.json").write_text(json.dumps(config, indent=2), encoding="utf-8")
    (bundle_dir / "vocab.json").write_text(json.dumps(vocab, ensure_ascii=False, indent=2), encoding="utf-8")

    # Build a synthetic 4-frame keyframe strip JPEG
    strip = compose_keyframe_strip(
        [Image.new("RGBA", (64, 64), (40 + i * 50, 120, 200 - i * 30, 255)) for i in range(4)],
        tile_size=64,
    )
    strip_path = tmp_path / "sample_strip.jpg"
    strip.save(strip_path, format="JPEG", quality=92)

    tagger = create_tagger_from_env(provider="local", model=str(bundle_dir))
    assert isinstance(tagger, LocalEmojiTagger)
    assert tagger.provider_name == "local"

    res_no_ctx = tagger.tag_sticker(strip_path, context=None)
    res_with_ctx = tagger.tag_sticker(
        strip_path,
        context={
            "character_name": "测试角色",
            "action_desc": "暴怒砸桌子哭泣大笑",
            "emotion": "super_angry_crying",
            "scene_tags": "[\"打架\"]",
        },
    )

    assert isinstance(res_no_ctx, TagResult)
    assert 1 <= len(res_no_ctx.emoji_list) <= 2
    assert res_no_ctx.emoji_list == res_with_ctx.emoji_list
    assert res_no_ctx.keywords == res_with_ctx.keywords
    assert res_no_ctx.caption == res_with_ctx.caption
    assert res_no_ctx.provider == "local"

    vocab_kw_by_emoji = {c["emoji"]: set(c["keywords"]) for c in vocab["classes"]}
    allowed_kws: set[str] = set()
    for em in res_no_ctx.emoji_list:
        assert em in vocab_kw_by_emoji
        allowed_kws |= vocab_kw_by_emoji[em]
    assert len(res_no_ctx.keywords) > 0
    assert set(res_no_ctx.keywords).issubset(allowed_kws)
    assert "暴怒砸桌子哭泣大笑" not in res_with_ctx.keywords
    assert "测试角色" not in res_with_ctx.keywords


def test_colab_notebook_valid_nbformat_and_code_cells_parse() -> None:
    nb_path = Path(__file__).resolve().parent.parent / "tagger" / "colab_train_haruya_emoji.ipynb"
    assert nb_path.is_file(), f"Missing notebook: {nb_path}"

    nb = json.loads(nb_path.read_text(encoding="utf-8"))
    assert isinstance(nb, dict)
    assert isinstance(nb.get("cells"), list) and len(nb["cells"]) > 0
    assert isinstance(nb.get("metadata"), dict)
    assert int(nb.get("nbformat", 0)) >= 4
    assert "nbformat_minor" in nb

    code_cells = [c for c in nb["cells"] if c.get("cell_type") == "code"]
    assert len(code_cells) >= 5

    for idx, cell in enumerate(code_cells):
        raw_source = cell.get("source")
        assert isinstance(raw_source, (list, str)), f"Code cell {idx} has invalid source type"
        lines = raw_source if isinstance(raw_source, list) else raw_source.splitlines(keepends=True)
        filtered = [ln for ln in lines if not ln.lstrip().startswith(("!", "%"))]
        src = "".join(filtered)
        try:
            ast.parse(src)
        except SyntaxError as exc:
            pytest.fail(f"Code cell {idx} ({cell.get('id')}) failed ast.parse: {exc}")
