"""Conservative, local-only sticker metadata classification for workflow batches.

This module intentionally avoids visual/style attribution and model calls. A sticker is
classified only when verifiable local evidence agrees on one (artist, character) pair:

* an explicit human confirmation stored on the catalog row,
* trusted catalog/upload-form metadata with a real provenance source,
* an alias or filename template stored in the local workflow ledger,
* an exact SHA-256 match to an already confirmed catalog asset,
* an exact normalized match to an already confirmed pair.

Any disagreement, missing evidence, or conflicting near-duplicate evidence leaves the
item in ``needs_confirmation`` with all candidate sources recorded. Near-duplicate
perceptual hashes are only used to detect conflicts, never to infer identity.
"""

from __future__ import annotations

from dataclasses import dataclass, field
import fnmatch
from pathlib import Path
import re
import sqlite3
import unicodedata
from typing import Any

# Values used as placeholders by legacy crawlers, upload defaults, and older UI forms.
UNCLASSIFIED_VALUES: frozenset[str] = frozenset(
    {
        "",
        "manual",
        "general",
        "unknown",
        "unclassified",
        "none",
        "n/a",
        "-",
        "未分类",
        "未分类系列",
        "未分类_待核验",
        "待确认",
        "未知画师",
        "未知角色",
    }
)

_WEAK_SOURCE_SITES: frozenset[str] = frozenset(
    {"", "manual", "unknown", "unknown_source", "local", "none", "unclassified", "待确认"}
)
_NEAR_DUP_DHASH_THRESHOLD = 6
_SPACE_RE = re.compile(r"\s+")


def normalize_text(value: Any) -> str:
    """Return a conservative comparison key (NFKC, case-folded, whitespace-collapsed)."""
    text = unicodedata.normalize("NFKC", str(value or "")).casefold()
    return _SPACE_RE.sub(" ", text).strip()


def is_unclassified(value: Any) -> bool:
    cleaned = str(value or "").strip()
    if not cleaned:
        return True
    if cleaned.casefold() in UNCLASSIFIED_VALUES:
        return True
    return normalize_text(cleaned) in {normalize_text(v) for v in UNCLASSIFIED_VALUES}


def clean_pair(artist: Any, character: Any) -> tuple[str, str] | None:
    """Return a usable metadata pair, or None when either side is a placeholder."""
    art = str(artist or "").strip()
    char = str(character or "").strip()
    if is_unclassified(art) or is_unclassified(char):
        return None
    return art, char


def _pair_key(pair: tuple[str, str]) -> tuple[str, str]:
    return normalize_text(pair[0]), normalize_text(pair[1])


def _source_site(row: dict[str, Any]) -> str:
    return str(row.get("source_site") or "").strip()


def _trusted_source_evidence(row: dict[str, Any], pair: tuple[str, str]) -> dict[str, Any] | None:
    """Use explicit stored metadata only when its provenance is trustworthy."""
    method = str(row.get("version_method") or "").strip().lower()
    source_site = _source_site(row)
    if method == "user_confirmed":
        return {
            "kind": "user_confirmed",
            "source": "user_confirmed",
            "artist": pair[0],
            "character": pair[1],
            "confidence": 1.0,
            "detail": "stored version_method=user_confirmed",
        }
    if not source_site or source_site.casefold() in _WEAK_SOURCE_SITES:
        return None
    if source_site.casefold() == "manual_upload":
        return {
            "kind": "trusted_source",
            "source": "upload_form:manual_upload",
            "artist": pair[0],
            "character": pair[1],
            "confidence": 0.85,
            "detail": "explicit upload-form metadata",
        }
    return {
        "kind": "trusted_source",
        "source": f"catalog_source:{source_site}",
        "artist": pair[0],
        "character": pair[1],
        "confidence": 0.85,
        "detail": f"catalog metadata from {source_site}",
    }


def _alias_evidence(
    conn: sqlite3.Connection,
    raw_artist: str,
    raw_character: str,
) -> list[dict[str, Any]]:
    try:
        rows = conn.execute(
            "SELECT alias_id, alias_artist, alias_character, canonical_artist, canonical_character, source "
            "FROM workflow_aliases WHERE enabled=1 ORDER BY alias_id"
        ).fetchall()
    except sqlite3.OperationalError:
        return []
    out: list[dict[str, Any]] = []
    raw_art_key = normalize_text(raw_artist)
    raw_char_key = normalize_text(raw_character)
    for row in rows:
        alias_pair = clean_pair(row["canonical_artist"], row["canonical_character"])
        if alias_pair is None:
            continue
        a_art = normalize_text(row["alias_artist"])
        a_char = normalize_text(row["alias_character"])
        if not a_art and not a_char:
            continue
        if a_art and (not raw_art_key or raw_art_key != a_art):
            continue
        if a_char and (not raw_char_key or raw_char_key != a_char):
            continue
        out.append(
            {
                "kind": "alias",
                "source": f"alias:{int(row['alias_id'])}",
                "artist": alias_pair[0],
                "character": alias_pair[1],
                "confidence": 0.9,
                "detail": str(row["source"] or f"{row['alias_artist']}/{row['alias_character']}"),
            }
        )
    return out


def _template_evidence(
    conn: sqlite3.Connection,
    local_path: str,
) -> list[dict[str, Any]]:
    try:
        rows = conn.execute(
            "SELECT template_id, name_pattern, artist, character, source "
            "FROM workflow_classification_templates WHERE enabled=1 ORDER BY template_id"
        ).fetchall()
    except sqlite3.OperationalError:
        return []
    raw_path = str(local_path or "").strip()
    if not raw_path:
        return []
    posix_path = normalize_text(Path(raw_path).as_posix())
    basename = normalize_text(Path(raw_path).name)
    out: list[dict[str, Any]] = []
    for row in rows:
        pair = clean_pair(row["artist"], row["character"])
        if pair is None:
            continue
        pattern_raw = normalize_text(row["name_pattern"])
        if not pattern_raw:
            continue
        target = posix_path if "/" in pattern_raw else basename
        if fnmatch.fnmatchcase(target, pattern_raw):
            out.append(
                {
                    "kind": "template",
                    "source": f"template:{row['template_id']}",
                    "artist": pair[0],
                    "character": pair[1],
                    "confidence": 0.85,
                    "detail": str(row["source"] or row["name_pattern"]),
                }
            )
    return out


def _confirmed_reference_evidence(conn: sqlite3.Connection, row: dict[str, Any]) -> list[dict[str, Any]]:
    sha = str(row.get("sha256") or "").strip()
    if not sha:
        return []
    sid = int(row.get("sticker_id") or 0)
    try:
        refs = conn.execute(
            "SELECT sticker_id, artist_name, character_name, version_method, source_site "
            "FROM stickers WHERE sha256=? AND sticker_id<>? ORDER BY sticker_id",
            (sha, sid),
        ).fetchall()
    except sqlite3.OperationalError:
        return []
    out: list[dict[str, Any]] = []
    for ref in refs:
        pair = clean_pair(ref["artist_name"], ref["character_name"])
        if pair is None:
            continue
        method = str(ref["version_method"] or "").strip().lower()
        source_site = str(ref["source_site"] or "").strip()
        if method != "user_confirmed" and (
            not source_site or source_site.casefold() in _WEAK_SOURCE_SITES
        ):
            continue
        confirmed = method == "user_confirmed"
        out.append(
            {
                "kind": "confirmed_reference" if confirmed else "reference",
                "source": f"{'confirmed' if confirmed else 'trusted'}_sha256:{int(ref['sticker_id'])}",
                "artist": pair[0],
                "character": pair[1],
                "confidence": 1.0 if confirmed else 0.9,
                "detail": "exact SHA-256 match to catalog asset",
            }
        )
    return out


def _normalized_confirmed_evidence(
    conn: sqlite3.Connection,
    raw_pair: tuple[str, str] | None,
) -> list[dict[str, Any]]:
    if raw_pair is None:
        return []
    key = _pair_key(raw_pair)
    try:
        rows = conn.execute(
            "SELECT sticker_id, artist_name, character_name FROM stickers "
            "WHERE version_method='user_confirmed' ORDER BY sticker_id"
        ).fetchall()
    except sqlite3.OperationalError:
        return []
    out: list[dict[str, Any]] = []
    seen: set[tuple[str, str]] = set()
    for ref in rows:
        pair = clean_pair(ref["artist_name"], ref["character_name"])
        if pair is None or _pair_key(pair) != key:
            continue
        if _pair_key(pair) in seen:
            continue
        seen.add(_pair_key(pair))
        out.append(
            {
                "kind": "normalized_confirmed",
                "source": f"normalized_confirmed:{int(ref['sticker_id'])}",
                "artist": pair[0],
                "character": pair[1],
                "confidence": 0.85,
                "detail": "normalized match to user-confirmed catalog pair",
            }
        )
    return out


def _dhash_hamming(a: Any, b: Any) -> int | None:
    left = str(a or "").strip().lower()
    right = str(b or "").strip().lower()
    if not left or not right:
        return None
    try:
        return (int(left, 16) ^ int(right, 16)).bit_count()
    except ValueError:
        return None


def _near_duplicate_rows(
    conn: sqlite3.Connection,
    row: dict[str, Any],
    chosen_pair: tuple[str, str] | None,
) -> tuple[list[dict[str, Any]], bool]:
    """Return near-duplicate metadata conflicts (never used as classification evidence)."""
    dhash = str(row.get("dhash") or "").strip()
    if not dhash:
        return [], False
    sid = int(row.get("sticker_id") or 0)
    try:
        candidates = conn.execute(
            "SELECT sticker_id, artist_name, character_name, dhash FROM stickers "
            "WHERE sticker_id<>? AND dhash<>'' AND is_duplicate=0 ORDER BY sticker_id",
            (sid,),
        ).fetchall()
    except sqlite3.OperationalError:
        return [], False
    conflicts: list[dict[str, Any]] = []
    chosen_key = _pair_key(chosen_pair) if chosen_pair is not None else None
    conflict = False
    seen_pairs: set[tuple[str, str]] = set()
    for other in candidates:
        distance = _dhash_hamming(dhash, other["dhash"])
        if distance is None or distance > _NEAR_DUP_DHASH_THRESHOLD:
            continue
        other_pair = clean_pair(other["artist_name"], other["character_name"])
        if other_pair is None:
            continue
        other_key = _pair_key(other_pair)
        if other_key in seen_pairs:
            continue
        seen_pairs.add(other_key)
        conflicts.append(
            {
                "sticker_id": int(other["sticker_id"]),
                "artist": other_pair[0],
                "character": other_pair[1],
                "hamming_distance": distance,
            }
        )
        if chosen_key is not None and other_key != chosen_key:
            conflict = True
    return conflicts, conflict


@dataclass
class ClassificationOutcome:
    status: str
    artist: str
    character: str
    source: str
    confidence: float
    reason: str = ""
    evidence: list[dict[str, Any]] = field(default_factory=list)
    near_duplicates: list[dict[str, Any]] = field(default_factory=list)
    raw_artist: str = ""
    raw_character: str = ""
    raw_source_site: str = ""
    raw_local_path: str = ""

    def evidence_payload(self) -> dict[str, Any]:
        return {
            "reason": self.reason,
            "raw_artist": self.raw_artist,
            "raw_character": self.raw_character,
            "raw_source_site": self.raw_source_site,
            "raw_local_path": self.raw_local_path,
            "candidates": self.evidence,
            "near_duplicates": self.near_duplicates,
        }


def classify_sticker(
    conn: sqlite3.Connection,
    row: dict[str, Any],
) -> ClassificationOutcome:
    """Classify one sticker conservatively from verifiable local evidence."""
    raw_artist = str(row.get("artist_name") or row.get("db_artist") or "").strip()
    raw_character = str(row.get("character_name") or row.get("db_character") or "").strip()
    raw_source_site = str(row.get("source_site") or "").strip()
    raw_local_path = str(row.get("local_path") or "").strip()
    raw_pair = clean_pair(raw_artist, raw_character)

    evidence: list[dict[str, Any]] = []
    if raw_pair is not None:
        trusted = _trusted_source_evidence(row, raw_pair)
        if trusted is not None:
            evidence.append(trusted)
    evidence.extend(_alias_evidence(conn, raw_artist, raw_character))
    evidence.extend(_template_evidence(conn, str(row.get("local_path") or "")))
    evidence.extend(_confirmed_reference_evidence(conn, row))
    evidence.extend(_normalized_confirmed_evidence(conn, raw_pair))

    # Deduplicate candidates that came from the same source/pair.
    deduped: list[dict[str, Any]] = []
    seen_evidence: set[tuple[str, tuple[str, str]]] = set()
    for ev in evidence:
        pair = clean_pair(ev.get("artist"), ev.get("character"))
        if pair is None:
            continue
        key = (str(ev.get("source") or ""), _pair_key(pair))
        if key in seen_evidence:
            continue
        seen_evidence.add(key)
        deduped.append({**ev, "artist": pair[0], "character": pair[1]})
    evidence = deduped

    distinct_keys = {_pair_key((ev["artist"], ev["character"])) for ev in evidence}
    if len(distinct_keys) > 1:
        near_dups, _ = _near_duplicate_rows(conn, row, None)
        return ClassificationOutcome(
            status="needs_confirmation",
            artist="",
            character="",
            source="conflict",
            confidence=0.0,
            reason="conflicting_metadata_evidence",
            evidence=evidence,
            near_duplicates=near_dups,
            raw_artist=raw_artist,
            raw_character=raw_character,
            raw_source_site=raw_source_site,
            raw_local_path=raw_local_path,
        )

    if not evidence:
        near_dups, _ = _near_duplicate_rows(conn, row, None)
        reason = "near_duplicate_present" if near_dups else "insufficient_metadata_evidence"
        return ClassificationOutcome(
            status="needs_confirmation",
            artist="",
            character="",
            source="insufficient",
            confidence=0.0,
            reason=reason,
            evidence=[],
            near_duplicates=near_dups,
            raw_artist=raw_artist,
            raw_character=raw_character,
            raw_source_site=raw_source_site,
            raw_local_path=raw_local_path,
        )

    confidence_priority = {
        "user_confirmed": 100,
        "confirmed_reference": 90,
        "alias": 85,
        "template": 80,
        "trusted_source": 75,
        "normalized_confirmed": 70,
        "reference": 65,
    }
    best = max(
        evidence,
        key=lambda ev: (
            float(ev.get("confidence") or 0.0),
            confidence_priority.get(str(ev.get("kind") or ""), 0),
            str(ev.get("source") or ""),
        ),
    )
    chosen = (str(best["artist"]), str(best["character"]))

    near_dups, near_conflict = _near_duplicate_rows(conn, row, chosen)
    if near_conflict:
        return ClassificationOutcome(
            status="needs_confirmation",
            artist="",
            character="",
            source="conflict:near_duplicate",
            confidence=0.0,
            reason="near_duplicate_metadata_conflict",
            evidence=evidence,
            near_duplicates=near_dups,
            raw_artist=raw_artist,
            raw_character=raw_character,
            raw_source_site=raw_source_site,
            raw_local_path=raw_local_path,
        )

    sources = list(dict.fromkeys(str(ev["source"]) for ev in evidence))
    return ClassificationOutcome(
        status="confirmed",
        artist=chosen[0],
        character=chosen[1],
        source="+".join(sources),
        confidence=max(float(ev.get("confidence") or 0.0) for ev in evidence),
        reason="",
        evidence=evidence,
        near_duplicates=near_dups,
        raw_artist=raw_artist,
        raw_character=raw_character,
            raw_source_site=raw_source_site,
            raw_local_path=raw_local_path,
    )


def record_confirmed_alias(
    conn: sqlite3.Connection,
    *,
    raw_artist: str,
    raw_character: str,
    canonical_artist: str,
    canonical_character: str,
    source: str,
) -> None:
    """Remember a human-resolved alias for future batches (only explicit, non-placeholder input)."""
    raw_pair = clean_pair(raw_artist, raw_character)
    canonical_pair = clean_pair(canonical_artist, canonical_character)
    if raw_pair is None or canonical_pair is None:
        return
    if _pair_key(raw_pair) == _pair_key(canonical_pair):
        return
    existing = conn.execute(
        "SELECT alias_id FROM workflow_aliases WHERE normalize_hint=? AND alias_artist=? AND alias_character=? "
        "AND canonical_artist=? AND canonical_character=?",
        (
            f"{normalize_text(raw_pair[0])}|{normalize_text(raw_pair[1])}",
            raw_pair[0],
            raw_pair[1],
            canonical_pair[0],
            canonical_pair[1],
        ),
    ).fetchone()
    if existing is not None:
        return
    conn.execute(
        "INSERT OR IGNORE INTO workflow_aliases "
        "(alias_artist, alias_character, canonical_artist, canonical_character, source, enabled, normalize_hint) "
        "VALUES (?, ?, ?, ?, ?, 1, ?)",
        (
            raw_pair[0],
            raw_pair[1],
            canonical_pair[0],
            canonical_pair[1],
            source,
            f"{normalize_text(raw_pair[0])}|{normalize_text(raw_pair[1])}",
        ),
    )
