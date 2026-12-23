"""Unit tests for the touhou-sticker.cn collection, deduplication, and organization pipeline."""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import math
from pathlib import Path

from PIL import Image
import pytest

import collect.classify_haruya as haruya
import collect.touhou_crawler as crawler
import shared.paths as paths_mod
from shared.catalog import connect_catalog, recompute_exact_duplicates, upsert_metadata_records
from shared.paths import LIBRARY_ROOT, get_classified_paths, sanitize_path_segment


def _make_animated_gif(
    path: Path,
    colors: list[tuple[int, int, int]],
    durations: list[int],
    size: tuple[int, int] = (32, 32),
) -> Path:
    """Create a small multi-frame synthetic GIF for testing."""
    frames = [Image.new("RGB", size, color=c) for c in colors]
    frames[0].save(
        path,
        save_all=True,
        append_images=frames[1:],
        duration=durations,
        loop=0,
    )
    return path


def _make_gradient_image(size: tuple[int, int] = (32, 32), reverse: bool = False) -> Image.Image:
    """Create a horizontal gradient image in RGBA mode."""
    w, h = size
    img = Image.new("RGBA", size)
    pixels = []
    for _y in range(h):
        for x in range(w):
            v = int(255 * (x / max(w - 1, 1)))
            if reverse:
                v = 255 - v
            pixels.append((v, v, v, 255))
    img.putdata(pixels)
    return img


class TestSanitizePathSegment:
    def test_replaces_invalid_windows_and_control_chars(self) -> None:
        raw = 'bad<>:"/\\|?*\x00\x1fname'
        cleaned = sanitize_path_segment(raw)
        for ch in '<>:"/\\|?*\x00\x1f':
            assert ch not in cleaned
        assert cleaned == "bad___________name"

    def test_collapses_whitespace_and_strips_dots(self) -> None:
        assert sanitize_path_segment("  东方   红魔乡...  ") == "东方 红魔乡"
        assert sanitize_path_segment(".leading.and.trailing.") == "leading.and.trailing"

    def test_fallback_on_empty_or_dots_only(self) -> None:
        assert sanitize_path_segment("") == "unknown"
        assert sanitize_path_segment("   ...   ") == "unknown"
        assert sanitize_path_segment("...", fallback="sticker") == "sticker"

    def test_preserves_unicode_names(self) -> None:
        assert sanitize_path_segment("春也Haruya") == "春也Haruya"
        assert sanitize_path_segment("博丽灵梦") == "博丽灵梦"
        assert sanitize_path_segment("仿春也画风_ヤマザナドゥ") == "仿春也画风_ヤマザナドゥ"


class TestGetClassifiedPaths:
    def test_without_version_non_haruya(self) -> None:
        paths = get_classified_paths(
            work="东方Project",
            work_minor="东方红魔乡",
            character="芙兰朵露·斯卡雷特",
            artist="其他画师",
        )
        expected = LIBRARY_ROOT / "东方Project" / "东方红魔乡" / "芙兰朵露·斯卡雷特" / "其他画师"
        assert paths.root == expected
        assert paths.raw == expected / "raw"
        assert paths.webm == expected / "webm"
        assert paths.pack == expected / "pack"
        assert paths.draft == expected / "draft"

    def test_with_version_haruya(self) -> None:
        paths = get_classified_paths(
            work="东方Project",
            work_minor="东方红魔乡",
            character="芙兰朵露·斯卡雷特",
            artist="春也Haruya",
            version="A版",
        )
        expected = (
            LIBRARY_ROOT
            / "东方Project"
            / "东方红魔乡"
            / "芙兰朵露·斯卡雷特"
            / "春也Haruya"
            / "A版"
        )
        assert paths.root == expected
        assert paths.raw == expected / "raw"

    def test_empty_version_omits_version_dir(self) -> None:
        paths_none = get_classified_paths("东方Project", "东方红魔乡", "蕾米莉亚", "画师X", None)
        paths_empty = get_classified_paths("东方Project", "东方红魔乡", "蕾米莉亚", "画师X", "")
        assert paths_none == paths_empty

    def test_sanitizes_unsafe_segments(self) -> None:
        paths = get_classified_paths(
            work="东方:Project",
            work_minor="东方/红魔乡?",
            character="蕾米*",
            artist="画师<1>.",
            version="DLC|01 ",
        )
        expected = LIBRARY_ROOT / "东方_Project" / "东方_红魔乡_" / "蕾米_" / "画师_1_" / "DLC_01"
        assert paths.root == expected


class TestCatalogDatabase:
    def test_upsert_metadata_preserves_download_and_version_fields(self, tmp_path: Path) -> None:
        db_path = tmp_path / "catalog.sqlite"
        conn = connect_catalog(db_path)
        chars_by_id = {
            1: {"character_id": 1, "series": "东方红魔乡"},
        }
        initial_records = [
            {
                "sticker_id": 101,
                "character_id": 1,
                "character_name": "芙兰朵露",
                "artist_id": 1,
                "artist_name": "春也Haruya",
                "commissioner_id": 10,
                "commissioner_name": "zzz（a版）",
                "action_desc": "开心拍手",
                "emotion": "开心",
                "scene_tags": ["日常", "可爱"],
                "upload_time": "2025-01-01 00:00:00",
                "gif_url": "https://cdn.example.com/101.gif",
                "thumb_url": "https://cdn.example.com/101_t.jpg",
            },
            {
                "sticker_id": 102,
                "character_id": 999,  # missing in chars_by_id -> 未分类系列
                "character_name": "未知角色",
                "artist_id": None,
                "artist_name": "",
                "gif_url": "https://cdn.example.com/102.gif",
            },
        ]
        count = upsert_metadata_records(conn, initial_records, chars_by_id)
        assert count == 2

        # Populate download & classification columns on sticker 101
        conn.execute(
            """
            UPDATE stickers
            SET version = 'A版', version_confidence = 0.99, version_method = 'anchor',
                sha256 = 'deadbeef', n_frames = 12, status = 'organized', local_path = '/tmp/101.gif'
            WHERE sticker_id = 101
            """
        )
        conn.commit()

        # Re-upsert with updated action_desc and verify download/version fields are untouched
        updated_records = [
            {
                **initial_records[0],
                "action_desc": "开心拍手_更新",
                "scene_tags": ["日常", "可爱", "欢呼"],
            }
        ]
        upsert_metadata_records(conn, updated_records, chars_by_id)

        r101 = conn.execute("SELECT * FROM stickers WHERE sticker_id = 101").fetchone()
        assert r101["work_minor"] == "东方红魔乡"
        assert r101["action_desc"] == "开心拍手_更新"
        assert json.loads(r101["scene_tags"]) == ["日常", "可爱", "欢呼"]
        assert r101["version"] == "A版"
        assert r101["version_confidence"] == pytest.approx(0.99)
        assert r101["version_method"] == "anchor"
        assert r101["sha256"] == "deadbeef"
        assert r101["n_frames"] == 12
        assert r101["status"] == "organized"
        assert r101["local_path"] == "/tmp/101.gif"

        r102 = conn.execute("SELECT * FROM stickers WHERE sticker_id = 102").fetchone()
        assert r102["work_minor"] == "未分类系列"
        assert r102["artist_name"] == "未知画师"
        conn.close()

    def test_recompute_exact_duplicates_deterministic_and_idempotent(self, tmp_path: Path) -> None:
        db_path = tmp_path / "catalog.sqlite"
        conn = connect_catalog(db_path)
        chars_by_id = {1: {"character_id": 1, "series": "东方红魔乡"}}
        records = [
            {
                "sticker_id": sid,
                "character_id": 1,
                "character_name": "博丽灵梦",
                "artist_id": 1,
                "artist_name": "春也Haruya",
                "gif_url": f"https://cdn.example.com/{sid}.gif",
            }
            for sid in (50, 10, 30, 20, 40, 60)
        ]
        upsert_metadata_records(conn, records, chars_by_id)

        # Assign SHA-256:
        # group A ("aaa"): 10 (canonical), 30 (dup), 50 (dup)
        # group B ("bbb"): 20 (canonical), 40 (dup)
        # pending (""): 60 (ignored)
        sha_map = {10: "aaa", 30: "aaa", 50: "aaa", 20: "bbb", 40: "bbb", 60: ""}
        conn.executemany(
            "UPDATE stickers SET sha256 = ? WHERE sticker_id = ?",
            [(sha, sid) for sid, sha in sha_map.items()],
        )
        conn.commit()

        unique_cnt, dup_cnt = recompute_exact_duplicates(conn)
        assert (unique_cnt, dup_cnt) == (2, 3)

        rows = {
            r["sticker_id"]: (r["is_duplicate"], r["duplicate_of"])
            for r in conn.execute("SELECT sticker_id, is_duplicate, duplicate_of FROM stickers").fetchall()
        }
        assert rows[10] == (0, None)
        assert rows[30] == (1, 10)
        assert rows[50] == (1, 10)
        assert rows[20] == (0, None)
        assert rows[40] == (1, 20)
        assert rows[60] == (0, None)

        # Idempotency check
        assert recompute_exact_duplicates(conn) == (2, 3)

        # If sticker 30 gets a new unique hash, recompute clears its duplicate flag
        conn.execute("UPDATE stickers SET sha256 = 'ccc' WHERE sticker_id = 30")
        conn.commit()
        assert recompute_exact_duplicates(conn) == (3, 2)
        r30 = conn.execute("SELECT is_duplicate, duplicate_of FROM stickers WHERE sticker_id = 30").fetchone()
        assert (r30["is_duplicate"], r30["duplicate_of"]) == (0, None)
        conn.close()


class TestTouhouCrawlerHelpers:
    def test_safe_filename_formatting_and_sanitization(self) -> None:
        assert (
            crawler._safe_filename(42, "开心:挥手/比心", "abcdef1234567890")
            == "00042_开心_挥手_比心_abcdef12.gif"
        )
        assert crawler._safe_filename(7, "", "1234567890") == "00007_sticker_12345678.gif"
        assert crawler._safe_filename(7, "   ", "") == "00007_sticker.gif"

        long_desc = "啊" * 50
        fname = crawler._safe_filename(12345, long_desc, "fedcba987654")
        assert fname == f"12345_{'啊' * 32}_fedcba98.gif"

    def test_compute_dhash_properties(self) -> None:
        left_right = _make_gradient_image(reverse=False)
        right_left = _make_gradient_image(reverse=True)

        h_lr_1 = crawler.compute_dhash(left_right)
        h_lr_2 = crawler.compute_dhash(left_right)
        h_rl = crawler.compute_dhash(right_left)

        assert len(h_lr_1) == 16
        assert int(h_lr_1, 16) >= 0  # valid hex
        assert h_lr_1 == h_lr_2
        assert h_lr_1 != h_rl

        # Custom hash size (4x4 -> 16 bits -> 4 hex chars)
        h_small = crawler.compute_dhash(left_right, hash_size=4)
        assert len(h_small) == 4

        # Transparent RGBA image composited onto white does not crash
        transparent = Image.new("RGBA", (32, 32), (0, 0, 0, 0))
        h_trans = crawler.compute_dhash(transparent)
        assert len(h_trans) == 16

    def test_inspect_gif_file_extracts_metadata(self, tmp_path: Path) -> None:
        gif_path = _make_animated_gif(
            tmp_path / "sample.gif",
            colors=[(255, 0, 0), (0, 255, 0), (0, 0, 255)],
            durations=[80, 120, 100],
            size=(40, 24),
        )
        info = crawler.inspect_gif_file(gif_path)
        expected_bytes = gif_path.read_bytes()
        assert info["file_size"] == len(expected_bytes)
        assert info["sha256"] == hashlib.sha256(expected_bytes).hexdigest()
        assert len(info["dhash"]) == 16
        assert info["width"] == 40
        assert info["height"] == 24
        assert info["n_frames"] == 3
        assert json.loads(info["durations_json"]) == [80, 120, 100]

    def test_organize_and_report_end_to_end(self, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
        fake_lib = tmp_path / "library"
        fake_inbox = fake_lib / "_inbox"
        monkeypatch.setattr(paths_mod, "LIBRARY_ROOT", fake_lib)
        monkeypatch.setattr(paths_mod, "INBOX_DIR", fake_inbox)
        monkeypatch.setattr(crawler, "LIBRARY_ROOT", fake_lib)
        monkeypatch.setattr(crawler, "INBOX_DIR", fake_inbox)

        staging = fake_inbox / "touhou_staging"
        staging.mkdir(parents=True, exist_ok=True)
        db_path = fake_lib / "catalog.sqlite"
        conn = connect_catalog(db_path)

        chars_by_id = {1: {"character_id": 1, "series": "东方红魔乡"}}
        records = [
            {
                "sticker_id": 1,
                "character_id": 1,
                "character_name": "芙兰朵露",
                "artist_id": 1,
                "artist_name": "春也Haruya",
                "action_desc": "比心",
                "gif_url": "https://cdn.example.com/1.gif",
            },
            {
                "sticker_id": 2,
                "character_id": 1,
                "character_name": "芙兰朵露",
                "artist_id": 1,
                "artist_name": "春也Haruya",
                "action_desc": "比心重复",
                "gif_url": "https://cdn.example.com/2.gif",
            },
            {
                "sticker_id": 3,
                "character_id": 1,
                "character_name": "蕾米莉亚",
                "artist_id": 2,
                "artist_name": "非春也画师",
                "action_desc": "喝茶",
                "gif_url": "https://cdn.example.com/3.gif",
            },
            {
                "sticker_id": 4,
                "character_id": 1,
                "character_name": "帕秋莉",
                "artist_id": 1,
                "artist_name": "春也Haruya",
                "action_desc": "看书",
                "gif_url": "https://cdn.example.com/4.gif",
            },
        ]
        upsert_metadata_records(conn, records, chars_by_id)

        # Create GIF files: sticker 1 & 2 have identical bytes (exact duplicate)
        g1 = _make_animated_gif(staging / "00001.gif", [(255, 0, 0), (200, 0, 0)], [100, 100])
        g2 = staging / "00002.gif"
        g2.write_bytes(g1.read_bytes())
        g3 = _make_animated_gif(staging / "00003.gif", [(0, 255, 0), (0, 200, 0)], [90, 90])
        g4 = _make_animated_gif(staging / "00004.gif", [(0, 0, 255), (0, 0, 200)], [70, 70])

        for sid, gpath, ver in [(1, g1, "A版"), (2, g2, "A版"), (3, g3, ""), (4, g4, "")]:
            info = crawler.inspect_gif_file(gpath)
            conn.execute(
                """
                UPDATE stickers
                SET staging_path = ?, file_size = ?, sha256 = ?, dhash = ?,
                    width = ?, height = ?, n_frames = ?, durations_json = ?,
                    version = ?, version_method = 'test', status = 'downloaded'
                WHERE sticker_id = ?
                """,
                (
                    str(gpath),
                    info["file_size"],
                    info["sha256"],
                    info["dhash"],
                    info["width"],
                    info["height"],
                    info["n_frames"],
                    info["durations_json"],
                    ver,
                    sid,
                ),
            )
        conn.commit()
        conn.close()

        # Create a stale empty directory to verify --prune-empty removes it
        stale_dir = fake_lib / "东方Project" / "东方红魔乡" / "空角色" / "空画师" / "raw"
        stale_dir.mkdir(parents=True, exist_ok=True)

        crawler.cmd_organize(
            argparse.Namespace(
                db=str(db_path),
                artist_id=None,
                keep_duplicates=False,
                prune_empty=True,
            )
        )

        assert not stale_dir.exists()

        conn = connect_catalog(db_path)
        by_id = {
            r["sticker_id"]: dict(r)
            for r in conn.execute("SELECT * FROM stickers ORDER BY sticker_id").fetchall()
        }

        # Sticker 1 (Haruya + A版): has version directory
        p1 = Path(by_id[1]["local_path"])
        assert by_id[1]["status"] == "organized"
        assert p1.exists()
        assert p1.parent == fake_lib / "东方Project" / "东方红魔乡" / "芙兰朵露" / "春也Haruya" / "A版" / "raw"

        # Sticker 2 (exact duplicate of 1): skipped and NOT in raw/
        assert by_id[2]["status"] == "duplicate_skipped"
        assert by_id[2]["is_duplicate"] == 1
        assert by_id[2]["duplicate_of"] == 1
        assert Path(by_id[2]["local_path"]).parent.name != "raw"

        # Sticker 3 (non-Haruya): NO version directory
        p3 = Path(by_id[3]["local_path"])
        assert by_id[3]["status"] == "organized"
        assert p3.exists()
        assert p3.parent == fake_lib / "东方Project" / "东方红魔乡" / "蕾米莉亚" / "非春也画师" / "raw"

        # Sticker 4 (Haruya without version): falls back to 未分类_待核验
        p4 = Path(by_id[4]["local_path"])
        assert by_id[4]["status"] == "organized"
        assert p4.exists()
        assert p4.parent == fake_lib / "东方Project" / "东方红魔乡" / "帕秋莉" / "春也Haruya" / "未分类_待核验" / "raw"

        # Verify report CSV and HTML exports
        csv_out = fake_lib / "touhou_catalog.csv"
        html_out = fake_lib / "touhou_haruya_review.html"
        crawler.cmd_report(
            argparse.Namespace(db=str(db_path), csv_out=str(csv_out), html_out=str(html_out))
        )
        assert csv_out.exists()
        assert html_out.exists()
        with csv_out.open("r", encoding="utf-8-sig", newline="") as fh:
            csv_rows = list(csv.DictReader(fh))
        assert len(csv_rows) == 4
        html_text = html_out.read_text(encoding="utf-8")
        assert "A版" in html_text
        assert "未分类_待核验" in html_text
        conn.close()


def _make_moving_gif(
    path: Path,
    pattern: int,
    n_frames: int = 8,
    size: tuple[int, int] = (32, 32),
) -> Path:
    """Create a synthetic animated GIF with a distinctive moving block trajectory."""
    frames = []
    for f in range(n_frames):
        im = Image.new("RGBA", size, (255, 255, 255, 0))
        if pattern == 0:
            x0, y0 = (f * 3) % (size[0] - 8), 4
            color = (220, 40, 40, 255)
        elif pattern == 1:
            x0, y0 = 4, (f * 3) % (size[1] - 8)
            color = (40, 200, 40, 255)
        elif pattern == 2:
            x0, y0 = (f * 3) % (size[0] - 8), (f * 3) % (size[1] - 8)
            color = (40, 40, 220, 255)
        else:
            x0, y0 = size[0] - 10 - (f * 2) % (size[0] - 10), size[1] - 10 - (f * 2) % (size[1] - 10)
            color = (200, 140, 20, 255)
        for y in range(y0, y0 + 8):
            for x in range(x0, x0 + 8):
                im.putpixel((x, y), color)
        frames.append(im)
    frames[0].save(
        path,
        save_all=True,
        append_images=frames[1:],
        duration=[60] * n_frames,
        loop=0,
        disposal=2,
    )
    return path


class TestClassifyHaruya:
    def test_canonical_version_tables_are_consistent_and_windows_safe(self) -> None:
        canonical = set(haruya.CANONICAL_VERSIONS)
        assert len(haruya.CANONICAL_VERSIONS) == 20
        for ver in haruya.CANONICAL_VERSIONS:
            assert sanitize_path_segment(ver) == ver

        assert set(haruya.CANONICAL_POSE_SEEDS.keys()).issubset(canonical)
        assert set(haruya.EXTRA_VERIFIED_PACKS.keys()).issubset(canonical)
        assert set(haruya.PACK_SIZES.keys()).issubset(canonical)
        assert haruya.THEMED_VERSIONS.issubset(canonical)

    def test_extract_gif_features_shapes_and_normalization(self, tmp_path: Path) -> None:
        anim_path = _make_moving_gif(tmp_path / "anim.gif", pattern=0, n_frames=10)
        feat = haruya.extract_gif_features(anim_path, durations_json="[60,60]")
        assert len(feat["m_sp"]) == 256
        assert len(feat["m_3d"]) == 7 * 64
        assert len(feat["alpha"]) == 4 * 256
        assert len(feat["edge"]) == 3 * 256
        assert len(feat["luma"]) == 3 * 64
        assert len(feat["tcurve"]) == 15
        assert feat["nf"] == 10
        assert feat["w"] == 32 and feat["h"] == 32
        assert feat["total_motion"] > 0.0
        for key in ("m_sp", "m_3d", "alpha", "edge", "luma", "tcurve"):
            norm = math.sqrt(sum(v * v for v in feat[key]))
            assert norm == pytest.approx(1.0, abs=1e-4)

        # Static 1-frame GIF should have zero motion without NaN or crash
        static_path = tmp_path / "static.gif"
        Image.new("RGB", (24, 24), (100, 150, 200)).save(static_path)
        sfeat = haruya.extract_gif_features(static_path)
        assert sfeat["nf"] == 1
        assert sfeat["total_motion"] == 0.0
        assert all(v == 0.0 for v in sfeat["m_sp"])

    def test_build_sessions_splits_by_gap_and_excludes_imitation(self) -> None:
        rows = {
            1: {"character_id": 10, "commissioner_id": 1, "upload_time": "2025-01-01T10:00:00Z"},
            2: {"character_id": 10, "commissioner_id": 1, "upload_time": "2025-01-01T10:30:00Z"},
            3: {"character_id": 10, "commissioner_id": 1, "upload_time": "2025-01-01T13:00:00Z"},
            4: {"character_id": 20, "commissioner_id": 1, "upload_time": "2025-01-01T10:05:00Z"},
            5: {
                "character_id": 30,
                "commissioner_id": haruya.IMITATION_COMMISSIONER_ID,
                "upload_time": "2025-01-01T10:05:00Z",
            },
        }
        sess = haruya.build_sessions(rows, gap_seconds=3600.0)
        assert 5 not in sess
        assert sess[1] == sess[2]
        assert sess[3] != sess[1]
        assert sess[4] != sess[1]

    def test_timing_bonus_frame_compatible_and_confidence_calibration(self) -> None:
        assert haruya.timing_bonus(48, set()) == 0.0
        assert haruya.timing_bonus(48, {48}) == pytest.approx(0.08)
        assert haruya.timing_bonus(34, {34}) == pytest.approx(0.015)
        assert haruya.timing_bonus(33, {34}) == pytest.approx(0.01)
        assert haruya.timing_bonus(20, {48}) == pytest.approx(-0.04)
        assert haruya.timing_bonus(45, {48}) == pytest.approx(-0.01)

        assert haruya._frame_compatible(48, {46}) is True
        assert haruya._frame_compatible(48, {45}) is False

        assert haruya._calibrate_confidence(0.2, "commissioner_anchor", False) == 1.0
        assert 0.55 <= haruya._calibrate_confidence(0.4, "custom_or_low_sim", False) <= 0.85
        c_solo = haruya._calibrate_confidence(0.70, "pose_centroid_solo", False)
        c_pack = haruya._calibrate_confidence(0.70, "pose_centroid+pack", True)
        assert 0.50 <= c_solo < c_pack <= 0.995

    def test_classify_persist_and_render_sheets_end_to_end(self, tmp_path: Path) -> None:
        db_path = tmp_path / "catalog.sqlite"
        conn = connect_catalog(db_path)
        chars = {
            1: {"character_id": 1, "series": "东方红魔乡"},
            2: {"character_id": 2, "series": "东方妖妖梦"},
            3: {"character_id": 3, "series": "东方花映冢"},
        }
        # 4 canonical Christmas seed IDs (1648..1651), 4 matching stickers for char 2,
        # 1 imitation sticker (comm=40), 1 non-Haruya control row
        records = []
        gif_paths: dict[int, Path] = {}
        for idx, sid in enumerate(range(1648, 1652)):
            gp = _make_moving_gif(tmp_path / f"{sid}.gif", pattern=idx, n_frames=12)
            gif_paths[sid] = gp
            records.append(
                {
                    "sticker_id": sid,
                    "character_id": 1,
                    "character_name": "芙兰朵露",
                    "artist_id": haruya.HARUYA_ARTIST_ID,
                    "artist_name": "春也Haruya",
                    "commissioner_id": 14,
                    "commissioner_name": "凌云（圣诞）",
                    "upload_time": f"2025-12-20T10:0{idx}:00Z",
                    "gif_url": f"https://cdn.example.com/{sid}.gif",
                }
            )
        for idx, sid in enumerate(range(9001, 9005)):
            gp = _make_moving_gif(tmp_path / f"{sid}.gif", pattern=idx, n_frames=12)
            gif_paths[sid] = gp
            records.append(
                {
                    "sticker_id": sid,
                    "character_id": 2,
                    "character_name": "魂魄妖梦",
                    "artist_id": haruya.HARUYA_ARTIST_ID,
                    "artist_name": "春也Haruya",
                    "commissioner_id": 99,
                    "upload_time": f"2025-12-21T10:0{idx}:00Z",
                    "gif_url": f"https://cdn.example.com/{sid}.gif",
                }
            )
        gp_im = _make_moving_gif(tmp_path / "9010.gif", pattern=0, n_frames=8)
        gif_paths[9010] = gp_im
        records.append(
            {
                "sticker_id": 9010,
                "character_id": 3,
                "character_name": "四季映姬",
                "artist_id": haruya.HARUYA_ARTIST_ID,
                "artist_name": "春也Haruya",
                "commissioner_id": haruya.IMITATION_COMMISSIONER_ID,
                "upload_time": "2025-12-22T10:00:00Z",
                "gif_url": "https://cdn.example.com/9010.gif",
            }
        )
        records.append(
            {
                "sticker_id": 9999,
                "character_id": 1,
                "character_name": "芙兰朵露",
                "artist_id": 8,
                "artist_name": "EmoteLab",
                "gif_url": "https://cdn.example.com/9999.gif",
            }
        )
        upsert_metadata_records(conn, records, chars)

        for sid, gp in gif_paths.items():
            info = crawler.inspect_gif_file(gp)
            conn.execute(
                """
                UPDATE stickers
                SET staging_path = ?, file_size = ?, sha256 = ?, dhash = ?,
                    width = ?, height = ?, n_frames = ?, durations_json = ?, status = 'downloaded'
                WHERE sticker_id = ?
                """,
                (
                    str(gp),
                    info["file_size"],
                    info["sha256"],
                    info["dhash"],
                    info["width"],
                    info["height"],
                    info["n_frames"],
                    info["durations_json"],
                    sid,
                ),
            )
        conn.commit()
        conn.close()

        sheets_dir = tmp_path / "sheets"
        cache_path = tmp_path / "feats.pkl"
        results = haruya.classify_haruya_catalog(
            db_path=db_path,
            cache_path=cache_path,
            dry_run=False,
            sheets_dir=sheets_dir,
        )

        assert len(results) == 9
        assert cache_path.exists()
        assert results[9010].version == "仿春也画风_ヤマザナドゥ"
        assert results[9010].confidence == 1.0
        assert results[9010].method == "commissioner_anchor"
        for sid in range(9001, 9005):
            assert results[sid].version == "圣诞主题"

        # Verify persisted DB state and non-Haruya untouched
        conn = connect_catalog(db_path)
        non_haruya = conn.execute("SELECT version, version_method FROM stickers WHERE sticker_id = 9999").fetchone()
        assert non_haruya["version"] == ""
        assert non_haruya["version_method"] == ""
        im_row = conn.execute("SELECT version, version_confidence FROM stickers WHERE sticker_id = 9010").fetchone()
        assert im_row["version"] == "仿春也画风_ヤマザナドゥ"
        assert im_row["version_confidence"] == pytest.approx(1.0)
        conn.close()

        pngs = list(sheets_dir.glob("*.png"))
        assert len(pngs) >= 2
        with Image.open(pngs[0]) as sheet_img:
            assert sheet_img.width > 0 and sheet_img.height > 0

