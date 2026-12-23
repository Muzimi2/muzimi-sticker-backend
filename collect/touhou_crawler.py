"""Crawler, downloader, deduplicator, and organizer for https://www.touhou-sticker.cn/."""

from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import html
import json
from pathlib import Path
import shutil
import sqlite3
import threading
import time
from typing import Any, Callable, TypeVar

import httpx
from PIL import Image
from rich.console import Console
from rich.progress import BarColumn, MofNCompleteColumn, Progress, TextColumn, TimeRemainingColumn
from rich.table import Table

from shared.catalog import connect_catalog, recompute_exact_duplicates, sqlite_retry, upsert_metadata_records
from shared.paths import (
    CATALOG_DB,
    INBOX_DIR,
    LIBRARY_ROOT,
    get_classified_paths,
    sanitize_path_segment,
)

BASE_URL = "https://www.touhou-sticker.cn"
STAGING_DIR = INBOX_DIR / "touhou_staging"
DEFAULT_HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    )
}
console = Console()
_T = TypeVar("_T")
ProgressCallback = Callable[[int, int, str], None]


def _sqlite_retry(fn: Callable[[], _T], *, retries: int = 8, base_delay: float = 0.25) -> _T:
    """Retry a SQLite operation on transient lock/busy errors."""
    return sqlite_retry(fn, retries=retries, base_delay=base_delay)


def _open_catalog(db_path: Path) -> sqlite3.Connection:
    """Open catalog connection with busy retries and extended busy_timeout."""
    def _open() -> sqlite3.Connection:
        conn = connect_catalog(db_path)
        conn.execute("PRAGMA busy_timeout=60000;")
        return conn

    return _sqlite_retry(_open)


def compute_dhash(img: Image.Image, hash_size: int = 8) -> str:
    """Compute a 64-bit difference hash (dHash) on the first frame of an image."""
    im = img.convert("RGBA")
    bg = Image.new("RGBA", im.size, (255, 255, 255, 255))
    composed = Image.alpha_composite(bg, im).convert("L")
    resized = composed.resize((hash_size + 1, hash_size), Image.Resampling.LANCZOS)
    get_data = getattr(resized, "get_flattened_data", None)
    pixels = list(get_data() if callable(get_data) else resized.getdata())
    bits = 0
    for row in range(hash_size):
        row_start = row * (hash_size + 1)
        for col in range(hash_size):
            bits = (bits << 1) | (1 if pixels[row_start + col] > pixels[row_start + col + 1] else 0)
    return f"{bits:0{hash_size * hash_size // 4}x}"


def inspect_gif_file(file_path: Path) -> dict[str, Any]:
    """Extract SHA-256, dHash, dimensions, frame count, and frame durations from a GIF."""
    raw = file_path.read_bytes()
    sha256 = hashlib.sha256(raw).hexdigest()
    with Image.open(file_path) as im:
        width, height = im.size
        n_frames = int(getattr(im, "n_frames", 1))
        im.seek(0)
        dhash = compute_dhash(im)
        durations: list[int] = []
        for idx in range(n_frames):
            im.seek(idx)
            durations.append(int(im.info.get("duration", 0)))
    return {
        "file_size": len(raw),
        "sha256": sha256,
        "dhash": dhash,
        "width": width,
        "height": height,
        "n_frames": n_frames,
        "durations_json": json.dumps(durations),
    }


def _fetch_api_json(client: httpx.Client, path: str) -> dict[str, Any]:
    delay = 1.5
    for attempt in range(8):
        try:
            resp = client.get(f"{BASE_URL}{path}", timeout=25.0)
            if resp.status_code == 429:
                ra = resp.headers.get("Retry-After")
                wait = float(ra) if ra and ra.isdigit() else delay
                console.print(f"[yellow]429 on {path}, sleeping {wait:.1f}s (attempt {attempt + 1})[/yellow]")
                time.sleep(wait)
                delay = min(delay * 1.8, 25.0)
                continue
            resp.raise_for_status()
            return resp.json()
        except Exception as exc:
            if attempt == 7:
                raise
            console.print(f"[yellow]Retry {attempt + 1} for {path}: {exc}[/yellow]")
            time.sleep(delay)
            delay = min(delay * 1.8, 25.0)
    raise RuntimeError(f"Failed fetching {path}")


def fetch_metadata(
    *,
    db_path: Path = CATALOG_DB,
    from_json: Path | None = None,
    save_json: Path | None = None,
    delay: float = 0.35,
    progress_cb: ProgressCallback | None = None,
    cancel_event: threading.Event | None = None,
) -> dict[str, Any]:
    """Fetch metadata from touhou-sticker.cn API or import from a cached JSON file."""
    cancelled = False
    if from_json is not None:
        payload = json.loads(Path(from_json).read_text(encoding="utf-8"))
        characters = payload["characters"]
        stickers = payload["stickers"]
        if progress_cb is not None:
            progress_cb(len(stickers), len(stickers), f"Loaded {len(stickers)} stickers from JSON")
        source = str(from_json)
    else:
        source = BASE_URL
        with httpx.Client(headers=DEFAULT_HEADERS, follow_redirects=True) as client:
            series = _fetch_api_json(client, "/api/characters/list/series")["data"]
            time.sleep(delay)
            artists = _fetch_api_json(client, "/api/artists/options")["data"]
            time.sleep(delay)
            characters = _fetch_api_json(client, "/api/characters/options")["data"]
            time.sleep(delay)
            scene_tags = _fetch_api_json(client, "/api/stickers/list/scene/tags")["data"]
            time.sleep(delay)

            p1 = _fetch_api_json(client, "/api/stickers/page?page=1&page_size=100")["data"]
            total_pages = int(p1["total_pages"])
            stickers_map: dict[int, dict[str, Any]] = {int(r["sticker_id"]): r for r in p1["records"]}
            if progress_cb is not None:
                progress_cb(1, total_pages, f"Fetched page 1/{total_pages} ({len(stickers_map)} unique)")

            for page in range(2, total_pages + 1):
                if cancel_event is not None and cancel_event.is_set():
                    cancelled = True
                    break
                time.sleep(delay)
                pr = _fetch_api_json(client, f"/api/stickers/page?page={page}&page_size=100")["data"]["records"]
                for r in pr:
                    stickers_map[int(r["sticker_id"])] = r
                if progress_cb is not None and (page % 5 == 0 or page == total_pages):
                    progress_cb(page, total_pages, f"Fetched page {page}/{total_pages} ({len(stickers_map)} unique)")

            stickers = list(stickers_map.values())
            if save_json is not None and not cancelled:
                out = Path(save_json)
                out.parent.mkdir(parents=True, exist_ok=True)
                out.write_text(
                    json.dumps(
                        {
                            "series": series,
                            "artists": artists,
                            "characters": characters,
                            "scene_tags": scene_tags,
                            "stickers": stickers,
                        },
                        ensure_ascii=False,
                        indent=2,
                    ),
                    encoding="utf-8",
                )

    chars_by_id = {int(c["character_id"]): c for c in characters}
    conn = _open_catalog(Path(db_path))
    try:
        count = _sqlite_retry(lambda: upsert_metadata_records(conn, stickers, chars_by_id))
    finally:
        conn.close()
    return {
        "ok": not cancelled,
        "cancelled": cancelled,
        "upserted": count,
        "total_stickers": len(stickers),
        "total_characters": len(characters),
        "source": source,
        "save_json": str(save_json) if save_json else "",
    }


def cmd_fetch_metadata(args: argparse.Namespace) -> None:
    """CLI handler for fetching or importing site metadata."""
    res = fetch_metadata(
        db_path=Path(args.db),
        from_json=Path(args.from_json) if args.from_json else None,
        save_json=Path(args.save_json) if args.save_json else None,
        delay=args.delay,
        progress_cb=lambda cur, tot, msg: console.print(msg),
    )
    console.print(f"[green]Upserted {res['upserted']} sticker metadata rows into {args.db}[/green]")


def _download_one(
    client: httpx.Client,
    row: dict[str, Any],
    staging_dir: Path,
) -> tuple[int, str, dict[str, Any] | str]:
    sid = int(row["sticker_id"])
    url = str(row["gif_url"])
    url_hash = Path(url).stem[:12]
    dest = staging_dir / f"{sid:05d}_{url_hash}.gif"
    tmp = staging_dir / f"{sid:05d}_{url_hash}.gif.part"

    existing_local = Path(row["local_path"]) if row.get("local_path") else None
    if existing_local and existing_local.exists() and existing_local.stat().st_size > 0:
        if row.get("sha256") and row.get("n_frames"):
            return sid, "cached", {"path": str(existing_local)}
        info = inspect_gif_file(existing_local)
        info["staging_path"] = str(existing_local)
        return sid, "ok", info

    if dest.exists() and dest.stat().st_size > 0:
        try:
            info = inspect_gif_file(dest)
            info["staging_path"] = str(dest)
            return sid, "ok", info
        except Exception:
            dest.unlink(missing_ok=True)

    delay = 1.0
    for attempt in range(6):
        try:
            with client.stream("GET", url, timeout=45.0) as resp:
                if resp.status_code == 429:
                    time.sleep(delay)
                    delay = min(delay * 2.0, 20.0)
                    continue
                resp.raise_for_status()
                with tmp.open("wb") as fh:
                    for chunk in resp.iter_bytes(chunk_size=65536):
                        fh.write(chunk)
            tmp.replace(dest)
            info = inspect_gif_file(dest)
            info["staging_path"] = str(dest)
            return sid, "ok", info
        except Exception as exc:
            tmp.unlink(missing_ok=True)
            if attempt == 5:
                return sid, "error", str(exc)
            time.sleep(delay)
            delay = min(delay * 1.8, 15.0)
    return sid, "error", "unknown download failure"


def download_stickers(
    *,
    db_path: Path = CATALOG_DB,
    staging_dir: Path | None = None,
    artist_id: int | None = None,
    exclude_artist_id: int | None = None,
    workers: int = 8,
    limit: int | None = None,
    progress_cb: ProgressCallback | None = None,
    cancel_event: threading.Event | None = None,
    show_progress: bool = False,
) -> dict[str, Any]:
    """Download GIFs from CDN into staging and compute hashes + animation metadata."""
    resolved_staging = Path(staging_dir) if staging_dir is not None else (INBOX_DIR / "touhou_staging")
    resolved_staging.mkdir(parents=True, exist_ok=True)
    conn = _open_catalog(Path(db_path))

    try:
        where = ["(sha256 = '' OR n_frames = 0 OR status IN ('pending', 'error'))"]
        params: list[Any] = []
        if artist_id is not None:
            where.append("artist_id = ?")
            params.append(artist_id)
        if exclude_artist_id is not None:
            where.append("artist_id != ?")
            params.append(exclude_artist_id)

        sql = (
            "SELECT sticker_id, gif_url, staging_path, local_path, sha256, n_frames "
            f"FROM stickers WHERE {' AND '.join(where)} ORDER BY sticker_id ASC"
        )
        if limit:
            sql += f" LIMIT {int(limit)}"
        rows = _sqlite_retry(lambda: [dict(r) for r in conn.execute(sql, params).fetchall()])
        if not rows:
            unique_cnt, dup_cnt = _sqlite_retry(lambda: recompute_exact_duplicates(conn))
            if progress_cb is not None:
                progress_cb(0, 0, "No pending downloads matched the filter")
            return {
                "ok": True,
                "cancelled": False,
                "total": 0,
                "downloaded": 0,
                "errors": 0,
                "unique": unique_cnt,
                "duplicates": dup_cnt,
                "staging_dir": str(resolved_staging),
            }

        limits = httpx.Limits(max_connections=max(1, workers) * 2, max_keepalive_connections=max(1, workers))
        ok_count = 0
        err_count = 0
        cancelled = False
        pending_updates: list[tuple[Any, ...]] = []

        def flush_updates() -> None:
            nonlocal pending_updates
            if not pending_updates:
                return
            batch = pending_updates

            def _commit_batch() -> None:
                conn.executemany(
                    """
                    UPDATE stickers SET
                        staging_path = ?,
                        file_size = ?,
                        sha256 = ?,
                        dhash = ?,
                        width = ?,
                        height = ?,
                        n_frames = ?,
                        durations_json = ?,
                        status = CASE WHEN status = 'organized' THEN 'organized' ELSE 'downloaded' END,
                        error_msg = '',
                        updated_at = CURRENT_TIMESTAMP
                    WHERE sticker_id = ?
                    """,
                    batch,
                )
                conn.commit()

            _sqlite_retry(_commit_batch)
            pending_updates = []

        def _guarded_download(client: httpx.Client, row: dict[str, Any]) -> tuple[int, str, dict[str, Any] | str]:
            if cancel_event is not None and cancel_event.is_set():
                return int(row["sticker_id"]), "cancelled", ""
            return _download_one(client, row, resolved_staging)

        with (
            httpx.Client(headers=DEFAULT_HEADERS, follow_redirects=True, limits=limits) as client,
            Progress(
                TextColumn("[progress.description]{task.description}"),
                BarColumn(),
                MofNCompleteColumn(),
                TimeRemainingColumn(),
                console=console,
                disable=not show_progress,
            ) as progress,
        ):
            task_id = progress.add_task("Downloading GIFs", total=len(rows))
            with ThreadPoolExecutor(max_workers=max(1, workers)) as executor:
                futures = {executor.submit(_guarded_download, client, row): row for row in rows}
                completed = 0
                for fut in as_completed(futures):
                    if cancel_event is not None and cancel_event.is_set():
                        cancelled = True
                        for pending_fut in futures:
                            pending_fut.cancel()
                        break
                    sid, state, payload = fut.result()
                    if state == "cancelled":
                        cancelled = True
                        continue
                    completed += 1
                    if state == "ok" and isinstance(payload, dict):
                        ok_count += 1
                        pending_updates.append(
                            (
                                payload["staging_path"],
                                payload["file_size"],
                                payload["sha256"],
                                payload["dhash"],
                                payload["width"],
                                payload["height"],
                                payload["n_frames"],
                                payload["durations_json"],
                                sid,
                            )
                        )
                        if len(pending_updates) >= 50:
                            flush_updates()
                    elif state == "cached":
                        ok_count += 1
                    else:
                        err_count += 1
                        err_text = str(payload)

                        def _commit_err() -> None:
                            conn.execute(
                                "UPDATE stickers SET status = 'error', error_msg = ?, updated_at = CURRENT_TIMESTAMP WHERE sticker_id = ?",
                                (err_text, sid),
                            )
                            conn.commit()

                        _sqlite_retry(_commit_err)
                    progress.advance(task_id)
                    if progress_cb is not None:
                        progress_cb(completed, len(rows), f"Downloaded {ok_count}/{len(rows)} (errors={err_count})")
            flush_updates()

        unique_cnt, dup_cnt = _sqlite_retry(lambda: recompute_exact_duplicates(conn))
        return {
            "ok": err_count == 0 and not cancelled,
            "cancelled": cancelled,
            "total": len(rows),
            "downloaded": ok_count,
            "errors": err_count,
            "unique": unique_cnt,
            "duplicates": dup_cnt,
            "staging_dir": str(resolved_staging),
        }
    finally:
        conn.close()


def cmd_download(args: argparse.Namespace) -> None:
    """CLI handler for downloading GIFs into staging."""
    res = download_stickers(
        db_path=Path(args.db),
        staging_dir=Path(args.staging_dir),
        artist_id=args.artist_id,
        exclude_artist_id=args.exclude_artist_id,
        workers=args.workers,
        limit=args.limit,
        show_progress=True,
    )
    if res["total"] == 0:
        console.print("[green]No pending downloads matched the filter.[/green]")
        console.print(f"Catalog SHA-256 summary: {res['unique']} unique, {res['duplicates']} exact duplicates")
        return
    console.print(
        f"[green]Download finished:[/green] ok={res['downloaded']}, errors={res['errors']} | "
        f"Catalog SHA-256: {res['unique']} unique, {res['duplicates']} exact duplicates"
    )


def _safe_filename(sticker_id: int, action_desc: str, sha256: str) -> str:
    clean_action = sanitize_path_segment(action_desc or "sticker", fallback="sticker")[:32]
    short_hash = (sha256 or "")[:8]
    if short_hash:
        return f"{sticker_id:05d}_{clean_action}_{short_hash}.gif"
    return f"{sticker_id:05d}_{clean_action}.gif"


def organize_stickers(
    *,
    db_path: Path = CATALOG_DB,
    artist_id: int | None = None,
    keep_duplicates: bool = False,
    prune_empty: bool = False,
    progress_cb: ProgressCallback | None = None,
    cancel_event: threading.Event | None = None,
) -> dict[str, Any]:
    """Move downloaded GIFs into the classified library/.../raw/ directory tree."""
    conn = _open_catalog(Path(db_path))
    try:
        unique_cnt, dup_cnt = _sqlite_retry(lambda: recompute_exact_duplicates(conn))

        where = ["sha256 != ''"]
        params: list[Any] = []
        if artist_id is not None:
            where.append("artist_id = ?")
            params.append(artist_id)

        rows = conn.execute(
            f"""
            SELECT sticker_id, work_major, work, work_minor, character_name,
                   artist_id, artist_name, version, action_desc, sha256,
                   staging_path, local_path, is_duplicate, duplicate_of
            FROM stickers
            WHERE {' AND '.join(where)}
            ORDER BY sticker_id ASC
            """,
            params,
        ).fetchall()

        moved = 0
        skipped_dup = 0
        missing = 0
        cancelled = False
        updates: list[tuple[str, str, int]] = []
        total = len(rows)

        for idx, row in enumerate(rows, start=1):
            if cancel_event is not None and cancel_event.is_set():
                cancelled = True
                break
            sid = int(row["sticker_id"])
            src_candidates = [Path(p) for p in (row["local_path"], row["staging_path"]) if p]
            src = next((p for p in src_candidates if p.exists()), None)

            if row["is_duplicate"] and not keep_duplicates:
                skipped_dup += 1
                if src and src.parent.name == "raw":
                    dup_dir = INBOX_DIR / "touhou_duplicates"
                    dup_dir.mkdir(parents=True, exist_ok=True)
                    dst = dup_dir / src.name
                    if src.resolve() != dst.resolve():
                        shutil.move(str(src), str(dst))
                    updates.append((str(dst), "duplicate_skipped", sid))
                else:
                    updates.append((str(src) if src else "", "duplicate_skipped", sid))
            elif src is None:
                missing += 1
            else:
                version = (row["version"] or "").strip() or None
                if int(row["artist_id"] or 0) == 1 and not version:
                    version = "未分类_待核验"

                paths = get_classified_paths(
                    work=row["work"],
                    work_minor=row["work_minor"],
                    character=row["character_name"],
                    artist=row["artist_name"],
                    version=version,
                )
                paths.raw.mkdir(parents=True, exist_ok=True)
                dst = paths.raw / _safe_filename(sid, row["action_desc"], row["sha256"])

                if src.resolve() != dst.resolve():
                    shutil.move(str(src), str(dst))
                    moved += 1
                updates.append((str(dst), "organized", sid))

            if progress_cb is not None and (idx % 50 == 0 or idx == total):
                progress_cb(idx, total, f"Organized {idx}/{total} (moved={moved}, dup={skipped_dup})")

        def _commit_org() -> None:
            if updates:
                conn.executemany(
                    "UPDATE stickers SET local_path = ?, status = ?, updated_at = CURRENT_TIMESTAMP WHERE sticker_id = ?",
                    updates,
                )
                conn.commit()

        _sqlite_retry(_commit_org)

        if prune_empty and not cancelled:
            touhou_root = LIBRARY_ROOT / "东方Project"
            if touhou_root.exists():
                for d in sorted(touhou_root.rglob("*"), key=lambda p: len(p.parts), reverse=True):
                    if d.is_dir():
                        try:
                            d.rmdir()
                        except OSError:
                            pass

        return {
            "ok": not cancelled,
            "cancelled": cancelled,
            "total": total,
            "organized": len(updates) - skipped_dup,
            "moved": moved,
            "duplicates_skipped": skipped_dup,
            "missing_files": missing,
            "unique": unique_cnt,
            "duplicates": dup_cnt,
        }
    finally:
        conn.close()


def cmd_organize(args: argparse.Namespace) -> None:
    """CLI handler for organizing downloaded GIFs into library/.../raw/ folders."""
    res = organize_stickers(
        db_path=Path(args.db),
        artist_id=args.artist_id,
        keep_duplicates=args.keep_duplicates,
        prune_empty=args.prune_empty,
    )
    console.print(f"Deduplication check: {res['unique']} unique, {res['duplicates']} exact SHA-256 duplicates")
    console.print(
        f"[green]Organize complete:[/green] organized={res['organized']}, "
        f"moved={res['moved']}, duplicates_skipped={res['duplicates_skipped']}, missing_files={res['missing_files']}"
    )


def get_catalog_report(
    *,
    db_path: Path = CATALOG_DB,
    csv_out: Path | None = None,
    html_out: Path | None = None,
) -> dict[str, Any]:
    """Compute catalog summary statistics and optionally export CSV / HTML review gallery."""
    conn = _open_catalog(Path(db_path))
    try:
        total = int(conn.execute("SELECT COUNT(*) FROM stickers").fetchone()[0])
        by_status = {
            str(r["status"]): int(r["cnt"])
            for r in conn.execute(
                "SELECT status, COUNT(*) AS cnt FROM stickers GROUP BY status ORDER BY cnt DESC"
            ).fetchall()
        }
        by_artist = [
            {
                "artist_name": str(r["artist_name"]),
                "total": int(r["total"]),
                "unique": int(r["unique_cnt"]),
                "duplicates": int(r["dup_cnt"]),
            }
            for r in conn.execute(
                """
                SELECT artist_name, COUNT(*) AS total,
                       SUM(CASE WHEN is_duplicate = 0 THEN 1 ELSE 0 END) AS unique_cnt,
                       SUM(CASE WHEN is_duplicate = 1 THEN 1 ELSE 0 END) AS dup_cnt
                FROM stickers
                GROUP BY artist_name
                ORDER BY total DESC
                """
            ).fetchall()
        ]
        by_haruya_ver = [
            {
                "version": str(r["ver"]),
                "total": int(r["total"]),
                "unique": int(r["unique_cnt"]),
                "characters": int(r["char_cnt"]),
            }
            for r in conn.execute(
                """
                SELECT COALESCE(NULLIF(version, ''), '未分类_待核验') AS ver,
                       COUNT(*) AS total,
                       COUNT(DISTINCT character_name) AS char_cnt,
                       SUM(CASE WHEN is_duplicate = 0 THEN 1 ELSE 0 END) AS unique_cnt
                FROM stickers
                WHERE artist_id = 1
                GROUP BY ver
                ORDER BY total DESC
                """
            ).fetchall()
        ]
        if html_out is not None:
            _export_haruya_html(conn, Path(html_out))
        if csv_out is not None:
            _export_csv(conn, Path(csv_out))
        return {
            "total": total,
            "by_status": by_status,
            "by_artist": by_artist,
            "by_haruya_version": by_haruya_ver,
            "csv_out": str(csv_out) if csv_out else "",
            "html_out": str(html_out) if html_out else "",
        }
    finally:
        conn.close()


def cmd_report(args: argparse.Namespace) -> None:
    """Print catalog statistics and export JSON/CSV + interactive HTML review page."""
    rep = get_catalog_report(
        db_path=Path(args.db),
        csv_out=Path(args.csv_out) if args.csv_out else None,
        html_out=Path(args.html_out) if args.html_out else None,
    )

    console.print(f"\n[bold]Catalog Total: {rep['total']}[/bold]")
    console.print("Status breakdown:", rep["by_status"])

    t_artist = Table(title="By Artist")
    t_artist.add_column("Artist")
    t_artist.add_column("Total", justify="right")
    t_artist.add_column("Unique", justify="right")
    t_artist.add_column("Dup", justify="right")
    for r in rep["by_artist"]:
        t_artist.add_row(r["artist_name"], str(r["total"]), str(r["unique"]), str(r["duplicates"]))
    console.print(t_artist)

    t_ver = Table(title="春也Haruya Versions")
    t_ver.add_column("Version")
    t_ver.add_column("Total", justify="right")
    t_ver.add_column("Unique", justify="right")
    t_ver.add_column("Characters", justify="right")
    for r in rep["by_haruya_version"]:
        t_ver.add_row(r["version"], str(r["total"]), str(r["unique"]), str(r["characters"]))
    console.print(t_ver)

    if args.html_out:
        console.print(f"[green]HTML review page written to {args.html_out}[/green]")
    if args.csv_out:
        console.print(f"[green]CSV index written to {args.csv_out}[/green]")


def _export_csv(conn: Any, csv_path: Path) -> None:
    import csv

    csv_path.parent.mkdir(parents=True, exist_ok=True)
    rows = conn.execute(
        """
        SELECT sticker_id, work_major, work, work_minor, character_name, artist_name,
               version, version_confidence, version_method, commissioner_name,
               action_desc, emotion, width, height, n_frames, file_size,
               is_duplicate, duplicate_of, status, local_path, gif_url
        FROM stickers
        ORDER BY artist_id, work_minor, character_name, version, sticker_id
        """
    ).fetchall()
    with csv_path.open("w", encoding="utf-8-sig", newline="") as fh:
        writer = csv.writer(fh)
        if rows:
            writer.writerow(rows[0].keys())
            for r in rows:
                writer.writerow([r[k] for k in r.keys()])


def _export_haruya_html(conn: Any, html_path: Path) -> None:
    html_path.parent.mkdir(parents=True, exist_ok=True)
    rows = conn.execute(
        """
        SELECT sticker_id, work_minor, character_name, version, version_confidence,
               version_method, commissioner_name, action_desc, n_frames, local_path, staging_path
        FROM stickers
        WHERE artist_id = 1 AND is_duplicate = 0
        ORDER BY version, character_name, sticker_id
        """
    ).fetchall()

    by_ver: dict[str, list[Any]] = {}
    for r in rows:
        ver = r["version"] or "未分类_待核验"
        by_ver.setdefault(ver, []).append(r)

    parts = [
        "<!doctype html><html lang='zh-CN'><head><meta charset='utf-8'>",
        "<title>春也Haruya 东方表情包版本分类总览</title>",
        "<style>",
        "body{font-family:'Microsoft YaHei',sans-serif;background:#14151a;color:#eee;margin:20px;}",
        "h1,h2{color:#ffd166;} .nav{display:flex;flex-wrap:wrap;gap:8px;margin-bottom:20px;}",
        ".nav a{background:#232634;color:#9ad1ff;padding:6px 10px;border-radius:6px;text-decoration:none;font-size:13px;}",
        ".grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(130px,1fr));gap:10px;margin-bottom:28px;}",
        ".card{background:#1f2230;border-radius:8px;padding:6px;text-align:center;font-size:11px;}",
        ".card img{width:110px;height:110px;object-fit:contain;background:#2b2f40;border-radius:6px;}",
        ".meta{color:#aaa;margin-top:4px;word-break:break-all;}",
        "</style></head><body>",
        f"<h1>春也Haruya 东方表情包版本分类总览（共 {len(rows)} 张去重图）</h1>",
        "<div class='nav'>",
    ]
    for ver, items in sorted(by_ver.items(), key=lambda kv: -len(kv[1])):
        vid = html.escape(ver)
        parts.append(f"<a href='#v_{vid}'>{vid} ({len(items)})</a>")
    parts.append("</div>")

    base_dir = html_path.parent.resolve()
    for ver, items in sorted(by_ver.items(), key=lambda kv: -len(kv[1])):
        vid = html.escape(ver)
        chars = len({x["character_name"] for x in items})
        parts.append(f"<h2 id='v_{vid}'>{vid} — {len(items)} 张 / {chars} 位角色</h2>")
        parts.append("<div class='grid'>")
        for x in items[:240]:
            p = Path(x["local_path"] or x["staging_path"] or "")
            try:
                rel = p.resolve().relative_to(base_dir).as_posix()
            except Exception:
                rel = p.as_uri() if p.exists() else ""
            parts.append(
                "<div class='card'>"
                f"<img loading='lazy' src='{html.escape(rel)}' alt='{x['sticker_id']}'>"
                f"<div class='meta'><b>{html.escape(x['character_name'])}</b><br>"
                f"#{x['sticker_id']} {html.escape(x['action_desc'])}<br>"
                f"{x['n_frames']}f | {html.escape(x['version_method'])}</div></div>"
            )
        if len(items) > 240:
            parts.append(f"<div class='card'><div class='meta'>... 其余 {len(items) - 240} 张已归档在对应目录</div></div>")
        parts.append("</div>")

    parts.append("</body></html>")
    html_path.write_text("\n".join(parts), encoding="utf-8")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="touhou-sticker.cn crawler & organizer")
    parser.add_argument("--db", default=str(CATALOG_DB), help="Path to SQLite catalog")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_meta = sub.add_parser("fetch-metadata", help="Fetch or import site metadata")
    p_meta.add_argument("--from-json", help="Import previously saved metadata JSON")
    p_meta.add_argument("--save-json", help="Save fetched metadata JSON")
    p_meta.add_argument("--delay", type=float, default=0.35, help="Delay between API pages (s)")
    p_meta.set_defaults(func=cmd_fetch_metadata)

    p_dl = sub.add_parser("download", help="Download GIFs into staging and inspect hashes/frames")
    p_dl.add_argument("--staging-dir", default=str(STAGING_DIR))
    p_dl.add_argument("--artist-id", type=int, default=None)
    p_dl.add_argument("--exclude-artist-id", type=int, default=None)
    p_dl.add_argument("--workers", type=int, default=8)
    p_dl.add_argument("--limit", type=int, default=None)
    p_dl.set_defaults(func=cmd_download)

    p_org = sub.add_parser("organize", help="Move downloaded GIFs into classified library/.../raw/ folders")
    p_org.add_argument("--artist-id", type=int, default=None)
    p_org.add_argument("--keep-duplicates", action="store_true")
    p_org.add_argument("--prune-empty", action="store_true")
    p_org.set_defaults(func=cmd_organize)

    p_rep = sub.add_parser("report", help="Print stats and export CSV / HTML review gallery")
    p_rep.add_argument("--csv-out", default="")
    p_rep.add_argument("--html-out", default="")
    p_rep.set_defaults(func=cmd_report)

    return parser


def main() -> None:
    parser = build_parser()
    args = parser.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
