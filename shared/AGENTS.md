# shared/AGENTS.md

Owns **"Cross-Stage Shared Infrastructure"** (`paths`, `catalog`, `env`, `ffmpeg`, `keyframes`, `tg_client`, `emoji`, `verify_env`). Scripts and configs only—never media files or model weights. Inherits all root `AGENTS.md` guardrails (including credential isolation and no arbitrary `AGENTS.md` edits).

## Hard Limits

- **Strict Layer-0 DAG (Zero Reverse Dependencies)**: Modules in `shared/` MUST NEVER import from `collect/`, `convert/`, `tagger/`, `pack/`, or `draft/`.
- **Secret & Bot Hygiene**: `shared/env.py` and `shared/tg_client.py` enforce credential isolation and Telegram Bot API allowlists; never log, print, or serialize secrets.
- **SQLite Concurrency Hygiene**: Always open `library/catalog.sqlite` in WAL mode with timeout/retry via `shared/catalog.py`.
