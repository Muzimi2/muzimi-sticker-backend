"""Telegram channel post copy generator and `post_draft.md` serialization."""

from __future__ import annotations

import html
import re
from typing import Any

from pack.naming import get_character_display_name, get_character_short_keyword

TELEGRAM_PHOTO_CAPTION_MAX_LEN = 1024
TELEGRAM_TEXT_MESSAGE_MAX_LEN = 4096

_HTML_BLOCK_RE = re.compile(
    r"<!--\s*TELEGRAM_HTML_START\s*-->(.*?)<!--\s*TELEGRAM_HTML_END\s*-->",
    re.DOTALL,
)


def _sanitize_hashtag(tag: str) -> str:
    cleaned = re.sub(r"[^\w\u4e00-\u9fff]+", "", tag.strip())
    return f"#{cleaned}" if cleaned else ""


def build_channel_hashtags(
    *,
    character_name: str,
    artist_name: str = "",
    work: str = "东方Project",
    extra_tags: list[str] | None = None,
) -> list[str]:
    """Generate clean, deduplicated search hashtags for Telegram channel posts."""
    raw_tags = [
        work,
        get_character_display_name(character_name),
        get_character_short_keyword(character_name),
        artist_name,
        "动态表情包",
        *(extra_tags or []),
    ]
    seen: set[str] = set()
    result: list[str] = []
    for raw in raw_tags:
        ht = _sanitize_hashtag(raw)
        if not ht:
            continue
        key = ht.casefold()
        if key not in seen:
            seen.add(key)
            result.append(ht)
    return result


def _format_version_breakdown(pack_entries: list[dict[str, Any]]) -> str:
    """Build explicit human-readable version/theme contents breakdown, e.g. `A版（20张）+ B版（20张）+ 圣诞主题（4张）`."""
    parts: list[str] = []
    for p in pack_entries:
        breakdown = p.get("version_breakdown") or []
        if breakdown:
            for ver_name, cnt in breakdown:
                v_clean = str(ver_name or "").strip() or "默认版"
                parts.append(f"{v_clean}（{int(cnt)}张）")
            continue
        versions = [str(v).strip() for v in (p.get("versions") or []) if str(v).strip()]
        if versions:
            if len(versions) == 1:
                parts.append(f"{versions[0]}（{int(p.get('sticker_count') or 0)}张）")
            else:
                parts.extend(versions)
            continue
        ver_label = str(p.get("version") or "").strip()
        if ver_label:
            parts.append(f"{ver_label}（{int(p.get('sticker_count') or 0)}张）")
    return " + ".join(parts) if parts else "标准合集"


def build_channel_post_copy(
    *,
    character_name: str,
    artist_name: str,
    pack_entries: list[dict[str, Any]],
    channel_handle: str = "@muzimi2",
    work: str = "东方Project",
) -> dict[str, Any]:
    """Build structured Telegram HTML caption & readable metadata with explicit included versions/themes."""
    char_disp = get_character_display_name(character_name)
    total_stickers = sum(int(p.get("sticker_count") or 0) for p in pack_entries)
    hashtags = build_channel_hashtags(character_name=character_name, artist_name=artist_name, work=work)

    pack_lines_html: list[str] = []
    pack_lines_md: list[str] = []
    versions_summary: list[str] = []
    variants_present: list[str] = []

    for idx, p in enumerate(pack_entries, start=1):
        title = str(p.get("title") or f"{char_disp} 贴纸包 {idx}")
        url = str(p.get("pack_url") or "").strip()
        cnt = int(p.get("sticker_count") or 0)
        ver_label = str(p.get("version") or "").strip()
        var_label = str(p.get("variant") or "").strip()
        if var_label and var_label not in variants_present:
            variants_present.append(var_label)
        desc = " · ".join(x for x in (var_label, ver_label) if x) or f"Vol.{idx}"
        versions_summary.append(desc)

        safe_title = html.escape(title)
        if url:
            if len(pack_entries) == 1:
                pack_lines_html.append(f'👉 <a href="{html.escape(url, quote=True)}">点击添加贴纸包：{safe_title}</a>')
            else:
                pack_lines_html.append(f'• <a href="{html.escape(url, quote=True)}">{safe_title}</a>（{cnt}张）')
            pack_lines_md.append(f"- [{title}]({url})（{cnt} 张）")
        else:
            pack_lines_html.append(f"• {safe_title}（{cnt}张 · 待同步链接）")
            pack_lines_md.append(f"- {title}（{cnt} 张 · `{{LINK_PLACEHOLDER_{idx}}}`）")

    version_detail_str = _format_version_breakdown(pack_entries)
    char_heading = f"{char_disp}·{'/'.join(variants_present)}" if variants_present else char_disp
    header_title = f"【{char_heading}】动态表情包" if len(pack_entries) == 1 else f"【{char_heading}】动态表情包合集"

    info_lines = [f"包含版本：{version_detail_str}"]
    meta_parts = [f"共 {total_stickers} 张动态贴纸"] if len(pack_entries) == 1 else [f"共 {len(pack_entries)} 套 / {total_stickers} 张动态贴纸"]
    if artist_name:
        meta_parts.append(f"Author: {artist_name}")
    info_lines.append(" ｜ ".join(meta_parts))

    html_lines = [
        f"<b>{html.escape(header_title)}</b>",
        *(html.escape(line) for line in info_lines),
        "",
        *pack_lines_html,
        "",
        f"{' '.join(hashtags)}  {html.escape(channel_handle)}",
    ]
    telegram_html = "\n".join(html_lines).strip()

    return {
        "header_title": header_title,
        "character_name": character_name,
        "artist_name": artist_name,
        "versions_summary": versions_summary,
        "version_detail": version_detail_str,
        "pack_count": len(pack_entries),
        "total_stickers": total_stickers,
        "hashtags": hashtags,
        "pack_lines_md": pack_lines_md,
        "telegram_html": telegram_html,
    }


def render_post_draft_markdown(
    copy_data: dict[str, Any],
    *,
    preview_grid_relpaths: list[str] | None = None,
    channel_id: str = "@muzimi2",
) -> str:
    """Render `post_draft.md` containing human-readable summary and embedded Telegram HTML block."""
    grids = preview_grid_relpaths or []
    grid_md = "\n".join(f"- `{g}`" for g in grids) if grids else "- （无预览图）"
    versions_str = " / ".join(copy_data.get("versions_summary") or []) or "默认"

    lines = [
        f"# {copy_data['header_title']}",
        "",
        f"- **目标频道**：`{channel_id}`",
        f"- **角色**：{copy_data['character_name']}",
        f"- **画师**：{copy_data['artist_name'] or '未知'}",
        f"- **包含版本/形态**：{versions_str}",
        f"- **贴纸数量**：{copy_data['pack_count']} 套，共 {copy_data['total_stickers']} 张",
        f"- **检索标签**：{' '.join(copy_data['hashtags'])}",
        "",
        "## 贴纸包列表",
        *copy_data["pack_lines_md"],
        "",
        "## 预览图",
        grid_md,
        "",
        "## Telegram 发布正文（HTML）",
        "",
        "<!-- TELEGRAM_HTML_START -->",
        copy_data["telegram_html"],
        "<!-- TELEGRAM_HTML_END -->",
        "",
    ]
    return "\n".join(lines)


def extract_telegram_html_from_draft(markdown_text: str) -> str:
    """Extract the editable Telegram HTML block from `post_draft.md`."""
    match = _HTML_BLOCK_RE.search(markdown_text)
    if match:
        return match.group(1).strip()
    return markdown_text.strip()


def update_telegram_html_in_draft(markdown_text: str, new_html: str) -> str:
    """Replace the Telegram HTML block inside `post_draft.md` while keeping metadata intact."""
    clean_html = new_html.strip()
    if _HTML_BLOCK_RE.search(markdown_text):
        return _HTML_BLOCK_RE.sub(
            f"<!-- TELEGRAM_HTML_START -->\n{clean_html}\n<!-- TELEGRAM_HTML_END -->",
            markdown_text,
            count=1,
        )
    return (
        markdown_text.rstrip()
        + "\n\n<!-- TELEGRAM_HTML_START -->\n"
        + clean_html
        + "\n<!-- TELEGRAM_HTML_END -->\n"
    )
