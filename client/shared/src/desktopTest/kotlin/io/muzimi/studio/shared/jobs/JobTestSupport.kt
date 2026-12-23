package io.muzimi.studio.shared.jobs

import io.muzimi.studio.shared.api.generated.JobCancelResponse
import io.muzimi.studio.shared.api.generated.JobListResponse
import io.muzimi.studio.shared.api.generated.JobOut
import io.muzimi.studio.shared.api.generated.StatusResponse
import io.muzimi.studio.shared.net.ApiBaseUrl
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.JobClient
import io.muzimi.studio.shared.net.JobQuery
import io.muzimi.studio.shared.net.MuzimiApiClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

class MemoryJobEventIdStore(
    var onSave: ((String, String, Long) -> Unit)? = null,
) : JobEventIdStore {
    val cursors = linkedMapOf<String, Long>()
    val saved = mutableListOf<Pair<String, Long>>()

    private fun key(serverKey: String, jobId: String): String = "$serverKey|$jobId"

    override suspend fun load(serverKey: String, jobId: String): Long? = cursors[key(serverKey, jobId)]

    override suspend fun save(serverKey: String, jobId: String, eventId: Long) {
        cursors[key(serverKey, jobId)] = eventId
        saved += key(serverKey, jobId) to eventId
        onSave?.invoke(serverKey, jobId, eventId)
    }
}

data class StreamRequest(
    val jobId: String,
    val lastEventId: Long?,
    val heartbeatTimeoutMillis: Long,
)

class StreamInvocation(
    val jobId: String,
    val lastEventId: Long?,
    val onOpen: suspend () -> Unit,
    val onHeartbeat: suspend () -> Unit,
    val onEvent: suspend (SseFrame) -> Boolean,
)

class FakeJobClient(
    override val profileId: String = "profile-1",
    override val serverKey: String = "http://127.0.0.1:8000",
) : JobClient {
    var listHandler: suspend (JobQuery) -> ApiResult<JobListResponse> = {
        ApiResult.Success(JobListResponse(items = emptyList(), total = 0))
    }
    var getJobHandler: suspend (String) -> ApiResult<JobOut> = { id ->
        ApiResult.Success(testJob(jobId = id, status = "running"))
    }
    var statusHandler: suspend () -> ApiResult<StatusResponse> = {
        ApiResult.Success(
            StatusResponse(
                authMode = "bearer",
                gpuBusy = false,
                activeJobs = 0,
                queuedJobs = 0,
            ),
        )
    }
    var cancelHandler: suspend (String) -> ApiResult<JobCancelResponse> = { id ->
        ApiResult.Success(
            JobCancelResponse(
                jobId = id,
                status = "cancelled",
                cancelled = true,
                message = "cancelled",
            ),
        )
    }
    var streamHandler: suspend (StreamInvocation) -> ApiResult<Unit> = { ApiResult.Success(Unit) }

    val listQueries = mutableListOf<JobQuery>()
    val getJobCalls = mutableListOf<String>()
    val statusCalls = mutableListOf<Unit>()
    val cancelCalls = mutableListOf<String>()
    val streamCalls = mutableListOf<StreamRequest>()

    override suspend fun listJobs(query: JobQuery): ApiResult<JobListResponse> {
        listQueries += query
        return listHandler(query)
    }

    override suspend fun getJob(jobId: String): ApiResult<JobOut> {
        getJobCalls += jobId
        return getJobHandler(jobId)
    }

    override suspend fun status(): ApiResult<StatusResponse> {
        statusCalls += Unit
        return statusHandler()
    }

    override suspend fun cancelJob(jobId: String): ApiResult<JobCancelResponse> {
        cancelCalls += jobId
        return cancelHandler(jobId)
    }

    override suspend fun streamJobEvents(
        jobId: String,
        lastEventId: Long?,
        onOpen: suspend () -> Unit,
        onHeartbeat: suspend () -> Unit,
        onEvent: suspend (SseFrame) -> Boolean,
        heartbeatTimeoutMillis: Long,
    ): ApiResult<Unit> {
        streamCalls += StreamRequest(jobId, lastEventId, heartbeatTimeoutMillis)
        return streamHandler(
            StreamInvocation(
                jobId = jobId,
                lastEventId = lastEventId,
                onOpen = onOpen,
                onHeartbeat = onHeartbeat,
                onEvent = onEvent,
            ),
        )
    }
}

class ApiJobClient(
    override val profileId: String,
    override val serverKey: String,
    private val api: MuzimiApiClient,
) : JobClient {
    override suspend fun listJobs(query: JobQuery): ApiResult<JobListResponse> = api.listJobs(query)
    override suspend fun getJob(jobId: String): ApiResult<JobOut> = api.getJob(jobId)
    override suspend fun cancelJob(jobId: String): ApiResult<JobCancelResponse> = api.cancelJob(jobId)
    override suspend fun status(): ApiResult<StatusResponse> = api.status()
    override suspend fun streamJobEvents(
        jobId: String,
        lastEventId: Long?,
        onOpen: suspend () -> Unit,
        onHeartbeat: suspend () -> Unit,
        onEvent: suspend (SseFrame) -> Boolean,
        heartbeatTimeoutMillis: Long,
    ): ApiResult<Unit> = api.streamJobEvents(
        jobId = jobId,
        lastEventId = lastEventId,
        onOpen = onOpen,
        onHeartbeat = onHeartbeat,
        onEvent = onEvent,
        heartbeatTimeoutMillis = heartbeatTimeoutMillis,
    )
    fun close() = api.close()
}

fun testJob(
    jobId: String = "job-1",
    stage: String = "draft",
    action: String = "build",
    status: String = "running",
    requiresGpu: Boolean = false,
    progressCurrent: Int = 0,
    progressTotal: Int = 0,
    progressMessage: String = "",
    errorMsg: String = "",
    result: JsonObject = JsonObject(emptyMap()),
    createdAt: String = "",
    startedAt: String = "",
    finishedAt: String = "",
    updatedAt: String = "",
): JobOut = JobOut(
    jobId = jobId,
    stage = stage,
    action = action,
    requiresGpu = requiresGpu,
    status = status,
    progressCurrent = progressCurrent,
    progressTotal = progressTotal,
    progressMessage = progressMessage,
    result = result,
    errorMsg = errorMsg,
    createdAt = createdAt,
    startedAt = startedAt,
    finishedAt = finishedAt,
    updatedAt = updatedAt,
)

fun testBaseUrl(): ApiBaseUrl = ApiBaseUrl.parse("http://127.0.0.1:8000", false)

suspend fun JobMonitor.awaitState(
    timeoutMillis: Long = 4_000L,
    predicate: (JobCenterState) -> Boolean,
): JobCenterState = withTimeout(timeoutMillis) {
    state.first(predicate)
}
