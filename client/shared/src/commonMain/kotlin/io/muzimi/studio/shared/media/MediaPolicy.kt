package io.muzimi.studio.shared.media

import io.ktor.http.HttpMethod
import io.muzimi.studio.shared.net.ApiBaseUrl
import io.muzimi.studio.shared.net.ApiRoutes

/** Hard limits enforced before any bytes are handed to an image decoder or ffmpeg. */
object MediaLimits {
    const val MAX_VIDEO_BYTES: Long = 50L * 1024 * 1024
    const val MAX_IMAGE_BYTES: Long = 12L * 1024 * 1024
    const val DESKTOP_MAX_FPS: Int = 12
    const val DESKTOP_FRAME_WIDTH: Int = 480
    const val DESKTOP_FRAME_HEIGHT: Int = 270
}

sealed interface MediaError {
    val message: String

    data class InvalidUrl(override val message: String) : MediaError
    data class Unauthorized(override val message: String) : MediaError
    data class Http(val status: Int, override val message: String) : MediaError
    data class RangeNotSatisfiable(override val message: String) : MediaError
    data class Redirect(val status: Int, override val message: String) : MediaError
    data class Network(override val message: String) : MediaError
    data class TooLarge(val limitBytes: Long, override val message: String) : MediaError
    data class Protocol(override val message: String) : MediaError
}

fun MediaError.userMessage(): String = when (this) {
    is MediaError.InvalidUrl -> "媒体地址无效：$message"
    is MediaError.Unauthorized -> "401 未授权：$message"
    is MediaError.Http -> "HTTP $status：$message"
    is MediaError.RangeNotSatisfiable -> "媒体范围失效（416）：$message"
    is MediaError.Redirect -> "媒体重定向已拒绝（HTTP $status）"
    is MediaError.Network -> "媒体网络错误：$message"
    is MediaError.TooLarge -> "媒体超过大小上限（$limitBytes 字节）"
    is MediaError.Protocol -> "媒体协议错误：$message"
}

sealed interface MediaResult<out T> {
    data class Success<T>(val value: T) : MediaResult<T>
    data class Failure(val error: MediaError) : MediaResult<Nothing>
}

enum class MediaKind(val isVideo: Boolean, val isImage: Boolean) {
    MP4(true, false),
    WEBM(true, false),
    IMAGE(false, true),
    MARKDOWN(false, false),
}

data class MediaTarget(
    val apiPath: String,
    val query: String?,
    val resolvedUrl: String,
    val kind: MediaKind,
)

data class MediaRange(val start: Long, val end: Long? = null)

data class MediaPayload(
    val bytes: ByteArray,
    val status: Int,
    val etag: String?,
    val contentRange: String?,
    val rangeReset: Boolean = false,
)

data class MediaPlayerError(
    val unauthorized: Boolean,
    val message: String,
) {
    companion object {
        fun from(error: MediaError): MediaPlayerError =
            MediaPlayerError(error is MediaError.Unauthorized, error.userMessage())
    }
}

class MediaUrlException(message: String) : Exception(message)

/**
 * Validates and canonicalizes media URLs per docs/api.md section 4.5.
 * Only same-origin `/api/v1/media/...` Contract A routes are accepted; the configured
 * reverse-proxy prefix is preserved and credentials/queries/fragments/dot segments are rejected
 * where the contract does not allow them.
 */
object MediaUrlPolicy {
    private val draftAssets = setOf("preview_grid.mp4", "preview_grid.png", "post_draft.md")
    private val draftThumbSizes = setOf("320", "640")
    private val stickerKinds = setOf("webm", "raw", "keyframe")

    fun resolve(baseUrl: ApiBaseUrl, rawUrl: String?): MediaResult<MediaTarget> {
        if (rawUrl.isNullOrBlank()) return invalid("缺少媒体地址")
        if (rawUrl.length > 2048) return invalid("地址过长")
        if (rawUrl.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) {
            return invalid("地址包含空白或控制字符")
        }
        if (rawUrl.contains('\\') || rawUrl.contains('#')) {
            return invalid("地址包含非法片段或分隔符")
        }
        return try {
            val parsed = when {
                rawUrl.startsWith("//") -> return invalid("不允许协议相对地址")
                rawUrl.startsWith("http://", ignoreCase = true) ||
                    rawUrl.startsWith("https://", ignoreCase = true) -> parseAbsolute(baseUrl, rawUrl)
                rawUrl.startsWith("/") -> parseRelative(rawUrl)
                else -> return invalid("媒体地址必须为同源绝对地址或以 / 开头的 API 路径")
            }
            val target = validateApiPath(baseUrl, parsed.first, parsed.second)
            MediaResult.Success(target)
        } catch (e: MediaUrlException) {
            invalid(e.message ?: "媒体地址无效")
        }
    }

    private fun parseAbsolute(baseUrl: ApiBaseUrl, rawUrl: String): Pair<String, String?> {
        if (!baseUrl.isSameOrigin(rawUrl)) {
            throw MediaUrlException("媒体地址与当前连接档案不同源")
        }
        val schemeEnd = rawUrl.indexOf("://")
        if (schemeEnd <= 0) throw MediaUrlException("媒体地址格式无效")
        val rest = rawUrl.substring(schemeEnd + 3)
        val slash = rest.indexOf('/')
        if (slash < 0) throw MediaUrlException("媒体地址缺少路径")
        val pathAndQuery = rest.substring(slash)
        val q = pathAndQuery.indexOf('?')
        val path = if (q >= 0) pathAndQuery.substring(0, q) else pathAndQuery
        val query = if (q >= 0) pathAndQuery.substring(q + 1) else null
        val apiPath = if (baseUrl.prefix.isEmpty()) {
            path
        } else {
            if (!path.startsWith(baseUrl.prefix + "/")) {
                throw MediaUrlException("媒体地址未包含当前代理前缀")
            }
            path.removePrefix(baseUrl.prefix)
        }
        return apiPath to query
    }

    private fun parseRelative(rawUrl: String): Pair<String, String?> {
        val q = rawUrl.indexOf('?')
        val path = if (q >= 0) rawUrl.substring(0, q) else rawUrl
        val query = if (q >= 0) rawUrl.substring(q + 1) else null
        return path to query
    }

    private fun validateApiPath(
        baseUrl: ApiBaseUrl,
        apiPath: String,
        query: String?,
    ): MediaTarget {
        if (!apiPath.startsWith("/api/v1/media/") && !apiPath.startsWith("/api/v1/publications/")) {
            throw MediaUrlException("仅允许 /api/v1/media 与发布档案媒体路径")
        }
        if (apiPath.contains("//") || apiPath.endsWith("/")) {
            throw MediaUrlException("媒体路径格式无效")
        }
        val segments = apiPath.split('/').drop(1)
        if (segments.isEmpty() || segments.any { it.isEmpty() || isUnsafeSegment(it) }) {
            throw MediaUrlException("媒体路径包含非法片段")
        }
        val route = ApiRoutes.match(HttpMethod.Get, apiPath)
            ?: throw MediaUrlException("媒体路径不在契约中")
        if (!route.path.startsWith("/api/v1/media/") &&
            route.path != "/api/v1/publications/{publication_id}/media/{index}"
        ) {
            throw MediaUrlException("路径不是媒体接口")
        }
        val resolvedUrl = try {
            baseUrl.resolve(apiPath) + (query?.let { "?$it" } ?: "")
        } catch (e: Exception) {
            throw MediaUrlException(e.message ?: "无法构造媒体地址")
        }
        return when {
            apiPath.startsWith("/api/v1/media/drafts/") -> {
                val parts = apiPath.removePrefix("/api/v1/media/drafts/").split('/')
                if (parts.size != 2 || parts[0].isEmpty() || parts[1] !in draftAssets) {
                    throw MediaUrlException("草稿媒体资源不受支持")
                }
                val kind = when (parts[1]) {
                    "preview_grid.mp4" -> MediaKind.MP4
                    "preview_grid.png" -> MediaKind.IMAGE
                    else -> MediaKind.MARKDOWN
                }
                val normalizedQuery = if (parts[1] == "preview_grid.png") {
                    validateDraftPngQuery(query)
                } else {
                    if (query != null) throw MediaUrlException("草稿媒体接口不接受查询参数")
                    null
                }
                MediaTarget(
                    apiPath = apiPath,
                    query = normalizedQuery,
                    resolvedUrl = if (normalizedQuery == null) resolvedUrl else baseUrl.resolve(apiPath) + "?$normalizedQuery",
                    kind = kind,
                )
            }
            apiPath.startsWith("/api/v1/media/stickers/") -> {
                val id = apiPath.removePrefix("/api/v1/media/stickers/")
                if (id.isEmpty() || id.contains('/') || id.any { it !in '0'..'9' }) {
                    throw MediaUrlException("贴纸媒体 ID 必须为整数")
                }
                val kindParam = validateStickerQuery(query)
                val kind = when (kindParam ?: "webm") {
                    "webm" -> MediaKind.WEBM
                    else -> MediaKind.IMAGE
                }
                MediaTarget(apiPath = apiPath, query = query, resolvedUrl = resolvedUrl, kind = kind)
            }
            apiPath.startsWith("/api/v1/publications/") -> {
                val parts = apiPath.removePrefix("/api/v1/publications/").split('/')
                val index = parts.getOrNull(2)
                if (parts.size != 3 || parts[0].isEmpty() || parts[1] != "media" ||
                    index == null || index.isEmpty() || index.any { it !in '0'..'9' } ||
                    index.toIntOrNull() == null || query != null
                ) {
                    throw MediaUrlException("发布档案媒体路径不受支持")
                }
                // Archived publication media is served as immutable bytes; images decode directly.
                MediaTarget(apiPath = apiPath, query = null, resolvedUrl = resolvedUrl, kind = MediaKind.IMAGE)
            }
            else -> throw MediaUrlException("媒体路径不受支持")
        }
    }

    /** Draft static previews accept only the single optional `thumb=320|640` low-bandwidth override. */
    private fun validateDraftPngQuery(query: String?): String? {
        if (query == null) return null
        if (query.isEmpty()) throw MediaUrlException("草稿媒体查询参数为空")
        val parts = query.split('&')
        if (parts.size != 1) throw MediaUrlException("草稿媒体查询参数过多")
        val pair = parts[0].split('=', limit = 2)
        if (pair.size != 2 || pair[0] != "thumb" || pair[1] !in draftThumbSizes) {
            throw MediaUrlException("草稿媒体 thumb 参数仅支持 320 或 640")
        }
        return "thumb=${pair[1]}"
    }

    private fun validateStickerQuery(query: String?): String? {
        if (query == null) return null
        if (query.isEmpty()) throw MediaUrlException("贴纸媒体查询参数为空")
        val parts = query.split('&')
        if (parts.size != 1) throw MediaUrlException("贴纸媒体查询参数过多")
        val pair = parts[0].split('=', limit = 2)
        if (pair.size != 2 || pair[0] != "kind" || pair[1] !in stickerKinds) {
            throw MediaUrlException("贴纸媒体 kind 参数不受支持")
        }
        return pair[1]
    }

    private fun isUnsafeSegment(segment: String): Boolean {
        val lower = segment.lowercase()
        if (lower == "." || lower == "..") return true
        if (lower.contains("%2f") || lower.contains("%5c") || lower.contains("%00")) return true
        val normalizedDots = lower.replace("%2e", ".")
        return normalizedDots == "." || normalizedDots == ".."
    }

    private fun invalid(message: String): MediaResult.Failure =
        MediaResult.Failure(MediaError.InvalidUrl(message))
}
