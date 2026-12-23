package io.muzimi.studio.shared.net

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.delete
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.content.ByteArrayContent
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.readUTF8Line
import io.muzimi.studio.shared.api.generated.AnalyticsImportRequest
import io.muzimi.studio.shared.api.generated.AnalyticsImportResponse
import io.muzimi.studio.shared.api.generated.AnalyticsQueryResponse
import io.muzimi.studio.shared.api.generated.AnalyticsSuggestRequest
import io.muzimi.studio.shared.api.generated.AnalyticsSuggestResponse
import io.muzimi.studio.shared.api.generated.CollectUploadResponse
import io.muzimi.studio.shared.api.generated.DraftAIReviseRequest
import io.muzimi.studio.shared.api.generated.DraftAIReviseResponse
import io.muzimi.studio.shared.api.generated.DraftCopyUpdateRequest
import io.muzimi.studio.shared.api.generated.DraftCopyUpdateResponse
import io.muzimi.studio.shared.api.generated.DraftDetailResponse
import io.muzimi.studio.shared.api.generated.DraftListResponse
import io.muzimi.studio.shared.api.generated.DraftPublishRequest
import io.muzimi.studio.shared.api.generated.DraftPublishResponse
import io.muzimi.studio.shared.api.generated.DraftRebuildPreviewRequest
import io.muzimi.studio.shared.api.generated.DraftRejectRequest
import io.muzimi.studio.shared.api.generated.DraftRejectResponse
import io.muzimi.studio.shared.api.generated.DraftSubmitRequest
import io.muzimi.studio.shared.api.generated.DraftSubmitResponse
import io.muzimi.studio.shared.api.generated.DraftTemplatePreviewRequest
import io.muzimi.studio.shared.api.generated.DraftTemplatePreviewResponse
import io.muzimi.studio.shared.api.generated.HealthResponse
import io.muzimi.studio.shared.api.generated.JobAcceptedResponse
import io.muzimi.studio.shared.api.generated.JobCancelResponse
import io.muzimi.studio.shared.api.generated.JobListResponse
import io.muzimi.studio.shared.api.generated.JobOut
import io.muzimi.studio.shared.api.generated.PackDetailResponse
import io.muzimi.studio.shared.api.generated.PackItemsPatchRequest
import io.muzimi.studio.shared.api.generated.PackItemsPatchResponse
import io.muzimi.studio.shared.api.generated.PackListResponse
import io.muzimi.studio.shared.api.generated.PackSyncRequest
import io.muzimi.studio.shared.api.generated.PackSyncResponse
import io.muzimi.studio.shared.api.generated.PipelineCollectRequest
import io.muzimi.studio.shared.api.generated.PipelineConvertRequest
import io.muzimi.studio.shared.api.generated.PipelineDraftBuildRequest
import io.muzimi.studio.shared.api.generated.PipelinePackPlanRequest
import io.muzimi.studio.shared.api.generated.PipelineTagRequest
import io.muzimi.studio.shared.api.generated.ReviewEventListResponse
import io.muzimi.studio.shared.api.generated.RevisionListResponse
import io.muzimi.studio.shared.api.generated.RevisionRestoreResponse
import io.muzimi.studio.shared.api.generated.StatusResponse
import io.muzimi.studio.shared.api.generated.StickerListResponse
import io.muzimi.studio.shared.api.generated.StickerTagPatchRequest
import io.muzimi.studio.shared.api.generated.StickerTagPatchResponse
import io.muzimi.studio.shared.jobs.SseDecoder
import io.muzimi.studio.shared.jobs.SseFrame
import io.muzimi.studio.shared.jobs.SseLineResult
import io.muzimi.studio.shared.pipeline.CollectAction
import io.muzimi.studio.shared.upload.StreamingMultipartContent
import io.muzimi.studio.shared.upload.UploadFile
import io.muzimi.studio.shared.upload.UploadInputException
import io.muzimi.studio.shared.upload.UploadLimitExceededException
import io.muzimi.studio.shared.upload.newMultipartBoundary
import io.muzimi.studio.shared.upload.validateUploadFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

val ApiJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/** Shared client configuration. Redirects are disabled; no retry or logging plugins are installed. */
fun HttpClientConfig<*>.configureApiClient() {
    expectSuccess = false
    followRedirects = false
    install(ContentNegotiation) {
        json(ApiJson)
    }
}

expect fun createPlatformHttpClient(): HttpClient

sealed interface ApiError {
    data class Unauthorized(
        val status: Int,
        val message: String,
        val detail: JsonElement? = null,
    ) : ApiError

    data class Http(
        val status: Int,
        val message: String,
        val code: String? = null,
        val detail: JsonElement? = null,
    ) : ApiError

    data class Network(val message: String) : ApiError
    data class Protocol(val message: String) : ApiError
    data class InvalidRequest(val message: String) : ApiError
}

fun ApiError.userMessage(): String = when (this) {
    is ApiError.Unauthorized -> "401 未授权：$message"
    is ApiError.Http -> "HTTP $status：$message"
    is ApiError.Network -> "网络错误：$message"
    is ApiError.Protocol -> "数据解析错误：$message"
    is ApiError.InvalidRequest -> "请求无效：$message"
}

sealed interface ApiResult<out T> {
    data class Success<T>(val value: T) : ApiResult<T>
    data class Failure(val error: ApiError) : ApiResult<Nothing>
}

val ApiResult<*>.isSuccess: Boolean get() = this is ApiResult.Success<*>

data class DraftQuery(
    val artist: String? = null,
    val character: String? = null,
    val status: String? = null,
    val isStale: Boolean? = null,
    val limit: Int? = null,
    val offset: Int? = null,
) {
    internal fun toQueryMap(): Map<String, String?> = linkedMapOf(
        "artist" to artist,
        "character" to character,
        "status" to status,
        "is_stale" to isStale?.toString(),
        "limit" to limit?.toString(),
        "offset" to offset?.toString(),
    ).filterValues { it != null }
}

/** Reusable API surface for later phases; Phase 3a implements the contract foundation. */
interface StudioApi {
    suspend fun health(): ApiResult<HealthResponse>
    suspend fun status(): ApiResult<StatusResponse>
    suspend fun listDrafts(query: DraftQuery = DraftQuery()): ApiResult<DraftListResponse>
    suspend fun getDraft(draftKey: String): ApiResult<DraftDetailResponse>
    fun close() {}
}

/**
 * Ktor-backed Contract A client. The token is only attached to same-origin requests whose
 * route requires auth (never to `/api/v1/health`, never in the URL, never across redirects).
 */
class MuzimiApiClient(
    private val baseUrl: ApiBaseUrl,
    private val token: String? = null,
    private val httpClient: HttpClient = createPlatformHttpClient(),
    private val json: Json = ApiJson,
) : StudioApi, ReviewApi, PackApi, JobApi, PipelineApi, AnalyticsApi, TransferApi {

    internal suspend fun studioRequest(
        path: String,
        method: HttpMethod = HttpMethod.Get,
        body: JsonObject? = null,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<JsonObject> {
        val resource = path.removePrefix("/api/v1/").substringBefore('/')
        if (resource !in setOf("workflows", "ideas", "publications", "stickers", "drafts", "packs") ||
            (method != HttpMethod.Get && resource in setOf("drafts", "packs", "stickers"))) {
            return ApiResult.Failure(ApiError.InvalidRequest("请使用专用操作接口"))
        }
        return execute(method, path, query, body, JsonObject.serializer())
    }

    override suspend fun health(): ApiResult<HealthResponse> =
        execute(HttpMethod.Get, ApiRoutes.healthPath(), responseSerializer = HealthResponse.serializer())

    override suspend fun status(): ApiResult<StatusResponse> =
        execute(HttpMethod.Get, ApiRoutes.statusPath(), responseSerializer = StatusResponse.serializer())

    override suspend fun listDrafts(query: DraftQuery): ApiResult<DraftListResponse> =
        execute(
            HttpMethod.Get,
            ApiRoutes.draftsPath(),
            query = query.toQueryMap(),
            responseSerializer = DraftListResponse.serializer(),
        )

    override suspend fun getDraft(draftKey: String): ApiResult<DraftDetailResponse> =
        execute(
            HttpMethod.Get,
            ApiRoutes.draftPath(draftKey),
            responseSerializer = DraftDetailResponse.serializer(),
        )

    override suspend fun submitDraft(draftKey: String, note: String): ApiResult<DraftSubmitResponse> =
        postJson(
            ApiRoutes.submitPath(draftKey),
            DraftSubmitRequest(note = note),
            DraftSubmitRequest.serializer(),
            DraftSubmitResponse.serializer(),
        )

    override suspend fun rejectDraft(
        draftKey: String,
        feedback: String,
        scope: String,
        autoRevise: Boolean,
    ): ApiResult<DraftRejectResponse> = postJson(
        ApiRoutes.rejectPath(draftKey),
        DraftRejectRequest(feedback = feedback, scope = scope, autoRevise = autoRevise),
        DraftRejectRequest.serializer(),
        DraftRejectResponse.serializer(),
    )

    override suspend fun updateDraftCopy(
        draftKey: String,
        telegramHtml: String,
        note: String,
    ): ApiResult<DraftCopyUpdateResponse> = putJson(
        ApiRoutes.copyPath(draftKey),
        DraftCopyUpdateRequest(telegramHtml = telegramHtml, note = note),
        DraftCopyUpdateRequest.serializer(),
        DraftCopyUpdateResponse.serializer(),
    )

    override suspend fun reviseDraftCopy(
        draftKey: String,
        feedback: String,
        provider: String?,
        model: String?,
    ): ApiResult<DraftAIReviseResponse> = postJson(
        ApiRoutes.reviseCopyPath(draftKey),
        DraftAIReviseRequest(
            feedback = feedback,
            provider = provider,
            model = model,
            apply = false,
        ),
        DraftAIReviseRequest.serializer(),
        DraftAIReviseResponse.serializer(),
    )

    override suspend fun rebuildDraftPreview(
        draftKey: String,
        request: DraftRebuildPreviewRequest,
    ): ApiResult<JobAcceptedResponse> = postJson(
        ApiRoutes.rebuildPreviewPath(draftKey),
        request,
        DraftRebuildPreviewRequest.serializer(),
        JobAcceptedResponse.serializer(),
    )

    override suspend fun listDraftRevisions(draftKey: String): ApiResult<RevisionListResponse> =
        execute(
            HttpMethod.Get,
            ApiRoutes.revisionsPath(draftKey),
            responseSerializer = RevisionListResponse.serializer(),
        )

    override suspend fun restoreDraftRevision(
        draftKey: String,
        revisionId: Int,
    ): ApiResult<RevisionRestoreResponse> =
        execute(
            HttpMethod.Post,
            ApiRoutes.restoreRevisionPath(draftKey, revisionId),
            responseSerializer = RevisionRestoreResponse.serializer(),
        )

    override suspend fun listPacks(query: PackQuery): ApiResult<PackListResponse> =
        execute(
            HttpMethod.Get,
            ApiRoutes.packsPath(),
            query = query.toQueryMap(),
            responseSerializer = PackListResponse.serializer(),
        )

    override suspend fun getPackDetail(packId: String): ApiResult<PackDetailResponse> =
        execute(
            HttpMethod.Get,
            ApiRoutes.packPath(packId),
            responseSerializer = PackDetailResponse.serializer(),
        )

    override suspend fun patchPackItems(
        packId: String,
        request: PackItemsPatchRequest,
    ): ApiResult<PackItemsPatchResponse> = patchJson(
        ApiRoutes.packItemsPath(packId),
        request,
        PackItemsPatchRequest.serializer(),
        PackItemsPatchResponse.serializer(),
    )

    override suspend fun syncPack(
        packId: String,
        request: PackSyncRequest,
    ): ApiResult<PackSyncResponse> = postJson(
        ApiRoutes.packSyncPath(packId),
        request,
        PackSyncRequest.serializer(),
        PackSyncResponse.serializer(),
    )

    override suspend fun downloadPackCsv(query: PackCsvQuery): ApiResult<String> =
        executeText(
            HttpMethod.Get,
            ApiRoutes.packCsvPath(),
            query = query.toQueryMap(),
        )

    override suspend fun listStickers(query: StickerQuery): ApiResult<StickerListResponse> =
        execute(
            HttpMethod.Get,
            ApiRoutes.stickersPath(),
            query = query.toQueryMap(),
            responseSerializer = StickerListResponse.serializer(),
        )

    override suspend fun patchStickerTags(
        itemKey: String,
        request: StickerTagPatchRequest,
    ): ApiResult<StickerTagPatchResponse> = patchJson(
        ApiRoutes.stickerTagsPath(itemKey),
        request,
        StickerTagPatchRequest.serializer(),
        StickerTagPatchResponse.serializer(),
    )

    override suspend fun publishDraft(
        draftKey: String,
        request: DraftPublishRequest,
    ): ApiResult<DraftPublishResponse> {
        val raw = postJson(
            ApiRoutes.publishPath(draftKey),
            request,
            DraftPublishRequest.serializer(),
            JsonObject.serializer(),
        )
        return when (raw) {
            is ApiResult.Failure -> raw
            is ApiResult.Success -> {
                // Older servers predate `valid`; keep their behavior (error_msg/warnings decide)
                // while still trusting an explicit `valid=false` from newer servers.
                val normalized = if ("valid" in raw.value) {
                    raw.value
                } else {
                    JsonObject(raw.value + ("valid" to JsonPrimitive(true)))
                }
                try {
                    ApiResult.Success(json.decodeFromJsonElement(DraftPublishResponse.serializer(), normalized))
                } catch (_: Exception) {
                    ApiResult.Failure(ApiError.Protocol("响应解析失败"))
                }
            }
        }
    }

    override suspend fun listDraftEvents(draftKey: String): ApiResult<ReviewEventListResponse> =
        execute(
            HttpMethod.Get,
            ApiRoutes.eventsPath(draftKey),
            responseSerializer = ReviewEventListResponse.serializer(),
        )

    override suspend fun previewDraftTemplate(
        draftKey: String,
        request: DraftTemplatePreviewRequest,
    ): ApiResult<DraftTemplatePreviewResponse> = postJson(
        ApiRoutes.templatePreviewPath(draftKey),
        request,
        DraftTemplatePreviewRequest.serializer(),
        DraftTemplatePreviewResponse.serializer(),
    )

    override suspend fun uploadCollect(
        files: List<UploadFile>,
        request: CollectUploadRequest,
        onProgress: (sentBytes: Long, totalBytes: Long?) -> Unit,
    ): ApiResult<CollectUploadResponse> {
        validateUploadFiles(files)?.let { message ->
            return ApiResult.Failure(ApiError.InvalidRequest(message))
        }
        val apiPath = ApiRoutes.collectUploadPath()
        val route = ApiRoutes.match(HttpMethod.Post, apiPath)
            ?: return ApiResult.Failure(ApiError.InvalidRequest("未在契约中定义的接口：POST $apiPath"))
        val target = try {
            baseUrl.resolve(apiPath)
        } catch (e: ApiRequestException) {
            return ApiResult.Failure(ApiError.InvalidRequest(e.message ?: "请求路径无效"))
        }
        val sameOrigin = baseUrl.isSameOrigin(target)
        val sendAuth = route.requiresAuth && !token.isNullOrBlank() && sameOrigin
        val content = StreamingMultipartContent(
            boundary = newMultipartBoundary(),
            fields = request.multipartFields(),
            files = files,
            onProgress = onProgress,
        )
        return try {
            val response = httpClient.request(target) {
                this.method = HttpMethod.Post
                accept(ContentType.Application.Json)
                if (sendAuth) {
                    header(HttpHeaders.Authorization, "Bearer ${token.orEmpty()}")
                }
                setBody(content)
            }
            val status = response.status.value
            val text = response.bodyAsText()
            if (status !in 200..299) {
                return ApiResult.Failure(parseError(status, text))
            }
            if (text.isBlank()) {
                return ApiResult.Failure(ApiError.Protocol("服务器返回空响应"))
            }
            val element = try {
                json.parseToJsonElement(text)
            } catch (e: Exception) {
                return ApiResult.Failure(ApiError.Protocol("响应解析失败"))
            }
            if (element !is JsonObject) {
                return ApiResult.Failure(ApiError.Protocol("响应格式不符合契约"))
            }
            try {
                ApiResult.Success(json.decodeFromJsonElement(CollectUploadResponse.serializer(), element))
            } catch (e: Exception) {
                ApiResult.Failure(ApiError.Protocol("响应解析失败"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val limit = e.findCause<UploadLimitExceededException>()
            if (limit != null) {
                ApiResult.Failure(ApiError.InvalidRequest(limit.message ?: "文件超过 50 MiB"))
            } else {
                val input = e.findCause<UploadInputException>()
                if (input != null) {
                    ApiResult.Failure(ApiError.InvalidRequest(input.message ?: "无法读取所选文件"))
                } else {
                    ApiResult.Failure(ApiError.Network("上传请求失败"))
                }
            }
        }
    }

    private inline fun <reified T : Throwable> Throwable.findCause(): T? {
        var current: Throwable? = this
        var depth = 0
        while (current != null && depth < 8) {
            if (current is T) return current
            current = current.cause
            depth += 1
        }
        return null
    }

    override suspend fun collectAction(
        action: CollectAction,
        request: PipelineCollectRequest,
    ): ApiResult<JobAcceptedResponse> = postJson(
        ApiRoutes.collectActionPath(action),
        request,
        PipelineCollectRequest.serializer(),
        JobAcceptedResponse.serializer(),
    )

    override suspend fun convert(request: PipelineConvertRequest): ApiResult<JobAcceptedResponse> =
        postJson(
            ApiRoutes.convertPath(),
            request,
            PipelineConvertRequest.serializer(),
            JobAcceptedResponse.serializer(),
        )

    override suspend fun tag(request: PipelineTagRequest): ApiResult<JobAcceptedResponse> =
        postJson(
            ApiRoutes.tagPath(),
            request,
            PipelineTagRequest.serializer(),
            JobAcceptedResponse.serializer(),
        )

    override suspend fun planPack(request: PipelinePackPlanRequest): ApiResult<JobAcceptedResponse> =
        postJson(
            ApiRoutes.packPlanPath(),
            request,
            PipelinePackPlanRequest.serializer(),
            JobAcceptedResponse.serializer(),
        )

    override suspend fun buildDrafts(request: PipelineDraftBuildRequest): ApiResult<JobAcceptedResponse> =
        postJson(
            ApiRoutes.draftBuildPath(),
            request,
            PipelineDraftBuildRequest.serializer(),
            JobAcceptedResponse.serializer(),
        )

    override suspend fun importAnalytics(
        request: AnalyticsImportRequest,
    ): ApiResult<AnalyticsImportResponse> = postJson(
        ApiRoutes.analyticsImportPath(),
        request,
        AnalyticsImportRequest.serializer(),
        AnalyticsImportResponse.serializer(),
    )

    override suspend fun queryAnalytics(query: AnalyticsQuery): ApiResult<AnalyticsQueryResponse> =
        execute(
            HttpMethod.Get,
            ApiRoutes.analyticsPath(),
            query = query.toQueryMap(),
            responseSerializer = AnalyticsQueryResponse.serializer(),
        )

    override suspend fun suggestAnalytics(
        request: AnalyticsSuggestRequest,
    ): ApiResult<AnalyticsSuggestResponse> = postJson(
        ApiRoutes.analyticsSuggestPath(),
        request,
        AnalyticsSuggestRequest.serializer(),
        AnalyticsSuggestResponse.serializer(),
    )

    override suspend fun listJobs(query: JobQuery): ApiResult<JobListResponse> =
        execute(
            HttpMethod.Get,
            ApiRoutes.jobsPath(),
            query = query.toQueryMap(),
            responseSerializer = JobListResponse.serializer(),
        )

    override suspend fun getJob(jobId: String): ApiResult<JobOut> =
        execute(
            HttpMethod.Get,
            ApiRoutes.jobPath(jobId),
            responseSerializer = JobOut.serializer(),
        )

    override suspend fun cancelJob(jobId: String): ApiResult<JobCancelResponse> =
        execute(
            HttpMethod.Post,
            ApiRoutes.jobCancelPath(jobId),
            responseSerializer = JobCancelResponse.serializer(),
        )

    override suspend fun streamJobEvents(
        jobId: String,
        lastEventId: Long?,
        onOpen: suspend () -> Unit,
        onHeartbeat: suspend () -> Unit,
        onEvent: suspend (SseFrame) -> Boolean,
        heartbeatTimeoutMillis: Long,
    ): ApiResult<Unit> {
        val apiPath = ApiRoutes.jobEventsPath(jobId)
        val route = ApiRoutes.match(HttpMethod.Get, apiPath)
            ?: return ApiResult.Failure(ApiError.InvalidRequest("未在契约中定义的接口：GET $apiPath"))
        val target = try {
            baseUrl.resolve(apiPath)
        } catch (e: ApiRequestException) {
            return ApiResult.Failure(ApiError.InvalidRequest(e.message ?: "请求路径无效"))
        }
        val sameOrigin = baseUrl.isSameOrigin(target)
        val sendAuth = route.requiresAuth && !token.isNullOrBlank() && sameOrigin
        val timeoutMillis = heartbeatTimeoutMillis.coerceAtLeast(1L)
        return try {
            httpClient.prepareGet(target) {
                header(HttpHeaders.Accept, "text/event-stream")
                header("Cache-Control", "no-cache")
                if (sendAuth) {
                    header(HttpHeaders.Authorization, "Bearer ${token.orEmpty()}")
                }
                if (lastEventId != null && lastEventId >= 0) {
                    header("Last-Event-ID", lastEventId.toString())
                }
            }.execute<ApiResult<Unit>> { response ->
                val status = response.status.value
                if (status !in 200..299) {
                    return@execute ApiResult.Failure(parseError(status, response.bodyAsText()))
                }
                val contentType = response.headers[HttpHeaders.ContentType]
                if (contentType != null && !contentType.startsWith("text/event-stream", ignoreCase = true)) {
                    return@execute ApiResult.Failure(ApiError.Protocol("事件流响应类型不符合契约"))
                }
                try {
                    onOpen()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@execute ApiResult.Failure(ApiError.Protocol("事件流初始化失败"))
                }
                val channel = response.bodyAsChannel()
                val decoder = SseDecoder()
                while (true) {
                    val line = withTimeoutOrNull(timeoutMillis) { channel.readUTF8Line() }
                    if (line == null) {
                        if (channel.isClosedForRead) break
                        return@execute ApiResult.Failure(ApiError.Network("事件流心跳超时"))
                    }
                    when (val decoded = decoder.feedLine(line)) {
                        SseLineResult.None -> Unit
                        SseLineResult.Heartbeat -> {
                            try {
                                onHeartbeat()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                return@execute ApiResult.Failure(ApiError.Protocol("心跳处理失败"))
                            }
                        }
                        is SseLineResult.Dispatch -> {
                            val shouldContinue = try {
                                onEvent(decoded.frame)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                return@execute ApiResult.Failure(ApiError.Protocol("事件处理失败"))
                            }
                            if (!shouldContinue) break
                        }
                    }
                }
                ApiResult.Success(Unit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Failure(ApiError.Network("事件流连接失败"))
        }
    }

    override suspend fun createTransfer(request: JsonObject): ApiResult<JsonObject> =
        execute(
            HttpMethod.Post,
            ApiRoutes.transfersPath(),
            body = request,
            responseSerializer = JsonObject.serializer(),
        )

    override suspend fun getTransfer(transferId: String): ApiResult<JsonObject> =
        execute(
            HttpMethod.Get,
            ApiRoutes.transferPath(transferId),
            responseSerializer = JsonObject.serializer(),
        )

    override suspend fun putTransferChunk(
        transferId: String,
        index: Int,
        offset: Long,
        bytes: ByteArray,
    ): ApiResult<JsonObject> {
        val concretePath = ApiRoutes.transferFileChunkPath(transferId, index)
        val route = ApiRoutes.match(HttpMethod.Put, concretePath)
            ?: return ApiResult.Failure(ApiError.InvalidRequest("未在契约中定义的接口：PUT $concretePath"))
        val target = try {
            baseUrl.resolve(concretePath) + "?offset=" + offset.toString()
        } catch (e: ApiRequestException) {
            return ApiResult.Failure(ApiError.InvalidRequest(e.message ?: "请求路径无效"))
        }
        val sameOrigin = baseUrl.isSameOrigin(target)
        val sendAuth = route.requiresAuth && !token.isNullOrBlank() && sameOrigin
        return try {
            val response = httpClient.request(target) {
                this.method = HttpMethod.Put
                accept(ContentType.Application.Json)
                if (sendAuth) {
                    header(HttpHeaders.Authorization, "Bearer ${token.orEmpty()}")
                }
                setBody(ByteArrayContent(bytes, ContentType.parse("application/octet-stream")))
            }
            val status = response.status.value
            val text = response.bodyAsText()
            if (status !in 200..299) {
                return ApiResult.Failure(parseError(status, text))
            }
            val element = try {
                json.parseToJsonElement(text)
            } catch (_: Exception) {
                return ApiResult.Failure(ApiError.Protocol("响应解析失败"))
            }
            if (element !is JsonObject) {
                return ApiResult.Failure(ApiError.Protocol("响应格式不符合契约"))
            }
            ApiResult.Success(element)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ApiResult.Failure(ApiError.Network("分片上传请求失败"))
        }
    }

    override suspend fun completeTransfer(transferId: String): ApiResult<JsonObject> =
        execute(
            HttpMethod.Post,
            ApiRoutes.transferCompletePath(transferId),
            responseSerializer = JsonObject.serializer(),
        )

    override suspend fun deleteTransfer(transferId: String): ApiResult<Unit> {
        val concretePath = ApiRoutes.transferPath(transferId)
        val route = ApiRoutes.match(HttpMethod.Delete, concretePath)
            ?: return ApiResult.Failure(ApiError.InvalidRequest("未在契约中定义的接口：DELETE $concretePath"))
        val target = try {
            baseUrl.resolve(concretePath)
        } catch (e: ApiRequestException) {
            return ApiResult.Failure(ApiError.InvalidRequest(e.message ?: "请求路径无效"))
        }
        val sameOrigin = baseUrl.isSameOrigin(target)
        val sendAuth = route.requiresAuth && !token.isNullOrBlank() && sameOrigin
        return try {
            val response = httpClient.request(target) {
                this.method = HttpMethod.Delete
                if (sendAuth) {
                    header(HttpHeaders.Authorization, "Bearer ${token.orEmpty()}")
                }
            }
            val status = response.status.value
            if (status !in 200..299) {
                return ApiResult.Failure(parseError(status, response.bodyAsText()))
            }
            ApiResult.Success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ApiResult.Failure(ApiError.Network("取消传输请求失败"))
        }
    }

    suspend fun getJson(
        path: String,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<JsonElement> = execute(HttpMethod.Get, path, query, null, JsonElement.serializer())

    suspend fun <T> getJson(
        path: String,
        responseSerializer: KSerializer<T>,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<T> = execute(HttpMethod.Get, path, query, null, responseSerializer)

    suspend fun postJson(
        path: String,
        body: JsonElement,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<JsonElement> = execute(HttpMethod.Post, path, query, body, JsonElement.serializer())

    suspend fun <T> postJson(
        path: String,
        body: JsonElement,
        responseSerializer: KSerializer<T>,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<T> = execute(HttpMethod.Post, path, query, body, responseSerializer)

    suspend fun <B, T> postJson(
        path: String,
        body: B,
        bodySerializer: KSerializer<B>,
        responseSerializer: KSerializer<T>,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<T> = postJson(path, json.encodeToJsonElement(bodySerializer, body), responseSerializer, query)

    suspend fun putJson(
        path: String,
        body: JsonElement,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<JsonElement> = execute(HttpMethod.Put, path, query, body, JsonElement.serializer())

    suspend fun <T> putJson(
        path: String,
        body: JsonElement,
        responseSerializer: KSerializer<T>,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<T> = execute(HttpMethod.Put, path, query, body, responseSerializer)

    suspend fun <B, T> putJson(
        path: String,
        body: B,
        bodySerializer: KSerializer<B>,
        responseSerializer: KSerializer<T>,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<T> = putJson(path, json.encodeToJsonElement(bodySerializer, body), responseSerializer, query)

    suspend fun patchJson(
        path: String,
        body: JsonElement,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<JsonElement> = execute(HttpMethod.Patch, path, query, body, JsonElement.serializer())

    suspend fun <T> patchJson(
        path: String,
        body: JsonElement,
        responseSerializer: KSerializer<T>,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<T> = execute(HttpMethod.Patch, path, query, body, responseSerializer)

    suspend fun <B, T> patchJson(
        path: String,
        body: B,
        bodySerializer: KSerializer<B>,
        responseSerializer: KSerializer<T>,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<T> = patchJson(path, json.encodeToJsonElement(bodySerializer, body), responseSerializer, query)

    override fun close() {
        httpClient.close()
    }

    private suspend fun executeText(
        method: HttpMethod,
        concretePath: String,
        query: Map<String, String?> = emptyMap(),
    ): ApiResult<String> {
        val route = ApiRoutes.match(method, concretePath)
            ?: return ApiResult.Failure(ApiError.InvalidRequest("未在契约中定义的接口：${method.value} $concretePath"))
        val target = try {
            val resolved = baseUrl.resolve(concretePath)
            appendQuery(resolved, query)
        } catch (e: ApiRequestException) {
            return ApiResult.Failure(ApiError.InvalidRequest(e.message ?: "请求路径无效"))
        }
        val sameOrigin = baseUrl.isSameOrigin(target)
        val sendAuth = route.requiresAuth && !token.isNullOrBlank() && sameOrigin
        return try {
            val response = httpClient.request(target) {
                this.method = method
                header(HttpHeaders.Accept, "text/csv")
                if (sendAuth) {
                    header(HttpHeaders.Authorization, "Bearer ${token.orEmpty()}")
                }
            }
            val status = response.status.value
            val text = response.bodyAsText()
            if (status !in 200..299) {
                return ApiResult.Failure(parseError(status, text))
            }
            val contentType = response.headers[HttpHeaders.ContentType]
            if (contentType != null && !contentType.startsWith("text/csv", ignoreCase = true)) {
                return ApiResult.Failure(ApiError.Protocol("CSV 响应类型不符合契约"))
            }
            ApiResult.Success(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Failure(ApiError.Network("网络请求失败"))
        }
    }

    private suspend fun <T> execute(
        method: HttpMethod,
        concretePath: String,
        query: Map<String, String?> = emptyMap(),
        body: JsonElement? = null,
        responseSerializer: KSerializer<T>,
    ): ApiResult<T> {
        val route = ApiRoutes.match(method, concretePath)
            ?: return ApiResult.Failure(ApiError.InvalidRequest("未在契约中定义的接口：${method.value} $concretePath"))
        val target = try {
            val resolved = baseUrl.resolve(concretePath)
            appendQuery(resolved, query)
        } catch (e: ApiRequestException) {
            return ApiResult.Failure(ApiError.InvalidRequest(e.message ?: "请求路径无效"))
        }
        val sameOrigin = baseUrl.isSameOrigin(target)
        val sendAuth = route.requiresAuth && !token.isNullOrBlank() && sameOrigin
        return try {
            val response = httpClient.request(target) {
                this.method = method
                accept(ContentType.Application.Json)
                if (sendAuth) {
                    header(HttpHeaders.Authorization, "Bearer ${token.orEmpty()}")
                }
                if (body != null) {
                    val payload = json.encodeToString(JsonElement.serializer(), body)
                    setBody(TextContent(payload, ContentType.Application.Json))
                }
            }
            val status = response.status.value
            val text = response.bodyAsText()
            if (status !in 200..299) {
                return ApiResult.Failure(parseError(status, text))
            }
            if (status == 204 || text.isBlank()) {
                return ApiResult.Failure(ApiError.Protocol("服务器返回空响应"))
            }
            val element = try {
                json.parseToJsonElement(text)
            } catch (e: Exception) {
                return ApiResult.Failure(ApiError.Protocol("响应解析失败"))
            }
            if (element !is JsonObject) {
                return ApiResult.Failure(ApiError.Protocol("响应格式不符合契约"))
            }
            try {
                ApiResult.Success(json.decodeFromJsonElement(responseSerializer, element))
            } catch (e: Exception) {
                ApiResult.Failure(ApiError.Protocol("响应解析失败"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Failure(ApiError.Network("网络请求失败"))
        }
    }

    private fun appendQuery(url: String, query: Map<String, String?>): String {
        if (query.isEmpty()) return url
        val parts = query.entries.mapNotNull { (key, value) ->
            if (value == null) null else "${encodeQueryComponent(key)}=${encodeQueryComponent(value)}"
        }
        return if (parts.isEmpty()) url else url + "?" + parts.joinToString("&")
    }

    private fun parseError(status: Int, text: String): ApiError {
        val element = runCatching { json.parseToJsonElement(text) }.getOrNull()
        val obj = element as? JsonObject
        val detail = obj?.get("detail")
        val message = sequenceOf("message", "error", "detail")
            .mapNotNull { key -> (obj?.get(key) as? JsonPrimitive)?.contentOrNull }
            .firstOrNull()
            ?: when (status) {
                401 -> "令牌缺失或无效"
                403 -> "无权限访问"
                404 -> "资源不存在"
                else -> "请求失败"
            }
        val code = sequenceOf("code", "error_code")
            .mapNotNull { key -> (obj?.get(key) as? JsonPrimitive)?.contentOrNull }
            .firstOrNull()
        val safeMessage = redact(message.take(300))
        val safeCode = code?.let(::redact)
        return when {
            status == 401 -> ApiError.Unauthorized(status, safeMessage, detail)
            status in 300..399 -> ApiError.Http(status, "重定向已禁用", safeCode, detail)
            else -> ApiError.Http(status, safeMessage, safeCode, detail)
        }
    }

    private fun redact(text: String): String {
        val secret = token?.takeIf { it.isNotBlank() } ?: return text
        return text.replace(secret, "***")
    }
}
