package io.muzimi.studio.android

import android.content.Context
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.muzimi.studio.shared.media.AndroidMediaPlayback
import io.muzimi.studio.shared.media.MediaError
import io.muzimi.studio.shared.media.MediaPayload
import io.muzimi.studio.shared.media.MediaRange
import io.muzimi.studio.shared.media.MediaResult
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.media.userMessage
import io.muzimi.studio.shared.net.ApiBaseUrl
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaPlaybackTest {
    private data class SeenRequest(
        val path: String,
        val authorization: String?,
        val range: String?,
    )

    private lateinit var server: MockWebServer
    private lateinit var fixtures: Map<String, ByteArray>
    private val seen = CopyOnWriteArrayList<SeenRequest>()

    private val mp4Path = "/api/v1/media/drafts/test/preview_grid.mp4"
    private val pngPath = "/api/v1/media/drafts/test/preview_grid.png"
    private val webmPath = "/api/v1/media/stickers/1?kind=webm"

    @Before
    fun setUp() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        fixtures = listOf("preview_grid.mp4", "sample.webm", "preview_grid.png").associateWith { name ->
            try {
                assets.open(name).use { it.readBytes() }
            } catch (e: Exception) {
                throw IllegalStateException(
                    "缺少测试夹具资产 $name：androidTest 构建需引用 library/_inbox/muzimi-fixtures",
                    e,
                )
            }
        }
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val bytes: ByteArray
                val contentType: String
                when (path) {
                    mp4Path -> {
                        bytes = fixtures.getValue("preview_grid.mp4")
                        contentType = "video/mp4"
                    }
                    webmPath -> {
                        bytes = fixtures.getValue("sample.webm")
                        contentType = "video/webm"
                    }
                    pngPath -> {
                        bytes = fixtures.getValue("preview_grid.png")
                        contentType = "image/png"
                    }
                    else -> return MockResponse().setResponseCode(404)
                }
                val authorization = request.getHeader("Authorization")
                val range = request.getHeader("Range")
                seen += SeenRequest(path, authorization, range)
                if (authorization != "Bearer test-token") {
                    return MockResponse()
                        .setResponseCode(401)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"detail":"令牌缺失或无效"}""")
                }
                val parsed = parseRange(range, bytes.size)
                if (range != null && parsed == null) {
                    return MockResponse()
                        .setResponseCode(416)
                        .setHeader("Content-Range", "bytes */${bytes.size}")
                        .setHeader("ETag", "\"fixture-v1\"")
                }
                if (parsed != null) {
                    val slice = bytes.copyOfRange(parsed.first, parsed.last + 1)
                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Type", contentType)
                        .setHeader("Accept-Ranges", "bytes")
                        .setHeader("Content-Range", "bytes ${parsed.first}-${parsed.last}/${bytes.size}")
                        .setHeader("ETag", "\"fixture-v1\"")
                        .setBody(Buffer().write(slice))
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", contentType)
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("ETag", "\"fixture-v1\"")
                    .setBody(Buffer().write(bytes))
            }
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun mediaSessionRangeAuthAndErrorsOnLoopback() = runBlocking {
        val png = fixtures.getValue("preview_grid.png")
        val base = ApiBaseUrl.parse("http://127.0.0.1:${server.port}", false)
        val session = MediaSession(base, "test-token")
        val badSession = MediaSession(base, "bad-token")
        try {
            val ranged = session.fetchRange(pngPath, MediaRange(0, 3), "etag-a")
            assertTrue(ranged is MediaResult.Success<*>)
            val rangedPayload = (ranged as MediaResult.Success<MediaPayload>).value
            assertEquals(206, rangedPayload.status)
            assertEquals("\"fixture-v1\"", rangedPayload.etag)
            assertArrayEquals(png.copyOfRange(0, 4), rangedPayload.bytes)

            val startBeyond = png.size.toLong() + 1
            val reset = session.fetchRangeWithReset(
                pngPath,
                MediaRange(startBeyond, startBeyond + 10),
                "etag-a",
            )
            assertTrue(reset is MediaResult.Success<*>)
            val resetPayload = (reset as MediaResult.Success<MediaPayload>).value
            assertEquals(200, resetPayload.status)
            assertTrue(resetPayload.rangeReset)
            assertArrayEquals(png, resetPayload.bytes)

            val unauthorized = badSession.fetchRange(pngPath)
            assertTrue(unauthorized is MediaResult.Failure)
            val error = (unauthorized as MediaResult.Failure).error
            assertTrue(error is MediaError.Unauthorized)
            assertTrue(error.userMessage().contains("401"))

            val invalid = session.fetchRange("http://example.invalid/api/v1/media/drafts/test/preview_grid.png")
            assertTrue(invalid is MediaResult.Failure)

            assertTrue(seen.isNotEmpty())
            assertTrue(seen.all { it.path == pngPath })
            assertTrue(seen.any { it.range != null })
            assertTrue(seen.any { it.range == null && it.authorization == "Bearer test-token" })
        } finally {
            session.close()
            badSession.close()
        }
    }

    @Test
    fun exoPlayerPlaysMp4AndWebmAndLoadsPngFixture() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val base = ApiBaseUrl.parse("http://127.0.0.1:${server.port}", false)
        val session = MediaSession(base, "test-token")
        try {
            runBlocking {
                val png = session.loadBytes(pngPath)
                assertTrue(png is MediaResult.Success<*>)
                assertArrayEquals(
                    fixtures.getValue("preview_grid.png"),
                    (png as MediaResult.Success<ByteArray>).value,
                )
            }
            playAndAssertReady(context, session, mp4Path)
            playAndAssertReady(context, session, webmPath)
            assertTrue(seen.isNotEmpty())
            assertTrue(seen.all { it.authorization == "Bearer test-token" })
            assertTrue(seen.all { it.path == mp4Path || it.path == webmPath || it.path == pngPath })
            assertTrue(seen.any { it.path == mp4Path })
            assertTrue(seen.any { it.path == webmPath })
        } finally {
            session.close()
        }
    }

    private fun playAndAssertReady(context: Context, session: MediaSession, url: String) {
        val ready = CountDownLatch(1)
        val failure = AtomicReference<String?>()
        val handle = onMain { AndroidMediaPlayback.createPlayer(context, session, url) }
        try {
            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) ready.countDown()
                }

                override fun onPlayerError(error: PlaybackException) {
                    failure.set(error.errorCodeName)
                    ready.countDown()
                }
            }
            onMain {
                handle.player.addListener(listener)
                if (handle.player.playbackState == Player.STATE_READY) ready.countDown()
            }
            val completed = ready.await(15, TimeUnit.SECONDS)
            assertTrue("播放器未在超时内就绪：$url，错误=${failure.get()}", completed)
            assertNull("播放器错误：${failure.get()} ($url)", failure.get())
            val snapshot = onMain {
                Triple(handle.player.repeatMode, handle.player.volume, handle.player.duration)
            }
            assertEquals(Player.REPEAT_MODE_ONE, snapshot.first)
            assertTrue("播放器未静音：${snapshot.second}", kotlin.math.abs(snapshot.second) < 0.001f)
            assertTrue("媒体时长未知：$url", snapshot.third > 0)
        } finally {
            onMain { handle.release() }
        }
    }

    private fun <T> onMain(block: () -> T): T {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val result = AtomicReference<T>()
        val failure = AtomicReference<Throwable?>()
        instrumentation.runOnMainSync {
            try {
                result.set(block())
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        failure.get()?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result.get() as T
    }

    private fun parseRange(header: String?, total: Int): IntRange? {
        if (header == null) return null
        if (total <= 0 || !header.startsWith("bytes=")) return null
        val spec = header.removePrefix("bytes=").substringBefore(',')
        val startText = spec.substringBefore('-')
        val endText = spec.substringAfter('-', "")
        val start = startText.toIntOrNull() ?: return null
        val end = if (endText.isEmpty()) total - 1 else endText.toIntOrNull() ?: return null
        if (start !in 0 until total || end < start || start > total - 1) return null
        return start..end.coerceAtMost(total - 1)
    }
}
