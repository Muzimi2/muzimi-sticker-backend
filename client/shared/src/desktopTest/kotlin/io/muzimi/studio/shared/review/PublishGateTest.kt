package io.muzimi.studio.shared.review

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PublishGateTest {

    private val defaultHtml = "<b>你好</b> @muzimi2"

    private fun List<MockHttpRequest>.publishPosts(): List<MockHttpRequest> =
        filter { it.method == "POST" && it.path.endsWith("/publish") }

    private fun List<MockHttpRequest>.executePosts(): List<MockHttpRequest> =
        publishPosts().filter { it.boolField("execute") == true }

    private fun List<MockHttpRequest>.dryRunPosts(): List<MockHttpRequest> =
        publishPosts().filter { it.boolField("execute") == false }

    private fun List<MockHttpRequest>.getDrafts(): List<MockHttpRequest> =
        filter { it.method == "GET" && it.path == "/api/v1/drafts/k1" }

    @Test
    fun preflightDryRunThenConfirmRechecksAndSendsDoubleTrueOnlyOnce() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val detail = draftDetailJson(html = defaultHtml)
        val dry = publishResponseJson(
            dryRun = true,
            executed = false,
            html = defaultHtml,
            mediaPaths = listOf("/library/preview_grid.mp4"),
            warnings = listOf("caption warning"),
        )
        val executed = publishResponseJson(
            dryRun = false,
            executed = true,
            status = "published",
            html = defaultHtml,
            mediaPaths = listOf("/library/preview_grid.mp4"),
            messageIds = listOf(42),
        )
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" ->
                    HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/drafts/k1/publish" ->
                    if (req.boolField("execute") == true) {
                        HttpStatusCode.OK to executed
                    } else {
                        HttpStatusCode.OK to dry
                    }
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val gate = PublishGate(client, "k1")
        val params = PublishParams(PublishMediaChoice.ANIMATED, disableNotification = false)
        val ready = assertIs<PublishGateState.PrecheckReady>(gate.preflight(params))
        val precheck = ready.precheck
        assertEquals("@muzimi2", precheck.channelId)
        assertEquals(defaultHtml, precheck.telegramHtml)
        assertEquals(listOf("/library/preview_grid.mp4"), precheck.mediaPaths)
        assertTrue(precheck.warnings.contains("caption warning"))
        assertFalse(precheck.requiresRiskConfirmation)
        assertEquals(1, records.dryRunPosts().size)
        assertEquals(0, records.executePosts().size)
        val dryReq = records.dryRunPosts().single()
        assertEquals("@muzimi2", dryReq.stringField("channel_id"))
        assertEquals("animated", dryReq.stringField("media_type"))
        assertFalse(dryReq.boolField("confirm") ?: true)
        assertEquals("Bearer fake-token", dryReq.authorization)

        val published = assertIs<PublishGateState.Published>(gate.confirm(precheck.id, params))
        assertEquals(listOf(42), published.response.messageIds)
        assertEquals(2, records.getDrafts().size)
        val execReq = records.executePosts().single()
        assertEquals(true, execReq.boolField("execute"))
        assertEquals(true, execReq.boolField("confirm"))
        assertEquals(false, execReq.boolField("force"))
        assertEquals("@muzimi2", execReq.stringField("channel_id"))
        assertEquals("animated", execReq.stringField("media_type"))
        assertEquals(false, execReq.boolField("disable_notification"))
        assertTrue(gate.isLocked)

        val count = records.size
        val again = gate.preflight(params)
        assertIs<PublishGateState.Published>(again)
        val confirmAgain = gate.confirm(precheck.id, params)
        assertIs<PublishGateState.Published>(confirmAgain)
        assertEquals(count, records.size)
    }

    @Test
    fun staleDraftRequiresIndependentRiskAckAndFreshPreflightBeforeForce() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val staleDetail = draftDetailJson(
            html = defaultHtml,
            stale = true,
            staleReason = "贴纸包条目已变更",
        )
        val dry = publishResponseJson(
            dryRun = true,
            html = defaultHtml,
            warnings = listOf("Draft is marked stale; rebuild preview before publishing."),
        )
        val executed = publishResponseJson(
            dryRun = false,
            executed = true,
            status = "published",
            html = defaultHtml,
            messageIds = listOf(7),
        )
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" -> HttpStatusCode.OK to staleDetail
                req.method == "POST" && req.path.endsWith("/publish") ->
                    if (req.boolField("execute") == true) HttpStatusCode.OK to executed
                    else HttpStatusCode.OK to dry
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val gate = PublishGate(client, "k1")
        val params = PublishParams()
        val risk = assertIs<PublishGateState.NeedsRiskConfirmation>(gate.preflight(params))
        assertTrue(risk.precheck.requiresRiskConfirmation)
        val initialDryReq = records.dryRunPosts().single()
        assertEquals(false, initialDryReq.boolField("force"))
        val beforeConfirm = records.size
        val noConfirm = gate.confirm(risk.precheck.id, params)
        assertIs<PublishGateState.NeedsRiskConfirmation>(noConfirm)
        assertEquals(beforeConfirm, records.size)

        val wrongId = gate.acknowledgeRisk("pf-unknown", params)
        assertIs<PublishGateState.Invalidated>(wrongId)
        val riskyAgain = assertIs<PublishGateState.NeedsRiskConfirmation>(gate.preflight(params))
        assertEquals(2, records.dryRunPosts().size)
        val ack = assertIs<PublishGateState.PrecheckReady>(
            gate.acknowledgeRisk(riskyAgain.precheck.id, params),
        )
        assertTrue(ack.precheck.sendsForce)
        assertFalse(ack.precheck.requiresRiskConfirmation)
        assertEquals(3, records.dryRunPosts().size)
        assertEquals(true, records.dryRunPosts().last().boolField("force"))
        assertEquals(3, records.getDrafts().size)
        assertEquals(0, records.executePosts().size)

        val published = gate.confirm(ack.precheck.id, params)
        assertIs<PublishGateState.Published>(published)
        val execReq = records.executePosts().single()
        assertEquals(true, execReq.boolField("execute"))
        assertEquals(true, execReq.boolField("confirm"))
        assertEquals(true, execReq.boolField("force"))
        assertEquals("@muzimi2", execReq.stringField("channel_id"))
    }

    @Test
    fun contentChangesBetweenPreflightAndConfirmInvalidateWithoutExecute() = runBlocking {
        val variants = listOf(
            "更新时间" to draftDetailJson(html = defaultHtml, updatedAt = "2026-12-23 10:09"),
            "修订号" to draftDetailJson(html = defaultHtml, revisionId = 4),
            "文案" to draftDetailJson(html = "<b>被改动的文案</b>"),
            "过期状态" to draftDetailJson(html = defaultHtml, stale = true, staleReason = "changed"),
            "媒体" to draftDetailJson(html = defaultHtml, animatedMedia = false),
        )
        for ((label, changedDetail) in variants) {
            val records = mutableListOf<MockHttpRequest>()
            var getCount = 0
            val dry = publishResponseJson(dryRun = true, html = defaultHtml)
            val executed = publishResponseJson(
                dryRun = false,
                executed = true,
                status = "published",
                html = defaultHtml,
                messageIds = listOf(99),
            )
            val client = buildMockReviewClient("p1", records) { req ->
                when {
                    req.method == "GET" && req.path == "/api/v1/drafts/k1" -> {
                        getCount += 1
                        if (getCount == 1) {
                            HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                        } else {
                            HttpStatusCode.OK to changedDetail
                        }
                    }
                    req.method == "POST" && req.path.endsWith("/publish") ->
                        if (req.boolField("execute") == true) HttpStatusCode.OK to executed
                        else HttpStatusCode.OK to dry
                    else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
                }
            }
            val gate = PublishGate(client, "k1")
            val params = PublishParams()
            val ready = assertIs<PublishGateState.PrecheckReady>(gate.preflight(params))
            val changed = assertIs<PublishGateState.ContentChanged>(
                gate.confirm(ready.precheck.id, params),
            )
            assertTrue(changed.message.contains("已变化") || changed.message.contains(label), "variant=$label")
            assertTrue(records.executePosts().isEmpty(), "variant=$label must not execute")
            assertEquals(2, records.getDrafts().size, "variant=$label should recheck detail")
        }
    }

    @Test
    fun preflightRejectsUnexpectedExecutionAndMismatches() = runBlocking {
        // Unexpected execute=true on a dry-run response locks the gate.
        val records1 = mutableListOf<MockHttpRequest>()
        val unexpected = publishResponseJson(dryRun = true, executed = true, html = defaultHtml)
        val client1 = buildMockReviewClient("p1", records1) { req ->
            when {
                req.method == "GET" -> HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                else -> HttpStatusCode.OK to unexpected
            }
        }
        val gate1 = PublishGate(client1, "k1")
        val state1 = assertIs<PublishGateState.UnknownResult>(gate1.preflight(PublishParams()))
        assertTrue(gate1.isLocked)
        val afterLock = records1.size
        assertIs<PublishGateState.UnknownResult>(gate1.preflight(PublishParams()))
        assertEquals(afterLock, records1.size)

        // Wrong target channel is rejected before any confirmation.
        val records2 = mutableListOf<MockHttpRequest>()
        val wrongChannel = publishResponseJson(dryRun = true, executed = false, channel = "@other", html = defaultHtml)
        val client2 = buildMockReviewClient("p1", records2) { req ->
            when {
                req.method == "GET" -> HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                else -> HttpStatusCode.OK to wrongChannel
            }
        }
        val gate2 = PublishGate(client2, "k1")
        val state2 = assertIs<PublishGateState.Failed>(gate2.preflight(PublishParams()))
        assertTrue(state2.message.contains("@muzimi2") || state2.message.contains("@other"))
        assertTrue(records2.executePosts().isEmpty())

        // Copy mismatch between detail and precheck is rejected.
        val records3 = mutableListOf<MockHttpRequest>()
        val copyMismatch = publishResponseJson(dryRun = true, executed = false, html = "其他文案")
        val client3 = buildMockReviewClient("p1", records3) { req ->
            when {
                req.method == "GET" -> HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                else -> HttpStatusCode.OK to copyMismatch
            }
        }
        val gate3 = PublishGate(client3, "k1")
        val state3 = assertIs<PublishGateState.Failed>(gate3.preflight(PublishParams()))
        assertTrue(state3.message.contains("文案"))

        // Missing media path for animated publish is rejected.
        val records4 = mutableListOf<MockHttpRequest>()
        val noMedia = publishResponseJson(dryRun = true, executed = false, html = defaultHtml, mediaPaths = emptyList())
        val client4 = buildMockReviewClient("p1", records4) { req ->
            when {
                req.method == "GET" -> HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                else -> HttpStatusCode.OK to noMedia
            }
        }
        val gate4 = PublishGate(client4, "k1")
        val state4 = assertIs<PublishGateState.Failed>(gate4.preflight(PublishParams()))
        assertTrue(state4.message.contains("媒体"))
    }

    @Test
    fun conflict409DistinguishesAlreadyPublishedFromStale() = runBlocking {
        val alreadyRecords = mutableListOf<MockHttpRequest>()
        val detail = draftDetailJson(html = defaultHtml)
        val dry = publishResponseJson(dryRun = true, html = defaultHtml)
        val clientAlready = buildMockReviewClient("p1", alreadyRecords) { req ->
            when {
                req.method == "GET" -> HttpStatusCode.OK to detail
                req.boolField("execute") == true -> HttpStatusCode.Conflict to
                    """{"detail":"Draft 'k1' is already published. Pass force=true to re-publish."}"""
                else -> HttpStatusCode.OK to dry
            }
        }
        val gateAlready = PublishGate(clientAlready, "k1")
        val params = PublishParams()
        val readyA = assertIs<PublishGateState.PrecheckReady>(gateAlready.preflight(params))
        val already = assertIs<PublishGateState.AlreadyPublished>(
            gateAlready.confirm(readyA.precheck.id, params),
        )
        assertTrue(gateAlready.isLocked)
        val countA = alreadyRecords.size
        gateAlready.confirm(readyA.precheck.id, params)
        gateAlready.preflight(params)
        assertEquals(countA, alreadyRecords.size)
        assertEquals(1, alreadyRecords.executePosts().size)

        val staleRecords = mutableListOf<MockHttpRequest>()
        var becameStale = false
        val staleDry = publishResponseJson(
            dryRun = true,
            html = defaultHtml,
            warnings = listOf("stale"),
        )
        val clientStale = buildMockReviewClient("p1", staleRecords) { req ->
            when {
                req.method == "GET" -> HttpStatusCode.OK to draftDetailJson(
                    html = defaultHtml,
                    stale = becameStale,
                    staleReason = if (becameStale) "pack updated" else "",
                )
                req.boolField("execute") == true -> {
                    becameStale = true
                    HttpStatusCode.Conflict to
                        """{"detail":"Draft 'k1' is stale (pack updated). Rebuild preview first or pass force=true."}"""
                }
                else -> HttpStatusCode.OK to staleDry
            }
        }
        val gateStale = PublishGate(clientStale, "k1")
        val readyS = assertIs<PublishGateState.PrecheckReady>(gateStale.preflight(params))
        val conflict = assertIs<PublishGateState.StaleConflict>(
            gateStale.confirm(readyS.precheck.id, params),
        )
        assertFalse(gateStale.isLocked)
        assertEquals(1, staleRecords.executePosts().size)
        val countS = staleRecords.size
        val afterConflictConfirm = gateStale.confirm(readyS.precheck.id, params)
        assertIs<PublishGateState.StaleConflict>(afterConflictConfirm)
        assertEquals(countS, staleRecords.size)
        val again = gateStale.preflight(params)
        assertIs<PublishGateState.NeedsRiskConfirmation>(again)
        assertEquals(1, staleRecords.executePosts().size)
    }

    @Test
    fun unauthorizedStopsWithoutRetryInPreflightRecheckAndExecute() = runBlocking {
        // Preflight GET 401.
        val records1 = mutableListOf<MockHttpRequest>()
        val client1 = buildMockReviewClient("p1", records1) {
            HttpStatusCode.Unauthorized to """{"detail":"令牌缺失或无效"}"""
        }
        val gate1 = PublishGate(client1, "k1")
        val s1 = gate1.preflight(PublishParams())
        assertIs<PublishGateState.Unauthorized>(s1)
        assertEquals(1, records1.size)
        assertTrue(records1.publishPosts().isEmpty())

        // Confirm recheck GET 401.
        val records2 = mutableListOf<MockHttpRequest>()
        var getCount = 0
        val dry = publishResponseJson(dryRun = true, html = defaultHtml)
        val client2 = buildMockReviewClient("p1", records2) { req ->
            if (req.method == "GET") {
                getCount += 1
                if (getCount == 1) HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                else HttpStatusCode.Unauthorized to """{"detail":"令牌缺失或无效"}"""
            } else {
                HttpStatusCode.OK to dry
            }
        }
        val gate2 = PublishGate(client2, "k1")
        val ready2 = assertIs<PublishGateState.PrecheckReady>(gate2.preflight(PublishParams()))
        val s2 = gate2.confirm(ready2.precheck.id, PublishParams())
        assertIs<PublishGateState.Unauthorized>(s2)
        assertTrue(records2.executePosts().isEmpty())
        assertEquals(2, records2.getDrafts().size)

        // Execute 401, no retry.
        val records3 = mutableListOf<MockHttpRequest>()
        val client3 = buildMockReviewClient("p1", records3) { req ->
            when {
                req.method == "GET" -> HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                req.boolField("execute") == true ->
                    HttpStatusCode.Unauthorized to """{"detail":"令牌缺失或无效"}"""
                else -> HttpStatusCode.OK to dry
            }
        }
        val gate3 = PublishGate(client3, "k1")
        val ready3 = assertIs<PublishGateState.PrecheckReady>(gate3.preflight(PublishParams()))
        val s3 = gate3.confirm(ready3.precheck.id, PublishParams())
        assertIs<PublishGateState.Unauthorized>(s3)
        assertEquals(1, records3.executePosts().size)
        val count3 = records3.size
        gate3.confirm(ready3.precheck.id, PublishParams())
        assertEquals(count3, records3.size)
    }

    @Test
    fun doubleClickConfirmSendsSingleExecute() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val dry = publishResponseJson(dryRun = true, html = defaultHtml)
        val executed = publishResponseJson(
            dryRun = false,
            executed = true,
            status = "published",
            html = defaultHtml,
            messageIds = listOf(8),
        )
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" -> HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                req.boolField("execute") == true -> {
                    started.complete(Unit)
                    release.await()
                    HttpStatusCode.OK to executed
                }
                else -> HttpStatusCode.OK to dry
            }
        }
        val gate = PublishGate(client, "k1")
        val params = PublishParams()
        val ready = assertIs<PublishGateState.PrecheckReady>(gate.preflight(params))
        val first = async(Dispatchers.Default) { gate.confirm(ready.precheck.id, params) }
        withTimeout(5_000) { started.await() }
        val second = async(Dispatchers.Default) { gate.confirm(ready.precheck.id, params) }
        val secondResult = withTimeout(5_000) { second.await() }
        assertTrue(
            secondResult is PublishGateState.Executing ||
                secondResult is PublishGateState.Rechecking ||
                secondResult is PublishGateState.Published,
        )
        release.complete(Unit)
        val firstResult = withTimeout(5_000) { first.await() }
        assertIs<PublishGateState.Published>(firstResult)
        assertEquals(1, records.executePosts().size)
    }

    @Test
    fun cancelParamChangeAndSwitchInvalidateConfirmationWithoutExecute() = runBlocking {
        // Parameter change.
        val records1 = mutableListOf<MockHttpRequest>()
        val dry = publishResponseJson(dryRun = true, html = defaultHtml)
        val executed = publishResponseJson(
            dryRun = false,
            executed = true,
            status = "published",
            html = defaultHtml,
            messageIds = listOf(1),
        )
        val client1 = buildMockReviewClient("p1", records1) { req ->
            when {
                req.method == "GET" -> HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                req.boolField("execute") == true -> HttpStatusCode.OK to executed
                else -> HttpStatusCode.OK to dry
            }
        }
        val gate1 = PublishGate(client1, "k1")
        val ready1 = assertIs<PublishGateState.PrecheckReady>(gate1.preflight(PublishParams()))
        gate1.changeParams(PublishParams(mediaType = PublishMediaChoice.STATIC))
        assertIs<PublishGateState.Invalidated>(gate1.state.value)
        val afterParam = gate1.confirm(ready1.precheck.id, PublishParams())
        assertIs<PublishGateState.Invalidated>(afterParam)
        assertTrue(records1.executePosts().isEmpty())

        // Manual cancel.
        val gate2 = PublishGate(client1, "k1")
        val ready2 = assertIs<PublishGateState.PrecheckReady>(gate2.preflight(PublishParams()))
        gate2.invalidate("用户取消")
        assertIs<PublishGateState.Invalidated>(gate2.state.value)
        val afterCancel = gate2.confirm(ready2.precheck.id, PublishParams())
        assertIs<PublishGateState.Invalidated>(afterCancel)
        assertTrue(records1.executePosts().isEmpty())

        // Switch during confirm recheck: no execute request is sent.
        val records3 = mutableListOf<MockHttpRequest>()
        val refreshStarted = CompletableDeferred<Unit>()
        val refreshRelease = CompletableDeferred<Unit>()
        var gets = 0
        val client3 = buildMockReviewClient("p1", records3) { req ->
            when {
                req.method == "GET" -> {
                    gets += 1
                    if (gets == 2) {
                        refreshStarted.complete(Unit)
                        refreshRelease.await()
                    }
                    HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                }
                req.boolField("execute") == true -> HttpStatusCode.OK to executed
                else -> HttpStatusCode.OK to dry
            }
        }
        val gate3 = PublishGate(client3, "k1")
        val params = PublishParams()
        val ready3 = assertIs<PublishGateState.PrecheckReady>(gate3.preflight(params))
        val confirming = async(Dispatchers.Default) { gate3.confirm(ready3.precheck.id, params) }
        withTimeout(5_000) { refreshStarted.await() }
        gate3.invalidate("切换服务器")
        assertIs<PublishGateState.Invalidated>(gate3.state.value)
        refreshRelease.complete(Unit)
        val switchedResult = withTimeout(5_000) { confirming.await() }
        assertIs<PublishGateState.Invalidated>(switchedResult)
        assertTrue(records3.executePosts().isEmpty())

        // Switch during preflight: late dry-run/precheck is discarded.
        val records4 = mutableListOf<MockHttpRequest>()
        val preflightStarted = CompletableDeferred<Unit>()
        val preflightRelease = CompletableDeferred<Unit>()
        val client4 = buildMockReviewClient("p1", records4) { req ->
            if (req.method == "GET") {
                preflightStarted.complete(Unit)
                preflightRelease.await()
            }
            HttpStatusCode.OK to if (req.method == "GET") draftDetailJson(html = defaultHtml) else dry
        }
        val gate4 = PublishGate(client4, "k1")
        val flying = async(Dispatchers.Default) { gate4.preflight(params) }
        withTimeout(5_000) { preflightStarted.await() }
        gate4.invalidate("切换服务器")
        preflightRelease.complete(Unit)
        val switchedPreflight = withTimeout(5_000) { flying.await() }
        assertIs<PublishGateState.Invalidated>(switchedPreflight)
        assertTrue(records4.publishPosts().isEmpty())
    }

    @Test
    fun timeoutUnknownLocksDuplicateAndReconcilesFromDetailAndEvents() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val dry = publishResponseJson(dryRun = true, html = defaultHtml)
        var draftGets = 0
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" -> {
                    draftGets += 1
                    when {
                        draftGets == 1 || draftGets == 2 ->
                            HttpStatusCode.OK to draftDetailJson(html = defaultHtml, updatedAt = "t1")
                        draftGets == 3 ->
                            HttpStatusCode.OK to draftDetailJson(
                                html = defaultHtml,
                                status = "published",
                                publishedAt = "2026-12-23 10:10",
                                updatedAt = "t2",
                            )
                        else -> HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                    }
                }
                req.method == "GET" && req.path == "/api/v1/drafts/k1/events" ->
                    HttpStatusCode.OK to eventsResponseJson(
                        reviewEventJson(1, "k1", "dry_run_checked"),
                        reviewEventJson(2, "k1", "approved_published"),
                    )
                req.method == "POST" && req.path.endsWith("/publish") && req.boolField("execute") == true ->
                    throw IOException("timeout")
                else -> HttpStatusCode.OK to dry
            }
        }
        val gate = PublishGate(client, "k1")
        val params = PublishParams()
        val ready = assertIs<PublishGateState.PrecheckReady>(gate.preflight(params))
        val unknown = gate.confirm(ready.precheck.id, params)
        assertIs<PublishGateState.UnknownResult>(unknown)
        assertTrue(gate.isLocked)
        assertEquals(1, records.executePosts().size)

        val count = records.size
        val repeat = gate.confirm(ready.precheck.id, params)
        assertIs<PublishGateState.UnknownResult>(repeat)
        val preflightLocked = gate.preflight(params)
        assertIs<PublishGateState.UnknownResult>(preflightLocked)
        assertEquals(count, records.size)

        val reconciled = gate.reconcileUnknown()
        assertIs<PublishGateState.RecoveredPublished>(reconciled)
        assertTrue(gate.isLocked)
        assertEquals(1, records.executePosts().size)
        assertTrue(records.any { it.path == "/api/v1/drafts/k1/events" })
        val countAfter = records.size
        gate.confirm(ready.precheck.id, params)
        assertEquals(countAfter, records.size)
    }

    @Test
    fun unknownWithoutRecordsStaysLockedUntilEventsConfirm() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val dry = publishResponseJson(dryRun = true, html = defaultHtml)
        var hasPublishedEvent = false
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" ->
                    HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                req.method == "GET" && req.path == "/api/v1/drafts/k1/events" ->
                    HttpStatusCode.OK to eventsResponseJson(
                        if (hasPublishedEvent) reviewEventJson(9, "k1", "approved_published") else "",
                    )
                req.method == "POST" && req.boolField("execute") == true -> throw IOException("timeout")
                else -> HttpStatusCode.OK to dry
            }
        }
        val gate = PublishGate(client, "k1")
        val params = PublishParams()
        val ready = assertIs<PublishGateState.PrecheckReady>(gate.preflight(params))
        val unknown = gate.confirm(ready.precheck.id, params)
        val firstUnknown = assertIs<PublishGateState.UnknownResult>(unknown)
        assertTrue(gate.isLocked)

        val stays = gate.reconcileUnknown()
        val stillUnknown = assertIs<PublishGateState.UnknownResult>(stays)
        assertTrue(stillUnknown.reconcileNote.contains("仍锁定"))
        assertTrue(gate.isLocked)
        assertEquals(1, records.executePosts().size)
        val count = records.size
        gate.confirm(ready.precheck.id, params)
        assertEquals(count, records.size)

        hasPublishedEvent = true
        val recovered = gate.reconcileUnknown()
        assertIs<PublishGateState.RecoveredPublished>(recovered)
        assertTrue(gate.isLocked)
        assertEquals(1, records.executePosts().size)
        assertTrue(firstUnknown.message.contains("结果未知"))
    }

    @Test
    fun forceApprovedOnNonStaleDraftPreflightStillSendsForceFalse() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val dry = publishResponseJson(dryRun = true, html = defaultHtml)
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" -> HttpStatusCode.OK to draftDetailJson(html = defaultHtml)
                else -> HttpStatusCode.OK to dry
            }
        }
        val gate = PublishGate(client, "k1")
        val ready = assertIs<PublishGateState.PrecheckReady>(
            gate.preflight(PublishParams(), forceApproved = true),
        )
        assertFalse(ready.precheck.forceApproved)
        assertEquals(false, records.dryRunPosts().single().boolField("force"))
    }
}
