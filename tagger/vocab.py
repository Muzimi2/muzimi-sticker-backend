"""Curated anime/Haruya Emoji candidate palette, normalization, keyword lookup, and vocab locking."""

from __future__ import annotations

from collections import Counter
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
import json
import os
from pathlib import Path
from typing import Any

from shared.emoji import normalize_emoji_list, normalize_keywords

MAX_EMOJIS_PER_STICKER = 2
DEFAULT_MIN_EMOJI_SAMPLES = 15


@dataclass(frozen=True)
class EmojiEntry:
    """Single canonical Emoji definition in the candidate palette or locked vocabulary."""

    emoji: str
    group: str
    label: str
    keywords: tuple[str, ...]


# 67 deduplicated, high-contrast anime/Haruya candidate emojis organized into 5 fast-pick groups.
# Near-duplicates (e.g. 😂/🤣, 😠/😡, 😭/😢, ❤️/💕) are intentionally merged to one canonical symbol.
DEFAULT_EMOJI_PALETTE: tuple[EmojiEntry, ...] = (
    # 1. 正面情绪与笑 (12)
    EmojiEntry("😄", "正面情绪", "开心大笑", ("开心", "笑", "哈哈", "happy", "laugh")),
    EmojiEntry("😊", "正面情绪", "温柔微笑", ("微笑", "开心", "暖", "smile")),
    EmojiEntry("😆", "正面情绪", "爆笑乐翻", ("爆笑", "哈哈", "乐", "lol", "xd")),
    EmojiEntry("😏", "正面情绪", "得意坏笑", ("得意", "坏笑", "滑稽", "smug", "heh")),
    EmojiEntry("🥰", "正面情绪", "贴贴喜欢", ("贴贴", "喜欢", "爱你", "love", "cute")),
    EmojiEntry("😍", "正面情绪", "星星眼花痴", ("花痴", "心动", "喜欢", "love", "wow")),
    EmojiEntry("😳", "正面情绪", "害羞脸红", ("害羞", "脸红", "羞", "shy", "blush")),
    EmojiEntry("🥺", "正面情绪", "委屈求抱", ("委屈", "可怜", "求求", "please", "cute")),
    EmojiEntry("🥹", "正面情绪", "感动摸头", ("感动", "泪目", "可爱", "touched", "cute")),
    EmojiEntry("😎", "正面情绪", "墨镜耍帅", ("帅", "酷", "墨镜", "cool")),
    EmojiEntry("🥳", "正面情绪", "庆祝派对", ("庆祝", "好耶", "派对", "party", "yay")),
    EmojiEntry("🤩", "正面情绪", "闪亮兴奋", ("兴奋", "期待", "闪亮", "star", "wow")),
    # 2. 负面与吐槽情绪 (14)
    EmojiEntry("😭", "负面吐槽", "大哭崩溃", ("哭", "大哭", "委屈", "呜呜", "cry", "sad")),
    EmojiEntry("😠", "负面吐槽", "生气发火", ("生气", "愤怒", "气死", "angry", "mad")),
    EmojiEntry("😤", "负面吐槽", "哼气傲娇", ("哼", "气鼓鼓", "傲娇", "hmph", "angry")),
    EmojiEntry("💢", "负面吐槽", "暴怒青筋", ("暴怒", "生气", "打人", "rage", "angry")),
    EmojiEntry("😅", "负面吐槽", "汗颜尴尬", ("汗", "尴尬", "无语", "awkward", "sweat")),
    EmojiEntry("😑", "负面吐槽", "无语死鱼眼", ("无语", "面无表情", "发呆", "bruh", "meh")),
    EmojiEntry("🙄", "负面吐槽", "翻白眼", ("白眼", "无语", "嫌弃", "eyeroll")),
    EmojiEntry("😲", "负面吐槽", "震惊吃惊", ("震惊", "惊讶", "啊", "shock", "omg")),
    EmojiEntry("😱", "负面吐槽", "惊恐吓坏", ("吓死", "害怕", "惊恐", "scared", "panic")),
    EmojiEntry("😨", "负面吐槽", "紧张发抖", ("发抖", "害怕", "紧张", "nervous", "fear")),
    EmojiEntry("🤔", "负面吐槽", "思考疑惑", ("思考", "疑惑", "嗯", "think", "hmm")),
    EmojiEntry("❓", "负面吐槽", "问号懵逼", ("问号", "啥", "懵", "what", "question")),
    EmojiEntry("😵", "负面吐槽", "晕倒宕机", ("晕", "寄了", "宕机", "dizzy", "dead")),
    EmojiEntry("😴", "负面吐槽", "困倦睡觉", ("睡觉", "晚安", "困", "zzz", "sleep")),
    # 3. 动作与手势 (17)
    EmojiEntry("👍", "动作手势", "点赞好评", ("赞", "好棒", "点赞", "good", "thumbsup")),
    EmojiEntry("👌", "动作手势", "OK收到", ("ok", "好的", "没问题", "收到")),
    EmojiEntry("👏", "动作手势", "鼓掌拍手", ("鼓掌", "拍手", "好耶", "clap", "bravo")),
    EmojiEntry("🙏", "动作手势", "双手合十", ("拜托", "谢谢", "祈祷", "please", "thanks")),
    EmojiEntry("👋", "动作手势", "挥手招呼", ("你好", "早安", "再见", "挥手", "hi", "bye")),
    EmojiEntry("🫶", "动作手势", "比心", ("比心", "爱你", "爱心", "heart", "love")),
    EmojiEntry("✌️", "动作手势", "剪刀手比耶", ("耶", "剪刀手", "开心", "yeah", "peace")),
    EmojiEntry("🖕", "动作手势", "竖中指挑衅", ("中指", "滚", "鄙视", "挑衅")),
    EmojiEntry("👊", "动作手势", "挥拳打人", ("拳头", "揍你", "打人", "punch", "fight")),
    EmojiEntry("💪", "动作手势", "加油握拳", ("加油", "冲", "努力", "fight", "power")),
    EmojiEntry("👀", "动作手势", "偷看暗中观察", ("盯", "偷看", "暗中观察", "peek", "stare")),
    EmojiEntry("🫣", "动作手势", "捂脸偷看", ("捂脸", "害羞", "偷看", "peek", "shy")),
    EmojiEntry("🤫", "动作手势", "嘘安静", ("嘘", "秘密", "安静", "shh", "quiet")),
    EmojiEntry("🤗", "动作手势", "抱抱张开手", ("抱抱", "贴贴", "欢迎", "hug")),
    EmojiEntry("💃", "动作手势", "摇摆跳舞", ("跳舞", "摇摆", "蹦迪", "dance", "vibe")),
    EmojiEntry("🏃", "动作手势", "逃跑冲刺", ("溜了", "跑路", "冲", "run", "escape")),
    EmojiEntry("👉", "动作手势", "对手指/指人", ("对手指", "指", "害羞", "point", "shy")),
    # 4. 状态与氛围特效 (9)
    EmojiEntry("❤️", "状态特效", "爱心满满", ("爱心", "喜欢", "爱", "heart", "love")),
    EmojiEntry("💔", "状态特效", "心碎破防", ("心碎", "破防", "伤心", "heartbreak", "sad")),
    EmojiEntry("✨", "状态特效", "闪亮魔法", ("闪亮", "魔法", "好看", "sparkle", "magic")),
    EmojiEntry("🔥", "状态特效", "燃起来了", ("燃", "火", "厉害", "fire", "lit")),
    EmojiEntry("💤", "状态特效", "发呆摸鱼", ("发呆", "困", "摸鱼", "zzz", "idle")),
    EmojiEntry("💦", "状态特效", "慌张冒汗", ("冒汗", "慌张", "急了", "sweat", "panic")),
    EmojiEntry("🎵", "状态特效", "哼歌愉快", ("唱歌", "音乐", "愉快", "music", "vibe")),
    EmojiEntry("😈", "状态特效", "坏笑小恶魔", ("坏笑", "邪恶", "搞事", "evil", "smug")),
    EmojiEntry("😇", "状态特效", "乖巧升天", ("乖巧", "天使", "升天", "angel", "innocent")),
    # 5. 道具、吃喝、游戏与主题 (15)
    EmojiEntry("🍵", "道具主题", "喝茶吃瓜", ("喝茶", "吃瓜", "悠闲", "tea", "chill")),
    EmojiEntry("🧋", "道具主题", "喝奶茶饮料", ("奶茶", "喝饮料", "干杯", "boba", "drink")),
    EmojiEntry("😋", "道具主题", "吃零食干饭", ("吃", "零食", "薯片", "美味", "eat", "yummy")),
    EmojiEntry("🍔", "道具主题", "汉堡快餐", ("汉堡", "快餐", "吃货", "burger", "food")),
    EmojiEntry("🍷", "道具主题", "红酒干杯", ("干杯", "红酒", "庆祝", "wine", "cheers")),
    EmojiEntry("🪧", "道具主题", "举牌看板", ("举牌", "看板", "应援", "sign")),
    EmojiEntry("💻", "道具主题", "敲键盘上网", ("电脑", "敲键盘", "加班", "冲浪", "pc")),
    EmojiEntry("📱", "道具主题", "玩手机吃瓜", ("手机", "刷手机", "吃瓜", "phone")),
    EmojiEntry("🎮", "道具主题", "打游戏开黑", ("游戏", "开黑", "手柄", "game", "gaming")),
    EmojiEntry("🏆", "道具主题", "奖杯胜利", ("冠军", "赢了", "厉害", "trophy", "win")),
    EmojiEntry("💰", "道具主题", "撒钱发财", ("发财", "钱", "富婆", "money", "rich")),
    EmojiEntry("🎁", "道具主题", "礼物惊喜", ("礼物", "惊喜", "送你", "gift")),
    EmojiEntry("🎄", "道具主题", "圣诞主题", ("圣诞", "节日", "圣诞快乐", "xmas")),
    EmojiEntry("🧧", "道具主题", "新年红包", ("新年", "红包", "过年", "恭喜发财", "newyear")),
    EmojiEntry("🌱", "道具主题", "浇水养花", ("浇水", "种草", "摸鱼", "water", "plant")),
)

# Common near-duplicate suggestions shown as gentle hints (not forced unless user chooses merge).
SUGGESTED_SYNONYM_MERGES: dict[str, str] = {
    "🤣": "😆",
    "😂": "😆",
    "😁": "😄",
    "😀": "😄",
    "😃": "😄",
    "🙂": "😊",
    "😡": "😠",
    "🤬": "💢",
    "😢": "😭",
    "😥": "😭",
    "😓": "😅",
    "😰": "😨",
    "😮": "😲",
    "😯": "😲",
    "🤯": "😲",
    "😐": "😑",
    "😶": "😑",
    "💕": "❤️",
    "💗": "❤️",
    "💖": "❤️",
    "❤": "❤️",
    "✌": "✌️",
    "❔": "❓",
    "⁉️": "❓",
}

PALETTE_BY_EMOJI: dict[str, EmojiEntry] = {entry.emoji: entry for entry in DEFAULT_EMOJI_PALETTE}


def normalize_sticker_emojis(
    raw: str | list[str] | tuple[str, ...] | None,
    *,
    max_count: int = MAX_EMOJIS_PER_STICKER,
    merge_map: dict[str, str] | None = None,
) -> list[str]:
    """Validate, deduplicate, optionally merge synonyms, and cap to 1~2 standard Unicode emojis."""
    extracted = normalize_emoji_list(raw, max_count=20, fallback=None)
    result: list[str] = []
    seen: set[str] = set()
    for em in extracted:
        mapped = merge_map.get(em, em) if merge_map else em
        if mapped and mapped not in seen:
            seen.add(mapped)
            result.append(mapped)
            if len(result) >= max_count:
                break
    return result


def palette_as_dicts(custom_entries: list[dict[str, Any]] | None = None) -> list[dict[str, Any]]:
    """Return full candidate palette (defaults + any user-added custom emojis) as JSON-safe dicts."""
    items: list[dict[str, Any]] = []
    seen: set[str] = set()
    for entry in DEFAULT_EMOJI_PALETTE:
        d = asdict(entry)
        d["keywords"] = list(entry.keywords)
        d["is_custom"] = False
        items.append(d)
        seen.add(entry.emoji)

    for raw in custom_entries or []:
        ems = normalize_emoji_list(raw.get("emoji"), max_count=1)
        if not ems:
            continue
        em = ems[0]
        if em in seen:
            continue
        seen.add(em)
        kws = normalize_keywords(raw.get("keywords") or [])
        items.append(
            {
                "emoji": em,
                "group": str(raw.get("group") or "自定义补充"),
                "label": str(raw.get("label") or em)[:16],
                "keywords": kws,
                "is_custom": True,
            }
        )
    return items


def keywords_for_emojis(
    emojis: list[str],
    *,
    custom_entries: list[dict[str, Any]] | None = None,
) -> list[str]:
    """Derive clean Telegram search keywords purely from predicted Emoji list (zero text metadata)."""
    custom_map: dict[str, list[str]] = {}
    for raw in custom_entries or []:
        ems = normalize_emoji_list(raw.get("emoji"), max_count=1)
        if ems:
            custom_map[ems[0]] = normalize_keywords(raw.get("keywords") or [])

    combined: list[str] = []
    for em in emojis:
        if em in PALETTE_BY_EMOJI:
            combined.extend(PALETTE_BY_EMOJI[em].keywords)
        elif em in custom_map:
            combined.extend(custom_map[em])
    return normalize_keywords(combined)


def label_summary_for_emojis(
    emojis: list[str],
    *,
    custom_entries: list[dict[str, Any]] | None = None,
) -> str:
    """Build a short human-readable caption purely from predicted emojis."""
    custom_labels: dict[str, str] = {}
    for raw in custom_entries or []:
        ems = normalize_emoji_list(raw.get("emoji"), max_count=1)
        if ems and raw.get("label"):
            custom_labels[ems[0]] = str(raw["label"]).strip()

    parts: list[str] = []
    for em in emojis:
        if em in PALETTE_BY_EMOJI:
            parts.append(f"{em}{PALETTE_BY_EMOJI[em].label}")
        elif em in custom_labels:
            parts.append(f"{em}{custom_labels[em]}")
        else:
            parts.append(em)
    return " / ".join(parts)[:80]


def analyze_emoji_distribution(
    sticker_emoji_lists: list[list[str]],
    *,
    min_samples: int = DEFAULT_MIN_EMOJI_SAMPLES,
    custom_entries: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    """Summarize emoji frequencies and detect low-frequency classes before locking the vocabulary."""
    counts: Counter[str] = Counter()
    total_labeled = 0
    count_hist: Counter[int] = Counter()
    for ems in sticker_emoji_lists:
        norm = normalize_sticker_emojis(ems, max_count=MAX_EMOJIS_PER_STICKER)
        if not norm:
            continue
        total_labeled += 1
        count_hist[len(norm)] += 1
        for em in norm:
            counts[em] += 1

    palette_map = {d["emoji"]: d for d in palette_as_dicts(custom_entries)}
    classes: list[dict[str, Any]] = []
    low_freq: list[dict[str, Any]] = []
    for idx, (em, cnt) in enumerate(counts.most_common()):
        meta = palette_map.get(em) or {}
        rec = {
            "id": idx,
            "emoji": em,
            "label": str(meta.get("label") or em),
            "group": str(meta.get("group") or "自定义补充"),
            "keywords": list(meta.get("keywords") or []),
            "count": int(cnt),
            "ratio": round(cnt / max(1, total_labeled), 4),
            "below_min": cnt < min_samples,
            "suggested_merge": SUGGESTED_SYNONYM_MERGES.get(em, ""),
        }
        classes.append(rec)
        if cnt < min_samples:
            low_freq.append(rec)

    return {
        "total_labeled_stickers": total_labeled,
        "one_emoji_stickers": int(count_hist.get(1, 0)),
        "two_emoji_stickers": int(count_hist.get(2, 0)),
        "unique_emojis": len(classes),
        "min_samples": int(min_samples),
        "qualifying_emojis": len(classes) - len(low_freq),
        "low_freq_emojis": low_freq,
        "classes": classes,
    }


def save_locked_vocab(
    output_path: Path,
    *,
    sticker_emoji_lists: list[list[str]],
    min_samples: int = DEFAULT_MIN_EMOJI_SAMPLES,
    include_below_min: bool = False,
    custom_entries: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    """Write locked closed-vocabulary JSON (ordered by frequency) for Colab training & local inference."""
    summary = analyze_emoji_distribution(
        sticker_emoji_lists,
        min_samples=min_samples,
        custom_entries=custom_entries,
    )
    selected = [
        c for c in summary["classes"] if include_below_min or not c["below_min"]
    ]
    vocab_items: list[dict[str, Any]] = []
    for new_id, c in enumerate(selected):
        vocab_items.append(
            {
                "id": new_id,
                "emoji": c["emoji"],
                "label": c["label"],
                "group": c["group"],
                "keywords": c["keywords"],
                "train_sample_count": c["count"],
            }
        )

    payload = {
        "schema_version": 1,
        "created_at": datetime.now(timezone.utc).isoformat(),
        "max_emojis_per_sticker": MAX_EMOJIS_PER_STICKER,
        "min_samples": int(min_samples),
        "include_below_min": bool(include_below_min),
        "num_classes": len(vocab_items),
        "total_labeled_stickers": summary["total_labeled_stickers"],
        "classes": vocab_items,
    }
    output_path.parent.mkdir(parents=True, exist_ok=True)
    tmp = output_path.with_suffix(output_path.suffix + ".tmp")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, output_path)
    return payload
