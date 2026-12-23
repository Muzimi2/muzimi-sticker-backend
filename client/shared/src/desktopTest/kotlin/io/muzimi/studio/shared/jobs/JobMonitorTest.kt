package io.muzimi.studio.shared.jobs

import io.muzimi.studio.shared.api.generated.JobCancelResponse
import io.muzimi.studio.shared.api.generated.JobListResponse
import io.muzimi.studio.shared.api.generated.StatusResponse
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JobMonitorTest {

    private fun testScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun testMonitor(
        client: FakeJobClient,
        store: MemoryJobEventIdStore = MemoryJobEventIdStore(),
        scope: CoroutineScope,
        intervalMillis: Long = 60_000L,
    ): JobMonitor = JobMonitor(
        cursorStore = store,
        retryPolicy = JobRetryPolicy(initialBackoffMillis = 1L, maxBackoffMillis = 4L),
        listRefreshIntervalMillis = intervalMillis,
        heartbeatTimeoutMillis = 200L,
        scope = scope,
    )

    @Test
    fun listFiltersAndGpuStatusUseContractQueries() = runBlocking<Unit> {
        val scope = testScope()
        val client = FakeJobClient()
        client.listHandler = {
            ApiResult.Success(
                JobListResponse(
                    items = listOf(
                        testJob(
                            jobId = "job-list-1",
                            status = "running",
                            requiresGpu = true,
                            progressCurrent = 3,
                            progressTotal = 0,
                            progressMessage = "处理中",
                        ),
                    ),
                    total = 1,
                ),
            )
        }
        client.statusHandler = {
            ApiResult.Success(
                StatusResponse(
                    authMode = "bearer",
                    gpuBusy = true,
                    activeJobs = 1,
                    queuedJobs = 2,
                ),
            )
        }
        val monitor = testMonitor(client, scope = scope)
        try {
            monitor.updateConnection(client)
            monitor.setJobsScreenVisible(true)
            val loaded = monitor.awaitState { it.jobs.size == 1 && it.gpu.busy == true && !it.listLoading }
            val initialQuery = client.listQueries.first()
            assertNull(initialQuery.stage)
            assertNull(initialQuery.status)
            assertEquals(50, initialQuery.limit)
            val job = loaded.jobs.single()
            assertTrue(job.requiresGpu)
            assertNull(jobProgressFraction(job))
            assertEquals("已处理 3（总数未知）", jobProgressLabel(job))
            assertEquals(1, loaded.gpu.activeJobs)
            assertEquals(2, loaded.gpu.queuedJobs)

            monitor.setFilters(JobStageFilter.CONVERT, JobStatusFilter.RUNNING)
            val filtered = client.listQueries.last()
            assertEquals("convert", filtered.stage)
            assertEquals("running", filtered.status)
            assertEquals(50, filtered.limit)
            assertEquals(JobStageFilter.CONVERT, monitor.state.value.stageFilter)
            assertEquals(JobStatusFilter.RUNNING, monitor.state.value.statusFilter)
        } finally {
            monitor.close()
            scope.cancel()
        }
    }

    @Test
    fun detailDeduplicatesReplayPersistsAfterProcessingAndClosesOnTerminal() = runBlocking<Unit> {
        val scope = testScope()
        val client = FakeJobClient()
        val observedLogCounts = mutableListOf<Int>()
        val observedLogs = mutableListOf<List<String>>()
        var monitorRef: JobMonitor? = null
        val store = MemoryJobEventIdStore().also { store ->
            store.onSave = { _, _, _ ->
                val logs = monitorRef?.state?.value?.detail?.logs.orEmpty().map { it.text }
                observedLogs += logs
                observedLogCounts += logs.size
            }
        }
        val decisions = mutableListOf<Boolean>()
        val streamFinished = CompletableDeferred<Unit>()
        client.getJobHandler = { id -> ApiResult.Success(testJob(jobId = id, status = "running")) }
        client.streamHandler = { call ->
            call.onOpen()
            decisions += call.onEvent(SseFrame("1", "progress", """{"current":1,"total":0,"message":"第一步"}"""))
            decisions += call.onEvent(SseFrame("1", "log", """{"message":"重复"}"""))
            decisions += call.onEvent(SseFrame("2", "log", """{"message":"日志二"}"""))
            decisions += call.onEvent(SseFrame("3", "status", """{"status":"succeeded"}"""))
            streamFinished.complete(Unit)
            ApiResult.Success(Unit)
        }
        val monitor = testMonitor(client, store, scope)
        monitorRef = monitor
        try {
            monitor.updateConnection(client)
            monitor.setJobsScreenVisible(true)
            monitor.openDetail("job-1")
            withTimeout(4_000L) { streamFinished.await() }
            val done = monitor.awaitState {
                it.detail?.stream == JobStreamPhase.Closed && it.detail.snapshot?.status == "succeeded"
            }
            val detail = assertNotNull(done.detail)
            assertEquals(listOf(true, true, true, false), decisions)
            assertEquals(1, client.streamCalls.size)
            assertEquals(
                listOf("1（总数未知） · 第一步", "日志二", "状态：succeeded"),
                detail.logs.map { it.text },
            )
            assertFalse(detail.logs.any { it.text == "重复" })
            assertEquals(3L, detail.lastEventId)
            assertEquals(listOf(1L, 2L, 3L), store.saved.map { it.second })
            assertEquals(listOf(1, 2, 3), observedLogCounts)
            assertEquals(listOf("1（总数未知） · 第一步"), observedLogs.first())
            assertEquals(3L, store.cursors["${client.serverKey}|job-1"])
            assertEquals("succeeded", detail.snapshot?.status)
        } finally {
            monitor.close()
            scope.cancel()
        }
    }

    @Test
    fun disconnectReconcilesWithGetJobAndStopsOnServerRestartFailure() = runBlocking<Unit> {
        val scope = testScope()
        val client = FakeJobClient()
        var getCount = 0
        client.getJobHandler = { id ->
            getCount += 1
            if (getCount == 1) {
                ApiResult.Success(testJob(jobId = id, status = "running"))
            } else {
                ApiResult.Success(
                    testJob(
                        jobId = id,
                        status = "failed",
                        errorMsg = "interrupted by server restart",
                    ),
                )
            }
        }
        client.streamHandler = { call ->
            call.onOpen()
            ApiResult.Failure(ApiError.Network("连接断开"))
        }
        val monitor = testMonitor(client, scope = scope)
        try {
            monitor.updateConnection(client)
            monitor.setJobsScreenVisible(true)
            monitor.openDetail("job-1")
            val done = monitor.awaitState {
                it.detail?.stream == JobStreamPhase.Closed && it.detail.snapshot?.status == "failed"
            }
            val snapshot = assertNotNull(done.detail?.snapshot)
            assertEquals("interrupted by server restart", snapshot.errorMsg)
            assertTrue(isRestartInterrupted(snapshot))
            assertEquals(1, client.streamCalls.size)
            assertEquals(2, getCount)
            assertNull(done.detail?.error)
        } finally {
            monitor.close()
            scope.cancel()
        }
    }

    @Test
    fun reconnectUsesLastEventIdAndSkipsDuplicateReplay() = runBlocking<Unit> {
        val scope = testScope()
        val client = FakeJobClient()
        val store = MemoryJobEventIdStore()
        var streamIndex = 0
        client.getJobHandler = { id -> ApiResult.Success(testJob(jobId = id, status = "running")) }
        client.streamHandler = { call ->
            val index = streamIndex
            streamIndex += 1
            call.onOpen()
            if (index == 0) {
                call.onEvent(SseFrame("1", "log", """{"message":"first"}"""))
                ApiResult.Success(Unit)
            } else {
                call.onEvent(SseFrame("1", "log", """{"message":"first"}"""))
                call.onEvent(SseFrame("2", "log", """{"message":"second"}"""))
                call.onEvent(SseFrame("3", "status", """{"status":"succeeded"}"""))
                ApiResult.Success(Unit)
            }
        }
        val monitor = testMonitor(client, store, scope)
        try {
            monitor.updateConnection(client)
            monitor.setJobsScreenVisible(true)
            monitor.openDetail("job-1")
            val done = monitor.awaitState {
                it.detail?.stream == JobStreamPhase.Closed && it.detail.snapshot?.status == "succeeded"
            }
            assertEquals(2, client.streamCalls.size)
            assertNull(client.streamCalls[0].lastEventId)
            assertEquals(1L, client.streamCalls[1].lastEventId)
            val texts = done.detail?.logs.orEmpty().map { it.text }
            assertEquals(listOf("first", "second", "状态：succeeded"), texts)
            assertEquals(listOf(1L, 2L, 3L), store.saved.map { it.second })
            assertEquals(2, client.getJobCalls.size)
        } finally {
            monitor.close()
            scope.cancel()
        }
    }

    @Test
    fun missingEventFieldsFallBackToRestSnapshotWithoutInventingValues() = runBlocking<Unit> {
        val scope = testScope()
        val client = FakeJobClient()
        var getCount = 0
        client.getJobHandler = { id ->
            getCount += 1
            if (getCount == 1) {
                ApiResult.Success(testJob(jobId = id, status = "running"))
            } else {
                ApiResult.Success(
                    testJob(
                        jobId = id,
                        status = "running",
                        progressCurrent = 2,
                        progressTotal = 5,
                        progressMessage = "来自 REST 快照",
                    ),
                )
            }
        }
        client.streamHandler = { call ->
            call.onOpen()
            call.onEvent(SseFrame("1", "progress", """{"current":9}"""))
            call.onEvent(SseFrame("2", "status", """{"status":"succeeded"}"""))
            ApiResult.Success(Unit)
        }
        val store = MemoryJobEventIdStore()
        val monitor = testMonitor(client, store, scope)
        try {
            monitor.updateConnection(client)
            monitor.setJobsScreenVisible(true)
            monitor.openDetail("job-1")
            val done = monitor.awaitState {
                it.detail?.stream == JobStreamPhase.Closed && it.detail.snapshot?.status == "succeeded"
            }
            val snapshot = assertNotNull(done.detail?.snapshot)
            assertEquals(2, getCount)
            assertEquals(2, snapshot.progressCurrent)
            assertEquals(5, snapshot.progressTotal)
            assertEquals("来自 REST 快照", snapshot.progressMessage)
            assertEquals(listOf("状态：succeeded"), done.detail?.logs.orEmpty().map { it.text })
            assertEquals(listOf(1L, 2L), store.saved.map { it.second })
        } finally {
            monitor.close()
            scope.cancel()
        }
    }

    @Test
    fun cancelIsSingleFlightAndCooperative() = runBlocking<Unit> {
        val scope = testScope()
        val client = FakeJobClient()
        val cancelEntered = CompletableDeferred<Unit>()
        val releaseCancel = CompletableDeferred<Unit>()
        val frames = Channel<SseFrame>(Channel.UNLIMITED)
        client.getJobHandler = { id -> ApiResult.Success(testJob(jobId = id, status = "running")) }
        client.cancelHandler = { id ->
            cancelEntered.complete(Unit)
            releaseCancel.await()
            ApiResult.Success(
                JobCancelResponse(
                    jobId = id,
                    status = "running",
                    cancelled = true,
                    message = "cancel requested",
                ),
            )
        }
        client.streamHandler = { call ->
            call.onOpen()
            for (frame in frames) {
                if (!call.onEvent(frame)) break
            }
            ApiResult.Success(Unit)
        }
        val monitor = testMonitor(client, scope = scope)
        try {
            monitor.updateConnection(client)
            monitor.setJobsScreenVisible(true)
            monitor.openDetail("job-1")
            monitor.awaitState { it.detail?.stream == JobStreamPhase.Live }

            val first = scope.launch(Dispatchers.Default) { monitor.cancelJob("job-1") }
            withTimeout(4_000L) { cancelEntered.await() }
            val second = scope.launch(Dispatchers.Default) { monitor.cancelJob("job-1") }
            delay(60L)
            assertEquals(1, client.cancelCalls.size)
            assertTrue(monitor.state.value.detail?.cancelBusy == true)
            releaseCancel.complete(Unit)
            joinAll(first, second)

            val afterRequest = monitor.awaitState {
                it.detail?.cancelBusy == false && it.detail.notice != null
            }
            val detail = assertNotNull(afterRequest.detail)
            assertTrue(detail.cancelRequested)
            assertEquals("running", detail.snapshot?.status)
            assertEquals("cancel requested", detail.notice)

            frames.send(SseFrame("5", "status", """{"status":"cancelled"}"""))
            val done = monitor.awaitState {
                it.detail?.stream == JobStreamPhase.Closed && it.detail.snapshot?.status == "cancelled"
            }
            assertEquals(1, client.cancelCalls.size)
            assertEquals("cancelled", done.detail?.snapshot?.status)
            frames.close()
        } finally {
            frames.close()
            monitor.close()
            scope.cancel()
        }
    }

    @Test
    fun serverSwitchReleasesOldStreamAndIsolatesCursors() = runBlocking<Unit> {
        val scope = testScope()
        val store = MemoryJobEventIdStore()
        val clientA = FakeJobClient(profileId = "a", serverKey = "http://127.0.0.1:8000")
        val clientB = FakeJobClient(profileId = "b", serverKey = "http://127.0.0.1:8001")
        store.cursors["${clientA.serverKey}|job-1"] = 5L
        store.cursors["${clientB.serverKey}|job-1"] = 9L
        val releaseA = CompletableDeferred<Unit>()
        val startedA = CompletableDeferred<Unit>()
        clientA.getJobHandler = { id ->
            ApiResult.Success(testJob(jobId = id, status = "running", progressMessage = "A"))
        }
        clientA.streamHandler = { call ->
            call.onOpen()
            startedA.complete(Unit)
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                releaseA.complete(Unit)
                throw e
            }
        }
        clientB.getJobHandler = { id ->
            ApiResult.Success(testJob(jobId = id, status = "running", progressMessage = "B"))
        }
        clientB.streamHandler = { call ->
            call.onOpen()
            awaitCancellation()
        }
        val monitor = testMonitor(clientA, store, scope)
        try {
            monitor.updateConnection(clientA)
            monitor.setJobsScreenVisible(true)
            monitor.openDetail("job-1")
            withTimeout(4_000L) { startedA.await() }
            val aDetail = monitor.awaitState { it.detail?.stream == JobStreamPhase.Live }
            assertEquals(5L, aDetail.detail?.lastEventId)
            assertEquals(5L, clientA.streamCalls.single().lastEventId)

            monitor.updateConnection(clientB)
            withTimeout(4_000L) { releaseA.await() }
            val switched = monitor.awaitState {
                it.serverKey == clientB.serverKey && it.detail == null && it.jobs.isEmpty()
            }
            assertNull(switched.activeDetailJobId)
            assertEquals(clientB.serverKey, switched.serverKey)

            monitor.openDetail("job-1")
            val bDetail = monitor.awaitState {
                it.detail?.jobId == "job-1" && it.detail.stream == JobStreamPhase.Live
            }
            assertEquals(1, clientB.streamCalls.size)
            assertEquals(9L, clientB.streamCalls.single().lastEventId)
            assertEquals("B", bDetail.detail?.snapshot?.progressMessage)
            assertTrue(bDetail.detail?.logs.isNullOrEmpty())
        } finally {
            monitor.close()
            scope.cancel()
        }
    }

    @Test
    fun backgroundReleasesStreamAndResumeRechecksWithPersistedCursor() = runBlocking<Unit> {
        val scope = testScope()
        val client = FakeJobClient()
        val savedSeven = CompletableDeferred<Unit>()
        val store = MemoryJobEventIdStore().also { store ->
            store.onSave = { _, _, eventId ->
                if (eventId == 7L) savedSeven.complete(Unit)
            }
        }
        val firstStarted = CompletableDeferred<Unit>()
        val firstReleased = CompletableDeferred<Unit>()
        var streamIndex = 0
        client.getJobHandler = { id -> ApiResult.Success(testJob(jobId = id, status = "running")) }
        client.streamHandler = { call ->
            val index = streamIndex
            streamIndex += 1
            if (index == 0) {
                call.onOpen()
                call.onEvent(SseFrame("6", "log", """{"message":"before"}"""))
                firstStarted.complete(Unit)
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    firstReleased.complete(Unit)
                    throw e
                }
            } else {
                call.onOpen()
                call.onEvent(SseFrame("7", "log", """{"message":"resumed"}"""))
                awaitCancellation()
            }
        }
        val monitor = testMonitor(client, store, scope)
        try {
            monitor.updateConnection(client)
            monitor.setJobsScreenVisible(true)
            monitor.openDetail("job-1")
            withTimeout(4_000L) { firstStarted.await() }
            monitor.awaitState { it.detail?.lastEventId == 6L && it.detail.stream == JobStreamPhase.Live }
            assertEquals(1, client.getJobCalls.size)
            assertEquals(listOf("before"), monitor.state.value.detail?.logs.orEmpty().map { it.text })

            monitor.setForeground(false)
            withTimeout(4_000L) { firstReleased.await() }
            val paused = monitor.awaitState { it.detail?.stream == JobStreamPhase.Paused }
            assertEquals(1, client.streamCalls.size)
            assertEquals(listOf("before"), paused.detail?.logs.orEmpty().map { it.text })

            monitor.setForeground(true)
            val resumed = monitor.awaitState {
                it.detail?.stream == JobStreamPhase.Live &&
                    it.detail.logs.any { line -> line.text == "resumed" }
            }
            assertEquals(2, client.streamCalls.size)
            assertEquals(6L, client.streamCalls[1].lastEventId)
            assertTrue(client.getJobCalls.size >= 2)
            assertEquals(listOf("before", "resumed"), resumed.detail?.logs.orEmpty().map { it.text })
            assertEquals(7L, resumed.detail?.lastEventId)
            withTimeout(4_000L) { savedSeven.await() }
            assertEquals(7L, store.cursors["${client.serverKey}|job-1"])
        } finally {
            monitor.close()
            scope.cancel()
        }
    }

    @Test
    fun unauthorizedStopsDetailReconnectAndDisablesFurtherRequests() = runBlocking<Unit> {
        val scope = testScope()
        val client = FakeJobClient()
        client.getJobHandler = { id -> ApiResult.Success(testJob(jobId = id, status = "running")) }
        client.streamHandler = { call ->
            call.onOpen()
            ApiResult.Failure(ApiError.Unauthorized(401, "令牌缺失或无效"))
        }
        val monitor = testMonitor(client, scope = scope, intervalMillis = 20L)
        try {
            monitor.updateConnection(client)
            monitor.setJobsScreenVisible(true)
            monitor.openDetail("job-1")
            val stopped = monitor.awaitState {
                it.unauthorized && it.detail?.stream == JobStreamPhase.Unauthorized
            }
            assertTrue(stopped.listError.orEmpty().contains("401"))
            delay(80L)
            assertEquals(1, client.streamCalls.size)
            val listCalls = client.listQueries.size
            val statusCalls = client.statusCalls.size
            monitor.refreshNow()
            assertEquals(listCalls, client.listQueries.size)
            assertEquals(statusCalls, client.statusCalls.size)
            assertEquals(JobStreamPhase.Unauthorized, monitor.state.value.detail?.stream)
        } finally {
            monitor.close()
            scope.cancel()
        }
    }

    @Test
    fun listUnauthorizedStopsOverviewPolling() = runBlocking<Unit> {
        val scope = testScope()
        val client = FakeJobClient()
        client.listHandler = { ApiResult.Failure(ApiError.Unauthorized(401, "令牌缺失或无效")) }
        val monitor = testMonitor(client, scope = scope, intervalMillis = 20L)
        try {
            monitor.updateConnection(client)
            monitor.setJobsScreenVisible(true)
            val state = monitor.awaitState { it.unauthorized }
            assertTrue(state.listError.orEmpty().contains("401"))
            delay(80L)
            assertEquals(1, client.listQueries.size)
            assertEquals(0, client.statusCalls.size)
            monitor.refreshNow()
            assertEquals(1, client.listQueries.size)
            assertEquals(0, client.statusCalls.size)
        } finally {
            monitor.close()
            scope.cancel()
        }
    }
}
