"""Shared Pydantic v2 request/response DTOs for all `/api/v1` REST and SSE endpoints."""

from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, Field

# ---------------------------------------------------------------------------
# Common Literal enums
# ---------------------------------------------------------------------------

DraftStatus = Literal[
    "draft",
    "pending_review",
    "rejected",
    "revising",
    "published",
    "failed",
]

ReviewScope = Literal["copy", "preview", "pack_items", "tags", "full"]

ReviewEventType = Literal[
    "submitted",
    "rejected",
    "copy_edited",
    "copy_ai_revised",
    "preview_rebuilt",
    "pack_updated",
    "stale_marked",
    "dry_run_checked",
    "approved_published",
    "publish_failed",
    "revision_restored",
]

RevisionSource = Literal[
    "initial_build",
    "manual_edit",
    "ai_revision",
    "pack_rebuild",
    "restore",
]

JobStatus = Literal["queued", "running", "succeeded", "failed", "cancelled"]
JobEventType = Literal["status", "progress", "log", "result", "error"]
CollectAction = Literal["fetch-metadata", "download", "organize", "classify-haruya"]
CollectUploadItemStatus = Literal["organized", "duplicate_skipped", "failed"]
TagAction = Literal["tag", "restore-haruya-gt"]
PublishMediaType = Literal["animated", "static", "text"]
StickerMediaKind = Literal["webm", "raw", "keyframe"]
DraftAssetName = Literal["preview_grid.mp4", "preview_grid.png", "post_draft.md"]


# ---------------------------------------------------------------------------
# Health & Status DTOs
# ---------------------------------------------------------------------------


class HealthResponse(BaseModel):
    """Public liveness response for `GET /api/v1/health`."""

    status: Literal["ok"] = "ok"
    service: str = "muzimi2-sticker-backend"
    version: str = "0.1.0"


class StatusCounts(BaseModel):
    """Aggregate catalog, conversion, pack, draft, and job counts."""

    stickers_total: int = 0
    stickers_unique: int = 0
    conversions_done: int = 0
    conversions_failed: int = 0
    sticker_tags_total: int = 0
    sticker_tags_reviewed: int = 0
    tg_packs_total: int = 0
    channel_posts_total: int = 0
    channel_posts_stale: int = 0
    channel_posts_by_status: dict[str, int] = Field(default_factory=dict)
    jobs_by_status: dict[str, int] = Field(default_factory=dict)


class StatusResponse(BaseModel):
    """Authenticated system status summary (contains zero secrets)."""

    status: Literal["ok"] = "ok"
    auth_mode: Literal["bearer", "local-open"]
    gpu_busy: bool = False
    bot_configured: bool = False
    llm_configured: bool = False
    active_jobs: int = 0
    queued_jobs: int = 0
    counts: StatusCounts = Field(default_factory=StatusCounts)


# ---------------------------------------------------------------------------
# Jobs & SSE DTOs
# ---------------------------------------------------------------------------


class JobOut(BaseModel):
    """Persistent async job record."""

    job_id: str
    stage: str
    action: str
    requires_gpu: bool = False
    status: JobStatus = "queued"
    params: dict[str, Any] = Field(default_factory=dict)
    progress_current: int = 0
    progress_total: int = 0
    progress_message: str = ""
    result: dict[str, Any] = Field(default_factory=dict)
    error_msg: str = ""
    created_at: str = ""
    started_at: str = ""
    finished_at: str = ""
    updated_at: str = ""


class JobAcceptedResponse(BaseModel):
    """HTTP 202 acknowledgement returned when an async job is queued."""

    job_id: str
    status: JobStatus = "queued"
    stage: str
    action: str
    requires_gpu: bool = False


class JobListResponse(BaseModel):
    """Paginated list of jobs."""

    items: list[JobOut] = Field(default_factory=list)
    total: int = 0


class JobEventOut(BaseModel):
    """Single persisted job event emitted over SSE."""

    event_id: int
    job_id: str
    event_type: JobEventType
    data: dict[str, Any] = Field(default_factory=dict)
    created_at: str = ""


class JobCancelResponse(BaseModel):
    """Result of requesting job cancellation."""

    job_id: str
    status: JobStatus
    cancelled: bool
    message: str


# ---------------------------------------------------------------------------
# Drafts, Review, Revision & Publishing DTOs
# ---------------------------------------------------------------------------


class PreviewConfig(BaseModel):
    """Customizable preview grid generation settings for a draft."""

    max_tiles: int = Field(default=20, ge=1, le=50)
    fps: int = Field(default=15, ge=5, le=30)
    duration_s: float = Field(default=3.0, ge=0.5, le=10.0)
    pinned_item_keys: list[str] = Field(default_factory=list)
    excluded_item_keys: list[str] = Field(default_factory=list)
    with_animated: bool = True


class DraftMediaUrls(BaseModel):
    """Relative API URLs for streaming draft preview assets."""

    animated_grid_url: str | None = None
    static_grid_url: str | None = None
    post_draft_url: str | None = None


class DraftSummary(BaseModel):
    """Summary representation of a `channel_posts` draft."""

    draft_key: str
    character_name: str = ""
    artist_name: str = ""
    variant: str = ""
    title: str
    status: DraftStatus = "draft"
    is_stale: bool = False
    stale_reason: str = ""
    sticker_count: int = 0
    pack_names: list[str] = Field(default_factory=list)
    pack_urls: list[str] = Field(default_factory=list)
    revision_count: int = 0
    current_revision_id: int | None = None
    last_feedback: str = ""
    review_note: str = ""
    media_urls: DraftMediaUrls = Field(default_factory=DraftMediaUrls)
    channel_id: str = "@muzimi2"
    tg_message_ids: list[int] = Field(default_factory=list)
    error_msg: str = ""
    published_at: str = ""
    updated_at: str = ""


class DraftListResponse(BaseModel):
    """Filtered list of drafts."""

    items: list[DraftSummary] = Field(default_factory=list)
    total: int = 0
    limit: int = 50
    offset: int = 0


class ReviewEventOut(BaseModel):
    """Immutable audit trail entry for draft review/publish transitions."""

    event_id: int
    draft_key: str
    event_type: str
    from_status: str = ""
    to_status: str = ""
    feedback: str = ""
    scope: str = ""
    actor: str = "user"
    payload: dict[str, Any] = Field(default_factory=dict)
    created_at: str = ""


class DraftRevisionOut(BaseModel):
    """Versioned snapshot of draft Telegram HTML and preview config."""

    revision_id: int
    draft_key: str
    revision_no: int
    source: str
    feedback: str = ""
    telegram_html: str
    preview_config: dict[str, Any] = Field(default_factory=dict)
    model_used: str = ""
    created_at: str = ""


class DraftLinkedPack(BaseModel):
    """Compact pack metadata linked to a draft."""

    pack_name: str
    pack_title: str = ""
    pack_url: str = ""
    status: str = "draft"
    sticker_count: int = 0


class DraftDetailResponse(BaseModel):
    """Complete detail payload for `GET /api/v1/drafts/{draft_key}`."""

    draft: DraftSummary
    telegram_html: str = ""
    preview_config: PreviewConfig = Field(default_factory=PreviewConfig)
    version_breakdown: dict[str, int] = Field(default_factory=dict)
    linked_packs: list[DraftLinkedPack] = Field(default_factory=list)
    recent_events: list[ReviewEventOut] = Field(default_factory=list)
    recent_revisions: list[DraftRevisionOut] = Field(default_factory=list)


class DraftSubmitRequest(BaseModel):
    """Optional note when submitting a draft for human review."""

    note: str = Field(default="", max_length=2000)


class DraftSubmitResponse(BaseModel):
    """Response returned after transitioning a draft to `pending_review`."""

    draft: DraftSummary
    event: ReviewEventOut


class DraftRejectRequest(BaseModel):
    """Request to reject a draft with feedback and optional auto-revision."""

    feedback: str = Field(..., min_length=1, max_length=2000)
    scope: ReviewScope = "copy"
    auto_revise: bool = False
    preview_config: PreviewConfig | None = None


class DraftRejectResponse(BaseModel):
    """Response after rejecting a draft (optionally with an AI revision or preview rebuild job)."""

    draft: DraftSummary
    event: ReviewEventOut
    revision: DraftRevisionOut | None = None
    job: JobOut | None = None
    warnings: list[str] = Field(default_factory=list)


class DraftCopyUpdateRequest(BaseModel):
    """Direct manual edit of a draft's Telegram HTML copy."""

    telegram_html: str = Field(..., min_length=1, max_length=8000)
    note: str = Field(default="", max_length=2000)


class DraftCopyUpdateResponse(BaseModel):
    """Result of saving a manual Telegram HTML copy edit."""

    draft: DraftSummary
    revision: DraftRevisionOut
    event: ReviewEventOut
    warnings: list[str] = Field(default_factory=list)


class DraftAIReviseRequest(BaseModel):
    """Request AI-assisted copy revision based on user feedback."""

    feedback: str = Field(..., min_length=1, max_length=2000)
    provider: str | None = None
    model: str | None = None
    apply: bool = True


class DraftAIReviseResponse(BaseModel):
    """Result of an AI copy revision (either previewed or applied)."""

    draft_key: str
    original_html: str
    proposed_html: str
    diff_summary: str
    applied: bool
    model_used: str = ""
    warnings: list[str] = Field(default_factory=list)
    revision: DraftRevisionOut | None = None
    event: ReviewEventOut | None = None


class DraftRebuildPreviewRequest(BaseModel):
    """Parameters for rebuilding a single draft's preview grid."""

    max_tiles: int | None = Field(default=None, ge=1, le=50)
    fps: int | None = Field(default=None, ge=5, le=30)
    duration_s: float | None = Field(default=None, ge=0.5, le=10.0)
    pinned_item_keys: list[str] | None = None
    excluded_item_keys: list[str] | None = None
    with_animated: bool = True


class DraftPublishRequest(BaseModel):
    """Channel publishing request (defaults to dry-run; live write requires execute=true AND confirm=true)."""

    execute: bool = False
    confirm: bool = False
    media_type: PublishMediaType = "animated"
    channel_id: str | None = None
    disable_notification: bool = False
    force: bool = False


class DraftPublishResponse(BaseModel):
    """Result of dry-run validation or live Bot API channel publication."""

    draft_key: str
    dry_run: bool
    executed: bool
    status: str
    channel_id: str
    media_type: PublishMediaType
    telegram_html: str = ""
    media_paths: list[str] = Field(default_factory=list)
    message_ids: list[int] = Field(default_factory=list)
    warnings: list[str] = Field(default_factory=list)
    error_msg: str = ""


class RevisionListResponse(BaseModel):
    """Version history of a draft's copy and preview config."""

    items: list[DraftRevisionOut] = Field(default_factory=list)
    total: int = 0


class ReviewEventListResponse(BaseModel):
    """Audit log of review events for a draft."""

    items: list[ReviewEventOut] = Field(default_factory=list)
    total: int = 0


class RevisionRestoreResponse(BaseModel):
    """Result of restoring an earlier draft revision."""

    draft: DraftSummary
    revision: DraftRevisionOut
    event: ReviewEventOut


# ---------------------------------------------------------------------------
# Packs, Stickers & Tags DTOs
# ---------------------------------------------------------------------------


class PackItemOut(BaseModel):
    """Single sticker item inside a pack manifest merged with remote sync state."""

    item_key: str
    sticker_id: int | None = None
    order: int = 0
    webm_path: str = ""
    media_url: str | None = None
    emoji_list: list[str] = Field(default_factory=list)
    keywords: list[str] = Field(default_factory=list)
    caption: str = ""
    reviewed: bool = False
    excluded: bool = False
    ai_emoji_list: list[str] = Field(default_factory=list)
    ai_keywords: list[str] = Field(default_factory=list)
    ai_caption: str = ""
    remote_status: str = "pending"
    tg_file_id: str = ""


class PackSummary(BaseModel):
    """Summary of a planned or synced Telegram sticker pack."""

    pack_id: str
    base_slug: str = ""
    short_name: str = ""
    title: str
    pack_url: str = ""
    artist_name: str = ""
    character_name: str = ""
    versions: list[str] = Field(default_factory=list)
    volume_index: int = 1
    total_volumes: int = 1
    sticker_count: int = 0
    status: str = "draft"
    manifest_path: str = ""
    updated_at: str = ""


class PackListResponse(BaseModel):
    """Filtered list of packs."""

    items: list[PackSummary] = Field(default_factory=list)
    total: int = 0


class PackDetailResponse(BaseModel):
    """Detailed manifest + remote Bot API state for a pack."""

    pack: PackSummary
    cover_item_key: str | None = None
    items: list[PackItemOut] = Field(default_factory=list)
    remote_pack: dict[str, Any] | None = None
    manifest_metadata: dict[str, Any] = Field(default_factory=dict)


class PackItemPatch(BaseModel):
    """Partial update to an individual pack item."""

    item_key: str
    order: int | None = Field(default=None, ge=0)
    emoji_list: list[str] | None = None
    keywords: list[str] | None = None
    caption: str | None = None
    reviewed: bool | None = None
    excluded: bool | None = None


class PackItemsPatchRequest(BaseModel):
    """Batch patch for pack title, cover item, item ordering, and per-item tags."""

    title: str | None = Field(default=None, min_length=1, max_length=64)
    cover_item_key: str | None = None
    items: list[PackItemPatch] = Field(default_factory=list)


class PackItemsPatchResponse(BaseModel):
    """Result of patching pack items and cascading draft stale invalidation."""

    pack: PackSummary
    updated_count: int = 0
    stale_draft_keys: list[str] = Field(default_factory=list)


class PackSyncRequest(BaseModel):
    """Telegram Bot API pack sync request (defaults to dry-run; live write requires execute=true AND confirm=true)."""

    execute: bool = False
    confirm: bool = False
    sync_updates: bool = True
    upload_thumbnail: bool = False
    require_reviewed: bool = False
    skip_ffprobe: bool = False


class PackSyncResponse(BaseModel):
    """Result of dry-run pack validation or enqueued live sync job."""

    pack_id: str
    dry_run: bool
    executed: bool
    valid: bool = True
    summary: dict[str, Any] = Field(default_factory=dict)
    warnings: list[str] = Field(default_factory=list)
    job: JobOut | None = None


class StickerMediaUrls(BaseModel):
    """Relative media streaming URLs for a single sticker."""

    webm_url: str | None = None
    raw_url: str | None = None
    keyframe_url: str | None = None


class StickerOut(BaseModel):
    """Sticker catalog + tag record."""

    item_key: str
    sticker_id: int | None = None
    artist_name: str = ""
    character_name: str = ""
    version: str = ""
    work_minor: str = ""
    action_desc: str = ""
    emotion: str = ""
    webm_path: str = ""
    raw_path: str = ""
    media_urls: StickerMediaUrls = Field(default_factory=StickerMediaUrls)
    emoji_list: list[str] = Field(default_factory=list)
    keywords: list[str] = Field(default_factory=list)
    caption: str = ""
    ai_emoji_list: list[str] = Field(default_factory=list)
    ai_keywords: list[str] = Field(default_factory=list)
    ai_caption: str = ""
    reviewed: bool = False
    excluded: bool = False
    updated_at: str = ""


class StickerListResponse(BaseModel):
    """Paginated list of stickers."""

    items: list[StickerOut] = Field(default_factory=list)
    total: int = 0
    limit: int = 50
    offset: int = 0


class StickerTagPatchRequest(BaseModel):
    """Partial tag update for a single sticker item."""

    emoji_list: list[str] | None = None
    keywords: list[str] | None = None
    caption: str | None = None
    reviewed: bool | None = None
    excluded: bool | None = None


class StickerTagPatchResponse(BaseModel):
    """Result of updating a sticker's tags."""

    sticker: StickerOut
    stale_draft_keys: list[str] = Field(default_factory=list)


# ---------------------------------------------------------------------------
# 5-Stage Pipeline Trigger DTOs
# ---------------------------------------------------------------------------


class PipelineCollectRequest(BaseModel):
    """Parameters for Stage 1 (`collect`) async actions."""

    artist: str | None = None
    character: str | None = None
    limit: int | None = Field(default=None, ge=1)
    force: bool = False
    dry_run: bool = False
    extra_args: dict[str, Any] = Field(default_factory=dict)


class CollectUploadItemOut(BaseModel):
    """Per-file ingestion result returned by `POST /api/v1/pipeline/collect/upload`."""

    filename: str
    status: CollectUploadItemStatus
    sticker_id: int | None = None
    duplicate_of_sticker_id: int | None = None
    local_path: str = ""
    media_url: str | None = None
    sha256: str = ""
    width: int = 0
    height: int = 0
    is_animated: bool = False
    error: str = ""


class CollectUploadResponse(BaseModel):
    """Summary response for direct GIF/image/ZIP sticker uploads."""

    ok: bool = True
    uploaded_count: int = 0
    duplicate_count: int = 0
    failed_count: int = 0
    sticker_ids: list[int] = Field(default_factory=list)
    items: list[CollectUploadItemOut] = Field(default_factory=list)
    convert_job: JobOut | None = None


class PipelineConvertRequest(BaseModel):
    """Parameters for Stage 2 (`convert`) WebM conversion & optional GPU upscaling."""

    artist: str | None = None
    character: str | None = None
    versions: list[str] | None = None
    exclude_versions: list[str] | None = None
    sticker_ids: list[int] | None = None
    upscale: str = "none"
    antiflicker: str = "none"
    alpha_mode: str = "lanczos"
    workers: int = Field(default=4, ge=1, le=16)
    cpu_used: int = Field(default=2, ge=0, le=5)
    force: bool = False
    retry_failed: bool = False
    dry_run: bool = False


class PipelineTagRequest(BaseModel):
    """Parameters for Stage 3a (`tag`) AI tagging or Haruya ground-truth restoration."""

    action: TagAction = "tag"
    provider: str = "local"
    model: str | None = None
    artist: str | None = None
    character: str | None = None
    versions: list[str] | None = None
    force: bool = False
    retag_unreviewed: bool = False


class PipelinePackPlanRequest(BaseModel):
    """Parameters for Stage 3b (`pack`) manifest planning and CSV index generation."""

    artist: str | None = None
    character: str | None = None
    versions: list[str] | None = None
    work_minor: str | None = None
    auto_tag: bool = False
    provider: str = "local"
    clean_stale: bool = False
    dry_run: bool = False


class PipelineDraftBuildRequest(BaseModel):
    """Parameters for Stage 4 (`draft`) preview grids and channel post drafts."""

    artist: str | None = None
    character: str | None = None
    versions: list[str] | None = None
    mode: str = "per-pack"
    max_tiles: int = Field(default=20, ge=1, le=50)
    with_animated: bool = True
    animated_fps: int = Field(default=15, ge=5, le=30)
    animated_duration_s: float = Field(default=3.0, ge=0.5, le=10.0)
    clean_stale: bool = False
    dry_run: bool = False
