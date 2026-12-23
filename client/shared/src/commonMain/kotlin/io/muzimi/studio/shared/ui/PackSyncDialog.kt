package io.muzimi.studio.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.jobs.jobProgressLabel
import io.muzimi.studio.shared.jobs.jobStatusLabel
import io.muzimi.studio.shared.pack.PackSyncGate
import io.muzimi.studio.shared.pack.PackSyncOptions
import io.muzimi.studio.shared.pack.PackSyncPrecheck
import io.muzimi.studio.shared.pack.PackSyncState
import io.muzimi.studio.shared.pack.isBusy
import kotlinx.coroutines.launch

@Composable
fun PackSyncDialog(
    gate: PackSyncGate,
    packTitle: String,
    onDismiss: () -> Unit,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    val state by gate.state.collectAsState()
    var options by remember(gate) { mutableStateOf(PackSyncOptions()) }

    LaunchedEffect(gate) {
        if (gate.state.value is PackSyncState.Idle) {
            gate.preflight(options)
        }
    }

    val dismissible = !state.isBusy &&
        state !is PackSyncState.Enqueued &&
        state !is PackSyncState.Tracking
    val optionsEnabled = !state.isBusy &&
        !gate.isLocked &&
        state !is PackSyncState.Enqueued &&
        state !is PackSyncState.Tracking &&
        state !is PackSyncState.Succeeded

    fun updateOptions(next: PackSyncOptions) {
        if (next == options) return
        options = next
        gate.changeOptions(next)
    }

    AlertDialog(
        onDismissRequest = { if (dismissible) onDismiss() },
        modifier = Modifier.testTag("pack-sync-dialog"),
        title = {
            Column {
                Text("贴纸包同步预检与确认", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = packTitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                    maxLines = 1,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "预检固定 execute=false / confirm=false；确认时仅发送一次 execute=true / confirm=true。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary,
                )
                PackSyncOptionsControls(
                    options = options,
                    enabled = optionsEnabled,
                    onChange = ::updateOptions,
                )
                when (val current = state) {
                    PackSyncState.Idle -> DialogNotice("尚未预检")
                    PackSyncState.Checking -> DialogNotice("正在执行 dry-run 预检…")
                    PackSyncState.Rechecking -> DialogNotice("正在复查贴纸包内容…")
                    is PackSyncState.Invalidated -> {
                        DialogNotice(current.reason, warning = true)
                        ReloadPreflightButton(gate, options, scope)
                    }
                    is PackSyncState.PreflightReady -> {
                        PrecheckSummary(current.precheck)
                        var acknowledged by remember(current.precheck.id) { mutableStateOf(false) }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = acknowledged,
                                onCheckedChange = { acknowledged = it },
                                enabled = !state.isBusy && !gate.isLocked,
                            )
                            Text(
                                text = "我已核对 valid 与警告，确认提交远程同步",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.textPrimary,
                            )
                        }
                        Button(
                            onClick = {
                                scope.launch { gate.confirm(current.precheck.id) }
                            },
                            enabled = acknowledged && !state.isBusy && !gate.isLocked,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("二次确认同步")
                        }
                        TextButton(
                            onClick = { scope.launch { gate.preflight(options) } },
                            enabled = !state.isBusy && !gate.isLocked,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("重新预检")
                        }
                    }
                    is PackSyncState.Blocked -> {
                        PrecheckSummary(current.precheck)
                        DialogNotice("valid=false，禁止确认；请修正贴纸包后重新预检。", error = true)
                        ReloadPreflightButton(gate, options, scope)
                    }
                    is PackSyncState.Executing -> DialogNotice("已发送二次确认，等待服务端响应…")
                    is PackSyncState.Enqueued -> {
                        DialogNotice(
                            "同步任务已入队（${current.jobId}），尚未成功；正在跟踪任务终态…",
                            warning = true,
                        )
                    }
                    is PackSyncState.Tracking -> {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = palette.surfaceSoft,
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Text(
                                    text = "任务 ${current.jobId}：${jobStatusLabel(current.job.status)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.textPrimary,
                                )
                                Text(
                                    text = "进度：${jobProgressLabel(current.job)} · 尚未成功，等待终态",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.textSecondary,
                                )
                            }
                        }
                    }
                    is PackSyncState.Succeeded -> {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = palette.successFill,
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Text(
                                    text = "同步完成：任务 ${current.jobId} 终态 succeeded",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = palette.successContent,
                                )
                                Text(
                                    text = "进度：${jobProgressLabel(current.job)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.successContent,
                                )
                            }
                        }
                    }
                    is PackSyncState.Failed -> {
                        DialogNotice(current.message, error = true)
                        if (current.jobId != null) {
                            DialogNotice("任务编号：${current.jobId}（不会自动重试）", warning = true)
                        }
                    }
                    is PackSyncState.Unauthorized -> DialogNotice(current.message, error = true)
                    is PackSyncState.UnknownResult -> {
                        DialogNotice(current.message, error = true)
                        if (current.jobId != null) {
                            DialogNotice("任务编号：${current.jobId}", warning = true)
                        }
                    }
                }
            }
        },
        confirmButton = {
            val label = when (state) {
                is PackSyncState.Succeeded,
                is PackSyncState.Failed,
                is PackSyncState.Unauthorized,
                is PackSyncState.UnknownResult -> "关闭"
                else -> "取消"
            }
            TextButton(onClick = onDismiss, enabled = dismissible) { Text(label) }
        },
    )
}

@Composable
private fun ReloadPreflightButton(
    gate: PackSyncGate,
    options: PackSyncOptions,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    Button(
        onClick = { scope.launch { gate.preflight(options) } },
        enabled = !gate.isLocked,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("重新预检（dry-run）")
    }
}

@Composable
private fun PackSyncOptionsControls(
    options: PackSyncOptions,
    enabled: Boolean,
    onChange: (PackSyncOptions) -> Unit,
) {
    val palette = studioPalette()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        OptionRow(
            label = "同步远端标题与贴纸顺序更新（sync_updates）",
            checked = options.syncUpdates,
            enabled = enabled,
            onChange = { onChange(options.copy(syncUpdates = it)) },
        )
        OptionRow(
            label = "上传缩略图（upload_thumbnail）",
            checked = options.uploadThumbnail,
            enabled = enabled,
            onChange = { onChange(options.copy(uploadThumbnail = it)) },
        )
        OptionRow(
            label = "要求全部已审核（require_reviewed）",
            checked = options.requireReviewed,
            enabled = enabled,
            onChange = { onChange(options.copy(requireReviewed = it)) },
        )
        OptionRow(
            label = "跳过 ffprobe（skip_ffprobe）",
            checked = options.skipFfprobe,
            enabled = enabled,
            onChange = { onChange(options.copy(skipFfprobe = it)) },
        )
        Text(
            text = if (enabled) "修改选项会作废现有预检/确认；切换服务器或贴纸包变更同样作废。" else "当前阶段选项已锁定。",
            style = MaterialTheme.typography.labelSmall,
            color = palette.textMuted,
        )
    }
}

@Composable
private fun OptionRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val palette = studioPalette()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange, enabled = enabled)
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (enabled) palette.textPrimary else palette.textMuted,
        )
    }
}

@Composable
private fun PrecheckSummary(precheck: PackSyncPrecheck) {
    val palette = studioPalette()
    val validFill = if (precheck.valid) palette.successFill else palette.dangerFill
    val validContent = if (precheck.valid) palette.successContent else palette.dangerContent
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = validFill,
    ) {
        Text(
            text = "valid = ${precheck.valid}",
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = validContent,
        )
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = if (precheck.warnings.isEmpty()) palette.surfaceSoft else palette.warningFill,
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = if (precheck.warnings.isEmpty()) "警告：无" else "警告（${precheck.warnings.size}）",
                style = MaterialTheme.typography.labelMedium,
                color = if (precheck.warnings.isEmpty()) palette.textSecondary else palette.warningContent,
            )
            precheck.warnings.forEach { warning ->
                Text(
                    text = "• $warning",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (precheck.warnings.isEmpty()) palette.textSecondary else palette.warningContent,
                )
            }
        }
    }
}

@Composable
private fun DialogNotice(
    text: String,
    warning: Boolean = false,
    error: Boolean = false,
) {
    val palette = studioPalette()
    val color = when {
        error -> palette.dangerContent
        warning -> palette.warningContent
        else -> palette.textSecondary
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = color,
    )
}
