"""Shared Telegram Unicode Emoji and search keyword normalization helpers."""

from __future__ import annotations

import re

import emoji

TELEGRAM_MIN_EMOJIS = 1
TELEGRAM_MAX_EMOJIS = 20
TELEGRAM_MAX_KEYWORDS = 20
TELEGRAM_MAX_KEYWORDS_TOTAL_CHARS = 64
DEFAULT_FALLBACK_EMOJI = "✨"

_KEYWORD_SPLIT_RE = re.compile(r"[,，;；\n\r]+")


def normalize_emoji_list(
    raw: str | list[str] | tuple[str, ...] | None,
    *,
    max_count: int = TELEGRAM_MAX_EMOJIS,
    fallback: str | None = None,
) -> list[str]:
    """Extract and deduplicate valid Unicode emojis acceptable by Telegram Bot API."""
    chunks: list[str] = []
    if isinstance(raw, str):
        chunks = [raw]
    elif isinstance(raw, (list, tuple)):
        chunks = [str(x) for x in raw if x is not None]

    seen: set[str] = set()
    result: list[str] = []
    for chunk in chunks:
        for match in emoji.emoji_list(chunk):
            em = str(match["emoji"])
            if em and em not in seen:
                seen.add(em)
                result.append(em)
                if len(result) >= max_count:
                    return result

    if not result and fallback:
        fb = normalize_emoji_list(fallback, max_count=1, fallback=None)
        if fb:
            return fb
    return result


def normalize_keywords(
    raw: str | list[str] | tuple[str, ...] | None,
    *,
    max_terms: int = TELEGRAM_MAX_KEYWORDS,
    max_total_chars: int = TELEGRAM_MAX_KEYWORDS_TOTAL_CHARS,
) -> list[str]:
    """Normalize Telegram sticker search keywords (<=20 terms, <=64 total chars)."""
    candidates: list[str] = []
    if isinstance(raw, str):
        candidates = _KEYWORD_SPLIT_RE.split(raw)
    elif isinstance(raw, (list, tuple)):
        for item in raw:
            if item is not None:
                candidates.extend(_KEYWORD_SPLIT_RE.split(str(item)))

    seen_lower: set[str] = set()
    result: list[str] = []
    total_chars = 0
    for term in candidates:
        cleaned = re.sub(r"\s+", " ", term).strip()
        if not cleaned:
            continue
        key = cleaned.casefold()
        if key in seen_lower:
            continue
        if len(result) >= max_terms:
            break
        if total_chars + len(cleaned) > max_total_chars:
            continue
        seen_lower.add(key)
        result.append(cleaned)
        total_chars += len(cleaned)
    return result
