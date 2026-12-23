# Backend REST & SSE API Guide (`@muzimi2` Sticker Pipeline)

This document is the integration guide for **Android** and other external clients consuming the pure-backend FastAPI service (`server/`).

The backend exposes the full 5-stage sticker production pipeline (`collect` → `convert` → `tag` → `pack` → `draft`), the **A2 review / rejection / revision loop**, SQLite-persisted async jobs with **Server-Sent Events (SSE)** progress streaming, and **HTTP `Range` (206)** media streaming for animated previews and stickers — while keeping all CLI workflows 100% intact.

V2 adds resumable chunk uploads (`/api/v1/transfers`), explicit local batch workflows (`/api/v1/workflows`), the idea board (`/api/v1/ideas`), permanent publication archives with manual reconciliation (`/api/v1/publications`), one-use preflight approvals (`preflight_id`) and pack sync reconciliation (`/api/v1/packs/{pack_id}/reconcile`). The checked-in OpenAPI snapshot currently contains **50 paths, 53 operations, and 76 schema components**. See [docs/remote-access.md](remote-access.md) for dual-address and FRP HTTPS deployment guidance.

---

## 1. Quickstart

### Install Dependencies & Configure `.env`

```powershell
# 1. Sync Python 3.11 virtual environment (uses uv exclusively)
uv sync

# 2. Create local environment file from template (NEVER commit .env)
Copy-Item .env.example .env

# 3. Edit `.env` with your local Telegram / VLM / Bearer token settings
#    (leave API_BEARER_TOKEN empty only for local loopback 127.0.0.1 testing)
```

### Run the Backend Server

```powershell
# Start FastAPI + Uvicorn (reads BACKEND_HOST / BACKEND_PORT from .env)
uv run python -m server
```

Once running (default `http://127.0.0.1:8000`):

- **Swagger UI (interactive explorer)**: `http://127.0.0.1:8000/docs`
- **ReDoc**: `http://127.0.0.1:8000/redoc`
- **Live OpenAPI 3.1 JSON**: `http://127.0.0.1:8000/openapi.json`
- **Checked-in OpenAPI Spec**: [`docs/openapi.json`](openapi.json)

### Export Static OpenAPI Schema (for Retrofit / Kotlin OpenAPI Generator)

```powershell
uv run python -m server --export-openapi docs/openapi.json
```

Android teams can feed `docs/openapi.json` directly into OpenAPI Generator (`kotlin` + `retrofit2` + `kotlinx_serialization` / `moshi`) to stay in lockstep with backend DTOs.

---

## 2. Authentication, Security & Android Networking

### Fail-Fast Security Guardrail

The backend enforces a strict startup rule in `server/config.py`:

| `BACKEND_HOST` / `API_REMOTE_ENABLED` | Tokens | Behavior |
| :--- | :--- | :--- |
| Loopback (`127.0.0.1`, `localhost`, `::1`), `API_REMOTE_ENABLED=false` | Empty | Starts in **`local-open`** dev mode with a warning. Only accepted for direct loopback requests whose peer is loopback, `Host` is `localhost`/`127.0.0.1`/`[::1]`, and no `Forwarded`/`Via`/`X-Real-IP`/`CF-Connecting-IP`/`X-Forwarded-*` headers are present. **Never valid behind a proxy/tunnel.** |
| Loopback, any `API_REMOTE_ENABLED` | Configured | Starts in **`bearer`** mode; all protected routes require a token. |
| Loopback, `API_REMOTE_ENABLED=true` | Empty or `API_AUTH_MODE=disabled`/`local-open` | **Refuses to start** (`ValueError`): remote-enabled mode requires Bearer even on loopback and rejects wildcard CORS. |
| Non-loopback (`0.0.0.0`, LAN IP, Tailscale IP) | **Empty** | **Refuses to start** (`ValueError`) to prevent accidental unauthenticated exposure. |
| Non-loopback (`0.0.0.0`, LAN IP, Tailscale IP) | Configured | Starts in **`bearer`** mode; constant-time token verification (`hmac.compare_digest`). |

Additional security settings in `server/config.py`:

- `API_DEVICE_TOKENS`: comma-separated `device=token` pairs. Each device gets an independent actor `device:<name>` (used for transfer isolation, preflight approval binding, and audit events). Names/tokens must be unique and must not reuse a legacy token. Legacy `API_BEARER_TOKEN` / `API_BEARER_TOKENS` all map to actor `user`.
- `API_INSTANCE_ID`: non-secret instance identifier matching `[A-Za-z0-9_-]{1,80}` and not equal to any token. Returned by `GET /api/v1/status`; clients pin it during dual-address verification. If omitted, a random identifier is generated at process start.
- `API_AUTH_MODE`: `bearer` is required for remote deployments; `disabled`/`local-open` is rejected on non-loopback hosts and whenever `API_REMOTE_ENABLED=true`. Unknown values fail startup.
- `CORS_ALLOW_ORIGINS`: explicit origins only; `*` is rejected when `API_REMOTE_ENABLED=true`.

Generate strong device tokens locally with a trusted password manager or OS credential store and keep them only in an uncommitted `.env` or protected environment. Do not print secret values to terminals, logs, URLs, or docs.

### Passing the Bearer Token from Android

Every endpoint under `/api/v1/*` **except** `GET /api/v1/health` requires:

```http
Authorization: Bearer <your-token>
```

- Missing or invalid tokens receive `401 Unauthorized` with `WWW-Authenticate: Bearer`.
- **Media playback (`ExoPlayer` / `Media3` / `Coil`)**: `/api/v1/media/*` endpoints also require `Authorization: Bearer <token>`. Attach the header via a shared `OkHttpClient` interceptor (for Retrofit, Coil, and `OkHttpDataSource.Factory` in Media3/ExoPlayer) so token handling is unified and tokens never leak into URL query parameters.

### Recommended Android Connectivity Topologies

1. **Local Development (USB Device or Emulator — Zero Exposure)**
   - Keep `BACKEND_HOST=127.0.0.1`, `BACKEND_PORT=8000`.
   - **Android Emulator**: connect to `http://10.0.2.2:8000`.
   - **Physical Android via USB**: run `adb reverse tcp:8000 tcp:8000`, then connect to `http://127.0.0.1:8000` on the phone.
2. **Private LAN / Tailscale (Recommended for Everyday Mobile Review)**
   - Set `BACKEND_HOST=0.0.0.0` (or your Tailscale interface IP) and a strong `API_BEARER_TOKEN` in `.env`.
   - Connect from Android to `http://<tailscale-ip>:8000` (Tailscale encrypts traffic end-to-end with WireGuard).
3. **Public HTTPS via Reverse Proxy / user-owned FRP HTTPS relay (Caddy / Nginx / Cloudflare Tunnel / Tailscale Serve / FRP)**
   - Keep `BACKEND_HOST=127.0.0.1`, set `API_REMOTE_ENABLED=true`, `API_AUTH_MODE=bearer`, a stable `API_INSTANCE_ID`, and per-device `API_DEVICE_TOKENS`; keep `TRUST_PROXY_HEADERS=true`.
   - Terminate TLS at the reverse proxy/HTTPS relay and proxy only to `http://127.0.0.1:8000`. Never expose local-open mode or the FastAPI docs/openapi endpoints publicly without proxy-side restrictions.
   - **Important for SSE**: disable proxy buffering on `/api/v1/jobs/*/events` (e.g., `proxy_buffering off;` in Nginx) so progress events stream in real time. Preserve `Authorization`, `Last-Event-ID`, path prefixes, and do not redirect configured URLs.
   - The client supports a **dual-address profile**: a loopback/private primary URL plus an optional HTTPS remote URL with a separate token per URL. On save/test both `/api/v1/health` and authenticated `/api/v1/status` must succeed and return the same `instance_id`; see [docs/remote-access.md](remote-access.md) for the complete safe deployment and snapshot checklist.

### Human-Approved Publishing Gate (Remote Writes)

All endpoints that mutate Telegram state (`POST /api/v1/drafts/{draft_key}/publish` and `POST /api/v1/packs/{pack_id}/sync`) enforce a **two-key safety gate**:

- Default body is `execute: false, confirm: false` → **dry-run only** (zero Telegram write API calls).
- Passing `execute: true` with `confirm: false` (or `execute=false, confirm=true`) returns **`400 Bad Request`**.
- Only an explicit `execute: true` **AND** `confirm: true` invokes live Telegram Bot API write methods.
- A valid dry-run issues a **one-use `preflight_id`** bound to the operation kind, target, caller actor (`user` or `device:<name>`), content fingerprint, and a **300-second TTL**. The confirmed execute must send that same `preflight_id` from the same actor with unchanged content/options; missing, expired, changed, or reused preflights return **`409 Conflict`** and require a fresh dry-run.
- If the Telegram result is uncertain (timeout, lost response, crash), the server records `status="uncertain"` and locks automatic retry. Verify the remote state manually, then call the corresponding reconcile endpoint (`/api/v1/publications/{publication_id}/reconcile` or `/api/v1/packs/{pack_id}/reconcile`). Neither reconcile endpoint performs a new Telegram write.

### GPU Mutex & Concurrency Notes

- Heavy GPU workloads (`POST /api/v1/pipeline/convert` with `upscale != "none"`, local `tag` / `pack/plan --auto-tag`) are tagged `requires_gpu=true` and strictly serialized on a single-worker GPU queue to protect the local RTX 4060 (8 GB VRAM / Windows WDDM).
- Poll or observe `gpu_busy` via `GET /api/v1/status` to show GPU queue state in the Android UI.
- All SQLite mutations are serialized through WAL mode (`busy_timeout=30000`) + process-wide write lock.

---

## 3. Draft Review State Machine

```mermaid
stateDiagram-v2
    [*] --> draft: build_channel_drafts()
    draft --> pending_review: POST /submit
    pending_review --> rejected: POST /reject (auto_revise=false)
    pending_review --> revising: POST /reject (auto_revise=true)
    rejected --> revising: POST /revise-copy or /rebuild-preview
    rejected --> pending_review: PUT /copy or POST /submit
    revising --> pending_review: Revision / rebuild complete
    pending_review --> published: POST /publish (execute=true, confirm=true)
    draft --> published: POST /publish (execute=true, confirm=true)
    pending_review --> failed: Telegram API error
    failed --> pending_review: Retry / submit
```

- **Stale Protection (`is_stale`)**: Editing pack items, tags, order, or title via `PATCH /api/v1/packs/{pack_id}/items` automatically marks dependent drafts with `is_stale = true` and records a `stale_marked` event in `review_events`.
- Live `POST /api/v1/drafts/{draft_key}/publish` blocks stale or already-published drafts unless `force: true` is explicitly supplied. Rebuilding the preview (`POST /rebuild-preview` or `POST /pipeline/draft/build`) clears `is_stale`.

---

## 4. Complete Endpoint Reference (`/api/v1`)

> Exact field types, validation rules, and enum literals are defined in `server/schemas.py` and exported to [`docs/openapi.json`](openapi.json).

### 4.1 Health & System Status

| Method | Path | Auth | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/api/v1/health` | Public | Lightweight liveness probe (`{"status": "ok", "service": ..., "version": "0.1.0"}`). |
| `GET` | `/api/v1/status` | Bearer | SQLite entity counts (`counts`), `active_jobs`, `queued_jobs`, `gpu_busy`, `auth_mode`, `instance_id`, `bot_configured`, `llm_configured` (**never returns secrets**). Clients use `instance_id` to confirm that primary and remote addresses point to the same service instance. |
| `GET` | `/openapi.json` | Public | Live OpenAPI 3.1 schema. |

---

### 4.2 Drafts, Review, Revision & Publishing

| Method | Path | Description |
| :--- | :--- | :--- |
| `GET` | `/api/v1/drafts` | List drafts. Filters: `artist`, `character`, `status`, `is_stale`, `limit`, `offset`. |
| `GET` | `/api/v1/drafts/{draft_key}` | Full draft detail: metadata, current Telegram HTML copy, version breakdown, media URLs (`preview_grid.mp4`, `preview_grid.png`, `post_draft.md`), `preview_config`, linked packs, recent events & revisions. |
| `POST` | `/api/v1/drafts/{draft_key}/submit` | Transition `draft` or `rejected` → `pending_review` and append a `submitted` review event. Optional body: `{note=""}`. |
| `POST` | `/api/v1/drafts/{draft_key}/reject` | Reject a draft with structured feedback. Body: `{feedback, scope="copy", auto_revise=false, preview_config?}` where `scope` ∈ `copy \| preview \| pack_items \| tags \| full`. Logs `review_events`, sets `rejected` (or `revising` when `auto_revise=true`), and optionally triggers copy/preview revision. |
| `PUT` | `/api/v1/drafts/{draft_key}/copy` | Manually edit Telegram HTML copy. Body: `{telegram_html, note=""}`. Validates allowed Telegram HTML tags, tag balance, and `≤ 1024` char media caption warning / `≤ 4096` hard limit (returns `400` on invalid HTML); updates `post_draft.md`, snapshots `draft_revisions`, and logs `copy_edited`. |
| `POST` | `/api/v1/drafts/{draft_key}/revise-copy` | AI-assisted copy revision from reviewer feedback. Body: `{feedback, provider?, model?, apply=true}`. Returns `original_html`, `proposed_html`, `diff_summary`, `model_used`, and `warnings`; if `apply=true`, writes `post_draft.md` and saves a new `draft_revisions` snapshot. |
| `POST` | `/api/v1/drafts/{draft_key}/rebuild-preview` | Re-render animated MP4 + static PNG preview grids with custom parameters. Body: `{max_tiles?, fps?, duration_s?, pinned_item_keys?, excluded_item_keys?, with_animated=true}`. Persists `preview_config_json` and enqueues an async `draft/rebuild_preview` job (`202 Accepted` `{job_id, status, stage, action, requires_gpu}`). |
| `GET` | `/api/v1/drafts/{draft_key}/revisions` | List versioned `draft_revisions` snapshots (newest first). |
| `GET` | `/api/v1/drafts/{draft_key}/events` | List immutable `review_events` audit trail for this draft. |
| `POST` | `/api/v1/drafts/{draft_key}/revisions/{revision_id}/restore` | Restore a previous snapshot from `draft_revisions` back into `post_draft.md` and record a `revision_restored` event. |
| `POST` | `/api/v1/drafts/{draft_key}/publish` | Dry-run validate or publish draft to Telegram channel (`200 OK`). Body: `{execute=false, confirm=false, preflight_id?, media_type="animated", channel_id?, disable_notification=false, force=false}` (strict DTO; extra fields rejected). Dry-run validates the draft/status/stale flag/target channel/copy/media/manifest snapshot and, when valid, returns a one-use `preflight_id` (300 s TTL, bound to actor + content fingerprint). Live execute requires `execute=true`, `confirm=true`, and that `preflight_id` from the same actor; stale or already-published drafts return `409 Conflict` unless `force=true`. A definite Telegram rejection returns `status="failed"`; timeout/lost response returns `status="uncertain"`, `executed=false`, and `publication_id` for manual reconciliation. On success archives message IDs and a permanent publication snapshot. |
| `POST` | `/api/v1/drafts/{draft_key}/template-preview` | **Read-only** server-locked template preview (never saves, never enqueues, never publishes). Body: `{template="standard"\|"minimal"\|"collection", mode="strict"\|"polish", feedback="", provider?, model?}`. Returns `original_html`, `proposed_html`, `current_revision_id`, `template`, `mode`, `locked_fields`, `diff_summary`, `model_used`, `warnings`. `strict` (default) makes zero model calls; `polish` uses a dedicated single-paragraph adapter backed by the existing LLM provider (`revise_copy_with_llm` keeps its whole-post behavior unchanged) to produce one escaped plain-text paragraph while all locked fields are re-rendered server-side. Polish output with line breaks, links/URLs, `@` mentions, `#` hashtags, numbers/quantities, over-length text, whole-post markers, or duplicated locked fields is rejected with `422` and never included. Missing real metadata (character, artist, per-version counts, total, clickable pack links, hashtags) or any missing/corrupt manifest returns `422` and is never fabricated. Version counts match the review service, with unversioned stickers counted under `默认版`. To persist the reviewed text, the client sends the exact `proposed_html` via `PUT /copy` after confirming `current_revision_id`. |

#### Template Preview Locked Fields (`POST /api/v1/drafts/{draft_key}/template-preview`)

- `locked_fields`: `{character_name, artist_name, total_stickers, version_counts: {version: count}, pack_links: [url], hashtags: [tag]}` — derived exclusively from draft metadata/manifests (counts consistent with `review_service`; unversioned stickers use `默认版`). Any missing/invalid value or missing/unreadable manifest returns `422 Unprocessable Entity` listing missing fields; the service never invents values.
- `strict` mode never invokes LLM/VLM adapters. `polish` calls the standalone single-paragraph adapter, accepts only one bounded plain-text paragraph (no links, `@`, `#tags`, quantities, or whole-post content), escapes it into the template, and re-verifies every locked field in the resulting HTML.
- This endpoint performs no database/file writes and records no events or revisions; `current_revision_id` lets the client detect concurrent edits before saving via `PUT /copy`.

---

### 4.3 Packs, Stickers & Tags

| Method | Path | Description |
| :--- | :--- | :--- |
| `GET` | `/api/v1/packs` | List sticker packs merged with remote `tg_packs` state. Filters: `artist`, `character`, `status`. |
| `GET` | `/api/v1/packs/{pack_id}` | Pack detail (lookup by `base_slug` or Telegram `short_name`): manifest metadata, ordered items with sticker media URLs, emoji/keywords, and remote `tg_packs` / `tg_pack_items` sync state. |
| `PATCH` | `/api/v1/packs/{pack_id}/items` | Edit pack title, cover sticker, item order, emoji lists, search keywords, captions, `reviewed`, or `excluded` flags. Body: `{title?, cover_item_key?, items: [{item_key, order?, emoji_list?, keywords?, caption?, reviewed?, excluded?}]}`. Persists edits to manifest + SQLite and marks dependent `channel_posts.is_stale = 1`. |
| `POST` | `/api/v1/packs/{pack_id}/sync` | Validate or sync pack to Telegram Bot API (including remote title & sticker position reconciliation when `sync_updates=true`). Body: `{execute=false, confirm=false, preflight_id?, sync_updates=true, upload_thumbnail=false, require_reviewed=false, skip_ffprobe=false}` (strict DTO; extra fields rejected). Returns `200 OK` (`PackSyncResponse`): dry-run validates synchronously (`job=null`) and returns a one-use actor/fingerprint-bound `preflight_id` when valid; live execute requires both flags and that `preflight_id`, then enqueues an async `pack/sync_packs` job returned in `job`. If the job outcome is uncertain, the pack approval locks until manual reconciliation. |
| `POST` | `/api/v1/packs/{pack_id}/reconcile` | Record manual remote verification of an uncertain pack sync without re-running Telegram writes. Strict body `{confirm: true, checked: true}` (`400` if not both true; `409` if this pack has no uncertain sync). Appends a `sync_reconciled` event and clears the uncertain approval. |
| `GET` | `/api/v1/packs/export/csv` | Download pack index as `text/csv` (titles, short names, links, status, item counts). Optional filters: `?artist=&character=`. |
| `GET` | `/api/v1/stickers` | Paginated sticker catalog browser. Filters: `artist`, `character`, `version`, `reviewed`, `limit`, `offset`. |
| `PATCH` | `/api/v1/stickers/{item_key}/tags` | Update `emoji_list`, `keywords`, `caption`, `reviewed`, and/or `excluded` for a single sticker in `sticker_tags`. |

---

### 4.4 5-Stage Pipeline Triggers & Async Jobs (REST + SSE)

Async pipeline triggers return **`202 Accepted`** with a `JobAcceptedResponse` (`job_id`, `status`, `stage`, `action`, `requires_gpu`). Direct file upload (`POST /api/v1/pipeline/collect/upload`) validates, deduplicates, and ingests synchronously (`200 OK` `CollectUploadResponse`), with optional immediate Stage 2 conversion handoff (`auto_convert=true` → `convert_job`).

| Method | Path | GPU Lock | Body / Parameters |
| :--- | :--- | :--- | :--- |
| `POST` | `/api/v1/pipeline/collect/upload` | If `auto_convert=true` & `upscale != "none"` | **`multipart/form-data`** (`200 OK` `CollectUploadResponse`): `files` (one or more `.gif`, `.webp`, `.png`, `.jpg`, `.jpeg`, `.apng`, or `.zip` bundles; max **50 MiB/file**, returns `413` if exceeded, `400` if empty), plus form fields `artist="manual"`, `character="general"`, `work="custom"`, `work_minor="uploads"`, `work_major="custom"`, `version=""`, `collection_name?` (routes to `library/_collections/<name>/raw/` instead of taxonomy path), `keep_duplicates=false`, `auto_convert=false`, `upscale="none"`, `antiflicker="none"`. Enforces Pillow verification, zip-slip / symlink / `__MACOSX` protection, per-item failure isolation, and SHA-256 + dHash deduplication (`organized` / `duplicate_skipped` / `failed`). Each accepted item includes `sticker_id` and `media_url` (`/api/v1/media/stickers/{sticker_id}?kind=raw`); when `auto_convert=true` and `sticker_ids` is non-empty, immediately enqueues `convert` and attaches `convert_job`. |
| `POST` | `/api/v1/pipeline/collect/{action}` | No | `action` ∈ `fetch-metadata \| download \| organize \| classify-haruya`; body: `{artist?, character?, limit?, force=false, dry_run=false, extra_args?}`. |
| `POST` | `/api/v1/pipeline/convert` | If `upscale != "none"` | `{artist?, character?, versions?, exclude_versions?, sticker_ids?, upscale="none", antiflicker="none", alpha_mode="lanczos", workers=4, cpu_used=2, force=false, retry_failed=false, dry_run=false}` |
| `POST` | `/api/v1/pipeline/tag` | If `action=="tag"` & `provider=="local"` | `{action="tag"\|"restore-haruya-gt", provider="local", model?, artist?, character?, versions?, force=false, retag_unreviewed=false}` |
| `POST` | `/api/v1/pipeline/pack/plan` | If `auto_tag` & `provider=="local"` | `{artist?, character?, versions?, work_minor?, auto_tag=false, provider="local", clean_stale=false, dry_run=false}` |
| `POST` | `/api/v1/pipeline/draft/build` | No | `{artist?, character?, versions?, mode="per-pack", max_tiles=20, with_animated=true, animated_fps=15, animated_duration_s=3.0, clean_stale=false, dry_run=false}` |

#### Job Inspection, Cancellation & SSE Progress Stream

| Method | Path | Description |
| :--- | :--- | :--- |
| `GET` | `/api/v1/jobs` | List recent jobs. Filters: `stage`, `status`, `limit=50`. |
| `GET` | `/api/v1/jobs/{job_id}` | Get current job status, progress counters, `result`, or `error_msg`. |
| `GET` | `/api/v1/jobs/{job_id}/events` | **Server-Sent Events (`text/event-stream`)**. Supports both `Last-Event-ID` header and `?last_event_id=<int>` query param for lossless replay after mobile network reconnects; emits `status`, `progress`, `log`, `result`, `error` events + `15s` keepalive comments, and closes cleanly once the job reaches a terminal state (`succeeded`, `failed`, `cancelled`). |
| `POST` | `/api/v1/jobs/{job_id}/cancel` | Cooperatively cancel a `queued` or `running` job. |

> On server restart, any previously `queued` or `running` jobs are automatically marked `failed` (`"interrupted by server restart"`) so clients never hang on ghost jobs.

---

### 4.5 Safe Media Streaming (HTTP Range 206)

Media routes resolve files exclusively via SQLite IDs/keys and enforce strict `LIBRARY_ROOT` containment (rejecting path traversal, symlinks outside library, and `_inbox/`). **Raw filesystem paths are never accepted in URLs.**

| Method | Path | Headers & Behavior |
| :--- | :--- | :--- |
| `GET` | `/api/v1/media/drafts/{draft_key}/{asset}` | `asset` ∈ `preview_grid.mp4 \| preview_grid.png \| post_draft.md`. Supports `Accept-Ranges: bytes`, `Range: bytes=start-end` → `206 Partial Content`, `ETag`, and `416 Range Not Satisfiable`. Optional `?thumb=320` or `?thumb=640` on `preview_grid.mp4` / `preview_grid.png` returns a bounded static thumbnail; `post_draft.md` is not thumbnailable (`415`). Ideal for Android `ExoPlayer` / `Media3` seeking and looping. |
| `GET` | `/api/v1/media/stickers/{sticker_id}` | Query `?kind=webm\|raw\|keyframe` (default `webm`), optionally combined with `&thumb=320\|640`, e.g. `?kind=keyframe&thumb=320`. Supports HTTP `Range` streaming and `ETag` caching for sticker grid thumbnails and preview players. |
| `GET` | `/api/v1/publications/{publication_id}/media/{index}` | Immutable archived publication media snapshot. Same `Range`/`ETag` behavior; the file hash is verified against the publication ledger (`404` if missing/changed). Archived media is immutable and has no `thumb` variant. |

**Optional thumbnails (`thumb=320|640`)**: accepted only by the two `/api/v1/media/*` routes above. The server returns a static single-frame thumbnail whose longest side is at most the requested `320` or `640` pixels (aspect preserved, never upscaled) from PNG/JPG/JPEG/WebP/GIF/APNG images or the first frame of MP4/WebM video. Opaque frames are encoded as `image/jpeg`; frames with retained transparency are encoded as `image/png`. Thumbnail responses support `ETag` / `If-None-Match` (`304`), `Range` (`206` / `416`), `Accept-Ranges: bytes`, `Cache-Control: private, max-age=300`, and `Vary: Authorization`. Other `thumb` values or failed decoding return `422`; unsupported media such as `post_draft.md` or unavailable video tooling return `415`; oversized source, dimensions, or output return `413`. Without `thumb`, original file streaming and its `ETag`/`Range` behavior are unchanged.

---

### 4.6 Analytics Import, Query & Read-Only Suggestions (Extension B)

> **Contract A + B note**: these three authenticated operations are an additive extension to the checked-in Contract A baseline. Existing endpoints remain backward compatible. The static `docs/openapi.json` must be re-exported by the maintainer with `uv run python -m server --export-openapi docs/openapi.json`; never hand-edit it.

All `/api/v1/analytics/*` routes use the global `require_auth` dependency, matching all other protected routes: on LAN/non-loopback bindings (and whenever a Bearer token is configured) they require `Authorization: Bearer <token>` (`401` otherwise). The only exception is the existing restricted loopback `local-open` dev mode (`127.0.0.1`/`localhost`/`::1` with no token configured). They operate only on **user-owned sanitized aggregate snapshots** stored in `catalog.sqlite` (`analytics_snapshots`). The backend performs **no automatic scraping**, accepts **no identity-level records**, and reads **no arbitrary files**. Every request body is strict (`extra` fields are rejected with `422`), including attempts to pass raw SQL or identity fields.

#### Allowed Domain Values

| Field | Allowed values |
| :--- | :--- |
| `source` | `manual_import` \| `user_export` \| `mock_fixture` (any other value → `422`) |
| `entity_type` | `channel` \| `pack` \| `sticker` |
| `entity_key` | Stable association key, `1–128` chars matching `^[A-Za-z0-9_@.:-]+$` (e.g. `@muzimi2`, pack short name, sticker stable ID). |
| `semantics` | `cumulative` (lifetime total as of `captured_at_utc`; windows must be absent) \| `interval` (windowed total; `window_start_utc < window_end_utc` required) |
| Time fields | Explicit UTC only (`Z` or `+00:00`; naive timestamps and non-UTC offsets → `422`), normalized to `YYYY-MM-DDTHH:MM:SSZ`. |
| `metrics` | Non-negative JSON integers only (booleans, floats, strings, negatives → `422`). Unknown metric names for the entity type → `422`. Omitted/`null` metrics are stored and returned as missing (`null` + `missing_metrics`), never zero-filled. |

Allowed metrics by entity type:

- `channel`: `subscribers`, `views`, `reactions`, `shares`
- `pack`: `views`, `installs`, `sends`, `shares`
- `sticker`: `views`, `sends`, `shares`

#### `POST /api/v1/analytics/import`

Transactional batch import of `1–1000` snapshots: `{snapshots: [AnalyticsSnapshotInput]}` where each item is `{source, entity_type, entity_key, semantics, captured_at_utc, window_start_utc?, window_end_utc?, metrics}`. Returns `200 OK` with `{ok, imported_count, duplicate_count, items: [{index, status: "imported"|"duplicate", snapshot_id, source, entity_type, entity_key, content_hash}]}`.

- **Dedupe & conflict**: snapshot identity is `(source, entity_type, entity_key, semantics, captured_at_utc, window_start_utc, window_end_utc)`. Identical re-import (same canonical `content_hash`) is idempotent and reported as `duplicate`. Same identity with different values (including within one batch) returns `409 Conflict`; the whole transaction rolls back with zero partial writes.
- **History**: distinct captured times / windows are preserved as separate historical snapshots.
- **Migration**: additive `CREATE TABLE IF NOT EXISTS` plus additive column backfill (`content_hash`, `imported_at`, window/semantics defaults) keeps pre-existing analytics rows readable.

#### `GET /api/v1/analytics`

Read-only query. Optional filters: `entity_type`, `entity_key`, `source`, `semantics`, `from_utc`, `to_utc` (on `captured_at_utc`, UTC), `limit` (`1–500`, default `100`), `offset`. Returns `{generated_at_utc, items, total, limit, offset, entities, suggestions}`:

- `items`: matching snapshots newest-first with all allowed metrics for the entity type (`null` when missing), `missing_metrics`, `content_hash`, and UTC times.
- `entities`: per `(entity_type, entity_key)` aggregate with `sources`, `snapshot_ids`, `snapshot_count`, `latest_cumulative`, `latest_interval`, `latest_metrics`, `missing_metrics`, and `latest_captured_at_utc`. `interval_totals` sums each metric only when **every** interval snapshot in scope provides it; otherwise that metric stays `null` (never a partial/false zero).
- `suggestions`: deterministic, auditable **rule-based** suggestions only, each with `origin: "rule"`, non-empty `evidence_ids`, `read_only: true`, `applied: false`.

#### `POST /api/v1/analytics/suggest`

Read-only suggestion endpoint; never writes DB state, never changes ordering, covers, or publish state. Body: `{use_ai=false, entity_type?, entity_key?, source?}`.

- Default `use_ai=false` → deterministic rule suggestions only (`mode="rules"`, `model_used="none"`, zero model calls).
- `use_ai=true` is an explicit user action. If no matching aggregate source exists, the model is **not called** (`ai_status="skipped_no_source"`). If no model is configured, the response explicitly reports `ai_status="unavailable_not_configured"` and returns rule suggestions — it never claims AI output.
- When configured, the model receives only aggregated values, entity keys, and the allowed evidence ID list (`entity:<type>:<key>`, `snapshot:<id>`, `metric:<type>:<key>:<metric>`) — never raw records, credentials, files, or a SQL capability. Model output must be JSON suggestions with non-empty `evidence_ids` strictly inside the allowed set; any out-of-bounds/empty evidence rejects the AI output (`ai_status="rejected_out_of_bounds"`), model errors report `ai_status="failed"`, and both fall back to verifiable rule suggestions without leaking invalid suggestions or secrets.
- Successful AI suggestions carry `origin: "ai"` alongside retained `origin: "rule"` items, each with `evidence_ids`, `read_only: true`, `applied: false`. Top-level `mode`, `ai_requested`, `ai_used`, `ai_status`, `model_used`, `message`, and `warnings` distinguish rules from AI.

---

### 4.7 Approval Preflight Ledger & Reconciliation (V2)

Remote write operations are tracked in `remote_approvals` and `publications`:

- **Dry-run / preflight**: `POST /api/v1/drafts/{draft_key}/publish` and `POST /api/v1/packs/{pack_id}/sync` with `execute=false, confirm=false` validate the current snapshot. A valid dry-run returns a `preflight_id`; the approval row stores `kind`, target, actor, content fingerprint, and `expires_at` (`300` seconds).
- **Fingerprint contents**:
  - Publish: draft row/status/stale state, target channel, caption HTML, manifest digests, archived media hashes, `media_type`, `disable_notification`, `force`.
  - Pack sync: manifest path + digest, active WebM hashes, current remote `tg_packs`/`tg_pack_items` state, sync options, and owner configuration.
- **Execute**: requires both flags plus the same `preflight_id` from the same actor while unexpired and unchanged. Preflight is consumed atomically once; a mismatch/expiry/reuse returns `409`.
- **Client-side snapshot check**: before confirm, the official client re-fetches the draft or pack detail and compares revision/updated time/copy/stale/media or pack item fingerprint; changes invalidate the confirmation and require a new dry-run.
- **Uncertain outcomes**: a publish timeout/lost response records a `publications` row with `status="uncertain"` and a `publication_id`; a sync job that cannot prove whether Telegram wrote also leaves the approval `uncertain`. The client locks duplicate sends. Manual verification uses:
  - `POST /api/v1/publications/{publication_id}/reconcile`: strict `{confirm: true, published: bool, message_ids: int[]}`; `published=true` requires 1–10 positive unique message IDs, `published=false` requires an empty list; `400` unless `confirm=true`; `409` if not uncertain.
  - `POST /api/v1/packs/{pack_id}/reconcile`: strict `{confirm: true, checked: true}`; `400` unless both true; `409` if no uncertain sync.
  - Reconciliation only records the human decision (and marks the draft published on the publication path); it never re-sends Telegram requests.
- **Startup recovery**: approvals in `sending` become `uncertain`; `queued`/`ready` approvals are deleted; leftover `queued`/`running` jobs are marked failed (`interrupted by server restart`).

### 4.8 Resumable Transfers (V2, `/api/v1/transfers`)

Authenticated, actor-private, low-bandwidth chunk uploads. This is separate from legacy multipart `POST /api/v1/pipeline/collect/upload`; transfer options do **not** include `auto_convert` or GPU settings.

| Method | Path | Body / Query | Behavior |
| :--- | :--- | :--- | :--- |
| `POST` | `/api/v1/transfers` | `{files: [{filename, size, sha256}], options: {...}}` | Create a staging transfer. `1–500` files, `size > 0`, per-file default `≤ 50 MiB`, batch default `≤ 100 MiB`, `sha256` must be 64 lowercase hex chars. Returns `{transfer_id, chunk_bytes, offsets}`. `413` for size/batch limits. |
| `GET` | `/api/v1/transfers/{transfer_id}` | — | Return `{transfer_id, chunk_bytes, offsets, complete}`; `404` if unknown or not owned by caller's actor; `410` if expired. |
| `PUT` | `/api/v1/transfers/{transfer_id}/files/{index}` | `?offset=<int>` + **raw request body** (not multipart) | Append one chunk. Empty or `> chunk_bytes` → `413`; out-of-range index → `404`; completed transfer → `409`; oversize append → `413`. If `offset` does not equal the server's current size, returns `200 {offset: current, accepted: 0}` so the client resyncs and resumes. |
| `POST` | `/api/v1/transfers/{transfer_id}/complete` | — | Verify all declared sizes and SHA-256 (`409` incomplete, `422` mismatch) and ingest into the manual library ledger. Idempotent after a completed state is saved. Returns the same shape as `CollectUploadResponse`. |
| `DELETE` | `/api/v1/transfers/{transfer_id}` | — | Delete staging files; `204`. `404` if not found/owned, `410` if expired. |

Transfer details and limits:

- Default `chunk_bytes` is `256 KiB` (configurable within `16 KiB–4 MiB`), TTL is `24 hours`; staging lives under `library/_inbox/.transfers/<sha256(actor)>/<transfer_id>/` and is not served by media routes.
- `options` supports the legacy manual-ingest fields: `artist="manual"`, `character="general"`, `work="custom"`, `work_minor="uploads"`, `work_major="custom"`, `version=""`, `collection_name?`, `keep_duplicates=false`.
- **Actor isolation**: ownership is the token actor (`device:<name>` for `API_DEVICE_TOKENS`, or `user` for legacy tokens). A different token/device gets `404`. If a primary and remote address use different tokens, they are different actors: a transfer's chunks must be resumed on the original address/token that created it; switching to the other address/token cannot resume it. To switch, create a new transfer on the new route and restart from offset 0.
- **Resume limits**: server offsets are authoritative and chunks are fsynced per append, but a transfer expires after the TTL (`410`) and is deleted; client never auto-retries failed chunk requests (it pauses with durable offsets and waits for explicit continuation). Server restart keeps unexpired staging files but does not resume any upload automatically.
- `complete` is idempotent only once the completed result has been persisted in `state.json`. If the response is lost, retry `complete`; if the server crashes mid-ingestion, already written local files/catalog rows are not transactionally rolled back and dedupe rules apply on retry.

### 4.9 Workflow Batches (V2, `/api/v1/workflows`)

Resumable **local-only** orchestration for explicitly selected uploaded stickers: convert → rule/heuristic grouping → local manifests → local drafts in `channel_posts`. It never syncs a pack or publishes to Telegram.

| Method | Path | Request | Response / Notes |
| :--- | :--- | :--- | :--- |
| `POST` | `/api/v1/workflows` | `{sticker_ids: [int], upscale?: "none", antiflicker?: "none", idea_id?: string}` | `202 Accepted` with the workflow row (`workflow_id`, `job_id`, `status`, `upscale`, `antiflicker`, `idea_id`, timestamps, `error_msg`, `items`). If provided, `idea_id` must reference an existing editorial idea (`422` otherwise); creation sets the idea's `batch_id` and moves `planned` → `in_progress`. |
| `GET` | `/api/v1/workflows` | `?limit=100` (clamped `1–500`) | `{items, total}` newest first. No status/offset filter. |
| `GET` | `/api/v1/workflows/{workflow_id}` | — | Full workflow row + `items`; `404` if missing. |
| `POST` | `/api/v1/workflows/{workflow_id}/confirm` | `{sticker_ids: [...], artist, character, version?}` | `202 Accepted`; only pending `needs_confirmation` items in this workflow may be confirmed; writes confirmed sticker metadata and resumes those items. |
| `POST` | `/api/v1/workflows/{workflow_id}/retry` | `{sticker_ids?: [...]}` | `202 Accepted`; only `failed` or `needs_confirmation` items (default all eligible); `422` if any requested ID is not eligible. |

Workflow constraints:

- `sticker_ids` must be a non-empty list of positive integers (deduplicated, max **500**), and every ID must be an existing non-duplicate sticker. Unknown IDs return `422`.
- `upscale` must be `none` or a supported `MODEL_SPECS` key; `antiflicker` must be `none` or a supported mode, and a non-`none` antiflicker requires non-`none` upscale. GPU work uses the same single GPU queue.
- Only the selected stickers are processed. Tagging inside a workflow uses the offline `HeuristicFallbackTagger` (`auto_tag=true`); it does not call VLM/AI models. Generated manifests use namespace `workflow_<workflow_id>` plus a deterministic 20-char-or-shorter slug hashed from the namespace, base slug, and exact sticker set (manifest leaf remains `manifest.json`). Same workflow + same sticker set is stable across retries; different workflows or sticker sets get distinct slug/manifest/draft/short-name paths, and generated manifest IDs must be a subset of the current selection. Drafts are local (`mode="per-pack"`, `with_animated=true`).
- Classification is evidence-based local classification (no visual/style attribution or model calls), not merely a non-empty metadata check. A sticker is confirmed only when verifiable evidence agrees on one `(artist, character)` pair: stored `version_method=user_confirmed`; trusted catalog/upload metadata (provenance `source_site` non-empty and not weak, including `manual_upload`); enabled `workflow_aliases`; enabled `workflow_classification_templates` filename patterns; exact SHA-256 match to a trusted/user-confirmed catalog asset; or normalized match to a user-confirmed catalog pair. Placeholder values (`manual`, `general`, `unknown`, `unclassified`, `none`, `n/a`, `-`, `未分类`, `未分类系列`, `未分类_待核验`, `待确认`, `未知画师`, `未知角色`, compared after NFKC/casefold/whitespace normalization) never pass. Conflicting candidate pairs stop at `needs_confirmation` with `source="conflict"` (`conflicting_metadata_evidence`); near-duplicate dHash metadata disagreement (Hamming distance ≤ 6) stops with `source="conflict:near_duplicate"` (`near_duplicate_metadata_conflict`). Near-duplicates only flag conflicts and never infer identity. Missing evidence uses `source="insufficient"` (`near_duplicate_present` or `insufficient_metadata_evidence`). Items retain raw metadata plus classification source/confidence/evidence; `/confirm` requires non-placeholder artist/character and records a reusable raw alias for later batches.
- If any item needs confirmation the workflow ends as `needs_confirmation`, otherwise `failed` if any failed, else `completed`. A single distinct completed `draft_key` fills the linked idea's `draft_key` when blank; workflows never auto-mark an idea `done`.
- During conversion, attributed per-item failures mark only those items `failed` (stage `convert`, error kept) while successful items continue through local pack/draft building; the workflow ends `needs_confirmation` if any item remains pending, else `failed` if any item failed, else `completed`. Calling `/retry` with those failed IDs processes only them and leaves completed items/drafts untouched. If failures have no per-item attribution (or the job is cancelled), the active batch fails instead.
- Only one active job per workflow; submitting/confirming/retrying while `queued`/`running` returns `409`. Cancellation uses the generic `POST /api/v1/jobs/{job_id}/cancel`; there is no workflow delete/cancel route.
- On server restart, `queued`/`running` workflows and items are marked `failed` (`interrupted by server restart`); there is **no automatic resume**. Retry explicitly re-runs eligible items; already produced local WebM/manifests/drafts are not rolled back.
- Legacy `/api/v1/pipeline/*` triggers remain independent jobs; they do not chain into a full pipeline except `collect/upload` with `auto_convert=true`. Restart also marks leftover pipeline jobs failed.

### 4.10 Ideas Board & Publication Archive (V2)

#### Ideas (`/api/v1/ideas`)

| Method | Path | Body / Query | Behavior |
| :--- | :--- | :--- | :--- |
| `GET` | `/api/v1/ideas` | `?q=&status=planned\|in_progress\|done&limit=50&offset=0` | List ideas sorted by priority (`high`→`normal`→`low`), then updated time; `q` is a case-insensitive substring search; returns `{items, total, limit, offset}`. |
| `POST` | `/api/v1/ideas` | `{title, notes?, feedback?, priority?, publication_id?, batch_id?, draft_key?, status?, completion_note?}` | Create (`200`); strict DTO, unknown fields → `422`; `title` required `1–240` chars. `publication_id` must reference a `published` publication (`422` otherwise). |
| `PATCH` | `/api/v1/ideas/{idea_id}` | partial fields of the same DTO | Patch (`200`); `404` if missing. `status="done"` sets `completed_at`; moving away from `done` clears it. No delete endpoint. |

Field enums: `status ∈ planned | in_progress | done`; `priority ∈ low | normal | high`. Response includes `idea_id`, `created_at`, `updated_at`, `completed_at`.

#### Publications (`/api/v1/publications`)

| Method | Path | Body / Query | Behavior |
| :--- | :--- | :--- | :--- |
| `GET` | `/api/v1/publications` | `?artist=&character=&draft_key=&q=&status=&limit=50&offset=0` | Lists permanent publication snapshots with status `published` or `uncertain` (default/`all` shows both; `status=published`/`uncertain` filters). Newest first; `q` searches the snapshot JSON text. Returns `{items, total, limit, offset}`. |
| `GET` | `/api/v1/publications/{publication_id}/media/{index}` | — | Range-capable immutable archived media for a `published` or `uncertain` publication; hash-verified; `404` if absent/changed. |
| `POST` | `/api/v1/publications/{publication_id}/reconcile` | strict `{confirm, published, message_ids}` | See section 4.7. `400` if `!confirm`; `409` if not uncertain; `published=true` requires confirmed positive unique message IDs; `published=false` marks the publication not sent (not shown in the published/uncertain listing). |

Publication snapshots copy the reviewed copy, metadata, pack links, version breakdown, revision ID, and archived media hashes at approval time. They have no cascading foreign key to mutable drafts/jobs, so later draft edits or rebuilds do not change history. Legacy published posts are imported as `legacy=true` snapshots with only historical IDs/timestamps (no fabricated old copy or media).

---

## 5. Android Workflows

### 5.1 Direct GIF / Image / ZIP Upload (Optional Stage 1 Entry)

Android clients can upload local GIFs, PNG/WebP/JPG/APNG stickers, or a `.zip` bundle directly from the phone and optionally kick off Stage 2 VP9 WebM conversion in one request:

```bash
curl -X POST -H "Authorization: Bearer $TOKEN" \
  -F "files=@cute_wave.gif" \
  -F "files=@sticker_pack.zip" \
  -F "collection_name=my_custom_pack" \
  -F "keep_duplicates=false" \
  -F "auto_convert=true" \
  -F "upscale=none" \
  "http://127.0.0.1:8000/api/v1/pipeline/collect/upload"
```

- Returns `200 OK` with `{ok, uploaded_count, duplicate_count, failed_count, sticker_ids, items, convert_job}`.
- Omit `collection_name` and provide `work` / `work_minor` / `character` / `artist` / `version` to file uploads under the standard taxonomy (`library/<work>/<work_minor>/<character>/<artist>/[<version>/]raw/`); set `collection_name` to file under `library/_collections/<collection_name>/raw/`.
- Each item in `items` exposes `media_url` (`/api/v1/media/stickers/{sticker_id}?kind=raw`) for immediate thumbnail preview; if `convert_job` is present, subscribe to `GET /api/v1/jobs/{convert_job.job_id}/events` via SSE.
- For mobile/low-bandwidth or interrupted connections, prefer the V2 resumable chunk API in section 4.8 (`POST /api/v1/transfers` → `PUT .../files/{index}?offset=` → `POST .../complete`). It supports resume with durable offsets and SHA-256 verification, but does not include `auto_convert`; after ingestion, start a separate convert job or workflow if needed.

### 5.2 Review & Publish Workflow Walkthrough

Below is the complete end-to-end flow an Android review app implements for reviewing, revising, and publishing a sticker pack post to `@muzimi2`.

### Step 1: List Drafts Ready for Review

```bash
curl -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:8000/api/v1/drafts?status=draft&limit=20"
```

Pick a `draft_key` from the list (e.g., `flandre_scarlet_haruya_v1`), then fetch its full details:

```bash
curl -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:8000/api/v1/drafts/flandre_scarlet_haruya_v1"
```

### Step 2: Stream `preview_grid.mp4` (HTTP Range 206)

Point `ExoPlayer` / `Media3` (configured with your `Authorization: Bearer` `OkHttpDataSource`) directly at the returned media URL:

```bash
curl -i -H "Authorization: Bearer $TOKEN" \
  -H "Range: bytes=0-65535" \
  "http://127.0.0.1:8000/api/v1/media/drafts/flandre_scarlet_haruya_v1/preview_grid.mp4"
```

Expected response: `206 Partial Content` with `Content-Range`, `Accept-Ranges: bytes`, and `ETag`.

### Step 3: Reject with Feedback & Revise Copy (AI or Manual)

If the reviewer wants punchier copy or adjustments:

```bash
# 3a. Record rejection with structured feedback
curl -X POST -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "feedback": "开头更活泼一点，强调动态可爱感，保留全部贴纸包链接和版本统计",
    "scope": "copy",
    "auto_revise": false
  }' \
  "http://127.0.0.1:8000/api/v1/drafts/flandre_scarlet_haruya_v1/reject"

# 3b. Run AI copy reviser (set apply=false first to preview diff, or apply=true to save)
curl -X POST -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "feedback": "开头更活泼一点，强调动态可爱感，保留全部贴纸包链接和版本统计",
    "apply": true
  }' \
  "http://127.0.0.1:8000/api/v1/drafts/flandre_scarlet_haruya_v1/revise-copy"
```

Or edit the Telegram HTML directly (`PUT /api/v1/drafts/{draft_key}/copy`), or roll back to any prior version (`GET .../revisions` → `POST .../revisions/{revision_id}/restore`).

### Step 4: Rebuild Preview Grid (Pin/Exclude Stickers) or Edit Pack Items

**Option A — Pin specific favorite stickers into the preview grid:**

```bash
curl -X POST -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "max_tiles": 20,
    "fps": 15,
    "duration_s": 3.0,
    "pinned_item_keys": ["sticker_key_1", "sticker_key_2"],
    "excluded_item_keys": [],
    "with_animated": true
  }' \
  "http://127.0.0.1:8000/api/v1/drafts/flandre_scarlet_haruya_v1/rebuild-preview"
```

This returns `202 Accepted` with `{"job_id": "..."}`. Subscribe to real-time progress via SSE:

```bash
curl -N -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:8000/api/v1/jobs/<job_id>/events"
```

**Option B — Edit sticker tags/order/title inside the underlying pack:**

```bash
curl -X PATCH -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "items": [
      {"item_key": "sticker_key_1", "order": 0, "emoji_list": ["😍", "🥰"], "reviewed": true}
    ]
  }' \
  "http://127.0.0.1:8000/api/v1/packs/<pack_id>/items"
```

> Editing pack items marks the dependent draft `is_stale: true`. Re-sync the pack (`POST /api/v1/packs/{pack_id}/sync`) and rebuild the preview (`POST /api/v1/drafts/{draft_key}/rebuild-preview`) before publishing.

### Step 5: Dry-Run Preflight Check (Zero Remote Writes)

Always run dry-run validation before showing the final confirmation dialog in Android:

```bash
curl -X POST -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "execute": false,
    "confirm": false,
    "media_type": "animated"
  }' \
  "http://127.0.0.1:8000/api/v1/drafts/flandre_scarlet_haruya_v1/publish"
```

Inspect the returned validation status, target channel (`@muzimi2`), caption length (`≤ 1024`), `is_stale` flag, and the one-use `preflight_id` (present when valid). The approval is bound to the calling actor and the validated content snapshot for 300 seconds; any content/option change, actor change (for example switching between different device tokens), or expiry requires a new dry-run.

### Step 6: Explicit User-Approved Publish

Only after the user taps **"Confirm & Publish"** in the Android UI, send both `execute: true` and `confirm: true` **plus the `preflight_id` returned by the immediately preceding dry-run**, from the same actor/token:

```bash
curl -X POST -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "execute": true,
    "confirm": true,
    "preflight_id": "<preflight-id-from-dry-run>",
    "media_type": "animated",
    "disable_notification": false
  }' \
  "http://127.0.0.1:8000/api/v1/drafts/flandre_scarlet_haruya_v1/publish"
```

The backend posts the animated/static preview and validated HTML caption to `@muzimi2` via `TelegramBotClient`, archives the returned Telegram message ID(s) in `channel_posts` and a permanent `publications` snapshot, transitions the draft to `published`, and writes an `approved_published` audit record to `review_events`. If the result is `status="uncertain"`, do not retry the publish; verify the channel and reconcile via `POST /api/v1/publications/{publication_id}/reconcile`.

### 5.3 Dual-Address Client Behavior (Android / Windows)

The official KMP client supports a primary loopback/private URL plus an optional HTTPS remote URL with separate encrypted tokens. Save/test verifies `/api/v1/health` and bearer `/api/v1/status` on both URLs and requires identical `instance_id`; the instance is pinned to the profile. `AUTO` tries the primary first and only falls back to remote on a network failure during the initial read-only load; explicit routes do not cross-fall back, and manual reconnect never replays pending writes. Media and API URL resolution, prefix handling, proxy requirements, and testing/resume limits are documented in [docs/remote-access.md](remote-access.md).
