package io.muzimi.studio.shared.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.userMessage
import io.muzimi.studio.shared.review.RejectScope
import io.muzimi.studio.shared.review.ReviewDraft
import io.muzimi.studio.shared.review.key
import io.muzimi.studio.shared.review.validateTelegramHtml
import kotlinx.coroutines.launch

@Composable
fun ServerCopyEditDialog(
    draft: ReviewDraft,
    onDismiss: () -> Unit,
    onSave: suspend (String, String) -> ApiResult<*>,
    onSaved: () -> Unit,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    var html by remember(draft.key) { mutableStateOf(draft.currentCopy) }
    var note by remember(draft.key) { mutableStateOf("") }
    var showSource by remember(draft.key) { mutableStateOf(false) }
    var saving by remember(draft.key) { mutableStateOf(false) }
    var error by remember(draft.key) { mutableStateOf<String?>(null) }
    val check = remember(html) { validateTelegramHtml(html) }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("编辑服务器文案", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "保存将调用 PUT /copy，写入服务器并生成修订快照。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TogglePill(
                        label = "富文本效果",
                        active = !showSource,
                        enabled = !saving,
                        onClick = { showSource = false },
                    )
                    TogglePill(
                        label = "HTML 源码",
                        active = showSource,
                        enabled = !saving,
                        onClick = { showSource = true },
                    )
                }
                if (showSource) {
                    OutlinedTextField(
                        value = html,
                        onValueChange = { html = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 260.dp)
                            .testTag("server-copy-source"),
                        label = { Text("Telegram HTML") },
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        enabled = !saving,
                    )
                } else {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = 240.dp)
                            .testTag("server-copy-preview"),
                        shape = RoundedCornerShape(14.dp),
                        color = palette.surfaceSoft,
                        border = BorderStroke(1.dp, palette.outline),
                    ) {
                        Text(
                            text = if (html.isBlank()) AnnotatedString("（空文案）") else renderTelegramHtml(html, palette),
                            modifier = Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 21.sp),
                            color = palette.textPrimary,
                        )
                    }
                }
                Text(
                    text = "长度 ${html.length} / 4096（媒体配文建议 ≤ 1024）",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (check.isValid) palette.textMuted else palette.dangerContent,
                )
                check.errors.forEach { issue ->
                    Text(
                        text = issue,
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.dangerContent,
                    )
                }
                check.warnings.forEach { warning ->
                    Text(
                        text = warning,
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.warningContent,
                    )
                }
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it.take(2000) },
                    modifier = Modifier.fillMaxWidth().testTag("server-copy-note"),
                    label = { Text("修改说明（可选）") },
                    maxLines = 2,
                    enabled = !saving,
                )
                if (error != null) {
                    Text(
                        text = error.orEmpty(),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.dangerContent,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    saving = true
                    error = null
                    scope.launch {
                        val result = onSave(html, note)
                        if (result is ApiResult.Success<*>) {
                            saving = false
                            onSaved()
                        } else {
                            saving = false
                            error = (result as? ApiResult.Failure)?.error?.userMessage() ?: "保存失败"
                        }
                    }
                },
                enabled = !saving && check.isValid,
                modifier = Modifier.testTag("server-copy-save"),
            ) {
                Text(if (saving) "保存中…" else "保存到服务器")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving, modifier = Modifier.testTag("server-copy-cancel")) {
                Text("取消")
            }
        },
    )
}

@Composable
fun ServerRejectDialog(
    draft: ReviewDraft,
    onDismiss: () -> Unit,
    onConfirm: suspend (String, RejectScope) -> ApiResult<*>,
    onRejected: () -> Unit,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    var feedback by remember(draft.key) { mutableStateOf(draft.summary.lastFeedback.ifBlank { draft.summary.reviewNote }) }
    var selectedScope by remember(draft.key) { mutableStateOf(RejectScope.COPY) }
    var submitting by remember(draft.key) { mutableStateOf(false) }
    var error by remember(draft.key) { mutableStateOf<String?>(null) }
    val valid = feedback.trim().isNotEmpty() && feedback.length <= 2000
    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text("退回草稿", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "退回范围（单选）· 固定 auto_revise=false，不触发 AI 修订。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                )
                Column {
                    RejectScope.entries.forEach { option ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(enabled = !submitting, role = Role.RadioButton) {
                                    selectedScope = option
                                }
                                .testTag("reject-scope-${option.wire}")
                                .padding(vertical = 1.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = selectedScope == option,
                                onClick = null,
                                enabled = !submitting,
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = "${option.label}（${option.wire}）",
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.textPrimary,
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = feedback,
                    onValueChange = { value ->
                        if (value.length <= 2000) feedback = value
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 110.dp)
                        .testTag("server-reject-feedback"),
                    label = { Text("退回反馈（1..2000 字符）") },
                    enabled = !submitting,
                    maxLines = 6,
                )
                Text(
                    text = "${feedback.length} / 2000",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (valid) palette.textMuted else palette.dangerContent,
                )
                Text(
                    text = "auto_revise=false · 仅记录退回事件与反馈",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary,
                )
                if (error != null) {
                    Text(
                        text = error.orEmpty(),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.dangerContent,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    submitting = true
                    error = null
                    scope.launch {
                        val result = onConfirm(feedback, selectedScope)
                        if (result is ApiResult.Success<*>) {
                            submitting = false
                            onRejected()
                        } else {
                            submitting = false
                            error = (result as? ApiResult.Failure)?.error?.userMessage() ?: "退回失败"
                        }
                    }
                },
                enabled = !submitting && valid,
                modifier = Modifier.testTag("server-reject-confirm"),
            ) {
                Text(if (submitting) "提交中…" else "提交退回")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !submitting, modifier = Modifier.testTag("server-reject-cancel")) {
                Text("取消")
            }
        },
    )
}

@Composable
private fun TogglePill(
    label: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val palette = studioPalette()
    Text(
        text = label,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (active) palette.primary else palette.surfaceSoft)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
        color = if (active) palette.onPrimary else palette.textSecondary,
    )
}
