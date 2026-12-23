package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.api.generated.JobOut
import io.muzimi.studio.shared.jobs.JobDetailState
import io.muzimi.studio.shared.jobs.JobLogKind
import io.muzimi.studio.shared.jobs.JobLogLine
import io.muzimi.studio.shared.jobs.JobStreamPhase
import io.muzimi.studio.shared.jobs.isCancellableJobStatus
import io.muzimi.studio.shared.jobs.isRestartInterrupted

@Composable
fun TaskDetailPlaceholder(
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = "选择一个任务查看进度与日志",
            style = MaterialTheme.typography.bodyMedium,
            color = palette.textMuted,
        )
    }
}

@Composable
fun TaskDetailPane(
    detail: JobDetailState,
    wide: Boolean,
    onBack: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    val job = detail.snapshot
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "header") {
            DetailHeader(
                detail = detail,
                job = job,
                wide = wide,
                onBack = onBack,
                onCancel = onCancel,
            )
        }
        item(key = "stream") {
            StreamBanner(detail)
        }
        val detailError = detail.error
        if (!detailError.isNullOrBlank()) {
            item(key = "transport-error") {
                MessageBanner(
                    text = "订阅提示：$detailError",
                    fill = palette.warningFill,
                    content = palette.warningContent,
                )
            }
        }
        val cursorNotice = detail.cursorNotice
        if (!cursorNotice.isNullOrBlank()) {
            item(key = "cursor-notice") {
                MessageBanner(
                    text = cursorNotice,
                    fill = palette.warningFill,
                    content = palette.warningContent,
                )
            }
        }
        val notice = detail.notice
        if (!notice.isNullOrBlank()) {
            item(key = "notice") {
                MessageBanner(
                    text = notice,
                    fill = palette.successFill,
                    content = palette.successContent,
                )
            }
        }
        if (job != null) {
            val shownJob = job
            item(key = "snapshot") {
                JobSnapshotCard(shownJob)
            }
            if (shownJob.errorMsg.isNotBlank()) {
                item(key = "job-error") {
                    val text = if (isRestartInterrupted(shownJob)) {
                        "服务重启中断：${shownJob.errorMsg}"
                    } else {
                        "失败原因：${shownJob.errorMsg}"
                    }
                    MessageBanner(
                        text = text,
                        fill = palette.dangerFill,
                        content = palette.dangerContent,
                    )
                }
            }
            if (shownJob.result.isNotEmpty()) {
                item(key = "result") {
                    SectionCard(title = "执行结果") {
                        Text(
                            text = shownJob.result.toString(),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = palette.textSecondary,
                        )
                    }
                }
            }
        } else {
            item(key = "no-snapshot") {
                Text(
                    text = "正在获取任务快照…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textMuted,
                )
            }
        }
        item(key = "logs-title") {
            Text(
                text = "事件日志（${detail.logs.size}）",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textPrimary,
            )
        }
        if (detail.logs.isEmpty()) {
            item(key = "logs-empty") {
                Text(
                    text = "暂无事件日志",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textMuted,
                )
            }
        } else {
            items(detail.logs) { log ->
                TaskLogRow(log)
            }
        }
    }
}

@Composable
private fun DetailHeader(
    detail: JobDetailState,
    job: JobOut?,
    wide: Boolean,
    onBack: () -> Unit,
    onCancel: () -> Unit,
) {
    val palette = studioPalette()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!wide) {
            RoundIconButton(
                description = "返回任务列表",
                onClick = onBack,
                size = 36,
                fill = palette.surface,
                content = palette.textPrimary,
            ) {
                ChevronLeftIcon(palette.textPrimary, Modifier.size(16.dp))
            }
            Spacer(Modifier.width(8.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = detail.jobId,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (job != null) {
                Text(
                    text = "${job.stage} / ${job.action}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary,
                    maxLines = 1,
                )
            }
        }
        if (job != null) {
            TaskStatusPill(status = job.status)
            if (isCancellableJobStatus(job.status)) {
                Spacer(Modifier.width(8.dp))
                val label = when {
                    detail.cancelBusy -> "取消中…"
                    detail.cancelRequested -> "已请求取消"
                    else -> "请求取消"
                }
                ReviewButton(
                    text = label,
                    onClick = onCancel,
                    enabled = !detail.cancelBusy && !detail.cancelRequested && detail.stream != JobStreamPhase.Unauthorized,
                    fill = palette.returnFill,
                    content = palette.returnContent,
                    contentBlock = {},
                )
            }
        }
    }
}

@Composable
private fun StreamBanner(detail: JobDetailState) {
    val palette = studioPalette()
    val label = when (detail.stream) {
        JobStreamPhase.Idle -> "尚未订阅"
        JobStreamPhase.Connecting -> "正在连接事件流…"
        JobStreamPhase.Live -> "实时订阅中"
        JobStreamPhase.Reconnecting -> "连接断开，核对后重试中…"
        JobStreamPhase.Paused -> "已暂停（不在前台或已离开任务中心）"
        JobStreamPhase.Closed -> "订阅已结束"
        JobStreamPhase.Unauthorized -> "401 未授权，已停止重连"
        JobStreamPhase.Failed -> "订阅失败"
    }
    val tone = when (detail.stream) {
        JobStreamPhase.Live -> StatusTone(palette.successFill, palette.successContent)
        JobStreamPhase.Unauthorized -> StatusTone(palette.dangerFill, palette.dangerContent)
        JobStreamPhase.Reconnecting, JobStreamPhase.Paused -> StatusTone(palette.warningFill, palette.warningContent)
        else -> StatusTone(palette.surfaceSoft, palette.textSecondary)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(tone.fill)
                .padding(horizontal = 9.dp, vertical = 4.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = tone.content,
            )
        }
        if (detail.heartbeatCount > 0L) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = "心跳 ${detail.heartbeatCount}",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
            )
        }
        val lastEventId = detail.lastEventId
        if (lastEventId != null) {
            Spacer(Modifier.weight(1f))
            Text(
                text = "事件 #$lastEventId",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
            )
        }
    }
}

@Composable
private fun JobSnapshotCard(job: JobOut) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = palette.surface,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = jobStatusLabelSafe(job.status),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (job.requiresGpu) {
                    Text(
                        text = "需要 GPU",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.warningContent,
                    )
                }
            }
            JobProgressSummary(job = job)
            InfoLine("阶段 / 动作", "${job.stage} / ${job.action}")
            if (job.createdAt.isNotBlank()) InfoLine("创建时间", job.createdAt)
            if (job.startedAt.isNotBlank()) InfoLine("开始时间", job.startedAt)
            if (job.finishedAt.isNotBlank()) InfoLine("结束时间", job.finishedAt)
            if (job.updatedAt.isNotBlank()) InfoLine("更新时间", job.updatedAt)
        }
    }
}

private fun jobStatusLabelSafe(status: String): String = when (status) {
    "queued" -> "排队中"
    "running" -> "运行中"
    "succeeded" -> "已完成"
    "failed" -> "失败"
    "cancelled" -> "已取消"
    else -> status.ifBlank { "未知状态" }
}

@Composable
private fun InfoLine(label: String, value: String) {
    val palette = studioPalette()
    Row(verticalAlignment = Alignment.Top) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = palette.textMuted,
            modifier = Modifier.width(78.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            color = palette.textSecondary,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = palette.surface,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textPrimary,
            )
            content()
        }
    }
}

@Composable
private fun MessageBanner(
    text: String,
    fill: androidx.compose.ui.graphics.Color,
    content: androidx.compose.ui.graphics.Color,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = fill,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
            style = MaterialTheme.typography.labelMedium,
            color = content,
        )
    }
}

@Composable
private fun TaskLogRow(log: JobLogLine) {
    val palette = studioPalette()
    val color = when (log.kind) {
        JobLogKind.ERROR -> palette.dangerContent
        JobLogKind.RESULT -> palette.successContent
        JobLogKind.PROGRESS -> palette.editContent
        JobLogKind.EVENT -> palette.textMuted
        else -> palette.textSecondary
    }
    val tag = when (log.kind) {
        JobLogKind.STATUS -> "状态"
        JobLogKind.PROGRESS -> "进度"
        JobLogKind.LOG -> "日志"
        JobLogKind.RESULT -> "结果"
        JobLogKind.ERROR -> "错误"
        JobLogKind.EVENT -> "事件"
    }
    val idLabel = log.eventId?.let { "#$it " }.orEmpty()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.surface)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = "$tag ${idLabel.trim()}".trim(),
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = color,
            modifier = Modifier.width(66.dp),
        )
        Text(
            text = log.text,
            style = MaterialTheme.typography.labelSmall,
            color = palette.textSecondary,
            modifier = Modifier.weight(1f),
        )
    }
}
