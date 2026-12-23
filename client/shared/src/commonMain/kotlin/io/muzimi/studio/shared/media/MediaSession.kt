package io.muzimi.studio.shared.media

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readRemaining
import io.muzimi.studio.shared.net.ApiBaseUrl
import io.muzimi.studio.shared.net.ApiJson
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Per-connection media access. The bearer token is attached only after the URL passes
 * [MediaUrlPolicy] (same origin, configured proxy prefix, Contract A `/api/v1/media` route)
 * and is never put into the URL, logs, or error text.
 */
class MediaSession(
    val baseUrl: ApiBaseUrl,
    private val token: String? = null,
    private val httpClient: HttpClient = createPlatformMediaHttpClient(),
    private val ownsClient: Boolean = true,
) {
    fun resolve(rawUrl: String?): MediaResult<MediaTarget> = MediaUrlPolicy.resolve(baseUrl, rawUrl)

    internal fun resolveForRequest(requestUrl: String): MediaTarget? =
        when (val resolution = resolve(requestUrl)) {
            is MediaResult.Success -> resolution.value
            is MediaResult.Failure -> null
        }

    internal fun authorizationHeaderFor(target: MediaTarget): String? {
        val secret = token?.takeIf { it.isNotBlank() } ?: return null
        // Defense in depth: only ever authorize URLs derived from a validated media target.
        if (!baseUrl.isSameOrigin(target.resolvedUrl)) return null
        return "Bearer $secret"
    }

    suspend fun fetchRange(
        rawUrl: String,
        range: MediaRange? = null,
        etag: String? = null,
        maxBytes: Long = MediaLimits.MAX_VIDEO_BYTES,
    ): MediaResult<MediaPayload> {
        if (range != null && (range.start < 0 || (range.end != null && range.end < range.start))) {
            return MediaResult.Failure(MediaError.InvalidUrl("无效的字节范围"))
        }
        val target = when (val resolution = resolve(rawUrl)) {
            is MediaResult.Success -> resolution.value
            is MediaResult.Failure -> return resolution
        }
        return try {
            httpClient.prepareGet(target.resolvedUrl) {
                header(HttpHeaders.Accept, "*/*")
                authorizationHeaderFor(target)?.let { header(HttpHeaders.Authorization, it) }
                if (range != null) {
                    header("Range", "bytes=${range.start}-${range.end?.toString() ?: ""}")
                    if (!etag.isNullOrBlank()) header("If-Range", etag)
                }
            }.execute { response ->
                val status = response.status.value
                val responseEtag = response.headers["ETag"]
                when {
                    status == 401 -> {
                        val text = readErrorText(response)
                        MediaResult.Failure(
                            MediaError.Unauthorized(parseErrorMessage(text, status)),
                        )
                    }
                    status in 300..399 -> {
                        MediaResult.Failure(MediaError.Redirect(status, "服务器返回重定向，已拒绝跟随"))
                    }
                    status == 416 -> {
                        MediaResult.Failure(MediaError.RangeNotSatisfiable("服务器无法满足请求的字节范围"))
                    }
                    status != 200 && status != 206 -> {
                        val text = readErrorText(response)
                        MediaResult.Failure(MediaError.Http(status, parseErrorMessage(text, status)))
                    }
                    else -> {
                        val declaredLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                        if (declaredLength != null && declaredLength > maxBytes) {
                            MediaResult.Failure(
                                MediaError.TooLarge(maxBytes, "Content-Length=$declaredLength"),
                            )
                        } else {
                            val readLimit = if (maxBytes >= Long.MAX_VALUE) Long.MAX_VALUE else maxBytes + 1
                            val bytes = readBounded(response.bodyAsChannel(), readLimit)
                            if (bytes.size.toLong() > maxBytes) {
                                MediaResult.Failure(MediaError.TooLarge(maxBytes, "实际大小超过上限"))
                            } else {
                                val contentRange = response.headers["Content-Range"]
                                if (status == 206 && contentRange.isNullOrBlank()) {
                                    MediaResult.Failure(MediaError.Protocol("206 响应缺少 Content-Range"))
                                } else {
                                    MediaResult.Success(
                                        MediaPayload(
                                            bytes = bytes,
                                            status = status,
                                            etag = responseEtag,
                                            contentRange = contentRange,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MediaResult.Failure(MediaError.Network("媒体请求失败"))
        }
    }

    private suspend fun readErrorText(response: HttpResponse): String {
        val bytes = try {
            readBounded(response.bodyAsChannel(), ERROR_TEXT_LIMIT.toLong())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ""
        }
        return bytes.decodeToString(throwOnInvalidSequence = false)
    }

    private suspend fun readBounded(channel: ByteReadChannel, limit: Long): ByteArray =
        channel.readRemaining(limit).readByteArray()

    private companion object {
        const val ERROR_TEXT_LIMIT = 4096
    }

    /** Retries once without Range/If-Range when a range request gets 416. */
    suspend fun fetchRangeWithReset(
        rawUrl: String,
        range: MediaRange? = null,
        etag: String? = null,
        maxBytes: Long = MediaLimits.MAX_VIDEO_BYTES,
    ): MediaResult<MediaPayload> {
        val first = fetchRange(rawUrl, range, etag, maxBytes)
        if (first is MediaResult.Failure && first.error is MediaError.RangeNotSatisfiable) {
            val retry = fetchRange(rawUrl, range = null, etag = null, maxBytes = maxBytes)
            return if (retry is MediaResult.Success) {
                MediaResult.Success(retry.value.copy(rangeReset = true))
            } else {
                retry
            }
        }
        if (first is MediaResult.Success && range != null) {
            if (first.value.status == 200) {
                return MediaResult.Success(first.value.copy(rangeReset = true))
            }
        }
        return first
    }

    suspend fun loadBytes(
        rawUrl: String,
        maxBytes: Long = MediaLimits.MAX_IMAGE_BYTES,
    ): MediaResult<ByteArray> {
        val result = fetchRangeWithReset(rawUrl, maxBytes = maxBytes)
        return when (result) {
            is MediaResult.Success -> MediaResult.Success(result.value.bytes)
            is MediaResult.Failure -> return result
        }
    }

    fun close() {
        if (ownsClient) httpClient.close()
    }

    private fun parseErrorMessage(text: String, status: Int): String {
        val element = runCatching { ApiJson.parseToJsonElement(text) }.getOrNull()
        val obj = element as? JsonObject
        val detail = obj?.get("detail")
        val raw = (obj?.get("message") as? JsonPrimitive)?.contentOrNull
            ?: (obj?.get("error") as? JsonPrimitive)?.contentOrNull
            ?: (detail as? JsonPrimitive)?.contentOrNull
            ?: (detail as? JsonObject)?.get("message")?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?: when (status) {
                401 -> "令牌缺失或无效"
                416 -> "请求的媒体范围无效"
                else -> "请求失败"
            }
        return redact(raw.take(300))
    }

    private fun redact(text: String): String {
        val secret = token?.takeIf { it.isNotBlank() } ?: return text
        return text.replace(secret, "***")
    }
}
