package io.muzimi.studio.shared.review

import io.muzimi.studio.shared.api.generated.DraftCopyUpdateResponse
import io.muzimi.studio.shared.api.generated.DraftDetailResponse
import io.muzimi.studio.shared.api.generated.DraftRejectResponse
import io.muzimi.studio.shared.api.generated.DraftSubmitResponse
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.DraftQuery
import io.muzimi.studio.shared.net.toReviewDraft
import io.muzimi.studio.shared.net.userMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex

enum class RejectScope(val wire: String, val label: String) {
    COPY("copy", "文案"),
    PREVIEW("preview", "预览"),
    PACK_ITEMS("pack_items", "贴纸包条目"),
    TAGS("tags", "标签"),
    FULL("full", "全部"),
}

enum class QueueStatusFilter(val wire: String?, val label: String) {
    ALL(null, "全部状态"),
    DRAFT("draft", "草稿"),
    PENDING("pending_review", "待审核"),
    REJECTED("rejected", "已退回"),
    REVISING("revising", "修订中"),
    PUBLISHED("published", "已发布"),
    FAILED("failed", "失败"),
}

data class DraftFilter(
    val status: QueueStatusFilter = QueueStatusFilter.ALL,
    val artist: String = "",
    val character: String = "",
    val expiredOnly: Boolean = false,
) {
    fun toQuery(limit: Int, offset: Int): DraftQuery = DraftQuery(
        artist = artist.trim().ifBlank { null },
        character = character.trim().ifBlank { null },
        status = status.wire,
        isStale = if (expiredOnly) true else null,
        limit = limit,
        offset = offset,
    )
}

data class DraftQueueUiState(
    val profileId: String? = null,
    val filter: DraftFilter = DraftFilter(),
    val items: List<ReviewDraft> = emptyList(),
    val total: Int = 0,
    val limit: Int = 20,
    val offset: Int = 0,
    val loading: Boolean = false,
    val error: String? = null,
    val unauthorized: Boolean = false,
    val notice: String? = null,
    val actionBusy: String? = null,
    val detailKey: String? = null,
    val detail: DraftDetailResponse? = null,
    val detailLoading: Boolean = false,
    val detailError: String? = null,
) {
    val pageIndex: Int get() = if (limit > 0) offset / limit + 1 else 1
    val hasPrevious: Boolean get() = offset > 0
    val hasNext: Boolean get() = offset + items.size < total
}

/**
 * Suspending review queue controller. All remote calls are bound to one server profile;
 * switching profile bumps a generation so late responses are ignored and never mixed.
 * Mutations are single-flight and never retried automatically.
 */
class DraftReviewController {
    private val _state = MutableStateFlow(DraftQueueUiState())
    val state: StateFlow<DraftQueueUiState> = _state.asStateFlow()

    private val actionMutex = Mutex()
    private var generation: Long = 0L

    fun switchProfile(profileId: String?) {
        if (_state.value.profileId == profileId) return
        generation += 1
        val filter = _state.value.filter
        _state.value = DraftQueueUiState(profileId = profileId, filter = filter)
    }

    fun updateFilterLocally(filter: DraftFilter) {
        _state.update { it.copy(filter = filter) }
    }

    fun clearNotice() {
        _state.update { it.copy(notice = null) }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    suspend fun loadPage(
        client: ReviewClient,
        filter: DraftFilter = _state.value.filter,
        offset: Int = 0,
    ): ApiResult<io.muzimi.studio.shared.api.generated.DraftListResponse> {
        if (!isBound(client)) return switchedFailure()
        val myGeneration = generation
        val limit = _state.value.limit.coerceIn(1, 100)
        val safeOffset = offset.coerceAtLeast(0)
        _state.update {
            it.copy(
                filter = filter,
                loading = true,
                error = null,
                unauthorized = false,
            )
        }
        val result = client.listDrafts(filter.toQuery(limit, safeOffset))
        if (myGeneration != generation || _state.value.profileId != client.profileId) {
            return switchedFailure()
        }
        val page = result.successValueOrNull()
        if (page == null) {
            val failure = result.failureOrNull()
            val error = failure?.error
            _state.update {
                it.copy(
                    loading = false,
                    error = error?.userMessage() ?: "加载失败",
                    unauthorized = error is ApiError.Unauthorized,
                )
            }
            return result
        }
        _state.update {
            it.copy(
                filter = filter,
                items = page.items.map { item -> item.toReviewDraft() },
                total = page.total,
                limit = page.limit.coerceAtLeast(1),
                offset = page.offset.coerceAtLeast(0),
                loading = false,
                error = null,
                unauthorized = false,
            )
        }
        return result
    }

    suspend fun nextPage(client: ReviewClient) : ApiResult<io.muzimi.studio.shared.api.generated.DraftListResponse>? {
        val current = _state.value
        if (!current.hasNext) return null
        return loadPage(client, current.filter, current.offset + current.limit)
    }

    suspend fun previousPage(client: ReviewClient): ApiResult<io.muzimi.studio.shared.api.generated.DraftListResponse>? {
        val current = _state.value
        if (!current.hasPrevious) return null
        return loadPage(client, current.filter, (current.offset - current.limit).coerceAtLeast(0))
    }

    suspend fun loadDetail(client: ReviewClient, draftKey: String): ApiResult<DraftDetailResponse> {
        if (!isBound(client)) return switchedFailure()
        val myGeneration = generation
        _state.update {
            it.copy(detailKey = draftKey, detailLoading = true, detailError = null)
        }
        val result = client.getDraft(draftKey)
        if (myGeneration != generation || _state.value.profileId != client.profileId) {
            return switchedFailure()
        }
        val detail = result.successValueOrNull()
        if (detail == null) {
            _state.update {
                it.copy(
                    detailLoading = false,
                    detailError = result.failureOrNull()?.error?.userMessage() ?: "加载详情失败",
                )
            }
            return result
        }
        _state.update {
            if (it.detailKey != draftKey) it else it.copy(
                detailLoading = false,
                detailError = null,
                detail = detail,
            )
        }
        return result
    }

    suspend fun submitDraft(
        client: ReviewClient,
        draftKey: String,
        note: String = "",
    ): ApiResult<DraftSubmitResponse> {
        val trimmedNote = note.trim().take(2000)
        return runSingleAction(client, draftKey, "submit") {
            val result = client.submitDraft(draftKey, trimmedNote)
            val response = result.successValueOrNull()
            if (response != null) {
                applyDraftSummary(draftKey, response.draft, "已提交审核")
                result
            } else {
                val error = result.apiErrorOrNull()
                _state.update {
                    it.copy(
                        error = error?.userMessage() ?: "提交失败",
                        unauthorized = error is ApiError.Unauthorized,
                    )
                }
                result
            }
        }
    }

    suspend fun rejectDraft(
        client: ReviewClient,
        draftKey: String,
        feedback: String,
        scope: RejectScope,
    ): ApiResult<DraftRejectResponse> {
        if (feedback.trim().isEmpty()) {
            return ApiResult.Failure(ApiError.InvalidRequest("退回反馈不能为空（1..2000 字符）"))
        }
        if (feedback.length > 2000) {
            return ApiResult.Failure(ApiError.InvalidRequest("退回反馈不能超过 2000 字符"))
        }
        return runSingleAction(client, draftKey, "reject") {
            // Phase 4 always sends auto_revise=false; AI revision belongs to a later phase.
            val result = client.rejectDraft(
                draftKey = draftKey,
                feedback = feedback,
                scope = scope.wire,
                autoRevise = false,
            )
            val response = result.successValueOrNull()
            if (response != null) {
                applyDraftSummary(draftKey, response.draft, "已退回（未自动修订）")
                val warning = response.warnings.joinToString("；")
                if (warning.isNotBlank()) {
                    _state.update { it.copy(notice = "已退回（未自动修订）：$warning") }
                }
                result
            } else {
                val error = result.apiErrorOrNull()
                _state.update {
                    it.copy(
                        error = error?.userMessage() ?: "退回失败",
                        unauthorized = error is ApiError.Unauthorized,
                    )
                }
                result
            }
        }
    }

    suspend fun updateDraftCopy(
        client: ReviewClient,
        draftKey: String,
        telegramHtml: String,
        note: String = "",
    ): ApiResult<DraftCopyUpdateResponse> {
        val check = validateTelegramHtml(telegramHtml)
        if (!check.isValid) {
            return ApiResult.Failure(
                ApiError.InvalidRequest("文案 HTML 无效：${check.errors.joinToString("；")}"),
            )
        }
        return runSingleAction(client, draftKey, "copy") {
            val result = client.updateDraftCopy(draftKey, telegramHtml, note.trim().take(2000))
            val response = result.successValueOrNull()
            if (response != null) {
                applyDraftSummary(draftKey, response.draft, "文案已保存")
                _state.update { state ->
                    val detail = state.detail
                    if (detail != null && detail.draft.draftKey == draftKey) {
                        state.copy(detail = detail.copy(draft = response.draft, telegramHtml = telegramHtml))
                    } else {
                        state
                    }
                }
                if (response.warnings.isNotEmpty()) {
                    _state.update {
                        it.copy(notice = "文案已保存：${response.warnings.joinToString("；")}")
                    }
                }
                result
            } else {
                val error = result.apiErrorOrNull()
                _state.update {
                    it.copy(
                        error = error?.userMessage() ?: "保存文案失败",
                        unauthorized = error is ApiError.Unauthorized,
                    )
                }
                result
            }
        }
    }

    private suspend fun <T> runSingleAction(
        client: ReviewClient,
        draftKey: String,
        action: String,
        block: suspend () -> ApiResult<T>,
    ): ApiResult<T> {
        if (!isBound(client)) return switchedFailure()
        if (!actionMutex.tryLock()) {
            return ApiResult.Failure(ApiError.InvalidRequest("已有操作进行中，请勿重复点击"))
        }
        val myGeneration = generation
        try {
            if (!isBound(client)) return switchedFailure()
            _state.update { it.copy(actionBusy = "$action:$draftKey", error = null, notice = null) }
            val result = block()
            if (myGeneration != generation || _state.value.profileId != client.profileId) {
                return switchedFailure()
            }
            return result
        } finally {
            if (myGeneration == generation) {
                _state.update { it.copy(actionBusy = null) }
            }
            actionMutex.unlock()
        }
    }

    private fun applyDraftSummary(
        draftKey: String,
        summary: io.muzimi.studio.shared.api.generated.DraftSummary,
        notice: String,
    ) {
        val contract = summary.toReviewDraft()
        _state.update { state ->
            val updatedItems = state.items.map { item ->
                if (item.key == draftKey) {
                    item.copy(
                        summary = contract.summary,
                        currentCopy = item.currentCopy,
                        updatedLabel = contract.summary.updatedAt.ifBlank { item.updatedLabel },
                    )
                } else {
                    item
                }
            }
            val detail = state.detail
            val updatedDetail = if (detail != null && detail.draft.draftKey == draftKey) {
                detail.copy(draft = summary)
            } else {
                detail
            }
            state.copy(
                items = updatedItems,
                detail = updatedDetail,
                notice = notice,
                error = null,
                unauthorized = false,
            )
        }
    }

    private fun isBound(client: ReviewClient): Boolean =
        _state.value.profileId == client.profileId

    private fun switchedFailure(): ApiResult.Failure =
        ApiResult.Failure(ApiError.InvalidRequest("连接已切换，已忽略旧操作"))
}
