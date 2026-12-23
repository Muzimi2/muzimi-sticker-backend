# draft/AGENTS.md

Owns **"Per-Pack Preview Grids, Post Copy Drafts, Bot-Assisted Channel Publishing & Catalog Archiving"**. Scripts and configs only. Inherits all root `AGENTS.md` guardrails (including the human-approved publishing gate, credential isolation, and no arbitrary `AGENTS.md` edits).

## Hard Limits

- **I/O Contract**: Read `.../webm/` and `.../pack/` manifests; write per-pack preview grids (`preview_grid.mp4` animated default + `preview_grid.png` static fallback) and `post_draft.md` to sibling `.../draft/`, and archive draft/published message state in `library/catalog.sqlite` (`channel_posts` table).
- **Human-Approved Publishing**: Publish **one pack per post (`per-pack`)**. Always prepare reviewable previews and drafts first (default `--dry-run`/preview); publish to Telegram via the dedicated Bot API (`sendAnimation` default) only upon the user's explicit final review and one-click/explicit approval (`--execute`).
- **Preview & Copy Spec**:
  - **Preview Grids**: Distortion-free aspect-preserving grid capped at **`≤20` stickers** (max 5×4), proportionally stratified across every included version/theme so each version is represented; **no top header text**—keep only a single minimal bottom-left credit line (`Telegram @<channel>   Author: <artist>`).
  - **Post Copy (`post_draft.md`)**: Must clearly state character/variant, **explicit breakdown of all included versions/themes with per-version counts**, total sticker count, author, clickable pack link(s), and search hashtags.

> Operational workflow & CLI details: load skill `sticker-draft` (`.agents/skills/sticker-draft/SKILL.md`).
