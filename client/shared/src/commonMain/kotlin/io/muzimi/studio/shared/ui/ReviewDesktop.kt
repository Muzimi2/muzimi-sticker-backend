package io.muzimi.studio.shared.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.review.DraftFilter
import io.muzimi.studio.shared.review.ReviewDraft
import io.muzimi.studio.shared.review.ReviewFilter
import io.muzimi.studio.shared.review.key
import io.muzimi.studio.shared.review.positionLabel
import io.muzimi.studio.shared.review.status

@Composable
fun DesktopReviewLayout(
    allDrafts: List<ReviewDraft>,
    filtered: List<ReviewDraft>,
    activeFilter: ReviewFilter,
    selectedDraft: ReviewDraft?,
    reduceMotion: Boolean,
    queueWidth: Dp,
    detailWidth: Dp,
    onFilterSelected: (ReviewFilter) -> Unit,
    onSelect: (ReviewDraft) -> Unit,
    onEdit: (ReviewDraft) -> Unit,
    onReject: (ReviewDraft) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    isServer: Boolean = false,
    mediaSession: MediaSession? = null,
    detailLoading: Boolean = false,
    detailError: String? = null,
    onSubmit: (ReviewDraft) -> Unit = {},
    onPublish: (ReviewDraft) -> Unit = {},
    serverFilter: DraftFilter = DraftFilter(),
    onServerFilterChange: (DraftFilter) -> Unit = {},
    canPrevPage: Boolean = false,
    canNextPage: Boolean = false,
    pageLabel: String = "",
    onPrevPage: () -> Unit = {},
    onNextPage: () -> Unit = {},
    serverLoading: Boolean = false,
    actionBusy: String? = null,
    mediaRefreshKey: Any? = null,
    revisionPanel: @Composable (ReviewDraft) -> Unit = {},
    preferStatic: Boolean = false,
) {
    Row(
        modifier = modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        QueuePanel(
            allDrafts = allDrafts,
            filtered = filtered,
            activeFilter = activeFilter,
            selectedKey = selectedDraft?.key,
            reduceMotion = reduceMotion,
            onFilterSelected = onFilterSelected,
            onSelect = onSelect,
            isServer = isServer,
            mediaSession = mediaSession,
            serverFilter = serverFilter,
            onServerFilterChange = onServerFilterChange,
            canPrevPage = canPrevPage,
            canNextPage = canNextPage,
            pageLabel = pageLabel,
            onPrevPage = onPrevPage,
            onNextPage = onNextPage,
            serverLoading = serverLoading,
            lowBandwidth = preferStatic,
            modifier = Modifier
                .width(queueWidth)
                .fillMaxHeight(),
        )
        PreviewCopyPanel(
            draft = selectedDraft,
            isServer = isServer,
            mediaSession = mediaSession,
            detailLoading = detailLoading,
            detailError = detailError,
            mediaRefreshKey = mediaRefreshKey,
            preferStatic = preferStatic,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        )
        DesktopDetailPanel(
            draft = selectedDraft,
            queue = filtered,
            onEdit = onEdit,
            onReject = onReject,
            onSubmit = onSubmit,
            onPublish = onPublish,
            actionBusy = actionBusy,
            onPrev = onPrev,
            onNext = onNext,
            isServer = isServer,
            revisionPanel = revisionPanel,
            modifier = Modifier
                .width(detailWidth)
                .fillMaxHeight(),
        )
    }
}

@Composable
private fun QueuePanel(
    allDrafts: List<ReviewDraft>,
    filtered: List<ReviewDraft>,
    activeFilter: ReviewFilter,
    selectedKey: String?,
    reduceMotion: Boolean,
    onFilterSelected: (ReviewFilter) -> Unit,
    onSelect: (ReviewDraft) -> Unit,
    modifier: Modifier = Modifier,
    isServer: Boolean = false,
    mediaSession: MediaSession? = null,
    serverFilter: DraftFilter = DraftFilter(),
    onServerFilterChange: (DraftFilter) -> Unit = {},
    canPrevPage: Boolean = false,
    canNextPage: Boolean = false,
    pageLabel: String = "",
    onPrevPage: () -> Unit = {},
    onNextPage: () -> Unit = {},
    serverLoading: Boolean = false,
    lowBandwidth: Boolean = false,
) {
    val palette = studioPalette()
    val queueState = rememberLazyListState()
    val selectedIndex = filtered.indexOfFirst { it.key == selectedKey }

    LaunchedEffect(selectedIndex, filtered.size, selectedKey) {
        if (selectedIndex >= 0) {
            if (reduceMotion) {
                queueState.scrollToItem(selectedIndex)
            } else {
                queueState.animateScrollToItem(selectedIndex)
            }
        }
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(28.dp),
        color = palette.surface,
        border = BorderStroke(1.dp, palette.outline),
        shadowElevation = 5.dp,
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "审核队列",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = palette.textPrimary,
                    )
                    Text(
                        text = if (isServer) "${filtered.size} 份 · 服务器" else "${filtered.size} 份 · 本地示例",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textMuted,
                    )
                }
                val selectedDraft = filtered.firstOrNull { it.key == selectedKey }
                if (selectedDraft != null) {
                    StatusPill(status = selectedDraft.status)
                }
            }
            Spacer(Modifier.height(10.dp))
            if (isServer) {
                ServerFilterBar(
                    filter = serverFilter,
                    onChange = onServerFilterChange,
                    loading = serverLoading,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                FilterPills(
                    drafts = allDrafts,
                    selected = activeFilter,
                    onSelected = onFilterSelected,
                    modifier = Modifier.fillMaxWidth(),
                    wrapped = true,
                )
            }
            Spacer(Modifier.height(10.dp))
            if (filtered.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = if (isServer) "暂无服务器草稿" else "暂无示例草稿",
                        style = MaterialTheme.typography.titleSmall,
                        color = palette.textSecondary,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f).testTag("desktop-queue"),
                    state = queueState,
                    contentPadding = PaddingValues(bottom = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    items(filtered, key = { it.key }) { draft ->
                        CompactQueueRow(
                            draft = draft,
                            selected = draft.key == selectedKey,
                            onClick = { onSelect(draft) },
                            isServer = isServer,
                            mediaSession = mediaSession,
                            lowBandwidth = lowBandwidth,
                        )
                    }
                }
            }
            if (isServer) {
                Spacer(Modifier.height(6.dp))
                ServerPaginationBar(
                    pageLabel = pageLabel,
                    canPrev = canPrevPage,
                    canNext = canNextPage,
                    onPrev = onPrevPage,
                    onNext = onNextPage,
                    loading = serverLoading,
                    modifier = Modifier.testTag("desktop-pagination"),
                )
            }
        }
    }
}

@Composable
private fun CompactQueueRow(
    draft: ReviewDraft,
    selected: Boolean,
    onClick: () -> Unit,
    isServer: Boolean = false,
    mediaSession: MediaSession? = null,
    lowBandwidth: Boolean = false,
) {
    val palette = studioPalette()
    val tone = statusTone(draft.status, palette)
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) palette.surfaceSoft else Color.Transparent)
            .border(
                1.dp,
                if (selected) palette.primary.copy(alpha = 0.35f) else Color.Transparent,
                shape,
            )
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("queue-item-${draft.key}")
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isServer) {
            DraftThumbnail(
                draft = draft,
                palette = palette,
                modifier = Modifier.size(40.dp),
                gap = 2.dp,
                corner = 10.dp,
                isServer = true,
                session = mediaSession,
                lowBandwidth = lowBandwidth,
            )
            Spacer(Modifier.width(8.dp))
        } else {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(tone.content),
            )
            Spacer(Modifier.width(9.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = draft.summary.title,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = "${draft.summary.characterName} · ${draft.summary.artistName} · ${draft.summary.stickerCount} 张",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = "${draft.status.label} · ${draft.updatedLabel}" +
                    if (draft.hasExpiryWarning) " · ${draft.expiryLabel}" else "",
                style = MaterialTheme.typography.labelSmall,
                color = if (draft.hasExpiryWarning) palette.warningContent else palette.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PreviewCopyPanel(
    draft: ReviewDraft?,
    isServer: Boolean = false,
    mediaSession: MediaSession? = null,
    detailLoading: Boolean = false,
    detailError: String? = null,
    mediaRefreshKey: Any? = null,
    preferStatic: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    val scrollState = rememberScrollState()
    LaunchedEffect(draft?.key) { scrollState.scrollTo(0) }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(28.dp),
        color = palette.surface,
        border = BorderStroke(1.dp, palette.outline),
        shadowElevation = 5.dp,
    ) {
        if (draft == null) {
            DesktopEmptyState(
                title = "选择一份草稿",
                hint = "点击左侧队列，或按 J / K 浏览草稿。",
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(16.dp)
                    .testTag("desktop-preview"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "大预览与文案",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = palette.textPrimary,
                    )
                    Text(
                        text = if (isServer) "真实媒体 · 静音循环" else "仅展示 · 不播放媒体",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textMuted,
                    )
                }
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
                LocalOnlyNote(isServer = isServer)
            }
        }
    }
}

@Composable
private fun DesktopDetailPanel(
    draft: ReviewDraft?,
    queue: List<ReviewDraft>,
    onEdit: (ReviewDraft) -> Unit,
    onReject: (ReviewDraft) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    isServer: Boolean = false,
    modifier: Modifier = Modifier,
    onSubmit: (ReviewDraft) -> Unit = {},
    onPublish: (ReviewDraft) -> Unit = {},
    actionBusy: String? = null,
    revisionPanel: @Composable (ReviewDraft) -> Unit = {},
) {
    val palette = studioPalette()
    val scrollState = rememberScrollState()
    LaunchedEffect(draft?.key) { scrollState.scrollTo(0) }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(28.dp),
        color = palette.surface,
        border = BorderStroke(1.dp, palette.outline),
        shadowElevation = 5.dp,
    ) {
        if (draft == null) {
            DesktopEmptyState(
                title = "已回到队列",
                hint = "按 J / K 重新选择草稿，或点击左侧队列。",
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            val index = queue.indexOfFirst { it.key == draft.key }
            val canPrev = index > 0
            val canNext = index in 0 until queue.lastIndex
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(16.dp)
                    .testTag("desktop-detail"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "审核详情",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = palette.textPrimary,
                        )
                        Text(
                            text = queue.positionLabel(draft.key).let {
                                when {
                                    it.isNotEmpty() -> "队列位置 $it"
                                    isServer -> "服务器草稿"
                                    else -> "示例草稿"
                                }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textMuted,
                        )
                    }
                    if (isServer) ServerBadge() else SampleBadge()
                }
                DetailHeadline(draft)
                DetailMetaCard(draft)
                ReviewFeedbackCard(draft, isServer = isServer)
                if (isServer) revisionPanel(draft)
                ReviewActions(
                    draft = draft,
                    onEdit = { onEdit(draft) },
                    onReject = { onReject(draft) },
                    isServer = isServer,
                    onSubmit = { onSubmit(draft) },
                    onPublish = { onPublish(draft) },
                    actionBusy = actionBusy,
                    modifier = Modifier.fillMaxWidth(),
                )
                PrevNextRow(
                    canPrev = canPrev,
                    canNext = canNext,
                    onPrev = onPrev,
                    onNext = onNext,
                )
                LocalOnlyNote(isServer = isServer)
                Spacer(Modifier.height(4.dp))
                ShortcutHint()
            }
        }
    }
}

@Composable
private fun ShortcutHint() {
    val palette = studioPalette()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf("J 下一份", "K 上一份", "ESC 返回队列").forEach { label ->
            Text(
                text = label,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.surfaceSoft)
                    .padding(horizontal = 7.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
            )
        }
    }
}

@Composable
private fun DesktopEmptyState(
    title: String,
    hint: String,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Column(
        modifier = modifier.padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(palette.surfaceSoft),
            contentAlignment = Alignment.Center,
        ) {
            SparkleIcon(palette.primary, Modifier.size(26.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = palette.textPrimary,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = hint,
            style = MaterialTheme.typography.bodyMedium,
            color = palette.textSecondary,
        )
    }
}
