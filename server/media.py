"""Safe library media path validation and HTTP Range (206) streaming helpers."""

from __future__ import annotations

import mimetypes
from pathlib import Path
from typing import Iterator

from fastapi import Request, Response, status
from fastapi.responses import StreamingResponse

MEDIA_CONTENT_TYPES: dict[str, str] = {
    ".mp4": "video/mp4",
    ".png": "image/png",
    ".apng": "image/apng",
    ".webm": "video/webm",
    ".gif": "image/gif",
    ".md": "text/markdown; charset=utf-8",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".webp": "image/webp",
}

ALLOWED_MEDIA_EXTENSIONS = frozenset(MEDIA_CONTENT_TYPES.keys())
STREAM_CHUNK_SIZE = 64 * 1024  # 64 KiB


def _has_internal_symlink(candidate: Path, library_root: Path) -> bool:
    """Return True if candidate or any parent inside library_root is a symlink."""
    # Check candidate itself first (before resolving).
    if candidate.is_symlink():
        return True

    # Walk parents up until we hit the un-resolved or resolved library_root.
    root_abs = library_root.absolute()
    root_res = library_root.resolve()
    curr = candidate
    while True:
        parent = curr.parent
        if parent == curr:
            break
        if parent == root_abs or parent == root_res:
            break
        try:
            if parent.resolve() == root_res:
                break
        except OSError:
            return True
        if parent.is_symlink():
            return True
        curr = parent
    return False


def resolve_safe_library_path(path: Path | str, library_root: Path) -> Path:
    """Resolve and strictly validate a media path inside `library_root`.

    Enforces:
    - Path resolves inside `library_root.resolve()`.
    - Rejects symlinks inside `library_root` and any directory traversal escaping `library_root`.
    - Rejects anything inside `library/_inbox/`.
    - Requires an existing regular file with an allowed media/draft extension.

    Raises:
        PermissionError: On path traversal, symlink escape, `_inbox`, or disallowed file type.
        FileNotFoundError: If the target file does not exist.
    """
    raw_str = str(path or "").strip()
    if not raw_str:
        raise FileNotFoundError("Media path is empty.")

    root_resolved = library_root.resolve()
    raw_path = Path(raw_str)
    candidate = raw_path if raw_path.is_absolute() else (root_resolved / raw_path)

    # Reject raw traversal segments escaping root or symlinks pointing anywhere else.
    if _has_internal_symlink(candidate, library_root):
        raise PermissionError("Symlinked media paths are not permitted.")

    try:
        resolved = candidate.resolve()
    except OSError as exc:
        raise FileNotFoundError(f"Unable to resolve media path: {exc}") from exc

    if not resolved.is_relative_to(root_resolved):
        raise PermissionError("Requested path is outside LIBRARY_ROOT.")

    inbox_resolved = (root_resolved / "_inbox").resolve()
    if resolved == inbox_resolved or resolved.is_relative_to(inbox_resolved):
        raise PermissionError("Access to library/_inbox is forbidden.")

    if not resolved.exists() or not resolved.is_file():
        raise FileNotFoundError(f"Media file not found: {resolved.name}")

    if resolved.suffix.lower() not in ALLOWED_MEDIA_EXTENSIONS:
        raise PermissionError(f"Disallowed media file extension: {resolved.suffix or '(none)'}")

    return resolved


def guess_media_type(file_path: Path) -> str:
    ext = file_path.suffix.lower()
    if ext in MEDIA_CONTENT_TYPES:
        return MEDIA_CONTENT_TYPES[ext]
    guessed, _ = mimetypes.guess_type(str(file_path))
    return guessed or "application/octet-stream"


def _parse_single_byte_range(range_header: str, file_size: int) -> tuple[int, int] | None:
    """Parse a single HTTP `Range: bytes=start-end` header.

    Returns `(start, end)` inclusive, or `None` if invalid / unsatisfiable.
    """
    header = range_header.strip()
    if not header.lower().startswith("bytes="):
        return None
    spec = header[6:].strip()
    # Multi-range specs are not supported; reject cleanly.
    if not spec or "," in spec or "-" not in spec:
        return None

    start_s, end_s = spec.split("-", 1)
    start_s = start_s.strip()
    end_s = end_s.strip()

    if file_size <= 0:
        return None

    try:
        if start_s == "":
            # Suffix byte range: bytes=-N
            suffix_len = int(end_s)
            if suffix_len <= 0:
                return None
            start = max(0, file_size - suffix_len)
            end = file_size - 1
        else:
            start = int(start_s)
            if start < 0 or start >= file_size:
                return None
            if end_s == "":
                end = file_size - 1
            else:
                end = int(end_s)
                if end < start:
                    return None
                end = min(end, file_size - 1)
    except ValueError:
        return None

    return start, end


def _iter_file_range(file_path: Path, start: int, end: int, chunk_size: int = STREAM_CHUNK_SIZE) -> Iterator[bytes]:
    remaining = end - start + 1
    with file_path.open("rb") as fh:
        fh.seek(start)
        while remaining > 0:
            data = fh.read(min(chunk_size, remaining))
            if not data:
                break
            remaining -= len(data)
            yield data


def build_range_file_response(
    file_path: Path,
    request: Request,
    *,
    media_type: str | None = None,
) -> Response:
    """Stream a file with ETag, Accept-Ranges, and HTTP 206 Partial Content support."""
    stat = file_path.stat()
    file_size = stat.st_size
    etag = f'"{stat.st_mtime_ns:x}-{file_size:x}"'
    content_type = media_type or guess_media_type(file_path)

    base_headers = {
        "Accept-Ranges": "bytes",
        "ETag": etag,
        "Cache-Control": "private, max-age=60",
    }

    if_none_match = request.headers.get("if-none-match")
    if if_none_match and if_none_match.strip() == etag:
        return Response(status_code=status.HTTP_304_NOT_MODIFIED, headers=base_headers)

    range_header = request.headers.get("range")
    if not range_header:
        if file_size == 0:
            return Response(
                content=b"",
                status_code=status.HTTP_200_OK,
                media_type=content_type,
                headers={**base_headers, "Content-Length": "0"},
            )
        return StreamingResponse(
            _iter_file_range(file_path, 0, file_size - 1),
            status_code=status.HTTP_200_OK,
            media_type=content_type,
            headers={**base_headers, "Content-Length": str(file_size)},
        )

    parsed = _parse_single_byte_range(range_header, file_size)
    if parsed is None:
        return Response(
            status_code=status.HTTP_416_RANGE_NOT_SATISFIABLE,
            headers={
                **base_headers,
                "Content-Range": f"bytes */{file_size}",
            },
        )

    start, end = parsed
    content_length = end - start + 1
    headers = {
        **base_headers,
        "Content-Range": f"bytes {start}-{end}/{file_size}",
        "Content-Length": str(content_length),
    }
    return StreamingResponse(
        _iter_file_range(file_path, start, end),
        status_code=status.HTTP_206_PARTIAL_CONTENT,
        media_type=content_type,
        headers=headers,
    )
