"""Bounded, on-demand thumbnail generation for authenticated media endpoints.

Thumbnails are generated from files that have already passed
`server.media.resolve_safe_library_path`. Output is a static single frame at most
320 or 640 pixels on its longest side (never upscaled), encoded as JPEG for
opaque images and PNG when transparency is present. Static images (and the first
frame of GIF/WebP/APNG) are decoded with Pillow; video first frames use the
repository's verified FFmpeg/FFprobe toolchain via `shared.ffmpeg.find_binary`.
"""

from __future__ import annotations

from collections import OrderedDict
from dataclasses import dataclass
import hashlib
import io
from pathlib import Path
import re
import subprocess
import threading

from fastapi import Request, Response, status
from PIL import Image, ImageOps, UnidentifiedImageError

from shared.ffmpeg import find_binary

ALLOWED_THUMB_SIZES = frozenset({320, 640})

STATIC_IMAGE_EXTENSIONS = frozenset({".png", ".jpg", ".jpeg", ".webp", ".gif", ".apng"})
VIDEO_EXTENSIONS = frozenset({".mp4", ".webm"})
SUPPORTED_EXTENSIONS = STATIC_IMAGE_EXTENSIONS | VIDEO_EXTENSIONS

MAX_SOURCE_BYTES = 64 * 1024 * 1024
MAX_IMAGE_PIXELS = 24_000_000
MAX_VIDEO_PIXELS = 16_000_000
MAX_VIDEO_DIMENSION = 8192
MAX_OUTPUT_BYTES = 4 * 1024 * 1024
MAX_DECODED_FRAME_BYTES = 8 * 1024 * 1024
VIDEO_PROBE_TIMEOUT_S = 5.0
VIDEO_DECODE_TIMEOUT_S = 8.0

THUMBNAIL_CACHE_CONTROL = "private, max-age=300"

_CACHE_MAX_ENTRIES = 48
_CACHE_MAX_BYTES = 12 * 1024 * 1024


class ThumbnailError(Exception):
    """Domain error carrying the HTTP status the media router should return."""

    def __init__(self, detail: str, status_code: int = 422) -> None:
        super().__init__(detail)
        self.detail = detail
        self.status_code = status_code


@dataclass(frozen=True)
class _Payload:
    data: bytes
    media_type: str


_CACHE: "OrderedDict[tuple[str, int, int, int], _Payload]" = OrderedDict()
_CACHE_BYTES = 0
_CACHE_LOCK = threading.Lock()


def _cache_get(key: tuple[str, int, int, int]) -> _Payload | None:
    with _CACHE_LOCK:
        payload = _CACHE.get(key)
        if payload is None:
            return None
        _CACHE.move_to_end(key)
        return payload


def _cache_put(key: tuple[str, int, int, int], payload: _Payload) -> None:
    global _CACHE_BYTES
    size = len(payload.data)
    if size > _CACHE_MAX_BYTES:
        return
    with _CACHE_LOCK:
        previous = _CACHE.pop(key, None)
        if previous is not None:
            _CACHE_BYTES -= len(previous.data)
        _CACHE[key] = payload
        _CACHE_BYTES += size
        while len(_CACHE) > _CACHE_MAX_ENTRIES or _CACHE_BYTES > _CACHE_MAX_BYTES:
            _, evicted = _CACHE.popitem(last=False)
            _CACHE_BYTES -= len(evicted.data)


def _encode_frame(frame: Image.Image, thumb_size: int) -> _Payload:
    """Resize one decoded frame without upscaling and encode it safely."""

    try:
        if frame.mode not in ("RGB", "RGBA", "L"):
            if "transparency" in frame.info or "A" in frame.getbands():
                frame = frame.convert("RGBA")
            else:
                frame = frame.convert("RGB")
        elif frame.mode == "L":
            frame = frame.convert("RGB")

        frame.thumbnail((thumb_size, thumb_size), Image.Resampling.LANCZOS)

        if frame.mode == "RGBA":
            alpha_min, _ = frame.getchannel("A").getextrema()
            if alpha_min >= 255:
                frame = frame.convert("RGB")

        buffer = io.BytesIO()
        if frame.mode == "RGBA":
            frame.save(buffer, format="PNG", optimize=True)
            media_type = "image/png"
        else:
            if frame.mode != "RGB":
                frame = frame.convert("RGB")
            frame.save(buffer, format="JPEG", quality=82, optimize=True, progressive=True)
            media_type = "image/jpeg"
    except ThumbnailError:
        raise
    except (OSError, ValueError, MemoryError) as exc:
        raise ThumbnailError("Unable to encode media thumbnail.") from exc

    data = buffer.getvalue()
    if not data:
        raise ThumbnailError("Thumbnail output was empty.")
    if len(data) > MAX_OUTPUT_BYTES:
        raise ThumbnailError(
            "Thumbnail output exceeds the allowed size limit.",
            status_code=413,
        )
    return _Payload(data=data, media_type=media_type)


def _render_static_image(path: Path, thumb_size: int) -> _Payload:
    try:
        with Image.open(path) as image:
            width, height = image.size
            if width <= 0 or height <= 0:
                raise ThumbnailError("Media has invalid image dimensions.")
            if width * height > MAX_IMAGE_PIXELS:
                raise ThumbnailError(
                    "Media dimensions are too large for thumbnail generation.",
                    status_code=413,
                )
            has_transparency = "A" in image.getbands() or "transparency" in image.info
            image.seek(0)
            frame = ImageOps.exif_transpose(image)
            if frame is image:
                frame = image.copy()
            else:
                frame.load()
            if frame.width <= 0 or frame.height <= 0:
                raise ThumbnailError("Media has invalid image dimensions.")
            if frame.width * frame.height > MAX_IMAGE_PIXELS:
                raise ThumbnailError(
                    "Media dimensions are too large for thumbnail generation.",
                    status_code=413,
                )
            if has_transparency and frame.mode not in ("RGBA", "LA", "PA"):
                frame = frame.convert("RGBA")
            return _encode_frame(frame, thumb_size)
    except ThumbnailError:
        raise
    except Image.DecompressionBombError as exc:
        raise ThumbnailError(
            "Media dimensions are too large for thumbnail generation.",
            status_code=413,
        ) from exc
    except (UnidentifiedImageError, OSError, ValueError, SyntaxError, MemoryError) as exc:
        raise ThumbnailError("Unable to decode image for thumbnail.") from exc


def _locate_tool(name: str) -> str:
    try:
        return find_binary(name)
    except (FileNotFoundError, OSError) as exc:
        raise ThumbnailError(
            "Video thumbnail decoding is unavailable on this server.",
            status_code=status.HTTP_415_UNSUPPORTED_MEDIA_TYPE,
        ) from exc


def _probe_video_size(path: Path, ffprobe: str) -> tuple[int, int]:
    command = [
        ffprobe,
        "-v",
        "error",
        "-select_streams",
        "v:0",
        "-show_entries",
        "stream=width,height",
        "-of",
        "csv=p=0",
        str(path),
    ]
    try:
        proc = subprocess.run(
            command,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=VIDEO_PROBE_TIMEOUT_S,
            check=False,
        )
    except subprocess.TimeoutExpired as exc:
        raise ThumbnailError("Timed out while inspecting video for thumbnail.") from exc
    except OSError as exc:
        raise ThumbnailError(
            "Video thumbnail decoding is unavailable on this server.",
            status_code=status.HTTP_415_UNSUPPORTED_MEDIA_TYPE,
        ) from exc

    if proc.returncode != 0:
        raise ThumbnailError("Unable to inspect video for thumbnail.")
    lines = [line.strip() for line in proc.stdout.splitlines() if line.strip()]
    if not lines:
        raise ThumbnailError("Video has no decodable video stream.")
    parts = [part for part in re.split(r"[,\sx]+", lines[0]) if part]
    if len(parts) < 2:
        raise ThumbnailError("Video has no decodable video stream.")
    try:
        width, height = int(parts[0]), int(parts[1])
    except ValueError as exc:
        raise ThumbnailError("Unable to inspect video for thumbnail.") from exc
    if width <= 0 or height <= 0:
        raise ThumbnailError("Video has invalid dimensions.")
    return width, height


def _render_video(path: Path, thumb_size: int) -> _Payload:
    ffmpeg = _locate_tool("ffmpeg")
    ffprobe = _locate_tool("ffprobe")
    width, height = _probe_video_size(path, ffprobe)
    if (
        width * height > MAX_VIDEO_PIXELS
        or width > MAX_VIDEO_DIMENSION
        or height > MAX_VIDEO_DIMENSION
    ):
        raise ThumbnailError(
            "Video dimensions are too large for thumbnail generation.",
            status_code=413,
        )

    ratio = min(1.0, thumb_size / width, thumb_size / height)
    target_width = max(1, int(round(width * ratio)))
    target_height = max(1, int(round(height * ratio)))
    command = [
        ffmpeg,
        "-nostdin",
        "-hide_banner",
        "-loglevel",
        "error",
        "-i",
        str(path),
        "-map",
        "0:v:0",
        "-frames:v",
        "1",
        "-vf",
        f"scale={target_width}:{target_height}:flags=lanczos",
        "-f",
        "image2pipe",
        "-vcodec",
        "png",
        "pipe:1",
    ]
    try:
        proc = subprocess.run(
            command,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=VIDEO_DECODE_TIMEOUT_S,
            check=False,
        )
    except subprocess.TimeoutExpired as exc:
        raise ThumbnailError("Timed out while decoding video for thumbnail.") from exc
    except OSError as exc:
        raise ThumbnailError(
            "Video thumbnail decoding is unavailable on this server.",
            status_code=status.HTTP_415_UNSUPPORTED_MEDIA_TYPE,
        ) from exc

    frame_bytes = proc.stdout or b""
    if proc.returncode != 0 or not frame_bytes:
        raise ThumbnailError("Unable to decode video for thumbnail.")
    if len(frame_bytes) > MAX_DECODED_FRAME_BYTES:
        raise ThumbnailError(
            "Decoded video frame exceeds the allowed size limit.",
            status_code=413,
        )
    try:
        with Image.open(io.BytesIO(frame_bytes)) as frame:
            frame.load()
            if frame.width > thumb_size or frame.height > thumb_size:
                raise ThumbnailError("Decoded video frame exceeded the requested size.")
            return _encode_frame(frame, thumb_size)
    except ThumbnailError:
        raise
    except Image.DecompressionBombError as exc:
        raise ThumbnailError(
            "Decoded video frame exceeds the allowed size limit.",
            status_code=413,
        ) from exc
    except (UnidentifiedImageError, OSError, ValueError, SyntaxError, MemoryError) as exc:
        raise ThumbnailError("Unable to decode video for thumbnail.") from exc


def generate_thumbnail(path: Path, thumb_size: int) -> _Payload:
    """Generate or return a bounded static thumbnail payload for `path`."""

    if thumb_size not in ALLOWED_THUMB_SIZES:
        raise ThumbnailError(
            "Unsupported thumbnail size; allowed sizes are 320 and 640.",
            status_code=422,
        )
    suffix = path.suffix.lower()
    if suffix not in SUPPORTED_EXTENSIONS:
        raise ThumbnailError(
            "Thumbnails are only available for supported image and video media.",
            status_code=status.HTTP_415_UNSUPPORTED_MEDIA_TYPE,
        )
    try:
        stat = path.stat()
    except OSError as exc:
        raise ThumbnailError("Media file is unavailable.") from exc
    if stat.st_size > MAX_SOURCE_BYTES:
        raise ThumbnailError(
            "Media file is too large for thumbnail generation.",
            status_code=413,
        )

    cache_key = (str(path), stat.st_mtime_ns, stat.st_size, thumb_size)
    cached = _cache_get(cache_key)
    if cached is not None:
        return cached

    if suffix in STATIC_IMAGE_EXTENSIONS:
        payload = _render_static_image(path, thumb_size)
    else:
        payload = _render_video(path, thumb_size)

    _cache_put(cache_key, payload)
    return payload


def _parse_single_byte_range(range_header: str, size: int) -> tuple[int, int] | None:
    header = range_header.strip()
    if not header.lower().startswith("bytes="):
        return None
    spec = header[6:].strip()
    if not spec or "," in spec or "-" not in spec or size <= 0:
        return None
    start_s, end_s = spec.split("-", 1)
    start_s, end_s = start_s.strip(), end_s.strip()
    try:
        if start_s == "":
            suffix_length = int(end_s)
            if suffix_length <= 0:
                return None
            return max(0, size - suffix_length), size - 1
        start = int(start_s)
        if start < 0 or start >= size:
            return None
        if end_s == "":
            end = size - 1
        else:
            end = int(end_s)
            if end < start:
                return None
            end = min(end, size - 1)
    except ValueError:
        return None
    return start, end


def build_thumbnail_response(path: Path, thumb_size: int, request: Request) -> Response:
    """Build a private-cacheable, ETag/Range-aware thumbnail response."""

    payload = generate_thumbnail(path, thumb_size)
    data = payload.data
    size = len(data)
    etag = f'"{hashlib.sha256(data).hexdigest()[:24]}-{thumb_size}"'
    base_headers = {
        "Accept-Ranges": "bytes",
        "ETag": etag,
        "Cache-Control": THUMBNAIL_CACHE_CONTROL,
        "Vary": "Authorization",
        "X-Content-Type-Options": "nosniff",
    }

    if_none_match = request.headers.get("if-none-match")
    if if_none_match and if_none_match.strip() == etag:
        return Response(status_code=status.HTTP_304_NOT_MODIFIED, headers=base_headers)

    range_header = request.headers.get("range")
    if not range_header:
        return Response(
            content=data,
            status_code=status.HTTP_200_OK,
            media_type=payload.media_type,
            headers={**base_headers, "Content-Length": str(size)},
        )

    parsed = _parse_single_byte_range(range_header, size)
    if parsed is None:
        return Response(
            status_code=status.HTTP_416_RANGE_NOT_SATISFIABLE,
            headers={**base_headers, "Content-Range": f"bytes */{size}"},
        )
    start, end = parsed
    chunk = data[start : end + 1]
    return Response(
        content=chunk,
        status_code=status.HTTP_206_PARTIAL_CONTENT,
        media_type=payload.media_type,
        headers={
            **base_headers,
            "Content-Range": f"bytes {start}-{end}/{size}",
            "Content-Length": str(len(chunk)),
        },
    )
