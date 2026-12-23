"""Manual file & ZIP archive ingestion for Stage 1 (`collect/`).

Allows direct ingestion of user-uploaded GIF/WebP/PNG/JPG/APNG stickers and ZIP bundles
into the canonical `AGENTS.md` asset library layout and `library/catalog.sqlite`,
ready for immediate Stage 2 (`convert/convert_webm.py`) processing.
"""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import stat
from typing import Any
import zipfile

from PIL import Image

from collect.touhou_crawler import compute_dhash
from shared.catalog import connect_catalog, sqlite_retry
from shared.paths import CATALOG_DB, LIBRARY_ROOT, sanitize_path_segment

SUPPORTED_IMAGE_EXTENSIONS: frozenset[str] = frozenset(
    {".gif", ".webp", ".png", ".jpg", ".jpeg", ".apng"}
)
SUPPORTED_ARCHIVE_EXTENSIONS: frozenset[str] = frozenset({".zip"})

# Start manually uploaded sticker IDs well above touhou-sticker.cn IDs to prevent
# primary-key collisions if site metadata crawling is run in the same catalog.
MANUAL_STICKER_ID_BASE = 1_000_000

_IGNORED_ZIP_FILENAMES: frozenset[str] = frozenset({"thumbs.db", "desktop.ini"})


@dataclass
class UploadedFilePayload:
    """In-memory uploaded file payload passed from API or CLI callers."""

    filename: str
    content: bytes
    content_type: str | None = None


def _make_item_result(
    *,
    filename: str,
    status: str,
    sticker_id: int | None = None,
    duplicate_of_sticker_id: int | None = None,
    local_path: str = "",
    sha256: str = "",
    width: int = 0,
    height: int = 0,
    is_animated: bool = False,
    error: str = "",
) -> dict[str, Any]:
    return {
        "filename": filename,
        "status": status,
        "sticker_id": sticker_id,
        "duplicate_of_sticker_id": duplicate_of_sticker_id,
        "local_path": local_path,
        "sha256": sha256,
        "width": width,
        "height": height,
        "is_animated": is_animated,
        "error": error,
    }


def _inspect_image_bytes(raw_bytes: bytes) -> dict[str, Any]:
    """Validate image bytes with Pillow and extract hashes, dimensions, frames, and durations."""
    if not raw_bytes:
        raise ValueError("File is empty")

    # Pass 1: verify structural integrity (catches truncated/corrupt headers & payloads)
    with Image.open(io.BytesIO(raw_bytes)) as im_verify:
        im_verify.verify()

    # Pass 2: reopen after verify() to decode pixel data & animation metadata
    with Image.open(io.BytesIO(raw_bytes)) as im:
        im.load()
        width, height = im.size
        if width <= 0 or height <= 0:
            raise ValueError(f"Invalid image dimensions: {width}x{height}")

        n_frames = max(1, int(getattr(im, "n_frames", 1)))
        is_animated = bool(getattr(im, "is_animated", False)) or n_frames > 1
        im.seek(0)
        dhash = compute_dhash(im)

        durations: list[int] = []
        for idx in range(n_frames):
            im.seek(idx)
            raw_dur = im.info.get("duration", 0)
            try:
                dur = int(round(float(raw_dur)))
            except (TypeError, ValueError):
                dur = 0
            durations.append(max(0, dur))

    sha256 = hashlib.sha256(raw_bytes).hexdigest()
    return {
        "file_size": len(raw_bytes),
        "sha256": sha256,
        "dhash": dhash,
        "width": int(width),
        "height": int(height),
        "n_frames": n_frames,
        "is_animated": is_animated,
        "durations_json": json.dumps(durations),
    }


def _resolve_target_raw_dir(
    *,
    library_root: Path,
    artist: str,
    character: str,
    work: str,
    work_minor: str,
    version: str,
    collection_name: str | None,
) -> Path:
    """Resolve canonical `<library_root>/.../raw/` directory strictly contained in `library_root`."""
    lib_root = library_root.resolve()
    col_clean = (collection_name or "").strip()
    if col_clean:
        safe_col = sanitize_path_segment(col_clean, fallback="collection")
        target_root = lib_root / "_collections" / safe_col
    else:
        parts = [
            sanitize_path_segment(work, fallback="custom"),
            sanitize_path_segment(work_minor, fallback="uploads"),
            sanitize_path_segment(character, fallback="general"),
            sanitize_path_segment(artist, fallback="manual"),
        ]
        ver_clean = (version or "").strip()
        if ver_clean:
            parts.append(sanitize_path_segment(ver_clean))
        target_root = lib_root.joinpath(*parts)

    raw_dir = (target_root / "raw").resolve()
    if not raw_dir.is_relative_to(lib_root):
        raise ValueError(f"Resolved target directory escapes library_root: {raw_dir}")
    return raw_dir


def _is_unsafe_zip_path(entry_name: str) -> bool:
    """Return True if a ZIP entry name attempts path traversal or uses absolute/drive paths."""
    normalized = entry_name.replace("\\", "/")
    if not normalized or normalized.startswith("/") or "\x00" in normalized:
        return True
    p = PurePosixPath(normalized)
    if p.is_absolute():
        return True
    for part in p.parts:
        if part in ("..", "") or ":" in part:
            return True
    return False


def _is_ignored_zip_entry(entry_name: str) -> bool:
    """Skip macOS resource forks, hidden dotfiles/folders, and OS thumbnail caches."""
    normalized = entry_name.replace("\\", "/")
    p = PurePosixPath(normalized)
    for part in p.parts:
        if part == "__MACOSX" or part.startswith("."):
            return True
    if p.name.lower() in _IGNORED_ZIP_FILENAMES:
        return True
    return False


def _is_zip_symlink(info: zipfile.ZipInfo) -> bool:
    mode = info.external_attr >> 16
    return bool(mode and stat.S_ISLNK(mode))


def _read_bounded_zip_entry(zf: zipfile.ZipFile, info: zipfile.ZipInfo, limit: int) -> bytes:
    """Read a ZIP member up to `limit` bytes without trusting spoofed header sizes."""
    chunks: list[bytes] = []
    total = 0
    with zf.open(info, "r") as fh:
        while True:
            chunk = fh.read(65536)
            if not chunk:
                break
            total += len(chunk)
            if total > limit:
                raise ValueError(f"ZIP entry exceeds max_file_bytes ({limit} bytes)")
            chunks.append(chunk)
    return b"".join(chunks)


def _expand_uploaded_payloads(
    files: Sequence[UploadedFilePayload],
    *,
    max_file_bytes: int,
    max_zip_files: int,
    max_zip_total_bytes: int,
) -> tuple[list[tuple[str, bytes]], list[dict[str, Any]]]:
    """Expand direct image uploads & ZIP archives into validated candidate (filename, bytes) pairs."""
    candidates: list[tuple[str, bytes]] = []
    early_failures: list[dict[str, Any]] = []

    for payload in files:
        raw_name = str(payload.filename or "").strip() or "upload"
        leaf_name = PurePosixPath(raw_name.replace("\\", "/")).name or "upload"
        ext = Path(leaf_name).suffix.lower()

        if ext in SUPPORTED_ARCHIVE_EXTENSIONS:
            if len(payload.content) > max_zip_total_bytes:
                early_failures.append(
                    _make_item_result(
                        filename=raw_name,
                        status="failed",
                        error=f"ZIP archive exceeds max_zip_total_bytes ({max_zip_total_bytes} bytes)",
                    )
                )
                continue
            try:
                zf = zipfile.ZipFile(io.BytesIO(payload.content), "r")
            except (zipfile.BadZipFile, OSError, RuntimeError) as exc:
                early_failures.append(
                    _make_item_result(
                        filename=raw_name,
                        status="failed",
                        error=f"Invalid or corrupt ZIP archive: {exc}",
                    )
                )
                continue

            extracted_count = 0
            extracted_bytes = 0
            zip_failures = 0
            with zf:
                for info in zf.infolist():
                    if info.is_dir():
                        continue
                    entry_name = info.filename
                    display_name = f"{leaf_name}/{entry_name}"

                    if _is_unsafe_zip_path(entry_name):
                        zip_failures += 1
                        early_failures.append(
                            _make_item_result(
                                filename=display_name,
                                status="failed",
                                error="Unsafe path in ZIP archive (zip-slip rejected)",
                            )
                        )
                        continue

                    if _is_ignored_zip_entry(entry_name):
                        continue

                    if _is_zip_symlink(info):
                        zip_failures += 1
                        early_failures.append(
                            _make_item_result(
                                filename=display_name,
                                status="failed",
                                error="Symlink entries are not permitted in ZIP archives",
                            )
                        )
                        continue

                    entry_leaf = PurePosixPath(entry_name.replace("\\", "/")).name
                    entry_ext = Path(entry_leaf).suffix.lower()
                    if entry_ext not in SUPPORTED_IMAGE_EXTENSIONS:
                        continue

                    if extracted_count >= max_zip_files:
                        zip_failures += 1
                        early_failures.append(
                            _make_item_result(
                                filename=display_name,
                                status="failed",
                                error=f"ZIP exceeds max_zip_files limit ({max_zip_files})",
                            )
                        )
                        break

                    if info.file_size > max_file_bytes:
                        zip_failures += 1
                        early_failures.append(
                            _make_item_result(
                                filename=display_name,
                                status="failed",
                                error=f"File size {info.file_size} exceeds max_file_bytes ({max_file_bytes})",
                            )
                        )
                        continue

                    remaining_zip_budget = max_zip_total_bytes - extracted_bytes
                    if remaining_zip_budget <= 0:
                        zip_failures += 1
                        early_failures.append(
                            _make_item_result(
                                filename=display_name,
                                status="failed",
                                error=f"ZIP exceeds max_zip_total_bytes limit ({max_zip_total_bytes})",
                            )
                        )
                        break

                    try:
                        entry_limit = min(max_file_bytes, remaining_zip_budget)
                        data = _read_bounded_zip_entry(zf, info, entry_limit)
                    except Exception as exc:
                        zip_failures += 1
                        early_failures.append(
                            _make_item_result(
                                filename=display_name,
                                status="failed",
                                error=f"Failed reading ZIP entry: {exc}",
                            )
                        )
                        continue

                    extracted_count += 1
                    extracted_bytes += len(data)
                    candidates.append((display_name, data))

            if extracted_count == 0 and zip_failures == 0:
                early_failures.append(
                    _make_item_result(
                        filename=raw_name,
                        status="failed",
                        error="ZIP archive contains no supported image files",
                    )
                )
            continue

        if ext not in SUPPORTED_IMAGE_EXTENSIONS:
            early_failures.append(
                _make_item_result(
                    filename=raw_name,
                    status="failed",
                    error=f"Unsupported file extension '{ext or '(none)'}'",
                )
            )
            continue

        if len(payload.content) > max_file_bytes:
            early_failures.append(
                _make_item_result(
                    filename=raw_name,
                    status="failed",
                    error=f"File size {len(payload.content)} exceeds max_file_bytes ({max_file_bytes})",
                )
            )
            continue

        candidates.append((raw_name, payload.content))

    return candidates, early_failures


def _choose_safe_dest(raw_dir: Path, filename: str, sha256: str, lib_root: Path) -> tuple[Path, str]:
    """Build a collision-free, Windows-safe target path strictly inside `lib_root`."""
    leaf = PurePosixPath(filename.replace("\\", "/")).name
    ext = Path(leaf).suffix.lower()
    raw_stem = Path(leaf).stem
    safe_stem = sanitize_path_segment(raw_stem, fallback="sticker")[:64]

    dest = raw_dir / f"{safe_stem}{ext}"
    if dest.exists():
        short_hash = sha256[:8]
        dest = raw_dir / f"{safe_stem}_{short_hash}{ext}"
        counter = 2
        while dest.exists():
            dest = raw_dir / f"{safe_stem}_{short_hash}_{counter}{ext}"
            counter += 1

    resolved = dest.resolve()
    if not resolved.is_relative_to(lib_root):
        raise ValueError(f"Target path escapes library_root: {resolved}")
    return resolved, safe_stem


def _allocate_next_sticker_id(conn: Any) -> int:
    row = conn.execute("SELECT COALESCE(MAX(sticker_id), 0) FROM stickers").fetchone()
    max_id = int(row[0]) if row and row[0] is not None else 0
    return max(MANUAL_STICKER_ID_BASE, max_id + 1)


def ingest_uploaded_files(
    files: Sequence[UploadedFilePayload],
    *,
    db_path: Path = CATALOG_DB,
    library_root: Path = LIBRARY_ROOT,
    artist: str = "manual",
    character: str = "general",
    work: str = "custom",
    work_minor: str = "uploads",
    work_major: str = "custom",
    version: str = "",
    collection_name: str | None = None,
    keep_duplicates: bool = False,
    max_file_bytes: int = 50 * 1024 * 1024,
    max_zip_files: int = 500,
    max_zip_total_bytes: int = 500 * 1024 * 1024,
) -> dict[str, Any]:
    """Validate, deduplicate, save, and catalog user-uploaded sticker images and ZIP archives."""
    lib_root = Path(library_root).resolve()
    col_clean = (collection_name or "").strip()
    effective_work = (work or "").strip() or "custom"
    effective_work_minor = (work_minor or "").strip() or (col_clean or "uploads")
    effective_work_major = (work_major or "").strip() or "custom"
    effective_character = (character or "").strip() or "general"
    effective_artist = (artist or "").strip() or "manual"
    effective_version = (version or "").strip()

    raw_dir = _resolve_target_raw_dir(
        library_root=lib_root,
        artist=effective_artist,
        character=effective_character,
        work=effective_work,
        work_minor=effective_work_minor,
        version=effective_version,
        collection_name=col_clean or None,
    )

    candidates, items = _expand_uploaded_payloads(
        files,
        max_file_bytes=max_file_bytes,
        max_zip_files=max_zip_files,
        max_zip_total_bytes=max_zip_total_bytes,
    )

    uploaded_ids: list[int] = []
    uploaded_count = 0
    duplicate_count = 0
    failed_count = len(items)

    if not candidates:
        return {
            "ok": failed_count == 0 and len(items) > 0,
            "uploaded_count": 0,
            "duplicate_count": 0,
            "failed_count": failed_count,
            "sticker_ids": [],
            "items": items,
        }

    conn = sqlite_retry(lambda: connect_catalog(Path(db_path)))
    try:
        next_sid = sqlite_retry(lambda: _allocate_next_sticker_id(conn))
        batch_seen_sha: dict[str, int] = {}
        rows_to_insert: list[tuple[Any, ...]] = []

        for display_name, raw_bytes in candidates:
            try:
                info = _inspect_image_bytes(raw_bytes)
            except Exception as exc:
                failed_count += 1
                items.append(
                    _make_item_result(
                        filename=display_name,
                        status="failed",
                        error=f"Invalid or corrupt image: {exc}",
                    )
                )
                continue

            sha = info["sha256"]
            dup_sid: int | None = batch_seen_sha.get(sha)
            if dup_sid is None:
                existing = sqlite_retry(
                    lambda s=sha: conn.execute(
                        "SELECT sticker_id FROM stickers WHERE sha256 = ? AND is_duplicate = 0 "
                        "ORDER BY sticker_id ASC LIMIT 1",
                        (s,),
                    ).fetchone()
                )
                if existing is not None:
                    dup_sid = int(existing["sticker_id"])

            if dup_sid is not None and not keep_duplicates:
                duplicate_count += 1
                items.append(
                    _make_item_result(
                        filename=display_name,
                        status="duplicate_skipped",
                        sticker_id=None,
                        duplicate_of_sticker_id=dup_sid,
                        local_path="",
                        sha256=sha,
                        width=info["width"],
                        height=info["height"],
                        is_animated=info["is_animated"],
                        error="",
                    )
                )
                continue

            try:
                raw_dir.mkdir(parents=True, exist_ok=True)
                dest, safe_stem = _choose_safe_dest(raw_dir, display_name, sha, lib_root)
                tmp_path = dest.with_name(dest.name + ".tmp")
                tmp_path.write_bytes(raw_bytes)
                os.replace(tmp_path, dest)
            except Exception as exc:
                failed_count += 1
                items.append(
                    _make_item_result(
                        filename=display_name,
                        status="failed",
                        sha256=sha,
                        width=info["width"],
                        height=info["height"],
                        is_animated=info["is_animated"],
                        error=f"Failed writing file to library: {exc}",
                    )
                )
                continue

            sid = next_sid
            next_sid += 1
            if sha not in batch_seen_sha:
                batch_seen_sha[sha] = sid

            rel_posix = dest.relative_to(lib_root).as_posix()
            rows_to_insert.append(
                (
                    sid,
                    "manual_upload",
                    effective_work_major,
                    effective_work,
                    effective_work_minor,
                    effective_character,
                    effective_artist,
                    effective_version,
                    1.0,
                    "manual_upload",
                    safe_stem,
                    f"manual://{rel_posix}",
                    str(dest),
                    info["file_size"],
                    sha,
                    info["dhash"],
                    0,
                    None,
                    info["width"],
                    info["height"],
                    info["n_frames"],
                    info["durations_json"],
                    "organized",
                )
            )
            uploaded_ids.append(sid)
            uploaded_count += 1
            items.append(
                _make_item_result(
                    filename=display_name,
                    status="organized",
                    sticker_id=sid,
                    duplicate_of_sticker_id=None,
                    local_path=rel_posix,
                    sha256=sha,
                    width=info["width"],
                    height=info["height"],
                    is_animated=info["is_animated"],
                    error="",
                )
            )

        if rows_to_insert:
            def _commit_inserts() -> None:
                conn.executemany(
                    """
                    INSERT INTO stickers (
                        sticker_id, source_site, work_major, work, work_minor,
                        character_name, artist_name, version, version_confidence,
                        version_method, action_desc, gif_url, local_path,
                        file_size, sha256, dhash, is_duplicate, duplicate_of,
                        width, height, n_frames, durations_json, status
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    rows_to_insert,
                )
                conn.commit()

            sqlite_retry(_commit_inserts)
    finally:
        conn.close()

    return {
        "ok": failed_count == 0 and (uploaded_count > 0 or duplicate_count > 0),
        "uploaded_count": uploaded_count,
        "duplicate_count": duplicate_count,
        "failed_count": failed_count,
        "sticker_ids": uploaded_ids,
        "items": items,
    }
