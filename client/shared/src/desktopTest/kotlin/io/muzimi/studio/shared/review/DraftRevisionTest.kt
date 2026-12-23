package io.muzimi.studio.shared.review

import io.ktor.http.HttpStatusCode
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DraftRevisionTest {

    @Test
    fun aiPreviewThenConfirmRechecksAndPutsSeenHtmlInOrder(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val oldHtml = "<b>旧标题</b>\n第二行"
        val newHtml = "<b>新标题</b>\n第二行\n新增行"
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" ->
                    HttpStatusCode.OK to draftDetailJson(key = "k1", html = oldHtml, revisionId = 3)
                req.method == "GET" && req.path == "/api/v1/drafts/k1/revisions" ->
                    HttpStatusCode.OK to revisionsResponseJson(revisionJson(3, html = oldHtml))
                req.method == "GET" && req.path == "/api/v1/drafts/k1/events" ->
                    HttpStatusCode.OK to eventsResponseJson(reviewEventJson(1, "k1", "submitted"))
                req.method == "POST" && req.path == "/api/v1/drafts/k1/revise-copy" ->
                    HttpStatusCode.OK to aiReviseResponseJson(
                        originalHtml = oldHtml,
                        proposedHtml = newHtml,
                        diffSummary = "change title",
                    )
                req.method == "PUT" && req.path == "/api/v1/drafts/k1/copy" ->
                    HttpStatusCode.OK to copyUpdateResponseJson(html = newHtml)
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftRevisionController()
        controller.switchProfile("p1")
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))

        val beforePreview = records.size
        val preview = controller.requestAiRevision(client, "k1", "更活泼一点")
        assertIs<ApiResult.Success<*>>(preview)
        val previewRequests = records.subList(beforePreview, records.size)
        assertEquals(listOf("GET", "POST"), previewRequests.map { it.method })
        assertEquals("/api/v1/drafts/k1", previewRequests[0].path)
        assertEquals("/api/v1/drafts/k1/revise-copy", previewRequests[1].path)
        assertEquals(false, previewRequests[1].boolField("apply"))
        assertEquals("更活泼一点", previewRequests[1].stringField("feedback"))
        val candidate = assertNotNull(controller.state.value.candidate)
        assertEquals(3, candidate.baselineRevisionId)
        assertEquals(oldHtml, candidate.originalHtml)
        assertEquals(newHtml, candidate.proposedHtml)
        assertEquals(1, candidate.lines.count { it.kind == DiffLineKind.REMOVED && it.text == "<b>旧标题</b>" })
        assertEquals(1, candidate.lines.count { it.kind == DiffLineKind.ADDED && it.text == "新增行" })
        assertTrue(candidate.lines.any { it.kind == DiffLineKind.SAME && it.text == "第二行" })

        val beforeConfirm = records.size
        val wrongId = assertIs<ApiResult.Failure>(controller.confirmAiRevision(client, "k1", candidate.id + 99))
        assertIs<ApiError.InvalidRequest>(wrongId.error)
        assertEquals(beforeConfirm, records.size)

        val confirmed = controller.confirmAiRevision(client, "k1", candidate.id)
        assertIs<ApiResult.Success<*>>(confirmed)
        val confirmRequests = records.subList(beforeConfirm, records.size)
        assertEquals(listOf("GET", "PUT"), confirmRequests.map { it.method })
        assertEquals("/api/v1/drafts/k1", confirmRequests[0].path)
        assertEquals("/api/v1/drafts/k1/copy", confirmRequests[1].path)
        assertEquals(newHtml, confirmRequests[1].stringField("telegram_html"))
        assertEquals(1, records.count { it.path.endsWith("/revise-copy") })
        assertEquals(newHtml, controller.state.value.detail?.telegramHtml)
        assertEquals(4, controller.state.value.detail?.draft?.currentRevisionId)
        assertNull(controller.state.value.candidate)

        val afterConfirm = records.size
        val repeat = assertIs<ApiResult.Failure>(controller.confirmAiRevision(client, "k1", candidate.id))
        assertIs<ApiError.InvalidRequest>(repeat.error)
        assertEquals(afterConfirm, records.size)
    }

    @Test
    fun staleCandidateOnConfirmConflictDoesNotPut(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val oldHtml = "<b>旧</b>\n正文"
        val proposedHtml = "<b>候选</b>\n正文"
        var detailGets = 0
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" -> {
                    detailGets += 1
                    if (detailGets <= 2) {
                        HttpStatusCode.OK to draftDetailJson(html = oldHtml, revisionId = 3)
                    } else {
                        HttpStatusCode.OK to draftDetailJson(html = "<b>外部改动</b>\n正文", revisionId = 4)
                    }
                }
                req.method == "GET" && req.path == "/api/v1/drafts/k1/revisions" ->
                    HttpStatusCode.OK to revisionsResponseJson()
                req.method == "GET" && req.path == "/api/v1/drafts/k1/events" ->
                    HttpStatusCode.OK to eventsResponseJson()
                req.method == "POST" && req.path == "/api/v1/drafts/k1/revise-copy" ->
                    HttpStatusCode.OK to aiReviseResponseJson(originalHtml = oldHtml, proposedHtml = proposedHtml)
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftRevisionController()
        controller.switchProfile("p1")
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))
        assertIs<ApiResult.Success<*>>(controller.requestAiRevision(client, "k1", "改写"))
        val candidate = assertNotNull(controller.state.value.candidate)

        val before = records.size
        val conflict = assertIs<ApiResult.Failure>(controller.confirmAiRevision(client, "k1", candidate.id))
        val error = assertIs<ApiError.Http>(conflict.error)
        assertEquals(409, error.status)
        assertEquals(before + 1, records.size)
        assertFalse(records.any { it.method == "PUT" })
        assertEquals(1, records.count { it.path.endsWith("/revise-copy") })
        assertNull(controller.state.value.candidate)
        assertTrue(controller.state.value.candidateConflict.orEmpty().contains("过期"))
    }

    @Test
    fun switchingProfileDiscardsLatePreviewAndNeverCallsReviseAfterSwitch(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val oldHtml = "<b>旧</b>"
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var detailGets = 0
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" -> {
                    detailGets += 1
                    if (detailGets == 2) {
                        started.complete(Unit)
                        release.await()
                    }
                    HttpStatusCode.OK to draftDetailJson(html = oldHtml, revisionId = 3)
                }
                req.method == "GET" && req.path == "/api/v1/drafts/k1/revisions" ->
                    HttpStatusCode.OK to revisionsResponseJson()
                req.method == "GET" && req.path == "/api/v1/drafts/k1/events" ->
                    HttpStatusCode.OK to eventsResponseJson()
                req.method == "POST" && req.path == "/api/v1/drafts/k1/revise-copy" ->
                    HttpStatusCode.OK to aiReviseResponseJson(originalHtml = oldHtml, proposedHtml = "<b>新</b>")
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftRevisionController()
        controller.switchProfile("p1")
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))
        val pending = async(Dispatchers.Default) {
            controller.requestAiRevision(client, "k1", "反馈")
        }
        withTimeout(5_000) { started.await() }
        controller.switchProfile("p2")
        release.complete(Unit)
        val result = withTimeout(5_000) { pending.await() }
        assertIs<ApiResult.Failure>(result)
        assertEquals("p2", controller.state.value.profileId)
        assertNull(controller.state.value.candidate)
        assertEquals(0, records.count { it.path.endsWith("/revise-copy") })
    }

    @Test
    fun expiredCandidateIsClearedWhenDetailRefreshes(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val oldHtml = "<b>旧</b>"
        var changed = false
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" ->
                    HttpStatusCode.OK to if (changed) {
                        draftDetailJson(html = "<b>新原文</b>", revisionId = 4)
                    } else {
                        draftDetailJson(html = oldHtml, revisionId = 3)
                    }
                req.method == "GET" && req.path == "/api/v1/drafts/k1/revisions" ->
                    HttpStatusCode.OK to revisionsResponseJson()
                req.method == "GET" && req.path == "/api/v1/drafts/k1/events" ->
                    HttpStatusCode.OK to eventsResponseJson()
                req.method == "POST" && req.path == "/api/v1/drafts/k1/revise-copy" ->
                    HttpStatusCode.OK to aiReviseResponseJson(originalHtml = oldHtml, proposedHtml = "<b>候选</b>")
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftRevisionController()
        controller.switchProfile("p1")
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))
        assertIs<ApiResult.Success<*>>(controller.requestAiRevision(client, "k1", "反馈"))
        assertNotNull(controller.state.value.candidate)
        changed = true
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))
        assertNull(controller.state.value.candidate)
        assertTrue(controller.state.value.candidateConflict.orEmpty().contains("过期"))
    }

    @Test
    fun switchingDraftResetsCandidateAndServerPreviewSelection(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val oldHtml = "<b>旧</b>"
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" ->
                    HttpStatusCode.OK to draftDetailJson(
                        key = "k1",
                        html = oldHtml,
                        previewConfigJson = """{"max_tiles":20,"fps":15,"duration_s":3.0,"pinned_item_keys":["a"],"excluded_item_keys":[],"with_animated":true}""",
                    )
                req.method == "GET" && req.path == "/api/v1/drafts/k2" ->
                    HttpStatusCode.OK to draftDetailJson(
                        key = "k2",
                        html = "<b>二</b>",
                        revisionId = 5,
                        previewConfigJson = """{"max_tiles":20,"fps":15,"duration_s":3.0,"pinned_item_keys":["b"],"excluded_item_keys":[],"with_animated":true}""",
                    )
                req.method == "GET" && req.path.endsWith("/revisions") ->
                    HttpStatusCode.OK to revisionsResponseJson()
                req.method == "GET" && req.path.endsWith("/events") ->
                    HttpStatusCode.OK to eventsResponseJson()
                req.method == "POST" && req.path == "/api/v1/drafts/k1/revise-copy" ->
                    HttpStatusCode.OK to aiReviseResponseJson(originalHtml = oldHtml, proposedHtml = "<b>候选</b>")
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftRevisionController()
        controller.switchProfile("p1")
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))
        assertIs<ApiResult.Success<*>>(controller.requestAiRevision(client, "k1", "反馈"))
        val candidate = assertNotNull(controller.state.value.candidate)
        assertEquals(listOf("a"), controller.state.value.previewSelection.pinned)

        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k2"))
        assertEquals("k2", controller.state.value.draftKey)
        assertNull(controller.state.value.candidate)
        assertEquals(listOf("b"), controller.state.value.previewSelection.pinned)
        val before = records.size
        val staleConfirm = assertIs<ApiResult.Failure>(controller.confirmAiRevision(client, "k2", candidate.id))
        assertIs<ApiError.InvalidRequest>(staleConfirm.error)
        assertEquals(before, records.size)
        assertEquals(1, records.count { it.path.endsWith("/revise-copy") })
    }

    @Test
    fun historySortedNewestFirstAndRestoreUpdatesDraftAndSurfacesFailure(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        var restoreStatus = HttpStatusCode.OK
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" ->
                    HttpStatusCode.OK to draftDetailJson(key = "k1", html = "<b>当前</b>", revisionId = 5)
                req.method == "GET" && req.path == "/api/v1/drafts/k1/revisions" ->
                    HttpStatusCode.OK to revisionsResponseJson(
                        revisionJson(2, html = "<b>二</b>", revisionNo = 2),
                        revisionJson(5, html = "<b>五</b>", revisionNo = 5),
                        revisionJson(3, html = "<b>三</b>", revisionNo = 3),
                    )
                req.method == "GET" && req.path == "/api/v1/drafts/k1/events" ->
                    HttpStatusCode.OK to eventsResponseJson(
                        reviewEventJson(10, "k1", "submitted"),
                        reviewEventJson(30, "k1", "copy_edited"),
                        reviewEventJson(20, "k1", "rejected"),
                    )
                req.method == "POST" && req.path == "/api/v1/drafts/k1/revisions/3/restore" ->
                    if (restoreStatus == HttpStatusCode.OK) {
                        HttpStatusCode.OK to restoreResponseJson(
                            revisionId = 6,
                            revisionNo = 6,
                            sourceRevisionId = 3,
                            html = "<b>回滚</b>",
                        )
                    } else {
                        restoreStatus to """{"detail":"Revision 3 not found"}"""
                    }
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftRevisionController()
        controller.switchProfile("p1")
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))
        assertEquals(listOf(5, 3, 2), controller.state.value.revisions.map { it.revisionNo })
        assertEquals(listOf(30, 20, 10), controller.state.value.events.map { it.eventId })

        val restored = controller.restoreRevision(client, "k1", 3)
        assertIs<ApiResult.Success<*>>(restored)
        val restoreReq = records.last()
        assertEquals("POST", restoreReq.method)
        assertEquals("/api/v1/drafts/k1/revisions/3/restore", restoreReq.path)
        assertEquals("<b>回滚</b>", controller.state.value.detail?.telegramHtml)
        assertEquals(6, controller.state.value.revisions.first().revisionNo)
        assertEquals(listOf(6, 5, 3, 2), controller.state.value.revisions.map { it.revisionNo })
        assertEquals(listOf(30, 26, 20, 10), controller.state.value.events.map { it.eventId })

        restoreStatus = HttpStatusCode.NotFound
        val before = records.size
        val failed = assertIs<ApiResult.Failure>(controller.restoreRevision(client, "k1", 99))
        val error = assertIs<ApiError.Http>(failed.error)
        assertEquals(404, error.status)
        assertEquals(before + 1, records.size)
        assertEquals("<b>回滚</b>", controller.state.value.detail?.telegramHtml)
        assertTrue(controller.state.value.error.orEmpty().contains("404"))
    }

    @Test
    fun previewSelectionIsMutuallyExclusiveCappedAtTwentyAndUsesRealStickers(): Unit = runBlocking<Unit> {
        var selection = PreviewSelection()
        for (i in 1..21) {
            selection = selection.togglePin("k$i")
        }
        assertEquals(20, selection.pinned.size)
        assertEquals(20, selection.normalized().pinned.size)
        selection = selection.toggleExclude("k1")
        assertFalse("k1" in selection.pinned)
        assertTrue("k1" in selection.excluded)
        selection = selection.togglePin("k1")
        assertTrue("k1" in selection.pinned)
        assertFalse("k1" in selection.excluded)
        assertEquals(20, selection.pinned.size)

        val records = mutableListOf<MockHttpRequest>()
        val linkedPack = """{"pack_name":"pack1","pack_title":"包一","pack_url":"","status":"planned","sticker_count":3}"""
        val previewConfig = """{"max_tiles":20,"fps":12,"duration_s":2.5,"pinned_item_keys":["a"],"excluded_item_keys":["b"],"with_animated":true}"""
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" ->
                    HttpStatusCode.OK to draftDetailJson(
                        key = "k1",
                        previewConfigJson = previewConfig,
                        linkedPacks = listOf(linkedPack),
                    )
                req.method == "GET" && req.path == "/api/v1/drafts/k1/revisions" ->
                    HttpStatusCode.OK to revisionsResponseJson()
                req.method == "GET" && req.path == "/api/v1/drafts/k1/events" ->
                    HttpStatusCode.OK to eventsResponseJson()
                req.method == "GET" && req.path == "/api/v1/packs/pack1" ->
                    HttpStatusCode.OK to packDetailJson(
                        packId = "pack1",
                        items = listOf(
                            packItemJson("a", "/api/v1/media/stickers/1?kind=webm", emoji = "😀"),
                            packItemJson("b"),
                            packItemJson("hidden", excluded = true),
                        ),
                    )
                req.method == "POST" && req.path == "/api/v1/drafts/k1/rebuild-preview" ->
                    HttpStatusCode.Accepted to jobAcceptedJson()
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftRevisionController()
        controller.switchProfile("p1")
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))
        assertEquals(listOf("a"), controller.state.value.previewSelection.pinned)
        assertEquals(listOf("b"), controller.state.value.previewSelection.excluded)

        val loaded = controller.loadPreviewItems(client, "k1")
        assertIs<ApiResult.Success<*>>(loaded)
        assertEquals(listOf("a", "b"), controller.state.value.previewItems.map { it.itemKey })
        assertEquals("😀", controller.state.value.previewItems.first().label)
        assertFalse(controller.togglePreviewPin("ghost"))
        assertEquals(listOf("a"), controller.state.value.previewSelection.pinned)

        assertTrue(controller.togglePreviewExclude("a"))
        assertEquals(emptyList<String>(), controller.state.value.previewSelection.pinned)
        assertEquals(listOf("b", "a"), controller.state.value.previewSelection.excluded)
        assertTrue(controller.togglePreviewPin("a"))
        assertEquals(listOf("a"), controller.state.value.previewSelection.pinned)
        assertEquals(listOf("b"), controller.state.value.previewSelection.excluded)

        val rebuild = controller.rebuildPreview(client, "k1")
        assertIs<ApiResult.Success<*>>(rebuild)
        val rebuildReq = records.last()
        assertEquals("POST", rebuildReq.method)
        assertEquals("/api/v1/drafts/k1/rebuild-preview", rebuildReq.path)
        assertEquals(listOf("a"), rebuildReq.stringListField("pinned_item_keys"))
        assertEquals(listOf("b"), rebuildReq.stringListField("excluded_item_keys"))
        assertEquals(20, rebuildReq.intField("max_tiles"))
        assertEquals(12, rebuildReq.intField("fps"))
        assertEquals(true, rebuildReq.boolField("with_animated"))
        assertEquals("job-rebuild-1", controller.state.value.rebuildJob?.jobId)
        assertEquals("queued", controller.state.value.rebuildJob?.status)

        val postCount = records.size
        val duplicate = assertIs<ApiResult.Failure>(controller.rebuildPreview(client, "k1"))
        assertIs<ApiError.InvalidRequest>(duplicate.error)
        assertEquals(postCount, records.size)

        controller.updateRebuildJobStatus("job-rebuild-1", "succeeded")
        assertEquals("succeeded", controller.state.value.rebuildJob?.status)
        assertTrue(controller.state.value.notice.orEmpty().contains("完成"))
    }

    @Test
    fun aiAndPutFailuresDoNotRetryAndDuplicateConfirmIsSingleFlight(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val oldHtml = "<b>旧</b>"
        val proposed = "<b>候选</b>"
        var reviseStatus = HttpStatusCode.Unauthorized
        var getCount = 0
        val recheckStarted = CompletableDeferred<Unit>()
        val recheckRelease = CompletableDeferred<Unit>()
        var suspendRecheck = false
        var putStatus = HttpStatusCode.OK
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" -> {
                    getCount += 1
                    if (suspendRecheck) {
                        recheckStarted.complete(Unit)
                        recheckRelease.await()
                    }
                    HttpStatusCode.OK to draftDetailJson(html = oldHtml, revisionId = 3)
                }
                req.method == "GET" && req.path == "/api/v1/drafts/k1/revisions" ->
                    HttpStatusCode.OK to revisionsResponseJson()
                req.method == "GET" && req.path == "/api/v1/drafts/k1/events" ->
                    HttpStatusCode.OK to eventsResponseJson()
                req.method == "POST" && req.path == "/api/v1/drafts/k1/revise-copy" ->
                    if (reviseStatus == HttpStatusCode.OK) {
                        HttpStatusCode.OK to aiReviseResponseJson(originalHtml = oldHtml, proposedHtml = proposed)
                    } else {
                        reviseStatus to """{"detail":"令牌缺失或无效"}"""
                    }
                req.method == "PUT" && req.path == "/api/v1/drafts/k1/copy" ->
                    if (putStatus == HttpStatusCode.OK) {
                        HttpStatusCode.OK to copyUpdateResponseJson(html = proposed)
                    } else {
                        putStatus to """{"detail":"server failed"}"""
                    }
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftRevisionController()
        controller.switchProfile("p1")
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))
        val denied = assertIs<ApiResult.Failure>(controller.requestAiRevision(client, "k1", "反馈"))
        assertIs<ApiError.Unauthorized>(denied.error)
        assertTrue(controller.state.value.unauthorized)
        assertNull(controller.state.value.candidate)
        assertEquals(1, records.count { it.path.endsWith("/revise-copy") })
        assertFalse(records.any { it.method == "PUT" })

        reviseStatus = HttpStatusCode.OK
        suspendRecheck = false
        assertIs<ApiResult.Success<*>>(controller.requestAiRevision(client, "k1", "反馈"))
        assertEquals(2, records.count { it.path.endsWith("/revise-copy") })
        val candidate = assertNotNull(controller.state.value.candidate)
        suspendRecheck = true
        val first = async(Dispatchers.Default) {
            controller.confirmAiRevision(client, "k1", candidate.id)
        }
        withTimeout(5_000) { recheckStarted.await() }
        val second = assertIs<ApiResult.Failure>(
            withTimeout(2_000) { controller.confirmAiRevision(client, "k1", candidate.id) },
        )
        assertIs<ApiError.InvalidRequest>(second.error)
        recheckRelease.complete(Unit)
        val firstResult = withTimeout(5_000) { first.await() }
        assertIs<ApiResult.Success<*>>(firstResult)
        assertEquals(1, records.count { it.method == "PUT" })

        putStatus = HttpStatusCode.InternalServerError
        suspendRecheck = false
        assertIs<ApiResult.Success<*>>(controller.requestAiRevision(client, "k1", "再试"))
        assertEquals(3, records.count { it.path.endsWith("/revise-copy") })
        val secondCandidate = assertNotNull(controller.state.value.candidate)
        val putFailure = assertIs<ApiResult.Failure>(
            controller.confirmAiRevision(client, "k1", secondCandidate.id),
        )
        val http = assertIs<ApiError.Http>(putFailure.error)
        assertEquals(500, http.status)
        assertEquals(2, records.count { it.method == "PUT" })
        assertEquals(3, records.count { it.path.endsWith("/revise-copy") })
        assertNull(controller.state.value.candidate)
    }

    @Test
    fun appliedTrueResponseAndPackLoadFailureAreRejected(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val oldHtml = "<b>旧</b>"
        val client = buildMockReviewClient("p1", records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/drafts/k1" ->
                    HttpStatusCode.OK to draftDetailJson(
                        key = "k1",
                        html = oldHtml,
                        linkedPacks = listOf("""{"pack_name":"missing","pack_title":"缺失","pack_url":"","status":"planned","sticker_count":1}"""),
                    )
                req.method == "GET" && req.path == "/api/v1/drafts/k1/revisions" ->
                    HttpStatusCode.OK to revisionsResponseJson()
                req.method == "GET" && req.path == "/api/v1/drafts/k1/events" ->
                    HttpStatusCode.OK to eventsResponseJson()
                req.method == "POST" && req.path == "/api/v1/drafts/k1/revise-copy" ->
                    HttpStatusCode.OK to aiReviseResponseJson(
                        originalHtml = oldHtml,
                        proposedHtml = "<b>候选</b>",
                        applied = true,
                    )
                req.method == "GET" && req.path == "/api/v1/packs/missing" ->
                    HttpStatusCode.NotFound to """{"detail":"Pack 'missing' not found."}"""
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = DraftRevisionController()
        controller.switchProfile("p1")
        assertIs<ApiResult.Success<*>>(controller.openDraft(client, "k1"))
        val rejected = assertIs<ApiResult.Failure>(controller.requestAiRevision(client, "k1", "反馈"))
        assertIs<ApiError.Protocol>(rejected.error)
        assertNull(controller.state.value.candidate)
        assertFalse(records.any { it.method == "PUT" })

        val packFailure = assertIs<ApiResult.Failure>(controller.loadPreviewItems(client, "k1"))
        val err = assertIs<ApiError.Http>(packFailure.error)
        assertEquals(404, err.status)
        assertTrue(controller.state.value.previewItems.isEmpty())
        assertTrue(controller.state.value.previewItemsError.orEmpty().contains("404"))
    }
}
