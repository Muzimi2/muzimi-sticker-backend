"""Resumable Telegram video sticker pack uploader & incremental sync CLI.

Safety defaults:
- Runs in `--dry-run` mode unless `--execute` is explicitly supplied.
- Validates manifest metadata and ffprobe WebM compliance before any API call.
- Uses ONLY `TelegramStickerBotClient` (allowlisted sticker-set management endpoints).
"""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
from typing import Any

from rich.console import Console
from rich.table import Table

from shared.ffmpeg import validate_telegram_webm
from pack.db import connect_pack_db, get_pack_item_map, upsert_tg_pack, upsert_tg_pack_item
from shared.env import load_dotenv
from shared.keyframes import create_static_pack_thumbnail
from pack.schema import (
    load_manifest,
    normalize_emoji_list,
    normalize_keywords,
    plan_pack_volumes,
    save_manifest,
    validate_manifest,
)
from shared.tg_client import TelegramStickerBotClient
from shared.paths import CATALOG_DB

console = Console()


def _validate_volume_webms(volumes: list[dict[str, Any]]) -> list[str]:
    """Run ffprobe compliance validation on every active WebM sticker across all planned volumes."""
    errors: list[str] = []
    for vol in volumes:
        for it in vol["items"]:
            webm_path = Path(str(it["webm_path"]))
            ok, errs, _ = validate_telegram_webm(webm_path)
            if not ok:
                errors.append(f"{it['item_key']} ({webm_path.name}): {'; '.join(errs)}")
    return errors


def sync_manifest_to_telegram(
    manifest_path: Path,
    *,
    client: TelegramStickerBotClient | None,
    owner_user_id: int | None,
    bot_username: str | None = None,
    db_path: Path = CATALOG_DB,
    execute: bool = False,
    sync_updates: bool = False,
    upload_thumbnail: bool = False,
    require_reviewed: bool = False,
    skip_ffprobe: bool = False,
) -> dict[str, Any]:
    """Validate and optionally create/resume/sync all volumes defined by manifest.json."""
    manifest = load_manifest(manifest_path)

    effective_bot = (
        bot_username
        or str((manifest.get("pack") or {}).get("bot_username") or "")
        or os.environ.get("TG_BOT_USERNAME")
        or ""
    ).strip().lstrip("@")

    if not effective_bot and client is not None:
        me = client.get_me()
        effective_bot = str(me.get("username") or "").strip().lstrip("@")

    if effective_bot:
        manifest.setdefault("pack", {})["bot_username"] = effective_bot

    ok, errors = validate_manifest(manifest, bot_username=effective_bot or None, check_files=True)
    if not ok:
        return {"ok": False, "mode": "execute" if execute else "dry_run", "errors": errors, "volumes": []}

    active_items = [it for it in manifest.get("items", []) if not it.get("excluded", False)]
    if require_reviewed:
        unreviewed = [it["item_key"] for it in active_items if not it.get("reviewed", False)]
        if unreviewed:
            return {
                "ok": False,
                "mode": "execute" if execute else "dry_run",
                "errors": [f"{len(unreviewed)} active items are not yet marked reviewed (e.g. {unreviewed[:5]})"],
                "volumes": [],
            }

    if execute:
        if client is None:
            return {"ok": False, "mode": "execute", "errors": ["TG_BOT_TOKEN is required for --execute"], "volumes": []}
        if not owner_user_id or owner_user_id <= 0:
            return {"ok": False, "mode": "execute", "errors": ["TG_OWNER_USER_ID (positive integer) is required for --execute"], "volumes": []}
        if not effective_bot:
            return {"ok": False, "mode": "execute", "errors": ["Could not determine Telegram bot username"], "volumes": []}

    volumes = plan_pack_volumes(manifest, bot_username=effective_bot or None)
    if not skip_ffprobe:
        probe_errors = _validate_volume_webms(volumes)
        if probe_errors:
            return {"ok": False, "mode": "execute" if execute else "dry_run", "errors": probe_errors, "volumes": volumes}

    excluded_keys = {str(it["item_key"]) for it in manifest.get("items", []) if it.get("excluded", False)}

    if not execute:
        dry_volumes: list[dict[str, Any]] = []
        conn_ro = connect_pack_db(db_path) if db_path.is_file() else None
        try:
            for v in volumes:
                sn = str(v["short_name"] or "")
                db_pack = (
                    conn_ro.execute("SELECT * FROM tg_packs WHERE pack_name = ?", (sn,)).fetchone()
                    if (conn_ro is not None and sn)
                    else None
                )
                existing_map = get_pack_item_map(conn_ro, sn) if (conn_ro is not None and sn) else {}
                prev_title = str(db_pack["pack_title"] or "") if db_pack is not None else ""
                title_changed = bool(sync_updates and db_pack is not None and prev_title != v["title"])

                planned_uploads = 0
                planned_meta_updates = 0
                planned_reorders = 0
                for pos_idx, it in enumerate(v["items"]):
                    ikey = str(it["item_key"])
                    prev_row = existing_map.get(ikey)
                    if prev_row and prev_row.get("status") == "uploaded":
                        if sync_updates:
                            emojis = normalize_emoji_list(it.get("emoji_list"))
                            keywords = normalize_keywords(it.get("keywords"))
                            prev_em = json.loads(prev_row.get("uploaded_emoji_list") or "[]")
                            prev_kw = json.loads(prev_row.get("uploaded_keywords") or "[]")
                            if emojis != prev_em or keywords != prev_kw:
                                planned_meta_updates += 1
                            if int(prev_row.get("position") or 0) != pos_idx:
                                planned_reorders += 1
                    else:
                        planned_uploads += 1

                planned_deletions = (
                    sum(
                        1
                        for old_k, old_r in existing_map.items()
                        if old_k in excluded_keys and old_r.get("status") == "uploaded"
                    )
                    if sync_updates
                    else 0
                )
                dry_volumes.append(
                    {
                        "volume_index": v["volume_index"],
                        "total_volumes": v["total_volumes"],
                        "title": v["title"],
                        "short_name": sn,
                        "pack_url": v["pack_url"],
                        "count": len(v["items"]),
                        "planned_updates": {
                            "title_changed": title_changed,
                            "previous_title": prev_title,
                            "uploads": planned_uploads,
                            "metadata_updates": planned_meta_updates,
                            "reorders": planned_reorders,
                            "deletions": planned_deletions,
                        },
                    }
                )
        finally:
            if conn_ro is not None:
                conn_ro.close()

        return {
            "ok": True,
            "mode": "dry_run",
            "bot_username": effective_bot,
            "volumes": dry_volumes,
            "errors": [],
        }

    assert client is not None and owner_user_id is not None
    conn = connect_pack_db(db_path)
    summary_volumes: list[dict[str, Any]] = []
    manifest_volumes_meta: list[dict[str, Any]] = []
    cover_item_key = str((manifest.get("pack") or {}).get("cover_item_key") or "")

    try:
        for vol in volumes:
            pack_name = vol["short_name"]
            pack_title = vol["title"]
            pack_url = vol["pack_url"]
            vol_items: list[dict[str, Any]] = vol["items"]

            existing_pack_row = conn.execute(
                "SELECT pack_title FROM tg_packs WHERE pack_name = ?", (pack_name,)
            ).fetchone()
            prev_db_title = str(existing_pack_row["pack_title"] or "") if existing_pack_row is not None else ""
            existing_map = get_pack_item_map(conn, pack_name)
            remote_set = client.get_sticker_set(pack_name)
            pack_exists = remote_set is not None
            remote_unique_ids = {
                str(s.get("file_unique_id") or ""): str(s.get("file_id") or "")
                for s in ((remote_set or {}).get("stickers") or [])
            }

            vol_stats: dict[str, Any] = {
                "volume_index": vol["volume_index"],
                "title": pack_title,
                "short_name": pack_name,
                "pack_url": pack_url,
                "uploaded": 0,
                "skipped": 0,
                "updated": 0,
                "deleted": 0,
                "reordered": 0,
                "title_updated": False,
                "failed": 0,
            }

            # Reconcile remote pack title when --sync / sync_updates=True
            if sync_updates and pack_exists:
                remote_title = str((remote_set or {}).get("title") or "").strip()
                title_drifted = (bool(remote_title) and remote_title != pack_title) or (
                    not remote_title and bool(prev_db_title) and prev_db_title != pack_title
                )
                if title_drifted:
                    client.set_sticker_set_title(pack_name, pack_title)
                    vol_stats["title_updated"] = True

            upsert_tg_pack(
                conn,
                pack_name=pack_name,
                pack_title=pack_title,
                pack_url=pack_url,
                manifest_path=manifest_path,
                volume_index=vol["volume_index"],
                total_volumes=vol["total_volumes"],
                bot_username=effective_bot,
                owner_user_id=owner_user_id,
                status="partial",
                sticker_count=len(vol_items),
            )
            conn.commit()

            for pos_idx, it in enumerate(vol_items):
                item_key = str(it["item_key"])
                sid = int(it["sticker_id"]) if it.get("sticker_id") is not None else None
                webm_path = Path(str(it["webm_path"]))
                emojis = normalize_emoji_list(it.get("emoji_list"))
                keywords = normalize_keywords(it.get("keywords"))
                prev_row = existing_map.get(item_key)

                already_on_remote = bool(
                    prev_row
                    and prev_row.get("status") == "uploaded"
                    and (
                        (prev_row.get("tg_file_unique_id") in remote_unique_ids)
                        or (pack_exists and not remote_unique_ids and prev_row.get("tg_file_id"))
                    )
                )

                if already_on_remote:
                    assert prev_row is not None
                    file_id = remote_unique_ids.get(str(prev_row.get("tg_file_unique_id") or "")) or str(prev_row.get("tg_file_id") or "")
                    if sync_updates and file_id:
                        prev_em = json.loads(prev_row.get("uploaded_emoji_list") or "[]")
                        prev_kw = json.loads(prev_row.get("uploaded_keywords") or "[]")
                        changed = False
                        if emojis != prev_em:
                            client.set_sticker_emoji_list(file_id, emojis)
                            changed = True
                        if keywords != prev_kw:
                            client.set_sticker_keywords(file_id, keywords)
                            changed = True
                        if changed:
                            vol_stats["updated"] += 1
                            upsert_tg_pack_item(
                                conn,
                                pack_name=pack_name,
                                item_key=item_key,
                                sticker_id=sid,
                                webm_path=webm_path,
                                position=pos_idx,
                                tg_file_id=file_id,
                                tg_file_unique_id=str(prev_row.get("tg_file_unique_id") or ""),
                                uploaded_emoji_list=emojis,
                                uploaded_keywords=keywords,
                                status="uploaded",
                            )
                            conn.commit()
                        else:
                            vol_stats["skipped"] += 1
                    else:
                        vol_stats["skipped"] += 1
                    continue

                try:
                    if not pack_exists:
                        client.create_new_video_sticker_set(
                            user_id=owner_user_id,
                            name=pack_name,
                            title=pack_title,
                            first_webm_path=webm_path,
                            emoji_list=emojis,
                            keywords=keywords,
                        )
                        pack_exists = True
                    else:
                        client.add_video_sticker_to_set(
                            user_id=owner_user_id,
                            name=pack_name,
                            webm_path=webm_path,
                            emoji_list=emojis,
                            keywords=keywords,
                        )

                    refreshed = client.get_sticker_set(pack_name) or {}
                    stickers_now = refreshed.get("stickers") or []
                    newest = stickers_now[-1] if stickers_now else {}
                    tg_fid = str(newest.get("file_id") or "")
                    tg_uid = str(newest.get("file_unique_id") or "")
                    if tg_uid:
                        remote_unique_ids[tg_uid] = tg_fid

                    upsert_tg_pack_item(
                        conn,
                        pack_name=pack_name,
                        item_key=item_key,
                        sticker_id=sid,
                        webm_path=webm_path,
                        position=pos_idx,
                        tg_file_id=tg_fid,
                        tg_file_unique_id=tg_uid,
                        uploaded_emoji_list=emojis,
                        uploaded_keywords=keywords,
                        status="uploaded",
                    )
                    conn.commit()
                    vol_stats["uploaded"] += 1
                except Exception as exc:
                    upsert_tg_pack_item(
                        conn,
                        pack_name=pack_name,
                        item_key=item_key,
                        sticker_id=sid,
                        webm_path=webm_path,
                        position=pos_idx,
                        uploaded_emoji_list=emojis,
                        uploaded_keywords=keywords,
                        status="failed",
                        error_msg=str(exc),
                    )
                    conn.commit()
                    vol_stats["failed"] += 1

            # Handle deletions of newly excluded items when --sync is enabled
            if sync_updates and pack_exists:
                for old_key, old_row in existing_map.items():
                    if old_key in excluded_keys and old_row.get("status") == "uploaded":
                        fid = remote_unique_ids.get(str(old_row.get("tg_file_unique_id") or "")) or str(old_row.get("tg_file_id") or "")
                        if fid:
                            client.delete_sticker_from_set(fid)
                            upsert_tg_pack_item(
                                conn,
                                pack_name=pack_name,
                                item_key=old_key,
                                sticker_id=old_row.get("sticker_id"),
                                webm_path=Path(str(old_row.get("webm_path") or "")),
                                position=int(old_row.get("position") or 0),
                                tg_file_id=fid,
                                tg_file_unique_id=str(old_row.get("tg_file_unique_id") or ""),
                                status="deleted",
                            )
                            conn.commit()
                            vol_stats["deleted"] += 1

                # Reconcile remote sticker ordering against active manifest order
                refreshed_after_sync = client.get_sticker_set(pack_name) or {}
                remote_order: list[tuple[str, str]] = [
                    (str(s.get("file_unique_id") or ""), str(s.get("file_id") or ""))
                    for s in (refreshed_after_sync.get("stickers") or [])
                    if s.get("file_unique_id")
                ]
                latest_map = get_pack_item_map(conn, pack_name)
                remote_uid_set = {uid for uid, _ in remote_order}

                desired_items: list[tuple[str, str, str, dict[str, Any]]] = []
                for it in vol_items:
                    ikey = str(it["item_key"])
                    row = latest_map.get(ikey)
                    if not row or row.get("status") != "uploaded":
                        continue
                    uid = str(row.get("tg_file_unique_id") or "")
                    if uid and uid in remote_uid_set:
                        desired_items.append((uid, str(row.get("tg_file_id") or ""), ikey, row))

                order_changed_db = False
                for target_pos, (desired_uid, desired_fid, ikey, row) in enumerate(desired_items):
                    cur_pos = next((i for i, (u, _) in enumerate(remote_order) if u == desired_uid), None)
                    if cur_pos is not None and cur_pos != target_pos:
                        move_fid = remote_order[cur_pos][1] or desired_fid
                        client.set_sticker_position_in_set(move_fid, target_pos)
                        moved_entry = remote_order.pop(cur_pos)
                        remote_order.insert(target_pos, moved_entry)
                        vol_stats["reordered"] += 1
                    if int(row.get("position") or 0) != target_pos:
                        conn.execute(
                            "UPDATE tg_pack_items SET position = ?, updated_at = CURRENT_TIMESTAMP "
                            "WHERE pack_name = ? AND item_key = ?",
                            (target_pos, pack_name, ikey),
                        )
                        order_changed_db = True
                if order_changed_db:
                    conn.commit()

            # Optional static 100x100 WebP cover upload
            thumb_path: Path | None = None
            if upload_thumbnail and pack_exists and vol_items:
                cover_item = next((x for x in vol_items if x["item_key"] == cover_item_key), vol_items[0])
                thumb_out = manifest_path.parent / f"cover_v{vol['volume_index']}.webp"
                try:
                    thumb_path = create_static_pack_thumbnail(Path(str(cover_item["webm_path"])), thumb_out)
                    client.set_sticker_set_thumbnail(
                        name=pack_name,
                        user_id=owner_user_id,
                        thumbnail_path=thumb_path,
                        thumb_format="static",
                    )
                except Exception as exc:
                    console.print(f"[yellow]Warning: thumbnail upload skipped for {pack_name}: {exc}[/yellow]")

            final_status = "synced" if vol_stats["failed"] == 0 else "partial"
            upsert_tg_pack(
                conn,
                pack_name=pack_name,
                pack_title=pack_title,
                pack_url=pack_url,
                manifest_path=manifest_path,
                volume_index=vol["volume_index"],
                total_volumes=vol["total_volumes"],
                bot_username=effective_bot,
                owner_user_id=owner_user_id,
                thumbnail_path=thumb_path,
                status=final_status,
                sticker_count=len(vol_items),
            )
            conn.commit()
            summary_volumes.append(vol_stats)
            manifest_volumes_meta.append(
                {
                    "volume_index": vol["volume_index"],
                    "title": pack_title,
                    "short_name": pack_name,
                    "pack_url": pack_url,
                    "count": len(vol_items),
                    "status": final_status,
                }
            )
    finally:
        conn.close()

    manifest.setdefault("pack", {})["volumes"] = manifest_volumes_meta
    save_manifest(manifest, manifest_path)
    all_ok = all(v["failed"] == 0 for v in summary_volumes)
    return {"ok": all_ok, "mode": "execute", "bot_username": effective_bot, "volumes": summary_volumes, "errors": []}


def _build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Validate and upload/sync Telegram video sticker packs via Bot API.")
    p.add_argument("--manifest", required=True, help="Path to .../pack/manifest.json")
    p.add_argument("--execute", action="store_true", help="Actually call Telegram Bot API write endpoints (default is dry-run)")
    p.add_argument("--sync", action="store_true", help="Sync Emoji/keyword edits and excluded-item deletions on existing packs")
    p.add_argument("--static-thumbnail", action="store_true", help="Generate and upload a 100x100 static WebP cover (default uses Telegram animated 1st sticker)")
    p.add_argument("--no-thumbnail", action="store_true", help="Legacy no-op alias (static thumbnail is already off by default)")
    p.add_argument("--require-reviewed", action="store_true", help="Abort if any active sticker has reviewed=false")
    p.add_argument("--skip-ffprobe", action="store_true", help="Skip ffprobe compliance check (not recommended)")
    p.add_argument("--bot-username", help="Bot username override (for dry-run link preview)")
    p.add_argument("--owner-user-id", type=int, help="Numeric Telegram user ID override (default TG_OWNER_USER_ID)")
    p.add_argument("--db", default=str(CATALOG_DB), help="Path to catalog.sqlite")
    return p


def main(argv: list[str] | None = None) -> int:
    load_dotenv()
    args = _build_parser().parse_args(argv)
    manifest_path = Path(args.manifest).resolve()
    if not manifest_path.is_file():
        console.print(f"[red]Manifest not found:[/red] {manifest_path}")
        return 1

    token = os.environ.get("TG_BOT_TOKEN") or ""
    owner_raw = args.owner_user_id or os.environ.get("TG_OWNER_USER_ID") or "0"
    try:
        owner_id = int(owner_raw)
    except ValueError:
        owner_id = 0

    client = TelegramStickerBotClient(token) if token else None
    result = sync_manifest_to_telegram(
        manifest_path,
        client=client,
        owner_user_id=owner_id if owner_id > 0 else None,
        bot_username=args.bot_username,
        db_path=Path(args.db).resolve(),
        execute=args.execute,
        sync_updates=args.sync,
        upload_thumbnail=bool(args.static_thumbnail and not args.no_thumbnail),
        require_reviewed=args.require_reviewed,
        skip_ffprobe=args.skip_ffprobe,
    )

    if result["errors"]:
        console.print("[red]Validation / execution blocked:[/red]")
        for err in result["errors"]:
            console.print(f"  - {err}")
        return 1

    table = Table(title=f"Telegram Sticker Pack Plan ({result['mode'].upper()})")
    table.add_column("Vol", justify="right")
    table.add_column("Title")
    table.add_column("Link / Short Name")
    if result["mode"] == "dry_run":
        table.add_column("Stickers", justify="right")
        for v in result["volumes"]:
            table.add_row(str(v["volume_index"]), v["title"], v["pack_url"] or "(set TG_BOT_USERNAME)", str(v["count"]))
    else:
        table.add_column("Uploaded", justify="right")
        table.add_column("Skipped", justify="right")
        table.add_column("Updated", justify="right")
        table.add_column("Deleted", justify="right")
        table.add_column("Failed", justify="right")
        for v in result["volumes"]:
            table.add_row(
                str(v["volume_index"]),
                v["title"],
                v["pack_url"],
                str(v["uploaded"]),
                str(v["skipped"]),
                str(v["updated"]),
                str(v["deleted"]),
                str(v["failed"]),
            )
    console.print(table)
    if result["mode"] == "dry_run":
        console.print("[cyan]Dry-run passed. Add --execute to create/upload packs to Telegram.[/cyan]")
    return 0 if result["ok"] else 2


if __name__ == "__main__":
    raise SystemExit(main())
