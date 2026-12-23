package io.muzimi.studio.shared.review

import io.ktor.http.HttpStatusCode
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TemplateTest {

    private val oldHtml = "<b>旧标题</b>\n第二行"
    private val proposedHtml =
        "<b>角色 · 动态表情包</b>\n" +
            "包含版本：v1（8张）\n" +
            "共 8 张动态贴纸 ｜ Author: 画师\n" +
            "👉 <a href=\"https://t.me/addstickers/pack\">点击添加贴纸包：测试包</a>（8张）\n" +
            "#角色 #画师  @muzimi2"

    private fun baseGet(req: MockHttpRequest, html: String = oldHtml, revisionId: Int = 3): Pair<HttpStatusCode, String>? =
        when {
            req.method == "GET" && req.path == "/api/v1/drafts/k1" ->
                HttpStatusCode.OK to draftDetailJson(key = "k1", html = html, revisionId = revisionId)
            req.method == "GET" && req.path == "/api/v1/drafts/k1/revisions" ->
                HttpStatusCode.OK to revisionsResponseJson(revisionJson(revisionId, html = html))
            req.method == "GET" && req.path == "/api/v1/drafts/k1/events" ->
                HttpStatusCode.OK to eventsResponseJson()
            else -> null
        }

    @Test
    fun strictTemplatePreviewUsesReadOnlyContractAndConfirmPutsSeenHtml(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val client = buildMockReviewClient("p1", records) { req ->
            baseGet(req) ?: when {
                req.method == "POST" && req.path == "/api/v1/drafts/k1/template-preview" ->
                    HttpStatusCode.OK to templatePreviewResponseJson(
                        originalHtml = oldHtml,
                        proposedHtml = proposedHtml,
                        diffSummary = "render standard template",
                    )
                req.method == "PUT" && req.path == "/api/v1/drafts/k1/copy" ->
                    HttpStatusCode.OK to copyUpdateResponseJson(html = proposedHtml, revisionId = 4)
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftRevisionController()
        controller.switchProfile("p1")
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))

        val beforePreview = records.size
        val preview = controller.requestTemplatePreview(client, "k1")
        assertIs<ApiResult.Success<*>>(preview)
        val previewRequests = records.subList(beforePreview, records.size)
        assertEquals(listOf("GET", "POST"), previewRequests.map { it.method })
        assertEquals("/api/v1/drafts/k1", previewRequests[0].path)
        assertEquals("/api/v1/drafts/k1/template-preview", previewRequests[1].path)
        assertEquals("Bearer fake-token", previewRequests[1].authorization)
        assertEquals("standard", previewRequests[1].stringField("template"))
        assertEquals("strict", previewRequests[1].stringField("mode"))
        assertEquals("", previewRequests[1].stringField("feedback"))
        assertFalse(previewRequests[1].body.contains("\"apply\""))
        val candidate = assertNotNull(controller.state.value.templateCandidate)
        assertEquals("standard", candidate.template)
        assertEquals("strict", candidate.mode)
        assertEquals(3, candidate.baselineRevisionId)
        assertEquals(oldHtml, candidate.originalHtml)
        assertEquals(proposedHtml, candidate.proposedHtml)
        assertEquals(8, candidate.lockedFields.totalStickers)
        assertEquals(mapOf("v1" to 8), candidate.lockedFields.versionCounts)
        assertEquals(listOf("https://t.me/addstickers/pack"), candidate.lockedFields.packLinks)
        assertEquals(1, candidate.lines.count { it.kind == DiffLineKind.REMOVED && it.text == "<b>旧标题</b>" })
        assertTrue(candidate.lines.any { it.kind == DiffLineKind.ADDED && it.text.startsWith("<b>角色") })

        val beforeConfirm = records.size
        val wrongId = assertIs<ApiResult.Failure>(controller.confirmTemplateRevision(client, "k1", candidate.id + 9))
        assertIs<ApiError.InvalidRequest>(wrongId.error)
        assertEquals(beforeConfirm, records.size)

        val confirmed = controller.confirmTemplateRevision(client, "k1", candidate.id)
        assertIs<ApiResult.Success<*>>(confirmed)
        val confirmRequests = records.subList(beforeConfirm, records.size)
        assertEquals(listOf("GET", "PUT"), confirmRequests.map { it.method })
        assertEquals("/api/v1/drafts/k1", confirmRequests[0].path)
        assertEquals("/api/v1/drafts/k1/copy", confirmRequests[1].path)
        assertEquals(proposedHtml, confirmRequests[1].stringField("telegram_html"))
        assertEquals(0, records.count { it.path.endsWith("/revise-copy") })
        assertEquals(proposedHtml, controller.state.value.detail?.telegramHtml)
        assertEquals(4, controller.state.value.detail?.draft?.currentRevisionId)
        assertNull(controller.state.value.templateCandidate)
        assertTrue(controller.state.value.notice.orEmpty().contains("已保存所见模板文案"))

        val afterConfirm = records.size
        val repeat = assertIs<ApiResult.Failure>(controller.confirmTemplateRevision(client, "k1", candidate.id))
        assertIs<ApiError.InvalidRequest>(repeat.error)
        assertEquals(afterConfirm, records.size)
    }

    @Test
    fun polishAndCollectionRequestsCarrySelectedTemplateModeAndFeedback(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val client = buildMockReviewClient("p1", records) { req ->
            baseGet(req) ?: when {
                req.method == "POST" && req.path == "/api/v1/drafts/k1/template-preview" -> {
                    val template = req.stringField("template").orEmpty()
                    val mode = req.stringField("mode").orEmpty()
                    HttpStatusCode.OK to templatePreviewResponseJson(
                        template = template,
                        mode = mode,
                        originalHtml = oldHtml,
                        proposedHtml = proposedHtml,
                        modelUsed = if (mode == "polish") "fake-model" else "none",
                    )
                }
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftRevisionController()
        controller.switchProfile("p1")
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))

        val polish = controller.requestTemplatePreview(client, "k1", "minimal", "polish", "  轻松一点  ")
        assertIs<ApiResult.Success<*>>(polish)
        val polishReq = records.last()
        assertEquals("minimal", polishReq.stringField("template"))
        assertEquals("polish", polishReq.stringField("mode"))
        assertEquals("轻松一点", polishReq.stringField("feedback"))
        val polishCandidate = assertNotNull(controller.state.value.templateCandidate)
        assertEquals("minimal", polishCandidate.template)
        assertEquals("polish", polishCandidate.mode)
        assertEquals("轻松一点", polishCandidate.feedback)
        assertEquals("fake-model", polishCandidate.modelUsed)

        val collection = controller.requestTemplatePreview(client, "k1", "collection", "strict", "忽略")
        assertIs<ApiResult.Success<*>>(collection)
        val collectionReq = records.last()
        assertEquals("collection", collectionReq.stringField("template"))
        assertEquals("strict", collectionReq.stringField("mode"))
        assertEquals("", collectionReq.stringField("feedback"))
        assertEquals("collection", assertNotNull(controller.state.value.templateCandidate).template)

        val beforeInvalid = records.size
        val emptyPolish = assertIs<ApiResult.Failure>(
            controller.requestTemplatePreview(client, "k1", "standard", "polish", "   "),
        )
        assertIs<ApiError.InvalidRequest>(emptyPolish.error)
        val badTemplate = assertIs<ApiResult.Failure>(
            controller.requestTemplatePreview(client, "k1", "unknown", "strict"),
        )
        assertIs<ApiError.InvalidRequest>(badTemplate.error)
        assertEquals(beforeInvalid, records.size)
        assertFalse(records.any { it.method == "PUT" })
    }

    @Test
    fun invalidTemplateCandidatesAreRejectedWithoutWriting(): Unit = runBlocking<Unit> {
        data class Case(
            val name: String,
            val response: String,
            val expectStatus: Int?,
        )

        val cases = listOf(
            Case(
                name = "applied=true",
                response = templatePreviewResponseJson(
                    originalHtml = oldHtml,
                    proposedHtml = proposedHtml,
                    applied = true,
                ),
                expectStatus = null,
            ),
            Case(
                name = "original_html mismatch",
                response = templatePreviewResponseJson(
                    originalHtml = "<b>外部改动</b>",
                    proposedHtml = proposedHtml,
                ),
                expectStatus = 409,
            ),
            Case(
                name = "revision mismatch",
                response = templatePreviewResponseJson(
                    originalHtml = oldHtml,
                    proposedHtml = proposedHtml,
                    revisionId = 9,
                ),
                expectStatus = 409,
            ),
            Case(
                name = "locked field missing in proposed html",
                response = templatePreviewResponseJson(
                    originalHtml = oldHtml,
                    proposedHtml = "<b>角色 · 动态表情包</b>\n共 8 张动态贴纸",
                ),
                expectStatus = null,
            ),
            Case(
                name = "locked total inconsistent with versions",
                response = templatePreviewResponseJson(
                    originalHtml = oldHtml,
                    proposedHtml = proposedHtml,
                    lockedFieldsJson = templateLockedFieldsJson(totalStickers = 9),
                ),
                expectStatus = null,
            ),
            Case(
                name = "unsafe pack link in locked data",
                response = templatePreviewResponseJson(
                    originalHtml = oldHtml,
                    proposedHtml = proposedHtml,
                    lockedFieldsJson = templateLockedFieldsJson(packLinks = listOf("javascript:alert(1)")),
                ),
                expectStatus = null,
            ),
            Case(
                name = "template mismatch",
                response = templatePreviewResponseJson(
                    template = "minimal",
                    originalHtml = oldHtml,
                    proposedHtml = proposedHtml,
                ),
                expectStatus = null,
            ),
        )

        cases.forEach { case ->
            val records = mutableListOf<MockHttpRequest>()
            val client = buildMockReviewClient("p1", records) { req ->
                baseGet(req) ?: when {
                    req.method == "POST" && req.path == "/api/v1/drafts/k1/template-preview" ->
                        HttpStatusCode.OK to case.response
                    else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
                }
            }
            val controller = DraftRevisionController()
            controller.switchProfile("p1")
            assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))
            val result = assertIs<ApiResult.Failure>(
                controller.requestTemplatePreview(client, "k1", "standard", "strict"),
                case.name,
            )
            if (case.expectStatus != null) {
                val error = assertIs<ApiError.Http>(result.error, case.name)
                assertEquals(case.expectStatus, error.status, case.name)
                assertTrue(controller.state.value.templateConflict.orEmpty().contains("过期"), case.name)
            } else {
                assertIs<ApiError.Protocol>(result.error, case.name)
            }
            assertNull(controller.state.value.templateCandidate, case.name)
            assertFalse(records.any { it.method == "PUT" }, case.name)
            assertEquals(1, records.count { it.path.endsWith("/template-preview") }, case.name)
        }
    }

    @Test
    fun staleTemplateCandidateOnConfirmConflictsWithoutPut(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        var detailGets = 0
        val client = buildMockReviewClient("p1", records) { req ->
            if (req.method == "GET" && req.path == "/api/v1/drafts/k1") {
                detailGets += 1
                if (detailGets <= 2) {
                    HttpStatusCode.OK to draftDetailJson(html = oldHtml, revisionId = 3)
                } else {
                    HttpStatusCode.OK to draftDetailJson(html = "<b>外部改动</b>", revisionId = 4)
                }
            } else {
                baseGet(req) ?: when {
                    req.method == "POST" && req.path == "/api/v1/drafts/k1/template-preview" ->
                        HttpStatusCode.OK to templatePreviewResponseJson(
                            originalHtml = oldHtml,
                            proposedHtml = proposedHtml,
                        )
                    else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
                }
            }
        }
        val controller = DraftRevisionController()
        controller.switchProfile("p1")
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))
        assertIs<ApiResult.Success<*>>(controller.requestTemplatePreview(client, "k1"))
        val candidate = assertNotNull(controller.state.value.templateCandidate)

        val before = records.size
        val conflict = assertIs<ApiResult.Failure>(controller.confirmTemplateRevision(client, "k1", candidate.id))
        val error = assertIs<ApiError.Http>(conflict.error)
        assertEquals(409, error.status)
        assertEquals(before + 1, records.size)
        assertFalse(records.any { it.method == "PUT" })
        assertEquals(1, records.count { it.path.endsWith("/template-preview") })
        assertNull(controller.state.value.templateCandidate)
        assertTrue(controller.state.value.templateConflict.orEmpty().contains("过期"))
    }
}
