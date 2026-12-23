package io.muzimi.studio.shared.pack

import io.ktor.http.HttpStatusCode
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.PackCsvQuery
import io.muzimi.studio.shared.review.MockHttpRequest
import io.muzimi.studio.shared.review.TestJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PackEditorTest {

    private fun listString(obj: JsonObject, key: String): List<String> =
        obj[key]?.jsonArray?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

    @Test
    fun catalogShowsPlannedSyncedAndUnknownStatuses(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val listed = packListJson(
            packSummaryJson(packId = "p1", title = "规划包", status = "planned"),
            packSummaryJson(packId = "p2", title = "同步包", status = "synced"),
            packSummaryJson(packId = "p3", title = "未来包", status = "mystery"),
        )
        val client = buildMockPackClient(records = records) { req ->
            if (req.method == "GET" && req.path == "/api/v1/packs") {
                HttpStatusCode.OK to listed
            } else {
                HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val catalog = PackCatalogController()
        catalog.updateClient(client)
        val state = catalog.refresh()
        assertEquals(3, state.packs.size)
        assertEquals(PackLifecycle.PLANNED, packLifecycle(state.packs[0].status))
        assertEquals(PackLifecycle.SYNCED, packLifecycle(state.packs[1].status))
        assertEquals(PackLifecycle.UNKNOWN, packLifecycle(state.packs[2].status))
        assertTrue(packStatusLabel("planned").contains("planned"))
        assertTrue(packStatusLabel("synced").contains("synced"))
        assertTrue(packStatusLabel("mystery").contains("未知"))
        assertEquals("/api/v1/packs", records.single().path)
        assertEquals("Bearer fake-token", records.single().authorization)
        catalog.updateClient(null)
        assertTrue(catalog.state.value.packs.isEmpty())
    }

    @Test
    fun batchEditorSavesTitleCoverOrderTagsAndReportsStaleDrafts(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val detail = packDetailJson(
            packId = "pack1",
            title = "旧标题",
            coverItemKey = "a",
            items = listOf(
                packItemJson("a", order = 0),
                packItemJson("b", order = 1),
            ),
        )
        val patchResponse = packPatchResponseJson(
            title = "新标题",
            updatedCount = 2,
            staleDraftKeys = listOf("draft_pack1"),
        )
        val client = buildMockPackClient(records = records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/packs/pack1" ->
                    HttpStatusCode.OK to detail
                req.method == "PATCH" && req.path == "/api/v1/packs/pack1/items" ->
                    HttpStatusCode.OK to patchResponse
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val editor = PackEditor(client, "pack1")
        editor.load()
        editor.editTitle("新标题")
        editor.setCoverItemKey("b")
        editor.moveItem("b", -1)
        editor.updateEmojiRaw("a", "😀, 🥰")
        editor.updateKeywordsRaw("a", "cat dog")
        editor.setExcluded("a", true)
        val saved = editor.saveBatch()

        assertFalse(saved.dirty)
        assertEquals(listOf("draft_pack1"), saved.staleDraftKeys)
        assertNotNull(saved.notice)
        assertTrue(saved.notice!!.contains("draft_pack1"))
        assertEquals("b", saved.coverItemKey)
        val patch = records.single { it.method == "PATCH" }
        assertEquals("/api/v1/packs/pack1/items", patch.path)
        assertEquals("Bearer fake-token", patch.authorization)
        val body = patch.jsonBody!!
        assertEquals("新标题", body["title"]?.jsonPrimitive?.contentOrNull)
        assertEquals("b", body["cover_item_key"]?.jsonPrimitive?.contentOrNull)
        val items = body["items"]?.jsonArray ?: error("missing items")
        assertEquals(2, items.size)
        val first = items[0].jsonObject
        val second = items[1].jsonObject
        assertEquals("b", first["item_key"]?.jsonPrimitive?.contentOrNull)
        assertEquals(0, first["order"]?.jsonPrimitive?.contentOrNull?.toInt())
        assertEquals("a", second["item_key"]?.jsonPrimitive?.contentOrNull)
        assertEquals(1, second["order"]?.jsonPrimitive?.contentOrNull?.toInt())
        assertEquals(listOf("😀", "🥰"), listString(second, "emoji_list"))
        assertEquals(listOf("cat", "dog"), listString(second, "keywords"))
        assertEquals("true", second["excluded"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun invalidTagsBlockBatchAndSingleTagRequests(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val detail = packDetailJson(
            packId = "pack1",
            items = listOf(packItemJson("a", order = 0)),
        )
        val client = buildMockPackClient(records = records) { req ->
            if (req.method == "GET" && req.path == "/api/v1/packs/pack1") {
                HttpStatusCode.OK to detail
            } else {
                HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val editor = PackEditor(client, "pack1")
        editor.load()
        editor.updateEmoji("a", emptyList())
        val batch = editor.saveBatch()
        assertNotNull(batch.error)
        val single = editor.saveStickerTags("a")
        assertNotNull(single.error)
        assertTrue(records.none { it.method == "PATCH" })
    }

    @Test
    fun singleStickerTagsAreSeparateFromCoverAndPackBatch(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val detail = packDetailJson(
            packId = "pack1",
            coverItemKey = "a",
            items = listOf(
                packItemJson("a", order = 0),
                packItemJson("b", order = 1),
            ),
        )
        val tagResponse = stickerTagResponseJson(
            itemKey = "a",
            emoji = listOf("😎"),
            keywords = listOf("tag"),
            staleDraftKeys = listOf("draft_a"),
        )
        val patchResponse = packPatchResponseJson(
            title = "新标题",
            updatedCount = 2,
            staleDraftKeys = listOf("draft_a"),
        )
        val client = buildMockPackClient(records = records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/packs/pack1" ->
                    HttpStatusCode.OK to detail
                req.method == "PATCH" && req.path == "/api/v1/stickers/a/tags" ->
                    HttpStatusCode.OK to tagResponse
                req.method == "PATCH" && req.path == "/api/v1/packs/pack1/items" ->
                    HttpStatusCode.OK to patchResponse
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val editor = PackEditor(client, "pack1")
        editor.load()
        editor.setCoverItemKey("b")
        editor.editTitle("新标题")
        editor.updateEmoji("a", listOf("😎"))
        editor.updateKeywords("a", listOf("tag"))
        val tagged = editor.saveStickerTags("a")

        assertEquals("b", tagged.coverItemKey)
        assertEquals(listOf("draft_a"), tagged.staleDraftKeys)
        assertTrue(tagged.notice!!.contains("draft_a"))
        val tagPatch = records.single { it.path == "/api/v1/stickers/a/tags" }
        val tagBody = tagPatch.jsonBody!!
        assertTrue("title" !in tagBody)
        assertTrue("cover_item_key" !in tagBody)
        val items = tagBody["items"] as? JsonArray
        assertEquals(null, items)
        assertEquals(listOf("😎"), listString(tagBody, "emoji_list"))
        assertEquals(listOf("tag"), listString(tagBody, "keywords"))
        assertTrue(records.none { it.path == "/api/v1/packs/pack1/items" })

        val batch = editor.saveBatch()
        assertEquals("b", batch.coverItemKey)
        val packPatch = records.single { it.path == "/api/v1/packs/pack1/items" }
        assertEquals("b", packPatch.jsonBody!!["cover_item_key"]?.jsonPrimitive?.contentOrNull)
        assertEquals("a", packPatch.jsonBody!!["items"]!!.jsonArray[0].jsonObject["item_key"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun csvDownloadReturnsRawTextToUserChosenSaverInput(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val csv = "title,short_name,status\n测试包,pack_by_bot,planned\n"
        val client = buildMockPackClient(records = records) { req ->
            if (req.method == "GET" && req.path == "/api/v1/packs/export/csv") {
                HttpStatusCode.OK to csv
            } else {
                HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val result = client.downloadPackCsv(PackCsvQuery(artist = "画师"))
        val content = (result as? ApiResult.Success)?.value
        assertEquals(csv, content)
        val record = records.single()
        assertEquals("GET", record.method)
        assertEquals("/api/v1/packs/export/csv", record.path)
        assertTrue(record.query.contains("artist="))
        assertEquals("Bearer fake-token", record.authorization)
        assertTrue(TestJson.parseToJsonElement("{}") is JsonObject)
    }
}
