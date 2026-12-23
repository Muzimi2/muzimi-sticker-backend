"""Centralized SQLite connection, write serialization, migrations, and CRUD for the backend."""

from __future__ import annotations

from contextlib import contextmanager
import json
from pathlib import Path
import sqlite3
import threading
import time
from typing import Any, Iterator

import draft.db as draft_db
from shared.paths import CATALOG_DB

# Process-wide re-entrant lock serializing all backend SQLite write transactions.
_DB_WRITE_LOCK = threading.RLock()

BACKEND_SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS review_events (
    event_id INTEGER PRIMARY KEY AUTOINCREMENT,
    draft_key TEXT NOT NULL,
    event_type TEXT NOT NULL,
    from_status TEXT NOT NULL DEFAULT '',
    to_status TEXT NOT NULL DEFAULT '',
    feedback TEXT NOT NULL DEFAULT '',
    scope TEXT NOT NULL DEFAULT '',
    actor TEXT NOT NULL DEFAULT 'user',
    payload_json TEXT NOT NULL DEFAULT '{}',
    created_at TEXT DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_review_events_draft ON review_events(draft_key, event_id);

CREATE TABLE IF NOT EXISTS draft_revisions (
    revision_id INTEGER PRIMARY KEY AUTOINCREMENT,
    draft_key TEXT NOT NULL,
    revision_no INTEGER NOT NULL,
    source TEXT NOT NULL,
    feedback TEXT NOT NULL DEFAULT '',
    telegram_html TEXT NOT NULL,
    preview_config_json TEXT NOT NULL DEFAULT '{}',
    model_used TEXT NOT NULL DEFAULT '',
    created_at TEXT DEFAULT CURRENT_TIMESTAMP
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_draft_revisions_unique
    ON draft_revisions(draft_key, revision_no);

CREATE TABLE IF NOT EXISTS jobs (
    job_id TEXT PRIMARY KEY,
    stage TEXT NOT NULL,
    action TEXT NOT NULL,
    requires_gpu INTEGER NOT NULL DEFAULT 0,
    status TEXT NOT NULL DEFAULT 'queued',
    params_json TEXT NOT NULL DEFAULT '{}',
    progress_current INTEGER NOT NULL DEFAULT 0,
    progress_total INTEGER NOT NULL DEFAULT 0,
    progress_message TEXT NOT NULL DEFAULT '',
    result_json TEXT NOT NULL DEFAULT '{}',
    error_msg TEXT NOT NULL DEFAULT '',
    created_at TEXT DEFAULT CURRENT_TIMESTAMP,
    started_at TEXT NOT NULL DEFAULT '',
    finished_at TEXT NOT NULL DEFAULT '',
    updated_at TEXT DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_jobs_status_created ON jobs(status, created_at);

CREATE TABLE IF NOT EXISTS job_events (
    event_id INTEGER PRIMARY KEY AUTOINCREMENT,
    job_id TEXT NOT NULL,
    event_type TEXT NOT NULL,
    data_json TEXT NOT NULL DEFAULT '{}',
    created_at TEXT DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_job_events_job_id ON job_events(job_id, event_id);
"""

_CHANNEL_POSTS_EXTRA_COLUMNS: tuple[tuple[str, str], ...] = (
    ("is_stale", "INTEGER NOT NULL DEFAULT 0"),
    ("stale_reason", "TEXT NOT NULL DEFAULT ''"),
    ("preview_config_json", "TEXT NOT NULL DEFAULT '{}'"),
    ("current_revision_id", "INTEGER"),
    ("last_feedback", "TEXT NOT NULL DEFAULT ''"),
    ("review_note", "TEXT NOT NULL DEFAULT ''"),
    ("revision_count", "INTEGER NOT NULL DEFAULT 0"),
    ("updated_at", "TEXT DEFAULT CURRENT_TIMESTAMP"),
)


def _is_busy_error(exc: sqlite3.OperationalError) -> bool:
    msg = str(exc).lower()
    return "locked" in msg or "busy" in msg


def _apply_backend_migrations(conn: sqlite3.Connection) -> None:
    """Idempotently ensure draft tables, additive channel_posts columns, and backend tables exist."""
    init_draft_tables = getattr(draft_db, "init_draft_tables", None)
    if callable(init_draft_tables):
        init_draft_tables(conn)

    existing_cols = {
        str(row["name"])
        for row in conn.execute("PRAGMA table_info(channel_posts)").fetchall()
    }
    for col_name, col_ddl in _CHANNEL_POSTS_EXTRA_COLUMNS:
        if col_name not in existing_cols:
            conn.execute(f"ALTER TABLE channel_posts ADD COLUMN {col_name} {col_ddl}")

    conn.executescript(BACKEND_SCHEMA_SQL)


def connect_backend_db(db_path: Path = CATALOG_DB) -> sqlite3.Connection:
    """Open catalog.sqlite with WAL + 30s busy_timeout and ensure backend schema exists."""
    conn = draft_db.connect_draft_db(db_path)
    conn.execute("PRAGMA journal_mode=WAL;")
    conn.execute("PRAGMA synchronous=NORMAL;")
    conn.execute("PRAGMA busy_timeout=30000;")
    _apply_backend_migrations(conn)
    return conn


def init_backend_db(db_path: Path = CATALOG_DB) -> None:
    """Initialize all catalog, draft, and backend tables/columns idempotently."""
    with write_tx(db_path):
        pass


@contextmanager
def write_tx(
    db_path: Path = CATALOG_DB,
    *,
    retries: int = 6,
    base_delay_s: float = 0.05,
) -> Iterator[sqlite3.Connection]:
    """Serialized, busy-retried SQLite write transaction context manager."""
    with _DB_WRITE_LOCK:
        last_exc: sqlite3.OperationalError | None = None
        conn: sqlite3.Connection | None = None
        for attempt in range(max(1, retries)):
            try:
                conn = connect_backend_db(db_path)
                break
            except sqlite3.OperationalError as exc:
                if not _is_busy_error(exc) or attempt == retries - 1:
                    raise
                last_exc = exc
                time.sleep(base_delay_s * (2**attempt))

        if conn is None:  # pragma: no cover - defensive
            raise last_exc or sqlite3.OperationalError("Failed to connect to SQLite database")

        try:
            yield conn
            for attempt in range(max(1, retries)):
                try:
                    conn.commit()
                    break
                except sqlite3.OperationalError as exc:
                    if not _is_busy_error(exc) or attempt == retries - 1:
                        raise
                    time.sleep(base_delay_s * (2**attempt))
        except Exception:
            try:
                conn.rollback()
            except sqlite3.Error:
                pass
            raise
        finally:
            conn.close()


# ---------------------------------------------------------------------------
# JSON decoding helpers
# ---------------------------------------------------------------------------


def _loads_json_dict(raw: Any) -> dict[str, Any]:
    if isinstance(raw, dict):
        return raw
    if not raw:
        return {}
    try:
        parsed = json.loads(raw)
        return parsed if isinstance(parsed, dict) else {}
    except Exception:
        return {}


def _loads_json_list(raw: Any) -> list[Any]:
    if isinstance(raw, list):
        return raw
    if not raw:
        return []
    try:
        parsed = json.loads(raw)
        return parsed if isinstance(parsed, list) else []
    except Exception:
        return []


def decode_job_row(row: sqlite3.Row) -> dict[str, Any]:
    d = dict(row)
    return {
        "job_id": str(d["job_id"]),
        "stage": str(d["stage"]),
        "action": str(d["action"]),
        "requires_gpu": bool(d["requires_gpu"]),
        "status": str(d["status"]),
        "params": _loads_json_dict(d.get("params_json")),
        "progress_current": int(d.get("progress_current") or 0),
        "progress_total": int(d.get("progress_total") or 0),
        "progress_message": str(d.get("progress_message") or ""),
        "result": _loads_json_dict(d.get("result_json")),
        "error_msg": str(d.get("error_msg") or ""),
        "created_at": str(d.get("created_at") or ""),
        "started_at": str(d.get("started_at") or ""),
        "finished_at": str(d.get("finished_at") or ""),
        "updated_at": str(d.get("updated_at") or ""),
    }


def decode_job_event_row(row: sqlite3.Row) -> dict[str, Any]:
    d = dict(row)
    return {
        "event_id": int(d["event_id"]),
        "job_id": str(d["job_id"]),
        "event_type": str(d["event_type"]),
        "data": _loads_json_dict(d.get("data_json")),
        "created_at": str(d.get("created_at") or ""),
    }


def decode_review_event_row(row: sqlite3.Row) -> dict[str, Any]:
    d = dict(row)
    return {
        "event_id": int(d["event_id"]),
        "draft_key": str(d["draft_key"]),
        "event_type": str(d["event_type"]),
        "from_status": str(d.get("from_status") or ""),
        "to_status": str(d.get("to_status") or ""),
        "feedback": str(d.get("feedback") or ""),
        "scope": str(d.get("scope") or ""),
        "actor": str(d.get("actor") or "user"),
        "payload": _loads_json_dict(d.get("payload_json")),
        "created_at": str(d.get("created_at") or ""),
    }


def decode_draft_revision_row(row: sqlite3.Row) -> dict[str, Any]:
    d = dict(row)
    return {
        "revision_id": int(d["revision_id"]),
        "draft_key": str(d["draft_key"]),
        "revision_no": int(d["revision_no"]),
        "source": str(d["source"]),
        "feedback": str(d.get("feedback") or ""),
        "telegram_html": str(d["telegram_html"]),
        "preview_config": _loads_json_dict(d.get("preview_config_json")),
        "model_used": str(d.get("model_used") or ""),
        "created_at": str(d.get("created_at") or ""),
    }


def decode_channel_post_row(row: sqlite3.Row) -> dict[str, Any]:
    d = dict(row)
    d["pack_names"] = _loads_json_list(d.get("pack_names_json"))
    d["pack_urls"] = _loads_json_list(d.get("pack_urls_json"))
    d["manifest_paths"] = _loads_json_list(d.get("manifest_paths_json"))
    d["preview_grid_paths"] = _loads_json_list(d.get("preview_grid_paths_json"))
    d["tg_message_ids"] = _loads_json_list(d.get("tg_message_ids_json"))
    d["preview_config"] = _loads_json_dict(d.get("preview_config_json"))
    d["is_stale"] = bool(d.get("is_stale") or 0)
    d["stale_reason"] = str(d.get("stale_reason") or "")
    d["last_feedback"] = str(d.get("last_feedback") or "")
    d["review_note"] = str(d.get("review_note") or "")
    d["revision_count"] = int(d.get("revision_count") or 0)
    return d


# ---------------------------------------------------------------------------
# Jobs & Job Events CRUD
# ---------------------------------------------------------------------------


def create_job_row(
    conn: sqlite3.Connection,
    *,
    job_id: str,
    stage: str,
    action: str,
    requires_gpu: bool = False,
    params: dict[str, Any] | None = None,
) -> dict[str, Any]:
    conn.execute(
        """
        INSERT INTO jobs (
            job_id, stage, action, requires_gpu, status, params_json,
            created_at, updated_at
        ) VALUES (?, ?, ?, ?, 'queued', ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
        """,
        (
            job_id,
            stage,
            action,
            1 if requires_gpu else 0,
            json.dumps(params or {}, ensure_ascii=False),
        ),
    )
    row = conn.execute("SELECT * FROM jobs WHERE job_id = ?", (job_id,)).fetchone()
    assert row is not None
    return decode_job_row(row)


def get_job_row(conn: sqlite3.Connection, job_id: str) -> dict[str, Any] | None:
    row = conn.execute("SELECT * FROM jobs WHERE job_id = ?", (job_id,)).fetchone()
    return decode_job_row(row) if row is not None else None


def list_job_rows(
    conn: sqlite3.Connection,
    *,
    stage: str | None = None,
    status: str | None = None,
    limit: int = 50,
) -> list[dict[str, Any]]:
    clauses: list[str] = []
    params: list[Any] = []
    if stage:
        clauses.append("stage = ?")
        params.append(stage)
    if status:
        clauses.append("status = ?")
        params.append(status)
    where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
    params.append(max(1, min(limit, 500)))
    rows = conn.execute(
        f"SELECT * FROM jobs {where} ORDER BY created_at DESC, rowid DESC LIMIT ?",
        params,
    ).fetchall()
    return [decode_job_row(r) for r in rows]


def update_job_row(
    conn: sqlite3.Connection,
    job_id: str,
    *,
    status: str | None = None,
    progress_current: int | None = None,
    progress_total: int | None = None,
    progress_message: str | None = None,
    result: dict[str, Any] | None = None,
    error_msg: str | None = None,
    set_started: bool = False,
    set_finished: bool = False,
) -> dict[str, Any] | None:
    sets: list[str] = ["updated_at = CURRENT_TIMESTAMP"]
    params: list[Any] = []
    if status is not None:
        sets.append("status = ?")
        params.append(status)
    if progress_current is not None:
        sets.append("progress_current = ?")
        params.append(int(progress_current))
    if progress_total is not None:
        sets.append("progress_total = ?")
        params.append(int(progress_total))
    if progress_message is not None:
        sets.append("progress_message = ?")
        params.append(str(progress_message)[:1000])
    if result is not None:
        sets.append("result_json = ?")
        params.append(json.dumps(result, ensure_ascii=False))
    if error_msg is not None:
        sets.append("error_msg = ?")
        params.append(str(error_msg)[:2000])
    if set_started:
        sets.append("started_at = CURRENT_TIMESTAMP")
    if set_finished:
        sets.append("finished_at = CURRENT_TIMESTAMP")

    params.append(job_id)
    conn.execute(f"UPDATE jobs SET {', '.join(sets)} WHERE job_id = ?", params)
    return get_job_row(conn, job_id)


def mark_interrupted_jobs(
    conn: sqlite3.Connection,
    *,
    reason: str = "interrupted by server restart",
) -> list[str]:
    """Mark leftover queued/running jobs from a prior server run as failed."""
    rows = conn.execute(
        "SELECT job_id FROM jobs WHERE status IN ('queued', 'running')"
    ).fetchall()
    job_ids = [str(r["job_id"]) for r in rows]
    for jid in job_ids:
        conn.execute(
            """
            UPDATE jobs
            SET status = 'failed',
                error_msg = ?,
                finished_at = CURRENT_TIMESTAMP,
                updated_at = CURRENT_TIMESTAMP
            WHERE job_id = ?
            """,
            (reason, jid),
        )
        append_job_event(
            conn,
            job_id=jid,
            event_type="error",
            data={"status": "failed", "error_msg": reason},
        )
    return job_ids


def append_job_event(
    conn: sqlite3.Connection,
    *,
    job_id: str,
    event_type: str,
    data: dict[str, Any] | None = None,
) -> dict[str, Any]:
    cur = conn.execute(
        """
        INSERT INTO job_events (job_id, event_type, data_json, created_at)
        VALUES (?, ?, ?, CURRENT_TIMESTAMP)
        """,
        (job_id, event_type, json.dumps(data or {}, ensure_ascii=False)),
    )
    row = conn.execute(
        "SELECT * FROM job_events WHERE event_id = ?",
        (cur.lastrowid,),
    ).fetchone()
    assert row is not None
    return decode_job_event_row(row)


def list_job_events(
    conn: sqlite3.Connection,
    job_id: str,
    *,
    after_event_id: int = 0,
    limit: int = 500,
) -> list[dict[str, Any]]:
    rows = conn.execute(
        """
        SELECT * FROM job_events
        WHERE job_id = ? AND event_id > ?
        ORDER BY event_id ASC
        LIMIT ?
        """,
        (job_id, int(after_event_id), max(1, min(limit, 2000))),
    ).fetchall()
    return [decode_job_event_row(r) for r in rows]


# ---------------------------------------------------------------------------
# Review Events & Draft Revisions CRUD
# ---------------------------------------------------------------------------


def add_review_event(
    conn: sqlite3.Connection,
    *,
    draft_key: str,
    event_type: str,
    from_status: str = "",
    to_status: str = "",
    feedback: str = "",
    scope: str = "",
    actor: str = "user",
    payload: dict[str, Any] | None = None,
) -> dict[str, Any]:
    cur = conn.execute(
        """
        INSERT INTO review_events (
            draft_key, event_type, from_status, to_status,
            feedback, scope, actor, payload_json, created_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
        """,
        (
            draft_key,
            event_type,
            from_status,
            to_status,
            feedback,
            scope,
            actor,
            json.dumps(payload or {}, ensure_ascii=False),
        ),
    )
    row = conn.execute(
        "SELECT * FROM review_events WHERE event_id = ?",
        (cur.lastrowid,),
    ).fetchone()
    assert row is not None
    return decode_review_event_row(row)


def list_review_events(
    conn: sqlite3.Connection,
    draft_key: str,
    *,
    limit: int = 100,
) -> list[dict[str, Any]]:
    rows = conn.execute(
        """
        SELECT * FROM review_events
        WHERE draft_key = ?
        ORDER BY event_id DESC
        LIMIT ?
        """,
        (draft_key, max(1, min(limit, 500))),
    ).fetchall()
    return [decode_review_event_row(r) for r in rows]


def add_draft_revision(
    conn: sqlite3.Connection,
    *,
    draft_key: str,
    source: str,
    telegram_html: str,
    feedback: str = "",
    preview_config: dict[str, Any] | None = None,
    model_used: str = "",
) -> dict[str, Any]:
    max_row = conn.execute(
        "SELECT COALESCE(MAX(revision_no), 0) AS max_no FROM draft_revisions WHERE draft_key = ?",
        (draft_key,),
    ).fetchone()
    next_no = int(max_row["max_no"]) + 1 if max_row else 1

    cur = conn.execute(
        """
        INSERT INTO draft_revisions (
            draft_key, revision_no, source, feedback,
            telegram_html, preview_config_json, model_used, created_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
        """,
        (
            draft_key,
            next_no,
            source,
            feedback,
            telegram_html,
            json.dumps(preview_config or {}, ensure_ascii=False),
            model_used,
        ),
    )
    revision_id = int(cur.lastrowid)
    conn.execute(
        """
        UPDATE channel_posts
        SET current_revision_id = ?,
            revision_count = ?,
            updated_at = CURRENT_TIMESTAMP
        WHERE draft_key = ?
        """,
        (revision_id, next_no, draft_key),
    )
    row = conn.execute(
        "SELECT * FROM draft_revisions WHERE revision_id = ?",
        (revision_id,),
    ).fetchone()
    assert row is not None
    return decode_draft_revision_row(row)


def get_draft_revision(
    conn: sqlite3.Connection,
    draft_key: str,
    revision_id: int,
) -> dict[str, Any] | None:
    row = conn.execute(
        "SELECT * FROM draft_revisions WHERE draft_key = ? AND revision_id = ?",
        (draft_key, int(revision_id)),
    ).fetchone()
    return decode_draft_revision_row(row) if row is not None else None


def list_draft_revisions(
    conn: sqlite3.Connection,
    draft_key: str,
    *,
    limit: int = 100,
) -> list[dict[str, Any]]:
    rows = conn.execute(
        """
        SELECT * FROM draft_revisions
        WHERE draft_key = ?
        ORDER BY revision_no DESC
        LIMIT ?
        """,
        (draft_key, max(1, min(limit, 500))),
    ).fetchall()
    return [decode_draft_revision_row(r) for r in rows]


# ---------------------------------------------------------------------------
# Channel Posts review-state helpers & DB status summary
# ---------------------------------------------------------------------------


def get_channel_post_row(conn: sqlite3.Connection, draft_key: str) -> dict[str, Any] | None:
    row = conn.execute(
        "SELECT * FROM channel_posts WHERE draft_key = ?",
        (draft_key,),
    ).fetchone()
    return decode_channel_post_row(row) if row is not None else None


def update_channel_post_review_state(
    conn: sqlite3.Connection,
    draft_key: str,
    *,
    status: str | None = None,
    is_stale: bool | None = None,
    stale_reason: str | None = None,
    preview_config: dict[str, Any] | None = None,
    current_revision_id: int | None = None,
    last_feedback: str | None = None,
    review_note: str | None = None,
    error_msg: str | None = None,
) -> dict[str, Any] | None:
    sets: list[str] = ["updated_at = CURRENT_TIMESTAMP"]
    params: list[Any] = []
    if status is not None:
        sets.append("status = ?")
        params.append(status)
    if is_stale is not None:
        sets.append("is_stale = ?")
        params.append(1 if is_stale else 0)
    if stale_reason is not None:
        sets.append("stale_reason = ?")
        params.append(stale_reason[:500])
    if preview_config is not None:
        sets.append("preview_config_json = ?")
        params.append(json.dumps(preview_config, ensure_ascii=False))
    if current_revision_id is not None:
        sets.append("current_revision_id = ?")
        params.append(int(current_revision_id))
    if last_feedback is not None:
        sets.append("last_feedback = ?")
        params.append(last_feedback[:2000])
    if review_note is not None:
        sets.append("review_note = ?")
        params.append(review_note[:2000])
    if error_msg is not None:
        sets.append("error_msg = ?")
        params.append(error_msg[:1000])

    params.append(draft_key)
    conn.execute(f"UPDATE channel_posts SET {', '.join(sets)} WHERE draft_key = ?", params)
    return get_channel_post_row(conn, draft_key)


def mark_drafts_stale_for_pack(
    conn: sqlite3.Connection,
    pack_identifier: str,
    *,
    reason: str = "pack_updated",
) -> list[str]:
    """Mark all channel_posts linked to `pack_identifier` (short_name, slug, or manifest) stale."""
    rows = conn.execute(
        "SELECT draft_key, status, pack_names_json, manifest_paths_json FROM channel_posts"
    ).fetchall()
    affected: list[str] = []
    needle = pack_identifier.strip().lower()
    if not needle:
        return affected

    for row in rows:
        pack_names = [str(p).lower() for p in _loads_json_list(row["pack_names_json"])]
        manifest_paths = [str(p).lower() for p in _loads_json_list(row["manifest_paths_json"])]
        matched = any(needle == p or needle in p for p in pack_names) or any(
            needle in mp for mp in manifest_paths
        )
        if not matched:
            continue

        draft_key = str(row["draft_key"])
        current_status = str(row["status"])
        conn.execute(
            """
            UPDATE channel_posts
            SET is_stale = 1,
                stale_reason = ?,
                updated_at = CURRENT_TIMESTAMP
            WHERE draft_key = ?
            """,
            (reason, draft_key),
        )
        add_review_event(
            conn,
            draft_key=draft_key,
            event_type="stale_marked",
            from_status=current_status,
            to_status=current_status,
            feedback=reason,
            scope="pack_items",
            actor="system",
            payload={"pack_identifier": pack_identifier},
        )
        affected.append(draft_key)
    return affected


def get_db_status_counts(conn: sqlite3.Connection) -> dict[str, Any]:
    """Return aggregate non-secret counts across catalog, pack, draft, and job tables."""
    def _count(table: str, where: str = "") -> int:
        sql = f"SELECT COUNT(*) AS cnt FROM {table}"
        if where:
            sql += f" WHERE {where}"
        row = conn.execute(sql).fetchone()
        return int(row["cnt"]) if row else 0

    def _group_counts(table: str, col: str) -> dict[str, int]:
        rows = conn.execute(f"SELECT {col} AS k, COUNT(*) AS cnt FROM {table} GROUP BY {col}").fetchall()
        return {str(r["k"] or ""): int(r["cnt"]) for r in rows}

    return {
        "stickers_total": _count("stickers"),
        "stickers_unique": _count("stickers", "is_duplicate = 0"),
        "conversions_done": _count("conversions", "status = 'done'"),
        "conversions_failed": _count("conversions", "status = 'failed'"),
        "sticker_tags_total": _count("sticker_tags"),
        "sticker_tags_reviewed": _count("sticker_tags", "reviewed = 1"),
        "tg_packs_total": _count("tg_packs"),
        "channel_posts_total": _count("channel_posts"),
        "channel_posts_stale": _count("channel_posts", "is_stale = 1"),
        "channel_posts_by_status": _group_counts("channel_posts", "status"),
        "jobs_by_status": _group_counts("jobs", "status"),
    }
