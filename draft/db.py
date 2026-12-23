"""SQLite ledger extension (`channel_posts`) for Stage 4 draft archiving and publishing status."""

from __future__ import annotations

import json
from pathlib import Path
import sqlite3
from typing import Any

from pack.db import connect_pack_db
from shared.paths import CATALOG_DB

DRAFT_VALID_STATUSES: tuple[str, ...] = (
    "draft",
    "pending_review",
    "rejected",
    "revising",
    "published",
    "failed",
)

DRAFT_SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS channel_posts (
    draft_key TEXT PRIMARY KEY,
    character_name TEXT NOT NULL DEFAULT '',
    artist_name TEXT NOT NULL DEFAULT '',
    variant TEXT NOT NULL DEFAULT '',
    title TEXT NOT NULL,
    pack_names_json TEXT NOT NULL DEFAULT '[]',
    pack_urls_json TEXT NOT NULL DEFAULT '[]',
    manifest_paths_json TEXT NOT NULL DEFAULT '[]',
    sticker_count INTEGER NOT NULL DEFAULT 0,
    draft_dir TEXT NOT NULL DEFAULT '',
    post_draft_path TEXT NOT NULL DEFAULT '',
    preview_grid_paths_json TEXT NOT NULL DEFAULT '[]',
    animated_grid_path TEXT NOT NULL DEFAULT '',
    channel_id TEXT NOT NULL DEFAULT '@muzimi2',
    status TEXT NOT NULL DEFAULT 'draft',
    tg_message_ids_json TEXT NOT NULL DEFAULT '[]',
    error_msg TEXT NOT NULL DEFAULT '',
    published_at TEXT DEFAULT '',
    is_stale INTEGER NOT NULL DEFAULT 0,
    stale_reason TEXT NOT NULL DEFAULT '',
    preview_config_json TEXT NOT NULL DEFAULT '{}',
    current_revision_id INTEGER,
    last_feedback TEXT NOT NULL DEFAULT '',
    updated_at TEXT DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_channel_posts_status ON channel_posts(status);
CREATE INDEX IF NOT EXISTS idx_channel_posts_char ON channel_posts(artist_name, character_name);
"""

_CHANNEL_POSTS_ADDITIVE_COLUMNS: tuple[tuple[str, str], ...] = (
    ("animated_grid_path", "TEXT NOT NULL DEFAULT ''"),
    ("is_stale", "INTEGER NOT NULL DEFAULT 0"),
    ("stale_reason", "TEXT NOT NULL DEFAULT ''"),
    ("preview_config_json", "TEXT NOT NULL DEFAULT '{}'"),
    ("current_revision_id", "INTEGER"),
    ("last_feedback", "TEXT NOT NULL DEFAULT ''"),
    ("updated_at", "TEXT DEFAULT CURRENT_TIMESTAMP"),
)


def init_draft_tables(conn: sqlite3.Connection) -> None:
    """Ensure `channel_posts` table and additive review/revision columns exist idempotently."""
    conn.executescript(DRAFT_SCHEMA_SQL)
    cols = {r["name"] for r in conn.execute("PRAGMA table_info(channel_posts)").fetchall()}
    for col_name, col_def in _CHANNEL_POSTS_ADDITIVE_COLUMNS:
        if col_name not in cols:
            conn.execute(f"ALTER TABLE channel_posts ADD COLUMN {col_name} {col_def}")


def connect_draft_db(db_path: Path = CATALOG_DB) -> sqlite3.Connection:
    """Open catalog.sqlite and ensure stickers, conversions, pack, and channel_posts tables exist."""
    conn = connect_pack_db(db_path)
    init_draft_tables(conn)
    return conn


def _decode_row(row: sqlite3.Row) -> dict[str, Any]:
    d = dict(row)
    for src, dst in (
        ("pack_names_json", "pack_names"),
        ("pack_urls_json", "pack_urls"),
        ("manifest_paths_json", "manifest_paths"),
        ("preview_grid_paths_json", "preview_grid_paths"),
        ("tg_message_ids_json", "tg_message_ids"),
    ):
        try:
            d[dst] = json.loads(d.get(src) or "[]")
        except Exception:
            d[dst] = []
    try:
        cfg = json.loads(d.get("preview_config_json") or "{}")
        d["preview_config"] = cfg if isinstance(cfg, dict) else {}
    except Exception:
        d["preview_config"] = {}
    d["is_stale"] = bool(d.get("is_stale") or 0)
    return d


def upsert_channel_post(
    conn: sqlite3.Connection,
    *,
    draft_key: str,
    character_name: str,
    artist_name: str,
    variant: str = "",
    title: str,
    pack_names: list[str],
    pack_urls: list[str],
    manifest_paths: list[str],
    sticker_count: int,
    draft_dir: Path,
    post_draft_path: Path,
    preview_grid_paths: list[Path],
    animated_grid_path: Path | None = None,
    channel_id: str = "@muzimi2",
    status: str | None = None,
    preview_config: dict[str, Any] | None = None,
    is_stale: bool | None = None,
    stale_reason: str | None = None,
) -> None:
    """Insert or update a channel post draft while preserving existing status/config unless overridden."""
    existing = conn.execute(
        "SELECT status, tg_message_ids_json, published_at, is_stale, stale_reason, preview_config_json "
        "FROM channel_posts WHERE draft_key = ?",
        (draft_key,),
    ).fetchone()

    final_status = status or (str(existing["status"]) if existing else "draft")
    if final_status not in DRAFT_VALID_STATUSES:
        raise ValueError(f"Invalid channel_posts status: {final_status!r}")
    final_is_stale = (
        (1 if is_stale else 0)
        if is_stale is not None
        else (int(existing["is_stale"] or 0) if existing else 0)
    )
    final_stale_reason = (
        stale_reason
        if stale_reason is not None
        else (str(existing["stale_reason"] or "") if existing else "")
    )
    final_preview_cfg_json = (
        json.dumps(preview_config, ensure_ascii=False)
        if preview_config is not None
        else (str(existing["preview_config_json"] or "{}") if existing else "{}")
    )
    conn.execute(
        """
        INSERT INTO channel_posts (
            draft_key, character_name, artist_name, variant, title,
            pack_names_json, pack_urls_json, manifest_paths_json, sticker_count,
            draft_dir, post_draft_path, preview_grid_paths_json, animated_grid_path,
            channel_id, status, is_stale, stale_reason, preview_config_json, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
        ON CONFLICT(draft_key) DO UPDATE SET
            character_name=excluded.character_name,
            artist_name=excluded.artist_name,
            variant=excluded.variant,
            title=excluded.title,
            pack_names_json=excluded.pack_names_json,
            pack_urls_json=excluded.pack_urls_json,
            manifest_paths_json=excluded.manifest_paths_json,
            sticker_count=excluded.sticker_count,
            draft_dir=excluded.draft_dir,
            post_draft_path=excluded.post_draft_path,
            preview_grid_paths_json=excluded.preview_grid_paths_json,
            animated_grid_path=excluded.animated_grid_path,
            channel_id=excluded.channel_id,
            status=excluded.status,
            is_stale=excluded.is_stale,
            stale_reason=excluded.stale_reason,
            preview_config_json=excluded.preview_config_json,
            updated_at=CURRENT_TIMESTAMP
        """,
        (
            draft_key,
            character_name,
            artist_name,
            variant,
            title,
            json.dumps(pack_names, ensure_ascii=False),
            json.dumps(pack_urls, ensure_ascii=False),
            json.dumps(manifest_paths, ensure_ascii=False),
            int(sticker_count),
            str(draft_dir),
            str(post_draft_path),
            json.dumps([str(p) for p in preview_grid_paths], ensure_ascii=False),
            str(animated_grid_path) if animated_grid_path else "",
            channel_id,
            final_status,
            final_is_stale,
            final_stale_reason,
            final_preview_cfg_json,
        ),
    )


def get_channel_post(conn: sqlite3.Connection, draft_key: str) -> dict[str, Any] | None:
    row = conn.execute("SELECT * FROM channel_posts WHERE draft_key = ?", (draft_key,)).fetchone()
    return _decode_row(row) if row is not None else None


def list_channel_posts(
    conn: sqlite3.Connection,
    *,
    artist: str | None = None,
    character: str | None = None,
    status: str | None = None,
) -> list[dict[str, Any]]:
    clauses: list[str] = []
    params: list[Any] = []
    if artist:
        clauses.append("artist_name = ?")
        params.append(artist)
    if character:
        clauses.append("character_name = ?")
        params.append(character)
    if status:
        clauses.append("status = ?")
        params.append(status)
    where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
    rows = conn.execute(
        f"SELECT * FROM channel_posts {where} ORDER BY updated_at DESC, draft_key ASC",
        params,
    ).fetchall()
    return [_decode_row(r) for r in rows]


def mark_post_published(
    conn: sqlite3.Connection,
    *,
    draft_key: str,
    channel_id: str,
    message_ids: list[int],
) -> None:
    conn.execute(
        """
        UPDATE channel_posts
        SET status = 'published',
            channel_id = ?,
            tg_message_ids_json = ?,
            error_msg = '',
            published_at = CURRENT_TIMESTAMP,
            updated_at = CURRENT_TIMESTAMP
        WHERE draft_key = ?
        """,
        (channel_id, json.dumps([int(m) for m in message_ids]), draft_key),
    )


def mark_post_failed(
    conn: sqlite3.Connection,
    *,
    draft_key: str,
    error_msg: str,
) -> None:
    conn.execute(
        """
        UPDATE channel_posts
        SET status = 'failed',
            error_msg = ?,
            updated_at = CURRENT_TIMESTAMP
        WHERE draft_key = ?
        """,
        (error_msg[:1000], draft_key),
    )
