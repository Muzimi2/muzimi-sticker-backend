---
name: sticker-pack
description: >-
  Operational runbook for unified Stage 3 (Tagging, Automated Packing, CSV Pack
  Index & Bot API Sync) covering both tagger/ and pack/. Use when aligning
  Haruya ground-truth tags, running local/VLM auto-tagging, planning and
  generating pack manifests (pairwise core versions + atomic theme appending),
  exporting the CSV pack index, or dry-running/executing Telegram Bot API
  sticker pack uploads.
---

# Stage 3: Tagging, Automated Packing & Telegram Pack Sync Runbook

Use this skill for all unified Stage-3 workflows spanning `tagger/` (visual Emoji tagging, dataset export, model training/inference) and `pack/` (deterministic pack planning, manifest generation, read-only overview, and scoped Bot API upload/sync).

> **Safety Hard Limits**: Strictly inherit root `AGENTS.md` and `pack/AGENTS.md`. The dedicated Bot handles sticker-pack management, channel publishing (upon user final review), and extensible future features; upload/publish commands default to `--dry-run` and require explicit user approval / `--execute`. Never print, log, or serialize `.env` credentials.

## Core Architecture Invariants (ADR-0004 / 0005 / 0006)

1. **100% CLI-Automated Production Path**:
   - No manual per-pack curation or mandatory per-sticker human review gate (`--require-reviewed` stays off by default).
   - Export a clean CSV index (`library/tg_packs_index.csv`) via `pack.batch_pack overview` to inspect planned/uploaded pack links, counts, and status.
   - Legacy per-stage local HTTP servers have been removed in preparation for a single unified dashboard.
2. **Deterministic Auto-Grouping (`pack/naming.py` & `pack/batch_pack.py`)**:
   - Strictly **one character and one artist per pack**, and `≤50` stickers per pack.
   - **Versioned artists (`春也Haruya`)**:
     - **Core versions (`A版`, `B版`, `C版`, `升级DLC01`, `DLC02`, `DLC03`)**: pair two-by-two into packs (**minimum 1 version, maximum 2 versions per pack**).
     - **Theme packs**: append directly after core versions (or pack themes sequentially) within the `≤50` cap—**never split a single theme across two packs** (if adding a whole theme would exceed 50 stickers, place the entire theme into the next pack).
     - Recognized forms/outfits (e.g., `黑妖梦`, `月战`, `白恋`, `天光虚`, `恋迷踪`, `乐园`) are extracted from `commissioner_name` rules + override table while filtering 1–2 sticker noise.
   - **Versionless artists (`EmoteLab`, `可以叫我云大人`, `柚松屋`, etc.)**: group by `(character, [variant], artist)` and auto-split into `Vol.1 / Vol.2 / ...` when >50 stickers.
3. **Title & Slug Contract**:
   - **Title (≤64 chars)**: `{角色}[·{形态}] {版本} @muzimi2` (versionless split volumes: `{角色}[·{形态}] Vol.N @muzimi2`).
   - **Short Name (≤64 chars, ASCII)**: `{角色英文/罗马音}[_{形态}][_{版本}][_vN]_by_<bot>`. If two versionless artists collide on the same character slug, automatically append `_{artist_slug}` to resolve collision.
4. **Tag Ground Truth & Keyword Policy**:
   - Existing `春也Haruya` stickers prioritize `haruya_template_human` ground truth (restorable from `library/_inbox/emoji_dataset/haruya_clean_labels.jsonl`).
   - New `春也Haruya` stickers auto-tag offline via `--provider local` (`models/tagger/haruya_emoji_v1/`, ~474 MiB VRAM); other artists use their corresponding visual tagger or cloud VLM.
   - `keywords` = static Emoji CN/EN chat words + character short name, strictly normalized to `≤20` terms and `≤64` total characters.
5. **Animated First-Sticker Cover & Emotion-Group Ordering**:
   - Default to **no static thumbnail upload** (`upload_thumbnail=False`; opt-in via `--static-thumbnail`), letting Telegram automatically display sticker #1 as the pack's animated icon.
   - Order items inside each pack by **Emoji emotion group** and automatically pin a signature friendly/positive sticker (`👋 / 😊 / 😄 / 🥰 / ❤️ / ✨ / ✌️ / 🫶 / 🥳 / 👍 / 😍 / 🤗`) to position #1.
6. **Sibling Output Layout & Lightweight Manifests**:
   - Single-variant packs write to sibling `.../pack/manifest.json`; multi-variant versions write to `.../pack/<variant>/manifest.json` (never modifying `raw/` or `webm/`).
   - Batch planning writes lightweight `manifest.json` only.

## Standard CLI Workflow

```powershell
# 1. Align existing Haruya ground-truth tags in catalog.sqlite (restores any overwritten demo tags)
uv run python -m pack.batch_pack restore-haruya-gt

# 2. Plan & generate lightweight manifests (pilot with 1–2 characters first, or full artist)
uv run python -m pack.batch_pack plan --artist 春也Haruya --character 芙兰朵露·斯卡蕾特
uv run python -m pack.batch_pack plan --artist 春也Haruya --character 魂魄妖梦
# Full artist batch (auto-tags any untagged items via --provider local when --auto-tag is enabled):
uv run python -m pack.batch_pack plan --artist 春也Haruya --auto-tag --provider local

# 3. Batch dry-run validation (checks metadata, slug collisions, and ffprobe compliance — zero TG writes)
uv run python -m pack.batch_pack sync --artist 春也Haruya --character 芙兰朵露·斯卡蕾特 --dry-run

# 4. Execute resumable Telegram Bot API upload (only after reviewing dry-run table)
uv run python -m pack.batch_pack sync --artist 春也Haruya --character 芙兰朵露·斯卡蕾特 --execute

# 5. Export CSV pack index (all planned & synced packs, links, status)
uv run python -m pack.batch_pack overview --csv-out library/tg_packs_index.csv
```

## Verification Checklist

1. Run `uv run pytest tests/test_batch_pack.py tests/test_pack_pipeline.py tests/test_tagger_pipeline.py tests/test_tagger_step1.py` after code changes.
2. Always run `--dry-run` before `--execute` and confirm zero slug collisions, zero `ffprobe` errors, and valid `t.me/addstickers/...` previews.
3. Confirm zero secrets appear in `manifest.json`, `library/tg_packs_index.csv`, `catalog.sqlite`, or console output.

## References

- Business architecture & decisions: `docs/adr/0006-pack-business-architecture.md`
- Bot API whitelist & VLM interface: `docs/adr/0004-bot-api-sticker-pack-and-vlm-tagging.md`
- Visual Emoji tagger architecture & metrics: `docs/adr/0005-haruya-visual-emoji-tagger.md`, `docs/emoji_tagger_plan.md`
