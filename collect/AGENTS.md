# collect/AGENTS.md

Owns **"Asset Collection, Deduplication & Classification"**. Scripts and configs only—never media files. Inherits all root `AGENTS.md` prohibitions (including no arbitrary `AGENTS.md` edits).

## Hard Limits

- **Deduplicate Before Ingestion**: Check SHA-256 + perceptual hash against `library/catalog.sqlite` before writing to `.../raw/`; keep duplicate assets out of `raw/`.
- **Preserve Original Quality**: Only categorize, deduplicate, and slice clips here—never perform final lossy compression.
- **Windows-Safe Naming**: Sanitize all path segments and filenames to avoid invalid characters and collisions.

> Operational workflow & CLI details: load skill `sticker-collect` (`.agents/skills/sticker-collect/SKILL.md`); rationale in `docs/adr/0001-library-taxonomy-and-catalog.md`.
