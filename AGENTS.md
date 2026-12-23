# AGENTS.md

Global charter for the AI-automated production, asset-management, and Bot-assisted publishing pipeline of the Telegram sticker-sharing channel `https://t.me/muzimi2`. The pipeline automates collection, conversion, tagging, packing, and draft preparation end-to-end; the user only performs final review and one-click/explicit publishing approval.

## Hard Guardrails (Mandatory Inheritance Across All Subdirectories; Strictest Rule Prevails)

### Telegram Publishing & Security Guardrails
- **Human-Approved Publishing Gate**: The dedicated Telegram Bot (via Bot API using an isolated token loaded from environment variables / local `.env`) is authorized to create/manage sticker packs, publish posts to `https://t.me/muzimi2`, and support future bot capabilities. All channel publishing and remote write actions must prepare a reviewable preview/draft and default to `--dry-run`, executing only upon the user's explicit final review and approval (e.g., clicking publish / passing `--execute`). Never publish silently/unattendedly without user approval.
- **Credential Isolation**: Strictly prohibit reading, exporting, printing, logging, copying, or uploading any Telegram login credentials, Bot API tokens, VLM API keys, `.env` values, session files, or cookies.

### AGENTS.md Modification Ban
- **Do Not Arbitrarily Modify `AGENTS.md` Files**: Strictly prohibit modifying, overwriting, deleting, or weakening the root `AGENTS.md` or any subdirectory `AGENTS.md` unless the user explicitly and directly instructs you to edit them in the current request.

## Global Environment & Path Contract

- **Python & Media Tools**: Exclusively use `uv` (Python 3.11, `.venv/`, `uv run ...`; never mix global `pip`/`conda`) and the verified `ffmpeg`/`ffprobe` installation (see `docs/environment.md`).
- **Asset Library Layout**: Store production assets under `library/<work>/<work_minor>/<character>/<artist>/[<version>/]{raw,webm,pack,draft}` (or `library/_collections/<name>/{raw,webm,pack,draft}`), temporary/experimental files under `library/_inbox/`, and the SQLite ledger at `library/catalog.sqlite`.
- **Code & Media Isolation**: Never write media files or model weights into code directories, and never commit `library/` or `models/` to Git.

## Progressive Disclosure Routing

- **Stage hard limits**: `shared/AGENTS.md`, `collect/AGENTS.md`, `convert/AGENTS.md`, `pack/AGENTS.md`, `draft/AGENTS.md`
- **Operational runbooks (load on demand)**: `.agents/skills/` (`sticker-collect`, `sticker-convert-webm`, `sticker-upscale-lab`, `gpu-pipeline-tuning`, `sticker-pack`, `sticker-draft`)
- **Technical decisions & rationale**: `docs/adr/README.md`
- **Local environment & weights**: `docs/environment.md`
