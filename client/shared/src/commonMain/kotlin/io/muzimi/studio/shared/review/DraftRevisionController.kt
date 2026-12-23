package io.muzimi.studio.shared.review

import io.muzimi.studio.shared.api.generated.DraftAIReviseResponse
import io.muzimi.studio.shared.api.generated.DraftCopyUpdateResponse
import io.muzimi.studio.shared.api.generated.DraftDetailResponse
import io.muzimi.studio.shared.api.generated.DraftRebuildPreviewRequest
import io.muzimi.studio.shared.api.generated.DraftRevisionOut
import io.muzimi.studio.shared.api.generated.DraftTemplateLockedFields
import io.muzimi.studio.shared.api.generated.DraftTemplatePreviewRequest
import io.muzimi.studio.shared.api.generated.DraftTemplatePreviewResponse
import io.muzimi.studio.shared.api.generated.JobAcceptedResponse
import io.muzimi.studio.shared.api.generated.PreviewConfig
import io.muzimi.studio.shared.api.generated.ReviewEventOut
import io.muzimi.studio.shared.api.generated.RevisionRestoreResponse
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.userMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex

const val MAX_PINNED_PREVIEW_STICKERS: Int = 20
const val MAX_PREVIEW_TILES: Int = 20
const val MAX_TEMPLATE_FEEDBACK: Int = 2000

val TEMPLATE_NAMES: Set<String> = setOf("standard", "minimal", "collection")
val TEMPLATE_MODES: Set<String> = setOf("strict", "polish")

fun templateNameLabel(name: String): String = when (name) {
    "standard" -> "标准"
    "minimal" -> "极简"
    "collection" -> "合集"
    else -> name
}

fun templateModeLabel(mode: String): String = when (mode) {
    "strict" -> "严格"
    "polish" -> "润色"
    else -> mode
}

/** Mirrors the server's locked-metadata checks so a tampered/incomplete candidate never reaches PUT. */
fun validateTemplateCandidate(
    lockedFields: DraftTemplateLockedFields,
    proposedHtml: String,
): List<String> {
    val errors = mutableListOf<String>()
    val characterName = lockedFields.characterName.trim()
    val artistName = lockedFields.artistName.trim()
    if (characterName.isEmpty()) errors += "锁定元数据缺少角色名"
    if (artistName.isEmpty()) errors += "锁定元数据缺少画师名"
    if (lockedFields.totalStickers <= 0) errors += "锁定元数据贴纸总数无效"
    if (lockedFields.versionCounts.isEmpty()) {
        errors += "锁定元数据缺少版本计数"
    } else {
        if (lockedFields.versionCounts.keys.any { it.isBlank() }) errors += "锁定元数据版本名无效"
        if (lockedFields.versionCounts.values.any { it <= 0 }) errors += "锁定元数据版本计数无效"
        if (lockedFields.versionCounts.values.sum() != lockedFields.totalStickers) {
            errors += "锁定元数据版本计数合计与贴纸总数不一致"
        }
    }
    if (lockedFields.packLinks.isEmpty()) {
        errors += "锁定元数据缺少贴纸包链接"
    } else {
        lockedFields.packLinks.forEach { url ->
            val lower = url.trim().lowercase()
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
                errors += "锁定元数据贴纸包链接无效：${url.take(60)}"
            }
        }
    }
    if (lockedFields.hashtags.isEmpty() || lockedFields.hashtags.any { it.isBlank() }) {
        errors += "锁定元数据缺少标签"
    }
    if (errors.isNotEmpty()) return errors
    val plain = telegramPlainText(proposedHtml)
    if (characterName !in plain) errors += "候选文案缺少锁定角色名"
    if (artistName !in plain) errors += "候选文案缺少锁定画师名"
    if (lockedFields.totalStickers.toString() !in plain) errors += "候选文案缺少锁定贴纸总数"
    lockedFields.versionCounts.forEach { (version, count) ->
        if ("$version（${count}张）" !in plain) errors += "候选文案缺少锁定版本：$version"
    }
    lockedFields.hashtags.forEach { tag ->
        if (tag !in plain) errors += "候选文案缺少锁定标签：$tag"
    }
    lockedFields.packLinks.forEach { url ->
        if ("href=\"${escapeHtmlAttribute(url)}\"" !in proposedHtml) {
            errors += "候选文案缺少锁定贴纸包链接"
        }
    }
    return errors
}

private fun escapeHtmlAttribute(text: String): String = buildString {
    for (ch in text) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#x27;")
            else -> append(ch)
        }
    }
}

private fun telegramPlainText(htmlText: String): String {
    val stripped = buildString {
        var index = 0
        while (index < htmlText.length) {
            val ch = htmlText[index]
            if (ch == '<') {
                val close = htmlText.indexOf('>', index + 1)
                if (close < 0) {
                    append(htmlText.substring(index))
                    break
                }
                index = close + 1
            } else {
                append(ch)
                index += 1
            }
        }
    }
    val entity = Regex("&(#x[0-9A-Fa-f]+|#[0-9]+|[A-Za-z]+);")
    return entity.replace(stripped) { match ->
        when (val body = match.groupValues[1]) {
            "amp" -> "&"
            "lt" -> "<"
            "gt" -> ">"
            "quot" -> "\""
            "apos" -> "'"
            else -> when {
                body.startsWith("#x") -> body.drop(2).toIntOrNull(16)?.toChar()?.toString() ?: match.value
                body.startsWith("#") -> body.drop(1).toIntOrNull()?.toChar()?.toString() ?: match.value
                else -> match.value
            }
        }
    }
}

enum class DiffLineKind { SAME, ADDED, REMOVED }

data class DiffLine(
    val kind: DiffLineKind,
    val text: String,
    val oldLine: Int?,
    val newLine: Int?,
)

/** Deterministic line LCS diff; same lines keep both numbers, deletions/additions are explicit. */
fun computeLineDiff(original: String, proposed: String): List<DiffLine> {
    val oldLines = original.split('\n')
    val newLines = proposed.split('\n')
    val n = oldLines.size
    val m = newLines.size
    val lcs = Array(n + 1) { IntArray(m + 1) }
    for (i in n - 1 downTo 0) {
        for (j in m - 1 downTo 0) {
            lcs[i][j] = if (oldLines[i] == newLines[j]) {
                lcs[i + 1][j + 1] + 1
            } else {
                maxOf(lcs[i + 1][j], lcs[i][j + 1])
            }
        }
    }
    val result = mutableListOf<DiffLine>()
    var i = 0
    var j = 0
    while (i < n && j < m) {
        when {
            oldLines[i] == newLines[j] -> {
                result += DiffLine(DiffLineKind.SAME, oldLines[i], i + 1, j + 1)
                i += 1
                j += 1
            }
            lcs[i + 1][j] >= lcs[i][j + 1] -> {
                result += DiffLine(DiffLineKind.REMOVED, oldLines[i], i + 1, null)
                i += 1
            }
            else -> {
                result += DiffLine(DiffLineKind.ADDED, newLines[j], null, j + 1)
                j += 1
            }
        }
    }
    while (i < n) {
        result += DiffLine(DiffLineKind.REMOVED, oldLines[i], i + 1, null)
        i += 1
    }
    while (j < m) {
        result += DiffLine(DiffLineKind.ADDED, newLines[j], null, j + 1)
        j += 1
    }
    return result
}

data class PreviewSelection(
    val maxTiles: Int = 20,
    val fps: Int = 15,
    val durationS: Double = 3.0,
    val pinned: List<String> = emptyList(),
    val excluded: List<String> = emptyList(),
    val withAnimated: Boolean = true,
) {
    fun normalized(validKeys: Set<String>? = null): PreviewSelection {
        val cleanPins = pinned
            .map { it.trim() }
            .filter { it.isNotEmpty() && (validKeys == null || it in validKeys) }
            .distinct()
            .take(MAX_PINNED_PREVIEW_STICKERS)
        val pinSet = cleanPins.toSet()
        val cleanExcluded = excluded
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in pinSet && (validKeys == null || it in validKeys) }
            .distinct()
        return copy(
            maxTiles = maxTiles.coerceIn(1, MAX_PREVIEW_TILES),
            fps = fps.coerceIn(5, 30),
            durationS = durationS.coerceIn(0.5, 10.0),
            pinned = cleanPins,
            excluded = cleanExcluded,
        )
    }
}

fun PreviewSelection.togglePin(itemKey: String): PreviewSelection {
    val key = itemKey.trim()
    if (key.isEmpty()) return this
    val current = normalized()
    if (key in current.pinned) return current.copy(pinned = current.pinned.filter { it != key })
    if (current.pinned.size >= MAX_PINNED_PREVIEW_STICKERS) return current
    return current.copy(
        pinned = current.pinned + key,
        excluded = current.excluded.filter { it != key },
    )
}

fun PreviewSelection.toggleExclude(itemKey: String): PreviewSelection {
    val key = itemKey.trim()
    if (key.isEmpty()) return this
    val current = normalized()
    if (key in current.excluded) return current.copy(excluded = current.excluded.filter { it != key })
    return current.copy(
        pinned = current.pinned.filter { it != key },
        excluded = current.excluded + key,
    )
}

fun PreviewConfig.toSelection(): PreviewSelection = PreviewSelection(
    maxTiles = maxTiles,
    fps = fps,
    durationS = durationS,
    pinned = pinnedItemKeys,
    excluded = excludedItemKeys,
    withAnimated = withAnimated,
).normalized()

fun PreviewSelection.toRequest(): DraftRebuildPreviewRequest = DraftRebuildPreviewRequest(
    maxTiles = maxTiles,
    fps = fps,
    durationS = durationS,
    pinnedItemKeys = pinned,
    excludedItemKeys = excluded,
    withAnimated = withAnimated,
)

data class PreviewStickerChoice(
    val itemKey: String,
    val packName: String,
    val mediaUrl: String? = null,
    val thumbnailUrl: String? = null,
    val label: String = "",
)

data class AiRevisionCandidate(
    val id: Long,
    val profileId: String,
    val draftKey: String,
    val baselineRevisionId: Int?,
    val feedback: String,
    val originalHtml: String,
    val proposedHtml: String,
    val diffSummary: String,
    val modelUsed: String,
    val warnings: List<String>,
    val lines: List<DiffLine>,
)

data class TemplateRevisionCandidate(
    val id: Long,
    val profileId: String,
    val draftKey: String,
    val template: String,
    val mode: String,
    val feedback: String,
    val baselineRevisionId: Int?,
    val originalHtml: String,
    val proposedHtml: String,
    val lockedFields: DraftTemplateLockedFields,
    val diffSummary: String,
    val modelUsed: String,
    val warnings: List<String>,
    val lines: List<DiffLine>,
)

data class RebuildJobState(
    val jobId: String,
    val draftKey: String,
    val status: String = "queued",
    val error: String? = null,
) {
    val isActive: Boolean get() = status == "queued" || status == "running"
    val isTerminal: Boolean get() = status == "succeeded" || status == "failed" || status == "cancelled"
}

data class DraftRevisionState(
    val profileId: String? = null,
    val draftKey: String? = null,
    val detail: DraftDetailResponse? = null,
    val detailLoading: Boolean = false,
    val detailError: String? = null,
    val revisions: List<DraftRevisionOut> = emptyList(),
    val events: List<ReviewEventOut> = emptyList(),
    val historyLoading: Boolean = false,
    val historyError: String? = null,
    val actionBusy: String? = null,
    val error: String? = null,
    val notice: String? = null,
    val unauthorized: Boolean = false,
    val candidate: AiRevisionCandidate? = null,
    val candidateConflict: String? = null,
    val templateCandidate: TemplateRevisionCandidate? = null,
    val templateConflict: String? = null,
    val previewItems: List<PreviewStickerChoice> = emptyList(),
    val previewItemsLoading: Boolean = false,
    val previewItemsError: String? = null,
    val previewSelection: PreviewSelection = PreviewSelection(),
    val rebuildJob: RebuildJobState? = null,
) {
    val currentRevisionId: Int? get() = detail?.draft?.currentRevisionId
}

/**
 * Per-draft revision workspace: AI preview (always apply=false), confirmed save via PUT copy,
 * history/restore, and preview rebuild selection. Every action is profile/draft generation
 * bound, single-flight, never auto-retries, and never silently regenerates copy.
 */
class DraftRevisionController {
    private val _state = MutableStateFlow(DraftRevisionState())
    val state: StateFlow<DraftRevisionState> = _state.asStateFlow()

    private val actionMutex = Mutex()
    private var generation: Long = 0L
    private var detailToken: Long = 0L
    private var candidateSequence: Long = 0L

    fun switchProfile(profileId: String?) {
        if (_state.value.profileId == profileId) return
        generation += 1
        detailToken += 1
        _state.value = DraftRevisionState(profileId = profileId)
    }

    fun clearNotice() {
        _state.update { it.copy(notice = null) }
    }

    fun clearError() {
        _state.update { it.copy(error = null, candidateConflict = null, templateConflict = null) }
    }

    fun discardCandidate() {
        _state.update { it.copy(candidate = null, candidateConflict = null) }
    }

    fun discardTemplateCandidate() {
        _state.update { it.copy(templateCandidate = null, templateConflict = null) }
    }

    suspend fun openDraft(client: ReviewClient, draftKey: String): ApiResult<DraftDetailResponse> {
        if (!isBound(client)) return switchedFailure()
        val myGen = generation
        val myToken = ++detailToken
        val sameDraft = _state.value.draftKey == draftKey
        _state.update { previous ->
            val base = if (sameDraft && previous.draftKey == draftKey) {
                previous
            } else {
                previous.copy(
                    draftKey = draftKey,
                    detail = null,
                    detailError = null,
                    revisions = emptyList(),
                    events = emptyList(),
                    historyError = null,
                    candidate = null,
                    candidateConflict = null,
                    templateCandidate = null,
                    templateConflict = null,
                    previewItems = emptyList(),
                    previewItemsLoading = false,
                    previewItemsError = null,
                    previewSelection = PreviewSelection(),
                    rebuildJob = null,
                    error = null,
                    notice = null,
                    unauthorized = false,
                )
            }
            base.copy(
                draftKey = draftKey,
                detailLoading = true,
                detailError = null,
                historyLoading = false,
                previewItemsLoading = false,
                actionBusy = null,
            )
        }
        val detailResult = client.getDraft(draftKey)
        if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
        val detail = detailResult.successValueOrNull()
        if (detail == null) {
            val error = detailResult.apiErrorOrNull()
            _state.update { state ->
                if (state.draftKey != draftKey) state else state.copy(
                    detailLoading = false,
                    detailError = error?.userMessage() ?: "加载详情失败",
                    unauthorized = error is ApiError.Unauthorized,
                )
            }
            return detailResult
        }
        if (detail.draft.draftKey != draftKey) {
            val message = "详情返回的草稿与当前草稿不一致"
            _state.update { it.copy(detailLoading = false, detailError = message) }
            return ApiResult.Failure(ApiError.Protocol(message))
        }
        applyFreshDetail(detail, draftKey)
        loadHistoryInternal(client, draftKey, myGen, myToken)
        return detailResult
    }

    suspend fun loadHistory(client: ReviewClient, draftKey: String): ApiResult<Unit> {
        if (!isBound(client)) return switchedFailure()
        if (_state.value.draftKey != draftKey) {
            return ApiResult.Failure(ApiError.InvalidRequest("草稿已切换，请重新打开"))
        }
        return loadHistoryInternal(client, draftKey, generation, detailToken)
    }

    private suspend fun loadHistoryInternal(
        client: ReviewClient,
        draftKey: String,
        myGen: Long,
        myToken: Long,
    ): ApiResult<Unit> {
        _state.update { state ->
            if (state.draftKey != draftKey) state else state.copy(
                historyLoading = true,
                historyError = null,
                unauthorized = false,
            )
        }
        val revisionsResult = client.listDraftRevisions(draftKey)
        if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
        val revisionsPage = revisionsResult.successValueOrNull()
        if (revisionsPage == null) {
            val error = revisionsResult.apiErrorOrNull()
            _state.update { state ->
                if (state.draftKey != draftKey) state else state.copy(
                    historyLoading = false,
                    historyError = error?.userMessage() ?: "加载修订历史失败",
                    unauthorized = error is ApiError.Unauthorized,
                )
            }
            return ApiResult.Failure(error ?: ApiError.Protocol("修订历史响应无效"))
        }
        val sortedRevisions = revisionsPage.items.sortedWith(
            compareByDescending<DraftRevisionOut> { it.revisionNo }.thenByDescending { it.revisionId },
        )
        _state.update { state ->
            if (state.draftKey != draftKey) state else state.copy(revisions = sortedRevisions)
        }
        val eventsResult = client.listDraftEvents(draftKey)
        if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
        val eventsPage = eventsResult.successValueOrNull()
        if (eventsPage == null) {
            val error = eventsResult.apiErrorOrNull()
            _state.update { state ->
                if (state.draftKey != draftKey) state else state.copy(
                    historyLoading = false,
                    historyError = error?.userMessage() ?: "加载审核事件失败",
                    unauthorized = error is ApiError.Unauthorized,
                )
            }
            return ApiResult.Failure(error ?: ApiError.Protocol("审核事件响应无效"))
        }
        val sortedEvents = eventsPage.items.sortedByDescending { it.eventId }
        _state.update { state ->
            if (state.draftKey != draftKey) state else state.copy(
                events = sortedEvents,
                historyLoading = false,
                historyError = null,
                unauthorized = false,
            )
        }
        return ApiResult.Success(Unit)
    }

    suspend fun requestAiRevision(
        client: ReviewClient,
        draftKey: String,
        feedback: String,
    ): ApiResult<DraftAIReviseResponse> {
        if (!isBound(client)) return switchedFailure()
        if (_state.value.draftKey != draftKey) {
            return ApiResult.Failure(ApiError.InvalidRequest("草稿已切换，请重新打开"))
        }
        val trimmedFeedback = feedback.trim()
        if (trimmedFeedback.isEmpty()) {
            return ApiResult.Failure(ApiError.InvalidRequest("修订反馈不能为空（1..2000 字符）"))
        }
        if (trimmedFeedback.length > 2000) {
            return ApiResult.Failure(ApiError.InvalidRequest("修订反馈不能超过 2000 字符"))
        }
        if (!actionMutex.tryLock()) {
            return ApiResult.Failure(ApiError.InvalidRequest("已有操作进行中，请勿重复点击"))
        }
        val myGen = generation
        val myToken = detailToken
        try {
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            _state.update { state ->
                if (state.draftKey != draftKey) state else state.copy(
                    actionBusy = "revise:$draftKey",
                    error = null,
                    notice = null,
                    candidate = null,
                    candidateConflict = null,
                    templateCandidate = null,
                    templateConflict = null,
                )
            }
            val baselineResult = client.getDraft(draftKey)
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val baseline = baselineResult.successValueOrNull()
            if (baseline == null) {
                recordFailure(baselineResult, "获取原稿失败")
                return ApiResult.Failure(baselineResult.apiErrorOrNull() ?: ApiError.Protocol("原稿响应无效"))
            }
            if (baseline.draft.draftKey != draftKey) {
                val message = "原稿返回的草稿与当前草稿不一致，已停止"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            applyFreshDetail(baseline, draftKey)
            val originalHtml = baseline.telegramHtml
            val reviseResult = client.reviseDraftCopy(draftKey, trimmedFeedback)
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val response = reviseResult.successValueOrNull()
            if (response == null) {
                recordFailure(reviseResult, "AI 改稿预览失败")
                return ApiResult.Failure(reviseResult.apiErrorOrNull() ?: ApiError.Protocol("AI 候选响应无效"))
            }
            if (response.draftKey != draftKey) {
                val message = "AI 候选返回的草稿与当前草稿不一致，已拒绝"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            if (response.applied) {
                val message = "revise-copy 返回 applied=true，未按仅预览执行；已拒绝候选"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            if (response.originalHtml != originalHtml) {
                val message = "AI 候选对应的原稿已变化，候选已过期，请重新生成"
                _state.update { it.copy(error = message, candidateConflict = message) }
                return ApiResult.Failure(ApiError.Http(409, message))
            }
            val htmlCheck = validateTelegramHtml(response.proposedHtml)
            if (!htmlCheck.isValid) {
                val message = "候选文案 HTML 无效：${htmlCheck.errors.joinToString("；")}"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            val candidate = AiRevisionCandidate(
                id = ++candidateSequence,
                profileId = client.profileId,
                draftKey = draftKey,
                baselineRevisionId = baseline.draft.currentRevisionId,
                feedback = trimmedFeedback,
                originalHtml = originalHtml,
                proposedHtml = response.proposedHtml,
                diffSummary = response.diffSummary,
                modelUsed = response.modelUsed,
                warnings = response.warnings,
                lines = computeLineDiff(originalHtml, response.proposedHtml),
            )
            val warnings = (response.warnings + htmlCheck.warnings).distinct()
            _state.update { state ->
                if (state.draftKey != draftKey || state.profileId != client.profileId) state else state.copy(
                    detail = baseline,
                    detailLoading = false,
                    detailError = null,
                    candidate = candidate,
                    candidateConflict = null,
                    actionBusy = null,
                    error = null,
                    unauthorized = false,
                    notice = if (warnings.isEmpty()) {
                        "已生成候选（未写入），请逐行核对原文与候选 Diff"
                    } else {
                        "已生成候选（未写入）：${warnings.joinToString("；")}"
                    },
                )
            }
            return reviseResult
        } finally {
            finishAction(myGen, draftKey, "revise:$draftKey")
            actionMutex.unlock()
        }
    }

    suspend fun confirmAiRevision(
        client: ReviewClient,
        draftKey: String,
        candidateId: Long,
    ): ApiResult<DraftCopyUpdateResponse> {
        if (!isBound(client)) return switchedFailure()
        if (_state.value.draftKey != draftKey) {
            return ApiResult.Failure(ApiError.InvalidRequest("草稿已切换，请重新打开"))
        }
        if (!actionMutex.tryLock()) {
            return ApiResult.Failure(ApiError.InvalidRequest("已有操作进行中，请勿重复点击"))
        }
        val myGen = generation
        val myToken = detailToken
        try {
            val current = _state.value
            val candidate = current.candidate
            if (candidate == null ||
                candidate.id != candidateId ||
                candidate.draftKey != draftKey ||
                candidate.profileId != client.profileId
            ) {
                return ApiResult.Failure(ApiError.InvalidRequest("候选不存在或已失效，请重新生成"))
            }
            // Consume before any await so retries/double taps can never submit the same candidate twice.
            _state.update { state ->
                if (state.draftKey != draftKey) state else state.copy(
                    candidate = null,
                    candidateConflict = null,
                    actionBusy = "confirm:$draftKey",
                    error = null,
                    notice = null,
                )
            }
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val freshResult = client.getDraft(draftKey)
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val fresh = freshResult.successValueOrNull()
            if (fresh == null) {
                recordFailure(freshResult, "确认前复查草稿失败")
                return ApiResult.Failure(freshResult.apiErrorOrNull() ?: ApiError.Protocol("复查响应无效"))
            }
            if (fresh.draft.draftKey != draftKey) {
                val message = "复查返回的草稿与当前草稿不一致，未保存"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            if (fresh.draft.currentRevisionId != candidate.baselineRevisionId ||
                fresh.telegramHtml != candidate.originalHtml
            ) {
                val message = "草稿当前修订或原文已变化，候选已过期；未保存，请重新生成"
                _state.update { state ->
                    if (state.draftKey != draftKey) state else state.copy(
                        candidate = null,
                        candidateConflict = message,
                        error = message,
                    )
                }
                return ApiResult.Failure(ApiError.Http(409, message))
            }
            val htmlCheck = validateTelegramHtml(candidate.proposedHtml)
            if (!htmlCheck.isValid) {
                val message = "候选文案 HTML 无效：${htmlCheck.errors.joinToString("；")}"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            val note = "确认 AI 候选：${candidate.feedback}".take(2000)
            val putResult = client.updateDraftCopy(draftKey, candidate.proposedHtml, note)
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val response = putResult.successValueOrNull()
            if (response == null) {
                val error = putResult.apiErrorOrNull()
                val message = error?.userMessage() ?: "保存候选文案失败"
                _state.update { state ->
                    if (state.draftKey != draftKey) state else state.copy(
                        error = message,
                        candidateConflict = if (error is ApiError.Http && error.status == 409) message else state.candidateConflict,
                        unauthorized = error is ApiError.Unauthorized,
                    )
                }
                return ApiResult.Failure(error ?: ApiError.Protocol("保存候选响应无效"))
            }
            if (response.draft.draftKey != draftKey) {
                val message = "保存返回的草稿与当前草稿不一致，请刷新详情核对"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            val warnings = (response.warnings + htmlCheck.warnings).distinct()
            _state.update { state ->
                if (state.draftKey != draftKey) state else {
                    val revisions = (listOf(response.revision) + state.revisions)
                        .distinctBy { it.revisionId }
                        .sortedWith(compareByDescending<DraftRevisionOut> { it.revisionNo }.thenByDescending { it.revisionId })
                    val events = (listOf(response.event) + state.events)
                        .distinctBy { it.eventId }
                        .sortedByDescending { it.eventId }
                    state.copy(
                        detail = state.detail?.copy(
                            draft = response.draft,
                            telegramHtml = candidate.proposedHtml,
                        ),
                        revisions = revisions,
                        events = events,
                        candidate = null,
                        candidateConflict = null,
                        actionBusy = null,
                        error = null,
                        unauthorized = false,
                        notice = if (warnings.isEmpty()) {
                            "已保存所见候选文案"
                        } else {
                            "已保存所见候选文案：${warnings.joinToString("；")}"
                        },
                    )
                }
            }
            return putResult
        } finally {
            finishAction(myGen, draftKey, "confirm:$draftKey")
            actionMutex.unlock()
        }
    }

    suspend fun requestTemplatePreview(
        client: ReviewClient,
        draftKey: String,
        template: String = "standard",
        mode: String = "strict",
        feedback: String = "",
    ): ApiResult<DraftTemplatePreviewResponse> {
        if (!isBound(client)) return switchedFailure()
        if (_state.value.draftKey != draftKey) {
            return ApiResult.Failure(ApiError.InvalidRequest("草稿已切换，请重新打开"))
        }
        if (template !in TEMPLATE_NAMES) {
            return ApiResult.Failure(ApiError.InvalidRequest("不支持的模板：$template"))
        }
        if (mode !in TEMPLATE_MODES) {
            return ApiResult.Failure(ApiError.InvalidRequest("不支持的模式：$mode"))
        }
        val trimmedFeedback = feedback.trim()
        if (trimmedFeedback.length > MAX_TEMPLATE_FEEDBACK) {
            return ApiResult.Failure(ApiError.InvalidRequest("模板反馈不能超过 $MAX_TEMPLATE_FEEDBACK 字符"))
        }
        if (mode == "polish" && trimmedFeedback.isEmpty()) {
            return ApiResult.Failure(ApiError.InvalidRequest("润色模式必须填写反馈（1..$MAX_TEMPLATE_FEEDBACK 字符）"))
        }
        val effectiveFeedback = if (mode == "polish") trimmedFeedback else ""
        if (!actionMutex.tryLock()) {
            return ApiResult.Failure(ApiError.InvalidRequest("已有操作进行中，请勿重复点击"))
        }
        val myGen = generation
        val myToken = detailToken
        try {
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            _state.update { state ->
                if (state.draftKey != draftKey) state else state.copy(
                    actionBusy = "template:$draftKey",
                    error = null,
                    notice = null,
                    candidate = null,
                    candidateConflict = null,
                    templateCandidate = null,
                    templateConflict = null,
                )
            }
            val baselineResult = client.getDraft(draftKey)
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val baseline = baselineResult.successValueOrNull()
            if (baseline == null) {
                recordFailure(baselineResult, "获取原稿失败")
                return ApiResult.Failure(baselineResult.apiErrorOrNull() ?: ApiError.Protocol("原稿响应无效"))
            }
            if (baseline.draft.draftKey != draftKey) {
                val message = "原稿返回的草稿与当前草稿不一致，已停止"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            applyFreshDetail(baseline, draftKey)
            val originalHtml = baseline.telegramHtml
            val baselineRevisionId = baseline.draft.currentRevisionId
            val previewResult = client.previewDraftTemplate(
                draftKey,
                DraftTemplatePreviewRequest(
                    template = template,
                    mode = mode,
                    feedback = effectiveFeedback,
                ),
            )
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val response = previewResult.successValueOrNull()
            if (response == null) {
                recordFailure(previewResult, "模板预览失败")
                return ApiResult.Failure(previewResult.apiErrorOrNull() ?: ApiError.Protocol("模板候选响应无效"))
            }
            if (response.draftKey != draftKey) {
                val message = "模板候选返回的草稿与当前草稿不一致，已拒绝"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            if (response.template != template || response.mode != mode) {
                val message = "模板候选返回的模板或模式与请求不一致，已拒绝"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            if (response.applied) {
                val message = "template-preview 返回 applied=true，未按只读预览执行；已拒绝候选"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            if (response.originalHtml != originalHtml || response.currentRevisionId != baselineRevisionId) {
                val message = "草稿当前修订或原文已变化，模板候选已过期，请重新生成"
                _state.update { it.copy(error = message, templateConflict = message) }
                return ApiResult.Failure(ApiError.Http(409, message))
            }
            val lockedErrors = validateTemplateCandidate(response.lockedFields, response.proposedHtml)
            if (lockedErrors.isNotEmpty()) {
                val message = "模板候选锁定数据校验失败：${lockedErrors.joinToString("；")}"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            val htmlCheck = validateTelegramHtml(response.proposedHtml)
            if (!htmlCheck.isValid) {
                val message = "模板候选文案 HTML 无效：${htmlCheck.errors.joinToString("；")}"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            val warnings = (response.warnings + htmlCheck.warnings).distinct()
            val candidate = TemplateRevisionCandidate(
                id = ++candidateSequence,
                profileId = client.profileId,
                draftKey = draftKey,
                template = template,
                mode = mode,
                feedback = effectiveFeedback,
                baselineRevisionId = baselineRevisionId,
                originalHtml = originalHtml,
                proposedHtml = response.proposedHtml,
                lockedFields = response.lockedFields,
                diffSummary = response.diffSummary,
                modelUsed = response.modelUsed,
                warnings = warnings,
                lines = computeLineDiff(originalHtml, response.proposedHtml),
            )
            _state.update { state ->
                if (state.draftKey != draftKey || state.profileId != client.profileId) state else state.copy(
                    detail = baseline,
                    detailLoading = false,
                    detailError = null,
                    templateCandidate = candidate,
                    templateConflict = null,
                    actionBusy = null,
                    error = null,
                    unauthorized = false,
                    notice = if (warnings.isEmpty()) {
                        "已生成${templateNameLabel(template)}模板候选（未写入），请逐行核对 Diff"
                    } else {
                        "已生成模板候选（未写入）：${warnings.joinToString("；")}"
                    },
                )
            }
            return previewResult
        } finally {
            finishAction(myGen, draftKey, "template:$draftKey")
            actionMutex.unlock()
        }
    }

    suspend fun confirmTemplateRevision(
        client: ReviewClient,
        draftKey: String,
        candidateId: Long,
    ): ApiResult<DraftCopyUpdateResponse> {
        if (!isBound(client)) return switchedFailure()
        if (_state.value.draftKey != draftKey) {
            return ApiResult.Failure(ApiError.InvalidRequest("草稿已切换，请重新打开"))
        }
        if (!actionMutex.tryLock()) {
            return ApiResult.Failure(ApiError.InvalidRequest("已有操作进行中，请勿重复点击"))
        }
        val myGen = generation
        val myToken = detailToken
        try {
            val current = _state.value
            val candidate = current.templateCandidate
            if (candidate == null ||
                candidate.id != candidateId ||
                candidate.draftKey != draftKey ||
                candidate.profileId != client.profileId
            ) {
                return ApiResult.Failure(ApiError.InvalidRequest("模板候选不存在或已失效，请重新生成"))
            }
            // Consume before any await so retries/double taps can never submit the same candidate twice.
            _state.update { state ->
                if (state.draftKey != draftKey) state else state.copy(
                    templateCandidate = null,
                    templateConflict = null,
                    actionBusy = "confirm-template:$draftKey",
                    error = null,
                    notice = null,
                )
            }
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val freshResult = client.getDraft(draftKey)
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val fresh = freshResult.successValueOrNull()
            if (fresh == null) {
                recordFailure(freshResult, "确认前复查草稿失败")
                return ApiResult.Failure(freshResult.apiErrorOrNull() ?: ApiError.Protocol("复查响应无效"))
            }
            if (fresh.draft.draftKey != draftKey) {
                val message = "复查返回的草稿与当前草稿不一致，未保存"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            if (fresh.draft.currentRevisionId != candidate.baselineRevisionId ||
                fresh.telegramHtml != candidate.originalHtml
            ) {
                val message = "草稿当前修订或原文已变化，模板候选已过期；未保存，请重新生成"
                _state.update { state ->
                    if (state.draftKey != draftKey) state else state.copy(
                        templateCandidate = null,
                        templateConflict = message,
                        error = message,
                    )
                }
                return ApiResult.Failure(ApiError.Http(409, message))
            }
            val lockedErrors = validateTemplateCandidate(candidate.lockedFields, candidate.proposedHtml)
            if (lockedErrors.isNotEmpty()) {
                val message = "模板候选锁定数据校验失败：${lockedErrors.joinToString("；")}"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            val htmlCheck = validateTelegramHtml(candidate.proposedHtml)
            if (!htmlCheck.isValid) {
                val message = "模板候选文案 HTML 无效：${htmlCheck.errors.joinToString("；")}"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            val baseNote = "确认${templateNameLabel(candidate.template)}模板" +
                "（${templateModeLabel(candidate.mode)}）候选"
            val feedbackSuffix = candidate.feedback.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty()
            val note = (baseNote + feedbackSuffix).take(2000)
            val putResult = client.updateDraftCopy(draftKey, candidate.proposedHtml, note)
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val response = putResult.successValueOrNull()
            if (response == null) {
                val error = putResult.apiErrorOrNull()
                val message = error?.userMessage() ?: "保存模板候选文案失败"
                _state.update { state ->
                    if (state.draftKey != draftKey) state else state.copy(
                        error = message,
                        templateConflict = if (error is ApiError.Http && error.status == 409) message else state.templateConflict,
                        unauthorized = error is ApiError.Unauthorized,
                    )
                }
                return ApiResult.Failure(error ?: ApiError.Protocol("保存候选响应无效"))
            }
            if (response.draft.draftKey != draftKey) {
                val message = "保存返回的草稿与当前草稿不一致，请刷新详情核对"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            val warnings = (response.warnings + htmlCheck.warnings).distinct()
            _state.update { state ->
                if (state.draftKey != draftKey) state else {
                    val revisions = (listOf(response.revision) + state.revisions)
                        .distinctBy { it.revisionId }
                        .sortedWith(compareByDescending<DraftRevisionOut> { it.revisionNo }.thenByDescending { it.revisionId })
                    val events = (listOf(response.event) + state.events)
                        .distinctBy { it.eventId }
                        .sortedByDescending { it.eventId }
                    state.copy(
                        detail = state.detail?.copy(
                            draft = response.draft,
                            telegramHtml = candidate.proposedHtml,
                        ),
                        revisions = revisions,
                        events = events,
                        templateCandidate = null,
                        templateConflict = null,
                        actionBusy = null,
                        error = null,
                        unauthorized = false,
                        notice = if (warnings.isEmpty()) {
                            "已保存所见模板文案"
                        } else {
                            "已保存所见模板文案：${warnings.joinToString("；")}"
                        },
                    )
                }
            }
            return putResult
        } finally {
            finishAction(myGen, draftKey, "confirm-template:$draftKey")
            actionMutex.unlock()
        }
    }

    suspend fun restoreRevision(
        client: ReviewClient,
        draftKey: String,
        revisionId: Int,
    ): ApiResult<RevisionRestoreResponse> {
        if (!isBound(client)) return switchedFailure()
        if (_state.value.draftKey != draftKey) {
            return ApiResult.Failure(ApiError.InvalidRequest("草稿已切换，请重新打开"))
        }
        if (revisionId <= 0) {
            return ApiResult.Failure(ApiError.InvalidRequest("修订编号无效"))
        }
        if (!actionMutex.tryLock()) {
            return ApiResult.Failure(ApiError.InvalidRequest("已有操作进行中，请勿重复点击"))
        }
        val myGen = generation
        val myToken = detailToken
        try {
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            _state.update { state ->
                if (state.draftKey != draftKey) state else state.copy(
                    actionBusy = "restore:$draftKey",
                    error = null,
                    notice = null,
                    candidate = null,
                    candidateConflict = null,
                    templateCandidate = null,
                    templateConflict = null,
                )
            }
            val result = client.restoreDraftRevision(draftKey, revisionId)
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val response = result.successValueOrNull()
            if (response == null) {
                recordFailure(result, "回滚修订失败")
                return ApiResult.Failure(result.apiErrorOrNull() ?: ApiError.Protocol("回滚响应无效"))
            }
            if (response.draft.draftKey != draftKey) {
                val message = "回滚返回的草稿与当前草稿不一致，请刷新详情核对"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            _state.update { state ->
                if (state.draftKey != draftKey) state else {
                    val revisions = (listOf(response.revision) + state.revisions)
                        .distinctBy { it.revisionId }
                        .sortedWith(compareByDescending<DraftRevisionOut> { it.revisionNo }.thenByDescending { it.revisionId })
                    val events = (listOf(response.event) + state.events)
                        .distinctBy { it.eventId }
                        .sortedByDescending { it.eventId }
                    state.copy(
                        detail = state.detail?.copy(
                            draft = response.draft,
                            telegramHtml = response.revision.telegramHtml,
                        ),
                        revisions = revisions,
                        events = events,
                        actionBusy = null,
                        error = null,
                        unauthorized = false,
                        notice = "已回滚到第 ${response.revision.revisionNo} 版（来源 #${revisionId}）",
                    )
                }
            }
            return result
        } finally {
            finishAction(myGen, draftKey, "restore:$draftKey")
            actionMutex.unlock()
        }
    }

    suspend fun loadPreviewItems(
        client: ReviewClient,
        draftKey: String,
    ): ApiResult<List<PreviewStickerChoice>> {
        if (!isBound(client)) return switchedFailure()
        if (_state.value.draftKey != draftKey) {
            return ApiResult.Failure(ApiError.InvalidRequest("草稿已切换，请重新打开"))
        }
        val myGen = generation
        val myToken = detailToken
        _state.update { state ->
            if (state.draftKey != draftKey) state else state.copy(
                previewItemsLoading = true,
                previewItemsError = null,
            )
        }
        var detail = _state.value.detail
        if (detail == null) {
            val detailResult = client.getDraft(draftKey)
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            detail = detailResult.successValueOrNull()
            if (detail == null) {
                val error = detailResult.apiErrorOrNull()
                _state.update { state ->
                    if (state.draftKey != draftKey) state else state.copy(
                        previewItemsLoading = false,
                        previewItemsError = error?.userMessage() ?: "加载草稿详情失败",
                        unauthorized = error is ApiError.Unauthorized,
                    )
                }
                return ApiResult.Failure(error ?: ApiError.Protocol("草稿详情响应无效"))
            }
            applyFreshDetail(detail, draftKey)
        }
        val packNames = detail.linkedPacks.map { it.packName }
            .ifEmpty { detail.draft.packNames }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val choices = mutableListOf<PreviewStickerChoice>()
        var lastError: ApiError? = null
        for (packName in packNames) {
            val packResult = client.getPackDetail(packName)
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val pack = packResult.successValueOrNull()
            if (pack == null) {
                lastError = packResult.apiErrorOrNull() ?: ApiError.Protocol("贴纸包响应无效")
                continue
            }
            pack.items
                .filter { !it.excluded }
                .forEach { item ->
                    val key = item.itemKey.trim()
                    if (key.isNotEmpty() && choices.none { it.itemKey == key }) {
                        choices += PreviewStickerChoice(
                            itemKey = key,
                            packName = packName,
                            mediaUrl = item.mediaUrl,
                            thumbnailUrl = item.stickerId?.let { "/api/v1/media/stickers/$it?kind=keyframe" }
                                ?: item.mediaUrl,
                            label = item.emojiList.firstOrNull()?.ifBlank { null }
                                ?: item.caption.ifBlank { key },
                        )
                    }
                }
        }
        val validKeys = choices.map { it.itemKey }.toSet()
        val loadFailure = lastError
        val message = when {
            choices.isNotEmpty() && loadFailure != null -> "部分贴纸包加载失败：${loadFailure.userMessage()}"
            choices.isNotEmpty() -> null
            loadFailure != null -> loadFailure.userMessage()
            packNames.isEmpty() -> "该草稿未关联贴纸包"
            else -> "未找到可用的真实贴纸"
        }
        _state.update { state ->
            if (state.draftKey != draftKey) state else state.copy(
                previewItems = choices,
                previewItemsLoading = false,
                previewItemsError = message,
                previewSelection = state.previewSelection.normalized(validKeys.takeIf { it.isNotEmpty() }),
                unauthorized = state.unauthorized || loadFailure is ApiError.Unauthorized,
            )
        }
        return if (choices.isEmpty() && loadFailure != null) {
            ApiResult.Failure(loadFailure)
        } else {
            ApiResult.Success(choices)
        }
    }

    fun togglePreviewPin(itemKey: String): Boolean {
        val state = _state.value
        val key = itemKey.trim()
        if (key.isEmpty()) return false
        val validKeys = state.previewItems.map { it.itemKey }.toSet().takeIf { it.isNotEmpty() }
        if (validKeys != null && key !in validKeys) {
            _state.update { it.copy(error = "只能选择当前贴纸包内的真实贴纸") }
            return false
        }
        val before = state.previewSelection.normalized(validKeys)
        val after = before.togglePin(key).normalized(validKeys)
        if (key !in before.pinned && key !in after.pinned) {
            _state.update { it.copy(error = "最多置顶 $MAX_PINNED_PREVIEW_STICKERS 张贴纸") }
            return false
        }
        _state.update { it.copy(previewSelection = after, error = null) }
        return true
    }

    fun togglePreviewExclude(itemKey: String): Boolean {
        val state = _state.value
        val key = itemKey.trim()
        if (key.isEmpty()) return false
        val validKeys = state.previewItems.map { it.itemKey }.toSet().takeIf { it.isNotEmpty() }
        if (validKeys != null && key !in validKeys) {
            _state.update { it.copy(error = "只能选择当前贴纸包内的真实贴纸") }
            return false
        }
        val before = state.previewSelection.normalized(validKeys)
        val after = before.toggleExclude(key).normalized(validKeys)
        _state.update { it.copy(previewSelection = after, error = null) }
        return true
    }

    fun setPreviewMaxTiles(value: Int) {
        _state.update { state ->
            state.copy(
                previewSelection = state.previewSelection
                    .copy(maxTiles = value.coerceIn(1, MAX_PREVIEW_TILES))
                    .normalized(),
                error = null,
            )
        }
    }

    fun setPreviewWithAnimated(value: Boolean) {
        _state.update { state ->
            state.copy(previewSelection = state.previewSelection.copy(withAnimated = value).normalized())
        }
    }

    suspend fun rebuildPreview(
        client: ReviewClient,
        draftKey: String,
        selectionOverride: PreviewSelection? = null,
    ): ApiResult<JobAcceptedResponse> {
        if (!isBound(client)) return switchedFailure()
        if (_state.value.draftKey != draftKey) {
            return ApiResult.Failure(ApiError.InvalidRequest("草稿已切换，请重新打开"))
        }
        if (!actionMutex.tryLock()) {
            return ApiResult.Failure(ApiError.InvalidRequest("已有操作进行中，请勿重复点击"))
        }
        val myGen = generation
        val myToken = detailToken
        try {
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val raw = selectionOverride ?: _state.value.previewSelection
            val rawPins = raw.pinned.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val rawExcluded = raw.excluded.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val validKeys = _state.value.previewItems.map { it.itemKey }.toSet().takeIf { it.isNotEmpty() }
            val invalidReason = when {
                rawPins.size > MAX_PINNED_PREVIEW_STICKERS -> "最多置顶 $MAX_PINNED_PREVIEW_STICKERS 张贴纸"
                rawPins.any { it in rawExcluded } -> "置顶与排除不能重叠"
                validKeys != null && (rawPins + rawExcluded).any { it !in validKeys } ->
                    "只能选择当前贴纸包内的真实贴纸"
                raw.maxTiles !in 1..MAX_PREVIEW_TILES -> "预览格数需在 1..$MAX_PREVIEW_TILES"
                raw.fps !in 5..30 -> "帧率需在 5..30"
                raw.durationS !in 0.5..10.0 -> "时长需在 0.5..10 秒"
                else -> null
            }
            if (invalidReason != null) {
                _state.update { it.copy(error = invalidReason) }
                return ApiResult.Failure(ApiError.InvalidRequest(invalidReason))
            }
            val activeJob = _state.value.rebuildJob
            if (activeJob != null && activeJob.draftKey == draftKey && activeJob.isActive) {
                val message = "预览重建任务 ${activeJob.jobId} 仍在进行中，请等待完成"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.InvalidRequest(message))
            }
            val selection = raw.normalized(validKeys)
            _state.update { state ->
                if (state.draftKey != draftKey) state else state.copy(
                    actionBusy = "rebuild:$draftKey",
                    error = null,
                    notice = null,
                    previewSelection = selection,
                )
            }
            val result = client.rebuildDraftPreview(draftKey, selection.toRequest())
            if (!isCurrent(client, draftKey, myGen, myToken)) return switchedFailure()
            val accepted = result.successValueOrNull()
            if (accepted == null) {
                recordFailure(result, "提交预览重建失败")
                return ApiResult.Failure(result.apiErrorOrNull() ?: ApiError.Protocol("预览重建响应无效"))
            }
            if (accepted.jobId.isBlank()) {
                val message = "预览重建响应缺少任务编号"
                _state.update { it.copy(error = message) }
                return ApiResult.Failure(ApiError.Protocol(message))
            }
            _state.update { state ->
                if (state.draftKey != draftKey) state else state.copy(
                    previewSelection = selection,
                    rebuildJob = RebuildJobState(
                        jobId = accepted.jobId,
                        draftKey = draftKey,
                        status = accepted.status.ifBlank { "queued" },
                    ),
                    actionBusy = null,
                    error = null,
                    unauthorized = false,
                    notice = "预览重建任务已提交（${accepted.status.ifBlank { "queued" }}），等待任务完成",
                )
            }
            return result
        } finally {
            finishAction(myGen, draftKey, "rebuild:$draftKey")
            actionMutex.unlock()
        }
    }

    fun updateRebuildJobStatus(jobId: String, status: String, errorMessage: String = "") {
        if (status.isBlank()) return
        _state.update { state ->
            val job = state.rebuildJob
            if (job == null || job.jobId != jobId) return@update state
            val updated = job.copy(status = status, error = errorMessage.ifBlank { job.error })
            state.copy(
                rebuildJob = updated,
                notice = when (status) {
                    "succeeded" -> "预览重建已完成，正在刷新详情与媒体"
                    "failed" -> "预览重建失败：${errorMessage.ifBlank { "请查看任务详情" }}"
                    "cancelled" -> "预览重建已取消"
                    else -> "预览重建任务状态：$status"
                },
            )
        }
    }

    private fun applyFreshDetail(detail: DraftDetailResponse, expectedKey: String) {
        _state.update { state ->
            if (state.draftKey != expectedKey) return@update state
            val validKeys = state.previewItems.map { it.itemKey }.toSet().takeIf { it.isNotEmpty() }
            val selection = detail.previewConfig?.toSelection() ?: state.previewSelection
            val candidate = state.candidate
            val candidateStale = candidate != null && (
                candidate.draftKey != expectedKey ||
                    candidate.profileId != state.profileId ||
                    candidate.baselineRevisionId != detail.draft.currentRevisionId ||
                    candidate.originalHtml != detail.telegramHtml
                )
            val templateCandidate = state.templateCandidate
            val templateStale = templateCandidate != null && (
                templateCandidate.draftKey != expectedKey ||
                    templateCandidate.profileId != state.profileId ||
                    templateCandidate.baselineRevisionId != detail.draft.currentRevisionId ||
                    templateCandidate.originalHtml != detail.telegramHtml
                )
            state.copy(
                detail = detail,
                detailLoading = false,
                detailError = null,
                previewSelection = selection.normalized(validKeys),
                candidate = if (candidateStale) null else candidate,
                candidateConflict = if (candidateStale) {
                    "草稿当前修订或原文已变化，候选已过期，请重新生成"
                } else {
                    state.candidateConflict
                },
                templateCandidate = if (templateStale) null else templateCandidate,
                templateConflict = if (templateStale) {
                    "草稿当前修订或原文已变化，模板候选已过期，请重新生成"
                } else {
                    state.templateConflict
                },
            )
        }
    }

    private fun recordFailure(result: ApiResult<*>, fallback: String) {
        val error = result.apiErrorOrNull()
        _state.update { state ->
            state.copy(
                actionBusy = null,
                error = error?.userMessage() ?: fallback,
                unauthorized = error is ApiError.Unauthorized,
            )
        }
    }

    private fun finishAction(myGen: Long, draftKey: String, busyValue: String) {
        if (myGen != generation) return
        _state.update { state ->
            if (state.draftKey != draftKey || state.actionBusy != busyValue) {
                state
            } else {
                state.copy(actionBusy = null)
            }
        }
    }

    private fun isBound(client: ReviewClient): Boolean = _state.value.profileId == client.profileId

    private fun isCurrent(
        client: ReviewClient,
        draftKey: String,
        myGen: Long,
        myToken: Long,
    ): Boolean = myGen == generation &&
        myToken == detailToken &&
        _state.value.profileId == client.profileId &&
        _state.value.draftKey == draftKey

    private fun switchedFailure(): ApiResult.Failure =
        ApiResult.Failure(ApiError.InvalidRequest("连接或草稿已切换，已忽略旧操作"))
}
