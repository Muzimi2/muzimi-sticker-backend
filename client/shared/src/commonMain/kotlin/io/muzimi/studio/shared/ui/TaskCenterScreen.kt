package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.StudioPlatform
import io.muzimi.studio.shared.api.generated.JobOut
import io.muzimi.studio.shared.jobs.JobCenterState
import io.muzimi.studio.shared.jobs.JobMonitor
import io.muzimi.studio.shared.jobs.JobStageFilter
import io.muzimi.studio.shared.jobs.JobStatusFilter
import io.muzimi.studio.shared.jobs.isRestartInterrupted
import kotlinx.coroutines.launch

@Composable
fun TaskCenterScreen(
    platform: StudioPlatform,
    monitor: JobMonitor,
    darkTheme: Boolean,
    onThemeToggle: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    val state by monitor.state.collectAsState()
    val scope = rememberCoroutineScope()

    PlatformBackHandler(
        enabled = platform != StudioPlatform.Desktop && state.activeDetailJobId != null,
        onBack = { monitor.closeDetail() },
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(listOf(palette.backgroundTop, palette.backgroundBottom)),
            ),
    ) {
        val wide = maxWidth >= 860.dp
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            TaskHeader(
                state = state,
                darkTheme = darkTheme,
                onThemeToggle = onThemeToggle,
                onOpenSettings = onOpenSettings,
            )
            if (!state.isServerMode) {
                SampleTaskBody(
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            } else {
                val detail = state.detail
                val activeDetailId = state.activeDetailJobId
                if (wide) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    ) {
                        TaskListPane(
                            state = state,
                            monitor = monitor,
                            scope = scope,
                            modifier = Modifier
                                .weight(0.42f)
                                .fillMaxHeight(),
                        )
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .fillMaxHeight()
                                .background(palette.outline),
                        )
                        if (detail != null && activeDetailId == detail.jobId) {
                            val shownDetail = detail
                            TaskDetailPane(
                                detail = shownDetail,
                                wide = true,
                                onBack = { monitor.closeDetail() },
                                onCancel = { scope.launch { monitor.cancelJob(shownDetail.jobId) } },
                                modifier = Modifier
                                    .weight(0.58f)
                                    .fillMaxHeight(),
                            )
                        } else {
                            TaskDetailPlaceholder(
                                modifier = Modifier
                                    .weight(0.58f)
                                    .fillMaxHeight(),
                            )
                        }
                    }
                } else if (detail != null && activeDetailId == detail.jobId) {
                    val shownDetail = detail
                    TaskDetailPane(
                        detail = shownDetail,
                        wide = false,
                        onBack = { monitor.closeDetail() },
                        onCancel = { scope.launch { monitor.cancelJob(shownDetail.jobId) } },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                } else {
                    TaskListPane(
                        state = state,
                        monitor = monitor,
                        scope = scope,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun TaskHeader(
    state: JobCenterState,
    darkTheme: Boolean,
    onThemeToggle: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val palette = studioPalette()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StickerGlyph(
            palette = palette,
            modifier = Modifier.size(32.dp),
            description = "Muzimi2 Studio 标志",
        )
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "任务中心",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = palette.textPrimary,
                    maxLines = 1,
                )
                Spacer(Modifier.width(6.dp))
                if (state.isServerMode) ServerBadge() else SampleBadge()
            }
            val serverKey = state.serverKey
            if (serverKey != null) {
                Text(
                    text = serverKey,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        RoundIconButton(
            description = "连接与设置",
            onClick = onOpenSettings,
            size = 34,
            fill = palette.surface,
            content = palette.textPrimary,
        ) {
            SettingsIcon(palette.textPrimary, Modifier.size(16.dp))
        }
        Spacer(Modifier.width(5.dp))
        RoundIconButton(
            description = if (darkTheme) "切换为浅色主题" else "切换为深色主题",
            onClick = onThemeToggle,
            size = 34,
            fill = palette.surface,
            content = palette.textPrimary,
        ) {
            if (darkTheme) {
                SunIcon(palette.textPrimary, Modifier.size(16.dp))
            } else {
                MoonIcon(palette.textPrimary, Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun SampleTaskBody(
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Box(modifier = modifier.padding(16.dp), contentAlignment = Alignment.Center) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = palette.surface,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "示例模式不访问真实服务",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = palette.textPrimary,
                )
                Text(
                    text = "当前是隔离的示例模式，不会请求任务列表、GPU 状态或事件流。请在设置中连接服务器档案后查看任务中心。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textSecondary,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    ReviewButton(
                        text = "打开设置",
                        onClick = onOpenSettings,
                        contentBlock = {},
                    )
                }
            }
        }
    }
}

@Composable
private fun TaskListPane(
    state: JobCenterState,
    monitor: JobMonitor,
    scope: kotlinx.coroutines.CoroutineScope,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Column(modifier = modifier) {
        GpuStatusCard(
            gpu = state.gpu,
            loading = state.gpu.loading,
            canRefresh = !state.unauthorized,
            onRefresh = { scope.launch { monitor.refreshNow() } },
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Spacer(Modifier.height(8.dp))
        Column(
            modifier = Modifier.padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TaskFilterRow(
                labels = JobStageFilter.entries.map { it.label },
                selectedIndex = JobStageFilter.entries.indexOf(state.stageFilter),
                onSelect = { index ->
                    val stage = JobStageFilter.entries[index]
                    scope.launch { monitor.setFilters(stage, state.statusFilter) }
                },
            )
            TaskFilterRow(
                labels = JobStatusFilter.entries.map { it.label },
                selectedIndex = JobStatusFilter.entries.indexOf(state.statusFilter),
                onSelect = { index ->
                    val status = JobStatusFilter.entries[index]
                    scope.launch { monitor.setFilters(state.stageFilter, status) }
                },
            )
        }
        val listError = state.listError
        if (!listError.isNullOrBlank()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                shape = RoundedCornerShape(16.dp),
                color = if (state.unauthorized) palette.dangerFill else palette.warningFill,
            ) {
                Text(
                    text = if (state.unauthorized) "已停止刷新：$listError" else "刷新失败：$listError",
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (state.unauthorized) palette.dangerContent else palette.warningContent,
                )
            }
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.jobs.isEmpty()) {
                item(key = "empty") {
                    val message = when {
                        state.listLoading -> "正在加载任务…"
                        state.unauthorized -> "未授权，已停止请求"
                        listError != null -> "无法加载任务"
                        else -> "暂无符合条件的任务"
                    }
                    Text(
                        text = message,
                        modifier = Modifier.padding(vertical = 20.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textMuted,
                    )
                }
            } else {
                items(state.jobs, key = { it.jobId }) { job ->
                    JobListRow(
                        job = job,
                        selected = state.activeDetailJobId == job.jobId,
                        onClick = { monitor.openDetail(job.jobId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun JobListRow(
    job: JobOut,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = studioPalette()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(if (selected) palette.surfaceSoft else palette.surface)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${job.stage} / ${job.action}",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = job.jobId,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            TaskStatusPill(status = job.status)
        }
        JobProgressSummary(job = job)
        if (job.errorMsg.isNotBlank()) {
            Text(
                text = if (isRestartInterrupted(job)) "服务重启中断：${job.errorMsg}" else job.errorMsg,
                style = MaterialTheme.typography.labelSmall,
                color = palette.dangerContent,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (job.updatedAt.isNotBlank()) {
            Text(
                text = "更新于 ${job.updatedAt}",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
                maxLines = 1,
            )
        }
    }
}
