"""Shared path contract for the Way-A sticker library layout."""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import re

PROJECT_ROOT = Path(__file__).resolve().parent.parent
LIBRARY_ROOT = PROJECT_ROOT / "library"
INBOX_DIR = LIBRARY_ROOT / "_inbox"
COLLECTIONS_DIR = LIBRARY_ROOT / "_collections"
CATALOG_DB = LIBRARY_ROOT / "catalog.sqlite"
TOOLS_DIR = PROJECT_ROOT / "tools"

_INVALID_WIN_CHARS = re.compile(r'[<>:"/\\|?*\x00-\x1f]')


def sanitize_path_segment(name: str, fallback: str = "unknown") -> str:
    """Sanitize a single path segment so it is safe on Windows and POSIX filesystems."""
    cleaned = _INVALID_WIN_CHARS.sub("_", name.strip())
    cleaned = re.sub(r"\s+", " ", cleaned).strip(" .")
    return cleaned or fallback


@dataclass(frozen=True)
class VersionPaths:
    """Standard four-stage subdirectories for a single character version."""

    root: Path
    raw: Path
    webm: Path
    pack: Path
    draft: Path

    def ensure_dirs(self) -> None:
        """Create all stage directories for this version if missing."""
        for path in (self.raw, self.webm, self.pack, self.draft):
            path.mkdir(parents=True, exist_ok=True)


def get_version_paths(category: str, character: str, version: str) -> VersionPaths:
    """Return the stage directory paths for library/<category>/<character>/<version>/."""
    version_root = LIBRARY_ROOT / category / character / version
    return VersionPaths(
        root=version_root,
        raw=version_root / "raw",
        webm=version_root / "webm",
        pack=version_root / "pack",
        draft=version_root / "draft",
    )


def get_classified_paths(
    work: str,
    work_minor: str,
    character: str,
    artist: str,
    version: str | None = None,
) -> VersionPaths:
    """Return four-stage directory paths for the taxonomy hierarchy:
    library/<work>/<work_minor>/<character>/<artist>/[<version>/]{raw,webm,pack,draft}.
    """
    parts = [
        sanitize_path_segment(work),
        sanitize_path_segment(work_minor),
        sanitize_path_segment(character),
        sanitize_path_segment(artist),
    ]
    if version:
        parts.append(sanitize_path_segment(version))
    leaf_root = LIBRARY_ROOT.joinpath(*parts)
    return VersionPaths(
        root=leaf_root,
        raw=leaf_root / "raw",
        webm=leaf_root / "webm",
        pack=leaf_root / "pack",
        draft=leaf_root / "draft",
    )


def get_collection_paths(collection_name: str) -> VersionPaths:
    """Return the stage directory paths for library/_collections/<collection_name>/."""
    collection_root = COLLECTIONS_DIR / collection_name
    return VersionPaths(
        root=collection_root,
        raw=collection_root / "raw",
        webm=collection_root / "webm",
        pack=collection_root / "pack",
        draft=collection_root / "draft",
    )
