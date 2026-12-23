"""Batch CLI: extract WebM keyframes, auto-tag Emoji/keywords via VLM, and build pack manifest."""

from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import json
import os
from pathlib import Path
from typing import Any

from rich.console import Console
from rich.progress import BarColumn, MofNCompleteColumn, Progress, SpinnerColumn, TextColumn, TimeElapsedColumn

from shared.ffmpeg import probe_webm
from pack.db import (
    connect_pack_db,
    export_training_jsonl,
    make_item_key,
    query_packable_stickers,
    upsert_sticker_tag,
)
from shared.env import load_dotenv
from shared.keyframes import extract_keyframe_strip
from pack.schema import (
    MANIFEST_SCHEMA_VERSION,
    load_manifest,
    normalize_emoji_list,
    normalize_keywords,
    sanitize_pack_slug,
    save_manifest,
)
from pack.vlm import BaseVlmTagger, TagResult, create_tagger_from_env
from shared.paths import CATALOG_DB

console = Console()


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def _discover_from_webm_dir(webm_dir: Path) -> list[dict[str, Any]]:
    """Scan a directory of .webm files when not filtering via catalog.sqlite."""
    items: list[dict[str, Any]] = []
    for path in sorted(webm_dir.glob("*.webm")):
        probe = probe_webm(path)
        items.append(
            {
                "sticker_id": None,
                "work_major": "",
                "work": "",
                "work_minor": "",
                "character_name": "",
                "artist_name": "",
                "version": "",
                "action_desc": "",
                "emotion": "",
                "scene_tags": "[]",
                "webm_path": str(path.resolve()),
                "webm_size": probe.file_size,
                "width": probe.width,
                "height": probe.height,
                "duration_s": probe.duration_s,
                "fps": int(round(probe.avg_fps)),
                "has_alpha": 1 if probe.pix_fmt == "yuva420p" else 0,
            }
        )
    return items


def _infer_pack_dir(targets: list[dict[str, Any]], explicit_pack_dir: Path | None, webm_dir: Path | None) -> Path:
    if explicit_pack_dir is not None:
        return explicit_pack_dir.resolve()
    if webm_dir is not None:
        resolved = webm_dir.resolve()
        return (resolved.parent / "pack") if resolved.name.lower() == "webm" else (resolved / "pack")

    parents = {Path(str(t["webm_path"])).resolve().parent for t in targets}
    if len(parents) == 1:
        only_parent = next(iter(parents))
        return (only_parent.parent / "pack") if only_parent.name.lower() == "webm" else (only_parent / "pack")
    raise ValueError(
        f"Targets span {len(parents)} distinct directories; please specify --pack-dir explicitly "
        "(e.g. library/_collections/<name>/pack)."
    )


def _infer_default_title_and_slug(targets: list[dict[str, Any]], pack_dir: Path) -> tuple[str, str]:
    chars = sorted({str(t.get("character_name") or "").strip() for t in targets if t.get("character_name")})
    artists = sorted({str(t.get("artist_name") or "").strip() for t in targets if t.get("artist_name")})
    versions = sorted({str(t.get("version") or "").strip() for t in targets if t.get("version")})

    title_parts: list[str] = []
    if len(chars) == 1:
        title_parts.append(chars[0])
    elif len(chars) > 1:
        title_parts.append(f"{chars[0]}等{len(chars)}角色")
    if len(versions) == 1:
        title_parts.append(versions[0])
    if len(artists) == 1:
        title_parts.append(f"by {artists[0]}")

    title = " ".join(title_parts).strip() or pack_dir.parent.name or "Sticker Pack"
    slug_seed = pack_dir.parent.name if pack_dir.name.lower() == "pack" else pack_dir.name
    slug = sanitize_pack_slug(slug_seed, fallback="muzimi_pack")
    return title[:64], slug


def run_tagging_pipeline(
    targets: list[dict[str, Any]],
    *,
    pack_dir: Path,
    tagger: BaseVlmTagger,
    db_path: Path = CATALOG_DB,
    title: str | None = None,
    base_slug: str | None = None,
    bot_username: str | None = None,
    num_frames: int = 4,
    tile_size: int = 256,
    workers: int = 4,
    force: bool = False,
    retag_unreviewed: bool = False,
) -> tuple[Path, dict[str, int]]:
    """Extract keyframes, tag with VLM (resumable), write manifest.json and SQLite tags."""
    pack_dir.mkdir(parents=True, exist_ok=True)
    keyframes_dir = pack_dir / "keyframes"
    manifest_path = pack_dir / "manifest.json"

    existing_manifest: dict[str, Any] = load_manifest(manifest_path) if manifest_path.is_file() else {}
    existing_items_by_key: dict[str, dict[str, Any]] = {
        str(it["item_key"]): it for it in existing_manifest.get("items", []) if it.get("item_key")
    }

    default_title, default_slug = _infer_default_title_and_slug(targets, pack_dir)
    existing_pack = existing_manifest.get("pack") or {}
    final_title = title or str(existing_pack.get("title") or default_title)
    final_slug = sanitize_pack_slug(base_slug or str(existing_pack.get("base_slug") or default_slug))
    final_bot = (bot_username or str(existing_pack.get("bot_username") or os.environ.get("TG_BOT_USERNAME") or "")).strip().lstrip("@")

    conn = connect_pack_db(db_path)
    stats = {"total": len(targets), "tagged": 0, "skipped": 0, "failed": 0}
    work_items: list[tuple[int, dict[str, Any], str, Path, Path, dict[str, Any] | None]] = []

    for order_idx, row in enumerate(targets, start=1):
        webm_path = Path(str(row["webm_path"])).resolve()
        if not webm_path.is_file():
            stats["failed"] += 1
            console.print(f"[red]Missing WebM:[/red] {webm_path}")
            continue
        sid = int(row["sticker_id"]) if row.get("sticker_id") is not None else None
        item_key = make_item_key(sid, webm_path)
        prev = existing_items_by_key.get(item_key)

        db_row = conn.execute("SELECT * FROM sticker_tags WHERE item_key = ?", (item_key,)).fetchone()
        db_dict = dict(db_row) if db_row else None

        is_reviewed = bool(
            (prev and prev.get("reviewed")) or (db_dict and db_dict.get("reviewed"))
        )
        has_emojis = bool(
            (prev and normalize_emoji_list(prev.get("emoji_list")))
            or (db_dict and normalize_emoji_list(json.loads(db_dict.get("emoji_list") or "[]")))
        )
        should_tag = force or (not has_emojis) or (retag_unreviewed and not is_reviewed)

        kf_path = keyframes_dir / f"{webm_path.stem}.jpg"
        work_items.append((order_idx, row, item_key, webm_path, kf_path, prev or db_dict if not should_tag else None))

    def _process_one(
        entry: tuple[int, dict[str, Any], str, Path, Path, dict[str, Any] | None],
    ) -> tuple[int, dict[str, Any], str, Path, Path, TagResult | None, dict[str, Any] | None, str]:
        order_idx, row, item_key, webm_path, kf_path, reused = entry
        if reused is not None:
            if not kf_path.is_file():
                try:
                    extract_keyframe_strip(webm_path, kf_path, num_frames=num_frames, tile_size=tile_size)
                except Exception:
                    pass
            return (order_idx, row, item_key, webm_path, kf_path, None, reused, "")

        try:
            if force or not kf_path.is_file():
                extract_keyframe_strip(webm_path, kf_path, num_frames=num_frames, tile_size=tile_size)
            ctx = {
                "character_name": row.get("character_name") or "",
                "version": row.get("version") or "",
                "action_desc": row.get("action_desc") or "",
                "emotion": row.get("emotion") or "",
                "scene_tags": row.get("scene_tags") or "",
                "stem": webm_path.stem,
            }
            tag_res = tagger.tag_sticker(kf_path, ctx)
            return (order_idx, row, item_key, webm_path, kf_path, tag_res, None, "")
        except Exception as exc:
            return (order_idx, row, item_key, webm_path, kf_path, None, None, str(exc))

    results: list[tuple[int, dict[str, Any], str, Path, Path, TagResult | None, dict[str, Any] | None, str]] = []
    with Progress(
        SpinnerColumn(),
        TextColumn("[progress.description]{task.description}"),
        BarColumn(),
        MofNCompleteColumn(),
        TimeElapsedColumn(),
        console=console,
    ) as progress:
        task_id = progress.add_task(f"Tagging ({tagger.provider_name}/{tagger.model_name})", total=len(work_items))
        with ThreadPoolExecutor(max_workers=max(1, workers)) as pool:
            futs = [pool.submit(_process_one, entry) for entry in work_items]
            for fut in as_completed(futs):
                results.append(fut.result())
                progress.advance(task_id)

    results.sort(key=lambda x: x[0])
    manifest_items: list[dict[str, Any]] = []

    try:
        for order_idx, row, item_key, webm_path, kf_path, tag_res, reused, err in results:
            sid = int(row["sticker_id"]) if row.get("sticker_id") is not None else None
            prev_manifest_item = existing_items_by_key.get(item_key) or {}
            webm_sha = _sha256_file(webm_path)

            if err:
                stats["failed"] += 1
                console.print(f"[red]Tag failed[/red] {item_key}: {err}")
                continue

            if reused is not None:
                stats["skipped"] += 1
                raw_em = reused.get("emoji_list")
                raw_kw = reused.get("keywords")
                raw_ai_em = reused.get("ai_emoji_list")
                raw_ai_kw = reused.get("ai_keywords")
                emojis = normalize_emoji_list(json.loads(raw_em) if isinstance(raw_em, str) else raw_em)
                keywords = normalize_keywords(json.loads(raw_kw) if isinstance(raw_kw, str) else raw_kw)
                ai_emojis = normalize_emoji_list(json.loads(raw_ai_em) if isinstance(raw_ai_em, str) else raw_ai_em) or emojis
                ai_keywords = normalize_keywords(json.loads(raw_ai_kw) if isinstance(raw_ai_kw, str) else raw_ai_kw) or keywords
                caption = str(reused.get("caption") or "")
                ai_caption = str(reused.get("ai_caption") or caption)
                provider = str(reused.get("tagger_provider") or "")
                model = str(reused.get("tagger_model") or "")
                reviewed = bool(reused.get("reviewed", False))
                excluded = bool(reused.get("excluded", False))
            else:
                assert tag_res is not None
                stats["tagged"] += 1
                emojis = tag_res.emoji_list
                keywords = tag_res.keywords
                caption = tag_res.caption
                ai_emojis = list(tag_res.emoji_list)
                ai_keywords = list(tag_res.keywords)
                ai_caption = tag_res.caption
                provider = tag_res.provider
                model = tag_res.model
                reviewed = False
                excluded = bool(prev_manifest_item.get("excluded", False))

            item_order = int(prev_manifest_item.get("order") or order_idx)
            upsert_sticker_tag(
                conn,
                item_key=item_key,
                sticker_id=sid,
                webm_path=webm_path,
                webm_sha256=webm_sha,
                keyframes_path=kf_path if kf_path.is_file() else None,
                ai_emoji_list=ai_emojis,
                ai_keywords=ai_keywords,
                ai_caption=ai_caption,
                emoji_list=emojis,
                keywords=keywords,
                caption=caption,
                tagger_provider=provider,
                tagger_model=model,
                reviewed=reviewed,
                excluded=excluded,
            )

            manifest_items.append(
                {
                    "order": item_order,
                    "item_key": item_key,
                    "sticker_id": sid,
                    "character_name": str(row.get("character_name") or ""),
                    "artist_name": str(row.get("artist_name") or ""),
                    "version": str(row.get("version") or ""),
                    "action_desc": str(row.get("action_desc") or ""),
                    "webm_path": str(webm_path),
                    "webm_sha256": webm_sha,
                    "webm_size": int(row.get("webm_size") or webm_path.stat().st_size),
                    "duration_s": float(row.get("duration_s") or 0.0),
                    "keyframes_path": str(kf_path) if kf_path.is_file() else "",
                    "emoji_list": emojis,
                    "keywords": keywords,
                    "caption": caption,
                    "ai_emoji_list": ai_emojis,
                    "ai_keywords": ai_keywords,
                    "ai_caption": ai_caption,
                    "tagger_provider": provider,
                    "tagger_model": model,
                    "reviewed": reviewed,
                    "excluded": excluded,
                }
            )
        conn.commit()
    finally:
        conn.close()

    manifest_items.sort(key=lambda x: (int(x["order"]), str(x["item_key"])))
    manifest = {
        "schema_version": MANIFEST_SCHEMA_VERSION,
        "pack": {
            "title": final_title,
            "base_slug": final_slug,
            "bot_username": final_bot,
            "cover_item_key": str(existing_pack.get("cover_item_key") or ""),
            "volumes": existing_pack.get("volumes") or [],
        },
        "items": manifest_items,
    }
    save_manifest(manifest, manifest_path)
    return manifest_path, stats


def sync_manifest_edits(
    manifest_path: Path,
    payload: dict[str, Any],
    *,
    db_path: Path = CATALOG_DB,
) -> dict[str, Any]:
    """Normalize edited manifest payload, save to disk, and update SQLite sticker_tags ledger."""
    items = payload.get("items") or []
    reviewed_count = 0
    for idx, it in enumerate(items, start=1):
        it["order"] = int(it.get("order") or idx)
        it["emoji_list"] = normalize_emoji_list(it.get("emoji_list"))
        it["keywords"] = normalize_keywords(it.get("keywords"))
        it["caption"] = str(it.get("caption") or "").strip()[:80]
        it["reviewed"] = bool(it.get("reviewed", False))
        it["excluded"] = bool(it.get("excluded", False))
        if it["reviewed"] and not it["excluded"]:
            reviewed_count += 1

    save_manifest(payload, manifest_path)

    conn = connect_pack_db(db_path)
    try:
        for it in items:
            webm_path = Path(str(it.get("webm_path") or ""))
            kf_raw = str(it.get("keyframes_path") or "")
            upsert_sticker_tag(
                conn,
                item_key=str(it["item_key"]),
                sticker_id=int(it["sticker_id"]) if it.get("sticker_id") is not None else None,
                webm_path=webm_path,
                webm_sha256=str(it.get("webm_sha256") or ""),
                keyframes_path=Path(kf_raw) if kf_raw else None,
                ai_emoji_list=it.get("ai_emoji_list"),
                ai_keywords=it.get("ai_keywords"),
                ai_caption=it.get("ai_caption"),
                emoji_list=it["emoji_list"],
                keywords=it["keywords"],
                caption=it["caption"],
                tagger_provider=str(it.get("tagger_provider") or ""),
                tagger_model=str(it.get("tagger_model") or ""),
                reviewed=it["reviewed"],
                excluded=it["excluded"],
            )
        conn.commit()
    finally:
        conn.close()

    return {"ok": True, "reviewed_count": reviewed_count, "total_count": len(items)}


def _build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Auto-tag WebM stickers with Emoji & keywords and build pack manifest.")
    p.add_argument("--webm-dir", help="Scan a specific .../webm/ directory directly")
    p.add_argument("--artist", help="Filter catalog stickers by artist_name")
    p.add_argument("--character", help="Filter catalog stickers by character_name")
    p.add_argument("--version", action="append", dest="versions", help="Filter catalog stickers by version (repeatable)")
    p.add_argument("--work-minor", help="Filter catalog stickers by work_minor")
    p.add_argument("--sticker-ids", help="Comma-separated sticker IDs")
    p.add_argument("--pack-dir", help="Output pack directory (defaults to sibling .../pack/)")
    p.add_argument("--title", help="Telegram sticker pack base title (<=64 chars)")
    p.add_argument("--slug", help="ASCII base slug for pack short link (before _by_<bot>)")
    p.add_argument("--bot-username", help="Telegram bot username for short-link preview")
    p.add_argument("--provider", help="VLM provider: gemini, openai_compat, local, or heuristic (default from .env)")
    p.add_argument("--model", help="Override VLM model name (or local model bundle directory when --provider local)")
    p.add_argument("--base-url", help="Override VLM API base URL")
    p.add_argument("--num-frames", type=int, default=4, help="Keyframes per strip (default 4)")
    p.add_argument("--tile-size", type=int, default=256, help="Keyframe tile size in px (default 256)")
    p.add_argument("--workers", type=int, default=4, help="Concurrent tagging workers (default 4)")
    p.add_argument("--force", action="store_true", help="Re-tag all items even if already tagged")
    p.add_argument("--retag-unreviewed", action="store_true", help="Re-tag only items not yet marked reviewed")
    p.add_argument("--db", default=str(CATALOG_DB), help="Path to catalog.sqlite")
    p.add_argument("--export-dataset", help="Export SQLite sticker_tags to JSONL for local model training and exit")
    p.add_argument("--only-reviewed", action="store_true", help="With --export-dataset, export only human-reviewed rows")
    return p


def main(argv: list[str] | None = None) -> int:
    load_dotenv()
    args = _build_parser().parse_args(argv)
    db_path = Path(args.db).resolve()

    if args.export_dataset:
        conn = connect_pack_db(db_path)
        try:
            count = export_training_jsonl(conn, Path(args.export_dataset), only_reviewed=args.only_reviewed)
        finally:
            conn.close()
        console.print(f"[green]Exported {count} training rows -> {args.export_dataset}[/green]")
        return 0

    if args.webm_dir:
        webm_dir = Path(args.webm_dir).resolve()
        targets = _discover_from_webm_dir(webm_dir)
    else:
        sids = [int(x.strip()) for x in args.sticker_ids.split(",") if x.strip()] if args.sticker_ids else None
        conn = connect_pack_db(db_path)
        try:
            targets = query_packable_stickers(
                conn,
                artist=args.artist,
                character=args.character,
                versions=args.versions,
                work_minor=args.work_minor,
                sticker_ids=sids,
            )
        finally:
            conn.close()
        webm_dir = None

    if not targets:
        console.print("[yellow]No converted .webm stickers matched the given filters.[/yellow]")
        return 1

    pack_dir = _infer_pack_dir(targets, Path(args.pack_dir) if args.pack_dir else None, webm_dir)
    tagger = create_tagger_from_env(provider=args.provider, model=args.model, base_url=args.base_url)

    manifest_path, stats = run_tagging_pipeline(
        targets,
        pack_dir=pack_dir,
        tagger=tagger,
        db_path=db_path,
        title=args.title,
        base_slug=args.slug,
        bot_username=args.bot_username,
        num_frames=args.num_frames,
        tile_size=args.tile_size,
        workers=args.workers,
        force=args.force,
        retag_unreviewed=args.retag_unreviewed,
    )
    console.print(
        f"[green]Done.[/green] total={stats['total']} tagged={stats['tagged']} "
        f"reused={stats['skipped']} failed={stats['failed']}"
    )
    console.print(f"Manifest : {manifest_path}")
    return 0 if stats["failed"] == 0 else 2


if __name__ == "__main__":
    raise SystemExit(main())
