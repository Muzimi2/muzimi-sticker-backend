"""Read-only server-locked template preview service for draft copy (Phase 6b extension B)."""

from __future__ import annotations

from collections import Counter
from html import escape, unescape
from html.parser import HTMLParser
from pathlib import Path
import re
from typing import Any

from fastapi import HTTPException, status

from draft.post_copy import build_channel_hashtags, extract_telegram_html_from_draft
from pack.schema import load_manifest
from server import copy_reviser
from server.config import BackendSettings
from server.db import connect_backend_db, get_channel_post_row
from server.schemas import (
    DraftTemplateLockedFields,
    DraftTemplatePreviewRequest,
    DraftTemplatePreviewResponse,
)

_MAX_FREE_TEXT_LEN = 160


class _PlainTextExtractor(HTMLParser):
    """Strip all markup (including script/style content) down to plain text."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.parts: list[str] = []
        self._skip_depth = 0

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag.lower() in ("script", "style"):
            self._skip_depth += 1

    def handle_endtag(self, tag: str) -> None:
        if tag.lower() in ("script", "style") and self._skip_depth:
            self._skip_depth -= 1

    def handle_data(self, data: str) -> None:
        if not self._skip_depth:
            self.parts.append(data)


def _to_plain_text(raw_html: str) -> str:
    parser = _PlainTextExtractor()
    parser.feed(raw_html or "")
    parser.close()
    text = unescape("".join(parser.parts))
    return re.sub(r"\s+", " ", text).strip()


def _read_original_html(post: dict[str, Any]) -> str:
    md_path_str = str(post.get("post_draft_path") or "").strip()
    if not md_path_str:
        return ""
    md_path = Path(md_path_str)
    if not md_path.is_file():
        return ""
    return extract_telegram_html_from_draft(md_path.read_text(encoding="utf-8"))


def _collect_version_counts(manifest_paths: list[str]) -> tuple[dict[str, int], list[str]]:
    counts: Counter[str] = Counter()
    manifest_errors: list[str] = []
    for raw in manifest_paths:
        mp = Path(str(raw))
        if not mp.is_file():
            manifest_errors.append(f"manifest:{mp}")
            continue
        try:
            manifest = load_manifest(mp)
        except Exception:
            manifest_errors.append(f"manifest:{mp}")
            continue
        if not isinstance(manifest, dict):
            manifest_errors.append(f"manifest:{mp}")
            continue
        pack = manifest.get("pack") or {}
        items = manifest.get("items")
        if not isinstance(pack, dict) or not isinstance(items, list):
            manifest_errors.append(f"manifest:{mp}")
            continue
        pack_ver = str(pack.get("version") or "").strip()
        for item in items:
            if not isinstance(item, dict):
                manifest_errors.append(f"manifest:{mp}")
                break
            if item.get("excluded"):
                continue
            ver = str(item.get("version") or pack_ver or "默认版").strip() or "默认版"
            counts[ver] += 1
    return dict(counts), manifest_errors


def _collect_packs(conn: Any, post: dict[str, Any]) -> list[dict[str, Any]]:
    pack_names = [str(p) for p in (post.get("pack_names") or []) if str(p).strip()]
    pack_urls = [str(u) for u in (post.get("pack_urls") or [])]
    by_name: dict[str, dict[str, Any]] = {}
    if pack_names:
        placeholders = ",".join("?" for _ in pack_names)
        rows = conn.execute(
            f"SELECT * FROM tg_packs WHERE pack_name IN ({placeholders})", pack_names
        ).fetchall()
        by_name = {str(r["pack_name"]): dict(r) for r in rows}

    packs: list[dict[str, Any]] = []
    for idx, name in enumerate(pack_names):
        dbp = by_name.get(name)
        url = str((dbp or {}).get("pack_url") or "").strip()
        if not url and idx < len(pack_urls):
            url = pack_urls[idx].strip()
        title = str((dbp or {}).get("pack_title") or name).strip()
        cnt = int((dbp or {}).get("sticker_count") or 0)
        packs.append({"name": name, "title": title, "url": url, "sticker_count": cnt})
    if not packs and pack_urls:
        for idx, raw_url in enumerate(pack_urls):
            url = raw_url.strip()
            if url:
                packs.append({"name": f"pack_{idx + 1}", "title": f"贴纸包 {idx + 1}", "url": url, "sticker_count": 0})
    return packs


def _build_locked_fields(
    conn: Any, post: dict[str, Any]
) -> tuple[DraftTemplateLockedFields, list[dict[str, Any]], list[str]]:
    missing: list[str] = []
    character_name = str(post.get("character_name") or "").strip()
    artist_name = str(post.get("artist_name") or "").strip()
    if not character_name:
        missing.append("character_name")
    if not artist_name:
        missing.append("artist_name")

    version_counts, manifest_errors = _collect_version_counts(post.get("manifest_paths") or [])
    missing.extend(manifest_errors)
    if not version_counts:
        missing.append("version_counts")
    total_stickers = sum(version_counts.values())
    post_count = int(post.get("sticker_count") or 0)
    warnings: list[str] = []
    if post_count and total_stickers and post_count != total_stickers and total_stickers:
        warnings.append(
            f"Draft sticker_count ({post_count}) differs from manifest total ({total_stickers}); using manifest total."
        )

    packs = _collect_packs(conn, post)
    pack_links = [p["url"] for p in packs if p["url"]]
    if not packs or any(not p["url"] or not p["url"].lower().startswith(("http://", "https://")) for p in packs):
        missing.append("pack_links")

    hashtags = (
        build_channel_hashtags(character_name=character_name, artist_name=artist_name)
        if character_name and artist_name
        else []
    )
    if not hashtags:
        missing.append("hashtags")

    if missing:
        raise HTTPException(
            status_code=status.HTTP_422_UNPROCESSABLE_CONTENT,
            detail="Missing required draft metadata: " + ", ".join(missing),
        )

    locked = DraftTemplateLockedFields(
        character_name=character_name,
        artist_name=artist_name,
        total_stickers=total_stickers,
        version_counts=version_counts,
        pack_links=pack_links,
        hashtags=hashtags,
    )
    return locked, packs, warnings


def _format_versions(version_counts: dict[str, int]) -> str:
    return " + ".join(f"{ver}（{cnt}张）" for ver, cnt in version_counts.items())


def _render_template(
    template: str,
    locked: DraftTemplateLockedFields,
    packs: list[dict[str, Any]],
    *,
    channel_handle: str,
    free_paragraph: str = "",
) -> str:
    char = escape(locked.character_name)
    artist = escape(locked.artist_name)
    versions = escape(_format_versions(locked.version_counts))
    tags = " ".join(escape(t) for t in locked.hashtags)
    total = locked.total_stickers

    def link_lines(with_count: bool) -> list[str]:
        out: list[str] = []
        for p in packs:
            href = escape(p["url"], quote=True)
            title = escape(p["title"])
            cnt = int(p.get("sticker_count") or 0)
            if with_count and cnt > 0:
                out.append(f'• <a href="{href}">{title}</a>（{cnt}张）')
            else:
                out.append(f'• <a href="{href}">{title}</a>')
        return out

    free_line = f"<i>{escape(free_paragraph)}</i>" if free_paragraph else ""
    if len(packs) == 1:
        single_href = escape(packs[0]["url"], quote=True)
        single_title = escape(packs[0]["title"])
        minimal_links = [f'<a href="{single_href}">点击添加贴纸包：{single_title}</a>']
        standard_links = [
            f'👉 <a href="{single_href}">点击添加贴纸包：{single_title}</a>（{total}张）'
        ]
    else:
        minimal_links = link_lines(False)
        standard_links = link_lines(True)
    lines: list[str] = []

    if template == "minimal":
        lines = [
            f"<b>{char} · 动态表情包</b>",
            f"{versions} ｜ 共 {total} 张 ｜ Author: {artist}",
            *([free_line] if free_line else []),
            *minimal_links,
            tags,
        ]
    elif template == "collection":
        lines = [
            f"<b>{char} · 动态表情包合集</b>",
            f"包含版本：{versions}",
            f"共 {len(packs)} 套 / {total} 张动态贴纸 ｜ Author: {artist}",
            *([free_line] if free_line else []),
            *link_lines(True),
            f"{tags}  {escape(channel_handle)}",
        ]
    else:
        lines = [
            f"<b>{char} · 动态表情包</b>",
            f"包含版本：{versions}",
            f"共 {total} 张动态贴纸 ｜ Author: {artist}",
            *([free_line] if free_line else []),
            *standard_links,
            f"{tags}  {escape(channel_handle)}",
        ]
    return "\n".join(lines).strip()


def _missing_in_html(proposed_html: str, locked: DraftTemplateLockedFields) -> list[str]:
    plain = _to_plain_text(proposed_html)
    missing: list[str] = []
    if locked.character_name not in plain:
        missing.append("character_name")
    if locked.artist_name not in plain:
        missing.append("artist_name")
    if str(locked.total_stickers) not in plain:
        missing.append("total_stickers")
    for ver, cnt in locked.version_counts.items():
        if f"{ver}（{cnt}张）" not in plain:
            missing.append(f"version_counts:{ver}")
    for hashtag in locked.hashtags:
        if hashtag not in plain:
            missing.append(f"hashtag:{hashtag}")
    for url in locked.pack_links:
        if f'href="{escape(url, quote=True)}"' not in proposed_html:
            missing.append(f"pack_link:{url}")
    return missing


def _forbidden_polish_terms(
    locked: DraftTemplateLockedFields, *, channel_handle: str
) -> list[str]:
    terms = ["包含版本", "Author", "点击添加贴纸包"]
    terms.extend(f"{ver}（{cnt}张）" for ver, cnt in locked.version_counts.items())
    terms.extend(locked.pack_links)
    terms.extend(locked.hashtags)
    if channel_handle.strip():
        terms.append(channel_handle.strip())
    return terms


def preview_draft_template(
    settings: BackendSettings,
    draft_key: str,
    req: DraftTemplatePreviewRequest,
) -> DraftTemplatePreviewResponse:
    """Render a read-only, metadata-locked template preview (never persists or publishes)."""
    if req.mode == "polish" and not req.feedback.strip():
        raise HTTPException(
            status_code=status.HTTP_422_UNPROCESSABLE_CONTENT,
            detail="feedback is required when mode='polish'.",
        )

    conn = connect_backend_db(settings.catalog_db)
    try:
        post = get_channel_post_row(conn, draft_key)
        if post is None:
            raise HTTPException(
                status_code=status.HTTP_404_NOT_FOUND,
                detail=f"Draft '{draft_key}' not found.",
            )
        locked, packs, warnings = _build_locked_fields(conn, post)
    finally:
        conn.close()

    original_html = _read_original_html(post)
    channel_handle = str(post.get("channel_id") or settings.tg_channel_id or "@muzimi2")

    if req.mode == "strict":
        model_used = "none"
        proposed_html = _render_template(
            req.template, locked, packs, channel_handle=channel_handle
        )
    else:
        try:
            result = copy_reviser.polish_free_paragraph_with_llm(
                req.feedback,
                draft_meta=post,
                settings=settings,
                provider_override=req.provider,
                model_override=req.model,
                max_len=_MAX_FREE_TEXT_LEN,
                forbidden_terms=_forbidden_polish_terms(locked, channel_handle=channel_handle),
            )
        except copy_reviser.CopyPolishViolation as exc:
            raise HTTPException(
                status_code=status.HTTP_422_UNPROCESSABLE_CONTENT,
                detail=f"Template polish output rejected: {exc}",
            ) from exc
        except Exception as exc:
            raise HTTPException(
                status_code=status.HTTP_502_BAD_GATEWAY,
                detail="Template polish model call failed.",
            ) from exc
        free_text = result.proposed_text
        if not free_text:
            raise HTTPException(
                status_code=status.HTTP_422_UNPROCESSABLE_CONTENT,
                detail="Template polish model returned empty free text.",
            )
        warnings.extend(result.warnings)
        model_used = result.model_used
        proposed_html = _render_template(
            req.template,
            locked,
            packs,
            channel_handle=channel_handle,
            free_paragraph=free_text,
        )

    missing = _missing_in_html(proposed_html, locked)
    if missing:
        raise HTTPException(
            status_code=status.HTTP_422_UNPROCESSABLE_CONTENT,
            detail="Proposed copy is missing locked fields: " + ", ".join(missing),
        )

    validation = copy_reviser.validate_telegram_html(proposed_html)
    if not validation.is_valid:
        raise HTTPException(
            status_code=status.HTTP_422_UNPROCESSABLE_CONTENT,
            detail="Proposed copy produced invalid Telegram HTML: " + "; ".join(validation.errors),
        )
    warnings.extend(validation.warnings)

    rev_id = post.get("current_revision_id")
    return DraftTemplatePreviewResponse(
        draft_key=draft_key,
        template=req.template,
        mode=req.mode,
        original_html=original_html,
        proposed_html=proposed_html,
        current_revision_id=int(rev_id) if rev_id is not None else None,
        locked_fields=locked,
        diff_summary=copy_reviser.compute_line_diff_summary(original_html, proposed_html),
        model_used=model_used,
        warnings=warnings,
        applied=False,
    )
