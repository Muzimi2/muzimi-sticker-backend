package io.muzimi.studio.shared.media

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.muzimi.studio.shared.net.ApiBaseUrl
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaRangeTest {
    private data class Recorded(
        val url: String,
        val authorization: String?,
        val range: String?,
        val ifRange: String?,
    )

    private data class MockReply(
        val status: HttpStatusCode,
        val body: ByteArray,
        val headers: Headers,
    )

    private fun headers(vararg pairs: Pair<String, String>): Headers =
        headersOf(*pairs.map { (name, value) -> name to listOf(value) }.toTypedArray())

    private fun mockClient(
        records: MutableList<Recorded>,
        responder: (HttpRequestData) -> MockReply,
    ): HttpClient {
        val engine = MockEngine { request ->
            records += Recorded(
                url = request.url.toString(),
                authorization = request.headers[HttpHeaders.Authorization],
                range = request.headers["Range"],
                ifRange = request.headers["If-Range"],
            )
            val reply = responder(request)
            respond(content = reply.body, status = reply.status, headers = reply.headers)
        }
        return HttpClient(engine) { configureMediaClient() }
    }

    @Test
    fun onlySameOriginCompliantMediaPathsReceiveBearer() = runBlocking {
        val records = mutableListOf<Recorded>()
        val client = mockClient(records) {
            MockReply(
                status = HttpStatusCode.OK,
                body = "ok".encodeToByteArray(),
                headers = headers("ETag" to "v1", "Content-Type" to "image/png"),
            )
        }
        val base = ApiBaseUrl.parse("http://127.0.0.1:8000/proxy", false)
        val session = MediaSession(base, "fake-token", client)
        try {
            val relative = session.fetchRange("/api/v1/media/drafts/key/preview_grid.png")
            assertTrue(relative is MediaResult.Success<*>)
            val absolute = session.fetchRange("http://127.0.0.1:8000/proxy/api/v1/media/stickers/42?kind=webm")
            assertTrue(absolute is MediaResult.Success<*>)
            assertEquals("v1", (absolute as MediaResult.Success<MediaPayload>).value.etag)

            val invalid = listOf(
                "",
                "http://evil.example/api/v1/media/drafts/key/preview_grid.png",
                "https://127.0.0.1:8000/proxy/api/v1/media/drafts/key/preview_grid.png",
                "http://127.0.0.1:9000/proxy/api/v1/media/drafts/key/preview_grid.png",
                "http://127.0.0.1:8000/api/v1/media/drafts/key/preview_grid.png",
                "//127.0.0.1:8000/proxy/api/v1/media/drafts/key/preview_grid.png",
                "/proxy/api/v1/media/drafts/key/preview_grid.png",
                "/api/v1/media/../drafts/key/preview_grid.png",
                "/api/v1/media/drafts/%2e%2e/preview_grid.png",
                "/api/v1/media/drafts/key/preview_grid.png?x=1",
                "/api/v1/media/drafts/key/secret.txt",
                "/api/v1/media/stickers/abc",
                "/api/v1/media/stickers/1?kind=mp4",
                "/api/v1/media/stickers/1?kind=webm&extra=1",
                "/api/v1/media/stickers/1/extra",
                "/api/v1/health",
                "/api/v1/drafts/key",
            )
            invalid.forEach { raw ->
                val result = session.fetchRange(raw)
                assertTrue(result is MediaResult.Failure, "应为非法媒体地址：$raw")
                assertTrue((result as MediaResult.Failure).error is MediaError.InvalidUrl)
            }
            assertTrue(session.resolve(null) is MediaResult.Failure)

            assertEquals(2, records.size)
            assertEquals("Bearer fake-token", records[0].authorization)
            assertEquals("Bearer fake-token", records[1].authorization)
            assertEquals(
                "http://127.0.0.1:8000/proxy/api/v1/media/drafts/key/preview_grid.png",
                records[0].url,
            )
            assertEquals(
                "http://127.0.0.1:8000/proxy/api/v1/media/stickers/42?kind=webm",
                records[1].url,
            )
            records.forEach { assertFalse(it.url.contains("fake-token")) }
        } finally {
            session.close()
        }
    }

    @Test
    fun draftStaticThumbWhitelistAndPublicationMediaKeepSameOriginPolicy() = runBlocking {
        val records = mutableListOf<Recorded>()
        val client = mockClient(records) {
            MockReply(
                status = HttpStatusCode.OK,
                body = "img".encodeToByteArray(),
                headers = headers("Content-Type" to "image/png"),
            )
        }
        val base = ApiBaseUrl.parse("http://127.0.0.1:8000/proxy", false)
        val session = MediaSession(base, "fake-token", client)
        try {
            val resolved = session.resolve("/api/v1/media/drafts/key/preview_grid.png?thumb=320")
            assertTrue(resolved is MediaResult.Success<*>)
            val target = (resolved as MediaResult.Success<MediaTarget>).value
            assertEquals("thumb=320", target.query)
            assertEquals(
                "http://127.0.0.1:8000/proxy/api/v1/media/drafts/key/preview_grid.png?thumb=320",
                target.resolvedUrl,
            )
            assertEquals(MediaKind.IMAGE, target.kind)

            assertTrue(session.fetchRange("/api/v1/media/drafts/key/preview_grid.png?thumb=320") is MediaResult.Success<*>)
            assertTrue(
                session.fetchRange(
                    "http://127.0.0.1:8000/proxy/api/v1/media/drafts/key/preview_grid.png?thumb=640",
                ) is MediaResult.Success<*>,
            )
            assertTrue(session.fetchRange("/api/v1/publications/pub-1/media/0") is MediaResult.Success<*>)

            val invalid = listOf(
                "/api/v1/media/drafts/key/preview_grid.png?thumb=480",
                "/api/v1/media/drafts/key/preview_grid.png?thumb=320&thumb=640",
                "/api/v1/media/drafts/key/preview_grid.png?thumb=320&x=1",
                "/api/v1/media/drafts/key/preview_grid.png?thumb=",
                "/api/v1/media/drafts/key/preview_grid.mp4?thumb=320",
                "/api/v1/media/drafts/key/post_draft.md?thumb=320",
                "/api/v1/publications/pub-1/media/-1",
                "/api/v1/publications/pub-1/media/abc",
                "/api/v1/publications/pub-1/media/0?thumb=320",
                "http://127.0.0.1:9000/proxy/api/v1/publications/pub-1/media/0",
            )
            invalid.forEach { raw ->
                val result = session.resolve(raw)
                assertTrue(result is MediaResult.Failure, "应为非法媒体地址：$raw")
                assertTrue((result as MediaResult.Failure).error is MediaError.InvalidUrl)
            }
            assertEquals(3, records.size)
            records.forEach {
                assertEquals("Bearer fake-token", it.authorization)
                assertFalse(it.url.contains("fake-token"))
            }
            assertTrue(records[0].url.endsWith("/preview_grid.png?thumb=320"))
            assertTrue(records[1].url.endsWith("/preview_grid.png?thumb=640"))
        } finally {
            session.close()
        }
    }

    @Test
    fun range206EtagAnd416Reset() = runBlocking {
        val payload = "01234567".encodeToByteArray()
        val records = mutableListOf<Recorded>()
        val client = mockClient(records) { request ->
            when (request.headers["Range"]) {
                "bytes=0-99" -> MockReply(
                    status = HttpStatusCode.fromValue(416),
                    body = ByteArray(0),
                    headers = headers("ETag" to "etag-v1"),
                )
                "bytes=0-3" -> MockReply(
                    status = HttpStatusCode.fromValue(206),
                    body = payload.copyOfRange(0, 4),
                    headers = headers(
                        "ETag" to "etag-v1",
                        "Content-Range" to "bytes 0-3/8",
                        "Accept-Ranges" to "bytes",
                    ),
                )
                else -> MockReply(
                    status = HttpStatusCode.OK,
                    body = payload,
                    headers = headers("ETag" to "etag-v2", "Accept-Ranges" to "bytes"),
                )
            }
        }
        val base = ApiBaseUrl.parse("http://127.0.0.1:8000", false)
        val session = MediaSession(base, "fake-token", client)
        val url = "/api/v1/media/drafts/key/preview_grid.mp4"
        try {
            val ranged = session.fetchRange(url, MediaRange(0, 3), etag = "etag-v1")
            assertTrue(ranged is MediaResult.Success<*>)
            val rangedPayload = (ranged as MediaResult.Success<MediaPayload>).value
            assertEquals(206, rangedPayload.status)
            assertEquals("etag-v1", rangedPayload.etag)
            assertEquals("bytes 0-3/8", rangedPayload.contentRange)
            assertFalse(rangedPayload.rangeReset)
            assertContentEquals(payload.copyOfRange(0, 4), rangedPayload.bytes)

            val reset = session.fetchRangeWithReset(url, MediaRange(0, 99), etag = "etag-v1")
            assertTrue(reset is MediaResult.Success<*>)
            val resetPayload = (reset as MediaResult.Success<MediaPayload>).value
            assertEquals(200, resetPayload.status)
            assertEquals("etag-v2", resetPayload.etag)
            assertTrue(resetPayload.rangeReset)
            assertContentEquals(payload, resetPayload.bytes)

            assertEquals(3, records.size)
            assertEquals("bytes=0-3", records[0].range)
            assertEquals("etag-v1", records[0].ifRange)
            assertEquals("bytes=0-99", records[1].range)
            assertEquals("etag-v1", records[1].ifRange)
            assertNull(records[2].range)
            assertNull(records[2].ifRange)
            records.forEach { assertEquals("Bearer fake-token", it.authorization) }
        } finally {
            session.close()
        }
    }

    @Test
    fun errors401RedirectTooLargeAndNetwork() = runBlocking {
        val records = mutableListOf<Recorded>()
        val client = mockClient(records) { request ->
            val url = request.url.toString()
            when {
                url.contains("/unauth/") -> MockReply(
                    status = HttpStatusCode.Unauthorized,
                    body = """{"detail":"令牌 fake-token 无效"}""".encodeToByteArray(),
                    headers = headers("Content-Type" to "application/json"),
                )
                url.contains("/redirect/") -> MockReply(
                    status = HttpStatusCode.Found,
                    body = ByteArray(0),
                    headers = headers("Location" to "https://evil.example/steal"),
                )
                url.contains("/large/") -> MockReply(
                    status = HttpStatusCode.OK,
                    body = "1234".encodeToByteArray(),
                    headers = headers("Content-Length" to "999999"),
                )
                url.contains("/http-error/") -> MockReply(
                    status = HttpStatusCode.InternalServerError,
                    body = """{"detail":"boom fake-token"}""".encodeToByteArray(),
                    headers = headers("Content-Type" to "application/json"),
                )
                url.contains("/network/") -> throw RuntimeException("boom")
                else -> MockReply(
                    status = HttpStatusCode.OK,
                    body = "ok".encodeToByteArray(),
                    headers = headers("Content-Type" to "application/octet-stream"),
                )
            }
        }
        val base = ApiBaseUrl.parse("http://127.0.0.1:8000", false)
        val session = MediaSession(base, "fake-token", client)
        try {
            val unauthorized = session.fetchRange("/api/v1/media/drafts/unauth/preview_grid.png")
            assertTrue(unauthorized is MediaResult.Failure)
            val unauthorizedError = (unauthorized as MediaResult.Failure).error
            assertTrue(unauthorizedError is MediaError.Unauthorized)
            assertTrue(unauthorizedError.userMessage().contains("401"))
            assertTrue(unauthorizedError.userMessage().contains("未授权"))
            assertFalse(unauthorizedError.message.contains("fake-token"))
            assertFalse(unauthorizedError.userMessage().contains("fake-token"))

            val redirect = session.fetchRange("/api/v1/media/drafts/redirect/preview_grid.png")
            assertTrue(redirect is MediaResult.Failure)
            assertTrue((redirect as MediaResult.Failure).error is MediaError.Redirect)
            assertTrue(records.none { it.url.contains("evil.example") })

            val tooLarge = session.fetchRange(
                "/api/v1/media/drafts/large/preview_grid.png",
                maxBytes = 2,
            )
            assertTrue(tooLarge is MediaResult.Failure)
            assertTrue((tooLarge as MediaResult.Failure).error is MediaError.TooLarge)

            val httpError = session.fetchRange("/api/v1/media/drafts/http-error/preview_grid.png")
            assertTrue(httpError is MediaResult.Failure)
            val httpFailure = (httpError as MediaResult.Failure).error
            assertTrue(httpFailure is MediaError.Http && httpFailure.status == 500)
            assertTrue(httpFailure.message.contains("boom"))
            assertFalse(httpFailure.message.contains("fake-token"))

            val network = session.fetchRange("/api/v1/media/drafts/network/preview_grid.png")
            assertTrue(network is MediaResult.Failure)
            assertTrue((network as MediaResult.Failure).error is MediaError.Network)

            val invalidRange = session.fetchRange(
                "/api/v1/media/drafts/network/preview_grid.png",
                MediaRange(5, 2),
            )
            assertTrue(invalidRange is MediaResult.Failure)
            assertTrue((invalidRange as MediaResult.Failure).error is MediaError.InvalidUrl)

            assertEquals(5, records.size)
            records.forEach {
                assertEquals("Bearer fake-token", it.authorization)
                assertFalse(it.url.contains("fake-token"))
            }
        } finally {
            session.close()
        }
    }
}
