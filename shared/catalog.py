"""SQLite catalog database for sticker collection, deduplication, and taxonomy."""

from __future__ import annotations

import json
import sqlite3
import time
from pathlib import Path
from typing import Any, Callable, TypeVar

from shared.paths import CATALOG_DB

_T = TypeVar("_T")


def sqlite_retry(
    fn: Callable[[], _T],
    *,
    retries: int = 8,
    base_delay: float = 0.25,
    max_delay: float = 5.0,
) -> _T:
    """Retry a SQLite callable on transient SQLITE_BUSY / SQLITE_LOCKED operational errors."""
    delay = base_delay
    for attempt in range(max(1, retries)):
        try:
            return fn()
        except sqlite3.OperationalError as exc:
            msg = str(exc).lower()
            if ("locked" in msg or "busy" in msg) and attempt + 1 < retries:
                time.sleep(delay)
                delay = min(delay * 1.8, max_delay)
                continue
            raise
    raise RuntimeError("SQLite retry exhausted")

SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS stickers (
    sticker_id INTEGER PRIMARY KEY,
    source_site TEXT NOT NULL DEFAULT 'touhou-sticker.cn',
    work_major TEXT NOT NULL DEFAULT '',
    work TEXT NOT NULL,
    work_minor TEXT NOT NULL,
    character_id INTEGER,
    character_name TEXT NOT NULL,
    artist_id INTEGER,
    artist_name TEXT NOT NULL,
    version TEXT DEFAULT '',
    version_confidence REAL DEFAULT 0.0,
    version_method TEXT DEFAULT '',
    commissioner_id INTEGER,
    commissioner_name TEXT DEFAULT '',
    action_desc TEXT DEFAULT '',
    emotion TEXT DEFAULT '',
    scene_tags TEXT DEFAULT '[]',
    upload_time TEXT DEFAULT '',
    gif_url TEXT NOT NULL,
    thumb_url TEXT DEFAULT '',
    staging_path TEXT DEFAULT '',
    local_path TEXT DEFAULT '',
    file_size INTEGER DEFAULT 0,
    sha256 TEXT DEFAULT '',
    dhash TEXT DEFAULT '',
    is_duplicate INTEGER DEFAULT 0,
    duplicate_of INTEGER,
    width INTEGER DEFAULT 0,
    height INTEGER DEFAULT 0,
    n_frames INTEGER DEFAULT 0,
    durations_json TEXT DEFAULT '[]',
    status TEXT NOT NULL DEFAULT 'pending',
    error_msg TEXT DEFAULT '',
    updated_at TEXT DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_stickers_artist ON stickers(artist_id, artist_name);
CREATE INDEX IF NOT EXISTS idx_stickers_character ON stickers(character_id, character_name);
CREATE INDEX IF NOT EXISTS idx_stickers_taxonomy ON stickers(work_major, work, work_minor, character_name, artist_name, version);
CREATE INDEX IF NOT EXISTS idx_stickers_sha256 ON stickers(sha256);
CREATE INDEX IF NOT EXISTS idx_stickers_dhash ON stickers(dhash);
CREATE INDEX IF NOT EXISTS idx_stickers_status ON stickers(status);
"""


def connect_catalog(db_path: Path = CATALOG_DB) -> sqlite3.Connection:
    """Open (and initialize if needed) the SQLite catalog database."""
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(db_path), timeout=30.0)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL;")
    conn.execute("PRAGMA synchronous=NORMAL;")
    conn.execute("PRAGMA busy_timeout=30000;")
    conn.executescript(SCHEMA_SQL)
    return conn


def upsert_metadata_records(
    conn: sqlite3.Connection,
    records: list[dict[str, Any]],
    chars_by_id: dict[int, dict[str, Any]],
    work_major: str = "",
    work: str = "东方Project",
) -> int:
    """Insert or update site metadata records without overwriting download/version fields."""
    rows = []
    for r in records:
        char_info = chars_by_id.get(r["character_id"], {})
        work_minor = char_info.get("series") or "未分类系列"
        rows.append(
            (
                int(r["sticker_id"]),
                "touhou-sticker.cn",
                work_major,
                work,
                work_minor,
                int(r["character_id"]),
                str(r["character_name"]),
                int(r["artist_id"]) if r.get("artist_id") is not None else None,
                str(r.get("artist_name") or "未知画师"),
                int(r["commissioner_id"]) if r.get("commissioner_id") is not None else None,
                str(r.get("commissioner_name") or ""),
                str(r.get("action_desc") or ""),
                str(r.get("emotion") or ""),
                json.dumps(r.get("scene_tags") or [], ensure_ascii=False),
                str(r.get("upload_time") or ""),
                str(r["gif_url"]),
                str(r.get("thumb_url") or ""),
            )
        )

    conn.executemany(
        """
        INSERT INTO stickers (
            sticker_id, source_site, work_major, work, work_minor,
            character_id, character_name, artist_id, artist_name,
            commissioner_id, commissioner_name, action_desc, emotion,
            scene_tags, upload_time, gif_url, thumb_url
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(sticker_id) DO UPDATE SET
            work_major=excluded.work_major,
            work=excluded.work,
            work_minor=excluded.work_minor,
            character_id=excluded.character_id,
            character_name=excluded.character_name,
            artist_id=excluded.artist_id,
            artist_name=excluded.artist_name,
            commissioner_id=excluded.commissioner_id,
            commissioner_name=excluded.commissioner_name,
            action_desc=excluded.action_desc,
            emotion=excluded.emotion,
            scene_tags=excluded.scene_tags,
            upload_time=excluded.upload_time,
            gif_url=excluded.gif_url,
            thumb_url=excluded.thumb_url,
            updated_at=CURRENT_TIMESTAMP
        """,
        rows,
    )
    conn.commit()
    return len(rows)


def recompute_exact_duplicates(conn: sqlite3.Connection) -> tuple[int, int]:
    """Mark exact SHA-256 duplicates deterministically (lowest sticker_id is canonical)."""
    conn.execute("UPDATE stickers SET is_duplicate = 0, duplicate_of = NULL WHERE sha256 != ''")
    rows = conn.execute(
        """
        SELECT sticker_id, sha256
        FROM stickers
        WHERE sha256 != ''
        ORDER BY sticker_id ASC
        """
    ).fetchall()

    seen: dict[str, int] = {}
    dup_updates: list[tuple[int, int]] = []
    for row in rows:
        sha = row["sha256"]
        sid = row["sticker_id"]
        if sha in seen:
            dup_updates.append((seen[sha], sid))
        else:
            seen[sha] = sid

    if dup_updates:
        conn.executemany(
            "UPDATE stickers SET is_duplicate = 1, duplicate_of = ? WHERE sticker_id = ?",
            dup_updates,
        )
    conn.commit()
    return len(seen), len(dup_updates)


STICKER_TAGS_SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS sticker_tags (
    item_key TEXT PRIMARY KEY,
    sticker_id INTEGER,
    webm_path TEXT NOT NULL,
    webm_sha256 TEXT DEFAULT '',
    keyframes_path TEXT DEFAULT '',
    ai_emoji_list TEXT DEFAULT '[]',
    ai_keywords TEXT DEFAULT '[]',
    ai_caption TEXT DEFAULT '',
    emoji_list TEXT DEFAULT '[]',
    keywords TEXT DEFAULT '[]',
    caption TEXT DEFAULT '',
    tagger_provider TEXT DEFAULT '',
    tagger_model TEXT DEFAULT '',
    reviewed INTEGER DEFAULT 0,
    excluded INTEGER DEFAULT 0,
    updated_at TEXT DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_sticker_tags_sid ON sticker_tags(sticker_id);
CREATE INDEX IF NOT EXISTS idx_sticker_tags_reviewed ON sticker_tags(reviewed);
"""


def connect_tags_db(db_path: Path = CATALOG_DB) -> sqlite3.Connection:
    """Open catalog.sqlite and ensure stickers + sticker_tags tables exist."""
    conn = connect_catalog(db_path)
    conn.executescript(STICKER_TAGS_SCHEMA_SQL)
    return conn


def make_item_key(sticker_id: int | None, webm_path: Path) -> str:
    """Return deterministic primary key for a sticker item in tagger/pack ledger and manifest."""
    if sticker_id is not None:
        return f"sid:{int(sticker_id)}"
    return f"file:{webm_path.as_posix()}"


def upsert_sticker_tag(
    conn: sqlite3.Connection,
    *,
    item_key: str,
    sticker_id: int | None,
    webm_path: Path,
    webm_sha256: str = "",
    keyframes_path: Path | None = None,
    ai_emoji_list: list[str] | None = None,
    ai_keywords: list[str] | None = None,
    ai_caption: str | None = None,
    emoji_list: list[str],
    keywords: list[str],
    caption: str = "",
    tagger_provider: str = "",
    tagger_model: str = "",
    reviewed: bool = False,
    excluded: bool = False,
) -> None:
    """Insert or update sticker tagging record, preserving AI baseline when reviewing."""
    existing = conn.execute(
        "SELECT ai_emoji_list, ai_keywords, ai_caption, keyframes_path, tagger_provider, tagger_model "
        "FROM sticker_tags WHERE item_key = ?",
        (item_key,),
    ).fetchone()

    ai_em_json = (
        json.dumps(ai_emoji_list, ensure_ascii=False)
        if ai_emoji_list is not None
        else (existing["ai_emoji_list"] if existing else json.dumps(emoji_list, ensure_ascii=False))
    )
    ai_kw_json = (
        json.dumps(ai_keywords, ensure_ascii=False)
        if ai_keywords is not None
        else (existing["ai_keywords"] if existing else json.dumps(keywords, ensure_ascii=False))
    )
    ai_cap_str = (
        ai_caption
        if ai_caption is not None
        else (existing["ai_caption"] if existing else caption)
    )
    kf_str = str(keyframes_path) if keyframes_path else (existing["keyframes_path"] if existing else "")
    prov_str = tagger_provider or (existing["tagger_provider"] if existing else "")
    model_str = tagger_model or (existing["tagger_model"] if existing else "")

    conn.execute(
        """
        INSERT INTO sticker_tags (
            item_key, sticker_id, webm_path, webm_sha256, keyframes_path,
            ai_emoji_list, ai_keywords, ai_caption,
            emoji_list, keywords, caption,
            tagger_provider, tagger_model, reviewed, excluded, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
        ON CONFLICT(item_key) DO UPDATE SET
            sticker_id=excluded.sticker_id,
            webm_path=excluded.webm_path,
            webm_sha256=CASE WHEN excluded.webm_sha256 != '' THEN excluded.webm_sha256 ELSE sticker_tags.webm_sha256 END,
            keyframes_path=excluded.keyframes_path,
            ai_emoji_list=excluded.ai_emoji_list,
            ai_keywords=excluded.ai_keywords,
            ai_caption=excluded.ai_caption,
            emoji_list=excluded.emoji_list,
            keywords=excluded.keywords,
            caption=excluded.caption,
            tagger_provider=excluded.tagger_provider,
            tagger_model=excluded.tagger_model,
            reviewed=excluded.reviewed,
            excluded=excluded.excluded,
            updated_at=CURRENT_TIMESTAMP
        """,
        (
            item_key,
            sticker_id,
            str(webm_path),
            webm_sha256,
            kf_str,
            ai_em_json,
            ai_kw_json,
            ai_cap_str,
            json.dumps(emoji_list, ensure_ascii=False),
            json.dumps(keywords, ensure_ascii=False),
            caption,
            prov_str,
            model_str,
            1 if reviewed else 0,
            1 if excluded else 0,
        ),
    )
