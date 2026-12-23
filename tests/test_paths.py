"""Unit tests for shared library path contracts."""

from shared.paths import COLLECTIONS_DIR, LIBRARY_ROOT, get_collection_paths, get_version_paths


def test_version_paths_layout() -> None:
    paths = get_version_paths("动漫", "芙莉莲", "v1_日常")
    expected_root = LIBRARY_ROOT / "动漫" / "芙莉莲" / "v1_日常"
    assert paths.root == expected_root
    assert paths.raw == expected_root / "raw"
    assert paths.webm == expected_root / "webm"
    assert paths.pack == expected_root / "pack"
    assert paths.draft == expected_root / "draft"


def test_collection_paths_layout() -> None:
    paths = get_collection_paths("打工人合集")
    expected_root = COLLECTIONS_DIR / "打工人合集"
    assert paths.root == expected_root
    assert paths.webm == expected_root / "webm"
