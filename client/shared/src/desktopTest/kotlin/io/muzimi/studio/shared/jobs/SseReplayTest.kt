package io.muzimi.studio.shared.jobs

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.MuzimiApiClient
import io.muzimi.studio.shared.net.configureApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SseReplayTest {

    private data class RecordedRequest(
        val method: String,
        val url: String,
        val path: String,
        val authorization: String?,
        val accept: String?,
        val lastEventId: String?,
    )

    private fun fullPath(url: String): String =
        url.substringAfter("://").substringAfter('/', "").substringBefore('?')

    private fun record(request: HttpRequestData): RecordedRequest {
        val url = request.url.toString()
        return RecordedRequest(
            method = request.method.value,
            url = url,
            path = fullPath(url),
            authorization = request.headers[HttpHeaders.Authorization],
            accept = request.headers[HttpHeaders.Accept],
            lastEventId = request.headers["Last-Event-ID"],
        )
    }

    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json")

    private fun sseHeaders() = headersOf(HttpHeaders.ContentType, "text/event-stream; charset=utf-8")

    @Test
    fun decoderHandlesMultiLineUtf8CommentsIdsAndEventNames() {
        val decoder = SseDecoder()
        val outputs = mutableListOf<SseLineResult>()
        outputs += decoder.feedLine("﻿: keepalive\r")
        outputs += decoder.feedLine("")
        outputs += decoder.feedLine("id: 7")
        outputs += decoder.feedLine("event: log")
        outputs += decoder.feedLine("data: 你好")
        outputs += decoder.feedLine("data: 第二行")
        outputs += decoder.feedLine("")
        outputs += decoder.feedLine("data: 无事件名")
        outputs += decoder.feedLine("")

        assertEquals(9, outputs.size)
        assertEquals(SseLineResult.Heartbeat, outputs[0])
        assertEquals(SseLineResult.None, outputs[1])
        val first = assertIs<SseLineResult.Dispatch>(outputs[6]).frame
        assertEquals("7", first.id)
        assertEquals("log", first.event)
        assertEquals("你好\n第二行", first.data)
        val second = assertIs<SseLineResult.Dispatch>(outputs[8]).frame
        assertEquals("7", second.id)
        assertFalse(second.hasExplicitId)
        assertEquals("message", second.event)
        assertEquals("无事件名", second.data)
    }

    @Test
    fun actualClientStreamsWithAuthLastEventIdHeartbeatUtf8AndStopsOnRequest() = runBlocking<Unit> {
        val records = mutableListOf<RecordedRequest>()
        val body = buildString {
            append("﻿: keepalive\n\n")
            append("id: 7\nevent: log\ndata: 你好\n\n")
            append("id: 8\nevent: progress\ndata: {\"current\":1,\n")
            append("data: \"total\":0}\n\n")
            append("id: 9\nevent: status\ndata: {\"status\":\"succeeded\"}\n\n")
            append("id: 10\nevent: log\ndata: {\"message\":\"after\"}\n\n")
        }
        val engine = MockEngine { request ->
            records += record(request)
            respond(
                content = body.toByteArray(Charsets.UTF_8),
                status = HttpStatusCode.OK,
                headers = sseHeaders(),
            )
        }
        val api = MuzimiApiClient(
            baseUrl = testBaseUrl(),
            token = "fake-token",
            httpClient = HttpClient(engine) { configureApiClient() },
        )
        try {
            var opened = 0
            var heartbeats = 0
            val frames = mutableListOf<SseFrame>()
            val result = api.streamJobEvents(
                jobId = "job-1",
                lastEventId = 5L,
                onOpen = { opened += 1 },
                onHeartbeat = { heartbeats += 1 },
                onEvent = { frame ->
                    frames += frame
                    frame.event != "status"
                },
                heartbeatTimeoutMillis = 1_000L,
            )
            assertIs<ApiResult.Success<Unit>>(result)
            assertEquals(1, opened)
            assertEquals(1, heartbeats)
            assertEquals(listOf("7", "8", "9"), frames.map { it.id })
            assertEquals("log", frames[0].event)
            assertEquals("你好", frames[0].data)
            assertEquals("progress", frames[1].event)
            assertEquals("{\"current\":1,\n\"total\":0}", frames[1].data)
            assertEquals("{\"status\":\"succeeded\"}", frames[2].data)
            val request = records.single()
            assertEquals("api/v1/jobs/job-1/events", request.path)
            assertEquals("Bearer fake-token", request.authorization)
            assertEquals("text/event-stream", request.accept)
            assertEquals("5", request.lastEventId)
            assertFalse(request.url.contains("fake-token"))
        } finally {
            api.close()
        }
    }

    @Test
    fun actualClient401ReturnsUnauthorizedWithoutRetry() = runBlocking<Unit> {
        val records = mutableListOf<RecordedRequest>()
        val engine = MockEngine { request ->
            records += record(request)
            respond(
                content = """{"detail":"令牌缺失或无效"}""",
                status = HttpStatusCode.Unauthorized,
                headers = jsonHeaders(),
            )
        }
        val api = MuzimiApiClient(
            baseUrl = testBaseUrl(),
            token = "fake-token",
            httpClient = HttpClient(engine) { configureApiClient() },
        )
        try {
            val result = api.streamJobEvents(
                jobId = "job-1",
                lastEventId = null,
                onOpen = {},
                onHeartbeat = {},
                onEvent = { true },
                heartbeatTimeoutMillis = 1_000L,
            )
            val failure = assertIs<ApiResult.Failure>(result)
            val error = assertIs<ApiError.Unauthorized>(failure.error)
            assertEquals(401, error.status)
            assertEquals(1, records.size)
            assertNull(records.single().lastEventId)
        } finally {
            api.close()
        }
    }

    @Test
    fun monitorReplayWithActualApiDeduplicatesAndPersistsProcessedCursor() = runBlocking<Unit> {
        val records = mutableListOf<RecordedRequest>()
        var sseCalls = 0
        var getCalls = 0
        val firstBody = buildString {
            append("id: 5\nevent: status\ndata: {\"status\":\"running\"}\n\n")
            append("id: 6\nevent: log\ndata: {\"message\":\"one\"}\n\n")
        }
        val replayBody = buildString {
            append("id: 6\nevent: log\ndata: {\"message\":\"one\"}\n\n")
            append("id: 7\nevent: log\ndata: {\"message\":\"two\"}\n\n")
            append("id: 8\nevent: status\ndata: {\"status\":\"succeeded\"}\n\n")
        }
        val runningJob = """{"job_id":"job-1","stage":"draft","action":"build","requires_gpu":false,"status":"running","params":{},"progress_current":0,"progress_total":0,"progress_message":"","result":{},"error_msg":"","created_at":"","started_at":"","finished_at":"","updated_at":""}"""
        val engine = MockEngine { request ->
            val rec = record(request)
            records += rec
            when {
                rec.method == HttpMethod.Get.value && rec.path == "api/v1/jobs" ->
                    respond(
                        content = """{"items":[],"total":0}""",
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders(),
                    )
                rec.method == HttpMethod.Get.value && rec.path == "api/v1/status" ->
                    respond(
                        content = """{"status":"ok","auth_mode":"bearer","gpu_busy":false,"bot_configured":false,"llm_configured":false,"active_jobs":0,"queued_jobs":0}""",
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders(),
                    )
                rec.method == HttpMethod.Get.value && rec.path == "api/v1/jobs/job-1" -> {
                    getCalls += 1
                    respond(
                        content = runningJob,
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders(),
                    )
                }
                rec.method == HttpMethod.Get.value && rec.path == "api/v1/jobs/job-1/events" -> {
                    sseCalls += 1
                    val body = if (sseCalls == 1) firstBody else replayBody
                    respond(
                        content = body.toByteArray(Charsets.UTF_8),
                        status = HttpStatusCode.OK,
                        headers = sseHeaders(),
                    )
                }
                else -> respond(
                    content = """{"detail":"not found"}""",
                    status = HttpStatusCode.NotFound,
                    headers = jsonHeaders(),
                )
            }
        }
        val api = MuzimiApiClient(
            baseUrl = testBaseUrl(),
            token = "fake-token",
            httpClient = HttpClient(engine) { configureApiClient() },
        )
        val base = testBaseUrl()
        val jobClient = ApiJobClient(profileId = "p1", serverKey = base.canonical, api = api)
        val store = MemoryJobEventIdStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val monitor = JobMonitor(
            cursorStore = store,
            retryPolicy = JobRetryPolicy(initialBackoffMillis = 1L, maxBackoffMillis = 4L),
            listRefreshIntervalMillis = 60_000L,
            heartbeatTimeoutMillis = 1_000L,
            scope = scope,
        )
        try {
            monitor.updateConnection(jobClient)
            monitor.setJobsScreenVisible(true)
            monitor.awaitState { it.serverKey != null && it.gpu.busy == false && !it.listLoading && !it.gpu.loading }
            monitor.openDetail("job-1")
            val done = monitor.awaitState {
                it.detail?.stream == JobStreamPhase.Closed && it.detail.snapshot?.status == "succeeded"
            }
            val detail = assertNotNull(done.detail)
            val sseRequests = records.filter { it.path == "api/v1/jobs/job-1/events" }
            assertEquals(2, sseRequests.size)
            assertNull(sseRequests[0].lastEventId)
            assertEquals("6", sseRequests[1].lastEventId)
            assertTrue(sseRequests.all { it.authorization == "Bearer fake-token" })
            assertTrue(sseRequests.all { it.accept == "text/event-stream" })
            assertEquals(
                listOf("状态：running", "one", "two", "状态：succeeded"),
                detail.logs.map { it.text },
            )
            assertEquals(listOf(5L, 6L, 7L, 8L), store.saved.map { it.second })
            assertEquals(2, getCalls)
            assertTrue(records.any { it.path == "api/v1/jobs" })
            assertTrue(records.any { it.path == "api/v1/status" })
            records.forEach { assertFalse(it.url.contains("fake-token")) }
        } finally {
            monitor.close()
            scope.cancel()
            api.close()
        }
    }
}
