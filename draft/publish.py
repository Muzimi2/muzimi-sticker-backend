"""Stage 4 CLI & core engine: per-pack full static & animated preview grids, `post_draft.md`, Bot publishing & review UI."""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from collections.abc import Callable
import json
import os
from pathlib import Path
import sqlite3
import threading
from typing import Any

from rich.console import Console
from rich.table import Table

from draft.db import (
    connect_draft_db,
    get_channel_post,
    list_channel_posts,
    mark_post_failed,
    mark_post_published,
    upsert_channel_post,
)
from draft.post_copy import (
    TELEGRAM_PHOTO_CAPTION_MAX_LEN,
    build_channel_post_copy,
    extract_telegram_html_from_draft,
    render_post_draft_markdown,
)
from draft.preview_grid import (
    DEFAULT_PREVIEW_MAX_TILES,
    pick_version_balanced_webms,
    render_animated_preview_grid,
    render_preview_grid,
)
from pack.batch_pack import discover_pack_manifests
from shared.env import load_dotenv
from pack.naming import CORE_VERSION_ORDER, THEME_VERSION_ORDER, get_artist_slug, get_character_slug
from pack.schema import load_manifest, plan_pack_volumes
from shared.tg_client import TelegramApiError, TelegramBotClient
from shared.paths import CATALOG_DB, LIBRARY_ROOT, sanitize_path_segment

console = Console()
DEFAULT_CHANNEL_ID = "@muzimi2"
ProgressCallback = Callable[[int, int, str], None]


def _ver_rank(v: str) -> tuple[int, int, str]:
    if v in CORE_VERSION_ORDER:
        return (0, CORE_VERSION_ORDER.index(v), v)
    if v in THEME_VERSION_ORDER:
        return (1, THEME_VERSION_ORDER.index(v), v)
    return (2, 0, v)


def _derive_draft_dir(
    manifest_paths: list[Path],
    *,
    mode: str,
    draft_folder_name: str = "",
) -> Path:
    """Derive sibling `.../draft/[<subname>/]` directory from manifest path(s)."""
    pack_roots: list[Path] = []
    for mp in manifest_paths:
        cur = mp.resolve().parent
        for candidate in (cur, *cur.parents):
            if candidate.name.lower() == "pack":
                pack_roots.append(candidate.parent)
                break
        else:
            pack_roots.append(cur.parent)

    common = Path(os.path.commonpath([str(p) for p in pack_roots]))
    draft_root = common / "draft"
    if mode == "per-pack" and draft_folder_name:
        return draft_root / sanitize_path_segment(draft_folder_name, fallback="pack")
    return draft_root


def _compute_version_breakdown(vol_items: list[dict[str, Any]], pack_cfg: dict[str, Any]) -> list[tuple[str, int]]:
    """Compute canonical ordered `(version_name, count)` pairs for stickers inside a pack volume."""
    counts: Counter[str] = Counter()
    for it in vol_items:
        ver = str(it.get("version") or pack_cfg.get("version") or "").strip()
        counts[ver] += 1
    if not counts or list(counts.keys()) == [""]:
        return []

    def _rank(v: str) -> tuple[int, int, str]:
        if v in CORE_VERSION_ORDER:
            return (0, CORE_VERSION_ORDER.index(v), v)
        if v in THEME_VERSION_ORDER:
            return (1, THEME_VERSION_ORDER.index(v), v)
        return (2, 0, v)

    return [(v, counts[v]) for v in sorted((k for k in counts if k), key=_rank)]


def build_channel_drafts(
    *,
    library_root: Path = LIBRARY_ROOT,
    db_path: Path = CATALOG_DB,
    artist: str | None = None,
    character: str | None = None,
    versions: list[str] | None = None,
    manifests: list[Path] | None = None,
    mode: str = "per-pack",
    channel_id: str = DEFAULT_CHANNEL_ID,
    bot_username: str | None = None,
    max_tiles: int | None = DEFAULT_PREVIEW_MAX_TILES,
    with_animated: bool = True,
    animated_fps: int = 15,
    animated_duration_s: float = 3.0,
    pinned_item_keys: list[str] | None = None,
    excluded_item_keys: list[str] | None = None,
    clean_stale: bool = False,
    dry_run: bool = False,
    progress_cb: ProgressCallback | None = None,
    cancel_event: threading.Event | None = None,
) -> dict[str, Any]:
    """Generate full-pack static & animated preview grids and `post_draft.md` (default: 1 post per pack, ALL stickers)."""
    target_manifests = (
        [Path(m).resolve() for m in manifests]
        if manifests
        else discover_pack_manifests(
            library_root,
            artist=artist,
            character=character,
            versions=versions,
        )
    )
    if not target_manifests:
        return {"drafts": [], "stats": {"drafts": 0, "packs": 0, "stickers": 0, "cancelled": False}}

    effective_bot = (bot_username or os.environ.get("TG_BOT_USERNAME") or "").strip().lstrip("@")
    conn = connect_draft_db(db_path)
    try:
        tg_packs_by_name = {
            str(r["pack_name"]): dict(r)
            for r in conn.execute("SELECT * FROM tg_packs").fetchall()
        }

        grouped: dict[str, list[tuple[Path, dict[str, Any]]]] = defaultdict(list)
        for mp in target_manifests:
            manifest = load_manifest(mp)
            pack_cfg = manifest.get("pack") or {}
            art = str(pack_cfg.get("artist_name") or "")
            char = str(pack_cfg.get("character_name") or "")
            base_slug = str(pack_cfg.get("base_slug") or mp.parent.name)
            if mode == "per-pack":
                gkey = f"{get_artist_slug(art)}__{get_character_slug(char)}__{base_slug}"
            else:
                gkey = f"{get_artist_slug(art)}__{get_character_slug(char)}"
            grouped[gkey].append((mp, manifest))

        emitted: list[dict[str, Any]] = []
        total_packs = 0
        total_stickers = 0
        cancelled = False
        planned_keys: set[str] = set()
        planned_scopes: set[tuple[str, str]] = set()
        sorted_groups = sorted(grouped.items())
        total_groups = len(sorted_groups)

        for grp_idx, (draft_key, group_items) in enumerate(sorted_groups, start=1):
            if cancel_event is not None and cancel_event.is_set():
                cancelled = True
                break
            first_cfg = group_items[0][1].get("pack") or {}
            char_name = str(first_cfg.get("character_name") or "")
            art_name = str(first_cfg.get("artist_name") or "")
            variant_label = str(first_cfg.get("variant") or "") if mode == "per-pack" else ""

            pack_entries: list[dict[str, Any]] = []
            versioned_items: list[tuple[str, str, Path]] = []
            manifest_paths_for_group: list[Path] = []

            for mp, manifest in group_items:
                manifest_paths_for_group.append(mp)
                pack_cfg = manifest.get("pack") or {}
                bot = effective_bot or str(pack_cfg.get("bot_username") or "")
                vols = plan_pack_volumes(manifest, bot_username=bot or None)
                for vol in vols:
                    sn = str(vol["short_name"] or "")
                    db_pack = tg_packs_by_name.get(sn) if sn else None
                    pack_url = str(vol["pack_url"] or (db_pack.get("pack_url") if db_pack else "") or "")
                    pack_entries.append(
                        {
                            "title": vol["title"],
                            "short_name": sn,
                            "pack_url": pack_url,
                            "sticker_count": len(vol["items"]),
                            "version": str(pack_cfg.get("version") or ""),
                            "versions": list(pack_cfg.get("versions") or []),
                            "version_breakdown": _compute_version_breakdown(vol["items"], pack_cfg),
                            "variant": str(pack_cfg.get("variant") or ""),
                        }
                    )
                    # Collect (item_key, version, webm_path) sorted by canonical version so stratified sampling keeps version order clean
                    vol_triples: list[tuple[str, str, Path]] = []
                    for it in vol["items"]:
                        wp = Path(str(it.get("webm_path") or ""))
                        if wp.is_file():
                            item_ver = str(it.get("version") or pack_cfg.get("version") or "").strip()
                            item_key = str(it.get("item_key") or wp.stem)
                            vol_triples.append((item_key, item_ver, wp))
                    vol_triples.sort(key=lambda triple: _ver_rank(triple[1]))
                    versioned_items.extend(vol_triples)

            if not pack_entries or not versioned_items:
                continue

            selected_webms = pick_version_balanced_webms(
                [(ver, wp) for _, ver, wp in versioned_items],
                max_tiles=max_tiles,
                item_keys=[ikey for ikey, _, _ in versioned_items],
                pinned_item_keys=pinned_item_keys,
                excluded_item_keys=excluded_item_keys,
            )
            key_by_path = {wp: ikey for ikey, _, wp in versioned_items}
            selected_item_keys = [key_by_path.get(wp, wp.stem) for wp in selected_webms]
            preview_config: dict[str, Any] = {
                "max_tiles": max_tiles,
                "with_animated": with_animated,
                "animated_fps": animated_fps,
                "animated_duration_s": animated_duration_s,
                "pinned_item_keys": list(pinned_item_keys or []),
                "excluded_item_keys": list(excluded_item_keys or []),
                "selected_item_keys": selected_item_keys,
            }

            planned_keys.add(draft_key)
            planned_scopes.add((art_name, char_name))

            sub_name = str(first_cfg.get("base_slug") or "") if mode == "per-pack" else ""
            draft_dir = _derive_draft_dir(manifest_paths_for_group, mode=mode, draft_folder_name=sub_name)
            grid_path = draft_dir / "preview_grid.png"
            anim_path = (draft_dir / "preview_grid.mp4") if with_animated else None
            post_md_path = draft_dir / "post_draft.md"

            copy_data = build_channel_post_copy(
                character_name=char_name,
                artist_name=art_name,
                pack_entries=pack_entries,
                channel_handle=channel_id,
            )
            rel_previews = [grid_path.name] + ([anim_path.name] if anim_path else [])
            md_content = render_post_draft_markdown(
                copy_data,
                preview_grid_relpaths=rel_previews,
                channel_id=channel_id,
            )

            if not dry_run:
                render_preview_grid(
                    selected_webms,
                    grid_path,
                    channel_handle=channel_id,
                    artist_name=art_name,
                    max_tiles=max_tiles,
                )
                if anim_path is not None:
                    render_animated_preview_grid(
                        selected_webms,
                        anim_path,
                        channel_handle=channel_id,
                        artist_name=art_name,
                        max_tiles=max_tiles,
                        fps=animated_fps,
                        duration_s=animated_duration_s,
                    )
                draft_dir.mkdir(parents=True, exist_ok=True)
                tmp = post_md_path.with_suffix(".md.tmp")
                tmp.write_text(md_content, encoding="utf-8")
                os.replace(tmp, post_md_path)

                upsert_channel_post(
                    conn,
                    draft_key=draft_key,
                    character_name=char_name,
                    artist_name=art_name,
                    variant=variant_label,
                    title=copy_data["header_title"],
                    pack_names=[p["short_name"] for p in pack_entries if p["short_name"]],
                    pack_urls=[p["pack_url"] for p in pack_entries if p["pack_url"]],
                    manifest_paths=[str(p) for p in manifest_paths_for_group],
                    sticker_count=copy_data["total_stickers"],
                    draft_dir=draft_dir,
                    post_draft_path=post_md_path,
                    preview_grid_paths=[grid_path],
                    animated_grid_path=anim_path,
                    channel_id=channel_id,
                    preview_config=preview_config,
                    is_stale=False,
                    stale_reason="",
                )

            total_packs += len(pack_entries)
            total_stickers += copy_data["total_stickers"]
            emitted.append(
                {
                    "draft_key": draft_key,
                    "title": copy_data["header_title"],
                    "character_name": char_name,
                    "artist_name": art_name,
                    "pack_count": len(pack_entries),
                    "sticker_count": copy_data["total_stickers"],
                    "draft_dir": str(draft_dir),
                    "post_draft_path": str(post_md_path),
                    "preview_grid_paths": [str(grid_path)],
                    "animated_grid_path": str(anim_path) if anim_path else "",
                    "channel_id": channel_id,
                    "caption_len": len(copy_data["telegram_html"]),
                    "preview_config": preview_config,
                }
            )
            if progress_cb is not None:
                progress_cb(grp_idx, total_groups, f"Built draft {grp_idx}/{total_groups}: {draft_key}")

        if clean_stale and not dry_run and not cancelled and planned_scopes:
            for row in list_channel_posts(conn, artist=artist, character=character):
                if row["draft_key"] not in planned_keys and (row["artist_name"], row["character_name"]) in planned_scopes:
                    conn.execute("DELETE FROM channel_posts WHERE draft_key = ?", (row["draft_key"],))

        if not dry_run:
            conn.commit()
    finally:
        conn.close()

    return {
        "drafts": emitted,
        "stats": {"drafts": len(emitted), "packs": total_packs, "stickers": total_stickers, "cancelled": cancelled},
    }


def rebuild_single_draft_preview(
    conn: sqlite3.Connection,
    draft_key: str,
    *,
    max_tiles: int | None = DEFAULT_PREVIEW_MAX_TILES,
    with_animated: bool = True,
    animated_fps: int = 15,
    animated_duration_s: float = 3.0,
    pinned_item_keys: list[str] | None = None,
    excluded_item_keys: list[str] | None = None,
    channel_id: str | None = None,
    bot_username: str | None = None,
    progress_cb: ProgressCallback | None = None,
    cancel_event: threading.Event | None = None,
    commit: bool = True,
) -> dict[str, Any]:
    """Rebuild static PNG and/or animated MP4 preview grid for a single draft without overwriting `post_draft.md`."""
    post = get_channel_post(conn, draft_key)
    if post is None:
        raise KeyError(f"Draft not found: {draft_key}")

    manifest_paths = [Path(p) for p in (post.get("manifest_paths") or []) if Path(p).is_file()]
    if not manifest_paths:
        raise FileNotFoundError(f"No existing pack manifest found for draft {draft_key}")

    effective_bot = (bot_username or os.environ.get("TG_BOT_USERNAME") or "").strip().lstrip("@")
    effective_channel = (channel_id or post.get("channel_id") or DEFAULT_CHANNEL_ID).strip()
    art_name = str(post.get("artist_name") or "")

    versioned_items: list[tuple[str, str, Path]] = []
    for mp in manifest_paths:
        manifest = load_manifest(mp)
        pack_cfg = manifest.get("pack") or {}
        bot = effective_bot or str(pack_cfg.get("bot_username") or "")
        vols = plan_pack_volumes(manifest, bot_username=bot or None)
        for vol in vols:
            vol_triples: list[tuple[str, str, Path]] = []
            for it in vol["items"]:
                wp = Path(str(it.get("webm_path") or ""))
                if wp.is_file():
                    item_ver = str(it.get("version") or pack_cfg.get("version") or "").strip()
                    item_key = str(it.get("item_key") or wp.stem)
                    vol_triples.append((item_key, item_ver, wp))
            vol_triples.sort(key=lambda triple: _ver_rank(triple[1]))
            versioned_items.extend(vol_triples)

    if not versioned_items:
        raise ValueError(f"No existing WebM files found for draft {draft_key}")

    selected_webms = pick_version_balanced_webms(
        [(ver, wp) for _, ver, wp in versioned_items],
        max_tiles=max_tiles,
        item_keys=[ikey for ikey, _, _ in versioned_items],
        pinned_item_keys=pinned_item_keys,
        excluded_item_keys=excluded_item_keys,
    )
    if not selected_webms:
        raise ValueError(f"Preview selection yielded 0 WebM files for draft {draft_key} (check excluded_item_keys)")

    key_by_path = {wp: ikey for ikey, _, wp in versioned_items}
    selected_item_keys = [key_by_path.get(wp, wp.stem) for wp in selected_webms]

    draft_dir = Path(str(post.get("draft_dir") or ""))
    if not str(draft_dir):
        draft_dir = Path(str(post["post_draft_path"])).parent
    draft_dir.mkdir(parents=True, exist_ok=True)

    grid_path = draft_dir / "preview_grid.png"
    anim_path = (draft_dir / "preview_grid.mp4") if with_animated else None

    if cancel_event is not None and cancel_event.is_set():
        return {"ok": False, "cancelled": True, "draft_key": draft_key}

    if progress_cb is not None:
        progress_cb(0, 2 if with_animated else 1, f"Rendering static preview grid ({len(selected_webms)} tiles)")
    render_preview_grid(
        selected_webms,
        grid_path,
        channel_handle=effective_channel,
        artist_name=art_name,
        max_tiles=max_tiles,
    )

    if anim_path is not None:
        if cancel_event is not None and cancel_event.is_set():
            return {"ok": False, "cancelled": True, "draft_key": draft_key}
        if progress_cb is not None:
            progress_cb(1, 2, f"Rendering animated MP4 preview grid ({animated_fps}fps, {animated_duration_s}s)")
        render_animated_preview_grid(
            selected_webms,
            anim_path,
            channel_handle=effective_channel,
            artist_name=art_name,
            max_tiles=max_tiles,
            fps=animated_fps,
            duration_s=animated_duration_s,
        )

    preview_config: dict[str, Any] = {
        "max_tiles": max_tiles,
        "with_animated": with_animated,
        "animated_fps": animated_fps,
        "animated_duration_s": animated_duration_s,
        "pinned_item_keys": list(pinned_item_keys or []),
        "excluded_item_keys": list(excluded_item_keys or []),
        "selected_item_keys": selected_item_keys,
    }
    conn.execute(
        """
        UPDATE channel_posts
        SET preview_grid_paths_json = ?,
            animated_grid_path = ?,
            preview_config_json = ?,
            updated_at = CURRENT_TIMESTAMP
        WHERE draft_key = ?
        """,
        (
            json.dumps([str(grid_path)], ensure_ascii=False),
            str(anim_path) if anim_path else "",
            json.dumps(preview_config, ensure_ascii=False),
            draft_key,
        ),
    )
    if commit:
        conn.commit()
    if progress_cb is not None:
        progress_cb(2 if with_animated else 1, 2 if with_animated else 1, "Preview grid rebuilt")

    return {
        "ok": True,
        "cancelled": False,
        "draft_key": draft_key,
        "draft_dir": str(draft_dir),
        "preview_grid_paths": [str(grid_path)],
        "animated_grid_path": str(anim_path) if anim_path else "",
        "tile_count": len(selected_webms),
        "selected_item_keys": selected_item_keys,
        "preview_config": preview_config,
    }


def _send_single_variant(
    client: TelegramBotClient,
    *,
    target_channel: str,
    caption_html: str,
    grid_paths: list[Path],
    anim_path: Path | None,
    media_type: str,
    disable_notification: bool,
) -> list[int]:
    sent_ids: list[int] = []
    if media_type == "animated":
        if anim_path is None or not anim_path.is_file():
            raise FileNotFoundError("Animated preview MP4 not found; rebuild draft without --no-animated.")
        if len(caption_html) <= TELEGRAM_PHOTO_CAPTION_MAX_LEN:
            msg = client.send_animation(
                target_channel,
                anim_path,
                caption=caption_html,
                parse_mode="HTML",
                disable_notification=disable_notification,
            )
            if "message_id" in msg:
                sent_ids.append(int(msg["message_id"]))
        else:
            msg = client.send_animation(
                target_channel,
                anim_path,
                caption="",
                disable_notification=disable_notification,
            )
            if "message_id" in msg:
                sent_ids.append(int(msg["message_id"]))
            tmsg = client.send_message(
                target_channel,
                caption_html,
                parse_mode="HTML",
                disable_web_page_preview=True,
                disable_notification=disable_notification,
            )
            if "message_id" in tmsg:
                sent_ids.append(int(tmsg["message_id"]))
        return sent_ids

    # Static path
    if len(grid_paths) >= 2 and len(caption_html) <= TELEGRAM_PHOTO_CAPTION_MAX_LEN:
        msgs = client.send_media_group(
            target_channel,
            grid_paths[:10],
            caption=caption_html,
            parse_mode="HTML",
            disable_notification=disable_notification,
        )
        sent_ids.extend(int(m["message_id"]) for m in msgs if "message_id" in m)
    elif len(grid_paths) == 1 and len(caption_html) <= TELEGRAM_PHOTO_CAPTION_MAX_LEN:
        msg = client.send_photo(
            target_channel,
            grid_paths[0],
            caption=caption_html,
            parse_mode="HTML",
            disable_notification=disable_notification,
        )
        if "message_id" in msg:
            sent_ids.append(int(msg["message_id"]))
    else:
        if len(grid_paths) >= 2:
            msgs = client.send_media_group(
                target_channel,
                grid_paths[:10],
                caption="",
                disable_notification=disable_notification,
            )
            sent_ids.extend(int(m["message_id"]) for m in msgs if "message_id" in m)
        elif len(grid_paths) == 1:
            msg = client.send_photo(
                target_channel,
                grid_paths[0],
                caption="",
                disable_notification=disable_notification,
            )
            if "message_id" in msg:
                sent_ids.append(int(msg["message_id"]))
        tmsg = client.send_message(
            target_channel,
            caption_html,
            parse_mode="HTML",
            disable_web_page_preview=True,
            disable_notification=disable_notification,
        )
        if "message_id" in tmsg:
            sent_ids.append(int(tmsg["message_id"]))
    return sent_ids


def publish_channel_draft(
    draft_key: str,
    *,
    db_path: Path = CATALOG_DB,
    client: TelegramBotClient | None = None,
    channel_id: str | None = None,
    media_type: str = "animated",
    execute: bool = False,
    disable_notification: bool = False,
    force: bool = False,
) -> dict[str, Any]:
    """Dry-run validate or publish a prepared channel post draft via Telegram Bot API.

    media_type:
      - "static": publish static full-pack PNG grid (sendPhoto)
      - "animated": publish looping full-pack MP4 grid (sendAnimation)
      - "both": publish static post then animated post back-to-back for direct Telegram comparison
    """
    if media_type not in ("static", "animated", "both"):
        return {"ok": False, "draft_key": draft_key, "mode": "execute" if execute else "dry_run", "errors": [f"Invalid media_type: {media_type!r}"]}

    conn = connect_draft_db(db_path)
    try:
        post = get_channel_post(conn, draft_key)
        if post is None:
            return {"ok": False, "draft_key": draft_key, "mode": "execute" if execute else "dry_run", "errors": [f"Draft not found: {draft_key}"]}

        target_channel = (channel_id or post.get("channel_id") or os.environ.get("TG_CHANNEL_ID") or DEFAULT_CHANNEL_ID).strip()
        md_path = Path(str(post["post_draft_path"]))
        if not md_path.is_file():
            return {"ok": False, "draft_key": draft_key, "mode": "execute" if execute else "dry_run", "errors": [f"post_draft.md not found: {md_path}"]}

        caption_html = extract_telegram_html_from_draft(md_path.read_text(encoding="utf-8"))
        grid_paths = [Path(p) for p in post.get("preview_grid_paths") or [] if Path(p).is_file()]
        anim_raw = str(post.get("animated_grid_path") or "").strip()
        anim_path = Path(anim_raw) if anim_raw and Path(anim_raw).is_file() else None

        if post.get("status") == "published" and not force and execute:
            return {
                "ok": False,
                "draft_key": draft_key,
                "mode": "execute",
                "errors": ["Draft is already marked published. Pass force=True / --force to publish again."],
                "message_ids": post.get("tg_message_ids") or [],
            }

        if not execute:
            return {
                "ok": True,
                "draft_key": draft_key,
                "mode": "dry_run",
                "media_type": media_type,
                "channel_id": target_channel,
                "title": post["title"],
                "grid_count": len(grid_paths),
                "has_animated": anim_path is not None,
                "caption_len": len(caption_html),
                "caption_html": caption_html,
                "message_ids": [],
                "errors": [],
            }

        if client is None:
            return {"ok": False, "draft_key": draft_key, "mode": "execute", "errors": ["TG_BOT_TOKEN is required to execute publishing."]}

        sent_ids: list[int] = []
        try:
            if media_type == "both":
                static_cap = f"[静态预览对比]\n{caption_html}" if len(caption_html) + 12 <= TELEGRAM_PHOTO_CAPTION_MAX_LEN else caption_html
                anim_cap = f"[动态预览对比]\n{caption_html}" if len(caption_html) + 12 <= TELEGRAM_PHOTO_CAPTION_MAX_LEN else caption_html
                sent_ids.extend(
                    _send_single_variant(
                        client,
                        target_channel=target_channel,
                        caption_html=static_cap,
                        grid_paths=grid_paths,
                        anim_path=anim_path,
                        media_type="static",
                        disable_notification=disable_notification,
                    )
                )
                sent_ids.extend(
                    _send_single_variant(
                        client,
                        target_channel=target_channel,
                        caption_html=anim_cap,
                        grid_paths=grid_paths,
                        anim_path=anim_path,
                        media_type="animated",
                        disable_notification=disable_notification,
                    )
                )
            else:
                sent_ids.extend(
                    _send_single_variant(
                        client,
                        target_channel=target_channel,
                        caption_html=caption_html,
                        grid_paths=grid_paths,
                        anim_path=anim_path,
                        media_type=media_type,
                        disable_notification=disable_notification,
                    )
                )

            mark_post_published(conn, draft_key=draft_key, channel_id=target_channel, message_ids=sent_ids)
            conn.commit()
        except (TelegramApiError, FileNotFoundError) as exc:
            mark_post_failed(conn, draft_key=draft_key, error_msg=str(exc))
            conn.commit()
            return {"ok": False, "draft_key": draft_key, "mode": "execute", "errors": [str(exc)], "message_ids": sent_ids}

        post_urls = []
        handle = target_channel.lstrip("@")
        if handle and not handle.startswith("-"):
            post_urls = [f"https://t.me/{handle}/{mid}" for mid in sent_ids]

        return {
            "ok": True,
            "draft_key": draft_key,
            "mode": "execute",
            "media_type": media_type,
            "channel_id": target_channel,
            "message_ids": sent_ids,
            "post_urls": post_urls,
            "errors": [],
        }
    finally:
        conn.close()


def _build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        description="Stage 4 CLI: build per-pack static & animated preview grids + post_draft.md and dry-run/execute Bot publishing."
    )
    sub = p.add_subparsers(dest="cmd", required=True)

    p_build = sub.add_parser("build", help="Generate full-pack static & animated preview grids and post_draft.md")
    p_build.add_argument("--artist", help="Filter manifests by artist_name")
    p_build.add_argument("--character", help="Filter manifests by character_name")
    p_build.add_argument("--version", action="append", dest="versions", help="Filter manifests by version")
    p_build.add_argument("--manifest", action="append", dest="manifests", help="Explicit manifest.json path(s)")
    p_build.add_argument("--mode", choices=("per-pack", "per-character"), default="per-pack", help="One post per pack (default) or grouped per character")
    p_build.add_argument("--channel-id", default=DEFAULT_CHANNEL_ID, help="Target Telegram channel (default @muzimi2)")
    p_build.add_argument("--bot-username", help="Bot username override")
    p_build.add_argument("--max-tiles", type=int, default=DEFAULT_PREVIEW_MAX_TILES, help=f"Max stickers in preview grid sampled across versions (default {DEFAULT_PREVIEW_MAX_TILES})")
    p_build.add_argument("--no-animated", action="store_true", help="Skip animated MP4 preview grid generation")
    p_build.add_argument("--fps", type=int, default=15, help="Animated preview grid FPS (default 15)")
    p_build.add_argument("--duration", type=float, default=3.0, help="Animated preview grid duration in seconds (default 3.0)")
    p_build.add_argument("--clean-stale", action="store_true", help="Remove stale channel_posts rows for rebuilt (artist, character) scopes")
    p_build.add_argument("--dry-run", action="store_true", help="Preview draft plan without writing files")
    p_build.add_argument("--db", default=str(CATALOG_DB), help="Path to catalog.sqlite")

    p_send = sub.add_parser("send", help="Dry-run validate or publish channel draft(s) via Bot API")
    p_send.add_argument("--draft-key", action="append", dest="draft_keys", help="Specific draft_key(s) to publish")
    p_send.add_argument("--artist", help="Filter drafts by artist_name")
    p_send.add_argument("--character", help="Filter drafts by character_name")
    p_send.add_argument("--channel-id", help="Override target Telegram channel (default from draft or TG_CHANNEL_ID)")
    p_send.add_argument("--media", choices=("animated", "static", "both"), default="animated", help="Preview type to send: animated MP4 (default), static PNG, or both")
    p_send.add_argument("--execute", action="store_true", help="Execute live Bot API publishing (default is dry-run)")
    p_send.add_argument("--dry-run", action="store_true", help="Explicit dry-run flag (default behavior)")
    p_send.add_argument("--silent", action="store_true", help="Send with disable_notification=True")
    p_send.add_argument("--force", action="store_true", help="Re-publish drafts already marked published")
    p_send.add_argument("--db", default=str(CATALOG_DB), help="Path to catalog.sqlite")
    return p


def main(argv: list[str] | None = None) -> int:
    load_dotenv()
    args = _build_parser().parse_args(argv)

    if args.cmd == "build":
        res = build_channel_drafts(
            db_path=Path(args.db).resolve(),
            artist=args.artist,
            character=args.character,
            versions=args.versions,
            manifests=[Path(m) for m in args.manifests] if args.manifests else None,
            mode=args.mode,
            channel_id=args.channel_id,
            bot_username=args.bot_username,
            max_tiles=args.max_tiles,
            with_animated=not args.no_animated,
            animated_fps=args.fps,
            animated_duration_s=args.duration,
            clean_stale=args.clean_stale,
            dry_run=args.dry_run,
        )
        drafts = res["drafts"]
        if not drafts:
            console.print("[yellow]No pack manifests matched. Run `pack.batch_pack plan` first.[/yellow]")
            return 1

        table = Table(title=f"Stage 4 Channel Drafts ({'DRY-RUN' if args.dry_run else 'BUILT'}, mode={args.mode})")
        table.add_column("Draft Key")
        table.add_column("Title")
        table.add_column("Stickers", justify="right")
        table.add_column("Animated")
        table.add_column("Caption Len", justify="right")
        for d in drafts:
            table.add_row(
                d["draft_key"],
                d["title"],
                str(d["sticker_count"]),
                "YES" if d["animated_grid_path"] else "NO",
                str(d["caption_len"]),
            )
        console.print(table)
        return 0

    if args.cmd == "send":
        db_path = Path(args.db).resolve()
        if args.draft_keys:
            keys = list(args.draft_keys)
        else:
            conn = connect_draft_db(db_path)
            try:
                posts = list_channel_posts(conn, artist=args.artist, character=args.character)
                keys = [p["draft_key"] for p in posts if args.force or p["status"] != "published"]
            finally:
                conn.close()

        if not keys:
            console.print("[yellow]No pending channel drafts matched.[/yellow]")
            return 1

        execute = bool(args.execute and not args.dry_run)
        token = os.environ.get("TG_BOT_TOKEN") or ""
        client = TelegramBotClient(token) if token else None

        table = Table(title=f"Stage 4 Channel Publish ({'EXECUTE' if execute else 'DRY-RUN'}, media={args.media})")
        table.add_column("Draft Key")
        table.add_column("Channel")
        table.add_column("Status / Message")
        all_ok = True
        for key in keys:
            res = publish_channel_draft(
                key,
                db_path=db_path,
                client=client,
                channel_id=args.channel_id,
                media_type=args.media,
                execute=execute,
                disable_notification=args.silent,
                force=args.force,
            )
            if not res["ok"]:
                all_ok = False
                table.add_row(key, str(res.get("channel_id") or "-"), f"[red]ERR: {'; '.join(res['errors'])}[/red]")
            elif not execute:
                table.add_row(
                    key,
                    res["channel_id"],
                    f"READY (static={res['grid_count']}, anim={'YES' if res['has_animated'] else 'NO'}, len={res['caption_len']})",
                )
            else:
                links = ", ".join(res.get("post_urls") or [str(m) for m in res.get("message_ids") or []])
                table.add_row(key, res["channel_id"], f"[green]PUBLISHED[/green] {links}")
        console.print(table)
        if not execute:
            console.print("[cyan]Dry-run complete. Add --execute to publish.[/cyan]")
        return 0 if all_ok else 2

    return 1


if __name__ == "__main__":
    raise SystemExit(main())
