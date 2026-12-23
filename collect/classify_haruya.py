"""Multi-signal visual + motion + timing + pack-coherence classifier for 春也Haruya stickers.

Classifies all 春也Haruya (artist_id=1) stickers in ``library/catalog.sqlite`` into their
canonical template versions using:
  1. Explicit commissioner anchors (e.g., commissioner_id=40 -> 仿春也画风_ヤマザナドゥ).
  2. Color-invariant spatiotemporal GIF descriptors:
       - 3D spatiotemporal frame-diff motion (7 x 8 x 8)
       - Spatial motion heatmap (16 x 16)
       - 1D temporal motion rhythm curve (15 bins)
       - Session/character-mean-subtracted pose-delta edge, alpha silhouette, and luma maps
       - Animation timing signatures (n_frames, durations_json)
  3. Two-pass multi-character pose-centroid matching with CSLS anti-hubness scaling.
  4. Upload-session-aware bipartite pack consensus & duplicate-pose / custom-sticker detection.

Does NOT move or organize files on disk; updates ``version``, ``version_confidence``, and
``version_method`` in ``library/catalog.sqlite``.
"""

from __future__ import annotations

import argparse
import array
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from datetime import datetime
import json
import math
import operator
from pathlib import Path
import pickle
import sqlite3
import time
from typing import Any

from PIL import Image, ImageDraw
from rich.console import Console
from rich.table import Table

from shared.catalog import connect_catalog
from shared.paths import CATALOG_DB

console = Console()

HARUYA_ARTIST_ID = 1
IMITATION_COMMISSIONER_ID = 40  # ！P站画师：ヤマザナドゥ（仿春也画风）

# All 20 canonical Windows-safe version folder names from the user's 6 reference screenshots
CANONICAL_VERSIONS: tuple[str, ...] = (
    "A版",
    "B版",
    "C版",
    "升级DLC01",
    "DLC02",
    "DLC03",
    "快餐主题",
    "女仆执事主题",
    "新年主题",
    "地雷系主题",
    "幼儿园主题",
    "圣诞主题",
    "游戏社区主题",
    "游戏社区2主题",
    "游戏系列3主题",
    "换装动态",
    "特殊DLC",
    "板牌",
    "仿春也画风_ヤマザナドゥ",
    "其他或单张定制",
)

# Visually verified canonical 1-pack-per-version pose seeds (each sticker_id = 1 template pose)
CANONICAL_POSE_SEEDS: dict[str, list[int]] = {
    "A版": list(range(461, 481)),  # 20 poses (Flandre pink, comm=10)
    "B版": list(range(1579, 1599)),  # 20 poses (Flandre, comm=11)
    "C版": list(range(5981, 6001)),  # 20 poses (Cirno, comm=91)
    "升级DLC01": [
        1608, 1610, 1612, 1614, 1619, 1620, 1621, 1627, 1628, 1630,
        1631, 1632, 1633, 1635, 1636, 1641, 1643, 1644, 1645, 1647,
    ],  # 20 poses (Flandre, comm=12)
    "DLC02": [
        1609, 1611, 1613, 1615, 1616, 1617, 1618, 1622, 1623, 1624,
        1625, 1626, 1629, 1634, 1637, 1638, 1639, 1640, 1642, 1646,
    ],  # 20 poses (Flandre, comm=12)
    "DLC03": list(range(6001, 6021)),  # 20 poses (Kaguya, comm=35)
    "快餐主题": list(range(1599, 1608)),  # 9 poses (Flandre, comm=45)
    "圣诞主题": list(range(1648, 1652)),  # 4 poses (Flandre, comm=14)
    "新年主题": list(range(172, 184)),  # 12 poses (Cirno, comm=89)
    "地雷系主题": list(range(135, 147)),  # 12 poses (Cirno, comm=4)
    "幼儿园主题": list(range(3754, 3766)),  # 12 poses (Kaguya, comm=35)
    "游戏社区主题": list(range(5968, 5981)),  # 13 poses (Cirno, comm=90: 12 + trophy variant)
    "游戏社区2主题": [
        1151, 1152, 1153, 1154, 1155, 1156, 1157, 1158, 1159, 1160,
        1161, 1162, 1165, 1167, 1169, 1170,
    ],  # 16 poses (Kanako, comm=67)
    "游戏系列3主题": list(range(2965, 2973)),  # 8 poses (Mugetsu, comm=20)
    "女仆执事主题": list(range(6033, 6041)),  # 8 poses (Sakuya, comm=8)
}

# Additional visually verified multi-character packs to anchor Pass 1 centroids cleanly
EXTRA_VERIFIED_PACKS: dict[str, list[int]] = {
    "A版": (
        list(range(1652, 1672))  # Flandre blonde
        + list(range(115, 135))  # Reisen (includes f=50 middle finger variant)
        + list(range(2175, 2195))  # Chimata (f=34 render)
        + list(range(3627, 3647))  # Shanghai (f=34 render)
        + list(range(2923, 2943))  # Old Reimu
        + list(range(360, 380))  # Hong Meiling
        + list(range(848, 868))  # Medicine
    ),
    "B版": (
        list(range(1519, 1539))  # Suwako (comm=44 b版, f=33 render)
        + list(range(95, 115))  # Patchouli (f=33 render)
        + list(range(2586, 2606))  # Koishi (f=34 render)
        + list(range(2843, 2863))  # Kokoro (f=34 render)
        + list(range(2220, 2240))  # Orin (f=33 render)
        + list(range(2485, 2505))  # Koakuma (f=34 render)
    ),
    "C版": list(range(3734, 3754)),  # Kaguya
    "DLC02": list(range(2695, 2714)) + list(range(534, 551)),  # Gengetsu + Satori
    "快餐主题": list(range(1961, 1970)),  # Kaguya
    "圣诞主题": [1952, 1958, 1959, 1960] + list(range(3786, 3790)),  # Kaguya + Koishi
    "新年主题": list(range(2714, 2726)) + list(range(6021, 6033)),  # Gengetsu + Koishi
    "地雷系主题": (
        list(range(2646, 2658))  # Gengetsu
        + [1935, 1936, 1937, 1938, 1939, 1940, 1941, 1942, 1948, 1949, 1950, 1951]  # Kaguya
    ),
    "幼儿园主题": list(range(160, 172)) + list(range(2666, 2678)),  # Cirno + Gengetsu
    "游戏社区主题": list(range(3722, 3734)) + list(range(147, 160)),  # Kaguya + Cirno
    "游戏社区2主题": list(range(5273, 5281)) + list(range(2678, 2686)),  # Old Reimu + Gengetsu
    "游戏系列3主题": list(range(2658, 2666)),  # Gengetsu
}

# Standard pack sizes per version
PACK_SIZES: dict[str, int] = {
    "A版": 20,
    "B版": 20,
    "C版": 20,
    "升级DLC01": 20,
    "DLC02": 20,
    "DLC03": 20,
    "快餐主题": 9,
    "圣诞主题": 4,
    "新年主题": 12,
    "地雷系主题": 12,
    "幼儿园主题": 12,
    "游戏社区主题": 12,
    "游戏社区2主题": 12,
    "游戏系列3主题": 8,
    "女仆执事主题": 8,
}

# Themed packs with distinctive rare timing signatures & props — a non-active solo match
# to one of these requires high raw similarity + compatible frame count.
THEMED_VERSIONS: frozenset[str] = frozenset({
    "快餐主题",
    "圣诞主题",
    "新年主题",
    "地雷系主题",
    "幼儿园主题",
    "游戏社区主题",
    "游戏社区2主题",
    "游戏系列3主题",
    "女仆执事主题",
})

# Signal C: Gentle action_desc keyword hints for distinctive props/poses
POSE_DESC_HINTS: dict[tuple[str, int], tuple[str, ...]] = {
    ("DLC03", 6003): ("红酒", "酒杯", "高脚杯"),
    ("DLC03", 6019): ("震撼", "美味"),
    ("B版", 1593): ("珍珠奶茶", "喝奶茶", "奶茶"),
    ("A版", 480): ("竖大拇指", "竖起大拇指", "点赞"),
    ("A版", 470): ("喝茶", "端杯喝茶"),
    ("A版", 471): ("电脑", "敲键盘"),
    ("升级DLC01", 1641): ("握拳发抖", "咬牙"),
    ("DLC02", 1617): ("探头大哭", "探头哭"),
}

CP_PRONE_POSES: frozenset[tuple[str, int]] = frozenset({
    ("B版", 1596),
    ("DLC02", 1618),
})

GRID = 16
N_SAMPLE = 8
N_CURVE = 16


@dataclass(frozen=True)
class ClassificationResult:
    sticker_id: int
    version: str
    confidence: float
    method: str
    matched_pose_seed: int
    raw_score: float


def _norm_vec(vals: list[float]) -> list[float]:
    s = math.sqrt(sum(v * v for v in vals))
    if s < 1e-9:
        return [0.0] * len(vals)
    inv = 1.0 / s
    return [v * inv for v in vals]


def _pool16_to_8(vec: Any, n_frames: int) -> list[float]:
    out: list[float] = []
    for f in range(n_frames):
        off = f * 256
        for by in range(8):
            for bx in range(8):
                out.append(
                    vec[off + (by * 2) * 16 + bx * 2]
                    + vec[off + (by * 2) * 16 + bx * 2 + 1]
                    + vec[off + (by * 2 + 1) * 16 + bx * 2]
                    + vec[off + (by * 2 + 1) * 16 + bx * 2 + 1]
                )
    return _norm_vec(out)


def extract_gif_features(
    gif_path: Path,
    n_frames: int = 0,
    width: int = 0,
    height: int = 0,
    durations_json: str = "[]",
) -> dict[str, Any]:
    """Extract compact color-invariant spatiotemporal motion, edge, alpha, and luma descriptors."""
    with Image.open(gif_path) as im:
        nf = max(1, int(getattr(im, "n_frames", 1)))
        if width <= 0 or height <= 0:
            width, height = im.size
        if n_frames <= 0:
            n_frames = nf

        if nf == 1:
            idxs = [0] * N_SAMPLE
            c_idxs = [0] * N_CURVE
        else:
            idxs = [min(nf - 1, int(round(i * (nf - 1) / (N_SAMPLE - 1)))) for i in range(N_SAMPLE)]
            c_idxs = [min(nf - 1, int(round(i * (nf - 1) / (N_CURVE - 1)))) for i in range(N_CURVE)]

        needed = sorted(set(idxs) | set(c_idxs))
        cache_rgba: dict[int, bytes] = {}
        cache_gray: dict[int, bytes] = {}
        cache_alpha: dict[int, bytes] = {}
        for idx in needed:
            im.seek(idx)
            rgba = im.convert("RGBA").resize((GRID, GRID), Image.Resampling.BILINEAR)
            bg = Image.new("RGBA", (GRID, GRID), (255, 255, 255, 255))
            comp = Image.alpha_composite(bg, rgba).convert("L")
            cache_rgba[idx] = rgba.tobytes()
            cache_gray[idx] = comp.tobytes()
            cache_alpha[idx] = rgba.getchannel("A").tobytes()

    motion_spatial = [0.0] * (GRID * GRID)
    motion_3d: list[float] = []
    for k in range(N_SAMPLE - 1):
        b1 = cache_rgba[idxs[k]]
        b2 = cache_rgba[idxs[k + 1]]
        diff_grid = [0.0] * (GRID * GRID)
        for p in range(GRID * GRID):
            o = p * 4
            d = (
                abs(b2[o] - b1[o])
                + abs(b2[o + 1] - b1[o + 1])
                + abs(b2[o + 2] - b1[o + 2])
                + 2 * abs(b2[o + 3] - b1[o + 3])
            ) / 1275.0
            diff_grid[p] = d
            motion_spatial[p] += d
        for by in range(8):
            for bx in range(8):
                motion_3d.append(
                    diff_grid[(by * 2) * GRID + bx * 2]
                    + diff_grid[(by * 2) * GRID + bx * 2 + 1]
                    + diff_grid[(by * 2 + 1) * GRID + bx * 2]
                    + diff_grid[(by * 2 + 1) * GRID + bx * 2 + 1]
                )

    temp_curve: list[float] = []
    for k in range(len(c_idxs) - 1):
        b1 = cache_rgba[c_idxs[k]]
        b2 = cache_rgba[c_idxs[k + 1]]
        tot = 0
        for p in range(0, len(b1), 4):
            tot += (
                abs(b2[p] - b1[p])
                + abs(b2[p + 1] - b1[p + 1])
                + abs(b2[p + 2] - b1[p + 2])
                + 2 * abs(b2[p + 3] - b1[p + 3])
            )
        temp_curve.append(tot / (GRID * GRID * 1275.0))

    alpha_seq: list[float] = []
    for k in (0, 2, 5, 7):
        alpha_seq.extend(v / 255.0 for v in cache_alpha[idxs[k]])

    edge_seq: list[float] = []
    for k in (0, 3, 6):
        gb = cache_gray[idxs[k]]
        for y in range(GRID):
            row_o = y * GRID
            y1 = min(GRID - 1, y + 1) * GRID
            for x in range(GRID):
                x1 = min(GRID - 1, x + 1)
                gx = abs(gb[row_o + x1] - gb[row_o + x])
                gy = abs(gb[y1 + x] - gb[row_o + x])
                edge_seq.append((gx + gy) / 510.0)

    luma_seq: list[float] = []
    for k in (0, 3, 6):
        gb = cache_gray[idxs[k]]
        for by in range(8):
            for bx in range(8):
                luma_seq.append(
                    (
                        gb[(by * 2) * GRID + bx * 2]
                        + gb[(by * 2) * GRID + bx * 2 + 1]
                        + gb[(by * 2 + 1) * GRID + bx * 2]
                        + gb[(by * 2 + 1) * GRID + bx * 2 + 1]
                    )
                    / (4.0 * 255.0)
                )

    return {
        "m_sp": array.array("f", _norm_vec(motion_spatial)),
        "m_3d": array.array("f", _norm_vec(motion_3d)),
        "alpha": array.array("f", _norm_vec(alpha_seq)),
        "edge": array.array("f", _norm_vec(edge_seq)),
        "luma": array.array("f", _norm_vec(luma_seq)),
        "tcurve": array.array("f", _norm_vec(temp_curve)),
        "nf": int(n_frames),
        "w": int(width),
        "h": int(height),
        "dur": str(durations_json),
        "total_motion": sum(motion_spatial),
    }


def _parse_upload_ts(upload_time: str) -> float:
    if not upload_time:
        return 0.0
    try:
        return datetime.fromisoformat(upload_time.replace("Z", "+00:00")).timestamp()
    except ValueError:
        return 0.0


def build_sessions(
    rows: dict[int, dict[str, Any]],
    gap_seconds: float = 4500.0,
) -> dict[int, int]:
    """Split non-imitation stickers into upload sessions per (character_id, commissioner_id)."""
    by_cc: dict[tuple[Any, Any], list[tuple[float, int]]] = defaultdict(list)
    for sid, r in rows.items():
        if r.get("commissioner_id") == IMITATION_COMMISSIONER_ID:
            continue
        by_cc[(r["character_id"], r["commissioner_id"])].append(
            (_parse_upload_ts(str(r.get("upload_time") or "")), sid)
        )

    sid_to_sess: dict[int, int] = {}
    sess_id = 0
    for _key, items in sorted(by_cc.items()):
        items.sort()
        cur = [items[0]]
        for ts, sid in items[1:]:
            if ts - cur[-1][0] > gap_seconds:
                sess_id += 1
                for _, s in cur:
                    sid_to_sess[s] = sess_id
                cur = [(ts, sid)]
            else:
                cur.append((ts, sid))
        sess_id += 1
        for _, s in cur:
            sid_to_sess[s] = sess_id
    return sid_to_sess


def timing_bonus(nf1: int, nfs: set[int]) -> float:
    """Compute gentle animation timing compatibility score between a sticker and a pose centroid."""
    if not nfs:
        return 0.0
    if nf1 in nfs:
        return 0.08 if nf1 not in (33, 34) else 0.015
    if any(abs(nf1 - n2) == 1 and {nf1, n2} in ({33, 34}, {44, 45}, {49, 50}) for n2 in nfs):
        return 0.01
    if min(abs(nf1 - n2) for n2 in nfs) >= 6:
        return -0.04
    return -0.01


def _frame_compatible(nf1: int, nfs: set[int]) -> bool:
    """Return True if nf1 is within ±2 frames of any observed frame count for a pose centroid."""
    return any(abs(nf1 - n2) <= 2 for n2 in nfs)


def _resolve_gif_path(row: dict[str, Any]) -> Path:
    for key in ("local_path", "staging_path"):
        val = row.get(key)
        if val:
            p = Path(val)
            if p.exists():
                return p
    raise FileNotFoundError(f"Missing GIF file for sticker_id={row['sticker_id']}")


def load_or_extract_features(
    rows: dict[int, dict[str, Any]],
    cache_path: Path | None = None,
    workers: int = 12,
) -> dict[int, dict[str, Any]]:
    """Load cached GIF features if complete, otherwise extract missing ones in parallel."""
    feats: dict[int, dict[str, Any]] = {}
    if cache_path and cache_path.exists():
        with cache_path.open("rb") as fh:
            cached = pickle.load(fh)
        if isinstance(cached, dict):
            feats.update(cached)

    missing = [r for sid, r in sorted(rows.items()) if sid not in feats]
    if missing:
        t0 = time.time()
        console.print(f"Extracting spatiotemporal features for {len(missing)} GIFs...")

        def _work(r: dict[str, Any]) -> tuple[int, dict[str, Any]]:
            p = _resolve_gif_path(r)
            return int(r["sticker_id"]), extract_gif_features(
                p,
                n_frames=int(r.get("n_frames") or 0),
                width=int(r.get("width") or 0),
                height=int(r.get("height") or 0),
                durations_json=str(r.get("durations_json") or "[]"),
            )

        with ThreadPoolExecutor(max_workers=workers) as ex:
            for idx, (sid, feat) in enumerate(ex.map(_work, missing), 1):
                feats[sid] = feat
                if idx % 500 == 0 or idx == len(missing):
                    console.print(f"  extracted {idx}/{len(missing)} ({time.time() - t0:.1f}s)")

        if cache_path:
            cache_path.parent.mkdir(parents=True, exist_ok=True)
            with cache_path.open("wb") as fh:
                pickle.dump(feats, fh, protocol=pickle.HIGHEST_PROTOCOL)
    return feats


def _build_pose_delta_vectors(
    feats: dict[int, dict[str, Any]],
    rows: dict[int, dict[str, Any]],
    sid_to_sess: dict[int, int],
) -> dict[int, tuple[list[float], int, str]]:
    """Build character/session-mean-subtracted pose-delta + spatiotemporal motion vectors."""
    raw_ch: dict[int, tuple[list[float], list[float], list[float]]] = {}
    by_sess: dict[int, list[int]] = defaultdict(list)
    by_cc: dict[tuple[Any, Any], list[int]] = defaultdict(list)
    by_char: dict[Any, list[int]] = defaultdict(list)

    for sid, r in rows.items():
        if r.get("commissioner_id") == IMITATION_COMMISSIONER_ID or sid not in feats:
            continue
        f = feats[sid]
        e8 = _pool16_to_8(f["edge"], 3)
        a8 = _pool16_to_8(f["alpha"], 4)
        l8 = list(f["luma"])
        raw_ch[sid] = (e8, a8, l8)
        by_sess[sid_to_sess[sid]].append(sid)
        by_cc[(r["character_id"], r["commissioner_id"])].append(sid)
        by_char[r["character_id"]].append(sid)

    def _mean_vecs(sids: list[int]) -> tuple[list[float], list[float], list[float]]:
        n = len(sids)
        me = [0.0] * len(raw_ch[sids[0]][0])
        ma = [0.0] * len(raw_ch[sids[0]][1])
        ml = [0.0] * len(raw_ch[sids[0]][2])
        for sid in sids:
            e, a, l = raw_ch[sid]
            for i, v in enumerate(e):
                me[i] += v
            for i, v in enumerate(a):
                ma[i] += v
            for i, v in enumerate(l):
                ml[i] += v
        inv = 1.0 / n
        return [v * inv for v in me], [v * inv for v in ma], [v * inv for v in ml]

    sess_means = {k: _mean_vecs(sids) for k, sids in by_sess.items() if len(sids) >= 15}
    cc_means = {k: _mean_vecs(sids) for k, sids in by_cc.items() if len(sids) >= 15}
    char_means = {k: _mean_vecs(sids) for k, sids in by_char.items() if len(sids) >= 10}
    global_mean = _mean_vecs(list(raw_ch.keys()))

    packed: dict[int, tuple[list[float], int, str]] = {}
    for sid, (e8, a8, l8) in raw_ch.items():
        r = rows[sid]
        f = feats[sid]
        se = sid_to_sess[sid]
        cc = (r["character_id"], r["commissioner_id"])
        if se in sess_means:
            me, ma, ml = sess_means[se]
        elif cc in cc_means:
            me, ma, ml = cc_means[cc]
        elif r["character_id"] in char_means:
            me, ma, ml = char_means[r["character_id"]]
        else:
            me, ma, ml = global_mean

        de = _norm_vec([v - m for v, m in zip(e8, me)])
        da = _norm_vec([v - m for v, m in zip(a8, ma)])
        dl = _norm_vec([v - m for v, m in zip(l8, ml)])

        parts = [
            (f["m_3d"], math.sqrt(0.30)),
            (f["m_sp"], math.sqrt(0.15)),
            (de, math.sqrt(0.20)),
            (da, math.sqrt(0.15)),
            (dl, math.sqrt(0.12)),
            (f["tcurve"], math.sqrt(0.08)),
        ]
        vec: list[float] = []
        for arr, w in parts:
            vec.extend(v * w for v in arr)
        packed[sid] = (vec, int(f["nf"]), str(f["dur"]))
    return packed


def _calibrate_confidence(raw_score: float, method: str, is_active_pack: bool) -> float:
    """Map raw cosine+timing score into a clean [0.0, 1.0] confidence score."""
    if method == "commissioner_anchor":
        return 1.0
    if method == "custom_or_low_sim":
        # Lower similarity to all templates -> higher confidence that it is genuinely custom
        return round(max(0.55, min(0.85, 1.15 - raw_score)), 4)
    # Typical true template raw_score lies in [0.55, 1.08]
    base = max(0.0, min(1.0, (raw_score - 0.35) / 0.60))
    if is_active_pack:
        base = min(0.995, base + 0.08)
    return round(max(0.50, min(0.995, base)), 4)


def classify_haruya_rows(
    rows: dict[int, dict[str, Any]],
    feats: dict[int, dict[str, Any]],
) -> dict[int, ClassificationResult]:
    """Run the full 3-pass Haruya template classification pipeline on rows + extracted features."""
    sid_to_sess = build_sessions(rows)
    packed = _build_pose_delta_vectors(feats, rows, sid_to_sess)
    mul = operator.mul
    probe_sids = sorted(packed.keys())[::8]

    # Step 1: Align verified multi-character packs to canonical pose seeds (1-to-1 per group)
    pose_members: dict[tuple[str, int], list[int]] = {}
    for ver, seeds in CANONICAL_POSE_SEEDS.items():
        for s in seeds:
            if s in packed:
                pose_members[(ver, s)] = [s]

    for ver, extra_sids in EXTRA_VERIFIED_PACKS.items():
        seeds = [s for s in CANONICAL_POSE_SEEDS[ver] if s in packed]
        by_group: dict[tuple[Any, Any], list[int]] = defaultdict(list)
        for esid in extra_sids:
            if esid in packed:
                by_group[(rows[esid]["character_id"], rows[esid]["commissioner_id"])].append(esid)
        for g_sids in by_group.values():
            pairs = []
            for esid in g_sids:
                ev, enf, _ = packed[esid]
                for s in seeds:
                    sv, snf, _ = packed[s]
                    pairs.append((sum(map(mul, ev, sv)) + timing_bonus(enf, {snf}), esid, s))
            pairs.sort(reverse=True)
            ue: set[int] = set()
            us: set[int] = set()
            for _sc, esid, s in pairs:
                if esid in ue or s in us:
                    continue
                pose_members[(ver, s)].append(esid)
                ue.add(esid)
                us.add(s)

    def _build_centroids(members: dict[tuple[str, int], list[int]]):
        cents = []
        for (ver, seed_sid), sids in members.items():
            dim = len(packed[seed_sid][0])
            avg = [0.0] * dim
            nfs: set[int] = set()
            char_ids: set[int] = set()
            for sid in sids:
                v, nf, _ = packed[sid]
                for i, val in enumerate(v):
                    avg[i] += val
                nfs.add(nf)
                char_ids.add(int(rows[sid]["character_id"]))
            cents.append((ver, seed_sid, _norm_vec(avg), nfs, char_ids, len(sids)))

        hubs: list[float] = []
        for _ver, _seed_sid, cvec, nfs, _cids, _cnt in cents:
            scs = [
                sum(map(mul, packed[qsid][0], cvec)) + timing_bonus(packed[qsid][1], nfs)
                for qsid in probe_sids
            ]
            scs.sort(reverse=True)
            k = max(1, min(15, len(scs)))
            hubs.append(sum(scs[:k]) / k)
        return cents, hubs

    def _score_all(cents, hubs):
        pose_nfs: dict[tuple[str, int], set[int]] = {
            (ver, seed_sid): nfs for ver, seed_sid, _cvec, nfs, _cids, _cnt in cents
        }
        res = {}
        for sid, (qvec, nf1, _dur1) in packed.items():
            qcid = int(rows[sid]["character_id"])
            qsess = sid_to_sess[sid]
            qdesc = str(rows[sid].get("action_desc") or "")
            scored = []
            for j, (ver, seed_sid, cvec, nfs, cids, _cnt) in enumerate(cents):
                raw = sum(map(mul, qvec, cvec)) + timing_bonus(nf1, nfs)
                # Signal C: gentle action_desc keyword boost for distinctive props
                hints = POSE_DESC_HINTS.get((ver, seed_sid))
                if hints and any(h in qdesc for h in hints):
                    raw += 0.08
                # Prevent 1-character centroid (e.g., DLC03 = Kaguya only) from leaking onto
                # OTHER upload sessions of the SAME character.
                if len(cids) == 1 and qcid in cids and qsess != sid_to_sess[seed_sid]:
                    raw -= 0.12
                csls = raw - 0.25 * hubs[j]
                scored.append((csls, raw, ver, seed_sid))
            scored.sort(reverse=True)
            top_csls, top_raw, top_ver, top_pose = scored[0]
            sec_csls = next((sc for sc, _, v, _ in scored[1:] if v != top_ver), -9.0)
            res[sid] = (top_ver, top_pose, top_raw, top_csls, top_csls - sec_csls, scored)
        return res, pose_nfs

    # Pass 1: Initial pose-centroid scoring
    cents1, hubs1 = _build_centroids(pose_members)
    pass1, pose_nfs1 = _score_all(cents1, hubs1)

    # Pass 2: Bootstrap up to 25 diverse characters per pose centroid (high-confidence,
    # frame-compatible matches only so rare-frame packs never get contaminated)
    boot_members = {k: list(v) for k, v in pose_members.items()}
    boot_chars = {k: {int(rows[s]["character_id"]) for s in v} for k, v in boot_members.items()}
    for sid, (ver, pose, raw, _csls, marg, _scored) in sorted(pass1.items(), key=lambda x: -x[1][4]):
        key = (ver, pose)
        cid = int(rows[sid]["character_id"])
        if cid in boot_chars[key] or len(boot_members[key]) >= 25:
            continue
        if ver in THEMED_VERSIONS and not _frame_compatible(packed[sid][1], pose_nfs1[key]):
            continue
        if raw >= 0.62 and marg >= 0.05:
            boot_members[key].append(sid)
            boot_chars[key].add(cid)

    cents2, hubs2 = _build_centroids(boot_members)
    pass2, pose_nfs2 = _score_all(cents2, hubs2)

    # Pass 3: Upload-session-aware bipartite pack consensus
    by_sess: dict[int, list[int]] = defaultdict(list)
    for sid in packed:
        by_sess[sid_to_sess[sid]].append(sid)

    results: dict[int, ClassificationResult] = {}
    for sid, r in rows.items():
        if r.get("commissioner_id") == IMITATION_COMMISSIONER_ID:
            results[sid] = ClassificationResult(
                sticker_id=sid,
                version="仿春也画风_ヤマザナドゥ",
                confidence=1.0,
                method="commissioner_anchor",
                matched_pose_seed=-1,
                raw_score=1.0,
            )

    for _se_id, g_sids in sorted(by_sess.items()):
        ver_poses: dict[str, set[int]] = defaultdict(set)
        for sid in g_sids:
            ver, pose, raw, _csls, _marg, _scored = pass2[sid]
            if raw >= 0.50:
                ver_poses[ver].add(pose)

        active_vers: set[str] = set()
        for ver, poses in ver_poses.items():
            psize = PACK_SIZES[ver]
            min_need = max(3, int(math.ceil(psize * 0.55)))
            if len(poses) >= min_need:
                active_vers.add(ver)

        ver_mult: dict[str, int] = {}
        for ver in active_vers:
            cnt_v = sum(1 for sid in g_sids if pass2[sid][0] == ver and pass2[sid][2] >= 0.50)
            ver_mult[ver] = max(1, int(round(cnt_v / PACK_SIZES[ver])))

        edges = []
        for sid in g_sids:
            nf1 = packed[sid][1]
            _tv, _tp, _tr, _tc, _tm, scored = pass2[sid]
            for csls, raw, ver, pose in scored[:20]:
                if ver in active_vers:
                    # Active themed packs still require frame-count compatibility + reasonable raw
                    # so an unrelated f=34 sticker can never fill an unused f=48 themed slot.
                    if ver in THEMED_VERSIONS and (
                        raw < 0.55 or not _frame_compatible(nf1, pose_nfs2[(ver, pose)])
                    ):
                        continue
                    adj = csls + 0.10
                    method = "pose_centroid+pack"
                else:
                    # Themed packs in non-active sessions require strong visual match AND
                    # compatible frame count (prevents 1-off false leaks to 新年/幼儿园/地雷系).
                    if ver in THEMED_VERSIONS:
                        if raw < 0.78 or not _frame_compatible(nf1, pose_nfs2[(ver, pose)]):
                            continue
                    # Solo match to CP-prone poses (watering can / hugging) outside an active pack
                    # is typically a 2-character CP custom sticker unless visual match is very high.
                    elif (ver, pose) in CP_PRONE_POSES and raw < 0.78:
                        continue
                    elif raw < 0.50:
                        continue
                    adj = csls
                    method = "pose_centroid_solo"
                edges.append((adj, raw, csls, sid, ver, pose, method))

        edges.sort(reverse=True)
        assigned_sid: set[int] = set()
        pose_usage: Counter[tuple[str, int]] = Counter()

        # Precompute each sticker's top-1 strong match so we never force a clear duplicate
        # of an active-pack pose, a boba-tea variant, or a CP-prone top-1 match into a weak
        # fallback slot of an unrelated version!
        top1_strong: dict[int, tuple[float, float, str, int]] = {}
        for sid in g_sids:
            top_ver, top_pose, top_raw, top_csls, _tm, _sc = pass2[sid]
            is_cp_top = (top_ver, top_pose) in CP_PRONE_POSES and top_raw >= 0.62
            is_boba_top = (top_ver, top_pose) == ("B版", 1593) and top_raw >= 0.60
            if (top_ver in active_vers and top_raw >= 0.74) or is_cp_top or is_boba_top:
                top1_strong[sid] = (top_csls, top_raw, top_ver, top_pose)

        for adj, raw, csls, sid, ver, pose, method in edges:
            if sid in assigned_sid:
                continue
            max_u = ver_mult.get(ver, 1)
            if pose_usage[(ver, pose)] >= max_u:
                continue
            if raw < 0.45:
                continue
            if sid in top1_strong:
                t_csls, t_raw, t_ver, t_pose = top1_strong[sid]
                if (ver, pose) != (t_ver, t_pose) and (t_raw - raw) >= 0.12:
                    continue
            assigned_sid.add(sid)
            pose_usage[(ver, pose)] += 1
            results[sid] = ClassificationResult(
                sticker_id=sid,
                version=ver,
                confidence=_calibrate_confidence(raw, method, ver in active_vers),
                method=method,
                matched_pose_seed=pose,
                raw_score=round(raw, 4),
            )

        # Handle remaining unassigned stickers (genuine extra copies of an exact standard pose vs custom CP/1-off stickers)
        for sid in g_sids:
            if sid in assigned_sid:
                continue
            top_ver, top_pose, top_raw, top_csls, top_marg, _scored = pass2[sid]
            is_cp_prone_pose = (top_ver, top_pose) in CP_PRONE_POSES
            # Extra copy of a standard pose (e.g., 2nd A版 #461/#466, 2nd B版 #1583/#1593 boba tea)
            is_boba_extra = (top_ver, top_pose) == ("B版", 1593) and top_raw >= 0.60
            if (not is_cp_prone_pose and top_raw >= 0.74 and top_marg >= 0.08) or is_boba_extra:
                method = "pose_centroid_extra"
                results[sid] = ClassificationResult(
                    sticker_id=sid,
                    version=top_ver,
                    confidence=_calibrate_confidence(top_raw, method, top_ver in active_vers),
                    method=method,
                    matched_pose_seed=top_pose,
                    raw_score=round(top_raw, 4),
                )
            else:
                method = "custom_or_low_sim"
                results[sid] = ClassificationResult(
                    sticker_id=sid,
                    version="其他或单张定制",
                    confidence=_calibrate_confidence(top_raw, method, False),
                    method=method,
                    matched_pose_seed=top_pose,
                    raw_score=round(top_raw, 4),
                )

    # Ensure exact SHA-256 duplicates inherit their canonical sticker's version if canonical is Haruya
    for sid, r in rows.items():
        dup_of = r.get("duplicate_of")
        if r.get("is_duplicate") and dup_of is not None and int(dup_of) in results:
            canon = results[int(dup_of)]
            if sid in results and results[sid].version != canon.version:
                results[sid] = ClassificationResult(
                    sticker_id=sid,
                    version=canon.version,
                    confidence=canon.confidence,
                    method=f"dup_of_{canon.method}",
                    matched_pose_seed=canon.matched_pose_seed,
                    raw_score=canon.raw_score,
                )

    return results


def persist_classifications(
    conn: sqlite3.Connection,
    results: dict[int, ClassificationResult],
) -> int:
    """Persist version, version_confidence, and version_method into catalog.sqlite with retry."""
    conn.execute("PRAGMA busy_timeout=60000;")
    payload = [
        (r.version, float(r.confidence), r.method, int(r.sticker_id))
        for r in results.values()
    ]
    for attempt in range(8):
        try:
            conn.executemany(
                """
                UPDATE stickers
                SET version = ?, version_confidence = ?, version_method = ?,
                    updated_at = CURRENT_TIMESTAMP
                WHERE sticker_id = ?
                """,
                payload,
            )
            conn.commit()
            return len(payload)
        except sqlite3.OperationalError as exc:
            if "locked" not in str(exc).lower() or attempt == 7:
                raise
            time.sleep(0.5 * (attempt + 1))
    return 0


def render_verification_sheets(
    rows: dict[int, dict[str, Any]],
    results: dict[int, ClassificationResult],
    out_dir: Path,
    max_per_version: int = 40,
) -> list[Path]:
    """Generate contact-sheet PNGs for every classified version bucket + low-confidence audit."""
    out_dir.mkdir(parents=True, exist_ok=True)
    by_ver: dict[str, list[ClassificationResult]] = defaultdict(list)
    for r in results.values():
        by_ver[r.version].append(r)

    def _draw_grid(items: list[ClassificationResult], out_path: Path, cols: int = 10, thumb: int = 120, lh: int = 30) -> Path:
        n = len(items)
        r_cnt = max(1, (n + cols - 1) // cols)
        canvas = Image.new("RGB", (cols * thumb, r_cnt * (thumb + lh)), (245, 245, 245))
        draw = ImageDraw.Draw(canvas)
        for idx, res in enumerate(items):
            row = rows[res.sticker_id]
            rr, cc = divmod(idx, cols)
            x0, y0 = cc * thumb, rr * (thumb + lh)
            p = _resolve_gif_path(row)
            with Image.open(p) as im:
                nf = getattr(im, "n_frames", 1)
                im.seek(min(nf - 1, max(0, nf // 3)))
                rgba = im.convert("RGBA")
                bg = Image.new("RGBA", rgba.size, (255, 255, 255, 255))
                comp = Image.alpha_composite(bg, rgba).convert("RGB")
                comp.thumbnail((thumb - 4, thumb - 4), Image.Resampling.LANCZOS)
                canvas.paste(comp, (x0 + (thumb - comp.width) // 2, y0 + (thumb - comp.height) // 2))
            draw.rectangle([x0, y0, x0 + thumb - 1, y0 + thumb + lh - 1], outline=(205, 205, 205))
            draw.text((x0 + 3, y0 + thumb + 2), f"#{res.sticker_id} c={res.confidence:.2f}", fill=(20, 20, 20))
            draw.text((x0 + 3, y0 + thumb + 15), f"r={res.raw_score:.2f} p={res.matched_pose_seed}", fill=(90, 90, 90))
        canvas.save(out_path, "PNG")
        return out_path

    created: list[Path] = []
    for idx, ver in enumerate(CANONICAL_VERSIONS, 1):
        items = by_ver.get(ver, [])
        if not items:
            continue
        # Sample evenly across characters & lowest-to-highest scores so errors surface immediately!
        items_sorted = sorted(items, key=lambda x: (x.raw_score, x.sticker_id))
        if len(items_sorted) <= max_per_version or ver == "其他或单张定制":
            sample = items_sorted
        else:
            # Take the 15 lowest-scoring + 25 evenly strided across the rest!
            low_part = items_sorted[:15]
            rest = items_sorted[15:]
            step = max(1, len(rest) // (max_per_version - 15))
            sample = low_part + rest[::step][: (max_per_version - 15)]
        safe_name = f"{idx:02d}_{ver}_{len(items)}.png"
        created.append(_draw_grid(sample, out_dir / safe_name))

    # Also create a dedicated lowest-confidence audit sheet (bottom 60 non-custom stickers)
    low_non_custom = sorted(
        [r for r in results.values() if r.version not in ("其他或单张定制", "仿春也画风_ヤマザナドゥ")],
        key=lambda x: x.raw_score,
    )[:60]
    if low_non_custom:
        created.append(_draw_grid(low_non_custom, out_dir / "99_lowest60_noncustom.png"))
    return created


def classify_haruya_catalog(
    db_path: Path = CATALOG_DB,
    cache_path: Path | None = None,
    dry_run: bool = False,
    sheets_dir: Path | None = None,
) -> dict[int, ClassificationResult]:
    """End-to-end entry point: load Haruya rows, extract/cache features, classify, persist."""
    conn = connect_catalog(db_path)
    conn.execute("PRAGMA busy_timeout=60000;")
    rows = {
        int(r["sticker_id"]): dict(r)
        for r in conn.execute(
            "SELECT * FROM stickers WHERE artist_id = ? ORDER BY sticker_id ASC",
            (HARUYA_ARTIST_ID,),
        ).fetchall()
    }
    if not rows:
        conn.close()
        console.print("[yellow]No 春也Haruya stickers found in catalog.[/yellow]")
        return {}

    feats = load_or_extract_features(rows, cache_path=cache_path)
    results = classify_haruya_rows(rows, feats)

    if not dry_run:
        updated = persist_classifications(conn, results)
        console.print(f"[green]Updated {updated} 春也Haruya rows in {db_path}[/green]")
    else:
        console.print("[yellow]Dry run: catalog.sqlite not modified.[/yellow]")
    conn.close()

    # Print Rich summary table
    table = Table(title=f"春也Haruya Version Classification ({len(results)} stickers)")
    table.add_column("Version")
    table.add_column("Total", justify="right")
    table.add_column("Unique", justify="right")
    table.add_column("Min Conf", justify="right")
    table.add_column("Med Conf", justify="right")
    table.add_column("Med Raw", justify="right")

    by_ver: dict[str, list[ClassificationResult]] = defaultdict(list)
    for r in results.values():
        by_ver[r.version].append(r)

    for ver in CANONICAL_VERSIONS:
        items = by_ver.get(ver, [])
        if not items:
            continue
        uniq = sum(1 for x in items if not rows[x.sticker_id].get("is_duplicate"))
        confs = sorted(x.confidence for x in items)
        raws = sorted(x.raw_score for x in items)
        table.add_row(
            ver,
            str(len(items)),
            str(uniq),
            f"{confs[0]:.3f}",
            f"{confs[len(confs) // 2]:.3f}",
            f"{raws[len(raws) // 2]:.3f}",
        )
    console.print(table)

    if sheets_dir:
        created = render_verification_sheets(rows, results, sheets_dir)
        console.print(f"[green]Rendered {len(created)} verification contact sheets into {sheets_dir}[/green]")

    return results


def build_arg_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Classify 春也Haruya stickers into canonical template versions.")
    p.add_argument("--db", type=Path, default=CATALOG_DB, help="Path to library/catalog.sqlite")
    p.add_argument("--cache", type=Path, default=None, help="Optional pickle cache path for extracted GIF features")
    p.add_argument("--dry-run", action="store_true", help="Compute & display breakdown without modifying DB")
    p.add_argument("--sheets-dir", type=Path, default=None, help="Optional directory to render verification contact sheets")
    return p


def main(argv: list[str] | None = None) -> None:
    args = build_arg_parser().parse_args(argv)
    classify_haruya_catalog(
        db_path=args.db,
        cache_path=args.cache,
        dry_run=args.dry_run,
        sheets_dir=args.sheets_dir,
    )


if __name__ == "__main__":
    main()
