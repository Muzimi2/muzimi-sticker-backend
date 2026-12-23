package io.muzimi.studio.shared.analytics

import io.muzimi.studio.shared.api.generated.AnalyticsImportRequest
import io.muzimi.studio.shared.api.generated.AnalyticsImportResponse
import io.muzimi.studio.shared.api.generated.AnalyticsQueryResponse
import io.muzimi.studio.shared.api.generated.AnalyticsSuggestRequest
import io.muzimi.studio.shared.api.generated.AnalyticsSuggestResponse
import io.muzimi.studio.shared.net.AnalyticsQuery
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AnalyticsState(
    val profileId: String? = null,
    val query: AnalyticsQuery = AnalyticsQuery(),
    val loading: Boolean = false,
    val result: AnalyticsQueryResponse? = null,
    val error: String? = null,
    val unauthorized: Boolean = false,
    val importing: Boolean = false,
    val importResult: AnalyticsImportResponse? = null,
    val importError: String? = null,
    val importConflict: Boolean = false,
    val importNotice: String? = null,
    val suggesting: Boolean = false,
    val suggestion: AnalyticsSuggestResponse? = null,
    val suggestionError: String? = null,
)

sealed interface ImportOutcome {
    data object NoClient : ImportOutcome
    data object NotConfirmed : ImportOutcome
    data class Imported(val response: AnalyticsImportResponse) : ImportOutcome
    data class Conflict(val message: String) : ImportOutcome
    data class Failed(val message: String) : ImportOutcome
}

sealed interface SuggestOutcome {
    data object NoClient : SuggestOutcome
    data object AiConsentRequired : SuggestOutcome
    data class Completed(val response: AnalyticsSuggestResponse) : SuggestOutcome
    data class Failed(val message: String) : SuggestOutcome
}

/** Shared analytics state bound to one server profile; switching profiles clears all old data. */
class AnalyticsController {
    private val _state = MutableStateFlow(AnalyticsState())
    val state: StateFlow<AnalyticsState> = _state.asStateFlow()
    private var client: AnalyticsClient? = null
    private var generation: Long = 0L
    private var refreshToken: Long = 0L

    fun updateClient(next: AnalyticsClient?) {
        generation += 1
        refreshToken += 1
        client = next
        _state.value = AnalyticsState(profileId = next?.profileId)
    }

    fun invalidate() = updateClient(null)

    fun previewImport(raw: String): ImportParseResult = AnalyticsImportParser.parse(raw)

    fun clearImportFeedback() {
        _state.value = _state.value.copy(
            importResult = null,
            importError = null,
            importConflict = false,
            importNotice = null,
        )
    }

    suspend fun refresh(query: AnalyticsQuery = _state.value.query): AnalyticsState {
        val active = client ?: return _state.value
        val normalized = when (val validation = normalizeQuery(query)) {
            is QueryValidation.Invalid -> {
                _state.value = _state.value.copy(loading = false, error = validation.message)
                return _state.value
            }
            is QueryValidation.Valid -> validation.query
        }
        val myGeneration = generation
        val myToken = ++refreshToken
        if (active !== client || myGeneration != generation) return _state.value
        _state.value = _state.value.copy(query = normalized, loading = true, error = null)
        val result = try {
            active.queryAnalytics(normalized)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Failure(ApiError.Network("网络请求失败"))
        }
        if (active !== client || myGeneration != generation || myToken != refreshToken) {
            return _state.value
        }
        when (result) {
            is ApiResult.Success -> {
                _state.value = _state.value.copy(
                    profileId = active.profileId,
                    loading = false,
                    result = result.value,
                    error = null,
                    unauthorized = false,
                )
            }
            is ApiResult.Failure -> {
                _state.value = _state.value.copy(
                    loading = false,
                    error = "加载统计数据失败：${result.error.userMessage()}",
                    unauthorized = result.error is ApiError.Unauthorized,
                )
            }
        }
        return _state.value
    }

    /** Imports only after the caller explicitly confirmed the reviewed preview. */
    suspend fun importSnapshots(
        request: AnalyticsImportRequest,
        confirmed: Boolean,
    ): ImportOutcome {
        if (!confirmed) return ImportOutcome.NotConfirmed
        val active = client ?: return ImportOutcome.NoClient
        if (_state.value.importing) return ImportOutcome.Failed("导入进行中，请稍候")
        val myGeneration = generation
        _state.value = _state.value.copy(
            importing = true,
            importError = null,
            importConflict = false,
            importNotice = null,
            importResult = null,
        )
        val result = try {
            active.importAnalytics(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Failure(ApiError.Network("网络请求失败"))
        }
        if (active !== client || myGeneration != generation) {
            return ImportOutcome.Failed("连接已切换，已忽略旧响应")
        }
        return when (result) {
            is ApiResult.Success -> {
                val response = result.value
                _state.value = _state.value.copy(
                    importing = false,
                    importResult = response,
                    importError = null,
                    importConflict = false,
                    importNotice = "导入完成：新增 ${response.importedCount} 条，重复 ${response.duplicateCount} 条（重复快照幂等保留，不覆盖历史）",
                    unauthorized = false,
                )
                ImportOutcome.Imported(response)
            }
            is ApiResult.Failure -> {
                val conflict = result.error is ApiError.Http && result.error.status == 409
                val message = if (conflict) {
                    "导入冲突（409）：${result.error.userMessage()}。整批事务已回滚，未写入任何部分数据，请核对相同标识的快照值。"
                } else {
                    "导入失败：${result.error.userMessage()}"
                }
                _state.value = _state.value.copy(
                    importing = false,
                    importError = message,
                    importConflict = conflict,
                    importNotice = null,
                    unauthorized = result.error is ApiError.Unauthorized,
                )
                if (conflict) ImportOutcome.Conflict(message) else ImportOutcome.Failed(message)
            }
        }
    }

    /**
     * Requests read-only suggestions. Passing useAi=true without aiConsent performs no request
     * at all; the caller must show an explicit consent dialog first.
     */
    suspend fun requestSuggestions(
        useAi: Boolean = false,
        entityType: String? = null,
        entityKey: String? = null,
        source: String? = null,
        aiConsent: Boolean = false,
    ): SuggestOutcome {
        if (useAi && !aiConsent) return SuggestOutcome.AiConsentRequired
        val active = client ?: return SuggestOutcome.NoClient
        val filterError = validateSuggestionFilters(entityType, entityKey, source)
        if (filterError != null) {
            _state.value = _state.value.copy(suggestionError = filterError)
            return SuggestOutcome.Failed(filterError)
        }
        if (_state.value.suggesting) return SuggestOutcome.Failed("建议请求进行中，请稍候")
        val myGeneration = generation
        val request = AnalyticsSuggestRequest(
            useAi = useAi,
            entityType = entityType,
            entityKey = entityKey,
            source = source,
        )
        _state.value = _state.value.copy(suggesting = true, suggestionError = null)
        val result = try {
            active.suggestAnalytics(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Failure(ApiError.Network("网络请求失败"))
        }
        if (active !== client || myGeneration != generation) {
            return SuggestOutcome.Failed("连接已切换，已忽略旧响应")
        }
        return when (result) {
            is ApiResult.Success -> {
                _state.value = _state.value.copy(
                    suggesting = false,
                    suggestion = result.value,
                    suggestionError = null,
                    unauthorized = false,
                )
                SuggestOutcome.Completed(result.value)
            }
            is ApiResult.Failure -> {
                val message = "获取建议失败：${result.error.userMessage()}"
                _state.value = _state.value.copy(
                    suggesting = false,
                    suggestion = null,
                    suggestionError = message,
                    unauthorized = result.error is ApiError.Unauthorized,
                )
                SuggestOutcome.Failed(message)
            }
        }
    }

    private fun validateSuggestionFilters(
        entityType: String?,
        entityKey: String?,
        source: String?,
    ): String? {
        if (entityType != null && entityType !in AnalyticsContract.entityTypes) {
            return "entity_type 不受支持：$entityType"
        }
        if (entityKey != null) {
            AnalyticsImportParser.validateEntityKey(entityKey)?.let { return it }
        }
        if (source != null && source !in AnalyticsContract.sources) {
            return "source 不受支持：$source"
        }
        return null
    }

    private sealed interface QueryValidation {
        data class Valid(val query: AnalyticsQuery) : QueryValidation
        data class Invalid(val message: String) : QueryValidation
    }

    private fun normalizeQuery(query: AnalyticsQuery): QueryValidation {
        val entityType = query.entityType?.takeIf { it.isNotBlank() }
        if (entityType != null && entityType !in AnalyticsContract.entityTypes) {
            return QueryValidation.Invalid("entity_type 不受支持：$entityType")
        }
        val entityKey = query.entityKey?.takeIf { it.isNotBlank() }
        if (entityKey != null) {
            AnalyticsImportParser.validateEntityKey(entityKey)?.let {
                return QueryValidation.Invalid(it)
            }
        }
        val source = query.source?.takeIf { it.isNotBlank() }
        if (source != null && source !in AnalyticsContract.sources) {
            return QueryValidation.Invalid("source 不受支持：$source")
        }
        val semantics = query.semantics?.takeIf { it.isNotBlank() }
        if (semantics != null && semantics !in AnalyticsContract.semantics) {
            return QueryValidation.Invalid("semantics 不受支持：$semantics")
        }
        val fromUtc = query.fromUtc?.takeIf { it.isNotBlank() }?.let {
            AnalyticsImportParser.normalizeUtcOrNull(it)
                ?: return QueryValidation.Invalid("from_utc 必须是显式 UTC ISO-8601 时间（Z 或 +00:00）")
        }
        val toUtc = query.toUtc?.takeIf { it.isNotBlank() }?.let {
            AnalyticsImportParser.normalizeUtcOrNull(it)
                ?: return QueryValidation.Invalid("to_utc 必须是显式 UTC ISO-8601 时间（Z 或 +00:00）")
        }
        if (fromUtc != null && toUtc != null && fromUtc > toUtc) {
            return QueryValidation.Invalid("from_utc 不得晚于 to_utc")
        }
        val limit = query.limit
        if (limit != null && limit !in 1..500) {
            return QueryValidation.Invalid("limit 必须在 1–500 之间")
        }
        val offset = query.offset
        if (offset != null && offset < 0) {
            return QueryValidation.Invalid("offset 不能为负数")
        }
        return QueryValidation.Valid(
            AnalyticsQuery(
                entityType = entityType,
                entityKey = entityKey,
                source = source,
                semantics = semantics,
                fromUtc = fromUtc,
                toUtc = toUtc,
                limit = limit,
                offset = query.offset,
            ),
        )
    }
}
