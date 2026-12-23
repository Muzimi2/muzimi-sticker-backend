"""Pluggable VLM sticker tagger (Cloud Gemini / OpenAI-compatible + offline heuristic fallback).

All providers share the `BaseVlmTagger` interface so a future locally trained
lightweight model can drop in without modifying manifest, review UI, or uploader.
"""

from __future__ import annotations

from abc import ABC, abstractmethod
import base64
from dataclasses import dataclass
import json
import os
from pathlib import Path
import re
import threading
import time
from typing import Any

import httpx

from shared.env import redact_secret
from pack.schema import (
    DEFAULT_FALLBACK_EMOJI,
    normalize_emoji_list,
    normalize_keywords,
)

TAGGING_SYSTEM_PROMPT = """你是一位精通二次元/东方Project 表情包与 Telegram 贴纸运营的标注专家。
输入图片是一张动态 Telegram 贴纸按时间顺序抽取的关键帧横向拼图（从左到右为动作演进，灰底仅用于展示透明背景）。

请仔细观察画面里的角色表情、动作、道具和文字（如有），并参考附带的来源元数据（若元数据与画面不符，以实际画面为准），输出严格 JSON 对象，不要包含任何额外解释：
{
  "emoji_list": ["😂", "🤣"],
  "keywords": ["大笑", "哈哈", "laugh", "开心"],
  "caption": "角色捂肚大笑"
}

硬性规范：
1. emoji_list：1 到 3 个最贴切画面情绪/动作的标准 Unicode Emoji（避免无意义的泛用符号 ✨，除非画面确实是闪亮/魔法/撒花）。
2. keywords：3 到 6 个聊天时用户最可能输入的中文和英文搜索词，所有词总字符数不得超过 64（不含逗号）。
3. caption：简短中文描述（8~24字），概括动作和情绪，供人工审阅与后续模型训练使用。
4. 只返回合法 JSON 对象。"""

_FENCE_RE = re.compile(r"```(?:json)?\s*(\{.*?\})\s*```", re.DOTALL)
_BRACE_RE = re.compile(r"\{.*\}", re.DOTALL)


@dataclass(frozen=True)
class TagResult:
    """Normalized tagging output for a single sticker."""

    emoji_list: list[str]
    keywords: list[str]
    caption: str
    provider: str
    model: str
    raw_text: str = ""


def build_user_context_prompt(context: dict[str, Any] | None = None) -> str:
    """Format optional catalog metadata hints for the VLM prompt."""
    if not context:
        return "请根据这张贴纸的关键帧序列生成 emoji_list、keywords 和 caption。"

    parts: list[str] = []
    for key, label in (
        ("character_name", "角色"),
        ("version", "系列/版本"),
        ("action_desc", "原始动作描述"),
        ("emotion", "原始情绪标签"),
        ("scene_tags", "原始场景标签"),
    ):
        val = context.get(key)
        if val and val != "[]":
            parts.append(f"{label}: {val}")

    if not parts:
        return "请根据这张贴纸的关键帧序列生成 emoji_list、keywords 和 caption。"
    return "参考元数据（请以画面实际内容为准）：\n" + "\n".join(parts) + "\n\n请输出严格 JSON。"


def parse_tag_response(
    raw_text: str,
    *,
    provider: str,
    model: str,
    max_emojis: int = 3,
    fallback_emoji: str = DEFAULT_FALLBACK_EMOJI,
) -> TagResult:
    """Extract and validate TagResult from model JSON output."""
    text = raw_text.strip()
    candidate = text
    fence_match = _FENCE_RE.search(text)
    if fence_match:
        candidate = fence_match.group(1)
    else:
        brace_match = _BRACE_RE.search(text)
        if brace_match:
            candidate = brace_match.group(0)

    try:
        data = json.loads(candidate)
    except json.JSONDecodeError as exc:
        raise ValueError(f"VLM response is not valid JSON: {exc}; snippet={text[:200]!r}") from exc

    if not isinstance(data, dict):
        raise ValueError(f"Expected JSON object from VLM, got {type(data).__name__}")

    emojis = normalize_emoji_list(
        data.get("emoji_list") or data.get("emojis") or data.get("emoji"),
        max_count=max_emojis,
        fallback=fallback_emoji,
    )
    keywords = normalize_keywords(data.get("keywords"))
    caption = re.sub(r"\s+", " ", str(data.get("caption") or "")).strip()[:80]
    return TagResult(
        emoji_list=emojis,
        keywords=keywords,
        caption=caption,
        provider=provider,
        model=model,
        raw_text=text,
    )


class BaseVlmTagger(ABC):
    """Abstract interface for cloud VLM APIs and future local lightweight models."""

    provider_name: str
    model_name: str

    @abstractmethod
    def tag_sticker(self, image_path: Path, context: dict[str, Any] | None = None) -> TagResult:
        """Analyze a keyframe strip image and return normalized emoji/keyword/caption tags."""


class GeminiVlmTagger(BaseVlmTagger):
    """Google Gemini REST API multimodal tagger (no extra SDK required)."""

    provider_name = "gemini"

    def __init__(
        self,
        *,
        api_key: str,
        model: str = "gemini-2.5-flash",
        base_url: str = "https://generativelanguage.googleapis.com/v1beta",
        timeout_s: float = 60.0,
        max_retries: int = 3,
    ) -> None:
        if not api_key:
            raise ValueError("VLM_API_KEY is required for Gemini provider")
        self._api_key = api_key
        self.model_name = model
        self._base_url = base_url.rstrip("/")
        self._timeout_s = timeout_s
        self._max_retries = max_retries

    def tag_sticker(self, image_path: Path, context: dict[str, Any] | None = None) -> TagResult:
        img_b64 = base64.b64encode(image_path.read_bytes()).decode("ascii")
        mime = "image/png" if image_path.suffix.lower() == ".png" else "image/jpeg"
        url = f"{self._base_url}/models/{self.model_name}:generateContent"
        payload = {
            "systemInstruction": {"parts": [{"text": TAGGING_SYSTEM_PROMPT}]},
            "contents": [
                {
                    "role": "user",
                    "parts": [
                        {"text": build_user_context_prompt(context)},
                        {"inlineData": {"mimeType": mime, "data": img_b64}},
                    ],
                }
            ],
            "generationConfig": {
                "temperature": 0.2,
                "responseMimeType": "application/json",
            },
        }
        headers = {"x-goog-api-key": self._api_key, "Content-Type": "application/json"}

        last_err: Exception | None = None
        for attempt in range(1, self._max_retries + 1):
            try:
                with httpx.Client(timeout=self._timeout_s) as client:
                    resp = client.post(url, headers=headers, json=payload)
                if resp.status_code in (429, 500, 502, 503, 504) and attempt < self._max_retries:
                    time.sleep(min(20.0, 2.0**attempt))
                    continue
                resp.raise_for_status()
                body = resp.json()
                candidates = body.get("candidates") or []
                if not candidates:
                    raise RuntimeError(f"Gemini returned no candidates: {body}")
                parts = (candidates[0].get("content") or {}).get("parts") or []
                text = "".join(str(p.get("text") or "") for p in parts)
                return parse_tag_response(text, provider=self.provider_name, model=self.model_name)
            except Exception as exc:
                last_err = RuntimeError(redact_secret(str(exc), self._api_key))
                if attempt < self._max_retries:
                    time.sleep(min(10.0, 1.5**attempt))
        raise last_err or RuntimeError("Gemini tagging failed")


class OpenAICompatVlmTagger(BaseVlmTagger):
    """OpenAI-compatible Vision Chat Completions tagger (OpenAI / DashScope / OpenRouter / vLLM / Ollama)."""

    provider_name = "openai_compat"

    def __init__(
        self,
        *,
        api_key: str,
        model: str = "gpt-4o-mini",
        base_url: str = "https://api.openai.com/v1",
        timeout_s: float = 60.0,
        max_retries: int = 3,
    ) -> None:
        if not api_key:
            raise ValueError("VLM_API_KEY is required for openai_compat provider")
        self._api_key = api_key
        self.model_name = model
        self._base_url = base_url.rstrip("/")
        self._timeout_s = timeout_s
        self._max_retries = max_retries

    def tag_sticker(self, image_path: Path, context: dict[str, Any] | None = None) -> TagResult:
        img_b64 = base64.b64encode(image_path.read_bytes()).decode("ascii")
        mime = "image/png" if image_path.suffix.lower() == ".png" else "image/jpeg"
        url = f"{self._base_url}/chat/completions"
        payload = {
            "model": self.model_name,
            "temperature": 0.2,
            "response_format": {"type": "json_object"},
            "messages": [
                {"role": "system", "content": TAGGING_SYSTEM_PROMPT},
                {
                    "role": "user",
                    "content": [
                        {"type": "text", "text": build_user_context_prompt(context)},
                        {"type": "image_url", "image_url": {"url": f"data:{mime};base64,{img_b64}"}},
                    ],
                },
            ],
        }
        headers = {"Authorization": f"Bearer {self._api_key}", "Content-Type": "application/json"}

        last_err: Exception | None = None
        for attempt in range(1, self._max_retries + 1):
            try:
                with httpx.Client(timeout=self._timeout_s) as client:
                    resp = client.post(url, headers=headers, json=payload)
                if resp.status_code in (429, 500, 502, 503, 504) and attempt < self._max_retries:
                    time.sleep(min(20.0, 2.0**attempt))
                    continue
                resp.raise_for_status()
                body = resp.json()
                choices = body.get("choices") or []
                if not choices:
                    raise RuntimeError(f"OpenAI-compatible endpoint returned no choices: {body}")
                content = (choices[0].get("message") or {}).get("content") or ""
                if isinstance(content, list):
                    text = "".join(str(p.get("text") or "") for p in content if isinstance(p, dict))
                else:
                    text = str(content)
                return parse_tag_response(text, provider=self.provider_name, model=self.model_name)
            except Exception as exc:
                last_err = RuntimeError(redact_secret(str(exc), self._api_key))
                if attempt < self._max_retries:
                    time.sleep(min(10.0, 1.5**attempt))
        raise last_err or RuntimeError("OpenAI-compatible tagging failed")


_HEURISTIC_RULES: list[tuple[tuple[str, ...], str, tuple[str, ...]]] = [
    (("哭", "泪", "委屈", "cry", "sad", "呜"), "😭", ("哭", "委屈", "cry")),
    (("笑", "开心", "高兴", "乐", "嘻", "happy", "laugh"), "😄", ("开心", "笑", "happy")),
    (("生气", "怒", "打", "揍", "拳", "气", "angry"), "😠", ("生气", "怒", "angry")),
    (("睡", "晚安", "困", "躺", "sleep", "zzz"), "😴", ("睡觉", "晚安", "sleep")),
    (("吃", "喝", "茶", "饭", "饿", "eat", "food"), "😋", ("吃", "美味", "eat")),
    (("爱", "爱心", "比心", "心动", "亲", "抱", "贴贴", "喜欢", "love", "hug"), "🥰", ("贴贴", "喜欢", "love")),
    (("赞", "好", "棒", "ok", "加油", "冲"), "👍", ("点赞", "加油", "good")),
    (("惊", "吓", "懵", "问号", "疑惑", "?", "？"), "😲", ("震惊", "疑惑", "what")),
    (("害羞", "脸红", "羞", "shy"), "😳", ("害羞", "脸红", "shy")),
    (("拜", "再见", "挥手", "招手", "早", "hi", "bye"), "👋", ("打招呼", "再见", "hi")),
    (("跑", "冲", "飞", "逃", "溜", "run"), "🏃", ("溜了", "冲", "run")),
    (("摇", "舞", "蹦", "跳", "摇摆", "dance"), "💃", ("摇摆", "跳舞", "dance")),
    (("摸", "蹭", "乖", "pat", "pet"), "🥹", ("摸摸", "可爱", "cute")),
    (("无语", "汗", "呆", "盯", "汗颜"), "😅", ("无语", "盯", "awkward")),
    (("圣诞", "雪", "冬", "christmas"), "🎄", ("圣诞", "节日", "xmas")),
]


class HeuristicFallbackTagger(BaseVlmTagger):
    """Offline zero-API tagger derived from catalog metadata (useful for dry tests & offline draft)."""

    provider_name = "heuristic"
    model_name = "metadata_rules_v1"

    def tag_sticker(self, image_path: Path, context: dict[str, Any] | None = None) -> TagResult:
        ctx = context or {}
        blob = " ".join(
            str(ctx.get(k) or "")
            for k in ("action_desc", "emotion", "scene_tags", "version", "stem")
        ).lower()

        emojis: list[str] = []
        kws: list[str] = []
        for triggers, em, extra_kws in _HEURISTIC_RULES:
            if any(t in blob for t in triggers):
                emojis.append(em)
                kws.extend(extra_kws)

        for raw_field in (ctx.get("action_desc"), ctx.get("emotion"), ctx.get("character_name")):
            if raw_field:
                kws.append(str(raw_field).strip())

        norm_emojis = normalize_emoji_list(emojis, max_count=3, fallback=DEFAULT_FALLBACK_EMOJI)
        norm_kws = normalize_keywords(kws)
        caption = str(ctx.get("action_desc") or ctx.get("stem") or image_path.stem).strip()[:80]
        return TagResult(
            emoji_list=norm_emojis,
            keywords=norm_kws,
            caption=caption,
            provider=self.provider_name,
            model=self.model_name,
        )


class LocalEmojiTagger(BaseVlmTagger):
    """Pure-visual locally trained multi-frame PyTorch Emoji tagger (zero text metadata dependency)."""

    provider_name = "local"

    def __init__(
        self,
        *,
        model_dir: str | Path = "models/tagger/haruya_emoji_v1",
        device: str | None = None,
    ) -> None:
        import torch
        from tagger.model import load_deployed_bundle

        self._model_dir = Path(model_dir)
        self._device = device or ("cuda" if torch.cuda.is_available() else "cpu")
        self._model, self._config, self._vocab = load_deployed_bundle(self._model_dir, device=self._device)
        self.model_name = f"{self._model_dir.name}@{self._config['backbone_name']}"
        self._lock = threading.Lock()

        classes = self._vocab.get("classes") or []
        self._vocab_emojis: list[str] = [str(c["emoji"]) for c in classes]
        self._emoji_keywords: dict[str, list[str]] = {
            str(c["emoji"]): list(c.get("keywords") or []) for c in classes
        }
        self._emoji_labels: dict[str, str] = {
            str(c["emoji"]): str(c.get("label") or c["emoji"]) for c in classes
        }
        self._num_frames = int(self._config.get("num_frames", 4))
        self._img_size = int(self._config.get("img_size", 256))
        self._mean = tuple(float(x) for x in self._config.get("mean", (0.5, 0.5, 0.5)))
        self._std = tuple(float(x) for x in self._config.get("std", (0.5, 0.5, 0.5)))
        self._thresholds = [float(x) for x in self._config.get("thresholds", [0.5] * len(self._vocab_emojis))]
        self._second_ratio = float(self._config.get("second_ratio", 0.55))

    def _load_frames(self, image_path: Path):
        from PIL import Image
        from shared.keyframes import DEFAULT_BG_RGB, _decode_webm_rgba_frames, select_evenly_spaced_indices
        from tagger.model import slice_keyframe_strip

        suffix = image_path.suffix.lower()
        if suffix == ".webm":
            rgba_frames = _decode_webm_rgba_frames(image_path)
            idxs = select_evenly_spaced_indices(len(rgba_frames), self._num_frames)
            while len(idxs) < self._num_frames:
                idxs.append(idxs[-1])
            picked = [rgba_frames[i] for i in idxs[: self._num_frames]]
            out = []
            for fr in picked:
                bg = Image.new("RGBA", (self._img_size, self._img_size), (*DEFAULT_BG_RGB, 255))
                fit = fr.copy()
                fit.thumbnail((self._img_size, self._img_size), Image.Resampling.LANCZOS)
                bg.alpha_composite(fit, ((self._img_size - fit.width) // 2, (self._img_size - fit.height) // 2))
                out.append(bg.convert("RGB"))
            return out

        if suffix == ".gif":
            with Image.open(image_path) as im:
                nf = max(1, int(getattr(im, "n_frames", 1)))
                idxs = select_evenly_spaced_indices(nf, self._num_frames)
                while len(idxs) < self._num_frames:
                    idxs.append(idxs[-1])
                out = []
                for idx in idxs[: self._num_frames]:
                    im.seek(idx)
                    rgba = im.convert("RGBA")
                    bg = Image.new("RGBA", (self._img_size, self._img_size), (*DEFAULT_BG_RGB, 255))
                    fit = rgba.copy()
                    fit.thumbnail((self._img_size, self._img_size), Image.Resampling.LANCZOS)
                    bg.alpha_composite(fit, ((self._img_size - fit.width) // 2, (self._img_size - fit.height) // 2))
                    out.append(bg.convert("RGB"))
                return out

        with Image.open(image_path) as im:
            return slice_keyframe_strip(im, num_frames=self._num_frames, img_size=self._img_size)

    def tag_sticker(self, image_path: Path, context: dict[str, Any] | None = None) -> TagResult:
        # Deliberately ignores `context`: pure visual inference, zero text metadata dependency.
        import torch
        from tagger.model import decode_top_emojis, frames_to_tensor

        frames = self._load_frames(image_path)
        tensor = frames_to_tensor(
            frames,
            img_size=self._img_size,
            mean=self._mean,  # type: ignore[arg-type]
            std=self._std,  # type: ignore[arg-type]
        ).unsqueeze(0)

        with self._lock:
            batch = tensor.to(self._device)
            with torch.inference_mode():
                logits = self._model(batch)
                probs = torch.sigmoid(logits)[0].float().cpu().numpy()

        emojis = decode_top_emojis(
            probs,
            self._vocab_emojis,
            self._thresholds,
            second_ratio=self._second_ratio,
            max_emojis=2,
        )
        norm_emojis = normalize_emoji_list(emojis, max_count=2, fallback=DEFAULT_FALLBACK_EMOJI)

        raw_kws: list[str] = []
        cap_parts: list[str] = []
        for em in norm_emojis:
            raw_kws.extend(self._emoji_keywords.get(em) or [])
            lbl = self._emoji_labels.get(em)
            cap_parts.append(f"{em}{lbl}" if lbl and lbl != em else em)

        top_indices = probs.argsort()[::-1][:5]
        debug_top5 = [
            {"emoji": self._vocab_emojis[int(i)], "prob": round(float(probs[int(i)]), 4)}
            for i in top_indices
        ]
        return TagResult(
            emoji_list=norm_emojis,
            keywords=normalize_keywords(raw_kws),
            caption=" / ".join(cap_parts)[:80],
            provider=self.provider_name,
            model=self.model_name,
            raw_text=json.dumps({"top5": debug_top5}, ensure_ascii=False),
        )


def create_tagger_from_env(
    *,
    provider: str | None = None,
    model: str | None = None,
    base_url: str | None = None,
    api_key: str | None = None,
) -> BaseVlmTagger:
    """Instantiate a VLM tagger from CLI overrides or environment variables."""
    chosen = (provider or os.environ.get("VLM_PROVIDER") or "gemini").strip().lower()
    if chosen == "heuristic":
        return HeuristicFallbackTagger()
    if chosen == "local":
        model_dir = model or os.environ.get("LOCAL_TAGGER_DIR") or "models/tagger/haruya_emoji_v1"
        return LocalEmojiTagger(model_dir=model_dir)

    key = api_key or os.environ.get("VLM_API_KEY") or ""
    if chosen == "gemini":
        return GeminiVlmTagger(
            api_key=key,
            model=model or os.environ.get("VLM_MODEL") or "gemini-2.5-flash",
            base_url=base_url or os.environ.get("VLM_BASE_URL") or "https://generativelanguage.googleapis.com/v1beta",
        )
    if chosen in ("openai_compat", "openai"):
        return OpenAICompatVlmTagger(
            api_key=key,
            model=model or os.environ.get("VLM_MODEL") or "gpt-4o-mini",
            base_url=base_url or os.environ.get("VLM_BASE_URL") or "https://api.openai.com/v1",
        )
    raise ValueError(
        f"Unsupported VLM provider: {chosen!r} (expected gemini, openai_compat, local, or heuristic)"
    )
