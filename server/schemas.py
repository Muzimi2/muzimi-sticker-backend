"""Shared Pydantic v2 request/response DTOs for all `/api/v1` REST and SSE endpoints."""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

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
TemplateName = Literal["standard", "minimal", "collection"]
TemplateMode = Literal["strict", "polish"]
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
    instance_id: str | None = None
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


class DraftTemplatePreviewRequest(BaseModel):
    """Read-only server-locked template preview request (never saves or publishes)."""

    template: TemplateName = "standard"
    mode: TemplateMode = "strict"
    feedback: str = Field(default="", max_length=2000)
    provider: str | None = None
    model: str | None = None


class DraftTemplateLockedFields(BaseModel):
    """Server-locked real metadata that every rendered template must preserve."""

    character_name: str
    artist_name: str
    total_stickers: int
    version_counts: dict[str, int] = Field(default_factory=dict)
    pack_links: list[str] = Field(default_factory=list)
    hashtags: list[str] = Field(default_factory=list)


class DraftTemplatePreviewResponse(BaseModel):
    """Read-only template preview result; persist via PUT /copy after human review."""

    draft_key: str
    template: TemplateName
    mode: TemplateMode
    original_html: str = ""
    proposed_html: str
    current_revision_id: int | None = None
    locked_fields: DraftTemplateLockedFields
    diff_summary: str = ""
    model_used: str = ""
    warnings: list[str] = Field(default_factory=list)
    applied: bool = False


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

    model_config = ConfigDict(extra="forbid", strict=True)

    execute: bool = False
    confirm: bool = False
    preflight_id: str | None = Field(default=None, min_length=1, max_length=64)
    media_type: PublishMediaType = "animated"
    channel_id: str | None = None
    disable_notification: bool = False
    force: bool = False


class DraftPublishResponse(BaseModel):
    """Result of dry-run validation or live Bot API channel publication."""

    draft_key: str
    dry_run: bool
    executed: bool
    valid: bool = False
    preflight_id: str | None = None
    publication_id: str | None = None
    status: str
    channel_id: str
    media_type: PublishMediaType
    telegram_html: str = ""
    media_paths: list[str] = Field(default_factory=list)
    message_ids: list[int] = Field(default_factory=list)
    warnings: list[str] = Field(default_factory=list)
    error_msg: str = ""


IdeaStatus = Literal["planned", "in_progress", "done"]


class IdeaPatch(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)

    title: str = Field(default="", min_length=1, max_length=240)
    notes: str = Field(default="", max_length=8000)
    feedback: str = Field(default="", max_length=8000)
    priority: Literal["low", "normal", "high"] = "normal"
    publication_id: str = Field(default="", max_length=128)
    batch_id: str = Field(default="", max_length=256)
    draft_key: str = Field(default="", max_length=512)
    status: IdeaStatus = "planned"
    completion_note: str = Field(default="", max_length=4000)


class IdeaCreate(IdeaPatch):
    title: str = Field(min_length=1, max_length=240)


class IdeaOut(IdeaCreate):
    idea_id: str
    created_at: str
    updated_at: str
    completed_at: str


class IdeaListResponse(BaseModel):
    items: list[IdeaOut]
    total: int
    limit: int
    offset: int


class PublicationOut(BaseModel):
    publication_id: str
    draft_key: str
    title: str
    artist_name: str
    character_name: str
    channel_id: str
    media_type: str
    telegram_html: str = ""
    sticker_count: int = 0
    pack_names: list[str] = Field(default_factory=list)
    pack_urls: list[str] = Field(default_factory=list)
    message_ids: list[int] = Field(default_factory=list)
    published_at: str
    legacy: bool
    media_url: str | None = None
    media_urls: list[str] = Field(default_factory=list)
    status: Literal["published", "uncertain"]
    revision_id: int | None = None
    version_breakdown: dict[str, int] = Field(default_factory=dict)
    content_hash: str = ""


class PublicationListResponse(BaseModel):
    items: list[PublicationOut]
    total: int
    limit: int
    offset: int


class ReconcilePublicationRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    confirm: bool
    published: bool
    message_ids: list[int] = Field(default_factory=list, max_length=10)

    @model_validator(mode="after")
    def validate_ids(self) -> "ReconcilePublicationRequest":
        if self.published != bool(self.message_ids) or any(i <= 0 for i in self.message_ids):
            raise ValueError("Only confirmed publications require positive Telegram message IDs.")
        if len(self.message_ids) != len(set(self.message_ids)):
            raise ValueError("Repeated message ID.")
        return self


class ReconcilePackRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    confirm: bool
    checked: bool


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

    model_config = ConfigDict(extra="forbid", strict=True)

    execute: bool = False
    confirm: bool = False
    preflight_id: str | None = Field(default=None, min_length=1, max_length=64)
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
    preflight_id: str | None = None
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


# ---------------------------------------------------------------------------
# Analytics (Extension B) DTOs — user-owned sanitized aggregates only
# ---------------------------------------------------------------------------

AnalyticsSource = Literal["manual_import", "user_export", "mock_fixture"]
AnalyticsEntityType = Literal["channel", "pack", "sticker"]
AnalyticsSemantics = Literal["cumulative", "interval"]
AnalyticsSuggestionOrigin = Literal["rule", "ai"]
AnalyticsMode = Literal["rules", "ai"]
AnalyticsAIStatus = Literal[
    "not_requested",
    "used",
    "unavailable_not_configured",
    "skipped_no_source",
    "failed",
    "rejected_out_of_bounds",
]

ANALYTICS_METRICS_BY_ENTITY: dict[str, tuple[str, ...]] = {
    "channel": ("subscribers", "views", "reactions", "shares"),
    "pack": ("views", "installs", "sends", "shares"),
    "sticker": ("views", "sends", "shares"),
}

ANALYTICS_ENTITY_KEY_PATTERN = r"^[A-Za-z0-9_@.:-]+$"


def normalize_utc_timestamp(value: str, field_name: str = "timestamp") -> str:
    """Validate an explicit UTC ISO-8601 timestamp and normalize it to `YYYY-MM-DDTHH:MM:SSZ`."""
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"{field_name} must be a non-empty explicit UTC timestamp.")
    raw = value.strip()
    if raw.endswith(("Z", "z")):
        raw = raw[:-1] + "+00:00"
    try:
        parsed = datetime.fromisoformat(raw)
    except ValueError as exc:
        raise ValueError(f"{field_name} must be an ISO-8601 UTC timestamp.") from exc
    if parsed.tzinfo is None or parsed.utcoffset() != timedelta(0):
        raise ValueError(f"{field_name} must include an explicit UTC designator (Z or +00:00).")
    return parsed.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


class AnalyticsSnapshotInput(BaseModel):
    """Single sanitized aggregate snapshot (no identity details, no file paths)."""

    model_config = ConfigDict(extra="forbid")

    source: AnalyticsSource
    entity_type: AnalyticsEntityType
    entity_key: str = Field(min_length=1, max_length=128, pattern=ANALYTICS_ENTITY_KEY_PATTERN)
    semantics: AnalyticsSemantics
    captured_at_utc: str
    window_start_utc: str | None = None
    window_end_utc: str | None = None
    metrics: dict[str, int | None] = Field(default_factory=dict)

    @field_validator("metrics", mode="before")
    @classmethod
    def _validate_metrics(cls, raw: Any, info: Any) -> dict[str, int]:
        if raw is None:
            return {}
        if not isinstance(raw, dict):
            raise ValueError("metrics must be a JSON object of non-negative integers.")
        entity_type = info.data.get("entity_type")
        allowed = ANALYTICS_METRICS_BY_ENTITY.get(str(entity_type or ""), ())
        cleaned: dict[str, int] = {}
        for key, value in raw.items():
            if not isinstance(key, str) or key not in allowed:
                raise ValueError(
                    f"Unsupported metric '{key}' for entity_type '{entity_type}'. "
                    f"Allowed: {', '.join(allowed) or 'none'}."
                )
            if value is None:
                # Unknown/missing metrics stay missing; never coerced to zero.
                continue
            if isinstance(value, bool) or not isinstance(value, int):
                raise ValueError(f"Metric '{key}' must be a non-negative integer.")
            if value < 0:
                raise ValueError(f"Metric '{key}' must be a non-negative integer.")
            cleaned[key] = int(value)
        return cleaned

    @model_validator(mode="after")
    def _validate_times_and_windows(self) -> "AnalyticsSnapshotInput":
        self.captured_at_utc = normalize_utc_timestamp(self.captured_at_utc, "captured_at_utc")
        if self.semantics == "interval":
            if not self.window_start_utc or not self.window_end_utc:
                raise ValueError("interval snapshots require window_start_utc and window_end_utc.")
            self.window_start_utc = normalize_utc_timestamp(
                self.window_start_utc, "window_start_utc"
            )
            self.window_end_utc = normalize_utc_timestamp(self.window_end_utc, "window_end_utc")
            if self.window_start_utc >= self.window_end_utc:
                raise ValueError("window_start_utc must be earlier than window_end_utc.")
        else:
            if self.window_start_utc is not None or self.window_end_utc is not None:
                raise ValueError("cumulative snapshots must not include window_start_utc/window_end_utc.")
        return self


class AnalyticsImportRequest(BaseModel):
    """Transactional batch import of sanitized aggregate snapshots."""

    model_config = ConfigDict(extra="forbid")

    snapshots: list[AnalyticsSnapshotInput] = Field(min_length=1, max_length=1000)


class AnalyticsSnapshotOut(BaseModel):
    """Stored aggregate snapshot with missing metrics explicitly reported as null."""

    snapshot_id: int
    source: AnalyticsSource
    entity_type: AnalyticsEntityType
    entity_key: str
    semantics: AnalyticsSemantics
    captured_at_utc: str
    window_start_utc: str | None = None
    window_end_utc: str | None = None
    metrics: dict[str, int | None] = Field(default_factory=dict)
    missing_metrics: list[str] = Field(default_factory=list)
    content_hash: str = ""
    imported_at: str = ""


class AnalyticsImportItemResult(BaseModel):
    """Per-snapshot import outcome."""

    index: int
    status: Literal["imported", "duplicate"]
    snapshot_id: int | None = None
    source: str
    entity_type: str
    entity_key: str
    content_hash: str


class AnalyticsImportResponse(BaseModel):
    """Result of a transactional analytics snapshot import."""

    ok: bool = True
    imported_count: int = 0
    duplicate_count: int = 0
    items: list[AnalyticsImportItemResult] = Field(default_factory=list)


class AnalyticsEntityAggregate(BaseModel):
    """Aggregated read-only view for one stable entity key."""

    entity_type: AnalyticsEntityType
    entity_key: str
    sources: list[str] = Field(default_factory=list)
    snapshot_ids: list[int] = Field(default_factory=list)
    snapshot_count: int = 0
    latest_cumulative: AnalyticsSnapshotOut | None = None
    latest_interval: AnalyticsSnapshotOut | None = None
    interval_totals: dict[str, int | None] = Field(default_factory=dict)
    latest_metrics: dict[str, int | None] = Field(default_factory=dict)
    missing_metrics: list[str] = Field(default_factory=list)
    latest_captured_at_utc: str | None = None


class AnalyticsSuggestion(BaseModel):
    """Auditable, read-only suggestion with verifiable evidence IDs."""

    suggestion_id: str
    origin: AnalyticsSuggestionOrigin
    title: str
    rationale: str
    evidence_ids: list[str]
    read_only: bool = True
    applied: bool = False


class AnalyticsQueryResponse(BaseModel):
    """Read-only analytics query result with history, aggregates, and rule suggestions."""

    generated_at_utc: str
    items: list[AnalyticsSnapshotOut] = Field(default_factory=list)
    total: int = 0
    limit: int = 100
    offset: int = 0
    entities: list[AnalyticsEntityAggregate] = Field(default_factory=list)
    suggestions: list[AnalyticsSuggestion] = Field(default_factory=list)


class AnalyticsSuggestRequest(BaseModel):
    """Read-only suggestion request; `use_ai=true` is the explicit user opt-in."""

    model_config = ConfigDict(extra="forbid")

    use_ai: bool = False
    entity_type: AnalyticsEntityType | None = None
    entity_key: str | None = Field(
        default=None,
        min_length=1,
        max_length=128,
        pattern=ANALYTICS_ENTITY_KEY_PATTERN,
    )
    source: AnalyticsSource | None = None


class AnalyticsSuggestResponse(BaseModel):
    """Suggestion response explicitly distinguishing deterministic rules from optional AI."""

    mode: AnalyticsMode = "rules"
    ai_requested: bool = False
    ai_used: bool = False
    ai_status: AnalyticsAIStatus = "not_requested"
    model_used: str = "none"
    message: str = ""
    warnings: list[str] = Field(default_factory=list)
    allowed_evidence_ids: list[str] = Field(default_factory=list)
    suggestions: list[AnalyticsSuggestion] = Field(default_factory=list)
    read_only: bool = True
    applied: bool = False
