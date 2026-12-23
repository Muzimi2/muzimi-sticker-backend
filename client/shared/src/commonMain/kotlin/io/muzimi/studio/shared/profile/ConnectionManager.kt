package io.muzimi.studio.shared.profile

import io.muzimi.studio.shared.analytics.AnalyticsClient
import io.muzimi.studio.shared.api.generated.AnalyticsImportRequest
import io.muzimi.studio.shared.api.generated.AnalyticsImportResponse
import io.muzimi.studio.shared.api.generated.AnalyticsQueryResponse
import io.muzimi.studio.shared.api.generated.AnalyticsSuggestRequest
import io.muzimi.studio.shared.api.generated.AnalyticsSuggestResponse
import io.muzimi.studio.shared.api.generated.CollectUploadResponse
import io.muzimi.studio.shared.api.generated.DraftAIReviseResponse
import io.muzimi.studio.shared.api.generated.DraftCopyUpdateResponse
import io.muzimi.studio.shared.api.generated.DraftDetailResponse
import io.muzimi.studio.shared.api.generated.DraftListResponse as DraftListResponseDto
import io.muzimi.studio.shared.api.generated.DraftPublishRequest
import io.muzimi.studio.shared.api.generated.DraftPublishResponse
import io.muzimi.studio.shared.api.generated.DraftRebuildPreviewRequest
import io.muzimi.studio.shared.api.generated.DraftRejectResponse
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
import io.muzimi.studio.shared.jobs.SseFrame
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.net.AnalyticsApi
import io.muzimi.studio.shared.net.AnalyticsQuery
import io.muzimi.studio.shared.net.ApiBaseUrl
import io.muzimi.studio.shared.net.ApiConfigException
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.DraftQuery
import io.muzimi.studio.shared.net.JobApi
import io.muzimi.studio.shared.net.JobClient
import io.muzimi.studio.shared.net.JobQuery
import io.muzimi.studio.shared.net.MuzimiApiClient
import io.muzimi.studio.shared.net.PackApi
import io.muzimi.studio.shared.net.PackCsvQuery
import io.muzimi.studio.shared.net.PackQuery
import io.muzimi.studio.shared.net.PackReadApi
import io.muzimi.studio.shared.net.PipelineApi
import io.muzimi.studio.shared.net.PipelineClient
import io.muzimi.studio.shared.net.ReviewApi
import io.muzimi.studio.shared.net.StickerQuery
import io.muzimi.studio.shared.net.StudioApi
import io.muzimi.studio.shared.net.TransferApi
import io.muzimi.studio.shared.net.TransferClient
import io.muzimi.studio.shared.net.toReviewDraft
import io.muzimi.studio.shared.net.userMessage
import io.muzimi.studio.shared.pack.PackClient
import io.muzimi.studio.shared.pipeline.CollectAction
import io.muzimi.studio.shared.review.ReviewClient
import io.muzimi.studio.shared.upload.UploadFile
import io.muzimi.studio.shared.review.ReviewDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

sealed interface ConnectionMode {
    data object Sample : ConnectionMode
    data class Server(
        val profileId: String,
        val profileName: String,
        val baseUrl: String,
        val generation: Long = 0,
        val isRemote: Boolean = false,
    ) : ConnectionMode
}

data class ConnectionState(
    val profiles: List<ApiProfile> = emptyList(),
    val mode: ConnectionMode = ConnectionMode.Sample,
    /** Drafts from the active server profile only; never mixed with sample drafts. */
    val serverDrafts: List<ReviewDraft> = emptyList(),
    val connectingProfileId: String? = null,
    val error: String? = null,
) {
    val isServerMode: Boolean get() = mode is ConnectionMode.Server
    val isConnecting: Boolean get() = connectingProfileId != null
}

data class ConnectionTestResult(
    val ok: Boolean,
    val unauthorized: Boolean,
    val message: String,
    val health: HealthResponse? = null,
    val status: StatusResponse? = null,
)

private class LoadedServer(
    val api: StudioApi,
    val base: ApiBaseUrl,
    val token: String?,
    val drafts: List<ReviewDraft>,
)

/**
 * Owns profile selection and the single active server-loading job. Switching profiles or
 * returning to sample mode cancels the previous job, releases the active API/media clients,
 * and bumps a generation token so stale responses can never overwrite the current selection.
 */
class ConnectionManager(
    private val repository: ProfileRepository,
    private val apiFactory: (ApiBaseUrl, String?) -> StudioApi = { base, token -> MuzimiApiClient(base, token) },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val mediaSessionFactory: (ApiBaseUrl, String?) -> MediaSession = { base, token ->
        MediaSession(base, token)
    },
) {
    private val _state = MutableStateFlow(ConnectionState())
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private var activeJob: Job? = null
    private var generation: Long = 0L
    private var activeApi: StudioApi? = null
    private var activeMedia: MediaSession? = null
    private var activeProfileIdValue: String? = null
    private var activeServerKeyValue: String? = null

    suspend fun refreshProfiles() {
        val profiles = repository.list()
        _state.update { it.copy(profiles = profiles) }
    }

    suspend fun saveProfile(
        editingId: String?,
        name: String,
        baseUrl: String,
        allowLanHttp: Boolean,
        token: String?,
        remoteUrl: String? = null,
        remoteToken: String? = null,
    ): Result<ApiProfile> = runCatching {
        val pin = if (!remoteUrl.isNullOrBlank()) {
            val result = testProfile(baseUrl, allowLanHttp, editingId, token, remoteUrl, remoteToken)
            if (!result.ok) throw ProfileException(result.message)
            result.status?.instanceId
        } else null
        val saved = repository.save(editingId, name, baseUrl, allowLanHttp, token, remoteUrl, remoteToken, pin)
        if (activeProfileId() == saved.id || _state.value.connectingProfileId == saved.id) {
            useSample()
        }
        refreshProfiles()
        saved
    }

    suspend fun clearToken(id: String): Result<ApiProfile> = runCatching {
        if (activeProfileId() == id || _state.value.connectingProfileId == id) useSample()
        val saved = repository.clearToken(id)
        refreshProfiles()
        saved
    }

    suspend fun deleteProfile(id: String): Result<Unit> = runCatching {
        repository.delete(id)
        if (activeProfileId() == id || _state.value.connectingProfileId == id) {
            useSample()
        }
        refreshProfiles()
    }

    suspend fun hasToken(profile: ApiProfile): Boolean = repository.hasToken(profile)

    suspend fun testProfile(
        baseUrlRaw: String,
        allowLanHttp: Boolean,
        profileId: String? = null,
        tokenOverride: String? = null,
        remoteUrl: String? = null,
        remoteTokenOverride: String? = null,
    ): ConnectionTestResult {
        try {
            val base = ApiBaseUrl.parse(baseUrlRaw, allowLanHttp)
            val remote = base.remoteEndpoint(remoteUrl)
            val saved = profileId?.let { id -> repository.list().firstOrNull { it.id == id } }
            val localToken = tokenOverride ?: saved?.takeIf { it.baseUrl == base.canonical }?.let { repository.tokenFor(it) }
            if (remote == null) return probe(base, localToken)
            val remoteToken = remoteTokenOverride ?: saved?.takeIf { it.remoteUrl == remote.canonical }
                ?.let { repository.remoteTokenFor(it) }
            if (localToken.isNullOrBlank() || remoteToken.isNullOrBlank() || localToken == remoteToken) {
                return ConnectionTestResult(false, false, "请为局域网和 HTTPS 分别配置不同的设备令牌")
            }
            val first = probe(base, localToken, dual = true)
            if (!first.ok) return first.copy(message = "主地址：${first.message}")
            val second = probe(remote, remoteToken, dual = true)
            if (!second.ok) return second.copy(message = "远程地址：${second.message}")
            val id = first.status?.instanceId
            if (id.isNullOrBlank() || id != second.status?.instanceId) {
                return ConnectionTestResult(false, false, "无法确认同一服务：两个地址的实例标识缺失或不一致")
            }
            if (saved?.instanceId != null && saved.instanceId != id) {
                return ConnectionTestResult(false, false, "服务实例已变化，请核实后新建连接，不会覆盖原绑定")
            }
            return first.copy(message = "双地址连接成功 · 已核实为同一服务 · Bearer")
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiConfigException) {
            return ConnectionTestResult(false, false, e.message ?: "地址无效")
        } catch (_: Exception) {
            return ConnectionTestResult(false, false, "连接测试失败")
        }
    }

    private suspend fun probe(base: ApiBaseUrl, token: String?, dual: Boolean = false): ConnectionTestResult {
        val api = apiFactory(base, token?.takeIf { it.isNotBlank() })
        return try {
            withTimeoutOrNull(8_000L) { probeStatus(api, dual || !base.isLoopback, token) }
                ?: ConnectionTestResult(false, false, "连接超时")
        } finally {
            api.close()
        }
    }

    private suspend fun probeStatus(api: StudioApi, requiresAuth: Boolean, token: String?): ConnectionTestResult {
        val health = api.health()
        if (health is ApiResult.Failure) {
            return ConnectionTestResult(
                ok = false,
                unauthorized = health.error is ApiError.Unauthorized,
                message = "健康检查失败：${health.error.userMessage()}",
            )
        }
        val healthValue = (health as ApiResult.Success<HealthResponse>).value
        if (healthValue.status != "ok" || healthValue.service != "muzimi2-sticker-backend") {
            return ConnectionTestResult(false, false, "不是预期的贴纸后端服务")
        }
        if (requiresAuth && token.isNullOrBlank()) return ConnectionTestResult(false, true, "缺少设备令牌")
        val status = api.status()
        if (status is ApiResult.Failure) {
            val unauthorized = status.error is ApiError.Unauthorized
            return ConnectionTestResult(
                ok = false,
                unauthorized = unauthorized,
                message = if (unauthorized) {
                    "401 未授权：health 正常，但令牌缺失或无效"
                } else {
                    "状态检查失败：${status.error.userMessage()}"
                },
                health = healthValue,
            )
        }
        val value = (status as ApiResult.Success<StatusResponse>).value
        if (value.status != "ok" || (requiresAuth && value.authMode != "bearer")) {
            return ConnectionTestResult(false, true, "服务状态异常或未强制 Bearer 鉴权")
        }
        return ConnectionTestResult(
            ok = true,
            unauthorized = false,
            message = "连接成功 · health=${healthValue.status} ${healthValue.version} · auth_mode=${value.authMode} · GPU ${if (value.gpuBusy) "忙" else "空闲"}",
            health = healthValue,
            status = value,
        )
    }

    /** User-initiated reconnection only. Never replay a pending API call, including a write. */
    fun reconnect(route: ConnectionRoute = ConnectionRoute.AUTO) {
        val id = activeProfileId() ?: return
        state.value.profiles.firstOrNull { it.id == id }?.let { connect(it, route) }
    }

    fun connect(profile: ApiProfile, route: ConnectionRoute = ConnectionRoute.AUTO) {
        activeJob?.cancel()
        val myGeneration = ++generation
        releaseActive()
        _state.update {
            it.copy(
                mode = ConnectionMode.Sample,
                serverDrafts = emptyList(),
                connectingProfileId = profile.id,
                error = null,
            )
        }
        activeJob = scope.launch {
            try {
                val result = loadServer(profile, route)
                if (!isActive || myGeneration != generation) {
                    if (result is ApiResult.Success<*>) {
                        (result as ApiResult.Success<LoadedServer>).value.api.close()
                    }
                    return@launch
                }
                if (result is ApiResult.Failure) {
                    _state.update {
                        it.copy(
                            mode = ConnectionMode.Sample,
                            serverDrafts = emptyList(),
                            connectingProfileId = null,
                            error = result.error.userMessage(),
                        )
                    }
                } else {
                    val loaded = (result as ApiResult.Success<LoadedServer>).value
                    val media = mediaSessionFactory(loaded.base, loaded.token)
                    activeApi = loaded.api
                    activeMedia = media
                    activeProfileIdValue = profile.id
                    activeServerKeyValue = profile.instanceId?.let { "instance:$it" } ?: loaded.base.canonical
                    _state.update {
                        it.copy(
                            mode = ConnectionMode.Server(
                                profile.id, profile.name, loaded.base.canonical, myGeneration,
                                isRemote = loaded.base.canonical == profile.remoteUrl || !loaded.base.isLocalAddress,
                            ),
                            serverDrafts = loaded.drafts,
                            connectingProfileId = null,
                            error = null,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (myGeneration == generation) {
                    releaseActive()
                    _state.update {
                        it.copy(
                            mode = ConnectionMode.Sample,
                            serverDrafts = emptyList(),
                            connectingProfileId = null,
                            error = "连接失败",
                        )
                    }
                }
            }
        }
    }

    fun useSample() {
        generation += 1
        activeJob?.cancel()
        activeJob = null
        releaseActive()
        _state.update {
            it.copy(
                mode = ConnectionMode.Sample,
                serverDrafts = emptyList(),
                connectingProfileId = null,
                error = null,
            )
        }
    }

    fun close() {
        generation += 1
        activeJob?.cancel()
        activeJob = null
        releaseActive()
    }

    internal fun activeStudioClient(): MuzimiApiClient? {
        val snapshot = state.value
        val mode = snapshot.mode as? ConnectionMode.Server ?: return null
        if (snapshot.isConnecting || mode.generation != generation || mode.profileId != activeProfileIdValue) return null
        return activeApi as? MuzimiApiClient
    }

    /** Media session for the active server profile; null in sample mode or during switches. */
    fun activeMediaSession(): MediaSession? {
        val mode = _state.value.mode as? ConnectionMode.Server ?: return null
        if (activeProfileIdValue != mode.profileId) return null
        return activeMedia
    }

    /**
     * Returns a review transport bound to the current server profile, or null in sample mode.
     * Every call checks the manager generation before and after the network request.
     */
    fun activeReviewClient(): ReviewClient? {
        val mode = _state.value.mode as? ConnectionMode.Server ?: return null
        if (activeProfileIdValue != mode.profileId) return null
        val api = activeApi ?: return null
        val reviewApi = api as? ReviewApi ?: return null
        val packApi = api as? PackReadApi
        val myGeneration = generation
        val profileId = mode.profileId
        fun switched(): Boolean =
            myGeneration != generation ||
                (_state.value.mode as? ConnectionMode.Server)?.profileId != profileId
        fun switchedFailure(): ApiResult.Failure =
            ApiResult.Failure(ApiError.InvalidRequest("连接已切换，已忽略旧响应"))
        return object : ReviewClient {
            override val profileId: String = profileId
            private suspend fun <T> guard(call: suspend () -> ApiResult<T>): ApiResult<T> {
                if (switched()) return switchedFailure()
                val result = call()
                return if (switched()) switchedFailure() else result
            }
            override suspend fun listDrafts(query: DraftQuery): ApiResult<DraftListResponseDto> =
                guard { api.listDrafts(query) }
            override suspend fun getDraft(draftKey: String): ApiResult<DraftDetailResponse> =
                guard { api.getDraft(draftKey) }
            override suspend fun submitDraft(draftKey: String, note: String): ApiResult<DraftSubmitResponse> =
                guard { reviewApi.submitDraft(draftKey, note) }
            override suspend fun rejectDraft(
                draftKey: String,
                feedback: String,
                scope: String,
                autoRevise: Boolean,
            ): ApiResult<DraftRejectResponse> =
                guard { reviewApi.rejectDraft(draftKey, feedback, scope, autoRevise) }
            override suspend fun updateDraftCopy(
                draftKey: String,
                telegramHtml: String,
                note: String,
            ): ApiResult<DraftCopyUpdateResponse> =
                guard { reviewApi.updateDraftCopy(draftKey, telegramHtml, note) }
            override suspend fun reviseDraftCopy(
                draftKey: String,
                feedback: String,
                provider: String?,
                model: String?,
            ): ApiResult<DraftAIReviseResponse> =
                guard { reviewApi.reviseDraftCopy(draftKey, feedback, provider, model) }
            override suspend fun rebuildDraftPreview(
                draftKey: String,
                request: DraftRebuildPreviewRequest,
            ): ApiResult<JobAcceptedResponse> =
                guard { reviewApi.rebuildDraftPreview(draftKey, request) }
            override suspend fun listDraftRevisions(draftKey: String): ApiResult<RevisionListResponse> =
                guard { reviewApi.listDraftRevisions(draftKey) }
            override suspend fun restoreDraftRevision(
                draftKey: String,
                revisionId: Int,
            ): ApiResult<RevisionRestoreResponse> =
                guard { reviewApi.restoreDraftRevision(draftKey, revisionId) }
            override suspend fun getPackDetail(packId: String): ApiResult<PackDetailResponse> =
                if (packApi == null) {
                    ApiResult.Failure(ApiError.InvalidRequest("当前接口不支持读取贴纸包"))
                } else {
                    guard { packApi.getPackDetail(packId) }
                }
            override suspend fun publishDraft(
                draftKey: String,
                request: DraftPublishRequest,
            ): ApiResult<DraftPublishResponse> =
                guard { reviewApi.publishDraft(draftKey, request) }
            override suspend fun listDraftEvents(draftKey: String): ApiResult<ReviewEventListResponse> =
                guard { reviewApi.listDraftEvents(draftKey) }
            override suspend fun previewDraftTemplate(
                draftKey: String,
                request: DraftTemplatePreviewRequest,
            ): ApiResult<DraftTemplatePreviewResponse> =
                guard { reviewApi.previewDraftTemplate(draftKey, request) }
        }
    }

    /**
     * Returns a pack transport bound to the current server profile, or null in sample mode
     * or when the active API implementation has no Contract A pack surface.
     */
    fun activePackClient(): PackClient? {
        val mode = _state.value.mode as? ConnectionMode.Server ?: return null
        if (activeProfileIdValue != mode.profileId) return null
        val api = activeApi as? PackApi ?: return null
        val myGeneration = generation
        val profileId = mode.profileId
        fun switched(): Boolean =
            myGeneration != generation ||
                (_state.value.mode as? ConnectionMode.Server)?.profileId != profileId
        fun switchedFailure(): ApiResult.Failure =
            ApiResult.Failure(ApiError.InvalidRequest("连接已切换，已忽略旧响应"))
        return object : PackClient {
            override val profileId: String = profileId
            private suspend fun <T> guard(call: suspend () -> ApiResult<T>): ApiResult<T> {
                if (switched()) return switchedFailure()
                val result = call()
                return if (switched()) switchedFailure() else result
            }
            override suspend fun listPacks(query: PackQuery): ApiResult<PackListResponse> =
                guard { api.listPacks(query) }
            override suspend fun getPackDetail(packId: String): ApiResult<PackDetailResponse> =
                guard { api.getPackDetail(packId) }
            override suspend fun patchPackItems(
                packId: String,
                request: PackItemsPatchRequest,
            ): ApiResult<PackItemsPatchResponse> = guard { api.patchPackItems(packId, request) }
            override suspend fun syncPack(
                packId: String,
                request: PackSyncRequest,
            ): ApiResult<PackSyncResponse> = guard { api.syncPack(packId, request) }
            override suspend fun downloadPackCsv(query: PackCsvQuery): ApiResult<String> =
                guard { api.downloadPackCsv(query) }
            override suspend fun listStickers(query: StickerQuery): ApiResult<StickerListResponse> =
                guard { api.listStickers(query) }
            override suspend fun patchStickerTags(
                itemKey: String,
                request: StickerTagPatchRequest,
            ): ApiResult<StickerTagPatchResponse> = guard { api.patchStickerTags(itemKey, request) }
        }
    }

    /**
     * Returns an analytics transport bound to the current server profile, or null in sample
     * mode. Switching profiles bumps the generation so old responses are discarded.
     */
    fun activeAnalyticsClient(): AnalyticsClient? {
        val mode = _state.value.mode as? ConnectionMode.Server ?: return null
        if (activeProfileIdValue != mode.profileId) return null
        val api = activeApi as? AnalyticsApi ?: return null
        val myGeneration = generation
        val profileId = mode.profileId
        fun switched(): Boolean =
            myGeneration != generation ||
                (_state.value.mode as? ConnectionMode.Server)?.profileId != profileId
        fun switchedFailure(): ApiResult.Failure =
            ApiResult.Failure(ApiError.InvalidRequest("连接已切换，已忽略旧响应"))
        return object : AnalyticsClient {
            override val profileId: String = profileId
            private suspend fun <T> guard(call: suspend () -> ApiResult<T>): ApiResult<T> {
                if (switched()) return switchedFailure()
                val result = call()
                return if (switched()) switchedFailure() else result
            }
            override suspend fun importAnalytics(
                request: AnalyticsImportRequest,
            ): ApiResult<AnalyticsImportResponse> = guard { api.importAnalytics(request) }
            override suspend fun queryAnalytics(
                query: AnalyticsQuery,
            ): ApiResult<AnalyticsQueryResponse> = guard { api.queryAnalytics(query) }
            override suspend fun suggestAnalytics(
                request: AnalyticsSuggestRequest,
            ): ApiResult<AnalyticsSuggestResponse> = guard { api.suggestAnalytics(request) }
        }
    }

    /**
     * Returns a job transport bound to the current server profile, or null in sample mode
     * or when the active API implementation has no Contract A job surface.
     */
    fun activeJobClient(): JobClient? {
        val mode = _state.value.mode as? ConnectionMode.Server ?: return null
        if (activeProfileIdValue != mode.profileId) return null
        val api = activeApi ?: return null
        val jobApi = api as? JobApi ?: return null
        val serverKey = activeServerKeyValue ?: return null
        val myGeneration = generation
        val profileId = mode.profileId
        fun switched(): Boolean =
            myGeneration != generation ||
                (_state.value.mode as? ConnectionMode.Server)?.profileId != profileId
        fun switchedFailure(): ApiResult.Failure =
            ApiResult.Failure(ApiError.InvalidRequest("连接已切换，已忽略旧响应"))
        return object : JobClient {
            override val profileId: String = profileId
            override val serverKey: String = serverKey
            private suspend fun <T> guard(call: suspend () -> ApiResult<T>): ApiResult<T> {
                if (switched()) return switchedFailure()
                val result = call()
                return if (switched()) switchedFailure() else result
            }
            override suspend fun status(): ApiResult<StatusResponse> = guard { api.status() }
            override suspend fun listJobs(query: JobQuery): ApiResult<JobListResponse> =
                guard { jobApi.listJobs(query) }
            override suspend fun getJob(jobId: String): ApiResult<JobOut> = guard { jobApi.getJob(jobId) }
            override suspend fun cancelJob(jobId: String): ApiResult<JobCancelResponse> =
                guard { jobApi.cancelJob(jobId) }
            override suspend fun streamJobEvents(
                jobId: String,
                lastEventId: Long?,
                onOpen: suspend () -> Unit,
                onHeartbeat: suspend () -> Unit,
                onEvent: suspend (SseFrame) -> Boolean,
                heartbeatTimeoutMillis: Long,
            ): ApiResult<Unit> = guard {
                jobApi.streamJobEvents(
                    jobId = jobId,
                    lastEventId = lastEventId,
                    onOpen = onOpen,
                    onHeartbeat = onHeartbeat,
                    onEvent = onEvent,
                    heartbeatTimeoutMillis = heartbeatTimeoutMillis,
                )
            }
        }
    }

    /**
     * Returns a pipeline transport bound to the current server profile, or null in sample
     * mode or during a profile switch. Upload progress and responses from an old profile are
     * discarded by the generation guard.
     */
    fun activePipelineClient(): PipelineClient? {
        val mode = _state.value.mode as? ConnectionMode.Server ?: return null
        if (activeProfileIdValue != mode.profileId) return null
        val api = activeApi as? PipelineApi ?: return null
        val myGeneration = generation
        val profileId = mode.profileId
        fun switched(): Boolean =
            myGeneration != generation ||
                (_state.value.mode as? ConnectionMode.Server)?.profileId != profileId
        fun switchedFailure(): ApiResult.Failure =
            ApiResult.Failure(ApiError.InvalidRequest("连接已切换，已忽略旧响应"))
        return object : PipelineClient {
            override val profileId: String = profileId
            private suspend fun <T> guard(call: suspend () -> ApiResult<T>): ApiResult<T> {
                if (switched()) return switchedFailure()
                val result = call()
                return if (switched()) switchedFailure() else result
            }
            override suspend fun uploadCollect(
                files: List<UploadFile>,
                request: io.muzimi.studio.shared.net.CollectUploadRequest,
                onProgress: (Long, Long?) -> Unit,
            ): ApiResult<CollectUploadResponse> = guard {
                api.uploadCollect(files, request) { sent, total ->
                    if (!switched()) onProgress(sent, total)
                }
            }
            override suspend fun collectAction(
                action: CollectAction,
                request: PipelineCollectRequest,
            ): ApiResult<JobAcceptedResponse> = guard { api.collectAction(action, request) }
            override suspend fun convert(request: PipelineConvertRequest): ApiResult<JobAcceptedResponse> =
                guard { api.convert(request) }
            override suspend fun tag(request: PipelineTagRequest): ApiResult<JobAcceptedResponse> =
                guard { api.tag(request) }
            override suspend fun planPack(request: PipelinePackPlanRequest): ApiResult<JobAcceptedResponse> =
                guard { api.planPack(request) }
            override suspend fun buildDrafts(request: PipelineDraftBuildRequest): ApiResult<JobAcceptedResponse> =
                guard { api.buildDrafts(request) }
        }
    }

    /** Returns a resumable-transfer client bound to the active server profile. */
    fun activeTransferClient(): TransferClient? {
        val mode = _state.value.mode as? ConnectionMode.Server ?: return null
        if (activeProfileIdValue != mode.profileId) return null
        val api = activeApi as? TransferApi ?: return null
        val myGeneration = generation
        val profileId = mode.profileId
        fun switched(): Boolean =
            myGeneration != generation ||
                (_state.value.mode as? ConnectionMode.Server)?.profileId != profileId
        fun switchedFailure(): ApiResult.Failure =
            ApiResult.Failure(ApiError.InvalidRequest("连接已切换，已忽略旧响应"))
        return object : TransferClient {
            override val profileId: String = profileId
            private suspend fun <T> guard(call: suspend () -> ApiResult<T>): ApiResult<T> {
                if (switched()) return switchedFailure()
                val result = call()
                return if (switched()) switchedFailure() else result
            }
            override suspend fun createTransfer(request: kotlinx.serialization.json.JsonObject): ApiResult<kotlinx.serialization.json.JsonObject> =
                guard { api.createTransfer(request) }
            override suspend fun getTransfer(transferId: String): ApiResult<kotlinx.serialization.json.JsonObject> =
                guard { api.getTransfer(transferId) }
            override suspend fun putTransferChunk(
                transferId: String,
                index: Int,
                offset: Long,
                bytes: ByteArray,
            ): ApiResult<kotlinx.serialization.json.JsonObject> =
                guard { api.putTransferChunk(transferId, index, offset, bytes) }
            override suspend fun completeTransfer(transferId: String): ApiResult<kotlinx.serialization.json.JsonObject> =
                guard { api.completeTransfer(transferId) }
            override suspend fun deleteTransfer(transferId: String): ApiResult<Unit> =
                guard { api.deleteTransfer(transferId) }
        }
    }

    /** Fetches real draft detail (copy and media URLs) for the active server profile only. */
    suspend fun loadDraftDetail(draftKey: String): ApiResult<DraftDetailResponse> {
        val mode = _state.value.mode as? ConnectionMode.Server
            ?: return ApiResult.Failure(ApiError.InvalidRequest("当前未连接服务器"))
        val myGeneration = generation
        val api = activeApi
            ?: return ApiResult.Failure(ApiError.InvalidRequest("服务器会话不可用"))
        val result = api.getDraft(draftKey)
        if (myGeneration != generation ||
            (_state.value.mode as? ConnectionMode.Server)?.profileId != mode.profileId
        ) {
            return ApiResult.Failure(ApiError.InvalidRequest("连接已切换，已忽略旧响应"))
        }
        return result
    }

    private suspend fun loadServer(profile: ApiProfile, route: ConnectionRoute): ApiResult<LoadedServer> {
        if (repository.list().none { it == profile }) return ApiResult.Failure(ApiError.InvalidRequest("连接档案已变更"))
        val local: ApiBaseUrl
        val remote: ApiBaseUrl?
        try {
            local = ApiBaseUrl.parse(profile.baseUrl, profile.allowLanHttp)
            remote = local.remoteEndpoint(profile.remoteUrl)
        } catch (e: ApiConfigException) {
            return ApiResult.Failure(ApiError.InvalidRequest(e.message ?: "地址无效"))
        }
        if (remote != null && profile.instanceId.isNullOrBlank()) {
            return ApiResult.Failure(ApiError.InvalidRequest("尚未核实双地址，请编辑并保存连接"))
        }
        if (route != ConnectionRoute.REMOTE) {
            val result = loadEndpoint(local, repository.tokenFor(profile), profile.instanceId, preferLan = remote != null)
            // Only transport failures of the initial read-only connection may choose the other origin.
            if (route != ConnectionRoute.AUTO || remote == null || result !is ApiResult.Failure || result.error !is ApiError.Network) {
                return result
            }
        }
        if (remote == null) return ApiResult.Failure(ApiError.InvalidRequest("未配置远程地址"))
        return loadEndpoint(remote, repository.remoteTokenFor(profile), profile.instanceId, preferLan = false)
    }

    private suspend fun loadEndpoint(
        base: ApiBaseUrl,
        token: String?,
        pin: String?,
        preferLan: Boolean,
    ): ApiResult<LoadedServer> {
        val requiresAuth = pin != null || !base.isLoopback
        if (requiresAuth && token.isNullOrBlank()) return ApiResult.Failure(ApiError.Unauthorized(401, "缺少设备令牌"))
        val api = apiFactory(base, token)
        var keep = false
        try {
            val status = withTimeoutOrNull(if (preferLan) 3_000L else 10_000L) { api.status() }
                ?: return ApiResult.Failure(ApiError.Network("连接超时"))
            if (status is ApiResult.Failure) return status
            val value = (status as ApiResult.Success<StatusResponse>).value
            if (value.status != "ok" || (requiresAuth && value.authMode != "bearer")) {
                return ApiResult.Failure(ApiError.Protocol("服务状态异常或未强制 Bearer 鉴权"))
            }
            if (pin != null && pin != value.instanceId) {
                return ApiResult.Failure(ApiError.Protocol("服务实例标识不符，已停止连接"))
            }
            val drafts = withTimeoutOrNull(15_000L) { api.listDrafts(DraftQuery(limit = 50, offset = 0)) }
                ?: return ApiResult.Failure(ApiError.Network("草稿读取超时"))
            if (drafts is ApiResult.Failure) return drafts
            val list = (drafts as ApiResult.Success<DraftListResponseDto>).value
            val loaded = LoadedServer(api, base, token, list.items.map { it.toReviewDraft() })
            keep = true
            return ApiResult.Success(loaded)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return ApiResult.Failure(ApiError.Protocol("连接处理失败"))
        } finally {
            if (!keep) api.close()
        }
    }

    private fun releaseActive() {
        activeMedia?.close()
        activeMedia = null
        activeApi?.close()
        activeApi = null
        activeProfileIdValue = null
        activeServerKeyValue = null
    }

    private fun activeProfileId(): String? = (_state.value.mode as? ConnectionMode.Server)?.profileId
}
