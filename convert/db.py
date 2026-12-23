"""SQLite catalog ledger for WebM conversion tracking and resume support."""

from __future__ import annotations

from pathlib import Path
import sqlite3
from typing import Any

from convert.vp9_encoder import EncodeResult
from shared.catalog import connect_catalog
from shared.paths import CATALOG_DB

CONVERSIONS_SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS conversions (
    sticker_id INTEGER PRIMARY KEY,
    input_path TEXT NOT NULL,
    output_path TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending',
    strategy TEXT DEFAULT '',
    upscaled INTEGER DEFAULT 0,
    upscale_model TEXT DEFAULT '',
    has_alpha INTEGER DEFAULT 1,
    pix_fmt TEXT DEFAULT '',
    width INTEGER DEFAULT 0,
    height INTEGER DEFAULT 0,
    duration_s REAL DEFAULT 0.0,
    source_duration_s REAL DEFAULT 0.0,
    fps INTEGER DEFAULT 0,
    n_frames INTEGER DEFAULT 0,
    file_size INTEGER DEFAULT 0,
    target_kbps INTEGER DEFAULT 0,
    accelerated INTEGER DEFAULT 0,
    attempts INTEGER DEFAULT 0,
    elapsed_ms INTEGER DEFAULT 0,
    error_msg TEXT DEFAULT '',
    updated_at TEXT DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_conversions_status ON conversions(status);
"""


def connect_convert_db(db_path: Path = CATALOG_DB) -> sqlite3.Connection:
    """Open catalog.sqlite and ensure the conversions ledger table exists."""
    conn = connect_catalog(db_path)
    conn.executescript(CONVERSIONS_SCHEMA_SQL)
    return conn


def derive_webm_output_path(raw_path: Path) -> Path:
    """Map .../raw/<stem>.gif -> .../webm/<stem>.webm while preserving directory layout."""
    if raw_path.parent.name.lower() == "raw":
        webm_dir = raw_path.parent.parent / "webm"
    else:
        webm_dir = raw_path.parent / "webm"
    return webm_dir / f"{raw_path.stem}.webm"


def query_conversion_targets(
    conn: sqlite3.Connection,
    *,
    artist: str | None = None,
    versions: list[str] | None = None,
    exclude_versions: list[str] | None = None,
    character: str | None = None,
    sticker_ids: list[int] | None = None,
    min_side: int | None = None,
    max_side: int | None = None,
    only_failed: bool = False,
) -> list[dict[str, Any]]:
    """Query non-duplicate organized stickers matching the requested filters."""
    clauses = ["s.is_duplicate = 0", "length(s.local_path) > 0"]
    params: list[Any] = []

    if artist:
        clauses.append("s.artist_name = ?")
        params.append(artist)
    if versions:
        placeholders = ",".join("?" for _ in versions)
        clauses.append(f"s.version IN ({placeholders})")
        params.extend(versions)
    if exclude_versions:
        placeholders = ",".join("?" for _ in exclude_versions)
        clauses.append(f"s.version NOT IN ({placeholders})")
        params.extend(exclude_versions)
    if character:
        clauses.append("s.character_name = ?")
        params.append(character)
    if sticker_ids:
        placeholders = ",".join("?" for _ in sticker_ids)
        clauses.append(f"s.sticker_id IN ({placeholders})")
        params.extend(sticker_ids)
    if min_side is not None:
        clauses.append("MAX(s.width, s.height) >= ?")
        params.append(min_side)
    if max_side is not None:
        clauses.append("MAX(s.width, s.height) <= ?")
        params.append(max_side)
    if only_failed:
        clauses.append("c.status = 'failed'")

    sql = f"""
        SELECT
            s.sticker_id,
            s.work_minor,
            s.character_name,
            s.artist_name,
            s.version,
            s.action_desc,
            s.width,
            s.height,
            s.n_frames,
            s.durations_json,
            s.file_size AS raw_size,
            s.local_path,
            c.status AS conv_status,
            c.upscaled AS conv_upscaled,
            c.upscale_model AS conv_upscale_model,
            c.output_path AS conv_output_path,
            c.file_size AS conv_file_size
        FROM stickers s
        LEFT JOIN conversions c ON c.sticker_id = s.sticker_id
        WHERE {' AND '.join(clauses)}
        ORDER BY s.sticker_id ASC
    """
    return [dict(r) for r in conn.execute(sql, params).fetchall()]


def record_conversion_success(
    conn: sqlite3.Connection,
    sticker_id: int,
    res: EncodeResult,
    *,
    upscaled: bool = False,
    upscale_model: str = "",
) -> None:
    """Upsert a successful conversion row into conversions."""
    conn.execute(
        """
        INSERT INTO conversions (
            sticker_id, input_path, output_path, status, strategy,
            upscaled, upscale_model, has_alpha, pix_fmt,
            width, height, duration_s, source_duration_s,
            fps, n_frames, file_size, target_kbps, accelerated,
            attempts, elapsed_ms, error_msg, updated_at
        ) VALUES (?, ?, ?, 'done', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '', CURRENT_TIMESTAMP)
        ON CONFLICT(sticker_id) DO UPDATE SET
            input_path=excluded.input_path,
            output_path=excluded.output_path,
            status='done',
            strategy=excluded.strategy,
            upscaled=excluded.upscaled,
            upscale_model=excluded.upscale_model,
            has_alpha=excluded.has_alpha,
            pix_fmt=excluded.pix_fmt,
            width=excluded.width,
            height=excluded.height,
            duration_s=excluded.duration_s,
            source_duration_s=excluded.source_duration_s,
            fps=excluded.fps,
            n_frames=excluded.n_frames,
            file_size=excluded.file_size,
            target_kbps=excluded.target_kbps,
            accelerated=excluded.accelerated,
            attempts=excluded.attempts,
            elapsed_ms=excluded.elapsed_ms,
            error_msg='',
            updated_at=CURRENT_TIMESTAMP
        """,
        (
            sticker_id,
            str(res.input_path),
            str(res.output_path),
            res.strategy,
            1 if upscaled else 0,
            upscale_model,
            1 if res.has_alpha else 0,
            res.pix_fmt,
            res.width,
            res.height,
            round(res.duration_s, 4),
            round(res.source_duration_s, 4),
            res.fps,
            res.n_frames,
            res.file_size,
            res.target_kbps,
            1 if res.accelerated else 0,
            res.attempts,
            res.elapsed_ms,
        ),
    )


def record_conversion_failure(
    conn: sqlite3.Connection,
    sticker_id: int,
    input_path: Path,
    output_path: Path,
    error_msg: str,
) -> None:
    """Upsert a failed conversion row so it can be inspected and retried."""
    conn.execute(
        """
        INSERT INTO conversions (
            sticker_id, input_path, output_path, status, error_msg, updated_at
        ) VALUES (?, ?, ?, 'failed', ?, CURRENT_TIMESTAMP)
        ON CONFLICT(sticker_id) DO UPDATE SET
            input_path=excluded.input_path,
            output_path=excluded.output_path,
            status='failed',
            error_msg=excluded.error_msg,
            updated_at=CURRENT_TIMESTAMP
        """,
        (sticker_id, str(input_path), str(output_path), error_msg[:1000]),
    )
