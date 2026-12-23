package io.muzimi.studio.shared.review

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.muzimi.studio.shared.api.generated.DraftAIReviseResponse
import io.muzimi.studio.shared.api.generated.DraftCopyUpdateResponse
import io.muzimi.studio.shared.api.generated.DraftDetailResponse
import io.muzimi.studio.shared.api.generated.DraftListResponse
import io.muzimi.studio.shared.api.generated.DraftPublishRequest
import io.muzimi.studio.shared.api.generated.DraftPublishResponse
import io.muzimi.studio.shared.api.generated.DraftRebuildPreviewRequest
import io.muzimi.studio.shared.api.generated.DraftRejectResponse
import io.muzimi.studio.shared.api.generated.DraftSubmitResponse
import io.muzimi.studio.shared.api.generated.DraftTemplatePreviewRequest
import io.muzimi.studio.shared.api.generated.DraftTemplatePreviewResponse
import io.muzimi.studio.shared.api.generated.JobAcceptedResponse
import io.muzimi.studio.shared.api.generated.PackDetailResponse
import io.muzimi.studio.shared.api.generated.ReviewEventListResponse
import io.muzimi.studio.shared.api.generated.RevisionListResponse
import io.muzimi.studio.shared.api.generated.RevisionRestoreResponse
import io.muzimi.studio.shared.net.ApiBaseUrl
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.DraftQuery
import io.muzimi.studio.shared.net.MuzimiApiClient
import io.muzimi.studio.shared.net.configureApiClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

data class MockHttpRequest(
    val method: String,
    val path: String,
    val query: String,
    val url: String,
    val authorization: String?,
    val body: String,
) {
    val jsonBody: JsonObject? get() = runCatching { TestJson.parseToJsonElement(body) as? JsonObject }.getOrNull()

    fun stringField(name: String): String? =
        (jsonBody?.get(name) as? JsonPrimitive)?.contentOrNull

    fun boolField(name: String): Boolean? =
        (jsonBody?.get(name) as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

    fun stringListField(name: String): List<String>? =
        (jsonBody?.get(name) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

    fun intField(name: String): Int? =
        (jsonBody?.get(name) as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
}

val TestJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

class ApiBackedReviewClient(
    override val profileId: String,
    private val api: MuzimiApiClient,
) : ReviewClient {
    override suspend fun listDrafts(query: DraftQuery): ApiResult<DraftListResponse> = api.listDrafts(query)
    override suspend fun getDraft(draftKey: String): ApiResult<DraftDetailResponse> = api.getDraft(draftKey)
    override suspend fun submitDraft(draftKey: String, note: String): ApiResult<DraftSubmitResponse> =
        api.submitDraft(draftKey, note)
    override suspend fun rejectDraft(
        draftKey: String,
        feedback: String,
        scope: String,
        autoRevise: Boolean,
    ): ApiResult<DraftRejectResponse> = api.rejectDraft(draftKey, feedback, scope, autoRevise)
    override suspend fun updateDraftCopy(
        draftKey: String,
        telegramHtml: String,
        note: String,
    ): ApiResult<DraftCopyUpdateResponse> = api.updateDraftCopy(draftKey, telegramHtml, note)
    override suspend fun reviseDraftCopy(
        draftKey: String,
        feedback: String,
        provider: String?,
        model: String?,
    ): ApiResult<DraftAIReviseResponse> = api.reviseDraftCopy(draftKey, feedback, provider, model)
    override suspend fun rebuildDraftPreview(
        draftKey: String,
        request: DraftRebuildPreviewRequest,
    ): ApiResult<JobAcceptedResponse> = api.rebuildDraftPreview(draftKey, request)
    override suspend fun listDraftRevisions(draftKey: String): ApiResult<RevisionListResponse> =
        api.listDraftRevisions(draftKey)
    override suspend fun restoreDraftRevision(
        draftKey: String,
        revisionId: Int,
    ): ApiResult<RevisionRestoreResponse> = api.restoreDraftRevision(draftKey, revisionId)
    override suspend fun getPackDetail(packId: String): ApiResult<PackDetailResponse> =
        api.getPackDetail(packId)
    override suspend fun publishDraft(
        draftKey: String,
        request: DraftPublishRequest,
    ): ApiResult<DraftPublishResponse> = api.publishDraft(draftKey, request)
    override suspend fun listDraftEvents(draftKey: String): ApiResult<ReviewEventListResponse> =
        api.listDraftEvents(draftKey)
    override suspend fun previewDraftTemplate(
        draftKey: String,
        request: DraftTemplatePreviewRequest,
    ): ApiResult<DraftTemplatePreviewResponse> = api.previewDraftTemplate(draftKey, request)
}

fun buildMockReviewClient(
    profileId: String = "p-test",
    records: MutableList<MockHttpRequest>,
    handler: suspend (MockHttpRequest) -> Pair<HttpStatusCode, String>,
): ApiBackedReviewClient {
    val engine = MockEngine { request ->
        val rec = recordRequest(request)
        records += rec
        val (status, content) = handler(rec)
        respond(content = content, status = status, headers = headersOf(HttpHeaders.ContentType, "application/json"))
    }
    val base = ApiBaseUrl.parse("http://127.0.0.1:8000", false)
    val api = MuzimiApiClient(base, "fake-token", HttpClient(engine) { configureApiClient() })
    return ApiBackedReviewClient(profileId, api)
}

class SwitchableReviewClient(
    private val delegate: ReviewClient,
    var currentProfileId: String,
) : ReviewClient by delegate {
    override val profileId: String get() = currentProfileId
}

private fun recordRequest(request: HttpRequestData): MockHttpRequest {
    val bodyText = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString() ?: ""
    val fullUrl = request.url.toString()
    val afterScheme = fullUrl.substringAfter("://")
    val pathAndQuery = afterScheme.substringAfter('/', "")
    val path = "/" + pathAndQuery.substringBefore('?')
    val query = pathAndQuery.substringAfter('?', "")
    return MockHttpRequest(
        method = request.method.value,
        path = path,
        query = query,
        url = fullUrl,
        authorization = request.headers[HttpHeaders.Authorization],
        body = bodyText,
    )
}

fun draftSummaryJson(
    key: String = "k1",
    status: String = "draft",
    title: String = "测试草稿",
    updatedAt: String = "2026-12-23 10:00",
    publishedAt: String = "",
    stale: Boolean = false,
    staleReason: String = "",
    revisionId: Int? = 3,
    htmlMedia: Boolean = true,
): String = buildString {
    append("{")
    append("\"draft_key\":\"").append(key).append("\",")
    append("\"character_name\":\"角色\",\"artist_name\":\"画师\",\"variant\":\"v1\",")
    append("\"title\":\"").append(title).append("\",")
    append("\"status\":\"").append(status).append("\",")
    append("\"is_stale\":").append(stale).append(",")
    append("\"stale_reason\":\"").append(staleReason).append("\",")
    append("\"sticker_count\":8,")
    append("\"pack_names\":[\"pack\"],\"pack_urls\":[\"https://t.me/addstickers/pack\"],")
    append("\"revision_count\":2,")
    append("\"current_revision_id\":").append(revisionId?.toString() ?: "null").append(",")
    append("\"last_feedback\":\"\",\"review_note\":\"\",")
    append("\"media_urls\":{")
    append("\"animated_grid_url\":").append(if (htmlMedia) "\"/api/v1/media/drafts/$key/preview_grid.mp4\"" else "null").append(",")
    append("\"static_grid_url\":\"/api/v1/media/drafts/$key/preview_grid.png\",")
    append("\"post_draft_url\":\"/api/v1/media/drafts/$key/post_draft.md\"},")
    append("\"channel_id\":\"@muzimi2\",\"tg_message_ids\":[],\"error_msg\":\"\",")
    append("\"published_at\":\"").append(publishedAt).append("\",")
    append("\"updated_at\":\"").append(updatedAt).append("\"")
    append("}")
}

fun draftDetailJson(
    key: String = "k1",
    status: String = "draft",
    updatedAt: String = "2026-12-23 10:00",
    publishedAt: String = "",
    stale: Boolean = false,
    staleReason: String = "",
    revisionId: Int? = 3,
    html: String = "<b>你好</b> @muzimi2",
    recentEvents: List<String> = emptyList(),
    animatedMedia: Boolean = true,
    recentRevisions: List<String> = emptyList(),
    previewConfigJson: String = "null",
    linkedPacks: List<String> = emptyList(),
): String {
    val escapedHtml = JsonPrimitive(html).toString()
    val events = recentEvents.joinToString(",")
    val revisions = recentRevisions.joinToString(",")
    val packs = linkedPacks.joinToString(",")
    return buildString {
        append("{\"draft\":")
        append(
            draftSummaryJson(
                key = key,
                status = status,
                updatedAt = updatedAt,
                publishedAt = publishedAt,
                stale = stale,
                staleReason = staleReason,
                revisionId = revisionId,
                htmlMedia = animatedMedia,
            ),
        )
        append(",\"telegram_html\":").append(escapedHtml)
        append(",\"preview_config\":").append(previewConfigJson)
        append(",\"version_breakdown\":{},\"linked_packs\":[").append(packs).append("],")
        append("\"recent_events\":[").append(events).append("],\"recent_revisions\":[").append(revisions).append("]}")
    }
}

fun publishResponseJson(
    key: String = "k1",
    dryRun: Boolean = true,
    executed: Boolean = false,
    status: String = "draft",
    channel: String = "@muzimi2",
    mediaType: String = "animated",
    html: String = "<b>你好</b> @muzimi2",
    mediaPaths: List<String> = listOf("/library/preview_grid.mp4"),
    messageIds: List<Int> = emptyList(),
    warnings: List<String> = emptyList(),
    errorMsg: String = "",
    preflightId: String? = null,
    publicationId: String? = null,
    valid: Boolean = true,
): String {
    val escapedHtml = JsonPrimitive(html).toString()
    val paths = mediaPaths.joinToString(",") { "\"$it\"" }
    val ids = messageIds.joinToString(",")
    val warns = warnings.joinToString(",") { JsonPrimitive(it).toString() }
    return """{"draft_key":"$key","dry_run":$dryRun,"executed":$executed,"valid":$valid,"preflight_id":${preflightId?.let { "\"$it\"" } ?: "null"},"publication_id":${publicationId?.let { "\"$it\"" } ?: "null"},"status":"$status","channel_id":"$channel","media_type":"$mediaType","telegram_html":$escapedHtml,"media_paths":[$paths],"message_ids":[$ids],"warnings":[$warns],"error_msg":"$errorMsg"}"""
}

fun reviewEventJson(
    eventId: Int,
    draftKey: String = "k1",
    eventType: String = "approved_published",
): String = """{"event_id":$eventId,"draft_key":"$draftKey","event_type":"$eventType","from_status":"pending_review","to_status":"published","feedback":"","scope":"","actor":"user","payload":{},"created_at":"2026-12-23 10:05"}"""

fun eventsResponseJson(vararg events: String): String =
    """{"items":[${events.joinToString(",")}],"total":${events.size}}"""

fun revisionJson(
    revisionId: Int = 4,
    draftKey: String = "k1",
    html: String = "<b>新</b>",
    revisionNo: Int = revisionId,
    source: String = "manual_edit",
    feedback: String = "",
    createdAt: String = "2026-12-23 10:01",
): String {
    val escapedHtml = JsonPrimitive(html).toString()
    val escapedFeedback = JsonPrimitive(feedback).toString()
    return """{"revision_id":$revisionId,"draft_key":"$draftKey","revision_no":$revisionNo,"source":"$source","feedback":$escapedFeedback,"telegram_html":$escapedHtml,"preview_config":{},"model_used":"","created_at":"$createdAt"}"""
}

fun revisionsResponseJson(vararg revisions: String): String =
    """{"items":[${revisions.joinToString(",")}],"total":${revisions.size}}"""

fun aiReviseResponseJson(
    draftKey: String = "k1",
    originalHtml: String,
    proposedHtml: String,
    diffSummary: String = "",
    applied: Boolean = false,
    modelUsed: String = "fake-model",
    warnings: List<String> = emptyList(),
): String {
    val original = JsonPrimitive(originalHtml).toString()
    val proposed = JsonPrimitive(proposedHtml).toString()
    val diff = JsonPrimitive(diffSummary).toString()
    val warns = warnings.joinToString(",") { JsonPrimitive(it).toString() }
    return """{"draft_key":"$draftKey","original_html":$original,"proposed_html":$proposed,"diff_summary":$diff,"applied":$applied,"model_used":"$modelUsed","warnings":[$warns],"revision":null,"event":null}"""
}

fun templateLockedFieldsJson(
    characterName: String = "角色",
    artistName: String = "画师",
    totalStickers: Int = 8,
    versionCounts: Map<String, Int> = mapOf("v1" to 8),
    packLinks: List<String> = listOf("https://t.me/addstickers/pack"),
    hashtags: List<String> = listOf("#角色", "#画师"),
): String {
    val char = JsonPrimitive(characterName).toString()
    val artist = JsonPrimitive(artistName).toString()
    val versions = versionCounts.entries.joinToString(",") {
        "${JsonPrimitive(it.key)}:${it.value}"
    }
    val links = packLinks.joinToString(",") { JsonPrimitive(it).toString() }
    val tags = hashtags.joinToString(",") { JsonPrimitive(it).toString() }
    return """{"character_name":$char,"artist_name":$artist,"total_stickers":$totalStickers,"version_counts":{$versions},"pack_links":[$links],"hashtags":[$tags]}"""
}

fun templatePreviewResponseJson(
    draftKey: String = "k1",
    template: String = "standard",
    mode: String = "strict",
    originalHtml: String,
    proposedHtml: String,
    revisionId: Int? = 3,
    lockedFieldsJson: String = templateLockedFieldsJson(),
    diffSummary: String = "",
    modelUsed: String = "none",
    warnings: List<String> = emptyList(),
    applied: Boolean = false,
): String {
    val original = JsonPrimitive(originalHtml).toString()
    val proposed = JsonPrimitive(proposedHtml).toString()
    val diff = JsonPrimitive(diffSummary).toString()
    val model = JsonPrimitive(modelUsed).toString()
    val warns = warnings.joinToString(",") { JsonPrimitive(it).toString() }
    val rev = revisionId?.toString() ?: "null"
    return """{"draft_key":"$draftKey","template":"$template","mode":"$mode","original_html":$original,"proposed_html":$proposed,"current_revision_id":$rev,"locked_fields":$lockedFieldsJson,"diff_summary":$diff,"model_used":$model,"warnings":[$warns],"applied":$applied}"""
}

fun copyUpdateResponseJson(
    draftKey: String = "k1",
    revisionId: Int = 4,
    html: String = "<b>新</b>",
    updatedAt: String = "2026-12-23 10:05",
    warnings: List<String> = emptyList(),
): String {
    val rev = revisionJson(revisionId = revisionId, draftKey = draftKey, html = html)
    val event = reviewEventJson(eventId = revisionId + 10, draftKey = draftKey, eventType = "copy_edited")
    val warns = warnings.joinToString(",") { JsonPrimitive(it).toString() }
    return """{"draft":${draftSummaryJson(key = draftKey, updatedAt = updatedAt, revisionId = revisionId)},"revision":$rev,"event":$event,"warnings":[$warns]}"""
}

fun restoreResponseJson(
    draftKey: String = "k1",
    revisionId: Int = 6,
    revisionNo: Int = 6,
    sourceRevisionId: Int = 3,
    html: String = "<b>回滚</b>",
    updatedAt: String = "2026-12-23 10:06",
): String {
    val rev = revisionJson(
        revisionId = revisionId,
        draftKey = draftKey,
        html = html,
        revisionNo = revisionNo,
        source = "restore",
        feedback = "Restored from revision #$sourceRevisionId",
    )
    val event = reviewEventJson(eventId = revisionId + 20, draftKey = draftKey, eventType = "revision_restored")
    return """{"draft":${draftSummaryJson(key = draftKey, status = "pending_review", updatedAt = updatedAt, revisionId = revisionId)},"revision":$rev,"event":$event}"""
}

fun jobAcceptedJson(
    jobId: String = "job-rebuild-1",
    status: String = "queued",
): String =
    """{"job_id":"$jobId","status":"$status","stage":"draft","action":"rebuild_preview","requires_gpu":false}"""

fun packItemJson(
    itemKey: String,
    mediaUrl: String? = null,
    excluded: Boolean = false,
    emoji: String? = null,
): String {
    val url = mediaUrl?.let { JsonPrimitive(it).toString() } ?: "null"
    val emojiList = emoji?.let { "[${JsonPrimitive(it)}]" } ?: "[]"
    return """{"item_key":"$itemKey","sticker_id":1,"order":0,"webm_path":"","media_url":$url,"emoji_list":$emojiList,"keywords":[],"caption":"","reviewed":false,"excluded":$excluded}"""
}

fun packDetailJson(
    packId: String = "pack1",
    items: List<String>,
): String =
    """{"pack":{"pack_id":"$packId","base_slug":"$packId","short_name":"$packId","title":"测试包","pack_url":"","artist_name":"画师","character_name":"角色","versions":["v1"],"volume_index":1,"total_volumes":1,"sticker_count":${items.size},"status":"planned","manifest_path":""},"cover_item_key":null,"items":[${items.joinToString(",")}],"remote_pack":null,"manifest_metadata":{}}"""
