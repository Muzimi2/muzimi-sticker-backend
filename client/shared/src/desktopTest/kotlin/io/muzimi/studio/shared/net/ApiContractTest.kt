package io.muzimi.studio.shared.net

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.muzimi.studio.shared.api.generated.DraftListResponse
import io.muzimi.studio.shared.api.generated.DraftSubmitRequest
import io.muzimi.studio.shared.api.generated.DraftTemplatePreviewRequest
import io.muzimi.studio.shared.api.generated.DraftTemplatePreviewResponse
import io.muzimi.studio.shared.api.generated.DraftSummary as DraftSummaryDto
import io.muzimi.studio.shared.api.generated.HealthResponse
import io.muzimi.studio.shared.api.generated.JobOut
import io.muzimi.studio.shared.api.generated.StatusCounts
import io.muzimi.studio.shared.api.generated.StatusResponse
import io.muzimi.studio.shared.contract.DraftStatus
import io.muzimi.studio.shared.profile.ApiProfile
import io.muzimi.studio.shared.profile.ConnectionManager
import io.muzimi.studio.shared.profile.ConnectionMode
import io.muzimi.studio.shared.profile.ProfileRepository
import io.muzimi.studio.shared.profile.ProfileStorage
import io.muzimi.studio.shared.review.SampleDrafts
import io.muzimi.studio.shared.review.key
import io.muzimi.studio.shared.review.status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApiContractTest {

    private data class Recorded(
        val method: String,
        val url: String,
        val authorization: String?,
        val body: String,
    )

    private fun record(request: HttpRequestData): Recorded {
        val bodyText = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString() ?: ""
        return Recorded(
            method = request.method.value,
            url = request.url.toString(),
            authorization = request.headers[HttpHeaders.Authorization],
            body = bodyText,
        )
    }

    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json")

    private fun testClient(
        records: MutableList<Recorded>,
        handler: (HttpRequestData) -> Pair<HttpStatusCode, String>,
    ): HttpClient {
        val engine = MockEngine { request ->
            records += record(request)
            val (status, content) = handler(request)
            respond(content = content, status = status, headers = jsonHeaders())
        }
        return HttpClient(engine) { configureApiClient() }
    }

    private val healthJson =
        """{"status":"ok","service":"muzimi2-sticker-backend","version":"0.1.0"}"""

    private val statusJson = """
        {"status":"ok","auth_mode":"bearer","gpu_busy":false,"bot_configured":true,
         "llm_configured":false,"active_jobs":1,"queued_jobs":2,
         "counts":{"stickers_total":5,"stickers_unique":4,"conversions_done":3,
         "conversions_failed":0,"sticker_tags_total":2,"sticker_tags_reviewed":1,
         "tg_packs_total":1,"channel_posts_total":2,"channel_posts_stale":1,
         "channel_posts_by_status":{"pending_review":2},"jobs_by_status":{"running":1}}}
    """.trimIndent()

    private val draftsJson = """
        {"items":[{"draft_key":"remote_pending_v1","character_name":"Mika","artist_name":"Aki",
         "variant":"v1","title":"远端待审","status":"pending_review","is_stale":false,
         "stale_reason":"","sticker_count":10,"pack_names":["pack"],"pack_urls":["https://t.me/addstickers/x"],
         "revision_count":2,"current_revision_id":7,"last_feedback":"","review_note":"",
         "media_urls":{"animated_grid_url":"/api/v1/media/drafts/remote_pending_v1/preview_grid.mp4",
         "static_grid_url":"/api/v1/media/drafts/remote_pending_v1/preview_grid.png",
         "post_draft_url":"/api/v1/media/drafts/remote_pending_v1/post_draft.md"},
         "channel_id":"@muzimi2","tg_message_ids":[],"error_msg":"","published_at":"",
         "updated_at":"2026-12-23 10:00","unexpected_extra":{"x":1}},
         {"draft_key":"remote_stale_v1","title":"远端待重建","status":"rejected","is_stale":true,
         "stale_reason":"贴纸包变更","sticker_count":8}],
         "total":2,"limit":50,"offset":0}
    """.trimIndent()

    @Test
    fun serializationMappingAndDynamicFields() {
        val records = mutableListOf<Recorded>()
        val client = testClient(records) { request ->
            when {
                request.url.toString().contains("/drafts") -> HttpStatusCode.OK to draftsJson
                request.url.toString().contains("/health") -> HttpStatusCode.OK to healthJson
                else -> HttpStatusCode.OK to statusJson
            }
        }
        val base = ApiBaseUrl.parse("http://127.0.0.1:8000", false)
        val api = MuzimiApiClient(base, "fake-token", client)
        runBlocking {
            val drafts = (api.listDrafts() as ApiResult.Success<DraftListResponse>).value
            assertEquals(2, drafts.items.size)
            val firstDto = drafts.items.first()
            assertEquals("remote_pending_v1", firstDto.draftKey)
            assertEquals("pending_review", firstDto.status)
            assertEquals(7, firstDto.currentRevisionId)
            val first = firstDto.toReviewDraft()
            assertEquals(DraftStatus.PENDING_REVIEW, first.status)
            assertEquals("/api/v1/media/drafts/remote_pending_v1/preview_grid.png", first.summary.mediaUrls.staticGridUrl)
            assertFalse(first.isExpired)
            assertEquals(7, first.summary.currentRevisionId)

            val second = drafts.items[1].toReviewDraft()
            assertEquals(DraftStatus.REJECTED, second.status)
            assertTrue(second.summary.isStale)
            assertEquals("贴纸包变更", second.summary.staleReason)

            val health = (api.health() as ApiResult.Success<HealthResponse>).value
            assertEquals("ok", health.status)
            assertEquals("muzimi2-sticker-backend", health.service)
            val status = (api.status() as ApiResult.Success<StatusResponse>).value
            assertEquals("bearer", status.authMode)
            assertEquals(StatusCounts(stickersTotal = 5, stickersUnique = 4, conversionsDone = 3, conversionsFailed = 0, stickerTagsTotal = 2, stickerTagsReviewed = 1, tgPacksTotal = 1, channelPostsTotal = 2, channelPostsStale = 1, channelPostsByStatus = mapOf("pending_review" to 2), jobsByStatus = mapOf("running" to 1)), status.counts)
        }

        val job = ApiJson.decodeFromString(
            JobOut.serializer(),
            """{"job_id":"j1","stage":"convert","action":"run","status":"running","params":{"nested":{"k":1}},"result":{"urls":["a"]},"unknown":"ignored"}""",
        )
        assertEquals("running", job.status)
        assertTrue(job.params["nested"]?.toString()?.contains("1") == true)
        assertTrue(job.result["urls"]?.toString()?.contains("a") == true)
        val encoded = ApiJson.encodeToString(JobOut.serializer(), job)
        assertTrue(encoded.contains("\"job_id\":\"j1\""))
    }

    @Test
    fun headerIsolationAndSameOriginPrefix() {
        val records = mutableListOf<Recorded>()
        val client = testClient(records) { request ->
            when {
                request.url.toString().contains("/health") -> HttpStatusCode.OK to healthJson
                request.url.toString().contains("/status") -> HttpStatusCode.OK to statusJson
                else -> HttpStatusCode.OK to draftsJson
            }
        }
        val base = ApiBaseUrl.parse("http://127.0.0.1:8000/proxy/", false)
        assertEquals("http://127.0.0.1:8000/proxy", base.canonical)
        val api = MuzimiApiClient(base, "fake-token", client)
        runBlocking {
            assertTrue(api.health() is ApiResult.Success<*>)
            assertTrue(api.status() is ApiResult.Success<*>)
            assertTrue(api.listDrafts(DraftQuery(status = "pending_review", limit = 5, offset = 1)) is ApiResult.Success<*>)
        }
        assertEquals(3, records.size)
        assertNull(records[0].authorization)
        assertTrue(records[0].url.endsWith("/proxy/api/v1/health"))
        assertEquals("Bearer fake-token", records[1].authorization)
        assertEquals("Bearer fake-token", records[2].authorization)
        assertTrue(records[2].url.contains("/proxy/api/v1/drafts?status=pending_review&limit=5&offset=1"))
        records.forEach { assertFalse(it.url.contains("fake-token")) }

        assertTrue(base.isSameOrigin("http://127.0.0.1:8000/proxy/api/v1/status"))
        assertFalse(base.isSameOrigin("http://127.0.0.2:8000/proxy/api/v1/status"))
        assertFalse(base.isSameOrigin("https://127.0.0.1:8000/proxy/api/v1/status"))
    }

    @Test
    fun httpErrorsRedirectsAndNoAutomaticRetry() {
        val records = mutableListOf<Recorded>()
        val client = testClient(records) { request ->
            val url = request.url.toString()
            when {
                url.endsWith("/api/v1/status") -> HttpStatusCode.Found to ""
                url.endsWith("/api/v1/jobs") -> HttpStatusCode.Unauthorized to """{"detail":"令牌缺失或无效"}"""
                url.endsWith("/api/v1/drafts") -> HttpStatusCode.InternalServerError to """{"detail":"boom"}"""
                url.endsWith("/api/v1/media/stickers/1") -> HttpStatusCode.OK to "not-json"
                else -> HttpStatusCode.OK to "{}"
            }
        }
        val base = ApiBaseUrl.parse("http://127.0.0.1:8000", false)
        val api = MuzimiApiClient(base, "fake-token", client)
        runBlocking {
            val redirect = api.status()
            assertTrue(redirect is ApiResult.Failure)
            val redirectError = (redirect as ApiResult.Failure).error
            assertTrue(redirectError is ApiError.Http && redirectError.status == 302)

            val unauthorized = api.getJson("/api/v1/jobs")
            assertTrue(unauthorized is ApiResult.Failure)
            val unauthorizedError = (unauthorized as ApiResult.Failure).error
            assertTrue(unauthorizedError is ApiError.Unauthorized)
            assertEquals("令牌缺失或无效", unauthorizedError.message)

            val serverError = api.listDrafts()
            assertTrue(serverError is ApiResult.Failure)
            val httpError = (serverError as ApiResult.Failure).error
            assertTrue(httpError is ApiError.Http && httpError.status == 500)
            assertEquals("boom", httpError.message)

            val protocolError = api.getJson("/api/v1/media/stickers/1")
            assertTrue(protocolError is ApiResult.Failure)
            assertTrue((protocolError as ApiResult.Failure).error is ApiError.Protocol)
        }
        assertEquals(4, records.size)
        assertTrue(records.none { it.url.contains("/elsewhere") })
    }

    @Test
    fun jsonVerbsRouteGuardAndSinglePostAttempt() {
        val records = mutableListOf<Recorded>()
        val client = testClient(records) { request ->
            val url = request.url.toString()
            when {
                url.endsWith("/api/v1/jobs/job1/cancel") ->
                    HttpStatusCode.InternalServerError to """{"detail":"cancel failed"}"""
                else -> HttpStatusCode.OK to """{"echo":true}"""
            }
        }
        val base = ApiBaseUrl.parse("http://127.0.0.1:8000", false)
        val api = MuzimiApiClient(base, "fake-token", client)
        val responseSerializer = JsonElement.serializer()
        runBlocking {
            val get = api.getJson("/api/v1/status", responseSerializer)
            assertTrue(get is ApiResult.Success<*>)

            val post = api.postJson(
                "/api/v1/drafts/abc/submit",
                DraftSubmitRequest(note = "hello"),
                DraftSubmitRequest.serializer(),
                responseSerializer,
            )
            assertTrue(post is ApiResult.Success<*>)

            val put = api.putJson(
                "/api/v1/drafts/abc/copy",
                buildJsonObject { put("telegram_html", "<b>hi</b>") },
                responseSerializer,
            )
            assertTrue(put is ApiResult.Success<*>)

            val patch = api.patchJson(
                "/api/v1/packs/p1/items",
                buildJsonObject { put("title", "new") },
                responseSerializer,
            )
            assertTrue(patch is ApiResult.Success<*>)

            val unknown = api.getJson("/api/v1/not-a-contract-route")
            assertTrue(unknown is ApiResult.Failure && (unknown as ApiResult.Failure).error is ApiError.InvalidRequest)

            val cancel = api.postJson(
                "/api/v1/jobs/job1/cancel",
                buildJsonObject { put("reason", "test") },
                responseSerializer,
            )
            assertTrue(cancel is ApiResult.Failure && (cancel as ApiResult.Failure).error is ApiError.Http)
        }

        assertEquals(5, records.size)
        assertEquals(HttpMethod.Get.value, records[0].method)
        assertEquals(HttpMethod.Post.value, records[1].method)
        assertTrue(records[1].body.contains("\"note\":\"hello\""))
        assertEquals(HttpMethod.Put.value, records[2].method)
        assertTrue(records[2].body.contains("\"telegram_html\":\"<b>hi</b>\""))
        assertEquals(HttpMethod.Patch.value, records[3].method)
        assertTrue(records[3].body.contains("\"title\":\"new\""))
        assertEquals(HttpMethod.Post.value, records[4].method)
        assertEquals(1, records.count { it.url.endsWith("/api/v1/jobs/job1/cancel") })
        records.forEach { assertEquals("Bearer fake-token", it.authorization) }
    }

    @Test
    fun templatePreviewRouteIsAuthenticatedAndPostsContractBody(): Unit = runBlocking<Unit> {
        val route = ApiRoutes.match(HttpMethod.Post, "/api/v1/drafts/k1/template-preview")
        assertNotNull(route)
        assertEquals("/api/v1/drafts/{draft_key}/template-preview", route.path)
        assertTrue(route.requiresAuth)

        val records = mutableListOf<Recorded>()
        val responseJson = """
            {"draft_key":"k1","template":"minimal","mode":"polish","original_html":"<b>旧</b>",
             "proposed_html":"<b>新</b>","current_revision_id":3,
             "locked_fields":{"character_name":"角色","artist_name":"画师","total_stickers":8,
             "version_counts":{"v1":8},"pack_links":["https://t.me/addstickers/pack"],
             "hashtags":["#角色","#画师"]},"applied":false}
        """.trimIndent()
        val client = testClient(records) { HttpStatusCode.OK to responseJson }
        val api = MuzimiApiClient(ApiBaseUrl.parse("http://127.0.0.1:8000", false), "fake-token", client)
        val result = api.previewDraftTemplate(
            "k1",
            DraftTemplatePreviewRequest(template = "minimal", mode = "polish", feedback = "轻松"),
        )
        assertIs<ApiResult.Success<DraftTemplatePreviewResponse>>(result)
        assertTrue(records.single().url.endsWith("/api/v1/drafts/k1/template-preview"))
        assertEquals(HttpMethod.Post.value, records.single().method)
        assertEquals("Bearer fake-token", records.single().authorization)
        assertTrue(records.single().body.contains("\"template\":\"minimal\""))
        assertTrue(records.single().body.contains("\"mode\":\"polish\""))
        assertTrue(records.single().body.contains("\"feedback\":\"轻松\""))
        assertFalse(records.single().body.contains("\"apply\""))
    }

    @Test
    fun baseUrlPolicyCanonicalizationAndLanOptIn() {
        assertEquals(
            "https://example.com/muzimi",
            ApiBaseUrl.parse("HTTPS://Example.COM:443/muzimi/", false).canonical,
        )
        assertEquals(
            "http://127.0.0.1:8000/proxy",
            ApiBaseUrl.parse("http://127.0.0.1:8000/proxy///", false).canonical,
        )
        assertEquals(
            "http://localhost:8000/prefix/api/v1/health",
            ApiBaseUrl.parse("http://localhost:8000/prefix", false).resolve("/api/v1/health"),
        )
        assertEquals(
            "http://[::1]:8000",
            ApiBaseUrl.parse("http://[::1]:8000", false).canonical,
        )
        assertEquals(
            "http://192.168.1.10:8000",
            ApiBaseUrl.parse("http://192.168.1.10:8000", true).canonical,
        )
        assertEquals(
            "https://example.com",
            ApiBaseUrl.parse("https://example.com:443/", false).canonical,
        )

        // Loopback stays allowed without LAN opt-in.
        assertEquals("http://127.0.0.2:8000", ApiBaseUrl.parse("http://127.0.0.2:8000", false).canonical)
        assertEquals("http://[0:0:0:0:0:0:0:1]:8000", ApiBaseUrl.parse("http://[0:0:0:0:0:0:0:1]:8000", false).canonical)

        // Private LAN + Tailscale CGNAT ranges are allowed only when explicitly opted in.
        assertEquals("http://10.0.0.1:8000", ApiBaseUrl.parse("http://10.0.0.1:8000", true).canonical)
        assertEquals("http://172.16.0.1:8000", ApiBaseUrl.parse("http://172.16.0.1:8000", true).canonical)
        assertEquals("http://172.31.255.255:8000", ApiBaseUrl.parse("http://172.31.255.255:8000", true).canonical)
        assertEquals("http://100.64.0.0:8000", ApiBaseUrl.parse("http://100.64.0.0:8000", true).canonical)
        assertEquals("http://100.127.255.255:8000", ApiBaseUrl.parse("http://100.127.255.255:8000", true).canonical)
        assertEquals("http://[fc00::1]:8000", ApiBaseUrl.parse("http://[fc00::1]:8000", true).canonical)
        assertEquals("http://[fd12:3456::1]:8000", ApiBaseUrl.parse("http://[fd12:3456::1]:8000", true).canonical)
        assertEquals("http://[fe80::1]:8000", ApiBaseUrl.parse("http://[fe80::1]:8000", true).canonical)

        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://example.com", false) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://192.168.1.10:8000", false) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://100.64.0.1:8000", false) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://[fd00::1]:8000", false) }
        // CGNAT / private boundaries and public ranges rejected even with LAN opt-in.
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://100.63.255.255:8000", true) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://100.128.0.0:8000", true) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://101.64.0.1:8000", true) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://172.15.0.1:8000", true) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://172.32.0.1:8000", true) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://192.169.0.1:8000", true) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://8.8.8.8:8000", true) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://1.1.1.1:8000", true) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://[2001:4860:4860::8888]:8000", true) }
        // Hostnames beginning with "fc"/"fd" are not IPv6 literals and stay rejected over HTTP.
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://fc.example.com:8000", true) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://fd00.example.com:8000", true) }
        assertEquals(
            "https://fc.example.com",
            ApiBaseUrl.parse("https://fc.example.com", false).canonical,
        )
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("https://user:pass@example.com", false) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://127.0.0.1:8000?x=1", false) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://127.0.0.1:8000/a/../b", false) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("ftp://127.0.0.1:8000", false) }
        assertFailsWith<ApiConfigException> { ApiBaseUrl.parse("http://127.0.0.1:70000", false) }
    }

    @Test
    fun profileRepositoryBindsTokenToAddress() = runBlocking {
        val storage = MemoryStorage()
        val repository = ProfileRepository(storage)
        val created = repository.create("本地", "http://127.0.0.1:8000/", false, "fake-token")
        assertFalse(storage.profileJson.orEmpty().contains("fake-token"))
        assertEquals(listOf("${created.id}|http://127.0.0.1:8000"), storage.secrets.keys.toList())
        assertEquals("fake-token", repository.tokenFor(created))

        val renamed = repository.update(created.id, "改名", "http://127.0.0.1:8000", false, null)
        assertEquals("改名", renamed.name)
        assertEquals("fake-token", repository.tokenFor(renamed))

        val moved = repository.update(created.id, "改名", "http://127.0.0.1:9000", false, null)
        assertEquals("http://127.0.0.1:9000", moved.baseUrl)
        assertTrue(storage.secrets.isEmpty())
        assertNull(repository.tokenFor(moved))

        val movedWithToken = repository.update(created.id, "改名", "http://127.0.0.1:9000", false, "token-b")
        assertEquals("token-b", repository.tokenFor(movedWithToken))
        val cleared = repository.clearToken(created.id)
        assertNull(repository.tokenFor(cleared))

        repository.update(created.id, "改名", "http://127.0.0.1:9000", false, "token-c")
        repository.delete(created.id)
        assertTrue(repository.list().isEmpty())
        assertTrue(storage.secrets.isEmpty())
    }

    @Test
    fun connectionTestCoversHealthStatusAnd401() = runBlocking {
        val storage = MemoryStorage()
        val repository = ProfileRepository(storage)
        val engine = MockEngine { request ->
            val url = request.url.toString()
            when {
                url.endsWith("/api/v1/health") -> respond(healthJson, HttpStatusCode.OK, jsonHeaders())
                url.endsWith("/api/v1/status") &&
                    request.headers[HttpHeaders.Authorization] == "Bearer good-token" ->
                    respond(statusJson, HttpStatusCode.OK, jsonHeaders())
                else -> respond(
                    """{"detail":"令牌缺失或无效"}""",
                    HttpStatusCode.Unauthorized,
                    jsonHeaders(),
                )
            }
        }
        val factory: (ApiBaseUrl, String?) -> StudioApi = { base, token ->
            MuzimiApiClient(base, token, HttpClient(engine) { configureApiClient() })
        }
        val manager = ConnectionManager(repository, factory)

        val success = manager.testProfile(
            baseUrlRaw = "http://127.0.0.1:8000",
            allowLanHttp = false,
            tokenOverride = "good-token",
        )
        assertTrue(success.ok)
        assertFalse(success.unauthorized)
        assertEquals("ok", success.health?.status)
        assertEquals("bearer", success.status?.authMode)
        assertTrue(success.message.contains("连接成功"))

        val unauthorized = manager.testProfile(
            baseUrlRaw = "http://127.0.0.1:8000",
            allowLanHttp = false,
            tokenOverride = "bad-token",
        )
        assertFalse(unauthorized.ok)
        assertTrue(unauthorized.unauthorized)
        assertNotNull(unauthorized.health)
        assertTrue(unauthorized.message.contains("401"))

        val invalidUrl = manager.testProfile(
            baseUrlRaw = "http://example.com:8000",
            allowLanHttp = false,
            tokenOverride = null,
        )
        assertFalse(invalidUrl.ok)
        assertFalse(invalidUrl.unauthorized)
        assertTrue(invalidUrl.message.contains("回环"))
    }

    @Test
    fun switchingProfilesCancelsOldLoadAndIsolatesDrafts() = runBlocking {
        val storage = MemoryStorage()
        val repository = ProfileRepository(storage)
        val profileA = repository.create("A", "http://127.0.0.1:18001", false, "token-a")
        val profileB = repository.create("B", "http://127.0.0.1:18002", false, "token-b")
        val profileC = repository.create("C", "http://127.0.0.1:18003", false, "token-c")

        val startedA = CompletableDeferred<Unit>()
        val cancelledA = CompletableDeferred<Unit>()
        val seenTokens = mutableListOf<String?>()

        val handler: (ApiBaseUrl, String?) -> StudioApi = { base, token ->
            seenTokens += token
            when (base.port) {
                18001 -> object : StudioApi {
                    override suspend fun health(): ApiResult<HealthResponse> =
                        ApiResult.Success(HealthResponse())

                    override suspend fun status(): ApiResult<StatusResponse> =
                        ApiResult.Success(StatusResponse(authMode = "bearer"))

                    override suspend fun listDrafts(query: DraftQuery): ApiResult<DraftListResponse> {
                        startedA.complete(Unit)
                        return try {
                            CompletableDeferred<ApiResult<DraftListResponse>>().await()
                        } catch (e: CancellationException) {
                            cancelledA.complete(Unit)
                            throw e
                        }
                    }

                    override suspend fun getDraft(draftKey: String) = throw UnsupportedOperationException()
                }
                18002 -> object : StudioApi {
                    override suspend fun health(): ApiResult<HealthResponse> =
                        ApiResult.Success(HealthResponse())

                    override suspend fun status(): ApiResult<StatusResponse> =
                        ApiResult.Success(StatusResponse(authMode = "bearer"))

                    override suspend fun listDrafts(query: DraftQuery): ApiResult<DraftListResponse> =
                        ApiResult.Success(
                            DraftListResponse(
                                items = listOf(
                                    DraftSummaryDto(
                                        draftKey = "remote_b",
                                        title = "服务器 B",
                                        status = "pending_review",
                                    ),
                                ),
                            ),
                        )

                    override suspend fun getDraft(draftKey: String) = throw UnsupportedOperationException()
                }
                else -> object : StudioApi {
                    override suspend fun health(): ApiResult<HealthResponse> =
                        ApiResult.Success(HealthResponse())

                    override suspend fun status(): ApiResult<StatusResponse> =
                        ApiResult.Failure(ApiError.Unauthorized(401, "令牌缺失或无效"))

                    override suspend fun listDrafts(query: DraftQuery): ApiResult<DraftListResponse> =
                        throw UnsupportedOperationException()

                    override suspend fun getDraft(draftKey: String) = throw UnsupportedOperationException()
                }
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = ConnectionManager(repository, handler, scope)
        try {
            manager.refreshProfiles()
            assertEquals(3, manager.state.value.profiles.size)

            manager.connect(profileA)
            withTimeout(5_000) { startedA.await() }
            assertTrue(manager.state.value.isConnecting)
            assertTrue(manager.state.value.serverDrafts.isEmpty())

            manager.connect(profileB)
            withTimeout(5_000) { cancelledA.await() }
            val serverState = withTimeout(5_000) {
                manager.state.first { state ->
                    val mode = state.mode
                    mode is ConnectionMode.Server && mode.profileId == profileB.id
                }
            }
            assertEquals(listOf("remote_b"), serverState.serverDrafts.map { it.key })
            assertFalse(serverState.isConnecting)
            assertEquals(listOf<String?>("token-a", "token-b"), seenTokens)

            manager.connect(profileC)
            val failedState = withTimeout(5_000) {
                manager.state.first { state -> state.connectingProfileId == null && state.error != null }
            }
            assertEquals(ConnectionMode.Sample, failedState.mode)
            assertTrue(failedState.serverDrafts.isEmpty())
            assertTrue(failedState.error.orEmpty().contains("401"))

            manager.useSample()
            val sampleState = manager.state.value
            assertEquals(ConnectionMode.Sample, sampleState.mode)
            assertTrue(sampleState.serverDrafts.isEmpty())
            assertEquals(16, SampleDrafts.initial().size)
        } finally {
            scope.cancel()
        }
    }

    private class MemoryStorage : ProfileStorage {
        var profileJson: String? = null
        val secrets = linkedMapOf<String, String>()

        override suspend fun loadProfileJson(): String? = profileJson
        override suspend fun saveProfileJson(json: String) {
            profileJson = json
        }

        override suspend fun loadSecret(profileId: String, canonicalUrl: String): String? =
            secrets["$profileId|$canonicalUrl"]

        override suspend fun saveSecret(profileId: String, canonicalUrl: String, token: String) {
            secrets["$profileId|$canonicalUrl"] = token
        }

        override suspend fun deleteSecret(profileId: String, canonicalUrl: String) {
            secrets.remove("$profileId|$canonicalUrl")
        }
    }
}
