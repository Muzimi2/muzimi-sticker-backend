package io.muzimi.studio.shared.review

import io.ktor.http.HttpStatusCode
import io.muzimi.studio.shared.contract.DraftStatus
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.review.ReviewFilter
import io.muzimi.studio.shared.review.SampleDrafts
import io.muzimi.studio.shared.review.forFilter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DraftReviewTest {

    @Test
    fun paginationFiltersMapAndSwitchAreBoundToServerQuery() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts" && req.query.contains("offset=20") ->
                    HttpStatusCode.OK to """{"items":[${draftSummaryJson(key = "remote1", status = "pending_review", stale = true, updatedAt = "t1")}],"total":45,"limit":20,"offset":20}"""
                req.method == "GET" && req.path == "/api/v1/drafts" && req.query.contains("offset=40") ->
                    HttpStatusCode.OK to """{"items":[${(40..44).joinToString(",") { draftSummaryJson(key = "remote$it") }}],"total":45,"limit":20,"offset":40}"""
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftReviewController()
        controller.switchProfile("p1")
        val filter = DraftFilter(
            status = QueueStatusFilter.PENDING,
            artist = " Haru ",
            character = "Cat",
            expiredOnly = true,
        )
        val result = controller.loadPage(client, filter, offset = 20)
        assertIs<ApiResult.Success<*>>(result)
        val firstRequest = records.single()
        assertEquals("GET", firstRequest.method)
        assertEquals("Bearer fake-token", firstRequest.authorization)
        assertEquals(
            "artist=Haru&character=Cat&status=pending_review&is_stale=true&limit=20&offset=20",
            firstRequest.query,
        )
        val state = controller.state.value
        assertEquals("remote1", state.items.single().summary.draftKey)
        assertEquals(45, state.total)
        assertEquals(2, state.pageIndex)
        assertTrue(state.hasPrevious)
        assertTrue(state.hasNext)
        assertFalse(state.loading)

        val next = controller.nextPage(client)
        assertIs<ApiResult.Success<*>>(next)
        assertTrue(records.last().query.contains("offset=40"))
        assertFalse(controller.state.value.hasNext)
        assertTrue(controller.state.value.hasPrevious)

        // Pure offline sample path remains intact and separate from server state.
        assertEquals(16, SampleDrafts.initial().size)
        assertTrue(SampleDrafts.initial().forFilter(ReviewFilter.ALL).isNotEmpty())
    }

    @Test
    fun unauthorizedLoadShows401WithoutRetry() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val client = buildMockReviewClient("p1", records) {
            HttpStatusCode.Unauthorized to """{"detail":"令牌缺失或无效"}"""
        }
        val controller = DraftReviewController()
        controller.switchProfile("p1")
        val result = controller.loadPage(client, DraftFilter(), 0)
        val failure = assertIs<ApiResult.Failure>(result)
        assertIs<ApiError.Unauthorized>(failure.error)
        assertTrue(controller.state.value.unauthorized)
        assertTrue(controller.state.value.error.orEmpty().contains("401"))
        assertEquals(1, records.size)
    }

    @Test
    fun submitAndRejectSendContractFieldsWithSingleSelectAndNoAutoRevise() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts" ->
                    HttpStatusCode.OK to """{"items":[${draftSummaryJson(key = "k1", status = "pending_review")}],"total":1,"limit":20,"offset":0}"""
                req.method == "POST" && req.path == "/api/v1/drafts/k1/submit" ->
                    HttpStatusCode.OK to """{"draft":${draftSummaryJson(key = "k1", status = "pending_review", updatedAt = "t2")},"event":${reviewEventJson(1, "k1", "submitted")}}"""
                req.method == "POST" && req.path == "/api/v1/drafts/k1/reject" ->
                    HttpStatusCode.OK to """{"draft":${draftSummaryJson(key = "k1", status = "rejected", updatedAt = "t3")},"event":${reviewEventJson(2, "k1", "rejected")},"revision":null,"job":null,"warnings":["manual follow-up"]}"""
                req.method == "POST" && req.path == "/api/v1/drafts/k2000/reject" ->
                    HttpStatusCode.OK to """{"draft":${draftSummaryJson(key = "k2000", status = "rejected")},"event":${reviewEventJson(3, "k2000", "rejected")},"revision":null,"job":null,"warnings":[]}"""
                req.method == "POST" && req.path == "/api/v1/drafts/k401/reject" ->
                    HttpStatusCode.Unauthorized to """{"detail":"令牌缺失或无效"}"""
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftReviewController()
        controller.switchProfile("p1")
        controller.loadPage(client, DraftFilter(), 0)

        val submit = controller.submitDraft(client, "k1", "请审核")
        assertIs<ApiResult.Success<*>>(submit)
        val submitReq = records.last()
        assertEquals("POST", submitReq.method)
        assertEquals("/api/v1/drafts/k1/submit", submitReq.path)
        assertEquals("请审核", submitReq.stringField("note"))
        assertEquals(DraftStatus.PENDING_REVIEW, controller.state.value.items.single().status)
        assertEquals("已提交审核", controller.state.value.notice)

        val before = records.size
        val blank = controller.rejectDraft(client, "k1", "   ", RejectScope.COPY)
        assertIs<ApiResult.Failure>(blank)
        val tooLong = controller.rejectDraft(client, "k1", "x".repeat(2001), RejectScope.COPY)
        assertIs<ApiResult.Failure>(tooLong)
        assertEquals(before, records.size)

        val rejected = controller.rejectDraft(client, "k1", "文案太生硬", RejectScope.TAGS)
        assertIs<ApiResult.Success<*>>(rejected)
        val rejectReq = records.last()
        assertEquals("/api/v1/drafts/k1/reject", rejectReq.path)
        assertEquals("文案太生硬", rejectReq.stringField("feedback"))
        assertEquals("tags", rejectReq.stringField("scope"))
        assertEquals(false, rejectReq.boolField("auto_revise"))
        assertEquals(DraftStatus.REJECTED, controller.state.value.items.single().status)
        assertTrue(controller.state.value.notice.orEmpty().contains("auto_revise", ignoreCase = true) || controller.state.value.notice.orEmpty().contains("未自动修订"))

        val maxLen = controller.rejectDraft(client, "k2000", "y".repeat(2000), RejectScope.FULL)
        assertIs<ApiResult.Success<*>>(maxLen)
        assertEquals(2000, records.last().stringField("feedback")?.length)
        assertEquals("full", records.last().stringField("scope"))
        assertEquals(false, records.last().boolField("auto_revise"))

        val serverBefore = records.size
        val denied = assertIs<ApiResult.Failure>(
            controller.rejectDraft(client, "k401", "反馈", RejectScope.COPY),
        )
        assertIs<ApiError.Unauthorized>(denied.error)
        assertTrue(controller.state.value.unauthorized)
        assertTrue(controller.state.value.error.orEmpty().contains("401"))
        assertEquals(serverBefore + 1, records.size)
    }

    @Test
    fun doubleClickRejectIsSingleFlight() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = buildMockReviewClient("p1", records) { req ->
            if (req.method == "POST" && req.path == "/api/v1/drafts/k1/reject") {
                started.complete(Unit)
                release.await()
                HttpStatusCode.OK to """{"draft":${draftSummaryJson(key = "k1", status = "rejected")},"event":${reviewEventJson(1, "k1", "rejected")}}"""
            } else {
                HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftReviewController()
        controller.switchProfile("p1")
        val first = async(Dispatchers.Default) {
            controller.rejectDraft(client, "k1", "反馈", RejectScope.COPY)
        }
        withTimeout(5_000) { started.await() }
        val second = assertIs<ApiResult.Failure>(
            withTimeout(2_000) {
                controller.rejectDraft(client, "k1", "反馈", RejectScope.COPY)
            },
        )
        assertIs<ApiError.InvalidRequest>(second.error)
        release.complete(Unit)
        val firstResult = withTimeout(5_000) { first.await() }
        assertIs<ApiResult.Success<*>>(firstResult)
        assertEquals(1, records.count { it.path.endsWith("/reject") })
    }

    @Test
    fun copyPutValidatesSafeHtmlAndSurfaces409And401(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "PUT" && req.path == "/api/v1/drafts/k1/copy" ->
                    HttpStatusCode.OK to """{"draft":${draftSummaryJson(key = "k1", updatedAt = "t4")},"revision":${revisionJson()},"event":${reviewEventJson(4, "k1", "copy_edited")},"warnings":[]}"""
                req.method == "PUT" && req.path == "/api/v1/drafts/k409/copy" ->
                    HttpStatusCode.Conflict to """{"detail":"Draft changed concurrently"}"""
                req.method == "PUT" && req.path == "/api/v1/drafts/k401/copy" ->
                    HttpStatusCode.Unauthorized to """{"detail":"令牌缺失或无效"}"""
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftReviewController()
        controller.switchProfile("p1")
        val unsafe = assertIs<ApiResult.Failure>(
            controller.updateDraftCopy(client, "k1", "<script>alert(1)</script>", "bad"),
        )
        assertIs<ApiError.InvalidRequest>(unsafe.error)
        val unbalanced = assertIs<ApiResult.Failure>(
            controller.updateDraftCopy(client, "k1", "<b>未闭合", "bad"),
        )
        assertIs<ApiError.InvalidRequest>(unbalanced.error)
        assertTrue(records.isEmpty())

        val html = "<b>标题</b> <a href=\"https://t.me/muzimi2\">频道</a>"
        val ok = controller.updateDraftCopy(client, "k1", html, "调整标题")
        assertIs<ApiResult.Success<*>>(ok)
        val req = records.last()
        assertEquals("PUT", req.method)
        assertEquals(html, req.stringField("telegram_html"))
        assertEquals("调整标题", req.stringField("note"))
        assertEquals("文案已保存", controller.state.value.notice)

        val countBeforeConflict = records.size
        val conflict = assertIs<ApiResult.Failure>(
            controller.updateDraftCopy(client, "k409", "<b>ok</b>", ""),
        )
        val http = assertIs<ApiError.Http>(conflict.error)
        assertEquals(409, http.status)
        assertTrue(controller.state.value.error.orEmpty().contains("409"))
        assertEquals(countBeforeConflict + 1, records.size)

        val denied = assertIs<ApiResult.Failure>(
            controller.updateDraftCopy(client, "k401", "<b>ok</b>", ""),
        )
        assertIs<ApiError.Unauthorized>(denied.error)
    }

    @Test
    fun switchingProfileDiscardsLateResponse() = runBlocking {
        val records = mutableListOf<MockHttpRequest>()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = buildMockReviewClient("pA", records) {
            started.complete(Unit)
            release.await()
            HttpStatusCode.OK to """{"items":[${draftSummaryJson(key = "late")}],"total":1,"limit":20,"offset":0}"""
        }
        val controller = DraftReviewController()
        controller.switchProfile("pA")
        val job = async(Dispatchers.Default) {
            controller.loadPage(client, DraftFilter(), 0)
        }
        withTimeout(5_000) { started.await() }
        controller.switchProfile("pB")
        release.complete(Unit)
        val result = assertIs<ApiResult.Failure>(withTimeout(5_000) { job.await() })
        assertIs<ApiError.InvalidRequest>(result.error)
        assertEquals("pB", controller.state.value.profileId)
        assertTrue(controller.state.value.items.isEmpty())
    }
}
