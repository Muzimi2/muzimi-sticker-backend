package io.muzimi.studio.shared.workflow

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.muzimi.studio.shared.net.ApiBaseUrl
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.MuzimiApiClient
import io.muzimi.studio.shared.net.configureApiClient
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WorkflowDedupeTest {
    private fun workflowJson(
        id: String,
        stickerIds: List<Int>,
        status: String = "completed",
        ideaId: String = "",
    ): String {
        val items = stickerIds.joinToString(",") { sid ->
            """{"sticker_id":$sid,"status":"$status","stage":"draft","artist":"A","character":"C","version":"","source":"","error_msg":"","pack_id":"p","draft_key":"dk$sid"}"""
        }
        return """{"workflow_id":"$id","job_id":"j1","status":"$status","upscale":"none","antiflicker":"none","idea_id":"$ideaId","created_at":"t","updated_at":"t","error_msg":"","items":[$items]}"""
    }

    private fun client(handler: (String, HttpMethod) -> Pair<HttpStatusCode, String>): Pair<MuzimiApiClient, MutableList<Pair<HttpMethod, String>>> {
        val calls = mutableListOf<Pair<HttpMethod, String>>()
        val engine = MockEngine { request ->
            calls += request.method to request.url.toString()
            val (status, body) = handler(request.url.toString(), request.method)
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val http = HttpClient(engine) { configureApiClient() }
        val client = MuzimiApiClient(ApiBaseUrl.parse("http://127.0.0.1:8000", false), "fake-token", http)
        return client to calls
    }

    @Test
    fun adoptsExistingBatchInsteadOfCreatingDuplicate() = runBlocking {
        val (client, calls) = client { url, method ->
            if (method == HttpMethod.Get && url.contains("/api/v1/workflows")) {
                HttpStatusCode.OK to """{"items":[${workflowJson("wf-existing", listOf(1, 2))}],"total":1}"""
            } else {
                HttpStatusCode.OK to "{}"
            }
        }
        val outcome = createWorkflowOnce(client, listOf(2, 1), ideaId = null)
        val created = assertIs<WorkflowCreateOutcome.Created>(outcome)
        assertTrue(created.adopted)
        assertEquals("wf-existing", created.workflow.workflowId)
        assertEquals(1, calls.size)
        assertTrue(calls.all { it.first == HttpMethod.Get })
    }

    @Test
    fun ambiguousCreateFailureIsUncertainAndNeverPostsTwice() = runBlocking {
        var listCalls = 0
        val (client, calls) = client { url, method ->
            if (method == HttpMethod.Get && url.contains("/api/v1/workflows")) {
                listCalls += 1
                HttpStatusCode.OK to """{"items":[],"total":0}"""
            } else {
                throw IOException("timeout")
            }
        }
        val outcome = createWorkflowOnce(client, listOf(3, 4))
        assertIs<WorkflowCreateOutcome.Uncertain>(outcome)
        assertEquals(1, calls.count { it.first == HttpMethod.Post })
        assertEquals(2, listCalls)
    }

    @Test
    fun ambiguousCreateLooksUpExistingBatchAfterTimeout() = runBlocking {
        var listCalls = 0
        val (client, calls) = client { url, method ->
            if (method == HttpMethod.Get && url.contains("/api/v1/workflows")) {
                listCalls += 1
                if (listCalls == 1) {
                    HttpStatusCode.OK to """{"items":[],"total":0}"""
                } else {
                    HttpStatusCode.OK to """{"items":[${workflowJson("wf-late", listOf(5, 6))}],"total":1}"""
                }
            } else {
                throw IOException("timeout")
            }
        }
        val outcome = createWorkflowOnce(client, listOf(5, 6))
        val created = assertIs<WorkflowCreateOutcome.Created>(outcome)
        assertTrue(created.adopted)
        assertEquals("wf-late", created.workflow.workflowId)
        assertEquals(1, calls.count { it.first == HttpMethod.Post })
    }

    @Test
    fun definiteRejectionDoesNotRetryOrLookUpAgain() = runBlocking {
        val (client, calls) = client { url, method ->
            if (method == HttpMethod.Get && url.contains("/api/v1/workflows")) {
                HttpStatusCode.OK to """{"items":[],"total":0}"""
            } else {
                HttpStatusCode.UnprocessableEntity to """{"detail":"Every sticker_id must identify an existing non-duplicate sticker."}"""
            }
        }
        val outcome = createWorkflowOnce(client, listOf(9))
        assertIs<WorkflowCreateOutcome.Rejected>(outcome)
        assertEquals(1, calls.count { it.first == HttpMethod.Post })
        assertEquals(1, calls.count { it.first == HttpMethod.Get })
    }

    @Test
    fun createSuccessReturnsNewBatch() = runBlocking {
        val (client, calls) = client { url, method ->
            if (method == HttpMethod.Get && url.contains("/api/v1/workflows")) {
                HttpStatusCode.OK to """{"items":[],"total":0}"""
            } else {
                HttpStatusCode.Accepted to workflowJson("wf-new", listOf(7, 8), status = "queued")
            }
        }
        val outcome = createWorkflowOnce(client, listOf(7, 8), "none", "none", "idea-1")
        val created = assertIs<WorkflowCreateOutcome.Created>(outcome)
        assertFalse(created.adopted)
        assertEquals("wf-new", created.workflow.workflowId)
        assertEquals("queued", created.workflow.status)
        assertEquals(1, calls.count { it.first == HttpMethod.Post })
    }

    @Test
    fun ideaLinkOnlyPatchesIdeaAndNeverCreatesWorkflow() = runBlocking {
        val (client, calls) = client { url, method ->
            if (method == HttpMethod.Patch && url.contains("/api/v1/ideas/")) {
                HttpStatusCode.InternalServerError to """{"detail":"boom"}"""
            } else {
                HttpStatusCode.OK to "{}"
            }
        }
        val result = linkIdeaToWorkflow(client, "idea/1", "wf-1", "planned")
        assertIs<ApiResult.Failure>(result)
        assertEquals(1, calls.size)
        assertEquals(HttpMethod.Patch, calls.single().first)
        assertTrue(calls.single().second.contains("/api/v1/ideas/idea%2F1"))
        assertTrue(calls.none { it.first == HttpMethod.Post })
    }

    @Test
    fun workflowParsingAndPendingGrouping() = runBlocking {
        val json = workflowJson("wf-pending", listOf(11, 12), status = "needs_confirmation", ideaId = "idea-9")
        val workflow = kotlinx.serialization.json.Json.parseToJsonElement(json).let {
            (it as kotlinx.serialization.json.JsonObject).toWorkflowOrNull()
        }
        assertTrue(workflow != null)
        assertEquals("idea-9", workflow!!.ideaId)
        assertEquals(2, workflow.pendingConfirmation.size)
        assertEquals("补充画师", workflow.pendingConfirmation.first().nextStepHint())
        assertEquals(setOf("dk11", "dk12"), workflow.draftKeys.toSet())
    }
}
