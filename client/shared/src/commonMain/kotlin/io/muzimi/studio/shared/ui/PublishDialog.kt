package io.muzimi.studio.shared.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.review.PUBLISH_TARGET_CHANNEL
import io.muzimi.studio.shared.review.PublishGate
import io.muzimi.studio.shared.review.PublishGateState
import io.muzimi.studio.shared.review.PublishMediaChoice
import io.muzimi.studio.shared.review.PublishParams
import io.muzimi.studio.shared.review.PublishPrecheck
import io.muzimi.studio.shared.review.ReviewDraft
import io.muzimi.studio.shared.review.isBusy
import io.muzimi.studio.shared.review.key
import kotlinx.coroutines.launch

private val PublishGateState.precheckOrNull: PublishPrecheck?
    get() = when (this) {
        is PublishGateState.NeedsRiskConfirmation -> precheck
        is PublishGateState.PrecheckReady -> precheck
        is PublishGateState.Executing -> precheck
        is PublishGateState.Published -> precheck
        is PublishGateState.RecoveredPublished -> precheck
        is PublishGateState.UnknownResult -> precheck
        else -> null
    }

@Composable
fun PublishDialog(
    draft: ReviewDraft,
    gate: PublishGate,
    onDismiss: () -> Unit,
    onPublished: () -> Unit,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    val state by gate.state.collectAsState()
    var params by remember(gate) {
        mutableStateOf(state.precheckOrNull?.params ?: PublishParams())
    }
    var riskChecked by remember(gate) { mutableStateOf(false) }

    LaunchedEffect(gate) {
        if (gate.state.value is PublishGateState.Idle) {
            gate.preflight(params)
        }
    }
    LaunchedEffect(state) {
        if (state is PublishGateState.Published || state is PublishGateState.RecoveredPublished) {
            onPublished()
        }
    }

    fun updateParams(next: PublishParams) {
        if (params == next) return
        params = next
        riskChecked = false
        gate.changeParams(next)
    }

    fun safeClose() {
        if (state is PublishGateState.Executing) return
        when (state) {
            is PublishGateState.Checking,
            is PublishGateState.Rechecking,
            is PublishGateState.NeedsRiskConfirmation,
            is PublishGateState.PrecheckReady -> gate.invalidate("用户取消")
            else -> Unit
        }
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = {
            if (state !is PublishGateState.Executing) safeClose()
        },
        modifier = Modifier.testTag("publish-dialog"),
        title = {
            Column {
                Text("发布预检与确认", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = draft.summary.title,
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
                    text = "目标固定为 $PUBLISH_TARGET_CHANNEL · 预检 execute=false / confirm=false · 确认时才发送双 true",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary,
                )
                if (state !is PublishGateState.Executing && !state.isBusy && !state.isLockedState()) {
                    PublishParamControls(
                        params = params,
                        enabled = true,
                        onChange = ::updateParams,
                    )
                }
                when (val current = state) {
                    PublishGateState.Idle,
                    is PublishGateState.Checking -> StatusBlock(
                        if (current is PublishGateState.Checking) "正在刷新最新详情并执行零写入预检…" else "尚未预检",
                    )
                    is PublishGateState.Invalidated -> {
                        StatusBlock(current.reason)
                        PreflightAgainButton(params, gate, scope)
                    }
                    is PublishGateState.NeedsRiskConfirmation -> {
                        RiskBlock(
                            precheck = current.precheck,
                            checked = riskChecked,
                            busy = false,
                            onCheckedChange = { riskChecked = it },
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    scope.launch { gate.acknowledgeRisk(current.precheck.id, params) }
                                },
                                enabled = riskChecked,
                                modifier = Modifier.testTag("publish-risk-repreflight"),
                            ) { Text("确认风险并重新预检") }
                        }
                    }
                    is PublishGateState.Rechecking -> StatusBlock("用户已确认，正在复查详情是否仍与预检一致…")
                    is PublishGateState.PrecheckReady -> {
                        PrecheckSummary(current.precheck)
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        gate.confirm(snapshotId = current.precheck.id, params = params)
                                    }
                                },
                                enabled = params == current.precheck.params,
                                modifier = Modifier.testTag("publish-confirm"),
                            ) {
                                Text(if (current.precheck.sendsForce) "确认发布（过期强发）" else "确认发布")
                            }
                        }
                        Text(
                            text = if (current.precheck.sendsForce) {
                                "将发送 execute=true、confirm=true、force=true（已独立确认过期风险并重新预检）"
                            } else {
                                "点击确认后再次复查修订/更新时间/文案/过期/媒体/目标/通知均未变化，才发送 execute=true、confirm=true"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textMuted,
                        )
                    }
                    is PublishGateState.Executing -> StatusBlock(
                        "发布请求已发出，请等待响应；双击已互斥，超时不会自动重试。",
                    )
                    is PublishGateState.Published -> {
                        StatusBlock("发布成功 · 消息 ID：${current.response.messageIds.joinToString(", ")}")
                        PrecheckSummary(current.precheck)
                    }
                    is PublishGateState.RecoveredPublished -> {
                        StatusBlock("核对完成：服务器详情显示已发布（状态 ${current.detail.draft.status}），禁止重复发布。")
                        current.precheck?.let { PrecheckSummary(it) }
                    }
                    is PublishGateState.AlreadyPublished -> StatusBlock(current.message)
                    is PublishGateState.StaleConflict -> {
                        StatusBlock(current.message)
                        PreflightAgainButton(params, gate, scope)
                    }
                    is PublishGateState.ContentChanged -> {
                        StatusBlock(current.message)
                        PreflightAgainButton(params, gate, scope)
                    }
                    is PublishGateState.NotEligible -> StatusBlock(current.message)
                    is PublishGateState.Unauthorized -> StatusBlock(current.message)
                    is PublishGateState.Failed -> {
                        StatusBlock(current.message)
                        if (!gate.isLocked) PreflightAgainButton(params, gate, scope)
                    }
                    is PublishGateState.UnknownResult -> {
                        StatusBlock(current.message)
                        if (current.reconcileNote.isNotBlank()) {
                            Text(
                                text = current.reconcileNote,
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.warningContent,
                            )
                        }
                        Button(
                            onClick = { scope.launch { gate.reconcileUnknown() } },
                            modifier = Modifier.testTag("publish-reconcile"),
                        ) { Text("核对详情与审核记录") }
                        Text(
                            text = "结果未知期间已锁定，不会自动重发，也不会再次发送 execute=true。",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.dangerContent,
                        )
                    }
                }
                if (state.precheckOrNull != null && state !is PublishGateState.PrecheckReady &&
                    state !is PublishGateState.Published && state !is PublishGateState.RecoveredPublished
                ) {
                    if (state !is PublishGateState.NeedsRiskConfirmation && state !is PublishGateState.Executing) {
                        PrecheckSummary(state.precheckOrNull!!)
                    }
                }
            }
        },
        confirmButton = {
            when (state) {
                is PublishGateState.Published,
                is PublishGateState.RecoveredPublished,
                is PublishGateState.AlreadyPublished,
                is PublishGateState.NotEligible,
                is PublishGateState.Unauthorized -> TextButton(
                    onClick = { onDismiss() },
                    modifier = Modifier.testTag("publish-done"),
                ) { Text("完成") }
                else -> Unit
            }
        },
        dismissButton = {
            if (state !is PublishGateState.Executing) {
                TextButton(
                    onClick = ::safeClose,
                    modifier = Modifier.testTag("publish-cancel"),
                ) { Text(if (state is PublishGateState.Published || state is PublishGateState.RecoveredPublished) "关闭" else "取消") }
            }
        },
    )
}

private fun PublishGateState.isLockedState(): Boolean =
    this is PublishGateState.Published ||
        this is PublishGateState.RecoveredPublished ||
        this is PublishGateState.AlreadyPublished ||
        this is PublishGateState.UnknownResult

@Composable
private fun PreflightAgainButton(
    params: PublishParams,
    gate: PublishGate,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    Button(
        onClick = { scope.launch { gate.preflight(params) } },
        modifier = Modifier.testTag("publish-preflight"),
    ) { Text("重新预检") }
}

@Composable
private fun StatusBlock(message: String) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = palette.surfaceSoft,
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(10.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = palette.textPrimary,
        )
    }
}

@Composable
private fun PublishParamControls(
    params: PublishParams,
    enabled: Boolean,
    onChange: (PublishParams) -> Unit,
) {
    val palette = studioPalette()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("发布形式（变更会作废已预检/确认）", style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            PublishMediaChoice.entries.forEach { choice ->
                Row(
                    modifier = Modifier
                        .clickable(enabled = enabled, role = Role.RadioButton) {
                            onChange(params.copy(mediaType = choice))
                        }
                        .testTag("publish-media-${choice.wire}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = params.mediaType == choice,
                        onClick = null,
                        enabled = enabled,
                    )
                    Text(choice.label, style = MaterialTheme.typography.labelSmall, color = palette.textPrimary)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "静音发布（disable_notification）",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall,
                color = palette.textSecondary,
            )
            Switch(
                checked = params.disableNotification,
                enabled = enabled,
                onCheckedChange = { onChange(params.copy(disableNotification = it)) },
                modifier = Modifier.testTag("publish-mute"),
            )
        }
    }
}

@Composable
private fun RiskBlock(
    precheck: PublishPrecheck,
    checked: Boolean,
    busy: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("publish-risk-panel"),
        shape = RoundedCornerShape(14.dp),
        color = palette.warningFill,
        border = BorderStroke(1.dp, palette.warningContent.copy(alpha = 0.4f)),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "过期强发风险确认",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                color = palette.warningContent,
            )
            Text(
                text = "草稿已过期/待重建：${precheck.staleReason.ifBlank { "贴纸内容已变更" }}。强发可能发布过期预览。需要独立勾选风险确认并重新预检后才可执行。",
                style = MaterialTheme.typography.labelSmall,
                color = palette.warningContent,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !busy, role = Role.Checkbox) { onCheckedChange(!checked) }
                    .testTag("publish-risk-check"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = checked, onCheckedChange = null, enabled = !busy)
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "我已知悉过期风险，同意强发",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.warningContent,
                )
            }
            precheck.warnings.forEach { warning ->
                Text("· $warning", style = MaterialTheme.typography.labelSmall, color = palette.warningContent)
            }
        }
    }
}

@Composable
private fun PrecheckSummary(precheck: PublishPrecheck) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("publish-precheck-summary"),
        shape = RoundedCornerShape(14.dp),
        color = palette.surfaceSoft,
        border = BorderStroke(1.dp, palette.outline),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            MetaText("实际预检通道", precheck.channelId)
            MetaText("媒体形式", "${precheck.params.mediaType.label}（${precheck.params.mediaType.wire}）")
            MetaText("静音通知", if (precheck.params.disableNotification) "是" else "否")
            MetaText("修订 / 更新时间", "rev=${precheck.revisionId ?: "-"} · ${precheck.updatedAt.ifBlank { "-" }}")
            MetaText("过期状态", if (precheck.isStale) "是（${precheck.staleReason.ifBlank { "待重建" }}）" else "否")
            MetaText("媒体文件", precheck.mediaPaths.joinToString(", ").ifBlank { "无（纯文本）" })
            MetaText(
                "媒体 URL",
                listOfNotNull(
                    precheck.mediaUrls.animatedGridUrl?.let { "动画 $it" },
                    precheck.mediaUrls.staticGridUrl?.let { "静态 $it" },
                ).joinToString("；").ifBlank { "无" },
            )
            Text(
                text = "文案源码",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textSecondary,
            )
            Surface(
                modifier = Modifier.fillMaxWidth().heightIn(max = 110.dp),
                shape = RoundedCornerShape(10.dp),
                color = palette.surface,
            ) {
                Text(
                    text = precheck.telegramHtml,
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(8.dp)
                        .testTag("publish-precheck-copy-source"),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = palette.textPrimary,
                )
            }
            Text(
                text = "富文本效果",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textSecondary,
            )
            Text(
                text = renderTelegramHtml(precheck.telegramHtml, palette),
                modifier = Modifier.testTag("publish-precheck-copy-preview"),
                style = MaterialTheme.typography.bodySmall,
                color = palette.textPrimary,
            )
            MetaText(
                "警告",
                precheck.warnings.joinToString("；").ifBlank { "无" },
            )
        }
    }
}

@Composable
private fun MetaText(label: String, value: String) {
    val palette = studioPalette()
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "$label：",
            style = MaterialTheme.typography.labelSmall,
            color = palette.textMuted,
        )
        Text(
            text = value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelSmall,
            color = palette.textPrimary,
        )
    }
}
