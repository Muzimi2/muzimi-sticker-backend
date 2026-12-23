package io.muzimi.studio.shared.net

import io.muzimi.studio.shared.api.generated.JobCancelResponse
import io.muzimi.studio.shared.api.generated.JobListResponse
import io.muzimi.studio.shared.api.generated.JobOut
import io.muzimi.studio.shared.jobs.SseFrame

const val DEFAULT_SSE_HEARTBEAT_TIMEOUT_MILLIS: Long = 20_000L

data class JobQuery(
    val stage: String? = null,
    val status: String? = null,
    val limit: Int? = null,
) {
    internal fun toQueryMap(): Map<String, String?> = linkedMapOf(
        "stage" to stage,
        "status" to status,
        "limit" to limit?.toString(),
    ).filterValues { it != null }
}

/** Contract A job inspection, cooperative cancellation and SSE transport. */
interface JobApi {
    suspend fun listJobs(query: JobQuery = JobQuery()): ApiResult<JobListResponse>
    suspend fun getJob(jobId: String): ApiResult<JobOut>
    suspend fun cancelJob(jobId: String): ApiResult<JobCancelResponse>

    /**
     * Streams `/api/v1/jobs/{job_id}/events`. [onEvent] must return false to stop reading
     * and close the response stream (used for terminal states or failed reconciliation).
     * [lastEventId] is only sent when a processed cursor is known.
     */
    suspend fun streamJobEvents(
        jobId: String,
        lastEventId: Long?,
        onOpen: suspend () -> Unit = {},
        onHeartbeat: suspend () -> Unit = {},
        onEvent: suspend (SseFrame) -> Boolean,
        heartbeatTimeoutMillis: Long = DEFAULT_SSE_HEARTBEAT_TIMEOUT_MILLIS,
    ): ApiResult<Unit>
}
