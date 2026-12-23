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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.muzimi.studio.shared.contract.DraftStatus
import io.muzimi.studio.shared.gesture.collapseFraction
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.review.ReviewDraft
import io.muzimi.studio.shared.review.key
import io.muzimi.studio.shared.review.positionLabel
import io.muzimi.studio.shared.review.status

@Composable
fun MobileReviewDetail(
    draft: ReviewDraft,
    queue: List<ReviewDraft>,
    reduceMotion: Boolean,
    onBack: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onEdit: () -> Unit,
    onReject: () -> Unit,
    modifier: Modifier = Modifier,
    isServer: Boolean = false,
    mediaSession: MediaSession? = null,
    detailLoading: Boolean = false,
    detailError: String? = null,
    onSubmit: (() -> Unit)? = null,
    onPublish: (() -> Unit)? = null,
    actionBusy: String? = null,
    mediaRefreshKey: Any? = null,
    revisionPanel: @Composable (ReviewDraft) -> Unit = {},
    preferStatic: Boolean = false,
) {
    val palette = studioPalette()
    val scrollState = rememberScrollState()
    val collapseRangePx = with(LocalDensity.current) { 72.dp.toPx() }
    val collapsed by remember(draft.key, scrollState, collapseRangePx) {
        derivedStateOf { collapseFraction(scrollState.value.toFloat(), collapseRangePx) }
    }
    val position = queue.positionLabel(draft.key)
    val canPrev = queue.indexOfFirst { it.key == draft.key } > 0
    val canNext = queue.indexOfFirst { it.key == draft.key }.let { it in 0 until queue.lastIndex }

    LaunchedEffect(draft.key) { scrollState.scrollTo(0) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("review-detail"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(scrollState)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            DetailHeadline(
                draft = draft,
                modifier = Modifier.graphicsLayer {
                    // Follows the scroll offset directly; no fixed-duration collapse curve.
                    val progress = collapsed
                    alpha = 1f - progress * 0.92f
                    scaleX = 1f - progress * 0.06f
                    scaleY = 1f - progress * 0.16f
                    translationY = -progress * 10.dp.toPx()
                    transformOrigin = TransformOrigin(0f, 0f)
                },
            )
            PreviewPanel(
                draft = draft,
                isServer = isServer,
                session = mediaSession,
                detailLoading = detailLoading,
                detailError = detailError,
                mediaRefreshKey = mediaRefreshKey,
                preferStatic = preferStatic,
            )
            CopyTemplateCard(
                draft = draft,
                isServer = isServer,
                detailLoading = detailLoading,
                detailError = detailError,
            )
            ReviewFeedbackCard(draft, isServer = isServer)
            if (isServer) revisionPanel(draft)
            PrevNextRow(
                canPrev = canPrev,
                canNext = canNext,
                onPrev = onPrev,
                onNext = onNext,
            )
            LocalOnlyNote(isServer = isServer)
            Spacer(Modifier.height(16.dp))
        }
        // Pinned review action bar: publish/submit require an explicit tap here, never a gesture.
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = palette.surface,
            shadowElevation = 10.dp,
        ) {
            ReviewActions(
                draft = draft,
                onEdit = onEdit,
                onReject = onReject,
                isServer = isServer,
                onSubmit = onSubmit,
                onPublish = onPublish,
                actionBusy = actionBusy,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
fun DetailHeadline(draft: ReviewDraft, modifier: Modifier = Modifier) {
    val palette = studioPalette()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("detail-headline"),
    ) {
        Text(
            text = draft.summary.title,
            style = MaterialTheme.typography.headlineSmall,
            color = palette.textPrimary,
        )
        Spacer(Modifier.height(6.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatusPill(draft.status)
            ExpiryPill(draft)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = "${draft.summary.characterName} · 画师 ${draft.summary.artistName} · ${draft.summary.stickerCount} 张 · ${draft.updatedLabel}",
            style = MaterialTheme.typography.bodyMedium,
            color = palette.textSecondary,
        )
    }
}

@Composable
fun PreviewPanel(
    draft: ReviewDraft,
    modifier: Modifier = Modifier,
    isServer: Boolean = false,
    session: MediaSession? = null,
    detailLoading: Boolean = false,
    detailError: String? = null,
    mediaRefreshKey: Any? = null,
    preferStatic: Boolean = false,
) {
    val palette = studioPalette()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = palette.surface,
        border = BorderStroke(1.dp, palette.outline),
        shadowElevation = 5.dp,
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isServer) "媒体预览" else "静态预览",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.textPrimary,
                )
                Text(
                    text = if (isServer) "真实服务器媒体" else "4 × 2 · 不外发",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                )
            }
            Spacer(Modifier.height(10.dp))
            if (!isServer) {
                StickerGrid(
                    draft = draft,
                    palette = palette,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(244.dp),
                    gap = 7.dp,
                    corner = 16.dp,
                )
            } else {
                when {
                    detailLoading -> ServerMediaStatus("正在加载草稿详情…")
                    detailError != null -> ServerMediaStatus(detailError.orEmpty(), isError = true)
                    session == null -> ServerMediaStatus("媒体会话不可用", isError = true)
                    else -> RemoteDraftMediaContent(
                        draft = draft,
                        session = session,
                        modifier = Modifier.fillMaxWidth(),
                        refreshKey = mediaRefreshKey,
                        preferStatic = preferStatic,
                        lowBandwidth = preferStatic,
                    )
                }
            }
            if (draft.hasExpiryWarning) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(palette.warningFill)
                        .padding(horizontal = 11.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ClockIcon(palette.warningContent, Modifier.size(14.dp))
                    Spacer(Modifier.width(7.dp))
                    val detail = when {
                        draft.isExpired && draft.summary.isStale ->
                            "预览已过期，且${draft.summary.staleReason.ifBlank { "贴纸内容已变更" }}"
                        draft.isExpired -> "预览已过期，请重建预览后重新审核"
                        else -> draft.summary.staleReason.ifBlank { "预览待重建" }
                    }
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.warningContent,
                    )
                }
            }
        }
    }
}

@Composable
private fun ServerMediaStatus(
    message: String,
    isError: Boolean = false,
) {
    val palette = studioPalette()
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(160.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(palette.surfaceSoft),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.labelMedium,
            color = if (isError) palette.dangerContent else palette.textMuted,
            modifier = Modifier.padding(16.dp),
        )
    }
}

@Composable
fun CopyTemplateCard(
    draft: ReviewDraft,
    modifier: Modifier = Modifier,
    isServer: Boolean = false,
    detailLoading: Boolean = false,
    detailError: String? = null,
) {
    val palette = studioPalette()
    val edited = !isServer && draft.currentCopy != draft.templateCopy
    var showSource by remember(draft.key) { mutableStateOf(false) }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = palette.surface,
        border = BorderStroke(1.dp, palette.outline),
        shadowElevation = 4.dp,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isServer) "服务器文案" else "模板文案",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.textPrimary,
                )
                if (edited) {
                    Text(
                        text = "已本地编辑",
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(palette.editFill)
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.editContent,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            when {
                isServer && detailLoading -> Text(
                    text = "正在加载真实草稿文案…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textMuted,
                )
                isServer && detailError != null -> Text(
                    text = detailError.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.dangerContent,
                )
                isServer && draft.currentCopy.isBlank() -> Text(
                    text = "该草稿暂无文案",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textMuted,
                )
                isServer && !showSource -> Text(
                    text = renderTelegramHtml(draft.currentCopy, palette),
                    style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 21.sp),
                    color = palette.textPrimary,
                )
                else -> Text(
                    text = draft.currentCopy,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 21.sp,
                    ),
                    color = palette.textPrimary,
                )
            }
            if (isServer && draft.currentCopy.isNotBlank() && !detailLoading) {
                TextButton(
                    onClick = { showSource = !showSource },
                    modifier = Modifier.testTag("copy-view-toggle"),
                ) {
                    Text(
                        text = if (showSource) "查看富文本效果" else "查看 HTML 源码",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.primary,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = if (isServer) {
                    "来自真实 GET draft · 编辑通过 PUT /copy 保存"
                } else {
                    "严格模板填充 · 仅本地示例，未保存到服务器"
                },
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
            )
        }
    }
}

@Composable
fun ReviewFeedbackCard(
    draft: ReviewDraft,
    modifier: Modifier = Modifier,
    isServer: Boolean = false,
) {
    val palette = studioPalette()
    val feedback = draft.summary.reviewNote.ifBlank { draft.summary.lastFeedback }
    if (feedback.isBlank()) return
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = palette.surfaceSoft,
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = when {
                    draft.status == DraftStatus.FAILED && isServer -> "最近错误"
                    draft.status == DraftStatus.FAILED -> "最近错误（示例）"
                    isServer -> "最近反馈"
                    else -> "最近反馈（示例）"
                },
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textSecondary,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = feedback,
                style = MaterialTheme.typography.bodyMedium,
                color = palette.textPrimary,
            )
        }
    }
}

@Composable
fun ReviewActions(
    draft: ReviewDraft,
    onEdit: () -> Unit,
    onReject: () -> Unit,
    modifier: Modifier = Modifier,
    isServer: Boolean = false,
    onSubmit: (() -> Unit)? = null,
    onPublish: (() -> Unit)? = null,
    actionBusy: String? = null,
) {
    val palette = studioPalette()
    val busy = actionBusy != null
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ReviewButton(
                text = if (isServer) "编辑文案" else "编辑（示例）",
                onClick = onEdit,
                enabled = !busy || !isServer,
                modifier = Modifier
                    .weight(1f)
                    .testTag("detail-edit"),
                fill = palette.editFill,
                content = palette.editContent,
            ) {
                PencilIcon(palette.editContent, Modifier.size(15.dp))
            }
            ReviewButton(
                text = if (isServer) "退回" else "退回（示例）",
                onClick = onReject,
                enabled = (!busy || !isServer) && (!isServer || draft.status != DraftStatus.PUBLISHED),
                modifier = Modifier
                    .weight(1f)
                    .testTag("detail-reject"),
                fill = palette.returnFill,
                content = palette.returnContent,
            ) {
                ReturnIcon(palette.returnContent, Modifier.size(15.dp))
            }
        }
        if (isServer && onSubmit != null && onPublish != null) {
            val canSubmit = draft.status == DraftStatus.DRAFT ||
                draft.status == DraftStatus.REJECTED ||
                draft.status == DraftStatus.FAILED
            val canPublish = draft.status == DraftStatus.DRAFT ||
                draft.status == DraftStatus.PENDING_REVIEW
            if (canSubmit || canPublish) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (canSubmit) {
                        ReviewButton(
                            text = "提交审核",
                            onClick = onSubmit,
                            enabled = !busy,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("detail-submit"),
                            fill = palette.primary,
                            content = palette.onPrimary,
                        ) {
                            ReturnIcon(palette.onPrimary, Modifier.size(15.dp))
                        }
                    }
                    if (canPublish) {
                        ReviewButton(
                            text = "发布预检",
                            onClick = onPublish,
                            enabled = !busy,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("detail-publish"),
                            fill = palette.successFill,
                            content = palette.successContent,
                        ) {
                            ClockIcon(palette.successContent, Modifier.size(15.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PrevNextRow(
    canPrev: Boolean,
    canNext: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ReviewButton(
            text = "上一份",
            onClick = onPrev,
            enabled = canPrev,
            modifier = Modifier
                .weight(1f)
                .testTag("detail-prev"),
            fill = palette.surface,
            content = palette.textPrimary,
        ) {
            ArrowLeftIcon(palette.textPrimary, Modifier.size(15.dp))
        }
        ReviewButton(
            text = "下一份",
            onClick = onNext,
            enabled = canNext,
            modifier = Modifier
                .weight(1f)
                .testTag("detail-next"),
            fill = palette.primary,
            content = palette.onPrimary,
        ) {
            ArrowRightIcon(palette.onPrimary, Modifier.size(15.dp))
        }
    }
}

@Composable
fun DetailMetaCard(
    draft: ReviewDraft,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = palette.surfaceSoft,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            MetaLine(label = "角色", value = draft.summary.characterName)
            SoftDivider()
            MetaLine(label = "画师", value = draft.summary.artistName)
            SoftDivider()
            MetaLine(label = "版本", value = draft.summary.variant.ifBlank { "v1" })
            SoftDivider()
            MetaLine(label = "贴纸数", value = "${draft.summary.stickerCount} 张")
            SoftDivider()
            MetaLine(label = "贴纸包", value = draft.summary.packNames.joinToString("、").ifBlank { "未关联" })
            SoftDivider()
            MetaLine(label = "频道", value = draft.summary.channelId)
            SoftDivider()
            MetaLine(label = "修订", value = "第 ${draft.summary.revisionCount} 版")
            if (draft.summary.publishedAt.isNotBlank()) {
                SoftDivider()
                MetaLine(label = "发布时间", value = draft.summary.publishedAt)
            }
            if (draft.summary.errorMsg.isNotBlank()) {
                SoftDivider()
                MetaLine(label = "错误", value = draft.summary.errorMsg)
            }
        }
    }
}

@Composable
fun EditSampleDialog(
    draft: ReviewDraft,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember(draft.key) { mutableStateOf(draft.currentCopy) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "编辑模板文案",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column {
                Text(
                    text = "仅修改本地示例文案，不会上传或写入后端。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 150.dp)
                        .testTag("edit-copy-field"),
                    label = { Text("模板文案") },
                    maxLines = 10,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(text) },
                enabled = text.isNotBlank(),
                modifier = Modifier.testTag("edit-copy-save"),
            ) {
                Text("保存到本地示例")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

@Composable
fun RejectSampleDialog(
    draft: ReviewDraft,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val reasons = listOf("文案需要调整", "预览需重新生成", "贴纸顺序或数量需调整", "其他")
    var selected by remember(draft.key) { mutableStateOf(reasons.first()) }
    var note by remember(draft.key) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "退回草稿",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column {
                Text(
                    text = "仅将本地示例状态改为“已退回”，不会发送到服务器或写入任何远端。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(8.dp))
                reasons.forEach { reason ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(role = Role.RadioButton) { selected = reason }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = selected == reason,
                            onClick = null,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = reason,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("reject-note-field"),
                    label = { Text("补充说明（可选）") },
                    maxLines = 3,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val feedback = if (note.isBlank()) selected else "$selected：${note.trim()}"
                    onConfirm(feedback)
                },
                modifier = Modifier.testTag("reject-confirm"),
            ) {
                Text("本地退回")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}
