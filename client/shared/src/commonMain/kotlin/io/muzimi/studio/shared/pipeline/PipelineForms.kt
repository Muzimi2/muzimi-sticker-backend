package io.muzimi.studio.shared.pipeline

import io.muzimi.studio.shared.api.generated.PipelineCollectRequest
import io.muzimi.studio.shared.api.generated.PipelineConvertRequest
import io.muzimi.studio.shared.api.generated.PipelineDraftBuildRequest
import io.muzimi.studio.shared.api.generated.PipelinePackPlanRequest
import io.muzimi.studio.shared.api.generated.PipelineTagRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

enum class PipelineStage(val key: String, val label: String) {
    COLLECT("collect", "采集"),
    CONVERT("convert", "转码"),
    TAG("tag", "打标"),
    PACK("pack", "编包"),
    DRAFT("draft", "出稿"),
}

enum class CollectAction(val wire: String, val label: String) {
    FETCH_METADATA("fetch-metadata", "抓取元数据"),
    DOWNLOAD("download", "下载"),
    ORGANIZE("organize", "整理"),
    CLASSIFY_HARUYA("classify-haruya", "分类 Haruya"),
}

enum class TagAction(val wire: String, val label: String) {
    TAG("tag", "打标"),
    RESTORE_HARUYA_GT("restore-haruya-gt", "恢复 Haruya GT"),
}

private fun csvList(raw: String): List<String>? =
    raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }

private fun csvIntList(raw: String): List<Int>? {
    val parts = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) return null
    val result = mutableListOf<Int>()
    for (part in parts) {
        val value = part.toIntOrNull() ?: return null
        if (value <= 0) return null
        result += value
    }
    return result
}

private fun parseOptionalSegment(raw: String, label: String): String? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    if (value == "." || value == ".." || value.contains('/') || value.contains('\\')) {
        return "$label 不能包含路径分隔符或点段"
    }
    if (value.any { it.code < 0x20 || it.code == 0x7f }) return "$label 包含控制字符"
    return null
}

data class CollectActionForm(
    val action: CollectAction = CollectAction.ORGANIZE,
    val artist: String = "",
    val character: String = "",
    val limit: String = "",
    val force: Boolean = false,
    val dryRun: Boolean = false,
    val extraArgs: String = "{}",
) {
    fun validate(): String? {
        parseOptionalSegment(artist, "artist")?.let { return it }
        parseOptionalSegment(character, "character")?.let { return it }
        val rawLimit = limit.trim()
        if (rawLimit.isNotEmpty()) {
            val parsed = rawLimit.toIntOrNull() ?: return "limit 必须是整数"
            if (parsed < 1) return "limit 必须 ≥ 1"
        }
        val extra = extraArgs.trim().ifEmpty { "{}" }
        val element = runCatching { Json.parseToJsonElement(extra) }.getOrNull()
        if (element !is JsonObject) return "extra_args 必须是 JSON 对象"
        return null
    }

    fun toRequest(): PipelineCollectRequest = PipelineCollectRequest(
        artist = artist.trim().takeIf { it.isNotEmpty() },
        character = character.trim().takeIf { it.isNotEmpty() },
        limit = limit.trim().toIntOrNull(),
        force = force,
        dryRun = dryRun,
        extraArgs = runCatching {
            Json.parseToJsonElement(extraArgs.trim().ifEmpty { "{}" }) as? JsonObject
        }.getOrNull() ?: JsonObject(emptyMap()),
    )
}

data class ConvertForm(
    val artist: String = "",
    val character: String = "",
    val versions: String = "",
    val excludeVersions: String = "",
    val stickerIds: String = "",
    val upscale: String = "none",
    val antiflicker: String = "none",
    val alphaMode: String = "lanczos",
    val workers: String = "4",
    val cpuUsed: String = "2",
    val force: Boolean = false,
    val retryFailed: Boolean = false,
    val dryRun: Boolean = false,
) {
    fun validate(): String? {
        parseOptionalSegment(artist, "artist")?.let { return it }
        parseOptionalSegment(character, "character")?.let { return it }
        val idsRaw = stickerIds.trim()
        if (idsRaw.isNotEmpty()) {
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (ids.any { (it.toIntOrNull() ?: -1) <= 0 }) return "sticker_ids 必须是正整数，逗号分隔"
        }
        val workersInt = workers.trim().toIntOrNull() ?: return "workers 必须是整数"
        if (workersInt !in 1..16) return "workers 必须在 1–16 之间"
        val cpuInt = cpuUsed.trim().toIntOrNull() ?: return "cpu_used 必须是整数"
        if (cpuInt !in 0..5) return "cpu_used 必须在 0–5 之间"
        if (upscale.trim().isEmpty()) return "upscale 不能为空"
        if (antiflicker.trim().isEmpty()) return "antiflicker 不能为空"
        if (alphaMode.trim().isEmpty()) return "alpha_mode 不能为空"
        return null
    }

    fun toRequest(): PipelineConvertRequest {
        val ids = csvIntList(stickerIds)
        return PipelineConvertRequest(
            artist = artist.trim().takeIf { it.isNotEmpty() },
            character = character.trim().takeIf { it.isNotEmpty() },
            versions = csvList(versions),
            excludeVersions = csvList(excludeVersions),
            stickerIds = ids,
            upscale = upscale.trim(),
            antiflicker = antiflicker.trim(),
            alphaMode = alphaMode.trim(),
            workers = workers.trim().toIntOrNull() ?: 4,
            cpuUsed = cpuUsed.trim().toIntOrNull() ?: 2,
            force = force,
            retryFailed = retryFailed,
            dryRun = dryRun,
        )
    }
}

data class TagForm(
    val action: TagAction = TagAction.TAG,
    val provider: String = "local",
    val model: String = "",
    val artist: String = "",
    val character: String = "",
    val versions: String = "",
    val force: Boolean = false,
    val retagUnreviewed: Boolean = false,
) {
    fun validate(): String? {
        if (provider.trim().isEmpty()) return "provider 为必需字段"
        parseOptionalSegment(artist, "artist")?.let { return it }
        parseOptionalSegment(character, "character")?.let { return it }
        if (model.trim().any { it.code < 0x20 || it.code == 0x7f }) return "model 包含控制字符"
        return null
    }

    fun toRequest(): PipelineTagRequest = PipelineTagRequest(
        action = action.wire,
        provider = provider.trim(),
        model = model.trim().takeIf { it.isNotEmpty() },
        artist = artist.trim().takeIf { it.isNotEmpty() },
        character = character.trim().takeIf { it.isNotEmpty() },
        versions = csvList(versions),
        force = force,
        retagUnreviewed = retagUnreviewed,
    )
}

data class PackPlanForm(
    val artist: String = "",
    val character: String = "",
    val versions: String = "",
    val workMinor: String = "",
    val autoTag: Boolean = false,
    val provider: String = "local",
    val cleanStale: Boolean = false,
    val dryRun: Boolean = false,
) {
    fun validate(): String? {
        parseOptionalSegment(artist, "artist")?.let { return it }
        parseOptionalSegment(character, "character")?.let { return it }
        parseOptionalSegment(workMinor, "work_minor")?.let { return it }
        if (provider.trim().isEmpty()) return "provider 为必需字段"
        return null
    }

    fun toRequest(): PipelinePackPlanRequest = PipelinePackPlanRequest(
        artist = artist.trim().takeIf { it.isNotEmpty() },
        character = character.trim().takeIf { it.isNotEmpty() },
        versions = csvList(versions),
        workMinor = workMinor.trim().takeIf { it.isNotEmpty() },
        autoTag = autoTag,
        provider = provider.trim(),
        cleanStale = cleanStale,
        dryRun = dryRun,
    )
}

data class DraftBuildForm(
    val artist: String = "",
    val character: String = "",
    val versions: String = "",
    val mode: String = "per-pack",
    val maxTiles: String = "20",
    val withAnimated: Boolean = true,
    val animatedFps: String = "15",
    val animatedDurationS: String = "3.0",
    val cleanStale: Boolean = false,
    val dryRun: Boolean = false,
) {
    fun validate(): String? {
        parseOptionalSegment(artist, "artist")?.let { return it }
        parseOptionalSegment(character, "character")?.let { return it }
        if (mode.trim().isEmpty()) return "mode 为必需字段"
        val tiles = maxTiles.trim().toIntOrNull() ?: return "max_tiles 必须是整数"
        if (tiles !in 1..50) return "max_tiles 必须在 1–50 之间"
        val fps = animatedFps.trim().toIntOrNull() ?: return "animated_fps 必须是整数"
        if (fps !in 5..30) return "animated_fps 必须在 5–30 之间"
        val duration = animatedDurationS.trim().toDoubleOrNull() ?: return "animated_duration_s 必须是数字"
        if (duration < 0.5 || duration > 10.0) return "animated_duration_s 必须在 0.5–10 之间"
        return null
    }

    fun toRequest(): PipelineDraftBuildRequest = PipelineDraftBuildRequest(
        artist = artist.trim().takeIf { it.isNotEmpty() },
        character = character.trim().takeIf { it.isNotEmpty() },
        versions = csvList(versions),
        mode = mode.trim(),
        maxTiles = maxTiles.trim().toIntOrNull() ?: 20,
        withAnimated = withAnimated,
        animatedFps = animatedFps.trim().toIntOrNull() ?: 15,
        animatedDurationS = animatedDurationS.trim().toDoubleOrNull() ?: 3.0,
        cleanStale = cleanStale,
        dryRun = dryRun,
    )
}
