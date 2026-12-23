package io.muzimi.studio.shared.net

import io.muzimi.studio.shared.api.generated.AnalyticsImportRequest
import io.muzimi.studio.shared.api.generated.AnalyticsImportResponse
import io.muzimi.studio.shared.api.generated.AnalyticsQueryResponse
import io.muzimi.studio.shared.api.generated.AnalyticsSuggestRequest
import io.muzimi.studio.shared.api.generated.AnalyticsSuggestResponse

/** Contract A + Extension B read-only analytics filters (UTC timestamps prefer normalized Z form). */
data class AnalyticsQuery(
    val entityType: String? = null,
    val entityKey: String? = null,
    val source: String? = null,
    val semantics: String? = null,
    val fromUtc: String? = null,
    val toUtc: String? = null,
    val limit: Int? = null,
    val offset: Int? = null,
) {
    internal fun toQueryMap(): Map<String, String?> = linkedMapOf(
        "entity_type" to entityType,
        "entity_key" to entityKey,
        "source" to source,
        "semantics" to semantics,
        "from_utc" to fromUtc,
        "to_utc" to toUtc,
        "limit" to limit?.toString(),
        "offset" to offset?.toString(),
    ).filterValues { it != null }
}

/** Extension B analytics import, read-only query, and suggestion operations. */
interface AnalyticsApi {
    suspend fun importAnalytics(request: AnalyticsImportRequest): ApiResult<AnalyticsImportResponse>
    suspend fun queryAnalytics(query: AnalyticsQuery = AnalyticsQuery()): ApiResult<AnalyticsQueryResponse>
    suspend fun suggestAnalytics(request: AnalyticsSuggestRequest): ApiResult<AnalyticsSuggestResponse>
}
