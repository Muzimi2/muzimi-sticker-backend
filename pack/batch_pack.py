"""Stage 3 production CLI: ground-truth alignment, deterministic batch pack planning,
dry-run/resumable Bot API upload sync, and standalone read-only overview generation.

Follows ADR-0006:
- 100% CLI-automated production path (no mandatory manual review gate).
- Strict single-character, single-artist packs grouped by (character, variant, version).
- Title format: `{角色}[·{形态}] {版本} @muzimi2`
- Short name: `{角色英文}[_{形态}][_{版本}][_vN]_by_<bot>` (artist slug added only on collision).
- Default animated first-sticker cover (`upload_thumbnail=False`) with emotion-group ordering.
- Sibling `.../pack/[<variant>/]manifest.json` lightweight output (skipping keyframes/preview by default).
"""

from __future__ import annotations

import argparse
from collections import defaultdict
import csv
import hashlib
import json
import os
from pathlib import Path
import tempfile
from typing import Any

from rich.console import Console
from rich.table import Table

from pack.db import (
    connect_pack_db,
    get_pack_item_map,
    make_item_key,
    query_packable_stickers,
    upsert_sticker_tag,
)
from shared.env import load_dotenv
from shared.keyframes import extract_keyframe_strip
from pack.naming import (
    DEFAULT_CHANNEL_TAG,
    VariantInfo,
    build_channel_pack_slug,
    build_channel_pack_title,
    enrich_keywords_with_character,
    format_versions_display_and_slug,
    pack_version_bundles,
    resolve_group_variants,
    sort_pack_items_by_emotion,
)
from pack.schema import (
    DEFAULT_FALLBACK_EMOJI,
    MANIFEST_SCHEMA_VERSION,
    active_manifest_items,
    load_manifest,
    normalize_emoji_list,
    normalize_keywords,
    plan_pack_volumes,
    sanitize_pack_slug,
    save_manifest,
)
from shared.tg_client import TelegramStickerBotClient
from pack.upload_tg import sync_manifest_to_telegram
from pack.vlm import BaseVlmTagger, create_tagger_from_env
from shared.paths import CATALOG_DB, LIBRARY_ROOT, sanitize_path_segment
from tagger.vocab import label_summary_for_emojis

console = Console()

DEFAULT_HARUYA_GT_JSONL = LIBRARY_ROOT / "_inbox" / "emoji_dataset" / "haruya_clean_labels.jsonl"
DEFAULT_PACKS_CSV = LIBRARY_ROOT / "tg_packs_index.csv"


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def restore_haruya_ground_truth(
    db_path: Path = CATALOG_DB,
    labels_jsonl_path: Path = DEFAULT_HARUYA_GT_JSONL,
    *,
    overwrite_reviewed: bool = False,
) -> dict[str, int]:
    """Align `sticker_tags` in catalog.sqlite to clean `haruya_clean_labels.jsonl` ground truth.

    Restores any Haruya rows that were overwritten by demo/local inference (e.g. Flandre 113)
    while preserving explicit `reviewed=1` human overrides unless `overwrite_reviewed=True`.
    """
    if not labels_jsonl_path.is_file():
        raise FileNotFoundError(f"Haruya clean labels file not found: {labels_jsonl_path}")

    conn = connect_pack_db(db_path)
    stats = {"total": 0, "updated": 0, "skipped_same": 0, "skipped_reviewed": 0, "missing_webm": 0}
    try:
        with labels_jsonl_path.open("r", encoding="utf-8") as fh:
            for line in fh:
                line = line.strip()
                if not line:
                    continue
                rec = json.loads(line)
                stats["total"] += 1
                sid = int(rec["sticker_id"])
                item_key = make_item_key(sid, Path(str(rec.get("webm_path") or "")))
                webm_path = Path(str(rec.get("webm_path") or ""))
                if not webm_path.is_file():
                    stats["missing_webm"] += 1
                    continue

                gt_emojis = normalize_emoji_list(rec.get("emoji_list"), max_count=2, fallback=DEFAULT_FALLBACK_EMOJI)
                gt_keywords = normalize_keywords(rec.get("keywords") or [])
                gt_caption = label_summary_for_emojis(gt_emojis)
                gt_reviewed = bool(rec.get("reviewed", False))

                existing = conn.execute(
                    "SELECT emoji_list, keywords, tagger_provider, reviewed, excluded FROM sticker_tags WHERE item_key = ?",
                    (item_key,),
                ).fetchone()

                if existing is not None:
                    ex_reviewed = bool(existing["reviewed"])
                    if ex_reviewed and not overwrite_reviewed:
                        stats["skipped_reviewed"] += 1
                        continue
                    ex_em = normalize_emoji_list(json.loads(existing["emoji_list"] or "[]"))
                    ex_kw = normalize_keywords(json.loads(existing["keywords"] or "[]"))
                    if (
                        existing["tagger_provider"] == "haruya_template_human"
                        and ex_em == gt_emojis
                        and ex_kw == gt_keywords
                    ):
                        stats["skipped_same"] += 1
                        continue

                upsert_sticker_tag(
                    conn,
                    item_key=item_key,
                    sticker_id=sid,
                    webm_path=webm_path,
                    ai_emoji_list=gt_emojis,
                    ai_keywords=gt_keywords,
                    ai_caption=gt_caption,
                    emoji_list=gt_emojis,
                    keywords=gt_keywords,
                    caption=gt_caption,
                    tagger_provider="haruya_template_human",
                    tagger_model="template_anchor_v1",
                    reviewed=gt_reviewed,
                    excluded=bool(existing["excluded"]) if existing is not None else False,
                )
                stats["updated"] += 1
        conn.commit()
    finally:
        conn.close()
    return stats


WORKFLOW_PACK_SLUG_MAX_LEN = 20


def build_workflow_pack_slug(
    base_slug: str,
    namespace: str,
    rows: list[dict[str, Any]],
) -> str:
    """Build a deterministic, Telegram-safe pack slug scoped to a workflow and sticker set.

    The readable part is bounded so the trailing 12-hex identity token survives
    `_by_<bot_username>` / `_vN` suffixing under Telegram's 64-character pack-name limit.
    Same batch + same sticker set -> stable slug for retries; different batch or different
    sticker set -> different slug, preventing draft/manifest/short-name collisions.
    """
    item_keys: list[str] = []
    for row in rows:
        sid = row.get("sticker_id")
        if sid is not None:
            item_keys.append(f"sid:{int(sid)}")
        else:
            item_keys.append(f"key:{row.get('item_key') or row.get('webm_path')}")
    canonical = json.dumps(
        {
            "namespace": str(namespace),
            "base_slug": str(base_slug),
            "items": sorted(set(item_keys)),
        },
        ensure_ascii=True,
        separators=(",", ":"),
        sort_keys=True,
    )
    token = hashlib.sha256(canonical.encode("utf-8")).hexdigest()[:12]
    readable = sanitize_pack_slug(str(base_slug), fallback="wf")
    max_readable = max(1, WORKFLOW_PACK_SLUG_MAX_LEN - 1 - len(token))
    readable = readable[:max_readable].rstrip("_") or "wf"
    return sanitize_pack_slug(f"{readable}_{token}", fallback=f"wf_{token}")


def _derive_manifest_path(
    webm_paths: list[Path],
    *,
    variant: VariantInfo,
    bundle_slug: str = "",
    multi_version: bool = False,
) -> Path:
    """Derive sibling `.../pack/[<subdir>/]manifest.json` path without moving raw/webm assets.

    - Single-version or versionless packs keep `.../pack/[<variant>/]manifest.json`.
    - Combined multi-version packs (e.g. A+B版, DLC02+圣诞+快餐) live at the artist root:
      `.../<artist>/pack/[<variant>_]<bundle_slug>/manifest.json`.
    """
    parent_dirs = {p.resolve().parent for p in webm_paths}
    if multi_version or len(parent_dirs) > 1:
        version_roots = [
            (d.parent if d.name.lower() == "webm" else d)
            for d in parent_dirs
        ]
        common_root = Path(os.path.commonpath([str(r) for r in version_roots]))
        # If common_root is still a single version dir, step up only when multi_version
        if common_root.name.lower() == "webm":
            common_root = common_root.parent
        pack_base = common_root / "pack"
        parts = []
        if variant.label:
            parts.append(sanitize_path_segment(variant.label, fallback=variant.slug or "variant"))
        if bundle_slug:
            parts.append(sanitize_path_segment(bundle_slug, fallback="bundle"))
        folder = "_".join(parts) if parts else "bundle"
        return pack_base / folder / "manifest.json"

    first_parent = webm_paths[0].resolve().parent
    pack_base = (first_parent.parent / "pack") if first_parent.name.lower() == "webm" else (first_parent / "pack")
    if variant.label:
        safe_var = sanitize_path_segment(variant.label, fallback=variant.slug or "variant")
        return pack_base / safe_var / "manifest.json"
    return pack_base / "manifest.json"


def _resolve_unique_slugs(pack_specs: list[dict[str, Any]], reserved_slugs: set[str] | None = None) -> None:
    """Assign collision-free `base_slug` to every pack spec, adding artist slug only on collision."""
    used: set[str] = set(reserved_slugs or set())
    raw_groups: dict[str, list[dict[str, Any]]] = defaultdict(list)

    for spec in pack_specs:
        slug = build_channel_pack_slug(
            spec["character_name"],
            variant_slug=spec["variant_slug"],
            version=spec["version"],
            versions=spec.get("versions"),
            artist_name=spec["artist_name"],
            include_artist=False,
        )
        spec["base_slug"] = slug
        raw_groups[slug].append(spec)

    # First pass: resolve cross-artist collisions by appending artist slug
    for slug, colliding in raw_groups.items():
        distinct_artists = {s["artist_name"] for s in colliding}
        if (len(colliding) > 1 and len(distinct_artists) > 1) or slug in used:
            for spec in colliding:
                spec["base_slug"] = build_channel_pack_slug(
                    spec["character_name"],
                    variant_slug=spec["variant_slug"],
                    version=spec["version"],
                    versions=spec.get("versions"),
                    artist_name=spec["artist_name"],
                    include_artist=True,
                )

    # Second pass: deterministic numeric suffix (e.g., two pure-theme packs for same character)
    seen: set[str] = set(used)
    for spec in pack_specs:
        candidate = spec["base_slug"]
        if candidate not in seen:
            seen.add(candidate)
            continue
        suffix = 2
        while f"{candidate}_{suffix}" in seen:
            suffix += 1
        final_slug = sanitize_pack_slug(f"{candidate}_{suffix}")
        spec["base_slug"] = final_slug
        seen.add(final_slug)


def _dedupe_bundle_titles_and_paths(pack_specs: list[dict[str, Any]]) -> None:
    """Ensure identical combined titles/manifest paths within the same artist get clean 1/2 suffixes."""
    by_artist_title: dict[tuple[str, str], list[dict[str, Any]]] = defaultdict(list)
    for spec in pack_specs:
        by_artist_title[(spec["artist_name"], spec["title"])].append(spec)
    for (_art, _title), group in by_artist_title.items():
        if len(group) <= 1:
            continue
        for idx, spec in enumerate(group, start=1):
            base_ver = spec["version"]
            new_ver = f"{base_ver}{idx}" if base_ver else f"Vol.{idx}"
            spec["version"] = new_ver
            spec["title"] = build_channel_pack_title(
                spec["character_name"],
                variant=spec["variant"],
                version=new_ver,
                channel_tag=spec["channel_tag"],
            )

    seen_paths: set[Path] = set()
    for spec in pack_specs:
        mpath: Path = spec["manifest_path"]
        if mpath not in seen_paths:
            seen_paths.add(mpath)
            continue
        idx = 2
        while True:
            cand = mpath.parent.parent / f"{mpath.parent.name}_{idx}" / mpath.name
            if cand not in seen_paths:
                spec["manifest_path"] = cand
                seen_paths.add(cand)
                break
            idx += 1


def plan_batch_packs(
    *,
    db_path: Path = CATALOG_DB,
    artist: str | None = None,
    character: str | None = None,
    versions: list[str] | None = None,
    work_minor: str | None = None,
    sticker_ids: list[int] | None = None,
    manifest_namespace: str | None = None,
    bot_username: str | None = None,
    channel_tag: str = DEFAULT_CHANNEL_TAG,
    auto_tag: bool = False,
    tagger: BaseVlmTagger | None = None,
    dry_run: bool = False,
    clean_stale: bool = False,
    library_root: Path | None = None,
) -> dict[str, Any]:
    """Deterministically group converted WebMs into packs (pairwise core versions + atomic themes) and emit manifests."""
    conn = connect_pack_db(db_path)
    try:
        rows = query_packable_stickers(
            conn,
            artist=artist,
            character=character,
            versions=versions,
            work_minor=work_minor,
            sticker_ids=sticker_ids,
        )
        if not rows:
            return {"packs": [], "stats": {"packs": 0, "stickers": 0, "auto_tagged": 0, "missing_tags": 0, "cleaned_stale": 0}}

        effective_bot = (bot_username or os.environ.get("TG_BOT_USERNAME") or "").strip().lstrip("@")

        # Step 1: Resolve per-version variants cleanly within each (artist, character, version)
        coarse_groups: dict[tuple[str, str, str], list[dict[str, Any]]] = defaultdict(list)
        for row in rows:
            key = (
                str(row.get("artist_name") or ""),
                str(row.get("character_name") or ""),
                str(row.get("version") or ""),
            )
            coarse_groups[key].append(row)

        # Step 2: Regroup by (artist, character, variant) -> {version: rows}
        by_char_variant: dict[tuple[str, str, VariantInfo], dict[str, list[dict[str, Any]]]] = defaultdict(
            lambda: defaultdict(list)
        )
        for (art, char, ver), grp_rows in sorted(coarse_groups.items()):
            var_map = resolve_group_variants(grp_rows)
            for idx, r in enumerate(grp_rows):
                variant = var_map[idx]
                by_char_variant[(art, char, variant)][ver].append(r)

        # Step 3: Apply pairwise core-version + atomic-theme bundling per (artist, character, variant)
        pack_specs: list[dict[str, Any]] = []
        for (art, char, variant), ver_map in sorted(
            by_char_variant.items(),
            key=lambda kv: (kv[0][0], kv[0][1], kv[0][2].label != "", kv[0][2].label),
        ):
            bundles = pack_version_bundles(ver_map)
            for bundle in bundles:
                b_rows = bundle["rows"]
                webm_paths = [Path(str(r["webm_path"])).resolve() for r in b_rows if Path(str(r["webm_path"])).is_file()]
                if not webm_paths:
                    continue
                b_versions = [v for v in bundle["versions"] if v]
                ver_disp, ver_slug = format_versions_display_and_slug(b_versions)
                multi_ver = len(b_versions) > 1
                manifest_path = _derive_manifest_path(
                    webm_paths,
                    variant=variant,
                    bundle_slug=ver_slug,
                    multi_version=multi_ver,
                )
                pack_title = build_channel_pack_title(
                    char,
                    variant=variant.label,
                    versions=b_versions if b_versions else None,
                    channel_tag=channel_tag,
                )
                pack_specs.append(
                    {
                        "artist_name": art,
                        "character_name": char,
                        "variant": variant.label,
                        "variant_slug": variant.slug,
                        "version": ver_disp if multi_ver else (b_versions[0] if b_versions else ""),
                        "versions": b_versions,
                        "channel_tag": channel_tag,
                        "title": pack_title,
                        "manifest_path": manifest_path,
                        "rows": b_rows,
                    }
                )

        _dedupe_bundle_titles_and_paths(pack_specs)
        _resolve_unique_slugs(pack_specs)
        if manifest_namespace:
            # Scope pack identity + manifest path to the workflow and exact sticker set.
            # Keep the required `manifest.json` leaf name for publish/sync guards, and
            # nest under the unique base_slug so discovery/lookup/preview paths never merge.
            raw_namespace = str(manifest_namespace)
            safe_namespace = sanitize_path_segment(raw_namespace, fallback="workflow")
            for spec in pack_specs:
                spec["base_slug"] = build_workflow_pack_slug(
                    spec["base_slug"], raw_namespace, spec["rows"]
                )
                spec["manifest_path"] = (
                    spec["manifest_path"].parent
                    / safe_namespace
                    / spec["base_slug"]
                    / spec["manifest_path"].name
                )

        stats = {"packs": 0, "stickers": 0, "auto_tagged": 0, "missing_tags": 0, "cleaned_stale": 0}
        emitted: list[dict[str, Any]] = []
        planned_manifest_paths = {spec["manifest_path"].resolve() for spec in pack_specs}

        # Optional safe cleanup of stale manifests for the planned (artist, character) pairs
        if clean_stale and not dry_run:
            scan_root = library_root or (db_path.resolve().parent if db_path.resolve().parent.exists() else LIBRARY_ROOT)
            planned_scopes = {(spec["artist_name"], spec["character_name"]) for spec in pack_specs}
            for old_mpath in discover_pack_manifests(scan_root, artist=artist, character=character):
                if old_mpath.resolve() in planned_manifest_paths:
                    continue
                try:
                    old_cfg = load_manifest(old_mpath).get("pack") or {}
                except Exception:
                    continue
                scope = (str(old_cfg.get("artist_name") or ""), str(old_cfg.get("character_name") or ""))
                if scope in planned_scopes:
                    old_mpath.unlink(missing_ok=True)
                    stats["cleaned_stale"] += 1

        for spec in pack_specs:
            manifest_path: Path = spec["manifest_path"]
            existing_manifest = load_manifest(manifest_path) if manifest_path.is_file() else {}
            existing_pack = existing_manifest.get("pack") or {}
            existing_items_by_key = {
                str(it["item_key"]): it for it in existing_manifest.get("items", []) if it.get("item_key")
            }

            items: list[dict[str, Any]] = []
            for row in spec["rows"]:
                webm_path = Path(str(row["webm_path"])).resolve()
                if not webm_path.is_file():
                    continue
                sid = int(row["sticker_id"]) if row.get("sticker_id") is not None else None
                item_key = make_item_key(sid, webm_path)
                prev_item = existing_items_by_key.get(item_key) or {}

                db_emojis = normalize_emoji_list(json.loads(row.get("tag_emoji_list") or "[]")) if row.get("tag_emoji_list") else []
                db_keywords = normalize_keywords(json.loads(row.get("tag_keywords") or "[]")) if row.get("tag_keywords") else []
                db_caption = str(row.get("tag_caption") or "")
                db_provider = str(row.get("tagger_provider") or "")
                db_model = str(row.get("tagger_model") or "")
                db_reviewed = bool(row.get("tag_reviewed") or False)
                db_excluded = bool(row.get("tag_excluded") or prev_item.get("excluded") or False)
                ai_emojis = normalize_emoji_list(json.loads(row.get("ai_emoji_list") or "[]")) if row.get("ai_emoji_list") else list(db_emojis)
                ai_keywords = normalize_keywords(json.loads(row.get("ai_keywords") or "[]")) if row.get("ai_keywords") else list(db_keywords)
                ai_caption = str(row.get("ai_caption") or db_caption)

                if not db_emojis:
                    if auto_tag and tagger is not None and not dry_run:
                        with tempfile.TemporaryDirectory(prefix="batch_kf_") as tmp_dir:
                            kf_tmp = Path(tmp_dir) / f"{webm_path.stem}.jpg"
                            extract_keyframe_strip(webm_path, kf_tmp, num_frames=4, tile_size=256)
                            tag_res = tagger.tag_sticker(
                                kf_tmp,
                                {
                                    "character_name": spec["character_name"],
                                    "version": spec["version"],
                                    "stem": webm_path.stem,
                                },
                            )
                        db_emojis = tag_res.emoji_list
                        db_keywords = tag_res.keywords
                        db_caption = tag_res.caption
                        ai_emojis = list(tag_res.emoji_list)
                        ai_keywords = list(tag_res.keywords)
                        ai_caption = tag_res.caption
                        db_provider = tag_res.provider
                        db_model = tag_res.model
                        db_reviewed = False
                        upsert_sticker_tag(
                            conn,
                            item_key=item_key,
                            sticker_id=sid,
                            webm_path=webm_path,
                            ai_emoji_list=ai_emojis,
                            ai_keywords=ai_keywords,
                            ai_caption=ai_caption,
                            emoji_list=db_emojis,
                            keywords=db_keywords,
                            caption=db_caption,
                            tagger_provider=db_provider,
                            tagger_model=db_model,
                            reviewed=False,
                            excluded=db_excluded,
                        )
                        stats["auto_tagged"] += 1
                    else:
                        stats["missing_tags"] += 1
                        db_emojis = [DEFAULT_FALLBACK_EMOJI]
                        ai_emojis = [DEFAULT_FALLBACK_EMOJI]

                enriched_keywords = enrich_keywords_with_character(db_keywords, spec["character_name"])
                webm_sha = str(prev_item.get("webm_sha256") or "") if prev_item.get("webm_path") == str(webm_path) else ""
                if not webm_sha and not dry_run:
                    webm_sha = _sha256_file(webm_path)

                items.append(
                    {
                        "order": 0,
                        "item_key": item_key,
                        "sticker_id": sid,
                        "character_name": spec["character_name"],
                        "artist_name": spec["artist_name"],
                        "variant": spec["variant"],
                        "version": str(row.get("version") or spec["version"]),
                        "action_desc": str(row.get("action_desc") or ""),
                        "webm_path": str(webm_path),
                        "webm_sha256": webm_sha,
                        "webm_size": int(row.get("webm_size") or webm_path.stat().st_size),
                        "duration_s": float(row.get("duration_s") or 0.0),
                        "keyframes_path": str(prev_item.get("keyframes_path") or ""),
                        "emoji_list": db_emojis,
                        "keywords": enriched_keywords,
                        "caption": db_caption,
                        "ai_emoji_list": ai_emojis,
                        "ai_keywords": ai_keywords,
                        "ai_caption": ai_caption,
                        "tagger_provider": db_provider,
                        "tagger_model": db_model,
                        "reviewed": db_reviewed,
                        "excluded": db_excluded,
                    }
                )

            ordered_items = sort_pack_items_by_emotion(items)
            final_bot = effective_bot or str(existing_pack.get("bot_username") or "")
            manifest = {
                "schema_version": MANIFEST_SCHEMA_VERSION,
                "pack": {
                    "title": spec["title"],
                    "base_slug": spec["base_slug"],
                    "bot_username": final_bot,
                    "artist_name": spec["artist_name"],
                    "character_name": spec["character_name"],
                    "variant": spec["variant"],
                    "variant_slug": spec["variant_slug"],
                    "version": spec["version"],
                    "versions": spec.get("versions") or ([spec["version"]] if spec["version"] else []),
                    "channel_tag": channel_tag,
                    "cover_item_key": ordered_items[0]["item_key"] if ordered_items else "",
                    "volumes": existing_pack.get("volumes") or [],
                },
                "items": ordered_items,
            }

            volumes = plan_pack_volumes(manifest, bot_username=final_bot or None)
            if not dry_run:
                save_manifest(manifest, manifest_path)

            stats["packs"] += 1
            stats["stickers"] += len(ordered_items)
            emitted.append(
                {
                    "title": spec["title"],
                    "base_slug": spec["base_slug"],
                    "artist_name": spec["artist_name"],
                    "character_name": spec["character_name"],
                    "variant": spec["variant"],
                    "version": spec["version"],
                    "versions": spec.get("versions") or ([spec["version"]] if spec["version"] else []),
                    "manifest_path": str(manifest_path),
                    "sticker_count": len(ordered_items),
                    "volumes": [
                        {
                            "volume_index": v["volume_index"],
                            "total_volumes": v["total_volumes"],
                            "title": v["title"],
                            "short_name": v["short_name"],
                            "pack_url": v["pack_url"],
                            "count": len(v["items"]),
                        }
                        for v in volumes
                    ],
                    "cover_emojis": ordered_items[0]["emoji_list"] if ordered_items else [],
                }
            )

        if not dry_run:
            conn.commit()
    finally:
        conn.close()

    return {"packs": emitted, "stats": stats}


def discover_pack_manifests(
    library_root: Path = LIBRARY_ROOT,
    *,
    artist: str | None = None,
    character: str | None = None,
    versions: list[str] | None = None,
    include_collections: bool = False,
) -> list[Path]:
    """Find planned pack manifests under `library/` matching optional metadata filters."""
    found: list[Path] = []
    if not library_root.is_dir():
        return found

    version_set = set(versions or [])
    for mpath in sorted(library_root.rglob("manifest.json")):
        rel_parts = mpath.relative_to(library_root).parts
        if any(part == "_inbox" for part in rel_parts):
            continue
        if not include_collections and any(part == "_collections" for part in rel_parts):
            continue
        try:
            manifest = load_manifest(mpath)
        except Exception:
            continue
        pack_cfg = manifest.get("pack") or {}
        if artist and str(pack_cfg.get("artist_name") or "") != artist:
            continue
        if character and str(pack_cfg.get("character_name") or "") != character:
            continue
        if version_set:
            pack_ver = str(pack_cfg.get("version") or "")
            pack_vers = [str(v) for v in (pack_cfg.get("versions") or [])]
            if pack_ver not in version_set and not any(v in version_set for v in pack_vers):
                continue
        found.append(mpath)
    return found


def collect_overview_records(
    *,
    library_root: Path = LIBRARY_ROOT,
    db_path: Path = CATALOG_DB,
    artist: str | None = None,
    character: str | None = None,
    versions: list[str] | None = None,
    include_collections: bool = False,
    bot_username: str | None = None,
) -> list[dict[str, Any]]:
    """Build merged read-only overview records from planned manifests + live SQLite `tg_packs` status."""
    manifests = discover_pack_manifests(
        library_root,
        artist=artist,
        character=character,
        versions=versions,
        include_collections=include_collections,
    )
    effective_bot = (bot_username or os.environ.get("TG_BOT_USERNAME") or "").strip().lstrip("@")
    conn = connect_pack_db(db_path)
    records: list[dict[str, Any]] = []
    try:
        tg_packs_by_name = {
            str(r["pack_name"]): dict(r)
            for r in conn.execute("SELECT * FROM tg_packs").fetchall()
        }
        for mpath in manifests:
            manifest = load_manifest(mpath)
            pack_cfg = manifest.get("pack") or {}
            bot = effective_bot or str(pack_cfg.get("bot_username") or "")
            volumes = plan_pack_volumes(manifest, bot_username=bot or None)
            retry_cmd = f'uv run python -m pack.upload_tg --manifest "{mpath}" --execute'

            for vol in volumes:
                vol_items = vol["items"]
                short_name = str(vol["short_name"] or "")
                db_pack = tg_packs_by_name.get(short_name) if short_name else None
                item_map = get_pack_item_map(conn, short_name) if short_name else {}

                uploaded_cnt = sum(1 for row in item_map.values() if row.get("status") == "uploaded")
                failed_rows = [row for row in item_map.values() if row.get("status") == "failed"]
                failed_cnt = len(failed_rows)
                errors = [
                    f"{row.get('item_key')}: {row.get('error_msg')}"
                    for row in failed_rows
                    if row.get("error_msg")
                ]

                if db_pack is not None:
                    status = str(db_pack.get("status") or "partial")
                    if failed_cnt > 0 and status == "synced":
                        status = "partial"
                else:
                    status = "planned"

                cover_item = vol_items[0] if vol_items else {}
                records.append(
                    {
                        "title": vol["title"],
                        "short_name": short_name,
                        "pack_url": vol["pack_url"] or (str(db_pack.get("pack_url") or "") if db_pack else ""),
                        "artist_name": str(pack_cfg.get("artist_name") or ""),
                        "character_name": str(pack_cfg.get("character_name") or ""),
                        "variant": str(pack_cfg.get("variant") or ""),
                        "version": str(pack_cfg.get("version") or ""),
                        "volume_index": int(vol["volume_index"]),
                        "total_volumes": int(vol["total_volumes"]),
                        "sticker_count": len(vol_items),
                        "uploaded_count": uploaded_cnt,
                        "failed_count": failed_cnt,
                        "status": status,
                        "cover_webm_path": str(cover_item.get("webm_path") or ""),
                        "cover_emojis": list(cover_item.get("emoji_list") or []),
                        "manifest_path": str(mpath),
                        "retry_cmd": retry_cmd,
                        "errors": errors,
                        "updated_at": str(db_pack.get("updated_at") or "") if db_pack else "",
                    }
                )
    finally:
        conn.close()
    return records


def write_packs_csv(records: list[dict[str, Any]], csv_path: Path) -> Path:
    """Export pack index & links CSV for downstream `draft/` consumption."""
    csv_path.parent.mkdir(parents=True, exist_ok=True)
    fieldnames = [
        "title",
        "short_name",
        "pack_url",
        "artist_name",
        "character_name",
        "variant",
        "version",
        "volume_index",
        "total_volumes",
        "sticker_count",
        "uploaded_count",
        "failed_count",
        "status",
        "manifest_path",
    ]
    tmp = csv_path.with_suffix(csv_path.suffix + ".tmp")
    with tmp.open("w", encoding="utf-8-sig", newline="") as fh:
        writer = csv.DictWriter(fh, fieldnames=fieldnames)
        writer.writeheader()
        for rec in records:
            writer.writerow({k: rec.get(k, "") for k in fieldnames})
    os.replace(tmp, csv_path)
    return csv_path


def sync_batch_packs(
    manifests: list[Path],
    *,
    client: TelegramStickerBotClient | None,
    owner_user_id: int | None,
    bot_username: str | None = None,
    db_path: Path = CATALOG_DB,
    execute: bool = False,
    sync_updates: bool = False,
    upload_thumbnail: bool = False,
    skip_ffprobe: bool = False,
) -> dict[str, Any]:
    """Batch dry-run validate or resumable-upload multiple manifests with global slug collision check."""
    effective_bot = (bot_username or os.environ.get("TG_BOT_USERNAME") or "").strip().lstrip("@")
    if not effective_bot and client is not None:
        me = client.get_me()
        effective_bot = str(me.get("username") or "").strip().lstrip("@")

    # Pre-check global short_name uniqueness across the entire batch before touching Telegram API
    seen_short_names: dict[str, Path] = {}
    collision_errors: list[str] = []
    for mpath in manifests:
        manifest = load_manifest(mpath)
        vols = plan_pack_volumes(manifest, bot_username=effective_bot or None)
        for v in vols:
            sn = str(v["short_name"] or "")
            if not sn:
                continue
            if sn in seen_short_names:
                collision_errors.append(f"Duplicate Telegram short_name {sn!r}: {seen_short_names[sn]} vs {mpath}")
            else:
                seen_short_names[sn] = mpath

    if collision_errors:
        return {
            "ok": False,
            "mode": "execute" if execute else "dry_run",
            "errors": collision_errors,
            "results": [],
        }

    results: list[dict[str, Any]] = []
    all_ok = True
    total = len(manifests)
    for idx, mpath in enumerate(manifests, start=1):
        res = sync_manifest_to_telegram(
            mpath,
            client=client,
            owner_user_id=owner_user_id,
            bot_username=effective_bot or None,
            db_path=db_path,
            execute=execute,
            sync_updates=sync_updates,
            upload_thumbnail=upload_thumbnail,
            require_reviewed=False,
            skip_ffprobe=skip_ffprobe,
        )
        res["manifest_path"] = str(mpath)
        results.append(res)
        if not res["ok"]:
            all_ok = False
        if execute:
            vol_summary = ", ".join(
                f"{v['short_name']}(up={v['uploaded']},skip={v['skipped']},fail={v['failed']})"
                for v in res.get("volumes", [])
            )
            print(f"[batch-sync] {idx}/{total} ok={res['ok']} {vol_summary}", flush=True)

    return {
        "ok": all_ok,
        "mode": "execute" if execute else "dry_run",
        "bot_username": effective_bot,
        "errors": [],
        "results": results,
    }


def _build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        description="Stage 3 production CLI: ground-truth alignment, batch pack planning, Bot API sync & read-only overview."
    )
    sub = p.add_subparsers(dest="cmd", required=True)

    p_gt = sub.add_parser("restore-haruya-gt", help="Restore Haruya human template ground truth into catalog.sqlite")
    p_gt.add_argument("--jsonl", default=str(DEFAULT_HARUYA_GT_JSONL), help="Path to haruya_clean_labels.jsonl")
    p_gt.add_argument("--db", default=str(CATALOG_DB), help="Path to catalog.sqlite")
    p_gt.add_argument("--overwrite-reviewed", action="store_true", help="Also overwrite rows already marked reviewed=1")

    p_plan = sub.add_parser("plan", help="Deterministically plan packs by (character, variant, version) and emit manifests")
    p_plan.add_argument("--artist", help="Filter by artist_name")
    p_plan.add_argument("--character", help="Filter by character_name")
    p_plan.add_argument("--version", action="append", dest="versions", help="Filter by version (repeatable)")
    p_plan.add_argument("--work-minor", help="Filter by work_minor")
    p_plan.add_argument("--sticker-ids", help="Comma-separated sticker IDs")
    p_plan.add_argument("--bot-username", help="Bot username override for link preview")
    p_plan.add_argument("--channel-tag", default=DEFAULT_CHANNEL_TAG, help="Trailing channel tag in pack title (default @muzimi2)")
    p_plan.add_argument("--auto-tag", action="store_true", help="Auto-tag untagged stickers via --provider")
    p_plan.add_argument("--provider", default="local", help="Tagger provider when --auto-tag is enabled (default local)")
    p_plan.add_argument("--model", help="Override tagger model or local bundle directory")
    p_plan.add_argument("--clean-stale", action="store_true", help="Remove stale manifests for planned (artist, character) scopes")
    p_plan.add_argument("--dry-run", action="store_true", help="Preview plan table without writing manifests")
    p_plan.add_argument("--db", default=str(CATALOG_DB), help="Path to catalog.sqlite")

    p_sync = sub.add_parser("sync", help="Dry-run validate or execute resumable Bot API upload across planned manifests")
    p_sync.add_argument("--artist", help="Filter planned manifests by artist_name")
    p_sync.add_argument("--character", help="Filter planned manifests by character_name")
    p_sync.add_argument("--version", action="append", dest="versions", help="Filter planned manifests by version")
    p_sync.add_argument("--manifest", action="append", dest="manifests", help="Explicit manifest.json path(s)")
    p_sync.add_argument("--include-collections", action="store_true", help="Include library/_collections manifests")
    p_sync.add_argument("--execute", action="store_true", help="Call Telegram Bot API write endpoints (default is dry-run)")
    p_sync.add_argument("--dry-run", action="store_true", help="Explicit dry-run flag (default behavior)")
    p_sync.add_argument("--sync", action="store_true", help="Sync Emoji/keyword updates & excluded deletions on existing packs")
    p_sync.add_argument("--static-thumbnail", action="store_true", help="Upload 100x100 static WebP thumbnail (default uses animated 1st sticker)")
    p_sync.add_argument("--skip-ffprobe", action="store_true", help="Skip ffprobe compliance check (not recommended)")
    p_sync.add_argument("--bot-username", help="Bot username override")
    p_sync.add_argument("--owner-user-id", type=int, help="Numeric Telegram user ID override")
    p_sync.add_argument("--csv-out", default=str(DEFAULT_PACKS_CSV), help="Path to write packs CSV index")
    p_sync.add_argument("--db", default=str(CATALOG_DB), help="Path to catalog.sqlite")

    p_ov = sub.add_parser("overview", help="Export CSV index & terminal summary for all packs")
    p_ov.add_argument("--artist", help="Filter by artist_name")
    p_ov.add_argument("--character", help="Filter by character_name")
    p_ov.add_argument("--version", action="append", dest="versions", help="Filter by version")
    p_ov.add_argument("--include-collections", action="store_true", help="Include library/_collections manifests")
    p_ov.add_argument("--bot-username", help="Bot username override")
    p_ov.add_argument("--csv-out", default=str(DEFAULT_PACKS_CSV), help="Output CSV path")
    p_ov.add_argument("--db", default=str(CATALOG_DB), help="Path to catalog.sqlite")
    return p


def main(argv: list[str] | None = None) -> int:
    load_dotenv()
    args = _build_parser().parse_args(argv)

    if args.cmd == "restore-haruya-gt":
        stats = restore_haruya_ground_truth(
            db_path=Path(args.db).resolve(),
            labels_jsonl_path=Path(args.jsonl).resolve(),
            overwrite_reviewed=args.overwrite_reviewed,
        )
        console.print(
            f"[green]Haruya GT aligned:[/green] total={stats['total']} updated={stats['updated']} "
            f"already_same={stats['skipped_same']} kept_reviewed={stats['skipped_reviewed']} "
            f"missing_webm={stats['missing_webm']}"
        )
        return 0

    if args.cmd == "plan":
        sids = [int(x.strip()) for x in args.sticker_ids.split(",") if x.strip()] if args.sticker_ids else None
        tagger = (
            create_tagger_from_env(provider=args.provider, model=args.model)
            if args.auto_tag and not args.dry_run
            else None
        )
        res = plan_batch_packs(
            db_path=Path(args.db).resolve(),
            artist=args.artist,
            character=args.character,
            versions=args.versions,
            work_minor=args.work_minor,
            sticker_ids=sids,
            bot_username=args.bot_username,
            channel_tag=args.channel_tag,
            auto_tag=args.auto_tag,
            tagger=tagger,
            dry_run=args.dry_run,
            clean_stale=args.clean_stale,
        )
        packs = res["packs"]
        if not packs:
            console.print("[yellow]No converted .webm stickers matched the given filters.[/yellow]")
            return 1

        table = Table(title=f"Stage 3 Pack Plan ({'DRY-RUN' if args.dry_run else 'WRITTEN'})")
        table.add_column("#", justify="right")
        table.add_column("Title")
        table.add_column("Short Name / Link")
        table.add_column("Count", justify="right")
        table.add_column("Cover")
        for idx, p in enumerate(packs, start=1):
            vols = p["volumes"]
            links = "\n".join(v["pack_url"] or v["short_name"] or p["base_slug"] for v in vols)
            table.add_row(
                str(idx),
                p["title"],
                links,
                str(p["sticker_count"]),
                "".join(p["cover_emojis"]),
            )
        console.print(table)
        st = res["stats"]
        console.print(
            f"[green]Summary:[/green] packs={st['packs']} stickers={st['stickers']} "
            f"auto_tagged={st['auto_tagged']} missing_tags={st['missing_tags']}"
        )
        return 0

    if args.cmd == "sync":
        if args.manifests:
            manifests = [Path(m).resolve() for m in args.manifests]
        else:
            manifests = discover_pack_manifests(
                LIBRARY_ROOT,
                artist=args.artist,
                character=args.character,
                versions=args.versions,
                include_collections=args.include_collections,
            )
        if not manifests:
            console.print("[yellow]No planned manifest.json files matched. Run `pack.batch_pack plan` first.[/yellow]")
            return 1

        execute = bool(args.execute and not args.dry_run)
        token = os.environ.get("TG_BOT_TOKEN") or ""
        owner_raw = args.owner_user_id or os.environ.get("TG_OWNER_USER_ID") or "0"
        try:
            owner_id = int(owner_raw)
        except ValueError:
            owner_id = 0
        client = TelegramStickerBotClient(token) if token else None

        batch_res = sync_batch_packs(
            manifests,
            client=client,
            owner_user_id=owner_id if owner_id > 0 else None,
            bot_username=args.bot_username,
            db_path=Path(args.db).resolve(),
            execute=execute,
            sync_updates=args.sync,
            upload_thumbnail=args.static_thumbnail,
            skip_ffprobe=args.skip_ffprobe,
        )
        if batch_res["errors"]:
            console.print("[red]Batch sync blocked:[/red]")
            for err in batch_res["errors"]:
                console.print(f"  - {err}")
            return 1

        table = Table(title=f"Batch Telegram Sync ({batch_res['mode'].upper()}, {len(manifests)} manifests)")
        table.add_column("Title")
        table.add_column("Link")
        table.add_column("Result")
        for r in batch_res["results"]:
            if r["errors"]:
                table.add_row(Path(r["manifest_path"]).parent.name, "-", f"[red]ERR: {'; '.join(r['errors'][:2])}[/red]")
                continue
            for v in r["volumes"]:
                if batch_res["mode"] == "dry_run":
                    info = f"READY ({v['count']} stickers)"
                else:
                    info = f"up={v['uploaded']} skip={v['skipped']} upd={v['updated']} del={v['deleted']} fail={v['failed']}"
                table.add_row(v["title"], v["pack_url"] or "(set TG_BOT_USERNAME)", info)
        console.print(table)

        ov_records = collect_overview_records(
            db_path=Path(args.db).resolve(),
            artist=args.artist,
            character=args.character,
            versions=args.versions,
            include_collections=args.include_collections,
            bot_username=batch_res.get("bot_username") or args.bot_username,
        )
        if ov_records:
            csv_path = write_packs_csv(ov_records, Path(args.csv_out).resolve())
            console.print(f"CSV Index: {csv_path}")

        if batch_res["mode"] == "dry_run":
            console.print("[cyan]Batch dry-run complete. Add --execute to upload to Telegram.[/cyan]")
        return 0 if batch_res["ok"] else 2

    if args.cmd == "overview":
        records = collect_overview_records(
            db_path=Path(args.db).resolve(),
            artist=args.artist,
            character=args.character,
            versions=args.versions,
            include_collections=args.include_collections,
            bot_username=args.bot_username,
        )
        csv_path = write_packs_csv(records, Path(args.csv_out).resolve())
        console.print(f"[green]CSV index written :[/green] {csv_path} ({len(records)} packs)")
        return 0

    return 1


if __name__ == "__main__":
    raise SystemExit(main())
