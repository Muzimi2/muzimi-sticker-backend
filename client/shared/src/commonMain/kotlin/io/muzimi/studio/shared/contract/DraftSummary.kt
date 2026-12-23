package io.muzimi.studio.shared.contract

/**
 * Mirrors `DraftSummary` in docs/openapi.json (Contract A).
 * Phase 2 uses this shape only with isolated local sample data.
 */
data class DraftSummary(
    val draftKey: String,
    val characterName: String = "",
    val artistName: String = "",
    val variant: String = "",
    val title: String,
    val status: DraftStatus = DraftStatus.DRAFT,
    val isStale: Boolean = false,
    val staleReason: String = "",
    val stickerCount: Int = 0,
    val packNames: List<String> = emptyList(),
    val packUrls: List<String> = emptyList(),
    val revisionCount: Int = 0,
    val currentRevisionId: Int? = null,
    val lastFeedback: String = "",
    val reviewNote: String = "",
    val mediaUrls: DraftMediaUrls = DraftMediaUrls(),
    val channelId: String = "@muzimi2",
    val tgMessageIds: List<Int> = emptyList(),
    val errorMsg: String = "",
    val publishedAt: String = "",
    val updatedAt: String = "",
)

/** Nullable media URL fields from Contract A `DraftMediaUrls`. */
data class DraftMediaUrls(
    val animatedGridUrl: String? = null,
    val staticGridUrl: String? = null,
    val postDraftUrl: String? = null,
)

/** Six states of the Contract A draft review state machine. */
enum class DraftStatus(
    val wireName: String,
    val label: String,
) {
    DRAFT("draft", "草稿"),
    PENDING_REVIEW("pending_review", "待审核"),
    REJECTED("rejected", "已退回"),
    REVISING("revising", "修订中"),
    PUBLISHED("published", "已发布"),
    FAILED("failed", "失败"),
}
