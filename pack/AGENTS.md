# pack/AGENTS.md

Owns **"Sticker Metadata, Auto-Tagging, Automated Packing & Bot API Pack Sync"** (unified Stage 3 alongside `tagger/`). Scripts and configs only. Inherits all root `AGENTS.md` guardrails (including the human-approved publishing gate, credential isolation, and no arbitrary `AGENTS.md` edits).

## Hard Limits

- **I/O Contract**: Read validated `.webm` files from `.../webm/` (never modify `raw/` or `webm/`); write lightweight `manifest.json` to sibling `.../pack/` (or `.../pack/<variant>/` for multi-variant versions; optional `100×100` static cover only when explicitly requested, defaulting to Telegram's animated first-sticker cover), write the CSV pack index to `library/tg_packs_index.csv`, and persist tagging & upload state to `library/catalog.sqlite`.
- **Telegram Pack Metadata & Grouping**:
  - Strictly `≤50` stickers per standard video pack.
  - **Core Version Pairing (`A版`, `B版`, `C版`, `升级DLC01`, `DLC02`, `DLC03`)**: Pair core versions two-by-two into packs (**minimum 1 version, maximum 2 versions per pack**).
  - **Atomic Theme Appending**: Append theme sticker sets directly after core versions (or group theme sets together) while keeping total count `≤50`—**never split a single theme across two packs** (if adding a whole theme would exceed 50 stickers, place that entire theme into the next pack).
  - **Versionless Artists**: Auto-split into `Vol.1`, `Vol.2`, … only when exceeding 50 stickers.
  - **Per-Sticker Metadata**: `≥1` valid Unicode Emoji (`emoji_list`, 1–20) per sticker; `keywords` `≤20` terms and `≤64` total characters; Bot-managed pack short name must end with `_by_<bot_username>`.
- **Safe Execution & Secret Hygiene**: The dedicated Bot serves sticker-pack management, channel publishing, and extensible future features. Remote write/publish actions default to `--dry-run` and require explicit user approval / `--execute`. Load `TG_BOT_TOKEN`, `TG_OWNER_USER_ID`, and VLM keys strictly from environment variables / gitignored `.env`; never log, print, or serialize secrets into manifests, HTML, or SQLite.

> Operational workflow & CLI details: load skill `sticker-pack` (`.agents/skills/sticker-pack/SKILL.md`); rationale in `docs/adr/0004-*.md`, `docs/adr/0005-*.md`, `docs/adr/0006-*.md`.
