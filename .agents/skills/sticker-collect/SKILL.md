---
name: sticker-collect
description: >-
  Operational runbook for collecting, downloading, deduplicating, classifying,
  and organizing raw sticker assets into the library taxonomy and SQLite catalog.
  Use when working in collect/, crawling sticker sources, running Haruya template
  classification, managing library/_inbox/ staging, or exporting catalog reports.
---

# Sticker Collection & Classification Runbook

Use this skill for all stage-1 asset ingestion workflows in `collect/` and `shared/catalog.py`.

## Core Contracts

- **Staging & Taxonomy**: Download raw files into `library/_inbox/<source>_staging/` first. Organize deduplicated assets into `library/<work>/<work_minor>/<character>/<artist>/[<version>/]raw/` via `shared.paths.get_classified_paths()` (omit `<version>` when empty; non-classified Haruya falls back to `未分类_待核验`).
- **Deterministic Deduplication**: Compute both `sha256` and 64-bit `dhash` on download, plus dimensions, frame count, and `durations_json`. Run `shared.catalog.recompute_exact_duplicates()` so the lowest `sticker_id` per `sha256` is canonical; keep duplicates out of `raw/` (move to `library/_inbox/touhou_duplicates/` with `status='duplicate_skipped'`).
- **Safe Filenames**: Sanitize all path segments with `shared.paths.sanitize_path_segment()` and name organized files `{sticker_id:05d}_{sanitized_action_desc[:32]}_{sha256[:8]}.gif`.
- **SQLite Concurrency Hygiene**: Always open `library/catalog.sqlite` via `connect_catalog()` (WAL mode + extended `busy_timeout` + transient lock retry). Preserve existing download/classification columns on metadata re-upserts.

## Standard CLI Workflow

```powershell
# 1. Fetch or import source metadata into library/catalog.sqlite
uv run python -m collect.touhou_crawler fetch-metadata --save-json library/_inbox/touhou_meta.json

# 2. Download GIFs into staging and inspect hashes/frames
uv run python -m collect.touhou_crawler download --workers 8

# 3. Classify 春也Haruya template versions (updates catalog.sqlite only; does not move files)
uv run python -m collect.classify_haruya

# 4. Organize deduplicated assets into .../raw/ and prune empty directories
uv run python -m collect.touhou_crawler organize --prune-empty

# 5. Print stats and export CSV index + HTML gallery
uv run python -m collect.touhou_crawler report --csv-out library/touhou_catalog.csv --html-out library/touhou_haruya_review.html
```

## Verification Checklist

1. Run `uv run pytest tests/test_paths.py tests/test_touhou_pipeline.py` after any code change in `collect/` or `shared/`.
2. Confirm zero files marked `is_duplicate = 1` remain inside any `.../raw/` directory.
3. Confirm no raw media or staging artifacts were written outside `library/`.

## References

- Design rationale for multi-level taxonomy and SQLite schema: `docs/adr/0001-library-taxonomy-and-catalog.md`
