"""Local, resumable batch workflows for explicitly selected uploaded stickers."""
from __future__ import annotations

import json
import threading
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from fastapi import APIRouter, Body, Depends, HTTPException, Request, status

from server.auth import AuthContext, get_settings, require_auth
from server.db import connect_backend_db, write_tx
from server.jobs import JobCancelledError, JobManager, get_job_manager
from server.services.workflow_classifier import (
    ClassificationOutcome,
    UNCLASSIFIED_VALUES,
    classify_sticker,
    clean_pair,
    is_unclassified,
    record_confirmed_alias,
)

router = APIRouter(prefix="/api/v1", tags=["workflows"])
_UNCLASSIFIED = set(UNCLASSIFIED_VALUES)


def _now() -> str:
    return datetime.now(timezone.utc).isoformat()


def _ensure_workflow_schema(conn: Any) -> None:
    """Create/upgrade workflow tables idempotently (works for fresh and legacy DBs)."""
    conn.executescript("""
    CREATE TABLE IF NOT EXISTS workflows (
        workflow_id TEXT PRIMARY KEY, job_id TEXT NOT NULL DEFAULT '',
        status TEXT NOT NULL, upscale TEXT NOT NULL, antiflicker TEXT NOT NULL,
        idea_id TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL, updated_at TEXT NOT NULL,
        error_msg TEXT NOT NULL DEFAULT ''
    );
    CREATE TABLE IF NOT EXISTS workflow_items (
        workflow_id TEXT NOT NULL, sticker_id INTEGER NOT NULL,
        status TEXT NOT NULL, stage TEXT NOT NULL DEFAULT 'queued',
        artist TEXT NOT NULL DEFAULT '', character TEXT NOT NULL DEFAULT '',
        version TEXT NOT NULL DEFAULT '', source TEXT NOT NULL DEFAULT '',
        error_msg TEXT NOT NULL DEFAULT '', pack_id TEXT NOT NULL DEFAULT '',
        draft_key TEXT NOT NULL DEFAULT '',
        raw_artist TEXT NOT NULL DEFAULT '', raw_character TEXT NOT NULL DEFAULT '',
        classification_source TEXT NOT NULL DEFAULT '',
        classification_confidence REAL NOT NULL DEFAULT 0.0,
        classification_evidence_json TEXT NOT NULL DEFAULT '{}',
        PRIMARY KEY(workflow_id, sticker_id),
        FOREIGN KEY(workflow_id) REFERENCES workflows(workflow_id)
    );
    CREATE INDEX IF NOT EXISTS idx_workflow_items_status ON workflow_items(workflow_id, status);
    CREATE INDEX IF NOT EXISTS idx_workflows_created ON workflows(created_at DESC);
    CREATE TABLE IF NOT EXISTS workflow_aliases (
        alias_id INTEGER PRIMARY KEY AUTOINCREMENT,
        alias_artist TEXT NOT NULL DEFAULT '',
        alias_character TEXT NOT NULL DEFAULT '',
        canonical_artist TEXT NOT NULL,
        canonical_character TEXT NOT NULL,
        source TEXT NOT NULL DEFAULT '',
        normalize_hint TEXT NOT NULL DEFAULT '',
        enabled INTEGER NOT NULL DEFAULT 1,
        created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
    );
    CREATE TABLE IF NOT EXISTS workflow_classification_templates (
        template_id TEXT PRIMARY KEY,
        name_pattern TEXT NOT NULL,
        artist TEXT NOT NULL,
        character TEXT NOT NULL,
        source TEXT NOT NULL DEFAULT '',
        enabled INTEGER NOT NULL DEFAULT 1,
        created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
    );
    """)
    existing = {
        str(row["name"])
        for row in conn.execute("PRAGMA table_info(workflow_items)").fetchall()
    }
    for col_name, ddl in (
        ("raw_artist", "TEXT NOT NULL DEFAULT ''"),
        ("raw_character", "TEXT NOT NULL DEFAULT ''"),
        ("classification_source", "TEXT NOT NULL DEFAULT ''"),
        ("classification_confidence", "REAL NOT NULL DEFAULT 0.0"),
        ("classification_evidence_json", "TEXT NOT NULL DEFAULT '{}'"),
    ):
        if col_name not in existing:
            conn.execute(f"ALTER TABLE workflow_items ADD COLUMN {col_name} {ddl}")


def init_workflows(db_path: Path) -> None:
    """Create the workflow ledger idempotently alongside the initialized backend DB."""
    with write_tx(db_path) as conn:
        _ensure_workflow_schema(conn)


def recover_interrupted_workflows(db_path: Path) -> int:
    """Mark workflows left active by a previous process as resumable failures."""
    with write_tx(db_path) as conn:
        _ensure_workflow_schema(conn)
        rows = conn.execute(
            "SELECT workflow_id FROM workflows WHERE status IN ('queued','running')"
        ).fetchall()
        workflow_ids = [str(row["workflow_id"]) for row in rows]
        for wid in workflow_ids:
            conn.execute(
                "UPDATE workflows SET status='failed', error_msg=?, updated_at=? WHERE workflow_id=?",
                ("interrupted by server restart", _now(), wid),
            )
            conn.execute(
                "UPDATE workflow_items SET status='failed', error_msg=? "
                "WHERE workflow_id=? AND status IN ('queued','running')",
                ("interrupted by server restart", wid),
            )
        return len(workflow_ids)


def _row(conn: Any, workflow_id: str) -> dict[str, Any] | None:
    base = conn.execute("SELECT * FROM workflows WHERE workflow_id=?", (workflow_id,)).fetchone()
    if base is None:
        return None
    result = dict(base)
    result["items"] = [dict(r) for r in conn.execute(
        "SELECT * FROM workflow_items WHERE workflow_id=? ORDER BY sticker_id", (workflow_id,)
    ).fetchall()]
    return result


def _get(db_path: Path, workflow_id: str) -> dict[str, Any] | None:
    conn = connect_backend_db(db_path)
    try:
        return _row(conn, workflow_id)
    finally:
        conn.close()


def _workflow_counts(conn: Any, workflow_id: str) -> tuple[int, int, int]:
    rows = conn.execute(
        "SELECT status, COUNT(*) AS c FROM workflow_items WHERE workflow_id=? GROUP BY status",
        (workflow_id,),
    ).fetchall()
    counts = {str(r["status"]): int(r["c"]) for r in rows}
    pending = counts.get("needs_confirmation", 0)
    failed = counts.get("failed", 0)
    completed = counts.get("completed", 0)
    return pending, failed, completed


def _workflow_terminal_status(conn: Any, workflow_id: str) -> str:
    pending, failed, completed = _workflow_counts(conn, workflow_id)
    if pending:
        return "needs_confirmation"
    if failed:
        return "failed"
    if completed:
        return "completed"
    return "needs_confirmation"


def _update_idea_link(
    conn: Any,
    idea_id: str,
    workflow_id: str,
    *,
    draft_key: str = "",
) -> None:
    """Keep the editorial idea's batch/draft linkage consistent without auto-marking done."""
    if not idea_id:
        return
    try:
        row = conn.execute(
            "SELECT data FROM editorial_ideas WHERE idea_id=?", (idea_id,)
        ).fetchone()
    except Exception:
        return
    if row is None:
        return
    try:
        data = json.loads(row["data"] or "{}")
    except (TypeError, ValueError):
        return
    if not isinstance(data, dict):
        return
    changed = False
    if str(data.get("batch_id") or "") != workflow_id:
        data["batch_id"] = workflow_id
        changed = True
    if str(data.get("status") or "planned") == "planned":
        data["status"] = "in_progress"
        changed = True
    if draft_key and not str(data.get("draft_key") or "").strip():
        data["draft_key"] = draft_key
        changed = True
    if not changed:
        return
    stamp = _now()
    data["updated_at"] = stamp
    conn.execute(
        "UPDATE editorial_ideas SET data=?, updated_at=? WHERE idea_id=?",
        (json.dumps(data, ensure_ascii=False), stamp, idea_id),
    )


def _require_idea(conn: Any, idea_id: str) -> None:
    if not idea_id:
        return
    try:
        row = conn.execute(
            "SELECT 1 FROM editorial_ideas WHERE idea_id=?", (idea_id,)
        ).fetchone()
    except Exception:
        row = None
    if row is None:
        raise HTTPException(422, "Unknown idea_id; create/select the editorial idea first.")


def _ensure_no_active_job(manager: JobManager, current: dict[str, Any]) -> None:
    active = manager.get_job(str(current.get("job_id") or ""))
    if active is not None and active.status in {"queued", "running"}:
        raise HTTPException(409, "Workflow is already active.")


def _submit(
    manager: JobManager,
    settings: Any,
    workflow_id: str,
    *,
    sticker_ids: list[int] | None = None,
    allow_empty: bool = False,
) -> dict[str, Any]:
    current = _get(settings.catalog_db, workflow_id)
    if current is None:
        raise HTTPException(404, "Workflow not found.")
    _ensure_no_active_job(manager, current)
    item_ids = {int(i["sticker_id"]) for i in current["items"]}
    if sticker_ids is None:
        ids = [
            int(i["sticker_id"])
            for i in current["items"]
            if i["status"] in {"queued", "failed", "needs_confirmation"}
        ]
    else:
        try:
            ids = list(dict.fromkeys(int(i) for i in sticker_ids))
        except (TypeError, ValueError) as exc:
            raise HTTPException(422, "sticker_ids must contain integers.") from exc
        if not set(ids).issubset(item_ids):
            raise HTTPException(422, "Sticker IDs must belong to this workflow.")
    if not ids and not allow_empty:
        raise HTTPException(409, "No eligible sticker items to process.")
    with write_tx(settings.catalog_db) as conn:
        conn.execute(
            "UPDATE workflows SET status='queued', error_msg='', updated_at=? WHERE workflow_id=?",
            (_now(), workflow_id),
        )
        if ids:
            placeholders = ",".join("?" for _ in ids)
            conn.execute(
                f"UPDATE workflow_items SET status='queued', stage='queued', error_msg='', "
                f"pack_id='', draft_key='' WHERE workflow_id=? AND sticker_id IN ({placeholders})",
                (workflow_id, *ids),
            )
    try:
        job = manager.submit_job(
            "workflow",
            "run",
            {"workflow_id": workflow_id, "sticker_ids": ids},
            requires_gpu=current["upscale"] != "none",
        )
    except Exception:
        with write_tx(settings.catalog_db) as conn:
            conn.execute(
                "UPDATE workflows SET status='failed',error_msg='Could not schedule workflow',updated_at=? WHERE workflow_id=?",
                (_now(), workflow_id),
            )
            if ids:
                placeholders = ",".join("?" for _ in ids)
                conn.execute(
                    f"UPDATE workflow_items SET status='failed',error_msg='Could not schedule workflow' "
                    f"WHERE workflow_id=? AND sticker_id IN ({placeholders})",
                    (workflow_id, *ids),
                )
        raise
    with write_tx(settings.catalog_db) as conn:
        conn.execute(
            "UPDATE workflows SET job_id=?,updated_at=? WHERE workflow_id=?",
            (job.job_id, _now(), workflow_id),
        )
    result = _get(settings.catalog_db, workflow_id)
    assert result is not None
    return result


def _classification_json(outcome: ClassificationOutcome) -> str:
    return json.dumps(outcome.evidence_payload(), ensure_ascii=False)


def _stored_outcome(item: dict[str, Any]) -> ClassificationOutcome | None:
    """Reuse an already verified classification unless it is pending/conflicting."""
    source = str(item.get("classification_source") or item.get("source") or "").strip()
    pair = clean_pair(item.get("artist"), item.get("character"))
    if not source or pair is None:
        return None
    if source == "user_confirmed":
        return ClassificationOutcome(
            status="confirmed",
            artist=pair[0],
            character=pair[1],
            source="user_confirmed",
            confidence=1.0,
            reason="",
            evidence=[{
                "kind": "user_confirmed",
                "source": "user_confirmed",
                "artist": pair[0],
                "character": pair[1],
                "confidence": 1.0,
                "detail": "explicit workflow confirmation",
            }],
            raw_artist=str(item.get("raw_artist") or ""),
            raw_character=str(item.get("raw_character") or ""),
        )
    if source == "insufficient" or source.startswith("conflict"):
        return None
    try:
        confidence = float(item.get("classification_confidence") or 0.0)
    except (TypeError, ValueError):
        confidence = 0.0
    try:
        payload = json.loads(str(item.get("classification_evidence_json") or "{}"))
    except (TypeError, ValueError):
        payload = {}
    evidence = payload.get("candidates") if isinstance(payload, dict) else []
    if not isinstance(evidence, list):
        evidence = []
    return ClassificationOutcome(
        status="confirmed",
        artist=pair[0],
        character=pair[1],
        source=source,
        confidence=confidence,
        reason="",
        evidence=evidence,
        near_duplicates=payload.get("near_duplicates", []) if isinstance(payload, dict) else [],
        raw_artist=str(item.get("raw_artist") or ""),
        raw_character=str(item.get("raw_character") or ""),
    )


def register_workflow_handler(manager: JobManager, settings: Any) -> None:
    """Register resumable, local-only workflow orchestration."""
    def run(params: dict[str, Any], progress: Any, cancel: threading.Event) -> dict[str, Any]:
        import convert.convert_webm as converter
        import pack.batch_pack as batch_pack
        import pack.vlm as vlm
        from pack.schema import load_manifest
        import draft.publish as draft_publish

        wid = str(params["workflow_id"])
        selected = list(dict.fromkeys(int(i) for i in params.get("sticker_ids", [])))
        with write_tx(settings.catalog_db) as conn:
            wf = conn.execute("SELECT * FROM workflows WHERE workflow_id=?", (wid,)).fetchone()
            if wf is None:
                raise ValueError("Workflow not found")
            options = dict(wf)
            if not selected:
                pending, failed_n, _ = _workflow_counts(conn, wid)
                new_status = _workflow_terminal_status(conn, wid)
                conn.execute(
                    "UPDATE workflows SET status=?,updated_at=? WHERE workflow_id=?",
                    (new_status, _now(), wid),
                )
                return {"ok": new_status != "failed", "converted": 0, "packs": 0, "drafts": 0,
                        "needs_confirmation": pending}
            placeholders = ",".join("?" for _ in selected)
            rows = conn.execute(
                f"SELECT wi.*, s.artist_name AS db_artist, s.character_name AS db_character, "
                f"s.version AS db_version, s.source_site, s.local_path, s.is_duplicate, "
                f"s.sha256, s.dhash, s.version_method AS db_version_method, s.version_confidence AS db_version_confidence "
                f"FROM workflow_items wi JOIN stickers s ON s.sticker_id=wi.sticker_id "
                f"WHERE wi.workflow_id=? AND wi.sticker_id IN ({placeholders}) ORDER BY wi.sticker_id",
                (wid, *selected),
            ).fetchall()
            if len(rows) != len(selected):
                raise ValueError("Selected sticker IDs are not all in this workflow")
            conn.execute(
                "UPDATE workflows SET status='running',updated_at=? WHERE workflow_id=?",
                (_now(), wid),
            )
            conn.execute(
                f"UPDATE workflow_items SET status='running',stage='classify',error_msg='' "
                f"WHERE workflow_id=? AND sticker_id IN ({placeholders})",
                (wid, *selected),
            )
            confirmed_ids: list[int] = []
            pending_count = 0
            for raw_row in rows:
                item = dict(raw_row)
                outcome = _stored_outcome(item)
                if outcome is None:
                    sticker_row = dict(item)
                    # Classifier expects canonical catalog column names.
                    sticker_row["artist_name"] = str(item.get("db_artist") or "")
                    sticker_row["character_name"] = str(item.get("db_character") or "")
                    sticker_row["version_method"] = str(item.get("db_version_method") or "")
                    outcome = classify_sticker(conn, sticker_row)
                    if outcome.raw_artist == "" and outcome.raw_character == "":
                        outcome.raw_artist = str(item.get("raw_artist") or item.get("db_artist") or "")
                        outcome.raw_character = str(item.get("raw_character") or item.get("db_character") or "")
                sid = int(item["sticker_id"])
                if outcome.status == "confirmed":
                    confirmed_ids.append(sid)
                    evidence_json = json.dumps(outcome.evidence_payload(), ensure_ascii=False)
                    conn.execute(
                        "UPDATE workflow_items SET artist=?, character=?, source=?, "
                        "classification_source=?, classification_confidence=?, classification_evidence_json=?, "
                        "raw_artist=?, raw_character=?, status='running', stage='convert', error_msg='' "
                        "WHERE workflow_id=? AND sticker_id=?",
                        (
                            outcome.artist,
                            outcome.character,
                            outcome.source,
                            outcome.source,
                            float(outcome.confidence),
                            evidence_json,
                            outcome.raw_artist,
                            outcome.raw_character,
                            wid,
                            sid,
                        ),
                    )
                    if outcome.source == "user_confirmed":
                        conn.execute(
                            "UPDATE stickers SET artist_name=?, character_name=?, "
                            "version_method='user_confirmed', version_confidence=1.0 WHERE sticker_id=?",
                            (outcome.artist, outcome.character, sid),
                        )
                    else:
                        conn.execute(
                            "UPDATE stickers SET artist_name=?, character_name=? WHERE sticker_id=?",
                            (outcome.artist, outcome.character, sid),
                        )
                else:
                    pending_count += 1
                    conn.execute(
                        "UPDATE workflow_items SET artist='', character='', source=?, "
                        "classification_source=?, classification_confidence=0.0, classification_evidence_json=?, "
                        "raw_artist=?, raw_character=?, status='needs_confirmation', stage='classify', error_msg=? "
                        "WHERE workflow_id=? AND sticker_id=?",
                        (
                            outcome.source,
                            outcome.source,
                            _classification_json(outcome),
                            outcome.raw_artist,
                            outcome.raw_character,
                            outcome.reason,
                            wid,
                            sid,
                        ),
                    )
            if not confirmed_ids:
                new_status = _workflow_terminal_status(conn, wid)
                conn.execute(
                    "UPDATE workflows SET status=?,updated_at=? WHERE workflow_id=?",
                    (new_status, _now(), wid),
                )
                return {"ok": new_status != "failed", "converted": 0, "packs": 0, "drafts": 0,
                        "needs_confirmation": pending_count}

        ids = confirmed_ids

        def fail(ids_to_fail: list[int], stage: str, message: str) -> None:
            with write_tx(settings.catalog_db) as conn:
                for sid in ids_to_fail:
                    conn.execute(
                        "UPDATE workflow_items SET status='failed',stage=?,error_msg=? "
                        "WHERE workflow_id=? AND sticker_id=?",
                        (stage, message[:1000], wid, sid),
                    )

        def check_cancel() -> None:
            if cancel.is_set():
                raise JobCancelledError("Workflow cancelled")

        def parse_failures(raw_failures: Any) -> dict[int, str]:
            parsed: dict[int, str] = {}
            for entry in raw_failures or []:
                sid: Any = None
                err: Any = "conversion failed"
                if isinstance(entry, dict):
                    sid = entry.get("sticker_id")
                    err = entry.get("error") or entry.get("error_msg") or entry.get("message") or err
                elif isinstance(entry, (list, tuple)) and len(entry) >= 2:
                    sid, err = entry[0], entry[1]
                try:
                    if sid is not None and not isinstance(sid, bool):
                        parsed[int(sid)] = str(err or "conversion failed")
                except (TypeError, ValueError):
                    continue
            return parsed

        try:
            progress(0, 4, "Converting selected stickers")
            check_cancel()
            converted = converter.run_conversion_batch(
                db_path=settings.catalog_db,
                sticker_ids=ids,
                upscale=options["upscale"],
                antiflicker=options["antiflicker"],
                progress_cb=lambda c, t, m: progress(c, t, m),
                cancel_event=cancel,
                show_progress=False,
            )
            conversion_failures: list[int] = []
            if converted.get("failed") or converted.get("cancelled") or converted.get("ok") is False:
                selected_set = set(ids)
                failures = {
                    sid: err
                    for sid, err in parse_failures(converted.get("failures")).items()
                    if sid in selected_set
                }
                if failures:
                    with write_tx(settings.catalog_db) as conn:
                        for sid, err in failures.items():
                            conn.execute(
                                "UPDATE workflow_items SET status='failed',stage='convert',error_msg=? "
                                "WHERE workflow_id=? AND sticker_id=?",
                                (str(err)[:1000], wid, sid),
                            )
                    conversion_failures = [sid for sid in ids if sid in failures]
                else:
                    # No per-item attribution available: fail only when cancellation or an
                    # un-attributed batch error makes success unverifiable.
                    fail(ids, "convert", "conversion failed or cancelled")
                    conversion_failures = list(ids)
                if cancel.is_set() or converted.get("cancelled"):
                    raise JobCancelledError("Workflow cancelled during conversion")
                remaining_ids = [sid for sid in ids if sid not in set(conversion_failures)]
                if not remaining_ids:
                    raise RuntimeError("Conversion failed for one or more selected stickers")
                ids = remaining_ids
            progress(1, 4, "Grouping stickers with metadata rules")
            check_cancel()
            # Only process explicitly selected stickers; heuristic metadata fallback is offline.
            packs = batch_pack.plan_batch_packs(
                db_path=settings.catalog_db,
                library_root=settings.library_root,
                sticker_ids=ids,
                auto_tag=True,
                tagger=vlm.HeuristicFallbackTagger(),
                manifest_namespace=f"workflow_{wid}",
            )
            grouped = [p for p in packs.get("packs", []) if p.get("manifest_path")]
            manifest_paths = [Path(p["manifest_path"]).resolve() for p in grouped]
            if not manifest_paths:
                fail(ids, "pack", "No pack manifests were produced for selected stickers")
                raise RuntimeError("No pack manifests were produced for selected stickers")
            manifests_by_path: dict[Path, dict[str, Any]] = {}
            manifest_ids: set[int] = set()
            for mpath in manifest_paths:
                manifest = load_manifest(mpath)
                manifests_by_path[mpath] = manifest
                manifest_ids.update(
                    int(it["sticker_id"])
                    for it in (manifest.get("items") or [])
                    if it.get("sticker_id") is not None
                )
            if not manifest_ids.issubset(set(ids)):
                raise RuntimeError("Generated manifest includes a sticker outside this workflow selection")
            progress(2, 4, "Preparing local pack manifests")
            check_cancel()
            built = draft_publish.build_channel_drafts(
                library_root=settings.library_root,
                db_path=settings.catalog_db,
                manifests=manifest_paths,
                mode="per-pack",
                channel_id=settings.tg_channel_id,
                with_animated=True,
                dry_run=False,
                cancel_event=cancel,
            )
            if cancel.is_set() or built.get("stats", {}).get("cancelled"):
                fail(ids, "draft", "Workflow cancelled")
                raise JobCancelledError("Workflow cancelled during draft build")
            draft_by_manifest: dict[Path, str] = {}
            conn_read = connect_backend_db(settings.catalog_db)
            try:
                for row in conn_read.execute("SELECT draft_key, manifest_paths_json FROM channel_posts").fetchall():
                    try:
                        stored_paths = json.loads(row["manifest_paths_json"] or "[]")
                    except (TypeError, ValueError):
                        continue
                    if not isinstance(stored_paths, list):
                        continue
                    for raw_path in stored_paths:
                        try:
                            draft_by_manifest[Path(str(raw_path)).resolve()] = str(row["draft_key"])
                        except (OSError, ValueError):
                            continue
            finally:
                conn_read.close()
            assigned_ids: set[int] = set()
            with write_tx(settings.catalog_db) as conn:
                for p in grouped:
                    mpath = Path(p["manifest_path"]).resolve()
                    manifest = manifests_by_path.get(mpath) or load_manifest(mpath)
                    pids = {
                        int(i["sticker_id"])
                        for i in (manifest.get("items") or [])
                        if i.get("sticker_id") is not None
                    }
                    draft_key = draft_by_manifest.get(mpath, "")
                    for sid in pids:
                        if sid not in set(ids):
                            continue
                        assigned_ids.add(sid)
                        if draft_key:
                            conn.execute(
                                "UPDATE workflow_items SET status='completed',stage='draft',pack_id=?,draft_key=?,error_msg='' "
                                "WHERE workflow_id=? AND sticker_id=?",
                                (str(p.get("base_slug") or ""), draft_key, wid, sid),
                            )
                        else:
                            conn.execute(
                                "UPDATE workflow_items SET status='failed',stage='draft',pack_id=?,draft_key='',error_msg=? "
                                "WHERE workflow_id=? AND sticker_id=?",
                                (str(p.get("base_slug") or ""), "Draft key was not recorded for this pack.", wid, sid),
                            )
                for sid in ids:
                    if sid not in assigned_ids:
                        conn.execute(
                            "UPDATE workflow_items SET status='failed',stage='draft',error_msg=? "
                            "WHERE workflow_id=? AND sticker_id=?",
                            ("No local draft produced for this sticker.", wid, sid),
                        )
                new_status = _workflow_terminal_status(conn, wid)
                conn.execute(
                    "UPDATE workflows SET status=?,updated_at=? WHERE workflow_id=?",
                    (new_status, _now(), wid),
                )
                if new_status == "completed" and options.get("idea_id"):
                    draft_keys = [
                        str(r["draft_key"])
                        for r in conn.execute(
                            "SELECT DISTINCT draft_key FROM workflow_items "
                            "WHERE workflow_id=? AND draft_key<>'' ORDER BY draft_key",
                            (wid,),
                        ).fetchall()
                    ]
                    if len(draft_keys) == 1:
                        _update_idea_link(conn, str(options["idea_id"]), wid, draft_key=draft_keys[0])
            progress(4, 4, "Workflow reached local drafts; no Telegram writes performed")
            return {"ok": not conversion_failures, "converted": len(ids), "packs": len(grouped),
                    "drafts": len(built.get("drafts", [])), "needs_confirmation": pending_count,
                    "failed": conversion_failures}
        except JobCancelledError as exc:
            with write_tx(settings.catalog_db) as conn:
                placeholders = ",".join("?" for _ in ids)
                conn.execute(
                    "UPDATE workflows SET status='failed',error_msg=?,updated_at=? WHERE workflow_id=?",
                    (str(exc)[:1000], _now(), wid),
                )
                conn.execute(
                    f"UPDATE workflow_items SET status='failed',error_msg=? "
                    f"WHERE workflow_id=? AND sticker_id IN ({placeholders}) AND status IN ('queued','running')",
                    (str(exc)[:1000], wid, *ids),
                )
            raise
        except Exception as exc:
            with write_tx(settings.catalog_db) as conn:
                placeholders = ",".join("?" for _ in ids)
                conn.execute(
                    "UPDATE workflows SET status='failed',error_msg=?,updated_at=? WHERE workflow_id=?",
                    (str(exc)[:1000], _now(), wid),
                )
                conn.execute(
                    f"UPDATE workflow_items SET status='failed',error_msg=? "
                    f"WHERE workflow_id=? AND sticker_id IN ({placeholders}) AND status IN ('queued','running')",
                    (str(exc)[:1000], wid, *ids),
                )
            raise
    manager.register_handler("workflow", "run", run)


@router.post("/workflows", status_code=status.HTTP_202_ACCEPTED)
def create_workflow(
    request: Request,
    payload: dict[str, Any] = Body(...),
    _auth: AuthContext = Depends(require_auth),
) -> dict[str, Any]:
    settings = get_settings(request)
    manager = get_job_manager(request)
    ids = payload.get("sticker_ids")
    if not isinstance(ids, list) or not ids or any(
        isinstance(i, bool) or not isinstance(i, int) or i <= 0 for i in ids
    ):
        raise HTTPException(422, "sticker_ids must be a non-empty list of positive integers.")
    ids = list(dict.fromkeys(ids))
    if len(ids) > 500:
        raise HTTPException(422, "At most 500 sticker_ids may be submitted per workflow.")
    upscale = str(payload.get("upscale", "none"))
    antiflicker = str(payload.get("antiflicker", "none"))
    idea = str(payload.get("idea_id") or "").strip()
    from convert.upscaler import MODEL_SPECS
    from convert.antiflicker import ANTIFLICKER_MODES
    if upscale != "none" and upscale not in MODEL_SPECS:
        raise HTTPException(422, "Unsupported upscale model.")
    if antiflicker not in ANTIFLICKER_MODES or (antiflicker != "none" and upscale == "none"):
        raise HTTPException(422, "Unsupported antiflicker configuration.")
    conn = connect_backend_db(settings.catalog_db)
    try:
        rows = conn.execute(
            f"SELECT sticker_id,artist_name,character_name,version,source_site,is_duplicate,"
            f"local_path,sha256,dhash,version_method,version_confidence "
            f"FROM stickers WHERE sticker_id IN ({','.join('?' for _ in ids)})",
            ids,
        ).fetchall()
    finally:
        conn.close()
    if len(rows) != len(ids) or any(int(r["is_duplicate"]) for r in rows):
        raise HTTPException(422, "Every sticker_id must identify an existing non-duplicate sticker.")
    wid = uuid.uuid4().hex
    now = _now()
    confirmed_ids: list[int] = []
    with write_tx(settings.catalog_db) as conn:
        _ensure_workflow_schema(conn)
        _require_idea(conn, idea)
        conn.execute(
            "INSERT INTO workflows(workflow_id,status,upscale,antiflicker,idea_id,created_at,updated_at) "
            "VALUES(?,?,?,?,?,?,?)",
            (wid, "queued", upscale, antiflicker, idea, now, now),
        )
        for r in rows:
            sid = int(r["sticker_id"])
            sticker_row = dict(r)
            outcome = classify_sticker(conn, sticker_row)
            raw_artist = str(r["artist_name"] or "")
            raw_character = str(r["character_name"] or "")
            version = str(r["version"] or "")
            if outcome.status == "confirmed":
                confirmed_ids.append(sid)
                conn.execute(
                    "INSERT INTO workflow_items(workflow_id,sticker_id,status,stage,artist,character,version,source,"
                    "raw_artist,raw_character,classification_source,classification_confidence,classification_evidence_json) "
                    "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (
                        wid, sid, "queued", "queued", outcome.artist, outcome.character,
                        version, outcome.source, raw_artist, raw_character, outcome.source,
                        float(outcome.confidence), _classification_json(outcome),
                    ),
                )
                conn.execute(
                    "UPDATE stickers SET artist_name=?, character_name=? WHERE sticker_id=?",
                    (outcome.artist, outcome.character, sid),
                )
            else:
                conn.execute(
                    "INSERT INTO workflow_items(workflow_id,sticker_id,status,stage,artist,character,version,source,"
                    "error_msg,raw_artist,raw_character,classification_source,classification_confidence,"
                    "classification_evidence_json) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (
                        wid, sid, "needs_confirmation", "classify", "", "", version, outcome.source,
                        outcome.reason, raw_artist, raw_character, outcome.source, 0.0,
                        _classification_json(outcome),
                    ),
                )
        if idea:
            _update_idea_link(conn, idea, wid)
    return _submit(manager, settings, wid, sticker_ids=confirmed_ids, allow_empty=True)


@router.get("/workflows")
def list_workflows(
    request: Request, limit: int = 100, _auth: AuthContext = Depends(require_auth)
) -> dict[str, Any]:
    settings = get_settings(request)
    conn = connect_backend_db(settings.catalog_db)
    try:
        rows = conn.execute(
            "SELECT workflow_id FROM workflows ORDER BY created_at DESC LIMIT ?",
            (max(1, min(limit, 500)),),
        ).fetchall()
        items = [_row(conn, str(r["workflow_id"])) for r in rows]
    finally:
        conn.close()
    return {"items": items, "total": len(items)}


@router.get("/workflows/{workflow_id}")
def get_workflow(
    workflow_id: str, request: Request, _auth: AuthContext = Depends(require_auth)
) -> dict[str, Any]:
    item = _get(get_settings(request).catalog_db, workflow_id)
    if item is None:
        raise HTTPException(404, "Workflow not found.")
    return item


@router.post("/workflows/{workflow_id}/confirm", status_code=status.HTTP_202_ACCEPTED)
def confirm_workflow_group(
    workflow_id: str,
    request: Request,
    payload: dict[str, Any] = Body(...),
    _auth: AuthContext = Depends(require_auth),
) -> dict[str, Any]:
    settings = get_settings(request)
    manager = get_job_manager(request)
    ids = payload.get("sticker_ids")
    artist = str(payload.get("artist") or "").strip()
    character = str(payload.get("character") or "").strip()
    submitted_version = str(payload.get("version") or "").strip()
    if (
        not isinstance(ids, list)
        or not ids
        or is_unclassified(artist)
        or is_unclassified(character)
    ):
        raise HTTPException(422, "Provide sticker_ids, artist, and character for a confirmed group.")
    current = _get(settings.catalog_db, workflow_id)
    if current is None:
        raise HTTPException(404, "Workflow not found.")
    _ensure_no_active_job(manager, current)
    known = {int(i["sticker_id"]) for i in current["items"] if i["status"] == "needs_confirmation"}
    clean: list[int] = []
    for raw_sid in ids:
        if isinstance(raw_sid, bool) or not isinstance(raw_sid, int):
            raise HTTPException(422, "sticker_ids must contain integers.")
        clean.append(int(raw_sid))
    clean = list(dict.fromkeys(clean))
    if not clean or not set(clean).issubset(known):
        raise HTTPException(422, "Only pending sticker IDs in this workflow may be confirmed.")
    with write_tx(settings.catalog_db) as conn:
        _ensure_workflow_schema(conn)
        for sid in clean:
            item_row = conn.execute(
                "SELECT wi.*, s.artist_name AS ok_artist, s.character_name AS ok_character, "
                "s.version AS ok_version FROM workflow_items wi "
                "LEFT JOIN stickers s ON s.sticker_id=wi.sticker_id "
                "WHERE wi.workflow_id=? AND wi.sticker_id=?",
                (workflow_id, sid),
            ).fetchone()
            if item_row is None:
                raise HTTPException(422, "Sticker is not part of this workflow.")
            item = dict(item_row)
            version = submitted_version or str(item.get("version") or item.get("ok_version") or "")
            raw_artist = str(item.get("raw_artist") or item.get("ok_artist") or "")
            raw_character = str(item.get("raw_character") or item.get("ok_character") or "")
            record_confirmed_alias(
                conn,
                raw_artist=raw_artist,
                raw_character=raw_character,
                canonical_artist=artist,
                canonical_character=character,
                source=f"workflow_confirm:{workflow_id}",
            )
            evidence = json.dumps(
                {
                    "reason": "",
                    "raw_artist": raw_artist,
                    "raw_character": raw_character,
                    "candidates": [
                        {
                            "kind": "user_confirmed",
                            "source": "user_confirmed",
                            "artist": artist,
                            "character": character,
                            "confidence": 1.0,
                            "detail": f"confirmed via workflow {workflow_id}",
                        }
                    ],
                    "near_duplicates": [],
                    "confirmed_version": version,
                },
                ensure_ascii=False,
            )
            conn.execute(
                "UPDATE workflow_items SET artist=?, character=?, version=?, status='queued', "
                "stage='classify', error_msg='', pack_id='', draft_key='', source='user_confirmed', "
                "classification_source='user_confirmed', classification_confidence=1.0, "
                "classification_evidence_json=? WHERE workflow_id=? AND sticker_id=?",
                (artist, character, version, evidence, workflow_id, sid),
            )
            conn.execute(
                "UPDATE stickers SET artist_name=?, character_name=?, version=?, "
                "version_confidence=1.0, version_method='user_confirmed' WHERE sticker_id=?",
                (artist, character, version, sid),
            )
        conn.execute(
            "UPDATE workflows SET status='queued', error_msg='', updated_at=? WHERE workflow_id=?",
            (_now(), workflow_id),
        )
    return _submit(manager, settings, workflow_id, sticker_ids=clean)


@router.post("/workflows/{workflow_id}/retry", status_code=status.HTTP_202_ACCEPTED)
def retry_workflow(
    workflow_id: str,
    request: Request,
    payload: dict[str, Any] = Body(default_factory=dict),
    _auth: AuthContext = Depends(require_auth),
) -> dict[str, Any]:
    settings = get_settings(request)
    manager = get_job_manager(request)
    current = _get(settings.catalog_db, workflow_id)
    if current is None:
        raise HTTPException(404, "Workflow not found.")
    _ensure_no_active_job(manager, current)
    requested = payload.get("sticker_ids")
    eligible = {
        int(i["sticker_id"])
        for i in current["items"]
        if i["status"] in {"failed", "needs_confirmation"}
    }
    if isinstance(requested, list):
        if any(isinstance(i, bool) or not isinstance(i, int) for i in requested):
            raise HTTPException(422, "sticker_ids must contain integers.")
        clean = list(dict.fromkeys(int(i) for i in requested))
    else:
        clean = sorted(eligible)
    if not clean or not set(clean).issubset(eligible):
        raise HTTPException(422, "Retry IDs must be failed or pending-confirmation workflow items.")
    return _submit(manager, settings, workflow_id, sticker_ids=clean)
