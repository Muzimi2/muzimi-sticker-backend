# Backend REST & SSE API Guide (`@muzimi2` Sticker Pipeline)

This document is the integration guide for **Android** and other external clients consuming the pure-backend FastAPI service (`server/`).

The backend exposes the full 5-stage sticker production pipeline (`collect` → `convert` → `tag` → `pack` → `draft`), the **A2 review / rejection / revision loop**, SQLite-persisted async jobs with **Server-Sent Events (SSE)** progress streaming, and **HTTP `Range` (206)** media streaming for animated previews and stickers — while keeping all CLI workflows 100% intact.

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

| `BACKEND_HOST` | `API_BEARER_TOKEN` / `API_BEARER_TOKENS` | Behavior |
| :--- | :--- | :--- |
| Loopback (`127.0.0.1`, `localhost`, `::1`) | Empty | Starts in **`local-open`** dev mode with a startup warning. |
| Loopback (`127.0.0.1`, `localhost`, `::1`) | Configured | Starts in **`bearer`** mode; all protected routes require token. |
| Non-loopback (`0.0.0.0`, LAN IP, Tailscale IP) | **Empty** | **Refuses to start** (`ValueError`) to prevent accidental unauthenticated exposure. |
| Non-loopback (`0.0.0.0`, LAN IP, Tailscale IP) | Configured | Starts in **`bearer`** mode; constant-time token verification (`hmac.compare_digest`). |

Generate a strong token:

```powershell
uv run python -c "import secrets; print(secrets.token_urlsafe(32))"
```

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
3. **Public HTTPS via Reverse Proxy (Caddy / Nginx / Cloudflare Tunnel / Tailscale Serve)**
   - Keep `BACKEND_HOST=127.0.0.1`, set `API_BEARER_TOKEN`, and keep `TRUST_PROXY_HEADERS=true`.
   - Terminate TLS at the reverse proxy and proxy to `http://127.0.0.1:8000`.
   - **Important for SSE**: disable proxy buffering on `/api/v1/jobs/*/events` (e.g., `proxy_buffering off;` in Nginx) so progress events stream in real time.

### Human-Approved Publishing Gate (Remote Writes)

All endpoints that mutate Telegram state (`POST /api/v1/drafts/{draft_key}/publish` and `POST /api/v1/packs/{pack_id}/sync`) enforce a **two-key safety gate**:

- Default body is `execute: false, confirm: false` → **dry-run only** (zero Telegram write API calls).
- Passing `execute: true` with `confirm: false` returns **`400 Bad Request`**.
- Only an explicit `execute: true` **AND** `confirm: true` invokes live Telegram Bot API write methods.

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
| `GET` | `/api/v1/status` | Bearer | SQLite entity counts (`counts`), `active_jobs`, `queued_jobs`, `gpu_busy`, `auth_mode`, `bot_configured`, `llm_configured` (**never returns secrets**). |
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
| `POST` | `/api/v1/drafts/{draft_key}/publish` | Dry-run validate or publish draft to Telegram channel (`200 OK`). Body: `{execute=false, confirm=false, media_type="animated", channel_id?, disable_notification=false, force=false}`. Dry-run returns preview payload & validation checks; live execute requires `execute=true` **and** `confirm=true` (otherwise `400`), returns `409 Conflict` for stale or already-published drafts unless `force=true`, posts via Bot API, and archives `message_ids`. |

---

### 4.3 Packs, Stickers & Tags

| Method | Path | Description |
| :--- | :--- | :--- |
| `GET` | `/api/v1/packs` | List sticker packs merged with remote `tg_packs` state. Filters: `artist`, `character`, `status`. |
| `GET` | `/api/v1/packs/{pack_id}` | Pack detail (lookup by `base_slug` or Telegram `short_name`): manifest metadata, ordered items with sticker media URLs, emoji/keywords, and remote `tg_packs` / `tg_pack_items` sync state. |
| `PATCH` | `/api/v1/packs/{pack_id}/items` | Edit pack title, cover sticker, item order, emoji lists, search keywords, captions, `reviewed`, or `excluded` flags. Body: `{title?, cover_item_key?, items: [{item_key, order?, emoji_list?, keywords?, caption?, reviewed?, excluded?}]}`. Persists edits to manifest + SQLite and marks dependent `channel_posts.is_stale = 1`. |
| `POST` | `/api/v1/packs/{pack_id}/sync` | Validate or sync pack to Telegram Bot API (including remote title & sticker position reconciliation when `sync_updates=true`). Body: `{execute=false, confirm=false, sync_updates=true, upload_thumbnail=false, require_reviewed=false, skip_ffprobe=false}`. Returns `200 OK` (`PackSyncResponse`): dry-run validates synchronously (`job=null`); live execute (`execute=true, confirm=true`) enqueues an async `pack/sync_packs` job returned in `job` (`job.job_id`). |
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
| `GET` | `/api/v1/media/drafts/{draft_key}/{asset}` | `asset` ∈ `preview_grid.mp4 \| preview_grid.png \| post_draft.md`. Supports `Accept-Ranges: bytes`, `Range: bytes=start-end` → `206 Partial Content`, `ETag`, and `416 Range Not Satisfiable`. Ideal for Android `ExoPlayer` / `Media3` seeking and looping. |
| `GET` | `/api/v1/media/stickers/{sticker_id}` | Query `?kind=webm\|raw\|keyframe` (default `webm`). Supports HTTP `Range` streaming and `ETag` caching for sticker grid thumbnails and preview players. |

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

Inspect the returned validation status, target channel (`@muzimi2`), caption length (`≤ 1024`), and `is_stale` flag.

### Step 6: Explicit User-Approved Publish

Only after the user taps **"Confirm & Publish"** in the Android UI, send both `execute: true` and `confirm: true`:

```bash
curl -X POST -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "execute": true,
    "confirm": true,
    "media_type": "animated",
    "disable_notification": false
  }' \
  "http://127.0.0.1:8000/api/v1/drafts/flandre_scarlet_haruya_v1/publish"
```

The backend posts the animated/static preview and validated HTML caption to `@muzimi2` via `TelegramBotClient`, archives the returned Telegram message ID(s) in `channel_posts`, transitions the draft to `published`, and writes an `approved_published` audit record to `review_events`.
