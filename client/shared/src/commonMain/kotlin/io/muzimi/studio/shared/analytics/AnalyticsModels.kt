package io.muzimi.studio.shared.analytics

import io.muzimi.studio.shared.api.generated.AnalyticsSuggestResponse

/** Contract A + Extension B analytics domain constants. */
object AnalyticsContract {
    val entityTypes: List<String> = listOf("channel", "pack", "sticker")
    val sources: List<String> = listOf("manual_import", "user_export", "mock_fixture")
    val semantics: List<String> = listOf("cumulative", "interval")
    const val maxImportSnapshots: Int = 1000

    fun allowedMetrics(entityType: String): List<String> = when (entityType) {
        "channel" -> listOf("subscribers", "views", "reactions", "shares")
        "pack" -> listOf("views", "installs", "sends", "shares")
        "sticker" -> listOf("views", "sends", "shares")
        else -> emptyList()
    }
}

/** Built-in copyable example of a compliant sanitized aggregate import request. */
const val ANALYTICS_IMPORT_SAMPLE_JSON: String = """{
  "snapshots": [
    {
      "source": "manual_import",
      "entity_type": "channel",
      "entity_key": "@example_channel",
      "semantics": "cumulative",
      "captured_at_utc": "2026-01-01T00:00:00Z",
      "metrics": {
        "subscribers": 1200,
        "views": 34000,
        "reactions": null,
        "shares": null
      }
    },
    {
      "source": "manual_import",
      "entity_type": "pack",
      "entity_key": "example_pack",
      "semantics": "interval",
      "captured_at_utc": "2026-01-02T00:00:00Z",
      "window_start_utc": "2026-01-01T00:00:00Z",
      "window_end_utc": "2026-01-02T00:00:00Z",
      "metrics": {
        "views": 120,
        "installs": null,
        "sends": 8,
        "shares": null
      }
    }
  ]
}"""

data class MetricCell(
    val name: String,
    val value: Int?,
    val missing: Boolean,
) {
    val display: String get() = if (missing || value == null) "缺失（null）" else value.toString()
}

/** Missing/omitted metrics stay null; explicit zero remains zero. */
fun metricCells(
    entityType: String,
    metrics: Map<String, Int?>,
    missingMetrics: List<String> = emptyList(),
): List<MetricCell> = AnalyticsContract.allowedMetrics(entityType).map { metric ->
    val value = metrics[metric]
    MetricCell(
        name = metric,
        value = value,
        missing = metric in missingMetrics || value == null,
    )
}

fun analyticsEntityTypeLabel(value: String): String = when (value) {
    "channel" -> "频道"
    "pack" -> "贴纸包"
    "sticker" -> "单张贴纸"
    else -> "未知类型（${value.ifBlank { "未提供" }}）"
}

fun analyticsSourceLabel(value: String): String = when (value) {
    "manual_import" -> "手动导入"
    "user_export" -> "用户导出"
    "mock_fixture" -> "模拟夹具"
    else -> "未知来源（${value.ifBlank { "未提供" }}）"
}

fun analyticsSemanticsLabel(value: String): String = when (value) {
    "cumulative" -> "累计（cumulative，截至采集时刻的累计值）"
    "interval" -> "区间（interval，指定窗口内增量）"
    else -> "未知语义（${value.ifBlank { "未提供" }}）"
}

fun analyticsSemanticsShort(value: String): String = when (value) {
    "cumulative" -> "累计"
    "interval" -> "区间"
    else -> "未知(${value.ifBlank { "未提供" }})"
}

fun analyticsWindowLabel(
    semantics: String,
    windowStartUtc: String?,
    windowEndUtc: String?,
): String = when (semantics) {
    "interval" -> {
        if (windowStartUtc.isNullOrBlank() || windowEndUtc.isNullOrBlank()) {
            "区间窗口缺失（null）"
        } else {
            "窗口 $windowStartUtc → $windowEndUtc"
        }
    }
    "cumulative" -> "累计快照（无时间窗口）"
    else -> if (windowStartUtc != null || windowEndUtc != null) {
        "窗口 ${windowStartUtc ?: "缺失"} → ${windowEndUtc ?: "缺失"}"
    } else {
        "无时间窗口"
    }
}

fun analyticsMetricValue(metrics: Map<String, Int?>, metric: String): String =
    metrics[metric]?.toString() ?: "缺失（null）"

fun analyticsSuggestionOriginLabel(origin: String): String = when (origin) {
    "rule" -> "规则建议"
    "ai" -> "AI 建议"
    else -> "未知来源（${origin.ifBlank { "未提供" }}）"
}

fun analyticsSuggestionModeLabel(response: AnalyticsSuggestResponse): String = when {
    response.mode == "ai" && response.aiUsed -> "AI + 规则建议（只读）"
    response.aiRequested && !response.aiUsed -> "规则建议（AI 未使用，已回落）"
    else -> "规则建议（未调用 AI）"
}

fun analyticsAiStatusLabel(status: String): String = when (status) {
    "not_requested" -> "未请求 AI"
    "used" -> "AI 已使用"
    "unavailable_not_configured" -> "AI 未配置，已回落规则建议"
    "skipped_no_source" -> "无匹配聚合来源，未调用 AI"
    "failed" -> "AI 调用失败，已回落规则建议"
    "rejected_out_of_bounds" -> "AI 输出证据越界被拒绝，已回落规则建议"
    else -> "未知状态（${status.ifBlank { "未提供" }}）"
}

fun analyticsAiFallbackNotice(response: AnalyticsSuggestResponse): String? {
    if (!response.aiRequested || response.aiUsed) return null
    val warning = response.warnings.firstOrNull { it.isNotBlank() }
    val detail = warning ?: response.message.takeIf { it.isNotBlank() }
    val label = analyticsAiStatusLabel(response.aiStatus)
    return if (detail == null) label else "$label · $detail"
}
