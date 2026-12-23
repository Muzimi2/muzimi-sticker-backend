"""Deterministic naming, variant extraction, keyword enrichment, and Emoji emotion sorting for Stage 3."""

from __future__ import annotations

from dataclasses import dataclass
import hashlib
import re
from typing import Any

from pack.schema import (
    TELEGRAM_MAX_PACK_TITLE_LEN,
    normalize_emoji_list,
    normalize_keywords,
    sanitize_pack_slug,
)
from tagger.vocab import PALETTE_BY_EMOJI

DEFAULT_CHANNEL_TAG = "@muzimi2"

# Complete Touhou / catalog character mapping: full_name -> (english_or_romaji_slug, short_cn_name)
CHARACTER_META: dict[str, tuple[str, str]] = {
    "Label子": ("labelko", "Label子"),
    "上海人形": ("shanghai", "上海人形"),
    "上白泽慧音": ("keine", "慧音"),
    "东风谷早苗": ("sanae", "早苗"),
    "九十九八桥": ("yatsuhashi", "八桥"),
    "九十九弁弁": ("benben", "弁弁"),
    "伊吹萃香": ("suika", "萃香"),
    "依神紫苑": ("shion", "紫苑"),
    "八云紫": ("yukari", "八云紫"),
    "八坂神奈子": ("kanako", "神奈子"),
    "八意永琳": ("eirin", "永琳"),
    "冈崎梦美": ("yumemi", "梦美"),
    "冴月麟": ("rin_satsuki", "冴月麟"),
    "北白河千百合": ("chiyuri", "千百合"),
    "十六夜咲夜": ("sakuya", "咲夜"),
    "博丽灵梦": ("reimu", "灵梦"),
    "卡娜·安娜贝拉尔": ("kana", "卡娜"),
    "古明地恋": ("koishi", "古明地恋"),
    "古明地觉": ("satori", "古明地觉"),
    "四季映姬·夜摩仙那度": ("eiki", "四季映姬"),
    "因幡帝": ("tewi", "因幡帝"),
    "多多良小伞": ("kogasa", "小伞"),
    "大妖精": ("daiyousei", "大妖精"),
    "天弓千亦": ("chimata", "千亦"),
    "夹克子": ("jacketko", "夹克子"),
    "宇佐见堇子": ("sumireko", "堇子"),
    "宇佐见莲子": ("renko", "莲子"),
    "宫出口瑞灵": ("mizuchi", "瑞灵"),
    "射命丸文": ("aya", "射命丸文"),
    "小恶魔": ("koakuma", "小恶魔"),
    "帕秋莉·诺蕾姬": ("patchouli", "帕秋莉"),
    "幻月": ("gengetsu", "幻月"),
    "摩多罗隐岐奈": ("okina", "隐岐奈"),
    "旧作灵梦": ("pc98_reimu", "旧作灵梦"),
    "旧作爱丽丝": ("pc98_alice", "旧作爱丽丝"),
    "朝仓理香子": ("rikako", "理香子"),
    "本居小铃": ("kosuzu", "小铃"),
    "梅蒂欣·梅兰可莉": ("medicine", "梅蒂欣"),
    "梦时空魔理沙": ("pc98_marisa", "梦时空魔理沙"),
    "梦月": ("mugetsu", "梦月"),
    "比那名居天子": ("tenshi", "天子"),
    "永江衣玖": ("iku", "衣玖"),
    "河城荷取": ("nitori", "荷取"),
    "洩矢诹访子": ("suwako", "诹访子"),
    "火焰猫燐": ("orin", "阿燐"),
    "灵乌路空": ("utsuho", "阿空"),
    "爱丽丝·玛格特罗伊德": ("alice", "爱丽丝"),
    "玛艾露贝莉·赫恩": ("maribel", "梅莉"),
    "琪露诺": ("cirno", "琪露诺"),
    "神绮": ("shinki", "神绮"),
    "秋静叶": ("shizuha", "静叶"),
    "秦心": ("kokoro", "秦心"),
    "红美铃": ("meiling", "美铃"),
    "纯狐": ("junko", "纯狐"),
    "纳兹琳": ("nazrin", "纳兹琳"),
    "绵月依姬": ("yorihime", "依姬"),
    "芙兰朵露·斯卡蕾特": ("flandre", "芙兰朵露"),
    "苏我屠自古": ("tojiko", "屠自古"),
    "蓬莱山辉夜": ("kaguya", "辉夜"),
    "蕾米莉亚·斯卡蕾特": ("remilia", "蕾米莉亚"),
    "蕾蒂·霍瓦特洛克": ("letty", "蕾蒂"),
    "藤原妹红": ("mokou", "妹红"),
    "西行寺幽幽子": ("yuyuko", "幽幽子"),
    "赤蛮奇": ("sekibanki", "赤蛮奇"),
    "铃仙·优昙华院·因幡": ("reisen", "铃仙"),
    "键山雏": ("hina", "键山雏"),
    "雾雨魔理沙": ("marisa", "魔理沙"),
    "露米娅": ("rumia", "露米娅"),
    "风见幽香": ("yuuka", "幽香"),
    "鬼人正邪": ("seija", "正邪"),
    "魂魄妖梦": ("youmu", "妖梦"),
    "魅魔": ("mima", "魅魔"),
    "鸟澄珠乌": ("zhuwu", "珠乌"),
}

# Core Haruya series paired two-by-two (min 1, max 2 core versions per pack, <=50 stickers)
CORE_VERSION_ORDER: tuple[str, ...] = (
    "A版",
    "B版",
    "C版",
    "升级DLC01",
    "DLC02",
    "DLC03",
)
CORE_VERSION_SET: frozenset[str] = frozenset(CORE_VERSION_ORDER)

# Canonical ordering for atomic theme / extra packs appended after core versions
THEME_VERSION_ORDER: tuple[str, ...] = (
    "圣诞主题",
    "快餐主题",
    "女仆执事主题",
    "新年主题",
    "地雷系主题",
    "幼儿园主题",
    "游戏社区主题",
    "游戏社区2主题",
    "游戏系列3主题",
    "换装动态",
    "特殊DLC",
    "板牌",
    "仿春也画风_ヤマザナドゥ",
    "其他或单张定制",
)

# Concise theme display labels when combined into multi-version packs
VERSION_SHORT_LABELS: dict[str, str] = {
    "A版": "A版",
    "B版": "B版",
    "C版": "C版",
    "升级DLC01": "DLC01",
    "DLC02": "DLC02",
    "DLC03": "DLC03",
    "幼儿园主题": "幼儿园",
    "新年主题": "新年",
    "快餐主题": "快餐",
    "游戏社区主题": "游戏1",
    "游戏社区2主题": "游戏2",
    "游戏系列3主题": "游戏3",
    "地雷系主题": "地雷系",
    "圣诞主题": "圣诞",
    "女仆执事主题": "女仆",
    "换装动态": "换装",
    "特殊DLC": "特殊DLC",
    "板牌": "板牌",
    "仿春也画风_ヤマザナドゥ": "仿春也",
    "其他或单张定制": "定制",
}

# Version mapping: catalog version -> (title_label, slug)
VERSION_META: dict[str, tuple[str, str]] = {
    "A版": ("A版", "a"),
    "B版": ("B版", "b"),
    "C版": ("C版", "c"),
    "升级DLC01": ("DLC01", "dlc01"),
    "DLC02": ("DLC02", "dlc02"),
    "DLC03": ("DLC03", "dlc03"),
    "幼儿园主题": ("幼儿园主题", "kinder"),
    "新年主题": ("新年主题", "newyear"),
    "快餐主题": ("快餐主题", "fastfood"),
    "游戏社区主题": ("游戏社区主题", "game1"),
    "游戏社区2主题": ("游戏社区2主题", "game2"),
    "游戏系列3主题": ("游戏系列3主题", "game3"),
    "地雷系主题": ("地雷系主题", "jiraikei"),
    "圣诞主题": ("圣诞主题", "xmas"),
    "女仆执事主题": ("女仆执事主题", "maid"),
    "仿春也画风_ヤマザナドゥ": ("仿春也画风", "haruya_style"),
    "其他或单张定制": ("定制番外", "custom"),
}

# Artist fallback slugs (used ONLY when two versionless artists collide on the same character slug)
ARTIST_SLUGS: dict[str, str] = {
    "春也Haruya": "haruya",
    "EmoteLab": "emotelab",
    "可以叫我云大人": "yundaren",
    "柚松屋": "yuzumatsu",
    "猫屋敷梨梨Official": "nekoyashiki",
    "噬云轩": "shiyunxuan",
    "时时今晚吃什么": "shishi",
}

# Explicit form/variant tags recognized from commissioner_name annotations.
# Ordered by specificity: (regex_pattern, display_label, ascii_slug)
EXPLICIT_VARIANT_PATTERNS: tuple[tuple[str, str, str], ...] = (
    (r"黑妖梦", "黑妖梦", "black"),
    (r"月战", "月战", "lunar"),
    (r"白恋", "白恋", "white"),
    (r"天光虚", "天光虚", "tianguangxu"),
    (r"东方恋迷踪|恋迷踪", "恋迷踪", "meizong"),
    (r"乐园", "乐园", "rakuen"),
)

# Signature positive emojis pinned first to serve as friendly animated pack covers.
COVER_SIGNATURE_EMOJIS: tuple[str, ...] = (
    "👋",
    "😊",
    "😄",
    "🥰",
    "❤️",
    "✨",
    "✌️",
    "🫶",
    "🥳",
    "👍",
    "😍",
    "🤗",
    "😆",
    "🤩",
    "👌",
    "👏",
)

# Ordered emotion buckets for coherent in-pack browsing experience.
EMOTION_GROUP_ORDER: dict[str, int] = {
    "正面情绪": 1,
    "动作手势": 2,
    "状态特效": 3,
    "负面吐槽": 4,
    "道具主题": 5,
    "自定义补充": 6,
}

# Fine-grained within-group ordering so cheerful / affectionate / greeting stickers stay near the top.
_COVER_RANK: dict[str, int] = {em: idx for idx, em in enumerate(COVER_SIGNATURE_EMOJIS)}
_EMOJI_PRIORITY_OVERRIDES: dict[str, tuple[int, int]] = {
    # Signature greetings & warmth first
    "👋": (0, 0),
    "😊": (0, 1),
    "😄": (0, 2),
    "🥰": (0, 3),
    "❤️": (0, 4),
    "✨": (0, 5),
    "✌️": (0, 6),
    "🫶": (0, 7),
    "🥳": (0, 8),
    "👍": (0, 9),
    "😍": (0, 10),
    "🤗": (0, 11),
    "😆": (0, 12),
    "🤩": (0, 13),
    "👌": (0, 14),
    "👏": (0, 15),
    # Shy / cute / smug / playful next
    "😳": (1, 0),
    "🥹": (1, 1),
    "🥺": (1, 2),
    "😏": (1, 3),
    "😎": (1, 4),
    "😇": (1, 5),
    "😈": (1, 6),
    "🎵": (1, 7),
    "💃": (1, 8),
    # Interactive gestures & observing
    "🙏": (2, 0),
    "💪": (2, 1),
    "👀": (2, 2),
    "🫣": (2, 3),
    "🤫": (2, 4),
    "👉": (2, 5),
    "🫵": (2, 6),
    "🏃": (2, 7),
    "👊": (2, 8),
    "🖕": (2, 9),
    # Surprise / doubt / awkward
    "😲": (3, 0),
    "🤔": (3, 1),
    "❓": (3, 2),
    "😅": (3, 3),
    "💦": (3, 4),
    "😑": (3, 5),
    "🙄": (3, 6),
    # Sad / scared / angry
    "😭": (4, 0),
    "💔": (4, 1),
    "😱": (4, 2),
    "😨": (4, 3),
    "😵": (4, 4),
    "😤": (4, 5),
    "😠": (4, 6),
    "💢": (4, 7),
    "🔥": (4, 8),
    # Sleep / chill / food / props
    "😴": (5, 0),
    "💤": (5, 1),
    "🍵": (5, 2),
    "🧋": (5, 3),
    "😋": (5, 4),
    "🍔": (5, 5),
    "🍷": (5, 6),
    "🎮": (5, 7),
    "💻": (5, 8),
    "📱": (5, 9),
    "🪧": (5, 10),
    "🏆": (5, 11),
    "💰": (5, 12),
    "🎁": (5, 13),
    "🎄": (5, 14),
    "🧧": (5, 15),
    "🌱": (5, 16),
}

_PAREN_RE = re.compile(r"[（(]([^）)]+)[）)]")


@dataclass(frozen=True)
class VariantInfo:
    """Resolved outfit/form variant for a sticker."""

    label: str  # Empty string means canonical / default form
    slug: str


def _stable_ascii_fallback(prefix: str, text: str) -> str:
    """Deterministic short ASCII fallback for unmapped Unicode names."""
    ascii_part = sanitize_pack_slug(text, fallback="")
    if ascii_part and ascii_part != "p":
        return ascii_part[:20]
    digest = hashlib.sha1(text.encode("utf-8")).hexdigest()[:6]
    return f"{prefix}_{digest}"


def get_character_slug(character_name: str) -> str:
    """Return canonical ASCII slug for a character name."""
    key = character_name.strip()
    if key in CHARACTER_META:
        return CHARACTER_META[key][0]
    return _stable_ascii_fallback("char", key or "unknown")


def get_character_display_name(character_name: str) -> str:
    """Return clean concise display name for Telegram pack title (trims long Western surname after `·`)."""
    key = character_name.strip()
    if not key:
        return "未命名角色"
    if "·" in key:
        return key.split("·", 1)[0].strip() or key
    return key


def get_character_short_keyword(character_name: str) -> str:
    """Return concise Chinese search keyword for a character."""
    key = character_name.strip()
    if key in CHARACTER_META:
        return CHARACTER_META[key][1]
    return get_character_display_name(key)


def get_version_display_and_slug(version: str) -> tuple[str, str]:
    """Return (display_label, ascii_slug) for a single version string."""
    key = version.strip()
    if not key:
        return "", ""
    if key in VERSION_META:
        return VERSION_META[key]
    return key, _stable_ascii_fallback("ver", key)


def is_core_version(version: str) -> bool:
    """Return True if version is one of the 6 core Haruya series (A/B/C/DLC01/DLC02/DLC03)."""
    return version.strip() in CORE_VERSION_SET


def _version_sort_rank(version: str) -> tuple[int, int, str]:
    key = version.strip()
    if key in CORE_VERSION_ORDER:
        return (0, CORE_VERSION_ORDER.index(key), key)
    if key in THEME_VERSION_ORDER:
        return (1, THEME_VERSION_ORDER.index(key), key)
    return (2, 0, key)


def pack_version_bundles(
    version_rows: dict[str, list[dict[str, Any]]],
    *,
    max_per_pack: int = 50,
    max_core_per_pack: int = 2,
) -> list[dict[str, Any]]:
    """Group a single (artist, character, variant)'s versions into Telegram packs.

    Rules (per pack/AGENTS.md):
    - Versionless artist (only ``""`` key): emit one bundle (auto-split into Vol.1/Vol.2 if >50).
    - Core versions (A/B/C/升级DLC01/DLC02/DLC03): pair sequentially two-by-two
      (minimum 1, maximum 2 core versions per pack) while keeping total count <= max_per_pack.
    - Theme / extra versions: append sequentially to the current tail pack if the ENTIRE theme
      fits within ``<= max_per_pack``; otherwise open a new pack so a single theme is NEVER split
      across two packs.
    """
    non_empty = {k.strip(): list(v) for k, v in version_rows.items() if v}
    if not non_empty:
        return []

    # Pure versionless artist
    if list(non_empty.keys()) == [""]:
        return [
            {
                "versions": [""],
                "core_versions": [],
                "theme_versions": [],
                "rows": non_empty[""],
            }
        ]

    core_keys = [v for v in CORE_VERSION_ORDER if v in non_empty]
    theme_keys = sorted(
        [v for v in non_empty if v not in CORE_VERSION_SET],
        key=_version_sort_rank,
    )

    bundles: list[dict[str, Any]] = []

    # 1. Pair core versions (1..max_core_per_pack per pack, <= max_per_pack stickers)
    for ver in core_keys:
        rows = non_empty[ver]
        if (
            bundles
            and len(bundles[-1]["core_versions"]) < max_core_per_pack
            and not bundles[-1]["theme_versions"]
            and len(bundles[-1]["rows"]) + len(rows) <= max_per_pack
        ):
            bundles[-1]["versions"].append(ver)
            bundles[-1]["core_versions"].append(ver)
            bundles[-1]["rows"].extend(rows)
        else:
            bundles.append(
                {
                    "versions": [ver],
                    "core_versions": [ver],
                    "theme_versions": [],
                    "rows": list(rows),
                }
            )

    # 2. Append atomic themes sequentially without ever splitting a single theme across packs
    for ver in theme_keys:
        rows = non_empty[ver]
        if bundles and len(bundles[-1]["rows"]) + len(rows) <= max_per_pack:
            bundles[-1]["versions"].append(ver)
            bundles[-1]["theme_versions"].append(ver)
            bundles[-1]["rows"].extend(rows)
        else:
            bundles.append(
                {
                    "versions": [ver],
                    "core_versions": [],
                    "theme_versions": [ver],
                    "rows": list(rows),
                }
            )

    return bundles


def _format_core_group_display_and_slug(core_versions: list[str]) -> tuple[str, str]:
    if not core_versions:
        return "", ""
    if len(core_versions) == 1:
        return get_version_display_and_slug(core_versions[0])

    labels = [get_version_display_and_slug(v)[0] for v in core_versions]
    slugs = [get_version_display_and_slug(v)[1] for v in core_versions]

    # Compact readable forms: A版+B版 -> A+B版, DLC01+DLC02 -> DLC01+02, B版+DLC01 -> B+DLC01
    if all(lb.endswith("版") for lb in labels):
        disp = "+".join(lb[:-1] for lb in labels) + "版"
    elif all(lb.startswith("DLC") for lb in labels):
        disp = labels[0] + "+" + "+".join(lb[3:] for lb in labels[1:])
    else:
        disp = "+".join(lb[:-1] if lb.endswith("版") else lb for lb in labels)

    if all(s.startswith("dlc") for s in slugs):
        slug = slugs[0] + "_" + "_".join(s[3:] for s in slugs[1:])
    else:
        slug = "_".join(slugs)
    return disp, sanitize_pack_slug(slug)


def format_versions_display_and_slug(
    versions: list[str] | tuple[str, ...] | None,
) -> tuple[str, str]:
    """Return concise (display_label, ascii_slug) for a 1-or-more version bundle."""
    cleaned = [v.strip() for v in (versions or []) if v and v.strip()]
    if not cleaned:
        return "", ""
    if len(cleaned) == 1:
        return get_version_display_and_slug(cleaned[0])

    core_vs = [v for v in cleaned if is_core_version(v)]
    theme_vs = [v for v in cleaned if not is_core_version(v)]

    core_disp, core_slug = _format_core_group_display_and_slug(core_vs)

    theme_disp = ""
    theme_slug = ""
    if theme_vs:
        if len(theme_vs) <= 2:
            short_names = [VERSION_SHORT_LABELS.get(v, get_version_display_and_slug(v)[0]) for v in theme_vs]
            theme_disp = "+".join(short_names)
            theme_slug = "_".join(get_version_display_and_slug(v)[1] for v in theme_vs)
        elif not core_vs:
            theme_disp = "主题合集"
            theme_slug = "themes"
        else:
            theme_disp = f"主题×{len(theme_vs)}"
            theme_slug = "themes"

    disp = "+".join(p for p in (core_disp, theme_disp) if p)
    slug = sanitize_pack_slug("_".join(p for p in (core_slug, theme_slug) if p))
    return disp, slug


def get_artist_slug(artist_name: str) -> str:
    """Return short ASCII artist slug (for collision fallback only)."""
    key = artist_name.strip()
    if key in ARTIST_SLUGS:
        return ARTIST_SLUGS[key]
    return _stable_ascii_fallback("art", key or "artist")


def detect_explicit_variant(commissioner_name: str) -> VariantInfo:
    """Detect explicit outfit/form variant from commissioner metadata."""
    text = (commissioner_name or "").strip()
    if not text:
        return VariantInfo("", "")
    for pattern, label, slug in EXPLICIT_VARIANT_PATTERNS:
        if re.search(pattern, text):
            return VariantInfo(label, slug)
    return VariantInfo("", "")


def resolve_group_variants(
    rows: list[dict[str, Any]],
    *,
    min_secondary_set_size: int = 10,
) -> dict[int, VariantInfo]:
    """Resolve per-sticker variant within a single (artist, character, version) group.

    Rules:
    1. Explicit variant tags (黑妖梦 / 月战 / 白恋 / 天光虚 / 恋迷踪 / 乐园) are always split.
    2. If the remaining non-explicit rows still contain multiple distinct commissioners that
       each own a full sub-set (e.g. >=10 stickers each, like Koishi B版 Reisen 40 + 原设 20,
       or Satori B版 Reisen 20 + Kurumeiji Satori 20), split them cleanly so distinct outfits
       never merge or exceed 50 stickers.
    3. Tiny 1–2 sticker commissioner mismatches (e.g. Cirno DLC02 19+1) stay merged with the
       main set so zero orphan 1-sticker packs are created.
    """
    resolved: dict[int, VariantInfo] = {}
    unassigned: list[dict[str, Any]] = []

    for idx, row in enumerate(rows):
        comm = str(row.get("commissioner_name") or "").strip()
        explicit = detect_explicit_variant(comm)
        if explicit.label:
            resolved[idx] = explicit
        else:
            unassigned.append((idx, comm))

    if not unassigned:
        return resolved

    by_comm: dict[str, list[int]] = {}
    for idx, comm in unassigned:
        by_comm.setdefault(comm, []).append(idx)

    major_comms = [
        (comm, idxs)
        for comm, idxs in sorted(by_comm.items(), key=lambda kv: (-len(kv[1]), kv[0]))
        if len(idxs) >= min_secondary_set_size
    ]

    if len(major_comms) <= 1:
        for idx, _ in unassigned:
            resolved[idx] = VariantInfo("", "")
        return resolved

    # Multiple major commissioner sub-sets coexist in the same (character, version).
    # Largest set keeps canonical default ("", ""); secondary sets get clean distinct labels.
    primary_comm = major_comms[0][0]
    secondary_counter = 2
    comm_variant_map: dict[str, VariantInfo] = {primary_comm: VariantInfo("", "")}
    for comm, _idxs in major_comms[1:]:
        if "原设" in comm:
            comm_variant_map[comm] = VariantInfo("原设", "orig")
        else:
            comm_variant_map[comm] = VariantInfo(f"款{secondary_counter}", f"alt{secondary_counter}")
            secondary_counter += 1

    for idx, comm in unassigned:
        resolved[idx] = comm_variant_map.get(comm, VariantInfo("", ""))
    return resolved


def build_channel_pack_title(
    character_name: str,
    *,
    variant: str = "",
    version: str = "",
    versions: list[str] | tuple[str, ...] | None = None,
    volume_index: int | None = None,
    total_volumes: int = 1,
    channel_tag: str = DEFAULT_CHANNEL_TAG,
) -> str:
    """Build channel-standard <=64 char Telegram sticker pack title: `{角色}[·{形态}] {版本} @muzimi2`."""
    char_disp = get_character_display_name(character_name)
    var_clean = variant.strip()
    if versions:
        ver_disp, _ = format_versions_display_and_slug(versions)
    else:
        ver_disp, _ = get_version_display_and_slug(version)

    head = f"{char_disp}·{var_clean}" if var_clean else char_disp
    parts = [head]
    if ver_disp:
        parts.append(ver_disp)
    if total_volumes > 1 and volume_index is not None:
        parts.append(f"Vol.{volume_index}")

    tag = channel_tag.strip()
    suffix = f" {tag}" if tag else ""
    body = " ".join(parts).strip()

    max_body = TELEGRAM_MAX_PACK_TITLE_LEN - len(suffix)
    if len(body) > max_body:
        body = body[:max_body].rstrip()
    return f"{body}{suffix}"


def build_channel_pack_slug(
    character_name: str,
    *,
    variant_slug: str = "",
    version: str = "",
    versions: list[str] | tuple[str, ...] | None = None,
    artist_name: str = "",
    include_artist: bool = False,
) -> str:
    """Build deterministic ASCII base slug: `{角色英文}[_{形态}][_{版本}]` (artist added only on collision)."""
    parts = [get_character_slug(character_name)]
    if variant_slug.strip():
        parts.append(sanitize_pack_slug(variant_slug))
    if versions:
        _, ver_slug = format_versions_display_and_slug(versions)
    else:
        _, ver_slug = get_version_display_and_slug(version)
    if ver_slug:
        parts.append(ver_slug)
    if include_artist and artist_name.strip():
        parts.append(get_artist_slug(artist_name))
    return sanitize_pack_slug("_".join(p for p in parts if p), fallback="muzimi_pack")


def enrich_keywords_with_character(
    keywords: list[str] | tuple[str, ...] | str | None,
    character_name: str,
) -> list[str]:
    """Append concise character short name to Emoji chat keywords while respecting <=20 terms & <=64 chars."""
    base = normalize_keywords(keywords)
    char_kw = get_character_short_keyword(character_name)
    if not char_kw:
        return base

    # Ensure character keyword is included even if base keywords are close to the 64-char budget.
    if any(k.casefold() == char_kw.casefold() for k in base):
        return base

    candidate = [*base, char_kw]
    merged = normalize_keywords(candidate)
    if any(k.casefold() == char_kw.casefold() for k in merged):
        return merged

    # Trim trailing base terms until char_kw fits comfortably within 64 chars.
    trimmed = list(base)
    while trimmed and sum(len(k) for k in trimmed) + len(char_kw) > 64:
        trimmed.pop()
    return normalize_keywords([*trimmed, char_kw])


def emoji_sort_key(emoji_list: list[str] | tuple[str, ...] | None, sticker_id: int | None = None) -> tuple[int, int, int, str]:
    """Compute emotion-group sort key that pins signature friendly emojis first."""
    ems = normalize_emoji_list(emoji_list, max_count=2)
    primary = ems[0] if ems else ""
    sid = int(sticker_id) if sticker_id is not None else 10**9

    if primary in _EMOJI_PRIORITY_OVERRIDES:
        bucket, sub = _EMOJI_PRIORITY_OVERRIDES[primary]
        return (bucket, sub, sid, primary)

    entry = PALETTE_BY_EMOJI.get(primary)
    if entry is not None:
        grp_rank = EMOTION_GROUP_ORDER.get(entry.group, 6)
        return (grp_rank + 1, 99, sid, primary)

    return (9, 99, sid, primary)


def sort_pack_items_by_emotion(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Return items sorted by Emoji emotion group with a signature positive sticker pinned at order=1."""
    ordered = sorted(
        items,
        key=lambda it: (
            emoji_sort_key(it.get("emoji_list"), it.get("sticker_id")),
            str(it.get("item_key") or ""),
        ),
    )
    result: list[dict[str, Any]] = []
    for idx, it in enumerate(ordered, start=1):
        copied = dict(it)
        copied["order"] = idx
        result.append(copied)
    return result
