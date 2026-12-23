---
name: sticker-draft
description: >-
  Operational runbook for Stage 4 (Per-Pack Preview Grids, Post Copy Drafts,
  Bot-Assisted Channel Publishing & Catalog Archiving) in draft/. Use when
  building preview_grid.mp4/png and post_draft.md, dry-running or executing
  Telegram channel posts to @muzimi2, or maintaining draft/ and channel_posts.
---

# Stage 4: Preview Grids, Post Copy & Channel Publishing Runbook

Use this skill for all Stage-4 channel draft preparation and publishing workflows in `draft/`.

> **Safety Hard Limits**: Strictly inherit root `AGENTS.md` and `draft/AGENTS.md`. All publishing actions default to `--dry-run` and execute live Bot API calls only upon explicit user approval (`--execute`). Never print, log, or serialize `.env` credentials.

## Core Invariants

1. **Per-Pack Publishing (`--mode per-pack`)**: One Telegram channel post per sticker pack.
2. **Distortion-Free Stratified Preview Grids (`draft/preview_grid.py`)**:
   - Preserve sticker aspect ratios; cap at `≤20` stickers (max 5×4) proportionally stratified across every version/theme in the pack.
   - Render `preview_grid.mp4` (animated default) + `preview_grid.png` (static fallback) into sibling `.../draft/`.
   - **No top header text**—only a single minimal bottom-left credit line (`Telegram @<channel>   Author: <artist>`).
3. **Structured Copy (`draft/post_draft.md` via `draft/post_copy.py`)**:
   - Clearly state character/variant, explicit breakdown of all included versions/themes with per-version counts, total sticker count, author, clickable pack link(s), and search hashtags.
4. **SQLite Archiving & Duplicate Guard (`draft/db.py`)**:
   - Persist draft metadata, media paths, and published message IDs/URLs in `channel_posts` (`library/catalog.sqlite`).
   - Refuse to re-publish already `published` drafts unless `--force` is explicitly passed.

## Standard CLI Workflow

```powershell
# 1. Build preview grids (MP4 + PNG) and post_draft.md for planned/synced packs
uv run python -m draft.publish build --artist 春也Haruya --character 芙兰朵露·斯卡蕾特

# 2. Dry-run validate channel posts (zero Bot API calls)
uv run python -m draft.publish send --artist 春也Haruya --character 芙兰朵露·斯卡蕾特 --dry-run

# 3. Execute live Bot API publishing to @muzimi2 (only after explicit user review & approval)
uv run python -m draft.publish send --artist 春也Haruya --character 芙兰朵露·斯卡蕾特 --execute
```

## Verification Checklist

1. Run `uv run pytest tests/test_draft_pipeline.py` after any code change in `draft/`.
2. Always run `--dry-run` before `--execute` and confirm valid preview grids, caption length, and target channel.
3. Confirm zero secrets appear in `post_draft.md`, `catalog.sqlite`, or console output.
