package io.muzimi.studio.shared.review

import io.ktor.http.HttpStatusCode
import io.muzimi.studio.shared.api.generated.JobOut
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.pack.PackSyncGate
import io.muzimi.studio.shared.pack.PackSyncJobSource
import io.muzimi.studio.shared.pack.PackSyncState
import io.muzimi.studio.shared.pack.buildMockPackClient
import io.muzimi.studio.shared.pack.jobJson
import io.muzimi.studio.shared.pack.packDetailJson
import io.muzimi.studio.shared.pack.packItemJson
import io.muzimi.studio.shared.pack.packSyncResponseJson
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class V2ApprovalGateTest {
    private val html = "<b>你好</b> @muzimi2"

    @Test
    fun publishForwardsOneUsePreflightIdAndLocksUncertainResult() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val detail = draftDetailJson(html = html)
        val dry = publishResponseJson(
            dryRun = true,
            executed = false,
            html = html,
            preflightId = "pf-server-1",
        )
        val uncertain = publishResponseJson(
            dryRun = false,
            executed = false,
            status = "uncertain",
            html = html,
            errorMsg = "Telegram result uncertain. Check the remote result and reconcile before retrying.",
            preflightId = "pf-server-1",
            publicationId = "pub-1",
        )
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" -> HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/drafts/k1/publish" ->
                    if (req.boolField("execute") == true) HttpStatusCode.OK to uncertain
                    else HttpStatusCode.OK to dry
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val gate = PublishGate(client, "k1")
        val ready = assertIs<PublishGateState.PrecheckReady>(gate.preflight(PublishParams()))
        assertEquals("pf-server-1", ready.precheck.preflightId)
        val result = gate.confirm(ready.precheck.id, PublishParams())
        val unknown = assertIs<PublishGateState.UnknownResult>(result)
        assertTrue(unknown.message.contains("禁止重复发送") || unknown.message.contains("未确认"))
        assertTrue(unknown.reconcileNote.contains("pub-1"))
        assertTrue(gate.isLocked)
        val exec = records.single {
            it.method == "POST" && it.path == "/api/v1/drafts/k1/publish" && it.boolField("execute") == true
        }
        assertEquals("pf-server-1", exec.stringField("preflight_id"))
        val count = records.size
        assertIs<PublishGateState.UnknownResult>(gate.confirm(ready.precheck.id, PublishParams()))
        assertEquals(count, records.size)
    }

    @Test
    fun packSyncForwardsPreflightIdAndLocksUncertainJob() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val detail = packDetailJson(items = listOf(packItemJson("a", order = 0)))
        val client = buildMockPackClient(records = records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/packs/pack1" -> HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/packs/pack1/sync" ->
                    if (req.boolField("execute") == true) {
                        HttpStatusCode.OK to packSyncResponseJson(
                            dryRun = false,
                            executed = true,
                            jobJson = jobJson(jobId = "job-u", status = "queued"),
                        )
                    } else {
                        HttpStatusCode.OK to packSyncResponseJson(
                            dryRun = true,
                            executed = false,
                            valid = true,
                            preflightId = "spf-server-1",
                        )
                    }
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val source = PackSyncJobSource {
            ApiResult.Success(
                TestJson.decodeFromString(
                    JobOut.serializer(),
                    jobJson(
                        jobId = "job-u",
                        status = "failed",
                        errorMsg = "Telegram result uncertain. Check the remote result and reconcile before retrying.",
                    ),
                ),
            )
        }
        val gate = PackSyncGate(client, "pack1", source, pollIntervalMillis = 0L, delayFn = {})
        val ready = assertIs<PackSyncState.PreflightReady>(gate.preflight())
        assertEquals("spf-server-1", ready.precheck.preflightId)
        val final = gate.confirm(ready.precheck.id)
        val unknown = assertIs<PackSyncState.UnknownResult>(final)
        assertTrue(unknown.message.contains("禁止自动重试"))
        assertTrue(gate.isLocked)
        val exec = records.single {
            it.method == "POST" && it.path == "/api/v1/packs/pack1/sync" && it.boolField("execute") == true
        }
        assertEquals("spf-server-1", exec.stringField("preflight_id"))
    }

    @Test
    fun expiredPreflight409AllowsFreshPreflightWithoutUnlockingUnknownPath() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val detail = packDetailJson(items = listOf(packItemJson("a", order = 0)))
        var allowExecute = false
        val client = buildMockPackClient(records = records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/packs/pack1" -> HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/packs/pack1/sync" ->
                    if (req.boolField("execute") == true) {
                        if (allowExecute) {
                            HttpStatusCode.Conflict to """{"detail":"Missing, expired or changed preflight. Review a new dry-run first."}"""
                        } else {
                            HttpStatusCode.Conflict to """{"detail":"Missing, expired or changed preflight. Review a new dry-run first."}"""
                        }
                    } else {
                        HttpStatusCode.OK to packSyncResponseJson(
                            dryRun = true,
                            executed = false,
                            valid = true,
                            preflightId = "spf-1",
                        )
                    }
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val gate = PackSyncGate(client, "pack1")
        val ready = assertIs<PackSyncState.PreflightReady>(gate.preflight())
        val expired = gate.confirm(ready.precheck.id)
        assertIs<PackSyncState.Invalidated>(expired)
        val again = gate.preflight()
        assertIs<PackSyncState.PreflightReady>(again)
        allowExecute = false
    }

    @Test
    fun publishDryRunValidFalseCannotConfirmOrSendExecute() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val detail = draftDetailJson(html = html)
        val invalidDry = publishResponseJson(
            dryRun = true,
            executed = false,
            html = html,
            valid = false,
            preflightId = "pf-should-not-be-trusted",
        )
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" -> HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/drafts/k1/publish" -> HttpStatusCode.OK to invalidDry
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val gate = PublishGate(client, "k1")
        val failed = assertIs<PublishGateState.Failed>(gate.preflight(PublishParams()))
        assertTrue(failed.message.contains("预检"))
        val before = records.size
        assertIs<PublishGateState.Failed>(gate.confirm(null, PublishParams()))
        assertEquals(before, records.size)
        assertTrue(records.none { it.boolField("execute") == true })
    }

    @Test
    fun staleDryRunValidFalseOnlyOffersRiskConfirmationAndNeverApprovesDirectly() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val staleDetail = draftDetailJson(html = html, stale = true, staleReason = "pack changed")
        val staleError = "Draft is stale; rebuild preview first."
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" -> HttpStatusCode.OK to staleDetail
                req.method == "POST" && req.path == "/api/v1/drafts/k1/publish" -> {
                    if (req.boolField("execute") == true) {
                        HttpStatusCode.Conflict to """{"detail":"stale"}"""
                    } else if (req.boolField("force") == true) {
                        HttpStatusCode.OK to publishResponseJson(
                            dryRun = true,
                            executed = false,
                            html = html,
                            warnings = listOf(staleError),
                            preflightId = "pf-stale-force",
                        )
                    } else {
                        HttpStatusCode.OK to publishResponseJson(
                            dryRun = true,
                            executed = false,
                            html = html,
                            valid = false,
                            errorMsg = staleError,
                            warnings = listOf(staleError),
                        )
                    }
                }
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val gate = PublishGate(client, "k1")
        val params = PublishParams()
        val risk = assertIs<PublishGateState.NeedsRiskConfirmation>(gate.preflight(params))
        val afterDirectConfirm = gate.confirm(risk.precheck.id, params)
        assertIs<PublishGateState.NeedsRiskConfirmation>(afterDirectConfirm)
        assertTrue(records.none { it.boolField("execute") == true })
        val ready = assertIs<PublishGateState.PrecheckReady>(
            gate.acknowledgeRisk(risk.precheck.id, params),
        )
        assertEquals("pf-stale-force", ready.precheck.preflightId)
        assertTrue(ready.precheck.sendsForce)
        assertTrue(records.none { it.boolField("execute") == true })
    }

    @Test
    fun legacyPublishResponseWithoutValidStillPreflights() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val detail = draftDetailJson(html = html)
        val legacyDry = publishResponseJson(
            dryRun = true,
            executed = false,
            html = html,
            preflightId = "pf-legacy",
        ).replace("\"valid\":true,", "")
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" -> HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/drafts/k1/publish" -> HttpStatusCode.OK to legacyDry
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val gate = PublishGate(client, "k1")
        val ready = assertIs<PublishGateState.PrecheckReady>(gate.preflight(PublishParams()))
        assertEquals("pf-legacy", ready.precheck.preflightId)
    }

    @Test
    fun publishGateProfileSwitchInvalidatesWithoutExecute() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val detail = draftDetailJson(html = html)
        val dry = publishResponseJson(
            dryRun = true,
            executed = false,
            html = html,
            preflightId = "pf-1",
        )
        val executed = publishResponseJson(
            dryRun = false,
            executed = true,
            status = "published",
            html = html,
            messageIds = listOf(1),
        )
        val base = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" -> HttpStatusCode.OK to detail
                req.method == "POST" && req.path == "/api/v1/drafts/k1/publish" ->
                    if (req.boolField("execute") == true) HttpStatusCode.OK to executed else HttpStatusCode.OK to dry
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val switchable = SwitchableReviewClient(base, "p1")
        val gate = PublishGate(switchable, "k1")
        val ready = assertIs<PublishGateState.PrecheckReady>(gate.preflight(PublishParams()))
        switchable.currentProfileId = "p-other"
        val switched = gate.confirm(ready.precheck.id, PublishParams())
        assertIs<PublishGateState.Invalidated>(switched)
        assertTrue(records.none { it.boolField("execute") == true })
        val requests = records.size
        gate.preflight(PublishParams())
        gate.confirm(null, PublishParams())
        assertEquals(requests, records.size)
    }
}
