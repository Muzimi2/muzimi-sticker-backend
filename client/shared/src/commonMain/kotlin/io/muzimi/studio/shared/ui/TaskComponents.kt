package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.api.generated.JobOut
import io.muzimi.studio.shared.jobs.GpuUiState
import io.muzimi.studio.shared.jobs.jobProgressFraction
import io.muzimi.studio.shared.jobs.jobProgressLabel
import io.muzimi.studio.shared.jobs.jobStatusLabel

@Composable
fun TaskStatusPill(
    status: String,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    val tone = when (status) {
        "queued" -> StatusTone(palette.surfaceSoft, palette.textSecondary)
        "running" -> StatusTone(palette.editFill, palette.editContent)
        "succeeded" -> StatusTone(palette.successFill, palette.successContent)
        "failed" -> StatusTone(palette.dangerFill, palette.dangerContent)
        "cancelled" -> StatusTone(palette.returnFill, palette.returnContent)
        else -> StatusTone(palette.surfaceSoft, palette.textSecondary)
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(tone.fill)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(tone.content),
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = jobStatusLabel(status),
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = tone.content,
            maxLines = 1,
        )
    }
}

@Composable
fun JobProgressBar(
    fraction: Float?,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(5.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(palette.surfaceSoft),
    ) {
        if (fraction != null) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .background(palette.primary),
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth()
                    .background(palette.primary.copy(alpha = 0.35f)),
            )
        }
    }
}

@Composable
fun TaskFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) palette.primary else palette.surfaceSoft)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) palette.onPrimary else palette.textSecondary,
            maxLines = 1,
        )
    }
}

@Composable
fun TaskFilterRow(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        labels.forEachIndexed { index, label ->
            TaskFilterChip(
                label = label,
                selected = index == selectedIndex,
                onClick = { onSelect(index) },
            )
        }
    }
}

@Composable
fun GpuStatusCard(
    gpu: GpuUiState,
    loading: Boolean,
    canRefresh: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    val busy = gpu.busy
    val busyLabel = when (busy) {
        true -> "GPU 忙碌"
        false -> "GPU 空闲"
        null -> "GPU 状态未知"
    }
    val tone = when (busy) {
        true -> StatusTone(palette.warningFill, palette.warningContent)
        false -> StatusTone(palette.successFill, palette.successContent)
        null -> StatusTone(palette.surfaceSoft, palette.textSecondary)
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = palette.surface,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(tone.fill)
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = busyLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = tone.content,
                    )
                }
                Spacer(Modifier.width(8.dp))
                val active = gpu.activeJobs
                val queued = gpu.queuedJobs
                if (active != null && queued != null) {
                    Text(
                        text = "运行 $active · 排队 $queued",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                ReviewButton(
                    text = if (loading) "刷新中…" else "刷新",
                    onClick = onRefresh,
                    enabled = canRefresh && !loading,
                    fill = palette.surfaceSoft,
                    content = palette.textPrimary,
                    contentBlock = {},
                )
            }
            val gpuError = gpu.error
            if (!gpuError.isNullOrBlank()) {
                Text(
                    text = "状态查询失败：$gpuError",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.dangerContent,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun JobProgressSummary(
    job: JobOut,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    val fraction = jobProgressFraction(job)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = jobProgressLabel(job),
                style = MaterialTheme.typography.labelSmall,
                color = palette.textSecondary,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (job.requiresGpu) {
                Text(
                    text = "GPU",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.warningContent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.warningFill)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
        }
        JobProgressBar(fraction = fraction)
        if (job.progressMessage.isNotBlank()) {
            Text(
                text = job.progressMessage,
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
