package io.muzimi.studio.shared.pack

import io.ktor.http.HttpStatusCode
import io.muzimi.studio.shared.api.generated.JobOut
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.review.MockHttpRequest
import io.muzimi.studio.shared.review.TestJson
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PackSyncGateTest {

    private fun List<MockHttpRequest>.syncPosts(): List<MockHttpRequest> =
        filter { it.method == "POST" && it.path == "/api/v1/packs/pack1/sync" }

    private fun List<MockHttpRequest>.dryRuns(): List<MockHttpRequest> =
        syncPosts().filter { it.boolField("execute") == false }

    private fun List<MockHttpRequest>.executions(): List<MockHttpRequest> =
        syncPosts().filter { it.boolField("execute") == true }

    private val detail = packDetailJson(
        packId = "pack1",
        title = "测试包",
        items = listOf(packItemJson("a", order = 0)),
    )

    @Test
    fun preflightIsDryRunExposesValidAndWarningsAndBlocksInvalid(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val client = buildMockPackClient(records = records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/packs/pack1" ->
                    HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/packs/pack1/sync" ->
                    HttpStatusCode.OK to packSyncResponseJson(
                        dryRun = true,
                        executed = false,
                        valid = true,
                        warnings = listOf("封面将使用首张贴纸", "short_name 自动补全"),
                    )
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val gate = PackSyncGate(client, "pack1")
        val ready = assertIs<PackSyncState.PreflightReady>(gate.preflight())
        assertTrue(ready.precheck.valid)
        assertEquals(listOf("封面将使用首张贴纸", "short_name 自动补全"), ready.precheck.warnings)
        assertEquals(1, records.dryRuns().size)
        assertEquals(0, records.executions().size)
        val dry = records.dryRuns().single()
        assertEquals(false, dry.boolField("execute"))
        assertEquals(false, dry.boolField("confirm"))
        assertEquals(true, dry.boolField("sync_updates"))
        assertEquals(false, dry.boolField("upload_thumbnail"))
        assertEquals(false, dry.boolField("require_reviewed"))
        assertEquals(false, dry.boolField("skip_ffprobe"))
        assertEquals("Bearer fake-token", dry.authorization)

        val invalidRecords = mutableListOf<MockHttpRequest>()
        val invalidClient = buildMockPackClient(records = invalidRecords) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/packs/pack1" ->
                    HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/packs/pack1/sync" ->
                    HttpStatusCode.OK to packSyncResponseJson(
                        dryRun = true,
                        executed = false,
                        valid = false,
                        warnings = listOf("缺少 1 个 Emoji"),
                    )
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val invalidGate = PackSyncGate(invalidClient, "pack1")
        val blocked = assertIs<PackSyncState.Blocked>(invalidGate.preflight())
        assertEquals(false, blocked.precheck.valid)
        assertEquals(listOf("缺少 1 个 Emoji"), blocked.precheck.warnings)
        val beforeConfirm = invalidRecords.size
        assertIs<PackSyncState.Blocked>(invalidGate.confirm(blocked.precheck.id))
        assertEquals(beforeConfirm, invalidRecords.size)
        assertEquals(0, invalidRecords.executions().size)
    }

    @Test
    fun optionsPackChangesAndServerSwitchInvalidateConfirmation(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        var currentDetail = detail
        val baseClient = buildMockPackClient(records = records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/packs/pack1" ->
                    HttpStatusCode.OK to currentDetail
                req.method == "POST" && req.path == "/api/v1/packs/pack1/sync" ->
                    HttpStatusCode.OK to packSyncResponseJson(dryRun = true, executed = false, valid = true)
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val switchable = SwitchablePackClient(baseClient, "p1")
        val gate = PackSyncGate(switchable, "pack1")
        val ready = assertIs<PackSyncState.PreflightReady>(gate.preflight())
        gate.changeOptions(PackSyncOptions(syncUpdates = false))
        val optionChanged = gate.confirm(ready.precheck.id)
        assertIs<PackSyncState.Invalidated>(optionChanged)
        assertEquals(0, records.executions().size)

        val second = assertIs<PackSyncState.PreflightReady>(
            gate.preflight(PackSyncOptions(syncUpdates = false)),
        )
        currentDetail = packDetailJson(
            packId = "pack1",
            title = "标题已变化",
            items = listOf(packItemJson("a", order = 0)),
        )
        val contentChanged = gate.confirm(second.precheck.id)
        val invalidated = assertIs<PackSyncState.Invalidated>(contentChanged)
        assertTrue(invalidated.reason.contains("变化"))
        assertEquals(0, records.executions().size)

        val third = assertIs<PackSyncState.PreflightReady>(
            gate.preflight(PackSyncOptions(syncUpdates = false)),
        )
        switchable.currentProfileId = "p-other"
        val switched = gate.confirm(third.precheck.id)
        assertIs<PackSyncState.Invalidated>(switched)
        assertEquals(0, records.executions().size)
    }

    @Test
    fun confirmEnqueuesJobAndOnlySucceedsAfterTerminalState(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val statuses = ArrayDeque(listOf("queued", "running", "succeeded"))
        val observedStates = mutableListOf<PackSyncState>()
        var gateRef: PackSyncGate? = null
        val client = buildMockPackClient(records = records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/packs/pack1" ->
                    HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/packs/pack1/sync" ->
                    if (req.boolField("execute") == true) {
                        HttpStatusCode.OK to packSyncResponseJson(
                            dryRun = false,
                            executed = true,
                            valid = true,
                            jobJson = jobJson(jobId = "job-sync-1", status = "queued"),
                        )
                    } else {
                        HttpStatusCode.OK to packSyncResponseJson(
                            dryRun = true,
                            executed = false,
                            valid = true,
                            warnings = listOf("warning"),
                        )
                    }
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val source = PackSyncJobSource { jobId ->
            gateRef?.state?.value?.let { observedStates += it }
            val status = statuses.removeFirst()
            val job = TestJson.decodeFromString(JobOut.serializer(), jobJson(jobId, status))
            ApiResult.Success(job)
        }
        val gate = PackSyncGate(
            client = client,
            packId = "pack1",
            jobSource = source,
            pollIntervalMillis = 0L,
            delayFn = {},
        )
        gateRef = gate
        val ready = assertIs<PackSyncState.PreflightReady>(gate.preflight())
        val final = gate.confirm(ready.precheck.id)
        val succeeded = assertIs<PackSyncState.Succeeded>(final)
        assertEquals("job-sync-1", succeeded.jobId)
        assertEquals(3, observedStates.size)
        assertTrue(observedStates[0] !is PackSyncState.Succeeded)
        assertIs<PackSyncState.Enqueued>(observedStates[0])
        assertIs<PackSyncState.Tracking>(observedStates[1])
        assertEquals(1, records.executions().size)
        val execute = records.executions().single()
        assertEquals(true, execute.boolField("execute"))
        assertEquals(true, execute.boolField("confirm"))
        assertEquals(true, execute.boolField("sync_updates"))
        assertTrue(gate.isLocked)

        val countAfter = records.size
        assertIs<PackSyncState.Succeeded>(gate.confirm(ready.precheck.id))
        assertIs<PackSyncState.Succeeded>(gate.preflight())
        assertEquals(countAfter, records.size)
    }

    @Test
    fun failedJobNeverShowsSuccessAndDoesNotRetry(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val client = buildMockPackClient(records = records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/packs/pack1" ->
                    HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/packs/pack1/sync" ->
                    if (req.boolField("execute") == true) {
                        HttpStatusCode.OK to packSyncResponseJson(
                            dryRun = false,
                            executed = true,
                            jobJson = jobJson(jobId = "job-fail", status = "queued"),
                        )
                    } else {
                        HttpStatusCode.OK to packSyncResponseJson(dryRun = true, executed = false, valid = true)
                    }
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val source = PackSyncJobSource {
            ApiResult.Success(
                TestJson.decodeFromString(
                    JobOut.serializer(),
                    jobJson(jobId = "job-fail", status = "failed", errorMsg = "Telegram rejected"),
                ),
            )
        }
        val gate = PackSyncGate(client, "pack1", source, pollIntervalMillis = 0L, delayFn = {})
        val ready = assertIs<PackSyncState.PreflightReady>(gate.preflight())
        val failed = assertIs<PackSyncState.Failed>(gate.confirm(ready.precheck.id))
        assertTrue(failed.message.contains("Telegram rejected"))
        assertEquals("job-fail", failed.jobId)
        val count = records.size
        assertIs<PackSyncState.Failed>(gate.confirm(ready.precheck.id))
        assertEquals(count, records.size)
        assertEquals(1, records.executions().size)
    }

    @Test
    fun unknownNetworkResultLocksWithoutAutomaticRetry(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val client = buildMockPackClient(records = records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/packs/pack1" ->
                    HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/packs/pack1/sync" ->
                    if (req.boolField("execute") == true) {
                        throw IOException("network drop")
                    } else {
                        HttpStatusCode.OK to packSyncResponseJson(dryRun = true, executed = false, valid = true)
                    }
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val gate = PackSyncGate(client, "pack1")
        val ready = assertIs<PackSyncState.PreflightReady>(gate.preflight())
        val unknown = assertIs<PackSyncState.UnknownResult>(gate.confirm(ready.precheck.id))
        assertTrue(unknown.message.contains("禁止自动重试"))
        assertTrue(gate.isLocked)
        val count = records.size
        assertIs<PackSyncState.UnknownResult>(gate.confirm(ready.precheck.id))
        assertIs<PackSyncState.UnknownResult>(gate.preflight())
        assertEquals(count, records.size)
        assertEquals(1, records.executions().size)
    }

    @Test
    fun duplicateConfirmIsSingleFlightAndSendsOnce(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val jobRequested = CompletableDeferred<Unit>()
        val releaseJob = CompletableDeferred<Unit>()
        val client = buildMockPackClient(records = records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/packs/pack1" ->
                    HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/packs/pack1/sync" ->
                    if (req.boolField("execute") == true) {
                        HttpStatusCode.OK to packSyncResponseJson(
                            dryRun = false,
                            executed = true,
                            jobJson = jobJson(jobId = "job-once", status = "queued"),
                        )
                    } else {
                        HttpStatusCode.OK to packSyncResponseJson(dryRun = true, executed = false, valid = true)
                    }
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val source = PackSyncJobSource {
            jobRequested.complete(Unit)
            releaseJob.await()
            ApiResult.Success(
                TestJson.decodeFromString(
                    JobOut.serializer(),
                    jobJson(jobId = "job-once", status = "succeeded"),
                ),
            )
        }
        val gate = PackSyncGate(client, "pack1", source, pollIntervalMillis = 0L, delayFn = {})
        val ready = assertIs<PackSyncState.PreflightReady>(gate.preflight())
        val first = async { gate.confirm(ready.precheck.id) }
        jobRequested.await()
        val duplicate = gate.confirm(ready.precheck.id)
        assertTrue(duplicate !is PackSyncState.Succeeded)
        releaseJob.complete(Unit)
        assertIs<PackSyncState.Succeeded>(first.await())
        assertEquals(1, records.executions().size)
        val execute = records.executions().single()
        assertEquals(true, execute.boolField("confirm"))
    }
}
