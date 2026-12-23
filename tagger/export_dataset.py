"""Pack clean Haruya visual labels + 4-frame lossless RGBA WebP frames into a single Drive-ready `.tar`.

Builds anti-leakage dual validation splits:
  - `val_unseen_char` (~15%): whole characters held out (0 character overlap with train)
  - `val_unseen_pose` (~5%): unseen canonical templates + imitation/custom specials (0 pose overlap with train)
  - `train` (~80%): remaining stickers, guaranteed to cover 100% of locked Emoji classes

Usage:
    uv run python -m tagger.export_dataset
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import io
import json
from pathlib import Path
import random
import tarfile
from typing import Any

from PIL import Image
from rich.console import Console
from rich.table import Table

from shared.keyframes import _decode_webm_rgba_frames, select_evenly_spaced_indices
from tagger.haruya_templates import (
    CLEAN_LABELS_FILENAME,
    DEFAULT_DATASET_WORK_DIR,
    LOCKED_VOCAB_FILENAME,
    SPECIAL_CUSTOM_TID,
    SPECIAL_IMITATION_TID,
)

console = Console()

DEFAULT_TAR_FILENAME = "haruya_emoji_dataset.tar"


def assign_dual_splits(
    records: list[dict[str, Any]],
    vocab_emojis: list[str],
    *,
    val_char_ratio: float = 0.15,
    val_pose_ratio: float = 0.055,
    min_train_per_class: int = 8,
    seed: int = 42,
) -> tuple[dict[int, str], dict[str, Any]]:
    """Deterministically assign each sticker to `train`, `val_unseen_char`, or `val_unseen_pose`."""
    rng = random.Random(seed)
    total = len(records)
    if total == 0:
        raise ValueError("No records to split")

    target_char_val = max(1, int(round(total * val_char_ratio)))
    target_pose_val = max(1, int(round(total * val_pose_ratio)))

    # Track remaining class counts in train pool
    train_class_counts: Counter[str] = Counter()
    for r in records:
        for em in r["emoji_list"]:
            train_class_counts[em] += 1

    def _can_hold_out(group_recs: list[dict[str, Any]], min_keep: int) -> bool:
        delta: Counter[str] = Counter()
        for r in group_recs:
            for em in r["emoji_list"]:
                delta[em] += 1
        for em, d in delta.items():
            # Never drop below min_keep (or half of original count for smaller classes)
            orig = train_class_counts[em]
            floor = min(min_keep, max(1, orig // 2))
            if orig - d < floor:
                return False
        return True

    def _apply_hold_out(group_recs: list[dict[str, Any]]) -> None:
        for r in group_recs:
            for em in r["emoji_list"]:
                train_class_counts[em] -= 1

    # 1. Select whole characters for `val_unseen_char` (~15%), preferring mid-sized diverse characters
    by_char: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for r in records:
        by_char[str(r["character_name"])].append(r)

    char_names = sorted(by_char.keys())
    rng.shuffle(char_names)
    # Put very large characters (>160 stickers) later so val_unseen_char spans 8~14 distinct characters
    char_names.sort(key=lambda c: (1 if len(by_char[c]) > 160 else 0, -len({x["version"] for x in by_char[c]})))

    val_char_set: set[str] = set()
    val_char_count = 0
    for cname in char_names:
        if val_char_count >= target_char_val:
            break
        grecs = by_char[cname]
        if val_char_count + len(grecs) > int(target_char_val * 1.25) and val_char_count >= int(target_char_val * 0.85):
            continue
        if _can_hold_out(grecs, min_train_per_class):
            val_char_set.add(cname)
            _apply_hold_out(grecs)
            val_char_count += len(grecs)

    # 2. Select unseen poses + non-val-char imitation/custom stickers for `val_unseen_pose` (~5.5%)
    remaining_records = [r for r in records if str(r["character_name"]) not in val_char_set]
    by_pose: dict[str, list[dict[str, Any]]] = defaultdict(list)
    special_recs: list[dict[str, Any]] = []
    for r in remaining_records:
        tid = str(r["template_id"])
        if tid in (SPECIAL_IMITATION_TID, SPECIAL_CUSTOM_TID):
            special_recs.append(r)
        else:
            by_pose[tid].append(r)

    val_pose_sids: set[int] = set()
    val_pose_tids: set[str] = set()

    # Hold out imitation/custom stickers (zero character leak since remaining_records excludes val_char_set)
    for r in special_recs:
        if _can_hold_out([r], min_train_per_class):
            val_pose_sids.add(int(r["sticker_id"]))
            _apply_hold_out([r])

    # Hold out whole canonical templates whose emojis remain well-represented in train
    pose_candidates = sorted(by_pose.keys())
    rng.shuffle(pose_candidates)
    # Prefer templates of moderate size (4..45) so we test ~8..14 distinct unseen poses
    pose_candidates.sort(key=lambda t: (0 if 4 <= len(by_pose[t]) <= 45 else 1))

    for tid in pose_candidates:
        if len(val_pose_sids) >= target_pose_val:
            break
        precs = by_pose[tid]
        if len(val_pose_sids) + len(precs) > int(target_pose_val * 1.35) and len(val_pose_sids) >= int(target_pose_val * 0.8):
            continue
        if _can_hold_out(precs, max(min_train_per_class, 10)):
            val_pose_tids.add(tid)
            for r in precs:
                val_pose_sids.add(int(r["sticker_id"]))
            _apply_hold_out(precs)

    # Assign final split labels
    split_by_sid: dict[int, str] = {}
    for r in records:
        sid = int(r["sticker_id"])
        if str(r["character_name"]) in val_char_set:
            split_by_sid[sid] = "val_unseen_char"
        elif sid in val_pose_sids:
            split_by_sid[sid] = "val_unseen_pose"
        else:
            split_by_sid[sid] = "train"

    # Strict anti-leakage verification
    train_chars = {str(r["character_name"]) for r in records if split_by_sid[int(r["sticker_id"])] == "train"}
    val_c_chars = {str(r["character_name"]) for r in records if split_by_sid[int(r["sticker_id"])] == "val_unseen_char"}
    assert train_chars.isdisjoint(val_c_chars), "Character leakage between train and val_unseen_char!"

    train_tids = {
        str(r["template_id"])
        for r in records
        if split_by_sid[int(r["sticker_id"])] == "train"
        and str(r["template_id"]) not in (SPECIAL_IMITATION_TID, SPECIAL_CUSTOM_TID)
    }
    val_p_tids = {
        str(r["template_id"])
        for r in records
        if split_by_sid[int(r["sticker_id"])] == "val_unseen_pose"
        and str(r["template_id"]) not in (SPECIAL_IMITATION_TID, SPECIAL_CUSTOM_TID)
    }
    assert train_tids.isdisjoint(val_p_tids), "Template pose leakage between train and val_unseen_pose!"

    split_counts = Counter(split_by_sid.values())
    train_classes_present = {em for em, cnt in train_class_counts.items() if cnt > 0}
    missing_in_train = [em for em in vocab_emojis if em not in train_classes_present]

    report = {
        "created_at": datetime.now(timezone.utc).isoformat(),
        "seed": seed,
        "total_stickers": total,
        "counts": dict(split_counts),
        "val_unseen_char_characters": sorted(val_c_chars),
        "val_unseen_char_num_characters": len(val_c_chars),
        "train_num_characters": len(train_chars),
        "val_unseen_pose_templates": sorted(val_p_tids),
        "val_unseen_pose_num_templates": len(val_p_tids),
        "val_unseen_pose_special_count": sum(
            1
            for r in records
            if split_by_sid[int(r["sticker_id"])] == "val_unseen_pose"
            and str(r["template_id"]) in (SPECIAL_IMITATION_TID, SPECIAL_CUSTOM_TID)
        ),
        "character_leak_count": len(train_chars & val_c_chars),
        "template_leak_count": len(train_tids & val_p_tids),
        "vocab_size": len(vocab_emojis),
        "train_classes_covered": len(train_classes_present),
        "missing_in_train": missing_in_train,
        "min_train_class_count": min((train_class_counts[em] for em in vocab_emojis), default=0),
    }
    return split_by_sid, report


def extract_rgba_webp_frames(
    record: dict[str, Any],
    *,
    num_frames: int = 4,
    img_size: int = 256,
) -> list[bytes]:
    """Decode N evenly spaced RGBA frames (preferring GIF via Pillow, fallback WebM) as lossless WebP bytes."""
    gif_path = Path(str(record.get("gif_path") or ""))
    webm_path = Path(str(record.get("webm_path") or ""))
    rgba_frames: list[Image.Image] = []

    if gif_path.is_file():
        with Image.open(gif_path) as im:
            nf = max(1, int(getattr(im, "n_frames", 1)))
            idxs = select_evenly_spaced_indices(nf, num_frames)
            while len(idxs) < num_frames:
                idxs.append(idxs[-1])
            for idx in idxs[:num_frames]:
                im.seek(idx)
                rgba_frames.append(im.convert("RGBA").copy())
    elif webm_path.is_file():
        decoded = _decode_webm_rgba_frames(webm_path)
        idxs = select_evenly_spaced_indices(len(decoded), num_frames)
        while len(idxs) < num_frames:
            idxs.append(idxs[-1])
        rgba_frames = [decoded[i] for i in idxs[:num_frames]]
    else:
        raise FileNotFoundError(f"Missing both gif_path and webm_path for sticker_id={record.get('sticker_id')}")

    encoded: list[bytes] = []
    for frame in rgba_frames:
        canvas = Image.new("RGBA", (img_size, img_size), (0, 0, 0, 0))
        fit = frame.copy()
        fit.thumbnail((img_size, img_size), Image.Resampling.LANCZOS)
        off_x = (img_size - fit.width) // 2
        off_y = (img_size - fit.height) // 2
        canvas.alpha_composite(fit, (off_x, off_y))
        buf = io.BytesIO()
        canvas.save(buf, format="WEBP", lossless=True, method=4)
        encoded.append(buf.getvalue())
    return encoded


def export_colab_dataset_tar(
    *,
    work_dir: Path = DEFAULT_DATASET_WORK_DIR,
    output_tar: Path | None = None,
    num_frames: int = 4,
    img_size: int = 256,
    workers: int = 12,
    seed: int = 42,
) -> dict[str, Any]:
    """Pack locked_vocab.json, dual-split manifest, and RGBA WebP frames into one `.tar` archive."""
    vocab_path = work_dir / LOCKED_VOCAB_FILENAME
    labels_path = work_dir / CLEAN_LABELS_FILENAME
    if not vocab_path.is_file() or not labels_path.is_file():
        raise FileNotFoundError(
            f"Missing {LOCKED_VOCAB_FILENAME} or {CLEAN_LABELS_FILENAME} in {work_dir}. "
            "Run lock/export in Step 1 first."
        )

    vocab = json.loads(vocab_path.read_text(encoding="utf-8"))
    emoji_to_id = {c["emoji"]: int(c["id"]) for c in vocab["classes"]}
    vocab_emojis = [c["emoji"] for c in vocab["classes"]]

    records: list[dict[str, Any]] = []
    for line in labels_path.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        rec = json.loads(line)
        ems = [em for em in rec.get("emoji_list") or [] if em in emoji_to_id]
        if not ems:
            continue
        rec["emoji_list"] = ems
        rec["emoji_ids"] = [emoji_to_id[em] for em in ems]
        records.append(rec)

    split_by_sid, split_report = assign_dual_splits(records, vocab_emojis, seed=seed)
    tar_path = output_tar or (work_dir / DEFAULT_TAR_FILENAME)
    tar_path.parent.mkdir(parents=True, exist_ok=True)

    def _work(rec: dict[str, Any]) -> tuple[dict[str, Any], list[bytes]]:
        return rec, extract_rgba_webp_frames(rec, num_frames=num_frames, img_size=img_size)

    manifest_lines: list[str] = []
    tmp_tar = tar_path.with_suffix(".tar.tmp")
    total_frame_bytes = 0

    with tarfile.open(tmp_tar, "w") as tf:
        def _add_bytes(arcname: str, data: bytes) -> None:
            ti = tarfile.TarInfo(name=arcname)
            ti.size = len(data)
            tf.addfile(ti, io.BytesIO(data))

        _add_bytes("locked_vocab.json", vocab_path.read_bytes())
        _add_bytes("split_report.json", json.dumps(split_report, ensure_ascii=False, indent=2).encode("utf-8"))

        with ThreadPoolExecutor(max_workers=max(1, workers)) as pool:
            for idx, (rec, frame_blobs) in enumerate(pool.map(_work, records), start=1):
                sid = int(rec["sticker_id"])
                frame_rel_paths: list[str] = []
                for f_idx, blob in enumerate(frame_blobs):
                    rel = f"frames/{sid}_f{f_idx}.webp"
                    _add_bytes(rel, blob)
                    frame_rel_paths.append(rel)
                    total_frame_bytes += len(blob)

                entry = {
                    "sticker_id": sid,
                    "split": split_by_sid[sid],
                    "character_name": rec["character_name"],
                    "version": rec["version"],
                    "template_id": rec["template_id"],
                    "emoji_ids": rec["emoji_ids"],
                    "emoji_list": rec["emoji_list"],
                    "frames": frame_rel_paths,
                }
                manifest_lines.append(json.dumps(entry, ensure_ascii=False))
                if idx % 500 == 0 or idx == len(records):
                    console.print(f"  packed {idx}/{len(records)} stickers ({total_frame_bytes / (1024 * 1024):.1f} MiB)")

        _add_bytes("manifest_splits.jsonl", ("\n".join(manifest_lines) + "\n").encode("utf-8"))

    tmp_tar.replace(tar_path)
    (work_dir / "split_report.json").write_text(
        json.dumps(split_report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    tar_mb = round(tar_path.stat().st_size / (1024 * 1024), 2)
    return {
        "tar_path": str(tar_path),
        "tar_size_mb": tar_mb,
        "num_frames": num_frames,
        "img_size": img_size,
        "split_report": split_report,
    }


def _build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Export dual-split 4-frame RGBA WebP dataset tar for Colab Pro training.")
    p.add_argument("--work-dir", type=Path, default=DEFAULT_DATASET_WORK_DIR)
    p.add_argument("--output-tar", type=Path, default=None)
    p.add_argument("--num-frames", type=int, default=4)
    p.add_argument("--img-size", type=int, default=256)
    p.add_argument("--workers", type=int, default=12)
    p.add_argument("--seed", type=int, default=42)
    return p


def main(argv: list[str] | None = None) -> int:
    args = _build_parser().parse_args(argv)
    res = export_colab_dataset_tar(
        work_dir=args.work_dir.resolve(),
        output_tar=args.output_tar.resolve() if args.output_tar else None,
        num_frames=args.num_frames,
        img_size=args.img_size,
        workers=args.workers,
        seed=args.seed,
    )
    sr = res["split_report"]
    table = Table(title="Haruya Dual-Split Dataset Export Summary")
    table.add_column("Metric")
    table.add_column("Value", justify="right")
    table.add_row("Output Tar", res["tar_path"])
    table.add_row("Tar Size (MiB)", str(res["tar_size_mb"]))
    table.add_row("Total Stickers", str(sr["total_stickers"]))
    table.add_row("Train", f"{sr['counts'].get('train', 0)} ({sr['train_num_characters']} chars)")
    table.add_row("Val Unseen Char", f"{sr['counts'].get('val_unseen_char', 0)} ({sr['val_unseen_char_num_characters']} chars)")
    table.add_row(
        "Val Unseen Pose",
        f"{sr['counts'].get('val_unseen_pose', 0)} ({sr['val_unseen_pose_num_templates']} poses + {sr['val_unseen_pose_special_count']} specials)",
    )
    table.add_row("Char / Pose Leaks", f"{sr['character_leak_count']} / {sr['template_leak_count']}")
    table.add_row("Train Class Coverage", f"{sr['train_classes_covered']} / {sr['vocab_size']} (min={sr['min_train_class_count']})")
    console.print(table)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
