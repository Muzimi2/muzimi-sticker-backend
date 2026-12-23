"""Telegram HTML validator/sanitizer and AI-assisted copy revision service.

Supports Google Gemini and OpenAI-compatible HTTP APIs via `httpx` (reusing
`LLM_COPY_*` or `VLM_*` settings without ever logging secrets), plus a clean
deterministic offline fallback (`heuristic`) when no API key is configured.
"""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass, field
import difflib
import html
from html.parser import HTMLParser
import re
from typing import Any

import httpx

from draft.post_copy import TELEGRAM_PHOTO_CAPTION_MAX_LEN, TELEGRAM_TEXT_MESSAGE_MAX_LEN
from server.config import BackendSettings
from shared.env import redact_secret

ALLOWED_TELEGRAM_HTML_TAGS: frozenset[str] = frozenset(
    {
        "b",
        "strong",
        "i",
        "em",
        "u",
        "ins",
        "s",
        "strike",
        "del",
        "code",
        "pre",
        "a",
        "tg-spoiler",
        "blockquote",
    }
)

_SAFE_HREF_PREFIXES = ("http://", "https://", "tg://", "mailto:")
_FENCE_RE = re.compile(r"```(?:html|xml|markdown|md)?\s*(.*?)\s*```", re.DOTALL | re.IGNORECASE)
_BR_RE = re.compile(r"<br\s*/?>", re.IGNORECASE)
_HASHTAG_RE = re.compile(r"#[\w\u4e00-\u9fff]+")

COPY_REVISE_SYSTEM_PROMPT = """你是一位负责 Telegram 贴纸分享频道（@muzimi2）发布文案的编辑助手。
请根据用户审稿反馈修改给定的 Telegram HTML 文案，并严格遵守以下规则：
1. 只能使用 Telegram Bot API 支持的 HTML 标签：<b>, <strong>, <i>, <em>, <u>, <ins>, <s>, <strike>, <del>, <code>, <pre>, <a href="...">, <tg-spoiler>, <blockquote>。
2. 禁止使用 <br>, <p>, <div>, <h1>, <ul>, <li>, <img> 等不支持的标签，换行请直接使用纯文本换行符。
3. 必须保留所有原有的贴纸包链接 <a href="https://t.me/addstickers/...">（除非用户明确要求移除），并保持标签严格成对闭合。
4. 若文案将作为媒体预览（MP4/PNG）配文，请尽量控制在 1024 字符以内。
5. 只输出修改后的最终 Telegram HTML 正文，不要包含 markdown 代码块或额外说明。"""

PARAGRAPH_POLISH_SYSTEM_PROMPT = """你是一位负责 Telegram 贴纸分享频道（@muzimi2）发布文案的编辑助手。
请根据审稿意见写一段简短的中文纯文本说明，并严格遵守以下规则：
1. 只输出一段纯文本，不要换行，不要输出 HTML、Markdown 或代码块。
2. 禁止出现任何链接或 URL、@ 用户名、# 标签、数字或贴纸数量。
3. 禁止复述或拼装整篇帖子（标题、版本列表、贴纸包列表、Author、频道署名等由服务端模板负责）。
4. 简短自然，控制在 160 个字符以内，只输出这段正文，不要附加解释。"""


class CopyPolishViolation(ValueError):
    """Raised when single-paragraph polish output violates content constraints."""


@dataclass(frozen=True)
class ParagraphPolishResult:
    """Output of standalone single-paragraph polish (plain text, never whole-post HTML)."""

    proposed_text: str
    warnings: list[str]
    model_used: str


@dataclass(frozen=True)
class TelegramHtmlValidation:
    """Validation result for a Telegram Bot API HTML caption/post."""

    is_valid: bool
    errors: list[str] = field(default_factory=list)
    warnings: list[str] = field(default_factory=list)
    char_count: int = 0


@dataclass(frozen=True)
class CopyRevisionResult:
    """Output of a copy revision attempt (LLM or deterministic offline fallback)."""

    proposed_html: str
    diff_summary: str
    warnings: list[str]
    model_used: str
    is_valid: bool
    errors: list[str] = field(default_factory=list)


class _TelegramHtmlValidatorParser(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=False)
        self.stack: list[str] = []
        self.errors: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        t = tag.lower()
        if t not in ALLOWED_TELEGRAM_HTML_TAGS:
            self.errors.append(f"Disallowed Telegram HTML tag: <{t}>")
            return
        attr_map = {k.lower(): (v or "") for k, v in attrs}
        for k in attr_map:
            if k.startswith("on"):
                self.errors.append(f"Disallowed event attribute '{k}' on <{t}>")
        if t == "a":
            href = attr_map.get("href", "").strip()
            if not href:
                self.errors.append("<a> tag is missing a non-empty href attribute")
            elif not href.lower().startswith(_SAFE_HREF_PREFIXES):
                self.errors.append(f"Unsafe href scheme in <a> tag: {href[:40]!r}")
        self.stack.append(t)

    def handle_startendtag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        t = tag.lower()
        self.errors.append(f"Self-closing tag <{t}/> is not supported in Telegram HTML")

    def handle_endtag(self, tag: str) -> None:
        t = tag.lower()
        if t not in ALLOWED_TELEGRAM_HTML_TAGS:
            self.errors.append(f"Disallowed closing Telegram HTML tag: </{t}>")
            return
        if not self.stack:
            self.errors.append(f"Unexpected closing tag </{t}> with no matching opening tag")
            return
        top = self.stack.pop()
        if top != t:
            self.errors.append(f"Mismatched closing tag </{t}>; expected </{top}>")


class _TelegramHtmlSanitizerParser(HTMLParser):
    """Strip unsupported HTML tags while keeping allowed tags and text intact."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=False)
        self.parts: list[str] = []
        self.open_stack: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        t = tag.lower()
        if t not in ALLOWED_TELEGRAM_HTML_TAGS:
            return
        if t == "a":
            href = ""
            for k, v in attrs:
                if k.lower() == "href" and v:
                    href = v.strip()
                    break
            if not href or not href.lower().startswith(_SAFE_HREF_PREFIXES):
                return
            self.parts.append(f'<a href="{html.escape(href, quote=True)}">')
            self.open_stack.append("a")
            return
        if t == "code":
            cls = ""
            for k, v in attrs:
                if k.lower() == "class" and v and v.startswith("language-"):
                    cls = v
                    break
            if cls:
                self.parts.append(f'<code class="{html.escape(cls, quote=True)}">')
            else:
                self.parts.append("<code>")
            self.open_stack.append("code")
            return
        self.parts.append(f"<{t}>")
        self.open_stack.append(t)

    def handle_endtag(self, tag: str) -> None:
        t = tag.lower()
        if t not in ALLOWED_TELEGRAM_HTML_TAGS:
            return
        if self.open_stack and self.open_stack[-1] == t:
            self.open_stack.pop()
            self.parts.append(f"</{t}>")

    def handle_data(self, data: str) -> None:
        self.parts.append(data)

    def handle_entityref(self, name: str) -> None:
        self.parts.append(f"&{name};")

    def handle_charref(self, name: str) -> None:
        self.parts.append(f"&#{name};")

    def finalize(self) -> str:
        while self.open_stack:
            self.parts.append(f"</{self.open_stack.pop()}>")
        return "".join(self.parts).strip()


def validate_telegram_html(
    html_text: str,
    *,
    max_caption_len: int = TELEGRAM_PHOTO_CAPTION_MAX_LEN,
) -> TelegramHtmlValidation:
    """Validate Telegram Bot API HTML tags, tag balance, and caption length limits."""
    text = (html_text or "").strip()
    errors: list[str] = []
    warnings: list[str] = []

    if not text:
        errors.append("Telegram HTML copy must not be empty.")
        return TelegramHtmlValidation(is_valid=False, errors=errors, warnings=warnings, char_count=0)

    parser = _TelegramHtmlValidatorParser()
    parser.feed(text)
    parser.close()
    errors.extend(parser.errors)
    if parser.stack:
        unclosed = ", ".join(f"<{t}>" for t in reversed(parser.stack))
        errors.append(f"Unclosed Telegram HTML tag(s): {unclosed}")

    char_count = len(text)
    if char_count > TELEGRAM_TEXT_MESSAGE_MAX_LEN:
        errors.append(
            f"Copy length {char_count} exceeds Telegram max message length ({TELEGRAM_TEXT_MESSAGE_MAX_LEN})."
        )
    elif char_count > max_caption_len:
        warnings.append(
            f"Copy length {char_count} exceeds Telegram media caption limit ({max_caption_len}); "
            "animated/photo publish will send caption as a separate text message."
        )

    return TelegramHtmlValidation(
        is_valid=(len(errors) == 0),
        errors=errors,
        warnings=warnings,
        char_count=char_count,
    )


def sanitize_telegram_html(raw_text: str) -> str:
    """Strip markdown code fences, convert `<br>` to newlines, and drop unsupported HTML tags."""
    cleaned = (raw_text or "").strip()
    fence = _FENCE_RE.search(cleaned)
    if fence:
        cleaned = fence.group(1).strip()
    cleaned = _BR_RE.sub("\n", cleaned)
    parser = _TelegramHtmlSanitizerParser()
    parser.feed(cleaned)
    parser.close()
    return parser.finalize()


def compute_line_diff_summary(original_html: str, proposed_html: str) -> str:
    """Return a concise unified diff between current and proposed HTML copy."""
    orig_lines = original_html.strip().splitlines()
    prop_lines = proposed_html.strip().splitlines()
    diff_lines = list(
        difflib.unified_diff(
            orig_lines,
            prop_lines,
            fromfile="current",
            tofile="proposed",
            lineterm="",
        )
    )
    return "\n".join(diff_lines) if diff_lines else "No changes."


def _build_revision_user_prompt(
    current_html: str,
    feedback: str,
    draft_meta: dict[str, Any] | None = None,
) -> str:
    meta_lines: list[str] = []
    if draft_meta:
        for key, label in (
            ("title", "标题"),
            ("character_name", "角色"),
            ("artist_name", "画师"),
            ("sticker_count", "贴纸数量"),
            ("channel_id", "频道"),
        ):
            val = draft_meta.get(key)
            if val:
                meta_lines.append(f"- {label}: {val}")
    meta_block = ("草稿元信息：\n" + "\n".join(meta_lines) + "\n\n") if meta_lines else ""
    return (
        f"{meta_block}"
        f"当前 Telegram HTML 文案：\n{current_html.strip()}\n\n"
        f"审稿修改意见：\n{feedback.strip()}\n\n"
        "请直接输出修改后的 Telegram HTML 正文："
    )


def _call_gemini_copy_api(
    *,
    api_key: str,
    model: str,
    base_url: str,
    user_prompt: str,
    system_prompt: str = COPY_REVISE_SYSTEM_PROMPT,
    http_client: httpx.Client | None = None,
    timeout_s: float = 45.0,
) -> str:
    url = f"{base_url.rstrip('/')}/models/{model}:generateContent"
    payload = {
        "systemInstruction": {"parts": [{"text": system_prompt}]},
        "contents": [{"role": "user", "parts": [{"text": user_prompt}]}],
        "generationConfig": {"temperature": 0.35},
    }
    headers = {"x-goog-api-key": api_key, "Content-Type": "application/json"}
    try:
        if http_client is not None:
            resp = http_client.post(url, json=payload, headers=headers, timeout=timeout_s)
        else:
            with httpx.Client(timeout=timeout_s) as client:
                resp = client.post(url, json=payload, headers=headers)
        resp.raise_for_status()
        data = resp.json()
    except Exception as exc:
        raise RuntimeError(f"Gemini copy revision request failed: {redact_secret(str(exc), api_key)}") from exc

    candidates = data.get("candidates") or []
    parts = (((candidates[0] if candidates else {}).get("content") or {}).get("parts")) or []
    text = "".join(str(p.get("text") or "") for p in parts if isinstance(p, dict)).strip()
    if not text:
        raise RuntimeError("Gemini copy revision returned empty content.")
    return text


def _call_openai_compat_copy_api(
    *,
    api_key: str,
    model: str,
    base_url: str,
    user_prompt: str,
    system_prompt: str = COPY_REVISE_SYSTEM_PROMPT,
    http_client: httpx.Client | None = None,
    timeout_s: float = 45.0,
) -> str:
    url = f"{base_url.rstrip('/')}/chat/completions"
    payload = {
        "model": model,
        "temperature": 0.35,
        "messages": [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_prompt},
        ],
    }
    headers = {
        "Authorization": f"Bearer {api_key}",
        "Content-Type": "application/json",
    }
    try:
        if http_client is not None:
            resp = http_client.post(url, json=payload, headers=headers, timeout=timeout_s)
        else:
            with httpx.Client(timeout=timeout_s) as client:
                resp = client.post(url, json=payload, headers=headers)
        resp.raise_for_status()
        data = resp.json()
    except Exception as exc:
        raise RuntimeError(
            f"OpenAI-compatible copy revision request failed: {redact_secret(str(exc), api_key)}"
        ) from exc

    choices = data.get("choices") or []
    msg = (choices[0] if choices else {}).get("message") or {}
    content = str(msg.get("content") or "").strip()
    if not content:
        raise RuntimeError("OpenAI-compatible copy revision returned empty content.")
    return content


def _revise_copy_heuristic(
    current_html: str,
    feedback: str,
    draft_meta: dict[str, Any] | None = None,
) -> tuple[str, list[str]]:
    """Deterministic offline copy reviser preserving links/tags when no LLM key is configured."""
    warnings = ["No LLM copy provider/API key configured; applied deterministic offline revision."]
    lines = [ln.rstrip() for ln in current_html.strip().splitlines()]
    fb = feedback.strip()
    fb_lower = fb.lower()

    # 1. Add any explicit #hashtags requested in feedback
    requested_tags = _HASHTAG_RE.findall(fb)
    if requested_tags and lines:
        last_idx = len(lines) - 1
        existing_tags = set(_HASHTAG_RE.findall(current_html))
        missing = [t for t in requested_tags if t not in existing_tags]
        if missing:
            if "#" in lines[last_idx]:
                lines[last_idx] = f"{lines[last_idx]} {' '.join(missing)}"
            else:
                lines.append(" ".join(missing))

    # 2. Compact empty lines / shorten if requested
    if any(k in fb_lower for k in ("精简", "简短", "太长", "short", "concise", "compact")):
        lines = [ln for ln in lines if ln.strip()]

    # 3. If feedback did not trigger a structural rule above, incorporate a clean italic note line
    proposed = "\n".join(lines).strip()
    if proposed == current_html.strip() and fb:
        safe_note = html.escape(fb[:120])
        note_line = f"<i>✨ {safe_note}</i>"
        if len(lines) >= 2:
            lines.insert(1, note_line)
        else:
            lines.append(note_line)
        proposed = "\n".join(lines).strip()

    if draft_meta and not proposed:
        title = html.escape(str(draft_meta.get("title") or "动态表情包"))
        proposed = f"<b>{title}</b>"

    return proposed, warnings


class _ParagraphTextExtractor(HTMLParser):
    """Strip all markup and script/style content down to plain text."""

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


_PARAGRAPH_LINK_RE = re.compile(
    r"(?:https?://|tg://|mailto:|www\.|t\.me/|<a\b|</a\s*>|href\s*=)", re.IGNORECASE
)
_PARAGRAPH_MENTION_RE = re.compile(r"@")
_PARAGRAPH_HASHTAG_RE = re.compile(r"#[\w一-鿿]+")
_PARAGRAPH_DIGIT_RE = re.compile(r"[0-9０-９]")
_PARAGRAPH_CN_QUANTITY_RE = re.compile(
    r"[零一二三四五六七八九十百千万两几]+\s*(?:张|套)"
)
_PARAGRAPH_WHOLE_POST_RE = re.compile(
    r"(?:包含版本|点击添加贴纸包|Author\s*[:：])", re.IGNORECASE
)
_PARAGRAPH_BLOCK_OPEN_RE = re.compile(
    r"<(?:p|div|li|ul|ol|h[1-6]|blockquote|section|article)\b", re.IGNORECASE
)


def _validate_paragraph_output(
    raw_output: str,
    *,
    max_len: int,
    forbidden_terms: Sequence[str] = (),
) -> str:
    cleaned = (raw_output or "").strip()
    fence = _FENCE_RE.search(cleaned)
    if fence:
        cleaned = fence.group(1).strip()
    if not cleaned:
        raise CopyPolishViolation("model returned an empty paragraph.")
    if re.search(r"[\r\n]", cleaned) or _BR_RE.search(cleaned):
        raise CopyPolishViolation("output must be a single paragraph without line breaks.")
    if len(_PARAGRAPH_BLOCK_OPEN_RE.findall(cleaned)) > 1:
        raise CopyPolishViolation("output must be a single paragraph without multiple blocks.")
    if _PARAGRAPH_LINK_RE.search(cleaned):
        raise CopyPolishViolation("links/URLs are not allowed in the free paragraph.")

    parser = _ParagraphTextExtractor()
    parser.feed(cleaned)
    parser.close()
    text = re.sub(r"\s+", " ", "".join(parser.parts)).strip()
    if not text:
        raise CopyPolishViolation("model returned an empty paragraph.")
    if len(text) > max_len:
        raise CopyPolishViolation(
            f"paragraph length {len(text)} exceeds the {max_len}-character limit."
        )
    if _PARAGRAPH_LINK_RE.search(text):
        raise CopyPolishViolation("links/URLs are not allowed in the free paragraph.")
    if _PARAGRAPH_MENTION_RE.search(text):
        raise CopyPolishViolation("@ mentions are not allowed in the free paragraph.")
    if _PARAGRAPH_HASHTAG_RE.search(text):
        raise CopyPolishViolation("#hashtags are not allowed in the free paragraph.")
    if _PARAGRAPH_DIGIT_RE.search(text) or _PARAGRAPH_CN_QUANTITY_RE.search(text):
        raise CopyPolishViolation("numbers/quantities are not allowed in the free paragraph.")
    if _PARAGRAPH_WHOLE_POST_RE.search(text):
        raise CopyPolishViolation("output must be a standalone paragraph, not a whole post.")
    lowered = text.lower()
    for term in forbidden_terms:
        needle = str(term or "").strip()
        if needle and needle.lower() in lowered:
            raise CopyPolishViolation(
                "output duplicates locked template fields and must be a standalone paragraph."
            )
    return text


def _build_paragraph_user_prompt(
    feedback: str,
    *,
    max_len: int,
    draft_meta: dict[str, Any] | None = None,
) -> str:
    meta_lines: list[str] = []
    if draft_meta:
        for key, label in (("character_name", "角色"), ("artist_name", "画师")):
            val = draft_meta.get(key)
            if val:
                meta_lines.append(f"- {label}: {val}")
    meta_block = ("草稿元信息（仅作语境参考，不要复述）：\n" + "\n".join(meta_lines) + "\n\n") if meta_lines else ""
    return (
        f"{meta_block}"
        f"审稿修改意见：\n{feedback.strip()}\n\n"
        f"请只输出一段不超过 {max_len} 个字符的纯文本说明，不要换行，"
        "不要包含链接、@、#标签、数字/数量或整篇帖子内容："
    )


def polish_free_paragraph_with_llm(
    feedback: str,
    *,
    draft_meta: dict[str, Any] | None = None,
    settings: BackendSettings,
    provider_override: str | None = None,
    model_override: str | None = None,
    http_client: httpx.Client | None = None,
    max_len: int = 160,
    forbidden_terms: Sequence[str] = (),
) -> ParagraphPolishResult:
    """Produce one standalone plain-text paragraph via the existing LLM provider.

    Never edits a full post or returns HTML; violating outputs raise CopyPolishViolation.
    """
    provider = (provider_override or settings.effective_llm_provider or "").strip().lower()
    api_key = settings.effective_llm_api_key
    warnings: list[str] = []
    use_offline = (provider == "heuristic") or (not api_key) or (not provider)

    if use_offline:
        warnings.append(
            "No LLM copy provider/API key configured; used feedback text as deterministic offline paragraph."
        )
        model_used = "heuristic-offline"
        raw_out = feedback.strip()
    else:
        user_prompt = _build_paragraph_user_prompt(
            feedback, max_len=max_len, draft_meta=draft_meta
        )
        if provider == "gemini":
            model = (model_override or settings.effective_llm_model or "gemini-2.5-flash").strip()
            base_url = (
                settings.effective_llm_base_url or "https://generativelanguage.googleapis.com/v1beta"
            ).strip()
            raw_out = _call_gemini_copy_api(
                api_key=api_key,
                model=model,
                base_url=base_url,
                user_prompt=user_prompt,
                system_prompt=PARAGRAPH_POLISH_SYSTEM_PROMPT,
                http_client=http_client,
            )
            model_used = f"gemini/{model}"
        else:
            model = (model_override or settings.effective_llm_model or "gpt-4o-mini").strip()
            base_url = (settings.effective_llm_base_url or "https://api.openai.com/v1").strip()
            raw_out = _call_openai_compat_copy_api(
                api_key=api_key,
                model=model,
                base_url=base_url,
                user_prompt=user_prompt,
                system_prompt=PARAGRAPH_POLISH_SYSTEM_PROMPT,
                http_client=http_client,
            )
            model_used = f"{provider}/{model}"

    text = _validate_paragraph_output(
        raw_out, max_len=max_len, forbidden_terms=forbidden_terms
    )
    return ParagraphPolishResult(proposed_text=text, warnings=warnings, model_used=model_used)


def revise_copy_with_llm(
    current_html: str,
    feedback: str,
    *,
    draft_meta: dict[str, Any] | None = None,
    settings: BackendSettings,
    provider_override: str | None = None,
    model_override: str | None = None,
    http_client: httpx.Client | None = None,
) -> CopyRevisionResult:
    """Revise Telegram HTML post copy using configured LLM or deterministic offline fallback."""
    provider = (provider_override or settings.effective_llm_provider or "").strip().lower()
    api_key = settings.effective_llm_api_key
    warnings: list[str] = []

    use_offline = (provider == "heuristic") or (not api_key) or (not provider)
    if use_offline:
        proposed, offline_warnings = _revise_copy_heuristic(current_html, feedback, draft_meta=draft_meta)
        warnings.extend(offline_warnings)
        model_used = "heuristic-offline"
    else:
        user_prompt = _build_revision_user_prompt(current_html, feedback, draft_meta=draft_meta)
        if provider == "gemini":
            model = (model_override or settings.effective_llm_model or "gemini-2.5-flash").strip()
            base_url = (
                settings.effective_llm_base_url or "https://generativelanguage.googleapis.com/v1beta"
            ).strip()
            raw_out = _call_gemini_copy_api(
                api_key=api_key,
                model=model,
                base_url=base_url,
                user_prompt=user_prompt,
                http_client=http_client,
            )
            model_used = f"gemini/{model}"
        else:
            model = (model_override or settings.effective_llm_model or "gpt-4o-mini").strip()
            base_url = (settings.effective_llm_base_url or "https://api.openai.com/v1").strip()
            raw_out = _call_openai_compat_copy_api(
                api_key=api_key,
                model=model,
                base_url=base_url,
                user_prompt=user_prompt,
                http_client=http_client,
            )
            model_used = f"{provider}/{model}"

        proposed = sanitize_telegram_html(raw_out)

    validation = validate_telegram_html(proposed)
    warnings.extend(validation.warnings)
    diff_summary = compute_line_diff_summary(current_html, proposed)

    return CopyRevisionResult(
        proposed_html=proposed,
        diff_summary=diff_summary,
        warnings=warnings,
        model_used=model_used,
        is_valid=validation.is_valid,
        errors=validation.errors,
    )
