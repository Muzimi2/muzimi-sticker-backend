"""Telegram sticker pack metadata contract, strict validation, and manifest I/O."""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
from typing import Any

from shared.emoji import (
    DEFAULT_FALLBACK_EMOJI,
    TELEGRAM_MAX_EMOJIS,
    TELEGRAM_MAX_KEYWORDS,
    TELEGRAM_MAX_KEYWORDS_TOTAL_CHARS,
    TELEGRAM_MIN_EMOJIS,
    normalize_emoji_list,
    normalize_keywords,
)

TELEGRAM_MAX_STICKERS_PER_VIDEO_PACK = 50
TELEGRAM_MAX_PACK_NAME_LEN = 64
TELEGRAM_MAX_PACK_TITLE_LEN = 64

MANIFEST_SCHEMA_VERSION = 1

_NON_ASCII_WORD_RE = re.compile(r"[^a-zA-Z0-9]+")
_MULTI_UNDERSCORE_RE = re.compile(r"_+")
_VALID_TG_PACK_NAME_RE = re.compile(r"^[a-zA-Z](?:[a-zA-Z0-9]|_(?!_)){0,63}$")


def sanitize_pack_slug(raw: str, fallback: str = "sticker_pack") -> str:
    """Sanitize a base slug into Telegram-safe ASCII letters, digits, and single underscores."""
    cleaned = _NON_ASCII_WORD_RE.sub("_", raw.strip().lower())
    cleaned = _MULTI_UNDERSCORE_RE.sub("_", cleaned).strip("_")
    if not cleaned:
        cleaned = fallback
    if not cleaned[0].isalpha():
        cleaned = f"p_{cleaned}"
    cleaned = _MULTI_UNDERSCORE_RE.sub("_", cleaned).strip("_")
    return cleaned or fallback


def build_pack_short_name(
    base_slug: str,
    bot_username: str,
    *,
    volume_index: int | None = None,
) -> str:
    """Build a valid Telegram Bot API sticker set short name ending in `_by_<bot_username>`."""
    bot_clean = bot_username.strip().lstrip("@")
    if not bot_clean or not re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_]{2,31}", bot_clean):
        raise ValueError(f"Invalid Telegram bot username: {bot_username!r}")

    suffix = f"_by_{bot_clean}"
    vol_part = f"_v{volume_index}" if volume_index is not None else ""
    max_prefix_len = TELEGRAM_MAX_PACK_NAME_LEN - len(suffix) - len(vol_part)
    if max_prefix_len < 1:
        raise ValueError(f"Bot username {bot_clean!r} leaves no room for pack prefix within 64 chars")

    prefix = sanitize_pack_slug(base_slug)
    if len(prefix) > max_prefix_len:
        prefix = prefix[:max_prefix_len].rstrip("_")
    if not prefix or not prefix[0].isalpha():
        prefix = "p"

    full_name = f"{prefix}{vol_part}{suffix}"
    if len(full_name) > TELEGRAM_MAX_PACK_NAME_LEN or not _VALID_TG_PACK_NAME_RE.fullmatch(full_name):
        raise ValueError(f"Generated invalid Telegram pack short name: {full_name!r}")
    return full_name


def build_pack_title(
    base_title: str,
    *,
    volume_index: int | None = None,
    total_volumes: int = 1,
) -> str:
    """Build a <=64 char Telegram sticker set title, inserting ` Vol.N` (before trailing `@handle` if present)."""
    title = re.sub(r"\s+", " ", base_title.strip()) or "Sticker Pack"
    if not (total_volumes > 1 and volume_index is not None):
        return title[:TELEGRAM_MAX_PACK_TITLE_LEN].rstrip()

    vol_suffix = f" Vol.{volume_index}"
    handle_match = re.search(r"(\s+@[a-zA-Z0-9_]{3,})$", title)
    if handle_match:
        trailing = handle_match.group(1)
        body = title[: handle_match.start()].rstrip()
        max_body = TELEGRAM_MAX_PACK_TITLE_LEN - len(vol_suffix) - len(trailing)
        if len(body) > max_body:
            body = body[:max_body].rstrip()
        return f"{body}{vol_suffix}{trailing}"

    max_base = TELEGRAM_MAX_PACK_TITLE_LEN - len(vol_suffix)
    if len(title) > max_base:
        title = title[:max_base].rstrip()
    return f"{title}{vol_suffix}"


def active_manifest_items(manifest: dict[str, Any]) -> list[dict[str, Any]]:
    """Return non-excluded items ordered by their `order` field."""
    items = [it for it in manifest.get("items", []) if not it.get("excluded", False)]
    return sorted(items, key=lambda x: (int(x.get("order", 0)), str(x.get("item_key", ""))))


def split_into_volumes(
    items: list[dict[str, Any]],
    *,
    max_per_pack: int = TELEGRAM_MAX_STICKERS_PER_VIDEO_PACK,
) -> list[list[dict[str, Any]]]:
    """Chunk active items into Telegram-compliant video sticker pack volumes (<=50 each)."""
    if max_per_pack < 1 or max_per_pack > TELEGRAM_MAX_STICKERS_PER_VIDEO_PACK:
        raise ValueError(f"max_per_pack must be in [1, {TELEGRAM_MAX_STICKERS_PER_VIDEO_PACK}]")
    active = [it for it in items if not it.get("excluded", False)]
    active.sort(key=lambda x: (int(x.get("order", 0)), str(x.get("item_key", ""))))
    if not active:
        return []
    return [active[i : i + max_per_pack] for i in range(0, len(active), max_per_pack)]


def plan_pack_volumes(
    manifest: dict[str, Any],
    *,
    bot_username: str | None = None,
    max_per_pack: int = TELEGRAM_MAX_STICKERS_PER_VIDEO_PACK,
) -> list[dict[str, Any]]:
    """Compute volume split plan with Telegram titles and short names."""
    pack_cfg = manifest.get("pack") or {}
    base_title = str(pack_cfg.get("title") or "Sticker Pack")
    base_slug = str(pack_cfg.get("base_slug") or "sticker_pack")
    effective_bot = (bot_username or str(pack_cfg.get("bot_username") or "")).strip().lstrip("@")

    chunks = split_into_volumes(manifest.get("items") or [], max_per_pack=max_per_pack)
    total = len(chunks)
    volumes: list[dict[str, Any]] = []
    for idx, chunk in enumerate(chunks, start=1):
        vol_num = idx if total > 1 else None
        title = build_pack_title(base_title, volume_index=vol_num, total_volumes=total)
        short_name = build_pack_short_name(base_slug, effective_bot, volume_index=vol_num) if effective_bot else ""
        pack_url = f"https://t.me/addstickers/{short_name}" if short_name else ""
        volumes.append(
            {
                "volume_index": idx,
                "total_volumes": total,
                "title": title,
                "short_name": short_name,
                "pack_url": pack_url,
                "items": chunk,
            }
        )
    return volumes


def validate_manifest(
    manifest: dict[str, Any],
    *,
    bot_username: str | None = None,
    check_files: bool = True,
) -> tuple[bool, list[str]]:
    """Validate a pack manifest against Telegram metadata and file existence rules."""
    errors: list[str] = []
    pack_cfg = manifest.get("pack")
    if not isinstance(pack_cfg, dict):
        return False, ["manifest missing 'pack' object"]

    title = str(pack_cfg.get("title") or "").strip()
    if not title:
        errors.append("pack.title must not be empty")
    elif len(title) > TELEGRAM_MAX_PACK_TITLE_LEN:
        errors.append(f"pack.title length {len(title)} > {TELEGRAM_MAX_PACK_TITLE_LEN}")

    base_slug = str(pack_cfg.get("base_slug") or "").strip()
    if not base_slug:
        errors.append("pack.base_slug must not be empty")

    active = active_manifest_items(manifest)
    if not active:
        errors.append("manifest has 0 active (non-excluded) stickers")

    effective_bot = (bot_username or str(pack_cfg.get("bot_username") or "")).strip().lstrip("@")
    if effective_bot:
        try:
            plan_pack_volumes(manifest, bot_username=effective_bot)
        except ValueError as exc:
            errors.append(str(exc))

    seen_keys: set[str] = set()
    for it in active:
        key = str(it.get("item_key") or "")
        if not key:
            errors.append("item missing item_key")
            continue
        if key in seen_keys:
            errors.append(f"duplicate item_key: {key}")
        seen_keys.add(key)

        webm_path = Path(str(it.get("webm_path") or ""))
        if not str(webm_path):
            errors.append(f"{key}: missing webm_path")
        elif check_files and not webm_path.is_file():
            errors.append(f"{key}: webm file not found ({webm_path})")

        raw_emojis = it.get("emoji_list")
        valid_emojis = normalize_emoji_list(raw_emojis)
        if not valid_emojis:
            errors.append(f"{key}: emoji_list must contain at least 1 valid Unicode emoji")
        elif isinstance(raw_emojis, list) and len(raw_emojis) > TELEGRAM_MAX_EMOJIS:
            errors.append(f"{key}: emoji_list exceeds {TELEGRAM_MAX_EMOJIS} emojis")

        raw_kw = it.get("keywords") or []
        if not isinstance(raw_kw, list):
            errors.append(f"{key}: keywords must be a list of strings")
        else:
            if len(raw_kw) > TELEGRAM_MAX_KEYWORDS:
                errors.append(f"{key}: keywords count {len(raw_kw)} > {TELEGRAM_MAX_KEYWORDS}")
            total_kw_chars = sum(len(str(k)) for k in raw_kw)
            if total_kw_chars > TELEGRAM_MAX_KEYWORDS_TOTAL_CHARS:
                errors.append(
                    f"{key}: keywords total length {total_kw_chars} > {TELEGRAM_MAX_KEYWORDS_TOTAL_CHARS} chars"
                )

    return (len(errors) == 0), errors


def load_manifest(path: Path) -> dict[str, Any]:
    """Read manifest.json from disk."""
    return json.loads(path.read_text(encoding="utf-8"))


def save_manifest(manifest: dict[str, Any], path: Path) -> Path:
    """Atomically write manifest.json with readable UTF-8 formatting."""
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_suffix(path.suffix + ".tmp")
    tmp_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp_path, path)
    return path
