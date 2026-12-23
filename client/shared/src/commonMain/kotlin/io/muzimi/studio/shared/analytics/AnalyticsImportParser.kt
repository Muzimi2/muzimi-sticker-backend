package io.muzimi.studio.shared.analytics

import io.muzimi.studio.shared.api.generated.AnalyticsImportRequest
import io.muzimi.studio.shared.api.generated.AnalyticsSnapshotInput
import kotlinx.serialization.json.Json

sealed interface ImportParseResult {
    data class Valid(
        val request: AnalyticsImportRequest,
        val duplicateCount: Int,
    ) : ImportParseResult

    data class Invalid(val message: String) : ImportParseResult
}

/** Strict local validation for user-pasted sanitized aggregate JSON before explicit confirmation. */
object AnalyticsImportParser {
    private val strictJson = Json {
        ignoreUnknownKeys = false
        isLenient = false
    }

    private val entityKeyRegex = Regex("^[A-Za-z0-9_@.:-]+$")
    private val utcRegex = Regex(
        """^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})(?::(\d{2})(?:\.(\d{1,9}))?)?(?:[Zz]|\+00:00)$""",
    )

    fun normalizeUtcOrNull(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        val match = utcRegex.matchEntire(value) ?: return null
        val year = match.groupValues[1].toIntOrNull() ?: return null
        val month = match.groupValues[2].toIntOrNull() ?: return null
        val day = match.groupValues[3].toIntOrNull() ?: return null
        val hour = match.groupValues[4].toIntOrNull() ?: return null
        val minute = match.groupValues[5].toIntOrNull() ?: return null
        val second = match.groupValues[6].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
        if (month !in 1..12 || day !in 1..daysInMonth(year, month)) return null
        if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
        return buildString {
            append(year.toString().padStart(4, '0'))
            append('-')
            append(month.toString().padStart(2, '0'))
            append('-')
            append(day.toString().padStart(2, '0'))
            append('T')
            append(hour.toString().padStart(2, '0'))
            append(':')
            append(minute.toString().padStart(2, '0'))
            append(':')
            append(second.toString().padStart(2, '0'))
            append('Z')
        }
    }

    fun validateEntityKey(key: String): String? = when {
        key.isEmpty() -> "entity_key 不能为空"
        key.length > 128 -> "entity_key 长度不能超过 128"
        !entityKeyRegex.matches(key) -> "entity_key 仅允许字母、数字及 _ @ . : -"
        else -> null
    }

    fun parse(raw: String): ImportParseResult {
        val text = raw.trim()
        if (text.isEmpty()) return ImportParseResult.Invalid("请粘贴脱敏聚合统计 JSON（不会自动填充任何示例数据）")
        val request = try {
            strictJson.decodeFromString(AnalyticsImportRequest.serializer(), text)
        } catch (e: Exception) {
            return ImportParseResult.Invalid(
                "JSON 不符合脱敏统计导入契约：仅允许契约字段，禁止额外身份明细或文件路径（${e.message?.take(100) ?: "解析失败"}）",
            )
        }
        val count = request.snapshots.size
        if (count < 1) return ImportParseResult.Invalid("至少需要 1 条快照")
        if (count > AnalyticsContract.maxImportSnapshots) {
            return ImportParseResult.Invalid("单次最多导入 ${AnalyticsContract.maxImportSnapshots} 条快照（当前 $count）")
        }

        val normalized = mutableListOf<AnalyticsSnapshotInput>()
        request.snapshots.forEachIndexed { index, snapshot ->
            val result = validateSnapshot(snapshot, index)
            if (result is SnapshotValidation.Invalid) return ImportParseResult.Invalid(result.message)
            normalized += (result as SnapshotValidation.Valid).snapshot
        }

        val seen = mutableMapOf<SnapshotIdentity, SeenSnapshot>()
        var duplicates = 0
        normalized.forEachIndexed { index, snapshot ->
            val identity = SnapshotIdentity(
                source = snapshot.source,
                entityType = snapshot.entityType,
                entityKey = snapshot.entityKey,
                semantics = snapshot.semantics,
                capturedAtUtc = snapshot.capturedAtUtc,
                windowStartUtc = snapshot.windowStartUtc,
                windowEndUtc = snapshot.windowEndUtc,
            )
            val metrics = snapshot.metrics.filterValues { it != null }.mapValues { it.value ?: 0 }
            val prior = seen[identity]
            if (prior == null) {
                seen[identity] = SeenSnapshot(index = index, metrics = metrics)
            } else if (prior.metrics != metrics) {
                return ImportParseResult.Invalid(
                    "批内冲突：第 ${index + 1} 条与第 ${prior.index + 1} 条为相同标识的重复快照但指标值不同；" +
                        "服务端将拒绝整批（409）并整体回滚，请修正后再导入",
                )
            } else {
                duplicates += 1
            }
        }
        return ImportParseResult.Valid(AnalyticsImportRequest(snapshots = normalized), duplicateCount = duplicates)
    }

    private data class SeenSnapshot(
        val index: Int,
        val metrics: Map<String, Int>,
    )

    private sealed interface SnapshotValidation {
        data class Valid(val snapshot: AnalyticsSnapshotInput) : SnapshotValidation
        data class Invalid(val message: String) : SnapshotValidation
    }

    private fun validateSnapshot(input: AnalyticsSnapshotInput, index: Int): SnapshotValidation {
        val label = "第 ${index + 1} 条快照"
        if (input.source !in AnalyticsContract.sources) {
            return SnapshotValidation.Invalid("$label source 不受支持：${input.source}")
        }
        if (input.entityType !in AnalyticsContract.entityTypes) {
            return SnapshotValidation.Invalid("$label entity_type 不受支持：${input.entityType}")
        }
        validateEntityKey(input.entityKey)?.let {
            return SnapshotValidation.Invalid("$label $it")
        }
        if (input.semantics !in AnalyticsContract.semantics) {
            return SnapshotValidation.Invalid("$label semantics 不受支持：${input.semantics}")
        }
        val captured = normalizeUtcOrNull(input.capturedAtUtc)
            ?: return SnapshotValidation.Invalid("$label captured_at_utc 必须是显式 UTC ISO-8601 时间（Z 或 +00:00）")
        val windowStart: String?
        val windowEnd: String?
        if (input.semantics == "interval") {
            val rawStart = input.windowStartUtc?.takeIf { it.isNotBlank() }
            val rawEnd = input.windowEndUtc?.takeIf { it.isNotBlank() }
            if (rawStart == null || rawEnd == null) {
                return SnapshotValidation.Invalid("$label interval 语义必须同时提供 window_start_utc 与 window_end_utc")
            }
            windowStart = normalizeUtcOrNull(rawStart)
                ?: return SnapshotValidation.Invalid("$label window_start_utc 必须是显式 UTC ISO-8601 时间")
            windowEnd = normalizeUtcOrNull(rawEnd)
                ?: return SnapshotValidation.Invalid("$label window_end_utc 必须是显式 UTC ISO-8601 时间")
            if (windowStart >= windowEnd) {
                return SnapshotValidation.Invalid("$label window_start_utc 必须早于 window_end_utc")
            }
        } else {
            if (input.windowStartUtc != null || input.windowEndUtc != null) {
                return SnapshotValidation.Invalid("$label cumulative 语义不得包含 window_start_utc/window_end_utc")
            }
            windowStart = null
            windowEnd = null
        }
        val allowed = AnalyticsContract.allowedMetrics(input.entityType)
        input.metrics.forEach { (metric, value) ->
            if (metric !in allowed) {
                return SnapshotValidation.Invalid(
                    "$label metrics 含 ${input.entityType} 不支持的指标 '$metric'；允许：${allowed.joinToString("、")}",
                )
            }
            if (value != null && value < 0) {
                return SnapshotValidation.Invalid("$label 指标 '$metric' 必须是非负整数或 null（缺失）")
            }
        }
        return SnapshotValidation.Valid(
            input.copy(
                capturedAtUtc = captured,
                windowStartUtc = windowStart,
                windowEndUtc = windowEnd,
            ),
        )
    }

    private fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
        else -> 0
    }

    private data class SnapshotIdentity(
        val source: String,
        val entityType: String,
        val entityKey: String,
        val semantics: String,
        val capturedAtUtc: String,
        val windowStartUtc: String?,
        val windowEndUtc: String?,
    )
}
