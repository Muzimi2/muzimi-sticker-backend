package io.muzimi.studio.shared.pack

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.muzimi.studio.shared.api.generated.PackDetailResponse
import io.muzimi.studio.shared.api.generated.PackItemsPatchRequest
import io.muzimi.studio.shared.api.generated.PackItemsPatchResponse
import io.muzimi.studio.shared.api.generated.PackListResponse
import io.muzimi.studio.shared.api.generated.PackSyncRequest
import io.muzimi.studio.shared.api.generated.PackSyncResponse
import io.muzimi.studio.shared.api.generated.StickerListResponse
import io.muzimi.studio.shared.api.generated.StickerTagPatchRequest
import io.muzimi.studio.shared.api.generated.StickerTagPatchResponse
import io.muzimi.studio.shared.net.ApiBaseUrl
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.MuzimiApiClient
import io.muzimi.studio.shared.net.PackCsvQuery
import io.muzimi.studio.shared.net.PackQuery
import io.muzimi.studio.shared.net.StickerQuery
import io.muzimi.studio.shared.net.configureApiClient
import io.muzimi.studio.shared.review.MockHttpRequest
import kotlinx.serialization.json.JsonPrimitive

class ApiBackedPackClient(
    override val profileId: String,
    private val api: MuzimiApiClient,
) : PackClient {
    override suspend fun listPacks(query: PackQuery): ApiResult<PackListResponse> = api.listPacks(query)
    override suspend fun getPackDetail(packId: String): ApiResult<PackDetailResponse> = api.getPackDetail(packId)
    override suspend fun patchPackItems(
        packId: String,
        request: PackItemsPatchRequest,
    ): ApiResult<PackItemsPatchResponse> = api.patchPackItems(packId, request)
    override suspend fun syncPack(
        packId: String,
        request: PackSyncRequest,
    ): ApiResult<PackSyncResponse> = api.syncPack(packId, request)
    override suspend fun downloadPackCsv(query: PackCsvQuery): ApiResult<String> = api.downloadPackCsv(query)
    override suspend fun listStickers(query: StickerQuery): ApiResult<StickerListResponse> = api.listStickers(query)
    override suspend fun patchStickerTags(
        itemKey: String,
        request: StickerTagPatchRequest,
    ): ApiResult<StickerTagPatchResponse> = api.patchStickerTags(itemKey, request)
}

class SwitchablePackClient(
    private val delegate: PackClient,
    var currentProfileId: String,
) : PackClient by delegate {
    override val profileId: String get() = currentProfileId
}

fun buildMockPackClient(
    profileId: String = "p-pack",
    records: MutableList<MockHttpRequest>,
    handler: suspend (MockHttpRequest) -> Pair<HttpStatusCode, String>,
): PackClient {
    val engine = MockEngine { request ->
        val bodyText = (request.body as? io.ktor.http.content.OutgoingContent.ByteArrayContent)
            ?.bytes()?.decodeToString() ?: ""
        val fullUrl = request.url.toString()
        val afterScheme = fullUrl.substringAfter("://")
        val pathAndQuery = afterScheme.substringAfter('/', "")
        val path = "/" + pathAndQuery.substringBefore('?')
        val query = pathAndQuery.substringAfter('?', "")
        val rec = MockHttpRequest(
            method = request.method.value,
            path = path,
            query = query,
            url = fullUrl,
            authorization = request.headers[HttpHeaders.Authorization],
            body = bodyText,
        )
        records += rec
        val (status, content) = handler(rec)
        val contentType = if (path == "/api/v1/packs/export/csv") "text/csv" else "application/json"
        respond(content = content, status = status, headers = headersOf(HttpHeaders.ContentType, contentType))
    }
    val base = ApiBaseUrl.parse("http://127.0.0.1:8000", false)
    val api = MuzimiApiClient(base, "fake-token", HttpClient(engine) { configureApiClient() })
    return ApiBackedPackClient(profileId, api)
}

fun packSummaryJson(
    packId: String = "pack1",
    title: String = "测试包",
    status: String = "planned",
    updatedAt: String = "2026-12-23 10:00",
    stickerCount: Int = 2,
): String =
    """{"pack_id":"$packId","base_slug":"$packId","short_name":"${packId}_by_bot","title":${JsonPrimitive(title)},"pack_url":"","artist_name":"画师","character_name":"角色","versions":["v1"],"volume_index":1,"total_volumes":1,"sticker_count":$stickerCount,"status":"$status","manifest_path":"","updated_at":"$updatedAt"}"""

fun packItemJson(
    itemKey: String,
    order: Int = 0,
    emoji: List<String> = listOf("😀"),
    keywords: List<String> = listOf("测试"),
    caption: String = "",
    reviewed: Boolean = false,
    excluded: Boolean = false,
    mediaUrl: String? = "/api/v1/media/stickers/1",
    remoteStatus: String = "pending",
): String {
    val emojiJson = emoji.joinToString(",") { JsonPrimitive(it).toString() }
    val keywordJson = keywords.joinToString(",") { JsonPrimitive(it).toString() }
    val url = mediaUrl?.let { JsonPrimitive(it).toString() } ?: "null"
    return """{"item_key":"$itemKey","sticker_id":1,"order":$order,"webm_path":"","media_url":$url,"emoji_list":[$emojiJson],"keywords":[$keywordJson],"caption":${JsonPrimitive(caption)},"reviewed":$reviewed,"excluded":$excluded,"ai_emoji_list":[],"ai_keywords":[],"ai_caption":"","remote_status":"$remoteStatus","tg_file_id":""}"""
}

fun packDetailJson(
    packId: String = "pack1",
    title: String = "测试包",
    status: String = "planned",
    updatedAt: String = "2026-12-23 10:00",
    coverItemKey: String? = null,
    items: List<String>,
): String {
    val cover = coverItemKey?.let { JsonPrimitive(it).toString() } ?: "null"
    return """{"pack":${packSummaryJson(packId, title, status, updatedAt, items.size)},"cover_item_key":$cover,"items":[${items.joinToString(",")}],"remote_pack":null,"manifest_metadata":{}}"""
}

fun packListJson(vararg packets: String): String =
    """{"items":[${packets.joinToString(",")}],"total":${packets.size}}"""

fun packPatchResponseJson(
    packId: String = "pack1",
    title: String = "测试包",
    status: String = "planned",
    updatedCount: Int = 2,
    staleDraftKeys: List<String> = emptyList(),
): String {
    val stale = staleDraftKeys.joinToString(",") { JsonPrimitive(it).toString() }
    return """{"pack":${packSummaryJson(packId, title, status)},"updated_count":$updatedCount,"stale_draft_keys":[$stale]}"""
}

fun packSyncResponseJson(
    packId: String = "pack1",
    dryRun: Boolean = true,
    executed: Boolean = false,
    valid: Boolean = true,
    warnings: List<String> = emptyList(),
    jobJson: String? = null,
    preflightId: String? = null,
): String {
    val warns = warnings.joinToString(",") { JsonPrimitive(it).toString() }
    val job = jobJson ?: "null"
    return """{"pack_id":"$packId","dry_run":$dryRun,"executed":$executed,"valid":$valid,"preflight_id":${preflightId?.let { "\"$it\"" } ?: "null"},"summary":{},"warnings":[$warns],"job":$job}"""
}

fun jobJson(
    jobId: String = "job-sync-1",
    status: String = "queued",
    errorMsg: String = "",
    progressCurrent: Int = 0,
    progressTotal: Int = 0,
): String =
    """{"job_id":"$jobId","stage":"pack","action":"sync_packs","requires_gpu":false,"status":"$status","params":{},"progress_current":$progressCurrent,"progress_total":$progressTotal,"progress_message":"","result":{},"error_msg":${JsonPrimitive(errorMsg)},"created_at":"","started_at":"","finished_at":"","updated_at":""}"""

fun stickerTagResponseJson(
    itemKey: String = "a",
    emoji: List<String> = listOf("😀"),
    keywords: List<String> = listOf("测试"),
    caption: String = "",
    reviewed: Boolean = false,
    excluded: Boolean = false,
    staleDraftKeys: List<String> = emptyList(),
): String {
    val emojiJson = emoji.joinToString(",") { JsonPrimitive(it).toString() }
    val keywordJson = keywords.joinToString(",") { JsonPrimitive(it).toString() }
    val stale = staleDraftKeys.joinToString(",") { JsonPrimitive(it).toString() }
    val sticker = """{"item_key":"$itemKey","sticker_id":1,"artist_name":"画师","character_name":"角色","version":"v1","work_minor":"","action_desc":"","emotion":"","webm_path":"","raw_path":"","media_urls":{"webm_url":"/api/v1/media/stickers/1"},"emoji_list":[$emojiJson],"keywords":[$keywordJson],"caption":${JsonPrimitive(caption)},"ai_emoji_list":[],"ai_keywords":[],"ai_caption":"","reviewed":$reviewed,"excluded":$excluded,"updated_at":""}"""
    return """{"sticker":$sticker,"stale_draft_keys":[$stale]}"""
}
