package io.muzimi.studio.shared.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.muzimi.studio.shared.api.generated.DraftRevisionOut
import io.muzimi.studio.shared.api.generated.DraftTemplateLockedFields
import io.muzimi.studio.shared.api.generated.ReviewEventOut
import io.muzimi.studio.shared.jobs.jobStatusLabel
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.userMessage
import io.muzimi.studio.shared.review.DiffLine
import io.muzimi.studio.shared.review.DiffLineKind
import io.muzimi.studio.shared.review.DraftRevisionState
import io.muzimi.studio.shared.review.MAX_PINNED_PREVIEW_STICKERS
import io.muzimi.studio.shared.review.MAX_TEMPLATE_FEEDBACK
import io.muzimi.studio.shared.review.PreviewStickerChoice
import io.muzimi.studio.shared.review.ReviewDraft
import io.muzimi.studio.shared.review.key
import io.muzimi.studio.shared.review.templateModeLabel
import io.muzimi.studio.shared.review.templateNameLabel
import kotlinx.coroutines.launch

@Composable
fun ServerRevisionPanel(
    state: DraftRevisionState,
    onOpenTemplateRevision: () -> Unit,
    onOpenAiRevision: () -> Unit,
    onOpenRebuildPreview: () -> Unit,
    onRefreshHistory: () -> Unit,
    onRestoreRevision: (DraftRevisionOut) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    val busy = state.actionBusy != null || state.detailLoading
    val currentId = state.currentRevisionId
    var advancedExpanded by remember { mutableStateOf(false) }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = palette.surface,
        border = BorderStroke(1.dp, palette.outline),
        shadowElevation = 4.dp,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "改稿与历史",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.textPrimary,
                )
                if (state.historyLoading) {
                    Text(
                        text = "历史加载中…",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textMuted,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ReviewButton(
                    text = "模板改稿",
                    onClick = onOpenTemplateRevision,
                    enabled = !busy,
                    modifier = Modifier.weight(1f).testTag("open-template-revision"),
                    fill = palette.editFill,
                    content = palette.editContent,
                ) {}
                ReviewButton(
                    text = "重建预览",
                    onClick = onOpenRebuildPreview,
                    enabled = !busy,
                    modifier = Modifier.weight(1f).testTag("open-rebuild-preview"),
                    fill = palette.primary,
                    content = palette.onPrimary,
                ) {}
            }
            TextButton(
                onClick = { advancedExpanded = !advancedExpanded },
                enabled = !busy,
                modifier = Modifier.testTag("toggle-advanced-actions"),
            ) {
                Text(
                    text = if (advancedExpanded) "收起高级操作" else "高级操作：非模板 AI 改稿",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.textSecondary,
                )
            }
            if (advancedExpanded) {
                ReviewButton(
                    text = "AI 改稿（高级）",
                    onClick = onOpenAiRevision,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("open-ai-revision"),
                    fill = palette.surfaceSoft,
                    content = palette.textPrimary,
                ) {}
            }
            ReviewButton(
                text = if (state.historyLoading) "正在刷新历史…" else "刷新修订与事件",
                onClick = onRefreshHistory,
                enabled = !busy && !state.historyLoading,
                modifier = Modifier.fillMaxWidth().testTag("refresh-history"),
                fill = palette.surfaceSoft,
                content = palette.textPrimary,
            ) {}
            state.actionBusy?.let { busyLabel ->
                Text(
                    text = "操作进行中：$busyLabel",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary,
                )
            }
            state.error?.takeIf { it.isNotBlank() }?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.dangerContent,
                )
            }
            state.candidateConflict?.takeIf { it.isNotBlank() }?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.warningContent,
                )
            }
            state.templateConflict?.takeIf { it.isNotBlank() }?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.warningContent,
                )
            }
            state.rebuildJob?.let { job ->
                val tone = when (job.status) {
                    "succeeded" -> palette.successContent
                    "failed" -> palette.dangerContent
                    "cancelled" -> palette.warningContent
                    else -> palette.editContent
                }
                Text(
                    text = "预览重建 ${job.jobId} · ${jobStatusLabel(job.status)}" +
                        (job.error?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = tone,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SoftDivider()
            Text(
                text = "修订（最新在前）",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textSecondary,
            )
            if (state.revisions.isEmpty()) {
                Text(
                    text = if (state.historyLoading) "正在加载修订…" else "暂无修订记录",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.revisions.forEach { revision ->
                        RevisionRow(
                            revision = revision,
                            isCurrent = revision.revisionId == currentId,
                            enabled = !busy,
                            onRestore = { onRestoreRevision(revision) },
                        )
                    }
                }
            }
            SoftDivider()
            Text(
                text = "审核事件（最新在前）",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textSecondary,
            )
            if (state.events.isEmpty()) {
                Text(
                    text = if (state.historyLoading) "正在加载事件…" else "暂无审核事件",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    state.events.forEach { event ->
                        EventRow(event)
                    }
                }
            }
            state.historyError?.takeIf { it.isNotBlank() }?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.dangerContent,
                )
            }
        }
    }
}

@Composable
private fun RevisionRow(
    revision: DraftRevisionOut,
    isCurrent: Boolean,
    enabled: Boolean,
    onRestore: () -> Unit,
) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = palette.surfaceSoft,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "#${revision.revisionNo} · ${revisionSourceLabel(revision.source)}",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isCurrent) {
                    Text(
                        text = "当前",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.successContent,
                    )
                } else {
                    TextButton(
                        onClick = onRestore,
                        enabled = enabled,
                        modifier = Modifier.testTag("restore-revision-${revision.revisionId}"),
                    ) {
                        Text(
                            text = "回滚",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (enabled) palette.primary else palette.textMuted,
                        )
                    }
                }
            }
            if (revision.feedback.isNotBlank()) {
                Text(
                    text = revision.feedback,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val firstLine = revision.telegramHtml.lineSequence().firstOrNull().orEmpty()
            if (firstLine.isNotBlank()) {
                Text(
                    text = firstLine,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = palette.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (revision.createdAt.isNotBlank()) {
                Text(
                    text = revision.createdAt,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                )
            }
        }
    }
}

@Composable
private fun EventRow(event: ReviewEventOut) {
    val palette = studioPalette()
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(
            text = "#${event.eventId} · ${reviewEventLabel(event.eventType)}" +
                if (event.createdAt.isNotBlank()) " · ${event.createdAt}" else "",
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = palette.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (event.fromStatus.isNotBlank() || event.toStatus.isNotBlank()) {
            Text(
                text = "${event.fromStatus.ifBlank { "-" }} → ${event.toStatus.ifBlank { "-" }}" +
                    if (event.scope.isNotBlank()) " · ${event.scope}" else "",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (event.feedback.isNotBlank()) {
            Text(
                text = event.feedback,
                style = MaterialTheme.typography.labelSmall,
                color = palette.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun TemplateRevisionDialog(
    draft: ReviewDraft,
    state: DraftRevisionState,
    onDismiss: () -> Unit,
    onRequest: suspend (template: String, mode: String, feedback: String) -> ApiResult<*>,
    onConfirm: suspend (Long) -> ApiResult<*>,
    onSaved: () -> Unit,
    onDiscard: () -> Unit,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    val candidate = state.templateCandidate
    val busy = state.actionBusy != null
    var template by remember(draft.key) { mutableStateOf("standard") }
    var mode by remember(draft.key) { mutableStateOf("strict") }
    var feedback by remember(draft.key) { mutableStateOf("") }
    var acknowledged by remember(candidate?.id) { mutableStateOf(false) }
    var requestError by remember(draft.key) { mutableStateOf<String?>(null) }

    fun discardAndClose() {
        if (busy) return
        if (candidate != null) onDiscard()
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = { discardAndClose() },
        modifier = Modifier.testTag("template-revision-dialog"),
        title = {
            Text(
                text = if (candidate == null) "模板改稿（只读预览）" else "核对模板候选 Diff",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "服务端按真实元数据锁定角色、画师、版本、数量、链接与标签；预览不写入，确认后先复查版本，再用 PUT copy 只保存所见文本。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                )
                if (candidate == null) {
                    Text(
                        text = "模板",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.textSecondary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("standard", "minimal", "collection").forEach { option ->
                            SelectionChip(
                                label = templateNameLabel(option),
                                active = template == option,
                                enabled = !busy,
                                activeFill = palette.editFill,
                                activeContent = palette.editContent,
                                modifier = Modifier.testTag("template-option-$option"),
                                onClick = { template = option },
                            )
                        }
                    }
                    Text(
                        text = "模式",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.textSecondary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("strict", "polish").forEach { option ->
                            SelectionChip(
                                label = if (option == "strict") "严格（零模型）" else "润色（仅一段）",
                                active = mode == option,
                                enabled = !busy,
                                activeFill = palette.editFill,
                                activeContent = palette.editContent,
                                modifier = Modifier.testTag("template-mode-$option"),
                                onClick = { mode = option },
                            )
                        }
                    }
                    if (mode == "polish") {
                        OutlinedTextField(
                            value = feedback,
                            onValueChange = { value ->
                                if (value.length <= MAX_TEMPLATE_FEEDBACK) feedback = value
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp).testTag("template-revision-feedback"),
                            label = { Text("润色反馈（1..$MAX_TEMPLATE_FEEDBACK 字符）") },
                            enabled = !busy,
                            maxLines = 5,
                        )
                        Text(
                            text = "${feedback.length} / $MAX_TEMPLATE_FEEDBACK",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textMuted,
                        )
                        Text(
                            text = "润色只生成一段自由文字，锁定元数据不参与改写。",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textMuted,
                        )
                    } else {
                        Text(
                            text = "严格模式不调用任何模型，仅按真实元数据渲染所选模板。",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textMuted,
                        )
                    }
                    (requestError ?: state.error)?.takeIf { it.isNotBlank() }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.dangerContent,
                        )
                    }
                    state.templateConflict?.takeIf { it.isNotBlank() }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.warningContent,
                        )
                    }
                } else {
                    Text(
                        text = "模板：${templateNameLabel(candidate.template)} · 模式：${templateModeLabel(candidate.mode)}",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.textSecondary,
                    )
                    if (candidate.feedback.isNotBlank()) {
                        Text(
                            text = "反馈：${candidate.feedback}",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary,
                        )
                    }
                    if (candidate.modelUsed.isNotBlank()) {
                        Text(
                            text = "模型：${candidate.modelUsed}",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textMuted,
                        )
                    }
                    if (candidate.diffSummary.isNotBlank()) {
                        Text(
                            text = "摘要：${candidate.diffSummary}",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary,
                        )
                    }
                    candidate.warnings.forEach { warning ->
                        Text(
                            text = "警告：$warning",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.warningContent,
                        )
                    }
                    LockedFieldsSummary(candidate.lockedFields)
                    Text(
                        text = "逐行 Diff（- 原文删除 / + 候选新增）· 修订 #${candidate.baselineRevisionId ?: "-"}",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.textSecondary,
                    )
                    LineDiffList(candidate.lines, tag = "template-revision-diff")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = acknowledged,
                            onCheckedChange = { acknowledged = it },
                            enabled = !busy,
                            modifier = Modifier.testTag("template-revision-ack"),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "我已逐行核对原文与模板候选，确认只保存所见文本",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textPrimary,
                        )
                    }
                    state.error?.takeIf { it.isNotBlank() }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.dangerContent,
                        )
                    }
                    state.templateConflict?.takeIf { it.isNotBlank() }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.warningContent,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (candidate == null) {
                Button(
                    onClick = {
                        requestError = null
                        scope.launch {
                            val result = onRequest(template, mode, feedback)
                            if (result is ApiResult.Failure) {
                                requestError = result.error.userMessage()
                            }
                        }
                    },
                    enabled = !busy && (mode == "strict" || (feedback.trim().isNotEmpty() && feedback.length <= MAX_TEMPLATE_FEEDBACK)),
                    modifier = Modifier.testTag("template-revision-request"),
                ) {
                    Text(if (busy) "生成中…" else "生成候选（不写入）")
                }
            } else {
                Button(
                    onClick = {
                        scope.launch {
                            val result = onConfirm(candidate.id)
                            if (result is ApiResult.Success<*>) {
                                onSaved()
                            } else if (result is ApiResult.Failure) {
                                requestError = result.error.userMessage()
                            }
                        }
                    },
                    enabled = !busy && acknowledged,
                    modifier = Modifier.testTag("template-revision-confirm"),
                ) {
                    Text(if (busy) "保存中…" else "确认保存所见文案")
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = { discardAndClose() },
                enabled = !busy,
                modifier = Modifier.testTag("template-revision-cancel"),
            ) {
                Text(if (candidate == null) "取消" else "放弃候选")
            }
        },
    )
}

@Composable
private fun LockedFieldsSummary(lockedFields: DraftTemplateLockedFields) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("template-locked-fields"),
        shape = RoundedCornerShape(14.dp),
        color = palette.surfaceSoft,
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "锁定元数据（服务端生成，不可改写）",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textSecondary,
            )
            Text(
                text = "角色：${lockedFields.characterName} · 画师：${lockedFields.artistName} · 共 ${lockedFields.totalStickers} 张",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textPrimary,
            )
            if (lockedFields.versionCounts.isNotEmpty()) {
                Text(
                    text = "版本：" + lockedFields.versionCounts.entries.joinToString(" ｜ ") { "${it.key}（${it.value}张）" },
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textPrimary,
                )
            }
            if (lockedFields.packLinks.isNotEmpty()) {
                Text(
                    text = "贴纸包链接：${lockedFields.packLinks.joinToString("  ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textPrimary,
                )
            }
            if (lockedFields.hashtags.isNotEmpty()) {
                Text(
                    text = "标签：${lockedFields.hashtags.joinToString(" ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textPrimary,
                )
            }
        }
    }
}

@Composable
fun AiRevisionDialog(
    draft: ReviewDraft,
    state: DraftRevisionState,
    onDismiss: () -> Unit,
    onRequest: suspend (String) -> ApiResult<*>,
    onConfirm: suspend (Long) -> ApiResult<*>,
    onSaved: () -> Unit,
    onDiscard: () -> Unit,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    val candidate = state.candidate
    val busy = state.actionBusy != null
    var feedback by remember(draft.key) { mutableStateOf(candidate?.feedback.orEmpty()) }
    var acknowledged by remember(candidate?.id) { mutableStateOf(false) }
    var requestError by remember(draft.key) { mutableStateOf<String?>(null) }

    fun discardAndClose() {
        if (busy) return
        if (candidate != null) onDiscard()
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = { discardAndClose() },
        modifier = Modifier.testTag("ai-revision-dialog"),
        title = {
            Text(
                text = if (candidate == null) "AI 改稿预览" else "核对原文与候选 Diff",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "revise-copy 固定 apply=false，仅生成候选；确认后用 PUT copy 保存所见文案，不会自动再次生成。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                )
                if (candidate == null) {
                    OutlinedTextField(
                        value = feedback,
                        onValueChange = { value ->
                            if (value.length <= 2000) feedback = value
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp).testTag("ai-revision-feedback"),
                        label = { Text("修订反馈（1..2000 字符）") },
                        enabled = !busy,
                        maxLines = 5,
                    )
                    Text(
                        text = "${feedback.length} / 2000",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textMuted,
                    )
                    (requestError ?: state.error)?.takeIf { it.isNotBlank() }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.dangerContent,
                        )
                    }
                    state.candidateConflict?.takeIf { it.isNotBlank() }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.warningContent,
                        )
                    }
                } else {
                    Text(
                        text = "反馈：${candidate.feedback}",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.textSecondary,
                    )
                    if (candidate.modelUsed.isNotBlank()) {
                        Text(
                            text = "模型：${candidate.modelUsed}",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textMuted,
                        )
                    }
                    if (candidate.diffSummary.isNotBlank()) {
                        Text(
                            text = "摘要：${candidate.diffSummary}",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary,
                        )
                    }
                    candidate.warnings.forEach { warning ->
                        Text(
                            text = warning,
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.warningContent,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "逐行 Diff（- 原文删除 / + 候选新增）· 修订 #${candidate.baselineRevisionId ?: "-"}",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = palette.textSecondary,
                        )
                    }
                    LineDiffList(candidate.lines)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = acknowledged,
                            onCheckedChange = { acknowledged = it },
                            enabled = !busy,
                            modifier = Modifier.testTag("ai-revision-ack"),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "我已逐行核对原文与候选，确认保存所见候选文案",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textPrimary,
                        )
                    }
                    state.error?.takeIf { it.isNotBlank() }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.dangerContent,
                        )
                    }
                    state.candidateConflict?.takeIf { it.isNotBlank() }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.warningContent,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (candidate == null) {
                Button(
                    onClick = {
                        requestError = null
                        scope.launch {
                            val result = onRequest(feedback)
                            if (result is ApiResult.Failure) {
                                requestError = result.error.userMessage()
                            }
                        }
                    },
                    enabled = !busy && feedback.trim().isNotEmpty() && feedback.length <= 2000,
                    modifier = Modifier.testTag("ai-revision-request"),
                ) {
                    Text(if (busy) "生成中…" else "生成候选（不写入）")
                }
            } else {
                Button(
                    onClick = {
                        scope.launch {
                            val result = onConfirm(candidate.id)
                            if (result is ApiResult.Success<*>) {
                                onSaved()
                            } else if (result is ApiResult.Failure) {
                                requestError = result.error.userMessage()
                            }
                        }
                    },
                    enabled = !busy && acknowledged,
                    modifier = Modifier.testTag("ai-revision-confirm"),
                ) {
                    Text(if (busy) "保存中…" else "确认保存所见文案")
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = { discardAndClose() },
                enabled = !busy,
                modifier = Modifier.testTag("ai-revision-cancel"),
            ) {
                Text(if (candidate == null) "取消" else "放弃候选")
            }
        },
    )
}

@Composable
private fun LineDiffList(lines: List<DiffLine>, tag: String = "ai-revision-diff") {
    val palette = studioPalette()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 320.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(palette.surfaceSoft)
            .verticalScroll(rememberScrollState())
            .padding(8.dp)
            .testTag(tag),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        lines.forEach { line ->
            val prefix = when (line.kind) {
                DiffLineKind.SAME -> "  "
                DiffLineKind.ADDED -> "+ "
                DiffLineKind.REMOVED -> "- "
            }
            val background = when (line.kind) {
                DiffLineKind.ADDED -> palette.successFill
                DiffLineKind.REMOVED -> palette.dangerFill
                DiffLineKind.SAME -> Color.Transparent
            }
            val foreground = when (line.kind) {
                DiffLineKind.ADDED -> palette.successContent
                DiffLineKind.REMOVED -> palette.dangerContent
                DiffLineKind.SAME -> palette.textSecondary
            }
            Text(
                text = prefix + line.text,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .background(background)
                    .padding(horizontal = 6.dp, vertical = 3.dp),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 18.sp,
                ),
                color = foreground,
            )
        }
    }
}

@Composable
fun RestoreRevisionDialog(
    revision: DraftRevisionOut,
    onDismiss: () -> Unit,
    onConfirm: suspend () -> ApiResult<*>,
    onRestored: () -> Unit,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    var submitting by remember(revision.revisionId) { mutableStateOf(false) }
    var error by remember(revision.revisionId) { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        modifier = Modifier.testTag("restore-revision-dialog"),
        title = { Text("确认回滚修订", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "确认回滚到第 #${revision.revisionNo} 版（${revisionSourceLabel(revision.source)}）？",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.textPrimary,
                )
                Text(
                    text = "回滚会创建一条新的 restore 修订并替换当前文案，随后刷新详情、修订、事件与媒体预览。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                )
                if (revision.feedback.isNotBlank()) {
                    Text(
                        text = "修订说明：${revision.feedback}",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary,
                    )
                }
                val preview = revision.telegramHtml.lineSequence().take(3).joinToString("\n")
                if (preview.isNotBlank()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = palette.surfaceSoft,
                    ) {
                        Text(
                            text = preview,
                            modifier = Modifier.padding(10.dp),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = palette.textPrimary,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                error?.takeIf { it.isNotBlank() }?.let { message ->
                    Text(
                        text = message,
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
                        val result = onConfirm()
                        if (result is ApiResult.Success<*>) {
                            submitting = false
                            onRestored()
                        } else {
                            submitting = false
                            error = (result as? ApiResult.Failure)?.error?.userMessage() ?: "回滚失败"
                        }
                    }
                },
                enabled = !submitting,
                modifier = Modifier.testTag("restore-revision-confirm"),
            ) {
                Text(if (submitting) "回滚中…" else "确认回滚")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !submitting,
                modifier = Modifier.testTag("restore-revision-cancel"),
            ) {
                Text("取消")
            }
        },
    )
}

@Composable
fun PreviewRebuildDialog(
    draft: ReviewDraft,
    state: DraftRevisionState,
    mediaSession: MediaSession?,
    onDismiss: () -> Unit,
    onLoadItems: suspend () -> ApiResult<*>,
    onTogglePin: (String) -> Unit,
    onToggleExclude: (String) -> Unit,
    onMaxTilesChange: (Int) -> Unit,
    onWithAnimatedChange: (Boolean) -> Unit,
    onSubmit: suspend () -> ApiResult<*>,
    onSubmitted: () -> Unit,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    var submitting by remember(draft.key) { mutableStateOf(false) }
    var submitError by remember(draft.key) { mutableStateOf<String?>(null) }
    var loadError by remember(draft.key) { mutableStateOf<String?>(null) }
    var maxTilesText by remember(draft.key) { mutableStateOf(state.previewSelection.maxTiles.toString()) }
    val busy = submitting || state.actionBusy != null
    val selection = state.previewSelection

    LaunchedEffect(draft.key) {
        val result = onLoadItems()
        if (result is ApiResult.Failure) {
            loadError = result.error.userMessage()
        }
    }

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        modifier = Modifier.testTag("preview-rebuild-dialog"),
        title = {
            Text(
                text = "重建预览与置顶/排除",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "预览选图（仅影响预览网格，不修改贴纸包内容）",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.textPrimary,
                    modifier = Modifier.testTag("preview-selection-title"),
                )
                Text(
                    text = "包内选图：贴纸包中的真实贴纸保持不变；此处置顶或排除只决定重建预览时选用哪些贴纸。置顶与排除互斥，置顶最多 $MAX_PINNED_PREVIEW_STICKERS 张。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                    modifier = Modifier.testTag("preview-selection-scope"),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = maxTilesText,
                        onValueChange = { value ->
                            val digits = value.filter { it.isDigit() }.take(2)
                            maxTilesText = digits
                            digits.toIntOrNull()?.let(onMaxTilesChange)
                        },
                        modifier = Modifier.weight(1f).testTag("preview-max-tiles"),
                        label = { Text("预览格数 1..20") },
                        singleLine = true,
                        enabled = !submitting,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "动态",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textSecondary,
                        )
                        Switch(
                            checked = selection.withAnimated,
                            onCheckedChange = onWithAnimatedChange,
                            enabled = !submitting,
                            modifier = Modifier.testTag("preview-with-animated"),
                        )
                    }
                }
                Text(
                    text = "已置顶 ${selection.pinned.size} / $MAX_PINNED_PREVIEW_STICKERS · 已排除 ${selection.excluded.size}",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.textSecondary,
                )
                SoftDivider()
                when {
                    state.previewItemsLoading -> Text(
                        text = "正在加载真实贴纸…",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.textMuted,
                    )
                    state.previewItems.isEmpty() -> Text(
                        text = (loadError ?: state.previewItemsError).orEmpty().ifBlank { "暂无可选贴纸" },
                        style = MaterialTheme.typography.labelMedium,
                        color = if (loadError != null || state.previewItemsError != null) {
                            palette.dangerContent
                        } else {
                            palette.textMuted
                        },
                    )
                    else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        state.previewItemsError?.takeIf { it.isNotBlank() }?.let { message ->
                            Text(
                                text = message,
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.warningContent,
                            )
                        }
                        state.previewItems.forEach { choice ->
                            val pinned = choice.itemKey in selection.pinned
                            val excluded = choice.itemKey in selection.excluded
                            val canPin = pinned || selection.pinned.size < MAX_PINNED_PREVIEW_STICKERS
                            PreviewStickerRow(
                                choice = choice,
                                pinned = pinned,
                                excluded = excluded,
                                canPin = canPin,
                                enabled = !submitting,
                                mediaSession = mediaSession,
                                onPin = { onTogglePin(choice.itemKey) },
                                onExclude = { onToggleExclude(choice.itemKey) },
                            )
                        }
                    }
                }
                state.rebuildJob?.let { job ->
                    Text(
                        text = "当前重建任务 ${job.jobId} · ${jobStatusLabel(job.status)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary,
                    )
                }
                (submitError ?: state.error)?.takeIf { it.isNotBlank() }?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.dangerContent,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    submitError = null
                    submitting = true
                    scope.launch {
                        val result = onSubmit()
                        if (result is ApiResult.Success<*>) {
                            submitting = false
                            onSubmitted()
                        } else {
                            submitting = false
                            submitError = (result as? ApiResult.Failure)?.error?.userMessage() ?: "提交失败"
                        }
                    }
                },
                enabled = !busy && !state.previewItemsLoading,
                modifier = Modifier.testTag("preview-rebuild-submit"),
            ) {
                Text(if (submitting) "提交中…" else "提交重建（202）")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !submitting,
                modifier = Modifier.testTag("preview-rebuild-cancel"),
            ) {
                Text("取消")
            }
        },
    )
}

@Composable
private fun PreviewStickerRow(
    choice: PreviewStickerChoice,
    pinned: Boolean,
    excluded: Boolean,
    canPin: Boolean,
    enabled: Boolean,
    mediaSession: MediaSession?,
    onPin: () -> Unit,
    onExclude: () -> Unit,
) {
    val palette = studioPalette()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(palette.previewCell),
        ) {
            val thumbnailUrl = choice.thumbnailUrl ?: choice.mediaUrl
            if (mediaSession != null && thumbnailUrl != null) {
                RemoteMediaImage(
                    session = mediaSession,
                    rawUrl = thumbnailUrl,
                    modifier = Modifier.fillMaxSize(),
                    contentDescription = "贴纸 ${choice.itemKey}",
                    showErrorText = false,
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = choice.itemKey,
                style = MaterialTheme.typography.labelMedium,
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (choice.label.isNotBlank() && choice.label != choice.itemKey) {
                Text(
                    text = choice.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        SelectionChip(
            label = "置顶",
            active = pinned,
            enabled = enabled && canPin,
            modifier = Modifier.testTag("preview-pin-${choice.itemKey}"),
            activeFill = palette.editFill,
            activeContent = palette.editContent,
            onClick = onPin,
        )
        SelectionChip(
            label = "排除",
            active = excluded,
            enabled = enabled,
            modifier = Modifier.testTag("preview-exclude-${choice.itemKey}"),
            activeFill = palette.returnFill,
            activeContent = palette.returnContent,
            onClick = onExclude,
        )
    }
}

@Composable
private fun SelectionChip(
    label: String,
    active: Boolean,
    enabled: Boolean,
    activeFill: Color,
    activeContent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Text(
        text = label,
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(
                when {
                    !enabled -> palette.surfaceSoft.copy(alpha = 0.5f)
                    active -> activeFill
                    else -> palette.surfaceSoft
                },
            )
            .clickable(enabled = enabled, role = Role.Checkbox, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 6.dp),
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
        color = when {
            !enabled -> palette.textMuted.copy(alpha = 0.6f)
            active -> activeContent
            else -> palette.textSecondary
        },
        maxLines = 1,
    )
}

private fun revisionSourceLabel(source: String): String = when (source) {
    "manual_edit" -> "手工编辑"
    "ai_revision" -> "AI 修订"
    "restore" -> "回滚"
    else -> source.ifBlank { "未知来源" }
}

private fun reviewEventLabel(eventType: String): String = when (eventType) {
    "submitted" -> "提交审核"
    "rejected" -> "退回"
    "copy_edited" -> "保存文案"
    "copy_ai_revised" -> "AI 文案修订"
    "revision_restored" -> "回滚修订"
    "preview_rebuilt" -> "重建预览"
    "approved_published" -> "确认发布"
    "publish_failed" -> "发布失败"
    "stale_marked" -> "标记过期"
    "dry_run_checked" -> "发布预检"
    else -> eventType.ifBlank { "事件" }
}
