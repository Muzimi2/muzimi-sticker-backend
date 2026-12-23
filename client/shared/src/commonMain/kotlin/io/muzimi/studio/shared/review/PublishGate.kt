package io.muzimi.studio.shared.review

import io.muzimi.studio.shared.api.generated.DraftDetailResponse
import io.muzimi.studio.shared.api.generated.DraftPublishRequest
import io.muzimi.studio.shared.api.generated.DraftPublishResponse
import io.muzimi.studio.shared.api.generated.ReviewEventListResponse
import io.muzimi.studio.shared.api.generated.ReviewEventOut
import io.muzimi.studio.shared.contract.DraftMediaUrls
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.toContract
import io.muzimi.studio.shared.net.toDraftStatus
import io.muzimi.studio.shared.net.userMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

const val PUBLISH_TARGET_CHANNEL: String = "@muzimi2"

enum class PublishMediaChoice(val wire: String, val label: String) {
    ANIMATED("animated", "动画 MP4"),
    STATIC("static", "静态网格"),
    TEXT("text", "纯文本"),
}

data class PublishParams(
    val mediaType: PublishMediaChoice = PublishMediaChoice.ANIMATED,
    val disableNotification: Boolean = false,
)

data class PublishPrecheck(
    val id: String,
    val profileId: String,
    val draftKey: String,
    val status: String,
    val revisionId: Int?,
    val updatedAt: String,
    val publishedAt: String,
    val telegramHtml: String,
    val isStale: Boolean,
    val staleReason: String,
    val mediaUrls: DraftMediaUrls,
    val params: PublishParams,
    val channelId: String = PUBLISH_TARGET_CHANNEL,
    val mediaPaths: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val forceApproved: Boolean = false,
    val baselineEventIds: Set<Int> = emptySet(),
    /** One-use server preflight id returned by the dry-run; sent back on the confirmed execute. */
    val preflightId: String? = null,
) {
    val requiresRiskConfirmation: Boolean get() = isStale && !forceApproved
    val sendsForce: Boolean get() = isStale && forceApproved
}

sealed interface PublishGateState {
    data object Idle : PublishGateState
    data object Checking : PublishGateState
    data class NeedsRiskConfirmation(val precheck: PublishPrecheck) : PublishGateState
    data class PrecheckReady(val precheck: PublishPrecheck) : PublishGateState
    data object Rechecking : PublishGateState
    data class Executing(val precheck: PublishPrecheck) : PublishGateState
    data class Published(val precheck: PublishPrecheck, val response: DraftPublishResponse) : PublishGateState
    data class RecoveredPublished(val precheck: PublishPrecheck?, val detail: DraftDetailResponse) : PublishGateState
    data class AlreadyPublished(val message: String) : PublishGateState
    data class StaleConflict(val message: String) : PublishGateState
    data class ContentChanged(val message: String) : PublishGateState
    data class NotEligible(val message: String) : PublishGateState
    data class Unauthorized(val message: String) : PublishGateState
    data class Failed(val message: String) : PublishGateState
    data class UnknownResult(
        val message: String,
        val reconcileNote: String = "",
        val precheck: PublishPrecheck? = null,
    ) : PublishGateState
    data class Invalidated(val reason: String) : PublishGateState
}

val PublishGateState.isBusy: Boolean
    get() = this is PublishGateState.Checking ||
        this is PublishGateState.Rechecking ||
        this is PublishGateState.Executing

val PublishGateState.isTerminal: Boolean
    get() = this is PublishGateState.Published ||
        this is PublishGateState.RecoveredPublished ||
        this is PublishGateState.AlreadyPublished

/**
 * Two-step publish gate:
 * 1. preflight refreshes the draft, runs a dry-run (`execute=false, confirm=false`) against
 *    the fixed `@muzimi2` target, and validates the server echo.
 * 2. confirm is only allowed from a fresh precheck snapshot; it re-fetches the draft, checks
 *    revision/updated_at/copy/stale/media/target/params are unchanged, then sends both flags.
 * Stale drafts require an independent risk acknowledgement and a brand-new preflight.
 * The gate is single-flight, never retries, and locks duplicate sends after unknown results.
 */
class PublishGate(
    private val client: ReviewClient,
    private val draftKey: String,
) {
    private val _state = MutableStateFlow<PublishGateState>(PublishGateState.Idle)
    val state: StateFlow<PublishGateState> = _state.asStateFlow()

    private val boundProfileId: String = client.profileId
    private val entry = Mutex()
    private var generation: Long = 0L
    private var sequence: Long = 0L
    private var locked: Boolean = false
    private var currentParams: PublishParams? = null
    private var lastSnapshot: PublishPrecheck? = null

    val profileId: String get() = boundProfileId
    val isLocked: Boolean get() = locked

    private fun profileSwitched(): Boolean = client.profileId != boundProfileId

    /** Cancels any pending confirmation/precheck immediately; an in-flight execute becomes unknown. */
    fun invalidate(reason: String = "已取消") {
        invalidateInternal(reason)
    }

    private fun invalidateInternal(reason: String) {
        generation += 1
        currentParams = null
        val current = _state.value
        _state.value = when (current) {
            is PublishGateState.Executing -> {
                locked = true
                PublishGateState.UnknownResult(
                    message = "$reason：确认请求已发出，结果未知；禁止自动重试，请核对详情与审核记录。",
                    precheck = current.precheck,
                )
            }
            is PublishGateState.Published,
            is PublishGateState.RecoveredPublished,
            is PublishGateState.AlreadyPublished,
            is PublishGateState.UnknownResult -> current
            else -> PublishGateState.Invalidated(reason)
        }
    }

    /** Any publish parameter change invalidates an existing precheck/confirmation. */
    fun changeParams(params: PublishParams) {
        val previous = currentParams
        if (previous == params) return
        if (previous != null && !locked) {
            val current = _state.value
            if (current !is PublishGateState.Published &&
                current !is PublishGateState.RecoveredPublished &&
                current !is PublishGateState.AlreadyPublished &&
                current !is PublishGateState.UnknownResult
            ) {
                invalidate("发布参数已变化，请重新预检")
            }
        }
        currentParams = params
    }

    suspend fun preflight(
        params: PublishParams,
        forceApproved: Boolean = false,
    ): PublishGateState {
        if (profileSwitched()) {
            invalidateInternal("服务器连接档案已切换，请重新预检")
            return _state.value
        }
        if (locked) return _state.value
        if (!entry.tryLock()) return _state.value
        try {
            if (profileSwitched()) {
                invalidateInternal("服务器连接档案已切换，请重新预检")
                return _state.value
            }
            if (locked) return _state.value
            val previousParams = currentParams
            if (previousParams != null && previousParams != params) {
                generation += 1
            }
            val gen = ++generation
            currentParams = params
            _state.value = PublishGateState.Checking
            val detailResult = client.getDraft(draftKey)
            if (profileSwitched()) {
                invalidateInternal("服务器连接档案已切换，请重新预检")
                return _state.value
            }
            if (gen != generation) return _state.value
            val detail = detailResult.successValueOrNull()
            if (detail == null) {
                val failure = simpleFailure(
                    detailResult.apiErrorOrNull() ?: ApiError.Protocol("详情响应无效"),
                    "预检刷新详情失败",
                )
                _state.value = failure
                return failure
            }
            if (detail.draft.draftKey != draftKey) {
                val failure = PublishGateState.Failed("详情返回的草稿与当前草稿不一致，已停止预检")
                _state.value = failure
                return failure
            }
            val status = detail.draft.status
            if (status == "published") {
                locked = true
                val state = PublishGateState.AlreadyPublished("该草稿已发布，禁止重复发布。")
                _state.value = state
                return state
            }
            if (status != "draft" && status != "pending_review") {
                val state = PublishGateState.NotEligible(
                    "仅服务端 draft / pending_review 可预检，当前状态：${status.toDraftStatus().label}",
                )
                _state.value = state
                return state
            }
            val htmlCheck = validateTelegramHtml(detail.telegramHtml)
            if (!htmlCheck.isValid) {
                val state = PublishGateState.Failed("预检文案无效：${htmlCheck.errors.joinToString("；")}")
                _state.value = state
                return state
            }
            val mediaUrls = detail.draft.mediaUrls.toContract()
            if (detail.draft.channelId.isNotBlank() && detail.draft.channelId.trim() != PUBLISH_TARGET_CHANNEL) {
                val state = PublishGateState.Failed("草稿目标频道不是 $PUBLISH_TARGET_CHANNEL，已停止预检")
                _state.value = state
                return state
            }
            val request = DraftPublishRequest(
                execute = false,
                confirm = false,
                mediaType = params.mediaType.wire,
                channelId = PUBLISH_TARGET_CHANNEL,
                disableNotification = params.disableNotification,
                force = forceApproved && detail.draft.isStale,
            )
            val publishResult = client.publishDraft(draftKey, request)
            if (profileSwitched()) {
                invalidateInternal("服务器连接档案已切换，已丢弃过期预检")
                return _state.value
            }
            if (gen != generation) return _state.value
            val response = publishResult.successValueOrNull()
            if (response == null) {
                val state = simpleFailure(
                    publishResult.apiErrorOrNull() ?: ApiError.Protocol("预检响应无效"),
                    "预检失败",
                )
                _state.value = state
                return state
            }
            val validation = validateDryRunResponse(detail, response, params, mediaUrls, forceApproved)
            if (validation != null) {
                if (validation.second) locked = true
                _state.value = validation.first
                return validation.first
            }
            val staleWarnings = mutableListOf<String>()
            if (detail.draft.isStale) {
                staleWarnings += "草稿已过期/待重建：${detail.draft.staleReason.ifBlank { "贴纸内容已变更" }}"
            }
            staleWarnings += htmlCheck.warnings
            val warnings = (response.warnings + staleWarnings).distinct()
            val snapshot = PublishPrecheck(
                id = "pf-${++sequence}",
                profileId = boundProfileId,
                draftKey = draftKey,
                status = status,
                revisionId = detail.draft.currentRevisionId,
                updatedAt = detail.draft.updatedAt,
                publishedAt = detail.draft.publishedAt,
                telegramHtml = detail.telegramHtml,
                isStale = detail.draft.isStale,
                staleReason = detail.draft.staleReason,
                mediaUrls = mediaUrls,
                params = params,
                mediaPaths = response.mediaPaths,
                warnings = warnings,
                forceApproved = forceApproved && detail.draft.isStale,
                baselineEventIds = detail.recentEvents.map { it.eventId }.toSet(),
                preflightId = response.preflightId,
            )
            lastSnapshot = snapshot
            val next = if (snapshot.requiresRiskConfirmation) {
                PublishGateState.NeedsRiskConfirmation(snapshot)
            } else {
                PublishGateState.PrecheckReady(snapshot)
            }
            _state.value = next
            return next
        } finally {
            entry.unlock()
        }
    }

    /** Independent stale-risk acknowledgement; always triggers a brand-new refresh + dry-run. */
    suspend fun acknowledgeRisk(
        snapshotId: String,
        params: PublishParams,
    ): PublishGateState {
        if (profileSwitched()) {
            invalidateInternal("服务器连接档案已切换，请重新预检")
            return _state.value
        }
        val current = _state.value as? PublishGateState.NeedsRiskConfirmation
            ?: return _state.value
        if (current.precheck.id != snapshotId) {
            generation += 1
            val state = PublishGateState.Invalidated("过期风险确认对应旧预检，已作废")
            _state.value = state
            return state
        }
        if (current.precheck.params != params) {
            invalidate("发布参数已变化，请重新预检")
            return _state.value
        }
        return preflight(params, forceApproved = true)
    }

    suspend fun confirm(
        snapshotId: String? = null,
        params: PublishParams? = null,
    ): PublishGateState {
        if (profileSwitched()) {
            invalidateInternal("服务器连接档案已切换，请重新预检")
            return _state.value
        }
        if (locked) return _state.value
        if (!entry.tryLock()) return _state.value
        try {
            if (profileSwitched()) {
                invalidateInternal("服务器连接档案已切换，请重新预检")
                return _state.value
            }
            if (locked) return _state.value
            val ready = _state.value as? PublishGateState.PrecheckReady ?: return _state.value
            val snapshot = ready.precheck
            if (snapshotId != null && snapshot.id != snapshotId) {
                val state = PublishGateState.Invalidated("确认框对应旧预检，已作废")
                _state.value = state
                return state
            }
            val activeParams = params ?: currentParams ?: snapshot.params
            if (activeParams != snapshot.params) {
                generation += 1
                val state = PublishGateState.Invalidated("发布参数已变化，已作废确认")
                _state.value = state
                return state
            }
            if (snapshot.isStale) {
                if (!snapshot.forceApproved) {
                    val state = PublishGateState.Invalidated("过期草稿需先独立确认风险并重新预检")
                    _state.value = state
                    return state
                }
                if (snapshotId == null) {
                    val state = PublishGateState.Invalidated("过期强发需确认对应预检编号")
                    _state.value = state
                    return state
                }
            }
            val gen = ++generation
            _state.value = PublishGateState.Rechecking
            val freshResult = client.getDraft(draftKey)
            if (profileSwitched()) {
                invalidateInternal("服务器连接档案已切换，请重新预检")
                return _state.value
            }
            if (gen != generation) return _state.value
            val fresh = freshResult.successValueOrNull()
            if (fresh == null) {
                val state = simpleFailure(
                    freshResult.apiErrorOrNull() ?: ApiError.Protocol("复查响应无效"),
                    "发布前复查失败",
                )
                _state.value = state
                return state
            }
            val diff = diffAgainstSnapshot(snapshot, fresh)
            if (diff.isNotEmpty()) {
                val state = PublishGateState.ContentChanged(
                    "复查发现内容已变化（${diff.joinToString("、")}），已作废确认，请重新预检。",
                )
                _state.value = state
                return state
            }
            if (gen != generation) return _state.value
            _state.value = PublishGateState.Executing(snapshot)
            val request = DraftPublishRequest(
                execute = true,
                confirm = true,
                preflightId = snapshot.preflightId,
                mediaType = snapshot.params.mediaType.wire,
                channelId = PUBLISH_TARGET_CHANNEL,
                disableNotification = snapshot.params.disableNotification,
                force = snapshot.sendsForce,
            )
            val result = client.publishDraft(draftKey, request)
            if (profileSwitched()) {
                locked = true
                val current = _state.value
                if (current !is PublishGateState.UnknownResult) {
                    val state = PublishGateState.UnknownResult(
                        message = "服务器连接档案在发布请求期间切换，结果未知；禁止重复发送，请核对详情与审核记录。",
                        precheck = snapshot,
                    )
                    _state.value = state
                    return state
                }
                return current
            }
            if (gen != generation) {
                val current = _state.value
                if (current !is PublishGateState.UnknownResult) {
                    locked = true
                    val state = PublishGateState.UnknownResult(
                        message = "确认已作废且发布请求已发出，结果未知；禁止重复发送，请核对详情与审核记录。",
                        precheck = snapshot,
                    )
                    _state.value = state
                    return state
                }
                return current
            }
            val response = result.successValueOrNull()
            val next = if (response != null) {
                handleExecuteSuccess(response, snapshot)
            } else {
                handleExecuteFailure(
                    result.apiErrorOrNull() ?: ApiError.Protocol("发布响应无效"),
                    snapshot,
                )
            }
            _state.value = next
            return next
        } finally {
            entry.unlock()
        }
    }

    /**
     * After a timeout/unknown execute result, inspect draft detail and review events.
     * Never sends another publish request.
     */
    suspend fun reconcileUnknown(): PublishGateState = reconcileUnknown(client)

    suspend fun reconcileUnknown(reconcileClient: ReviewClient): PublishGateState {
        val unknown = _state.value as? PublishGateState.UnknownResult ?: return _state.value
        if (profileSwitched() || reconcileClient.profileId != boundProfileId) {
            locked = true
            val state = unknown.copy(
                reconcileNote = "服务器连接档案已切换，已停止核对；仍锁定禁止重复发送，请切回原档案或到作品库核对。",
            )
            _state.value = state
            return state
        }
        if (!entry.tryLock()) return _state.value
        try {
            val current = _state.value as? PublishGateState.UnknownResult ?: return _state.value
            val snapshot = current.precheck ?: lastSnapshot
            val baseline = snapshot?.baselineEventIds ?: emptySet()
            val detailResult = reconcileClient.getDraft(draftKey)
            val eventsResult = reconcileClient.listDraftEvents(draftKey)
            if (profileSwitched() || reconcileClient.profileId != boundProfileId) {
                locked = true
                val state = current.copy(
                    reconcileNote = "服务器连接档案已切换，已停止核对；仍锁定禁止重复发送，请切回原档案或到作品库核对。",
                )
                _state.value = state
                return state
            }
            val detail = detailResult.successValueOrNull()
            val events = eventsResult.successValueOrNull()?.items.orEmpty()
            if (detail != null && (detail.draft.status == "published" ||
                    (snapshot != null && detail.draft.publishedAt != snapshot.publishedAt && detail.draft.publishedAt.isNotBlank()))
            ) {
                locked = true
                val state = PublishGateState.RecoveredPublished(snapshot, detail)
                _state.value = state
                return state
            }
            if (hasNewEvent(events, "approved_published", baseline)) {
                locked = true
                val state = if (detail != null) {
                    PublishGateState.RecoveredPublished(snapshot, detail)
                } else {
                    PublishGateState.UnknownResult(
                        message = unknown.message,
                        reconcileNote = "审核记录已出现 approved_published，但详情刷新失败；仍禁止重复发送。",
                        precheck = snapshot,
                    )
                }
                _state.value = state
                return state
            }
            if (hasNewEvent(events, "publish_uncertain", baseline)) {
                val failureNote = (eventsResult as? ApiResult.Failure)?.error?.let { "审核记录查询失败：${it.userMessage()}" }
                val state = PublishGateState.UnknownResult(
                    message = current.message,
                    reconcileNote = buildString {
                        if (failureNote != null) append("$failureNote。")
                        append("审核记录显示上次发布结果待核对；请先在频道确认，仍禁止自动重试。")
                    },
                    precheck = snapshot,
                )
                _state.value = state
                return state
            }
            if (hasNewEvent(events, "publish_failed", baseline) ||
                hasNewEvent(events, "publish_not_sent", baseline) ||
                (detail != null && (detail.draft.status == "failed" || detail.draft.errorMsg.isNotBlank()))
            ) {
                val message = detail?.draft?.errorMsg?.ifBlank { null }
                    ?: "审核记录显示发布失败或未发送"
                locked = false
                val state = PublishGateState.Failed("核对结果：发布失败（$message）")
                _state.value = state
                return state
            }
            val failureNote = listOfNotNull(
                (detailResult as? ApiResult.Failure)?.error?.let { "详情查询失败：${it.userMessage()}" },
                (eventsResult as? ApiResult.Failure)?.error?.let { "审核记录查询失败：${it.userMessage()}" },
            ).joinToString("；")
            val state = PublishGateState.UnknownResult(
                message = current.message,
                reconcileNote = buildString {
                    if (failureNote.isNotBlank()) append("$failureNote。")
                    append("详情与审核记录均未发现新的发布成功或失败记录，仍锁定重复发送。")
                },
                precheck = snapshot,
            )
            _state.value = state
            return state
        } finally {
            entry.unlock()
        }
    }

    private fun validateDryRunResponse(
        detail: DraftDetailResponse,
        response: DraftPublishResponse,
        params: PublishParams,
        mediaUrls: DraftMediaUrls,
        forceApproved: Boolean,
    ): Pair<PublishGateState, Boolean>? {
        if (response.draftKey != draftKey) {
            return PublishGateState.Failed("预检返回的草稿键不一致，已停止") to false
        }
        if (!response.dryRun || response.executed) {
            return PublishGateState.UnknownResult(
                message = "预检请求返回了非预期执行状态（dry_run=${response.dryRun}，executed=${response.executed}），已锁定禁止重复发布，请核对服务端记录。",
                precheck = lastSnapshot,
            ) to true
        }
        val staleRiskOnly = !forceApproved && detail.draft.isStale &&
            response.errorMsg.trim() == "Draft is stale; rebuild preview first."
        if (!response.valid && !staleRiskOnly) {
            val reason = response.errorMsg
                .ifBlank { response.warnings.joinToString("；") }
                .ifBlank { "服务器预检返回 valid=false" }
            return PublishGateState.Failed("预检未通过：${reason.take(300)}") to false
        }
        if (response.channelId.trim() != PUBLISH_TARGET_CHANNEL) {
            return PublishGateState.Failed("预检目标频道 ${response.channelId} 不是 $PUBLISH_TARGET_CHANNEL") to false
        }
        if (response.mediaType != params.mediaType.wire) {
            return PublishGateState.Failed("预检媒体类型 ${response.mediaType} 与请求 ${params.mediaType.wire} 不一致") to false
        }
        if (response.telegramHtml != detail.telegramHtml) {
            return PublishGateState.Failed("预检返回文案与最新详情不一致，已拒绝确认") to false
        }
        if (response.errorMsg.isNotBlank() && !staleRiskOnly) {
            return PublishGateState.Failed("预检返回错误：${response.errorMsg.take(300)}") to false
        }
        if (params.mediaType != PublishMediaChoice.TEXT) {
            val expectedUrl = when (params.mediaType) {
                PublishMediaChoice.ANIMATED -> mediaUrls.animatedGridUrl
                PublishMediaChoice.STATIC -> mediaUrls.staticGridUrl
                PublishMediaChoice.TEXT -> null
            }
            if (expectedUrl.isNullOrBlank() || response.mediaPaths.isEmpty()) {
                return PublishGateState.Failed("预检未找到对应媒体文件（${params.mediaType.label}），已拒绝确认") to false
            }
        }
        return null
    }

    private fun diffAgainstSnapshot(snapshot: PublishPrecheck, fresh: DraftDetailResponse): List<String> {
        val changed = mutableListOf<String>()
        val draft = fresh.draft
        if (draft.draftKey != snapshot.draftKey) changed += "草稿键"
        if (draft.status != snapshot.status) {
            if (draft.status == "published") {
                changed += "状态（已发布）"
            } else {
                changed += "状态"
            }
        }
        if (draft.currentRevisionId != snapshot.revisionId) changed += "修订号"
        if (draft.updatedAt != snapshot.updatedAt) changed += "更新时间"
        if (fresh.telegramHtml != snapshot.telegramHtml) changed += "文案"
        if (draft.isStale != snapshot.isStale) changed += "过期状态"
        if (draft.isStale && draft.staleReason != snapshot.staleReason) changed += "过期原因"
        if (draft.mediaUrls.toContract() != snapshot.mediaUrls) changed += "媒体"
        val target = PUBLISH_TARGET_CHANNEL
        if (draft.channelId.isNotBlank() && draft.channelId.trim() != target) changed += "目标频道"
        if (snapshot.channelId != target) changed += "预检目标频道"
        if (draft.publishedAt != snapshot.publishedAt) changed += "发布记录"
        return changed
    }

    private fun handleExecuteFailure(error: ApiError, snapshot: PublishPrecheck): PublishGateState =
        when (error) {
            is ApiError.Unauthorized -> PublishGateState.Unauthorized("401 未授权：${error.message}")
            is ApiError.Http -> when (error.status) {
                409 -> classify409(error.message)
                400 -> PublishGateState.Failed("发布请求无效：${error.message}")
                401 -> PublishGateState.Unauthorized("401 未授权：${error.message}")
                else -> {
                    locked = true
                    PublishGateState.UnknownResult(
                        message = "HTTP ${error.status}：${error.message}。发布结果未知，已锁定禁止重复发送。",
                        precheck = snapshot,
                    )
                }
            }
            is ApiError.Network -> {
                locked = true
                PublishGateState.UnknownResult(
                    message = "请求超时或网络中断（${error.message}），结果未知；禁止自动重试，请核对详情与审核记录。",
                    precheck = snapshot,
                )
            }
            is ApiError.Protocol -> {
                locked = true
                PublishGateState.UnknownResult(
                    message = "响应解析失败（${error.message}），结果未知；已锁定禁止重复发送，请核对详情与审核记录。",
                    precheck = snapshot,
                )
            }
            is ApiError.InvalidRequest -> {
                locked = true
                PublishGateState.UnknownResult(
                    message = "请求状态不确定（${error.message}），已锁定禁止重复发送，请核对详情与审核记录。",
                    precheck = snapshot,
                )
            }
        }

    private fun classify409(message: String): PublishGateState {
        val lower = message.lowercase()
        return when {
            lower.contains("already published") || lower.contains("已发布") || lower.contains("re-publish") -> {
                locked = true
                PublishGateState.AlreadyPublished("409：草稿已发布，禁止重复发布（$message）")
            }
            lower.contains("stale") || lower.contains("过期") || lower.contains("rebuild preview") -> {
                PublishGateState.StaleConflict(
                    "409：草稿已过期/待重建（$message）。需独立风险确认并重新预检后才能强发。",
                )
            }
            lower.contains("preflight") -> PublishGateState.Invalidated(
                "409：预检已缺失、过期或内容已变化（$message）。未执行发布，请重新预检后再确认。",
            )
            else -> {
                locked = true
                PublishGateState.UnknownResult(
                    message = "409 冲突无法判定已发布或过期：$message。已锁定禁止重复发送，请核对详情与审核记录。",
                )
            }
        }
    }

    private fun handleExecuteSuccess(
        response: DraftPublishResponse,
        snapshot: PublishPrecheck,
    ): PublishGateState {
        if (response.dryRun) {
            locked = true
            return PublishGateState.UnknownResult(
                message = "执行请求返回 dry_run=true（非预期），已锁定禁止重复发送，请核对详情与审核记录。",
                precheck = snapshot,
            )
        }
        if (!response.executed) {
            val lower = response.errorMsg.lowercase()
            val uncertainResult = response.status == "uncertain" ||
                lower.contains("uncertain") ||
                response.errorMsg.contains("待核对")
            if (uncertainResult) {
                locked = true
                return PublishGateState.UnknownResult(
                    message = "发布结果未确认（${response.errorMsg.ifBlank { "状态 uncertain" }}），已锁定禁止重复发送；请核对频道记录与作品档案后再人工处理。",
                    reconcileNote = response.publicationId?.let { "作品档案记录：$it（可在作品库核对或人工确认结果）" }.orEmpty(),
                    precheck = snapshot,
                )
            }
            return PublishGateState.Failed(
                "服务器未执行发布：${response.errorMsg.ifBlank { "executed=false" }}",
            )
        }
        val problems = mutableListOf<String>()
        if (!response.valid) problems += "valid=false"
        if (response.draftKey != snapshot.draftKey) problems += "草稿键"
        if (response.channelId.trim() != PUBLISH_TARGET_CHANNEL) problems += "目标频道"
        if (response.mediaType != snapshot.params.mediaType.wire) problems += "媒体类型"
        if (response.telegramHtml != snapshot.telegramHtml) problems += "文案"
        if (response.errorMsg.isNotBlank()) problems += "error_msg"
        if (response.status != "published") problems += "状态=${response.status}"
        if (response.messageIds.isEmpty()) problems += "消息 ID"
        if (problems.isNotEmpty()) {
            locked = true
            return PublishGateState.UnknownResult(
                message = "执行结果与预检不一致（${problems.joinToString("、")}），已锁定禁止重复发送，请核对详情与审核记录。",
                precheck = snapshot,
            )
        }
        locked = true
        return PublishGateState.Published(snapshot, response)
    }

    private fun simpleFailure(error: ApiError, prefix: String): PublishGateState = when (error) {
        is ApiError.Unauthorized -> PublishGateState.Unauthorized("401 未授权：${error.message}")
        else -> PublishGateState.Failed("$prefix：${error.userMessage()}")
    }

    private fun hasNewEvent(
        events: List<ReviewEventOut>,
        eventType: String,
        baseline: Set<Int>,
    ): Boolean = events.any { it.eventType == eventType && it.eventId !in baseline }
}
