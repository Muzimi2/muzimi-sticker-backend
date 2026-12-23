package io.muzimi.studio.shared.jobs

import io.muzimi.studio.shared.api.generated.JobOut

enum class JobStageFilter(val wire: String?, val label: String) {
    ALL(null, "全部阶段"),
    COLLECT("collect", "采集"),
    CONVERT("convert", "转换"),
    TAG("tag", "打标"),
    PACK("pack", "编包"),
    DRAFT("draft", "出稿"),
}

enum class JobStatusFilter(val wire: String?, val label: String) {
    ALL(null, "全部状态"),
    QUEUED("queued", "排队中"),
    RUNNING("running", "运行中"),
    SUCCEEDED("succeeded", "已完成"),
    FAILED("failed", "失败"),
    CANCELLED("cancelled", "已取消"),
}

enum class JobLogKind {
    STATUS,
    PROGRESS,
    LOG,
    RESULT,
    ERROR,
    EVENT,
}

data class JobLogLine(
    val eventId: Long?,
    val kind: JobLogKind,
    val text: String,
)

enum class JobStreamPhase {
    Idle,
    Connecting,
    Live,
    Reconnecting,
    Paused,
    Closed,
    Unauthorized,
    Failed,
}

data class GpuUiState(
    val busy: Boolean? = null,
    val activeJobs: Int? = null,
    val queuedJobs: Int? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

data class JobDetailState(
    val jobId: String,
    val snapshot: JobOut? = null,
    val logs: List<JobLogLine> = emptyList(),
    val stream: JobStreamPhase = JobStreamPhase.Idle,
    val error: String? = null,
    val notice: String? = null,
    val heartbeatCount: Long = 0,
    val cancelBusy: Boolean = false,
    val cancelRequested: Boolean = false,
    val lastEventId: Long? = null,
    val cursorNotice: String? = null,
    val subscriptionId: Long = 0L,
)

data class JobCenterState(
    val serverKey: String? = null,
    val foreground: Boolean = true,
    val visible: Boolean = true,
    val stageFilter: JobStageFilter = JobStageFilter.ALL,
    val statusFilter: JobStatusFilter = JobStatusFilter.ALL,
    val jobs: List<JobOut> = emptyList(),
    val total: Int = 0,
    val listLoading: Boolean = false,
    val listError: String? = null,
    val unauthorized: Boolean = false,
    val gpu: GpuUiState = GpuUiState(),
    val activeDetailJobId: String? = null,
    val detail: JobDetailState? = null,
) {
    val isServerMode: Boolean get() = serverKey != null
}

fun isTerminalJobStatus(status: String?): Boolean =
    status == "succeeded" || status == "failed" || status == "cancelled"

fun isCancellableJobStatus(status: String?): Boolean =
    status == "queued" || status == "running"

fun jobStatusLabel(status: String): String = when (status) {
    "queued" -> "排队中"
    "running" -> "运行中"
    "succeeded" -> "已完成"
    "failed" -> "失败"
    "cancelled" -> "已取消"
    else -> status.ifBlank { "未知状态" }
}

fun jobProgressFraction(job: JobOut): Float? =
    if (job.progressTotal > 0) {
        (job.progressCurrent.toFloat() / job.progressTotal.toFloat()).coerceIn(0f, 1f)
    } else {
        null
    }

fun jobProgressLabel(job: JobOut): String = when {
    job.progressTotal > 0 -> "${job.progressCurrent}/${job.progressTotal}"
    job.progressCurrent > 0 -> "已处理 ${job.progressCurrent}（总数未知）"
    else -> "总数未知"
}

fun formatJobProgress(current: Int, total: Int, message: String): String = buildString {
    append(if (total > 0) "$current/$total" else "$current（总数未知）")
    if (message.isNotBlank()) {
        append(" · ")
        append(message)
    }
}

fun isRestartInterrupted(job: JobOut): Boolean =
    job.errorMsg.contains("interrupted by server restart", ignoreCase = true)
