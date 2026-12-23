"""SQLite ledger for sticker tagging (AI + human review) and Telegram Bot API pack sync."""

from __future__ import annotations

import json
from pathlib import Path
import sqlite3
from typing import Any

from convert.db import connect_convert_db
from shared.catalog import STICKER_TAGS_SCHEMA_SQL, make_item_key, upsert_sticker_tag
from shared.paths import CATALOG_DB

PACK_SCHEMA_SQL = (
    STICKER_TAGS_SCHEMA_SQL
    + """
CREATE TABLE IF NOT EXISTS tg_packs (
    pack_name TEXT PRIMARY KEY,
    pack_title TEXT NOT NULL,
    pack_url TEXT NOT NULL,
    manifest_path TEXT DEFAULT '',
    volume_index INTEGER DEFAULT 1,
    total_volumes INTEGER DEFAULT 1,
    bot_username TEXT DEFAULT '',
    owner_user_id INTEGER DEFAULT 0,
    thumbnail_path TEXT DEFAULT '',
    status TEXT NOT NULL DEFAULT 'draft',
    sticker_count INTEGER DEFAULT 0,
    updated_at TEXT DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS tg_pack_items (
    pack_name TEXT NOT NULL,
    item_key TEXT NOT NULL,
    sticker_id INTEGER,
    webm_path TEXT NOT NULL,
    position INTEGER DEFAULT 0,
    tg_file_id TEXT DEFAULT '',
    tg_file_unique_id TEXT DEFAULT '',
    uploaded_emoji_list TEXT DEFAULT '[]',
    uploaded_keywords TEXT DEFAULT '[]',
    status TEXT NOT NULL DEFAULT 'pending',
    error_msg TEXT DEFAULT '',
    updated_at TEXT DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (pack_name, item_key)
);

CREATE INDEX IF NOT EXISTS idx_tg_pack_items_status ON tg_pack_items(pack_name, status);
"""
)


def connect_pack_db(db_path: Path = CATALOG_DB) -> sqlite3.Connection:
    """Open catalog.sqlite and ensure stickers, conversions, and pack ledger tables exist."""
    conn = connect_convert_db(db_path)
    conn.executescript(PACK_SCHEMA_SQL)
    return conn


def query_packable_stickers(
    conn: sqlite3.Connection,
    *,
    artist: str | None = None,
    character: str | None = None,
    versions: list[str] | None = None,
    work_minor: str | None = None,
    sticker_ids: list[int] | None = None,
) -> list[dict[str, Any]]:
    """Query converted WebM stickers joined with any existing tag metadata."""
    clauses = ["s.is_duplicate = 0", "c.status = 'done'", "length(c.output_path) > 0"]
    params: list[Any] = []

    if artist:
        clauses.append("s.artist_name = ?")
        params.append(artist)
    if character:
        clauses.append("s.character_name = ?")
        params.append(character)
    if versions:
        placeholders = ",".join("?" for _ in versions)
        clauses.append(f"s.version IN ({placeholders})")
        params.extend(versions)
    if work_minor:
        clauses.append("s.work_minor = ?")
        params.append(work_minor)
    if sticker_ids:
        placeholders = ",".join("?" for _ in sticker_ids)
        clauses.append(f"s.sticker_id IN ({placeholders})")
        params.extend(sticker_ids)

    sql = f"""
        SELECT
            s.sticker_id,
            s.work_major,
            s.work,
            s.work_minor,
            s.character_name,
            s.artist_name,
            s.version,
            s.commissioner_name,
            s.action_desc,
            s.emotion,
            s.scene_tags,
            c.output_path AS webm_path,
            c.file_size AS webm_size,
            c.width,
            c.height,
            c.duration_s,
            c.fps,
            c.has_alpha,
            c.upscale_model,
            t.keyframes_path,
            t.ai_emoji_list,
            t.ai_keywords,
            t.ai_caption,
            t.emoji_list AS tag_emoji_list,
            t.keywords AS tag_keywords,
            t.caption AS tag_caption,
            t.tagger_provider,
            t.tagger_model,
            t.reviewed AS tag_reviewed,
            t.excluded AS tag_excluded
        FROM stickers s
        INNER JOIN conversions c ON c.sticker_id = s.sticker_id
        LEFT JOIN sticker_tags t ON t.item_key = ('sid:' || s.sticker_id)
        WHERE {' AND '.join(clauses)}
        ORDER BY s.sticker_id ASC
    """
    return [dict(r) for r in conn.execute(sql, params).fetchall()]


def upsert_tg_pack(
    conn: sqlite3.Connection,
    *,
    pack_name: str,
    pack_title: str,
    pack_url: str,
    manifest_path: Path | None = None,
    volume_index: int = 1,
    total_volumes: int = 1,
    bot_username: str = "",
    owner_user_id: int = 0,
    thumbnail_path: Path | None = None,
    status: str = "draft",
    sticker_count: int = 0,
) -> None:
    """Upsert a Telegram sticker pack record."""
    conn.execute(
        """
        INSERT INTO tg_packs (
            pack_name, pack_title, pack_url, manifest_path,
            volume_index, total_volumes, bot_username, owner_user_id,
            thumbnail_path, status, sticker_count, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
        ON CONFLICT(pack_name) DO UPDATE SET
            pack_title=excluded.pack_title,
            pack_url=excluded.pack_url,
            manifest_path=excluded.manifest_path,
            volume_index=excluded.volume_index,
            total_volumes=excluded.total_volumes,
            bot_username=excluded.bot_username,
            owner_user_id=excluded.owner_user_id,
            thumbnail_path=CASE WHEN excluded.thumbnail_path != '' THEN excluded.thumbnail_path ELSE tg_packs.thumbnail_path END,
            status=excluded.status,
            sticker_count=excluded.sticker_count,
            updated_at=CURRENT_TIMESTAMP
        """,
        (
            pack_name,
            pack_title,
            pack_url,
            str(manifest_path) if manifest_path else "",
            volume_index,
            total_volumes,
            bot_username,
            owner_user_id,
            str(thumbnail_path) if thumbnail_path else "",
            status,
            sticker_count,
        ),
    )


def upsert_tg_pack_item(
    conn: sqlite3.Connection,
    *,
    pack_name: str,
    item_key: str,
    sticker_id: int | None,
    webm_path: Path,
    position: int,
    tg_file_id: str = "",
    tg_file_unique_id: str = "",
    uploaded_emoji_list: list[str] | None = None,
    uploaded_keywords: list[str] | None = None,
    status: str = "uploaded",
    error_msg: str = "",
) -> None:
    """Upsert an uploaded or failed sticker item within a Telegram pack."""
    conn.execute(
        """
        INSERT INTO tg_pack_items (
            pack_name, item_key, sticker_id, webm_path, position,
            tg_file_id, tg_file_unique_id, uploaded_emoji_list, uploaded_keywords,
            status, error_msg, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
        ON CONFLICT(pack_name, item_key) DO UPDATE SET
            sticker_id=excluded.sticker_id,
            webm_path=excluded.webm_path,
            position=excluded.position,
            tg_file_id=CASE WHEN excluded.tg_file_id != '' THEN excluded.tg_file_id ELSE tg_pack_items.tg_file_id END,
            tg_file_unique_id=CASE WHEN excluded.tg_file_unique_id != '' THEN excluded.tg_file_unique_id ELSE tg_pack_items.tg_file_unique_id END,
            uploaded_emoji_list=excluded.uploaded_emoji_list,
            uploaded_keywords=excluded.uploaded_keywords,
            status=excluded.status,
            error_msg=excluded.error_msg,
            updated_at=CURRENT_TIMESTAMP
        """,
        (
            pack_name,
            item_key,
            sticker_id,
            str(webm_path),
            position,
            tg_file_id,
            tg_file_unique_id,
            json.dumps(uploaded_emoji_list or [], ensure_ascii=False),
            json.dumps(uploaded_keywords or [], ensure_ascii=False),
            status,
            error_msg[:1000],
        ),
    )


def get_pack_item_map(conn: sqlite3.Connection, pack_name: str) -> dict[str, dict[str, Any]]:
    """Return existing tg_pack_items rows keyed by item_key."""
    rows = conn.execute(
        "SELECT * FROM tg_pack_items WHERE pack_name = ? ORDER BY position ASC",
        (pack_name,),
    ).fetchall()
    return {str(r["item_key"]): dict(r) for r in rows}


def export_training_jsonl(
    conn: sqlite3.Connection,
    output_path: Path,
    *,
    only_reviewed: bool = False,
) -> int:
    """Export tagged stickers (with AI baseline vs human-reviewed labels) as JSONL for local model training."""
    sql = """
        SELECT
            t.item_key,
            t.sticker_id,
            t.webm_path,
            t.webm_sha256,
            t.keyframes_path,
            t.ai_emoji_list,
            t.ai_keywords,
            t.ai_caption,
            t.emoji_list,
            t.keywords,
            t.caption,
            t.tagger_provider,
            t.tagger_model,
            t.reviewed,
            t.excluded,
            t.updated_at,
            s.character_name,
            s.artist_name,
            s.version,
            s.commissioner_name,
            s.action_desc,
            s.emotion
        FROM sticker_tags t
        LEFT JOIN stickers s ON s.sticker_id = t.sticker_id
        WHERE t.excluded = 0
    """
    if only_reviewed:
        sql += " AND t.reviewed = 1"
    sql += " ORDER BY t.updated_at ASC, t.item_key ASC"

    rows = conn.execute(sql).fetchall()
    output_path.parent.mkdir(parents=True, exist_ok=True)
    count = 0
    with output_path.open("w", encoding="utf-8") as fh:
        for r in rows:
            record = {
                "item_key": r["item_key"],
                "sticker_id": r["sticker_id"],
                "webm_path": r["webm_path"],
                "webm_sha256": r["webm_sha256"],
                "keyframes_path": r["keyframes_path"],
                "character_name": r["character_name"] or "",
                "artist_name": r["artist_name"] or "",
                "version": r["version"] or "",
                "source_action_desc": r["action_desc"] or "",
                "source_emotion": r["emotion"] or "",
                "emoji_list": json.loads(r["emoji_list"] or "[]"),
                "keywords": json.loads(r["keywords"] or "[]"),
                "caption": r["caption"] or "",
                "ai_emoji_list": json.loads(r["ai_emoji_list"] or "[]"),
                "ai_keywords": json.loads(r["ai_keywords"] or "[]"),
                "ai_caption": r["ai_caption"] or "",
                "tagger_provider": r["tagger_provider"] or "",
                "tagger_model": r["tagger_model"] or "",
                "reviewed": bool(r["reviewed"]),
                "updated_at": r["updated_at"],
            }
            fh.write(json.dumps(record, ensure_ascii=False) + "\n")
            count += 1
    return count
