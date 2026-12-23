"""Haruya 214 canonical template index, pose matching propagation, and clean label export.

Reuses `collect/classify_haruya.py` spatiotemporal pose-centroid matching to map all 3,229
unique 春也Haruya stickers onto their canonical action templates so humans only need to
label ~214 templates once and then batch-review outliers by cluster.
"""

from __future__ import annotations

from collections import defaultdict
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import sqlite3
from typing import Any

from collect.classify_haruya import (
    CANONICAL_POSE_SEEDS,
    CANONICAL_VERSIONS,
    HARUYA_ARTIST_ID,
    classify_haruya_rows,
    load_or_extract_features,
)
from shared.catalog import connect_tags_db, make_item_key, upsert_sticker_tag
from shared.paths import CATALOG_DB, INBOX_DIR
from tagger.vocab import (
    DEFAULT_MIN_EMOJI_SAMPLES,
    MAX_EMOJIS_PER_STICKER,
    analyze_emoji_distribution,
    keywords_for_emojis,
    label_summary_for_emojis,
    normalize_sticker_emojis,
    palette_as_dicts,
    save_locked_vocab,
)

DEFAULT_DATASET_WORK_DIR = INBOX_DIR / "emoji_dataset"
POSE_INDEX_FILENAME = "haruya_pose_index.json"
ANNOTATIONS_FILENAME = "haruya_annotations.json"
FEATURES_CACHE_FILENAME = "haruya_gif_features.pkl"
LOCKED_VOCAB_FILENAME = "locked_vocab.json"
CLEAN_LABELS_FILENAME = "haruya_clean_labels.jsonl"

SPECIAL_IMITATION_TID = "__imitation__"
SPECIAL_CUSTOM_TID = "__custom__"
LOW_CONF_THRESHOLD = 0.72


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def _atomic_write_json(path: Path, data: dict[str, Any]) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, path)
    return path


def canonical_template_catalog() -> list[dict[str, Any]]:
    """Return deterministic ordered list of all 214 canonical Haruya pose templates."""
    ordered_versions = [v for v in CANONICAL_VERSIONS if v in CANONICAL_POSE_SEEDS]
    for v in CANONICAL_POSE_SEEDS:
        if v not in ordered_versions:
            ordered_versions.append(v)

    catalog: list[dict[str, Any]] = []
    for ver in ordered_versions:
        seeds = CANONICAL_POSE_SEEDS[ver]
        for idx, seed_sid in enumerate(seeds, start=1):
            catalog.append(
                {
                    "template_id": f"{ver}#{idx:02d}",
                    "version": ver,
                    "pose_index": idx,
                    "seed_sticker_id": int(seed_sid),
                }
            )
    return catalog


def build_haruya_pose_index(
    *,
    db_path: Path = CATALOG_DB,
    work_dir: Path = DEFAULT_DATASET_WORK_DIR,
    force_rebuild: bool = False,
) -> dict[str, Any]:
    """Compute or load cached 214-template pose index for all unique 春也Haruya stickers."""
    index_path = work_dir / POSE_INDEX_FILENAME
    if index_path.is_file() and not force_rebuild:
        return json.loads(index_path.read_text(encoding="utf-8"))

    conn = connect_tags_db(db_path)
    try:
        all_rows = {
            int(r["sticker_id"]): dict(r)
            for r in conn.execute(
                "SELECT * FROM stickers WHERE artist_id = ? ORDER BY sticker_id ASC",
                (HARUYA_ARTIST_ID,),
            ).fetchall()
        }
        conv_rows = {
            int(r["sticker_id"]): dict(r)
            for r in conn.execute(
                """
                SELECT c.sticker_id, c.output_path, c.file_size, c.duration_s, c.fps
                FROM conversions c
                INNER JOIN stickers s ON s.sticker_id = c.sticker_id
                WHERE s.artist_id = ? AND c.status = 'done' AND length(c.output_path) > 0
                """,
                (HARUYA_ARTIST_ID,),
            ).fetchall()
        }
    finally:
        conn.close()

    if not all_rows:
        raise RuntimeError(f"No 春也Haruya stickers (artist_id={HARUYA_ARTIST_ID}) found in {db_path}")

    cache_path = work_dir / FEATURES_CACHE_FILENAME
    feats = load_or_extract_features(all_rows, cache_path=cache_path)
    results = classify_haruya_rows(all_rows, feats)

    seed_to_tid: dict[int, str] = {}
    template_defs = canonical_template_catalog()
    for t in template_defs:
        seed_to_tid[t["seed_sticker_id"]] = t["template_id"]

    stickers_map: dict[str, dict[str, Any]] = {}
    members_by_tid: dict[str, list[dict[str, Any]]] = defaultdict(list)

    for sid, row in sorted(all_rows.items()):
        if int(row.get("is_duplicate") or 0) != 0:
            continue
        res = results.get(sid)
        conv = conv_rows.get(sid) or {}
        webm_path = str(conv.get("output_path") or "")
        gif_path = str(row.get("local_path") or row.get("staging_path") or "")

        matched_seed = int(res.matched_pose_seed) if res else 0
        version = str(res.version if res else (row.get("version") or ""))
        confidence = float(res.confidence) if res else 0.0
        raw_score = float(res.raw_score) if res else 0.0
        method = str(res.method) if res else "unknown"

        if version == "仿春也画风_ヤマザナドゥ":
            tid = SPECIAL_IMITATION_TID
        elif matched_seed in seed_to_tid and version != "其他或单张定制":
            tid = seed_to_tid[matched_seed]
        else:
            tid = SPECIAL_CUSTOM_TID

        rec = {
            "sticker_id": sid,
            "character_name": str(row.get("character_name") or ""),
            "artist_name": str(row.get("artist_name") or "春也Haruya"),
            "version": version,
            "template_id": tid,
            "matched_pose_seed": matched_seed,
            "confidence": round(confidence, 4),
            "raw_score": round(raw_score, 4),
            "method": method,
            "n_frames": int(row.get("n_frames") or 0),
            "webm_path": webm_path,
            "gif_path": gif_path,
        }
        stickers_map[str(sid)] = rec
        members_by_tid[tid].append(rec)

    templates_out: list[dict[str, Any]] = []
    for t in template_defs:
        tid = t["template_id"]
        seed_sid = t["seed_sticker_id"]
        seed_rec = stickers_map.get(str(seed_sid))
        members = members_by_tid.get(tid, [])
        # Pick up to 6 diverse-character high-score samples for template preview
        sorted_high = sorted(members, key=lambda x: (-x["raw_score"], x["sticker_id"]))
        sample_ids: list[int] = []
        seen_chars: set[str] = set()
        if seed_rec:
            sample_ids.append(seed_sid)
            seen_chars.add(seed_rec["character_name"])
        for m in sorted_high:
            if m["sticker_id"] in sample_ids:
                continue
            if m["character_name"] not in seen_chars or len(sample_ids) < 6:
                sample_ids.append(m["sticker_id"])
                seen_chars.add(m["character_name"])
            if len(sample_ids) >= 6:
                break

        fallback_rec = stickers_map.get(str(sample_ids[0])) if sample_ids else None
        preview_rec = (
            seed_rec
            if seed_rec and (seed_rec.get("webm_path") or seed_rec.get("gif_path"))
            else (fallback_rec or seed_rec)
        )
        scores = [m["raw_score"] for m in members]
        templates_out.append(
            {
                "template_id": tid,
                "version": t["version"],
                "pose_index": t["pose_index"],
                "seed_sticker_id": seed_sid,
                "seed_character": preview_rec["character_name"] if preview_rec else "",
                "seed_webm_path": preview_rec["webm_path"] if preview_rec else "",
                "seed_gif_path": preview_rec["gif_path"] if preview_rec else "",
                "member_count": len(members),
                "min_raw_score": round(min(scores), 4) if scores else 0.0,
                "median_raw_score": round(sorted(scores)[len(scores) // 2], 4) if scores else 0.0,
                "sample_sticker_ids": sample_ids,
            }
        )

    payload = {
        "schema_version": 1,
        "created_at": _now_iso(),
        "artist_id": HARUYA_ARTIST_ID,
        "total_unique_stickers": len(stickers_map),
        "total_templates": len(templates_out),
        "special_counts": {
            SPECIAL_IMITATION_TID: len(members_by_tid.get(SPECIAL_IMITATION_TID, [])),
            SPECIAL_CUSTOM_TID: len(members_by_tid.get(SPECIAL_CUSTOM_TID, [])),
        },
        "templates": templates_out,
        "stickers": stickers_map,
    }
    _atomic_write_json(index_path, payload)
    return payload


def load_annotations(work_dir: Path = DEFAULT_DATASET_WORK_DIR) -> dict[str, Any]:
    """Load or initialize human template & sticker override annotation state."""
    path = work_dir / ANNOTATIONS_FILENAME
    if path.is_file():
        data = json.loads(path.read_text(encoding="utf-8"))
        data.setdefault("schema_version", 1)
        data.setdefault("template_labels", {})
        data.setdefault("sticker_overrides", {})
        data.setdefault("cluster_reviewed", {})
        data.setdefault("custom_palette_emojis", [])
        data.setdefault("propagated_at", "")
        return data
    return {
        "schema_version": 1,
        "template_labels": {},
        "sticker_overrides": {},
        "cluster_reviewed": {},
        "custom_palette_emojis": [],
        "propagated_at": "",
    }


def save_annotations(annotations: dict[str, Any], work_dir: Path = DEFAULT_DATASET_WORK_DIR) -> Path:
    """Atomically save human template & sticker override annotation state."""
    annotations["updated_at"] = _now_iso()
    return _atomic_write_json(work_dir / ANNOTATIONS_FILENAME, annotations)


def resolve_effective_labels(
    pose_index: dict[str, Any],
    annotations: dict[str, Any],
    *,
    merge_map: dict[str, str] | None = None,
) -> list[dict[str, Any]]:
    """Compute effective 1~2 Emoji label for every unique Haruya sticker (override > template)."""
    tpl_labels = annotations.get("template_labels") or {}
    overrides = annotations.get("sticker_overrides") or {}
    cluster_rev = annotations.get("cluster_reviewed") or {}

    resolved: list[dict[str, Any]] = []
    for sid_str, srec in sorted(pose_index["stickers"].items(), key=lambda kv: int(kv[0])):
        tid = str(srec["template_id"])
        ov = overrides.get(sid_str)
        tpl = tpl_labels.get(tid) or {}

        excluded = bool(ov.get("excluded", False)) if ov else False
        note = ""
        if ov is not None:
            emojis = normalize_sticker_emojis(
                ov.get("emojis"),
                max_count=MAX_EMOJIS_PER_STICKER,
                merge_map=merge_map,
            )
            source = "excluded" if excluded else "override"
            note = str(ov.get("note") or "")
            reviewed = True
        elif tpl.get("emojis"):
            emojis = normalize_sticker_emojis(
                tpl.get("emojis"),
                max_count=MAX_EMOJIS_PER_STICKER,
                merge_map=merge_map,
            )
            source = "template"
            note = str(tpl.get("note") or "")
            reviewed = bool(cluster_rev.get(tid, False))
        else:
            emojis = []
            source = "unlabeled"
            reviewed = False

        resolved.append(
            {
                "sticker_id": int(srec["sticker_id"]),
                "character_name": srec["character_name"],
                "version": srec["version"],
                "template_id": tid,
                "matched_pose_seed": int(srec["matched_pose_seed"]),
                "confidence": float(srec["confidence"]),
                "raw_score": float(srec["raw_score"]),
                "n_frames": int(srec["n_frames"]),
                "webm_path": srec["webm_path"],
                "gif_path": srec["gif_path"],
                "emoji_list": emojis,
                "label_source": source,
                "excluded": excluded,
                "reviewed": reviewed,
                "note": note,
            }
        )
    return resolved


def compute_progress_stats(
    pose_index: dict[str, Any],
    annotations: dict[str, Any],
    *,
    min_samples: int = DEFAULT_MIN_EMOJI_SAMPLES,
) -> dict[str, Any]:
    """Compute live template labeling progress, sticker coverage, and emoji frequency summary."""
    tpl_labels = annotations.get("template_labels") or {}
    cluster_rev = annotations.get("cluster_reviewed") or {}
    templates = pose_index["templates"]

    labeled_templates = sum(
        1 for t in templates if normalize_sticker_emojis((tpl_labels.get(t["template_id"]) or {}).get("emojis"))
    )
    reviewed_clusters = sum(1 for t in templates if cluster_rev.get(t["template_id"]))

    resolved = resolve_effective_labels(pose_index, annotations)
    labeled_stickers = [r for r in resolved if not r["excluded"] and r["emoji_list"]]
    excluded_stickers = [r for r in resolved if r["excluded"]]
    override_stickers = [r for r in resolved if r["label_source"] == "override"]
    unlabeled_special = [
        r for r in resolved
        if r["template_id"] in (SPECIAL_IMITATION_TID, SPECIAL_CUSTOM_TID)
        and not r["excluded"]
        and not r["emoji_list"]
    ]
    low_conf_unreviewed = [
        r for r in resolved
        if r["template_id"] not in (SPECIAL_IMITATION_TID, SPECIAL_CUSTOM_TID)
        and r["confidence"] < LOW_CONF_THRESHOLD
        and not r["excluded"]
        and r["label_source"] != "override"
        and not r["reviewed"]
    ]

    dist = analyze_emoji_distribution(
        [r["emoji_list"] for r in labeled_stickers],
        min_samples=min_samples,
        custom_entries=annotations.get("custom_palette_emojis"),
    )
    return {
        "total_templates": len(templates),
        "labeled_templates": labeled_templates,
        "reviewed_clusters": reviewed_clusters,
        "total_stickers": len(resolved),
        "labeled_stickers": len(labeled_stickers),
        "excluded_stickers": len(excluded_stickers),
        "override_stickers": len(override_stickers),
        "unlabeled_stickers": len(resolved) - len(labeled_stickers) - len(excluded_stickers),
        "unlabeled_special_count": len(unlabeled_special),
        "low_conf_unreviewed_count": len(low_conf_unreviewed),
        "propagated_at": annotations.get("propagated_at") or "",
        "vocab_summary": dist,
    }


def apply_synonym_merge_in_place(
    annotations: dict[str, Any],
    source_emoji: str,
    target_emoji: str,
) -> dict[str, int]:
    """Merge a low-frequency or synonym emoji into target_emoji across all template & sticker labels."""
    src_list = normalize_sticker_emojis(source_emoji, max_count=1)
    dst_list = normalize_sticker_emojis(target_emoji, max_count=1)
    if not src_list or not dst_list or src_list[0] == dst_list[0]:
        raise ValueError("source_emoji and target_emoji must be two distinct valid Unicode emojis")
    merge_map = {src_list[0]: dst_list[0]}

    tpl_changed = 0
    for rec in (annotations.get("template_labels") or {}).values():
        old = list(rec.get("emojis") or [])
        new = normalize_sticker_emojis(old, max_count=MAX_EMOJIS_PER_STICKER, merge_map=merge_map)
        if new != old:
            rec["emojis"] = new
            rec["updated_at"] = _now_iso()
            tpl_changed += 1

    ov_changed = 0
    for rec in (annotations.get("sticker_overrides") or {}).values():
        old = list(rec.get("emojis") or [])
        new = normalize_sticker_emojis(old, max_count=MAX_EMOJIS_PER_STICKER, merge_map=merge_map)
        if new != old:
            rec["emojis"] = new
            rec["updated_at"] = _now_iso()
            ov_changed += 1

    return {"templates_updated": tpl_changed, "overrides_updated": ov_changed}


def export_clean_labels_and_lock_vocab(
    pose_index: dict[str, Any],
    annotations: dict[str, Any],
    *,
    work_dir: Path = DEFAULT_DATASET_WORK_DIR,
    db_path: Path | None = CATALOG_DB,
    min_samples: int = DEFAULT_MIN_EMOJI_SAMPLES,
    include_below_min: bool = False,
    sync_db: bool = True,
) -> dict[str, Any]:
    """Lock final closed Emoji vocabulary, write clean visual-only JSONL, and optionally sync SQLite."""
    resolved = resolve_effective_labels(pose_index, annotations)
    custom_entries = annotations.get("custom_palette_emojis") or []

    active_labeled = [r for r in resolved if not r["excluded"] and r["emoji_list"]]
    vocab_path = work_dir / LOCKED_VOCAB_FILENAME
    vocab_payload = save_locked_vocab(
        vocab_path,
        sticker_emoji_lists=[r["emoji_list"] for r in active_labeled],
        min_samples=min_samples,
        include_below_min=include_below_min,
        custom_entries=custom_entries,
    )
    allowed_emojis = {c["emoji"] for c in vocab_payload["classes"]}

    jsonl_path = work_dir / CLEAN_LABELS_FILENAME
    jsonl_path.parent.mkdir(parents=True, exist_ok=True)
    exported_count = 0
    dropped_low_freq = 0
    with jsonl_path.open("w", encoding="utf-8") as fh:
        for r in active_labeled:
            filtered_ems = [em for em in r["emoji_list"] if em in allowed_emojis]
            if not filtered_ems:
                dropped_low_freq += 1
                continue
            record = {
                "sticker_id": r["sticker_id"],
                "character_name": r["character_name"],
                "version": r["version"],
                "template_id": r["template_id"],
                "matched_pose_seed": r["matched_pose_seed"],
                "confidence": r["confidence"],
                "raw_score": r["raw_score"],
                "n_frames": r["n_frames"],
                "webm_path": r["webm_path"],
                "gif_path": r["gif_path"],
                "emoji_list": filtered_ems,
                "keywords": keywords_for_emojis(filtered_ems, custom_entries=custom_entries),
                "label_source": r["label_source"],
                "reviewed": r["reviewed"],
            }
            fh.write(json.dumps(record, ensure_ascii=False) + "\n")
            exported_count += 1

    db_synced = 0
    if sync_db and db_path is not None:
        conn: sqlite3.Connection = connect_tags_db(db_path)
        try:
            for r in resolved:
                if not r["excluded"] and not r["emoji_list"]:
                    continue
                filtered_ems = [em for em in r["emoji_list"] if em in allowed_emojis] if not r["excluded"] else []
                if not r["excluded"] and not filtered_ems:
                    continue
                media_path = Path(r["webm_path"] or r["gif_path"])
                item_key = make_item_key(int(r["sticker_id"]), media_path)
                kws = keywords_for_emojis(filtered_ems, custom_entries=custom_entries)
                cap = label_summary_for_emojis(filtered_ems, custom_entries=custom_entries)
                upsert_sticker_tag(
                    conn,
                    item_key=item_key,
                    sticker_id=int(r["sticker_id"]),
                    webm_path=media_path,
                    ai_emoji_list=filtered_ems,
                    ai_keywords=kws,
                    ai_caption=cap,
                    emoji_list=filtered_ems,
                    keywords=kws,
                    caption=cap,
                    tagger_provider="haruya_template_human",
                    tagger_model="template_anchor_v1",
                    reviewed=bool(r["reviewed"] or r["label_source"] == "override"),
                    excluded=bool(r["excluded"]),
                )
                db_synced += 1
            conn.commit()
        finally:
            conn.close()

    return {
        "ok": True,
        "vocab_path": str(vocab_path),
        "jsonl_path": str(jsonl_path),
        "num_classes": vocab_payload["num_classes"],
        "exported_stickers": exported_count,
        "dropped_low_freq_only": dropped_low_freq,
        "db_synced_rows": db_synced,
        "palette_size": len(palette_as_dicts(custom_entries)),
    }
