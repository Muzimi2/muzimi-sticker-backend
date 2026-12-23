"""Local editorial ledger, one-use approvals and permanent publication snapshots."""

from __future__ import annotations

from contextlib import closing
from datetime import datetime, timezone
from hashlib import sha256
import json
from pathlib import Path
import sqlite3
import time
from typing import Any
from uuid import uuid4

from fastapi import HTTPException

from draft.db import mark_post_published
from server.config import BackendSettings
from server.db import add_review_event, connect_backend_db, decode_channel_post_row, write_tx
from server.media import resolve_safe_library_path
from server.schemas import (
    IdeaCreate, IdeaListResponse, IdeaOut, IdeaPatch, PublicationListResponse,
    PublicationOut, ReconcilePublicationRequest,
)

PREFLIGHT_TTL = 300
UNCERTAIN = "Telegram result uncertain. Check the remote result and reconcile before retrying."


def digest(value: Any) -> str:
    return sha256(json.dumps(value, sort_keys=True, ensure_ascii=False).encode()).hexdigest()


def now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def ensure_tables(conn: sqlite3.Connection) -> None:
    """Idempotently create editorial ledger tables without mutating approval state."""
    # No cascading FK to mutable drafts or ephemeral jobs: a rebuild/cleanup must not
    # change the published copy, reviewed media, or links from the editorial board.
    conn.execute("""CREATE TABLE IF NOT EXISTS editorial_ideas (
        idea_id TEXT PRIMARY KEY, data TEXT NOT NULL, updated_at TEXT NOT NULL)""")
    conn.execute("""CREATE TABLE IF NOT EXISTS publications (
        publication_id TEXT PRIMARY KEY, draft_key TEXT NOT NULL, status TEXT NOT NULL,
        snapshot TEXT NOT NULL, media_hashes TEXT NOT NULL, message_ids TEXT NOT NULL,
        created_at TEXT NOT NULL, published_at TEXT NOT NULL DEFAULT '')""")
    conn.execute("CREATE INDEX IF NOT EXISTS publications_by_draft ON publications(draft_key, status)")
    conn.execute("""CREATE TABLE IF NOT EXISTS remote_approvals (
        kind TEXT NOT NULL, target TEXT NOT NULL, actor TEXT NOT NULL, fingerprint TEXT NOT NULL,
        preflight_id TEXT NOT NULL UNIQUE, expires_at REAL NOT NULL, phase TEXT NOT NULL,
        PRIMARY KEY (kind, target))""")


def ensure_schema(conn: sqlite3.Connection) -> None:
    """Startup recovery inside the caller's write transaction."""
    ensure_tables(conn)
    # A process interrupted between a send and its local commit cannot assert failure.
    conn.execute("UPDATE remote_approvals SET phase='uncertain' WHERE phase='sending'")
    conn.execute("DELETE FROM remote_approvals WHERE phase IN ('queued','ready')")
    _import_legacy(conn)


def _import_legacy(conn: sqlite3.Connection) -> None:
    # Older versions stored only IDs and timestamps. Never present today's copy or
    # media as historical evidence. Include older force sends retained in the audit log.
    tables = {
        str(row[0])
        for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
    }
    def store(post: dict[str, Any], channel: str, raw_ids: Any, when: str, media: str) -> None:
        ids = [i for i in raw_ids if type(i) is int and i > 0] if isinstance(raw_ids, list) else []
        key = post["draft_key"]
        if conn.execute("""SELECT 1 FROM publications WHERE draft_key=? AND status='published'
                AND json_extract(snapshot,'$.channel_id')=? AND message_ids=?""",
                (key, channel, json.dumps(ids))).fetchone():
            return
        pid = "legacy-" + digest([key, channel, ids])
        record = PublicationOut(
            publication_id=pid, draft_key=key, channel_id=channel, media_type=media,
            title=post.get("title") or key, artist_name=post.get("artist_name") or "",
            character_name=post.get("character_name") or "", sticker_count=post.get("sticker_count") or 0,
            pack_names=[str(p) for p in post.get("pack_names", [])],
            pack_urls=[str(p) for p in post.get("pack_urls", [])], message_ids=ids,
            status="published", legacy=True, published_at=when,
        )
        conn.execute("INSERT OR IGNORE INTO publications VALUES(?,?,'published',?,'[]',?,?,?)",
                     (pid, key, record.model_dump_json(), json.dumps(ids), when, when))

    if "review_events" in tables:
        for row in conn.execute("""SELECT draft_key,payload_json,created_at FROM review_events
                WHERE event_type='approved_published'"""):
            if "channel_posts" not in tables:
                post = None
            else:
                post = conn.execute("SELECT * FROM channel_posts WHERE draft_key=?", (row["draft_key"],)).fetchone()
            try:
                payload = json.loads(row["payload_json"])
            except (TypeError, ValueError):
                continue
            if not isinstance(payload, dict) or payload.get("publication_id") or not payload.get("message_ids"):
                continue
            data = decode_channel_post_row(post) if post else {"draft_key": row["draft_key"]}
            store(data, str(payload.get("channel_id") or data.get("channel_id") or ""),
                  payload["message_ids"], row["created_at"] or "", str(payload.get("media_type") or "unknown"))
    if "channel_posts" in tables:
        for row in conn.execute("SELECT * FROM channel_posts WHERE status='published' OR published_at<>''"):
            post = decode_channel_post_row(row)
            store(post, post["channel_id"], post["tg_message_ids"], post["published_at"] or "", "unknown")


def check_available(conn: sqlite3.Connection, kind: str, target: str) -> None:
    row = conn.execute("SELECT phase FROM remote_approvals WHERE kind=? AND target=?", (kind, target)).fetchone()
    if row and row[0] != "ready":
        raise HTTPException(409, UNCERTAIN if row[0] == "uncertain" else "Already queued or sending.")


def record_check(conn: sqlite3.Connection, kind: str, target: str, actor: str, fingerprint: str) -> str | None:
    check_available(conn, kind, target)
    conn.execute("DELETE FROM remote_approvals WHERE kind=? AND target=? AND phase='ready'", (kind, target))
    if not fingerprint:
        return None
    pid = uuid4().hex
    conn.execute("INSERT INTO remote_approvals VALUES (?,?,?,?,?,?,'ready')",
                 (kind, target, actor, fingerprint, pid, time.time() + PREFLIGHT_TTL))
    return pid


def consume(conn: sqlite3.Connection, kind: str, target: str, actor: str, fingerprint: str,
            preflight_id: str | None) -> str:
    # Formal writes must present the exact non-empty preflight id from a fresh dry-run.
    pid = str(preflight_id or "").strip()
    if not pid:
        check_available(conn, kind, target)
        raise HTTPException(409, "Explicit preflight_id from a dry-run is required.")
    # Compare and claim in the same SQLite write, including across separate callers.
    phase = "queued" if kind == "sync" else "sending"
    row = conn.execute("""UPDATE remote_approvals SET phase=? WHERE kind=? AND target=?
        AND actor=? AND fingerprint=? AND phase='ready' AND expires_at>?
        AND preflight_id=? RETURNING preflight_id""",
        (phase, kind, target, actor, fingerprint, time.time(), pid)).fetchone()
    if not row:
        check_available(conn, kind, target)
        raise HTTPException(409, "Missing, expired or changed preflight. Review a new dry-run first.")
    return row[0]


def manifest_digest(settings: BackendSettings, path: Path) -> str:
    root = settings.library_root.resolve()
    if (path.name != "manifest.json" or not path.resolve().is_relative_to(root)
            or path.resolve() != path.absolute() or "_inbox" in path.resolve().relative_to(root).parts):
        raise PermissionError("Unsafe manifest path.")
    return sha256(path.read_bytes()).hexdigest()


def archive_directory(settings: BackendSettings, pid: str) -> Path:
    root = settings.library_root.resolve()
    path = root / "_collections" / "_publications" / "draft" / pid
    if path.resolve() != path or not path.is_relative_to(root):
        raise HTTPException(409, "Unsafe archive location.")
    return path


def archive_media(settings: BackendSettings, pid: str, index: int) -> Path:
    with closing(connect_backend_db(settings.catalog_db)) as conn:
        row = conn.execute("""SELECT media_hashes FROM publications
            WHERE publication_id=? AND status IN ('published','uncertain')""", (pid,)).fetchone()
    hashes = json.loads(row[0]) if row else []
    if index < 0 or index >= len(hashes):
        raise HTTPException(404, "Archived media not found.")
    suffix, expected = hashes[index]
    try:
        path = resolve_safe_library_path(archive_directory(settings, pid) / f"{index}{suffix}", settings.library_root)
        if sha256(path.read_bytes()).hexdigest() == expected:
            return path
    except OSError:
        pass
    raise HTTPException(404, "Archived media unavailable or changed.")


def list_publications(settings: BackendSettings, *, artist: str, character: str, draft_key: str,
                      q: str, limit: int, offset: int, status: str = "") -> PublicationListResponse:
    if status in ("published", "uncertain"):
        where = " WHERE status=?"
        args: list[Any] = [status]
    else:
        where = " WHERE status IN ('published','uncertain')"
        args = []
    for field, value in (("artist_name", artist), ("character_name", character), ("draft_key", draft_key)):
        if value:
            where += f" AND json_extract(snapshot,'$.{field}')=?"
            args.append(value)
    if q:
        where += " AND instr(lower(snapshot),lower(?))>0"
        args.append(q)
    with closing(connect_backend_db(settings.catalog_db)) as conn:
        total = conn.execute("SELECT count(*) FROM publications" + where, args).fetchone()[0]
        rows = conn.execute("SELECT * FROM publications" + where +
                            " ORDER BY created_at DESC,rowid DESC LIMIT ? OFFSET ?", (*args, limit, offset))
        items = [PublicationOut.model_validate({**json.loads(r["snapshot"]), "message_ids": json.loads(r["message_ids"]),
                 "published_at": r["published_at"], "status": r["status"]}) for r in rows]
    return PublicationListResponse(items=items, total=total, limit=limit, offset=offset)


def finish_publication(conn: sqlite3.Connection, pid: str, outcome: str, ids: list[int],
                       actor: str, *, reconciled: bool = False) -> None:
    row = conn.execute("SELECT * FROM publications WHERE publication_id=? AND status='uncertain'", (pid,)).fetchone()
    if not row:
        raise HTTPException(409, "Publication no longer pending reconciliation.")
    item = PublicationOut.model_validate_json(row["snapshot"])
    phase = "uncertain" if reconciled else "sending"
    if outcome == "uncertain":
        conn.execute("UPDATE remote_approvals SET phase='uncertain' WHERE preflight_id=?", (pid,))
    elif not conn.execute("DELETE FROM remote_approvals WHERE kind='publish' AND preflight_id=? AND phase=?",
                          (pid, phase)).rowcount:
        raise HTTPException(409, "Publication in progress or already checked.")
    published = outcome == "published"
    conn.execute("UPDATE publications SET status=?,message_ids=?,published_at=? WHERE publication_id=?",
                 (outcome, json.dumps(ids), row["created_at"] if published else "", pid))
    prev = conn.execute("SELECT status FROM channel_posts WHERE draft_key=?", (item.draft_key,)).fetchone()
    if published:
        mark_post_published(conn, draft_key=item.draft_key, channel_id=item.channel_id, message_ids=ids)
    add_review_event(conn, draft_key=item.draft_key, actor=actor,
                     event_type="approved_published" if published else f"publish_{outcome}",
                     from_status=prev[0] if prev else "", to_status="published" if published else (prev[0] if prev else ""),
                     payload={"publication_id": pid, "channel_id": item.channel_id, "media_type": item.media_type,
                              "message_ids": ids, "reconciled": reconciled})


def reconcile(settings: BackendSettings, pid: str, req: ReconcilePublicationRequest, actor: str) -> None:
    if not req.confirm:
        raise HTTPException(400, "Confirm manual verification of the channel first.")
    with write_tx(settings.catalog_db) as conn:
        finish_publication(conn, pid, "published" if req.published else "not_sent", req.message_ids, actor, reconciled=True)


def save_idea(settings: BackendSettings, req: IdeaPatch, idea_id: str | None = None) -> IdeaOut:
    with write_tx(settings.catalog_db) as conn:
        if not conn.in_transaction:
            conn.execute("BEGIN IMMEDIATE")
        stamp = now()
        if idea_id is None:
            data = IdeaCreate.model_validate(req.model_dump()).model_dump()
            data.update(idea_id=uuid4().hex, created_at=stamp, completed_at="")
        else:
            row = conn.execute("SELECT data FROM editorial_ideas WHERE idea_id=?", (idea_id,)).fetchone()
            if not row:
                raise HTTPException(404, "Idea not found.")
            data = json.loads(row[0])
            data.update(req.model_dump(exclude_unset=True))
        if data["publication_id"] and not conn.execute(
            "SELECT 1 FROM publications WHERE publication_id=? AND status='published'", (data["publication_id"],)
        ).fetchone():
            raise HTTPException(422, "Published post not found.")
        data["completed_at"] = (data["completed_at"] or stamp) if data["status"] == "done" else ""
        data["updated_at"] = stamp
        item = IdeaOut.model_validate(data)
        conn.execute("""INSERT INTO editorial_ideas VALUES(?,?,?) ON CONFLICT(idea_id)
                     DO UPDATE SET data=excluded.data, updated_at=excluded.updated_at""",
                     (item.idea_id, item.model_dump_json(), stamp))
        return item


def list_ideas(settings: BackendSettings, *, status: str, q: str, limit: int, offset: int) -> IdeaListResponse:
    where = " WHERE (?='' OR json_extract(data,'$.status')=?) AND instr(lower(data),lower(?))>0"
    args = status, status, q
    with closing(connect_backend_db(settings.catalog_db)) as conn:
        total = conn.execute("SELECT count(*) FROM editorial_ideas" + where, args).fetchone()[0]
        rows = conn.execute("SELECT data FROM editorial_ideas" + where + """
            ORDER BY CASE json_extract(data,'$.priority') WHEN 'high' THEN 0 WHEN 'normal' THEN 1 ELSE 2 END,
            updated_at DESC,rowid DESC LIMIT ? OFFSET ?""", (*args, limit, offset))
        items = [IdeaOut.model_validate_json(row[0]) for row in rows]
    return IdeaListResponse(items=items, total=total, limit=limit, offset=offset)
