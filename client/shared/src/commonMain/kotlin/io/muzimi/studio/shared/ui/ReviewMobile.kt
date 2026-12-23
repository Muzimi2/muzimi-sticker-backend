package io.muzimi.studio.shared.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.gesture.GestureAxis
import io.muzimi.studio.shared.gesture.QuickAction
import io.muzimi.studio.shared.gesture.ReviewGestureController
import io.muzimi.studio.shared.gesture.ReviewRelease
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.review.DraftFilter
import io.muzimi.studio.shared.review.ReviewDraft
import io.muzimi.studio.shared.review.ReviewFilter
import io.muzimi.studio.shared.review.key
import io.muzimi.studio.shared.review.positionLabel
import io.muzimi.studio.shared.review.status
import kotlin.time.TimeSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

private data class ActiveCardDrag(val index: Int, val offsetFraction: Float)

@Composable
fun MobileReviewList(
    allDrafts: List<ReviewDraft>,
    filtered: List<ReviewDraft>,
    activeFilter: ReviewFilter,
    listState: LazyListState,
    reduceMotion: Boolean,
    onFilterSelected: (ReviewFilter) -> Unit,
    onOpenDetail: (ReviewDraft) -> Unit,
    onEdit: (ReviewDraft) -> Unit,
    onReject: (ReviewDraft) -> Unit,
    modifier: Modifier = Modifier,
    isServer: Boolean = false,
    mediaSession: MediaSession? = null,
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
    hapticsEnabled: Boolean = true,
    lowBandwidth: Boolean = false,
) {
    val palette = studioPalette()
    var activeDrag by remember { mutableStateOf<ActiveCardDrag?>(null) }

    LaunchedEffect(activeFilter) { activeDrag = null }

    Column(modifier = modifier.fillMaxSize()) {
        if (isServer) {
            ServerFilterBar(
                filter = serverFilter,
                onChange = onServerFilterChange,
                loading = serverLoading,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                ) {
                    FilterPills(
                        drafts = allDrafts,
                        selected = activeFilter,
                        onSelected = { filter ->
                            activeDrag = null
                            onFilterSelected(filter)
                        },
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))

        if (filtered.isEmpty()) {
            EmptyQueuePlaceholder(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(24.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .testTag("review-list"),
                state = listState,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                itemsIndexed(
                    items = filtered,
                    key = { _, draft -> draft.key },
                ) { index, draft ->
                    val neighbour = activeDrag?.takeIf { abs(it.index - index) == 1 }
                    val follow = if (!reduceMotion && neighbour != null) neighbour.offsetFraction else 0f
                    val progress = if (!reduceMotion && neighbour != null) {
                        (abs(neighbour.offsetFraction) / 0.34f).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    val followPx = with(androidx.compose.ui.platform.LocalDensity.current) { 36.dp.toPx() }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillParentMaxHeight(0.46f)
                            .graphicsLayer {
                                translationX = follow * followPx
                                val scale = 1f - 0.018f * progress
                                scaleX = scale
                                scaleY = scale
                                alpha = 1f - 0.06f * progress
                            },
                    ) {
                        ReviewSwipeCard(
                            draft = draft,
                            index = index,
                            position = filtered.positionLabel(draft.key),
                            reduceMotion = reduceMotion,
                            onGestureChanged = { changedIndex, offset ->
                                activeDrag = if (abs(offset) > 0.001f) {
                                    ActiveCardDrag(changedIndex, offset)
                                } else if (activeDrag?.index == changedIndex) {
                                    null
                                } else {
                                    activeDrag
                                }
                            },
                            onOpenDetail = { onOpenDetail(draft) },
                            onEdit = { onEdit(draft) },
                            onReject = { onReject(draft) },
                            isServer = isServer,
                            mediaSession = mediaSession,
                            hapticsEnabled = hapticsEnabled,
                            lowBandwidth = lowBandwidth,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
        if (isServer) {
            ServerPaginationBar(
                pageLabel = pageLabel,
                canPrev = canPrevPage,
                canNext = canNextPage,
                onPrev = onPrevPage,
                onNext = onNextPage,
                loading = serverLoading,
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .testTag("mobile-pagination"),
            )
        }
    }
}

@Composable
private fun EmptyQueuePlaceholder(modifier: Modifier = Modifier) {
    val palette = studioPalette()
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(palette.surface),
            contentAlignment = Alignment.Center,
        ) {
            SparkleIcon(palette.primary, Modifier.size(28.dp))
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = "这个筛选下暂无示例草稿",
            style = MaterialTheme.typography.titleMedium,
            color = palette.textPrimary,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "切换上方胶囊筛选，或查看全部示例。",
            style = MaterialTheme.typography.bodyMedium,
            color = palette.textSecondary,
        )
    }
}

@Composable
private fun ReviewSwipeCard(
    draft: ReviewDraft,
    index: Int,
    position: String,
    reduceMotion: Boolean,
    onGestureChanged: (Int, Float) -> Unit,
    onOpenDetail: () -> Unit,
    onEdit: () -> Unit,
    onReject: () -> Unit,
    modifier: Modifier = Modifier,
    isServer: Boolean = false,
    mediaSession: MediaSession? = null,
    hapticsEnabled: Boolean = true,
    lowBandwidth: Boolean = false,
) {
    val palette = studioPalette()
    val controller = remember(draft.key) { ReviewGestureController(reduceMotion = reduceMotion) }
    var visual by remember(draft.key) { mutableStateOf(controller.state) }
    var cardWidthPx by remember(draft.key) { mutableStateOf(0f) }
    var showQuickActions by remember(draft.key) { mutableStateOf(false) }
    var settleJob by remember(draft.key) { mutableStateOf<Job?>(null) }
    var hapticPulsesSeen by remember(draft.key) { mutableStateOf(0) }
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val latestOnGestureChanged by rememberUpdatedState(onGestureChanged)

    fun publish() {
        visual = controller.state
        latestOnGestureChanged(index, controller.state.offsetFraction)
    }

    /** Single detent pulse per hysteresis crossing; never fires repeatedly while held. */
    fun consumeHaptics() {
        val pulses = controller.state.hapticPulses
        if (pulses > hapticPulsesSeen) {
            if (hapticsEnabled) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            hapticPulsesSeen = pulses
        }
    }

    fun settleImmediately(action: QuickAction?) {
        settleJob?.cancel()
        controller.settle(action)
        publish()
    }

    fun animateToOutcome(outcome: ReviewRelease) {
        val action = (outcome as? ReviewRelease.Reveal)?.action
        settleJob?.cancel()
        if (reduceMotion) {
            settleImmediately(action)
            return
        }
        val target = action?.let(controller::settledOffset) ?: 0f
        val start = controller.state.offsetFraction
        val initialVelocity = when (outcome) {
            is ReviewRelease.Rebound -> outcome.velocity
            is ReviewRelease.Reveal -> outcome.velocity
            ReviewRelease.Ignored -> 0f
        }
        if (abs(start - target) < 0.0005f) {
            controller.settle(action)
            publish()
            return
        }
        settleJob = scope.launch {
            val mark = TimeSource.Monotonic.markNow()
            animate(
                initialValue = start,
                targetValue = target,
                initialVelocity = initialVelocity,
                animationSpec = spring(
                    dampingRatio = 0.72f,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ) { value, _ ->
                controller.animateOffset(value, mark.elapsedNow().inWholeMilliseconds)
                publish()
            }
            controller.settle(action)
            publish()
        }
    }

    LaunchedEffect(reduceMotion) {
        controller.reduceMotion = reduceMotion
        if (reduceMotion) {
            settleJob?.cancel()
            controller.settle(controller.state.revealedAction)
            publish()
        }
    }

    DisposableEffect(draft.key) {
        onDispose {
            settleJob?.cancel()
            latestOnGestureChanged(index, 0f)
        }
    }

    val trayFill = when {
        visual.offsetFraction > 0.02f -> palette.editFill
        visual.offsetFraction < -0.02f -> palette.returnFill
        else -> palette.surfaceSoft
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(30.dp))
            .background(trayFill),
    ) {
        if (visual.offsetFraction > 0.04f) {
            SwipeTrayAction(
                label = "编辑",
                description = if (isServer) "编辑文案" else "编辑（本地示例）",
                content = palette.editContent,
                enabled = visual.offsetFraction > 0.14f,
                onClick = {
                    showQuickActions = false
                    settleImmediately(null)
                    onEdit()
                },
                modifier = Modifier.align(Alignment.CenterStart),
            ) { PencilIcon(palette.editContent, Modifier.size(20.dp)) }
        }
        if (visual.offsetFraction < -0.04f) {
            SwipeTrayAction(
                label = "退回",
                description = if (isServer) "退回草稿" else "退回（本地示例）",
                content = palette.returnContent,
                enabled = visual.offsetFraction < -0.14f,
                onClick = {
                    showQuickActions = false
                    settleImmediately(null)
                    onReject()
                },
                modifier = Modifier.align(Alignment.CenterEnd),
            ) { ReturnIcon(palette.returnContent, Modifier.size(20.dp)) }
        }

        Surface(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { cardWidthPx = it.width.toFloat() }
                .graphicsLayer {
                    translationX = visual.offsetFraction * cardWidthPx
                    rotationZ = visual.tiltDegrees
                }
                .testTag("review-card-${draft.key}")
                .semantics {
                    contentDescription = "草稿 ${draft.summary.title}，${draft.status.label}${if (draft.hasExpiryWarning) "，${draft.expiryLabel}" else ""}"
                    customActions = listOf(
                        CustomAccessibilityAction("打开详情") {
                            onOpenDetail()
                            true
                        },
                        CustomAccessibilityAction(if (isServer) "编辑文案" else "编辑（本地示例）") {
                            onEdit()
                            true
                        },
                        CustomAccessibilityAction(if (isServer) "退回草稿" else "退回（本地示例）") {
                            onReject()
                            true
                        },
                    )
                }
                .pointerInput(draft.key, reduceMotion, hapticsEnabled) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        settleJob?.cancel()
                        showQuickActions = false
                        controller.reduceMotion = reduceMotion
                        // Interrupting a settling card continues from its exact frame and velocity.
                        controller.beginTouch(
                            widthPx = size.width.toFloat(),
                            startOffsetFraction = controller.state.offsetFraction,
                            timestampMillis = down.uptimeMillis,
                            startVelocityFractionPerSecond = controller.state.velocityFractionPerSecond,
                        )
                        publish()
                        var completed = false
                        while (!completed) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null) {
                                controller.settle(null)
                                publish()
                                completed = true
                            } else if (!change.pressed) {
                                val outcome = controller.release(change.uptimeMillis)
                                consumeHaptics()
                                publish()
                                animateToOutcome(outcome)
                                completed = true
                            } else {
                                val delta = change.positionChange()
                                val state = controller.dragBy(delta.x, delta.y, change.uptimeMillis)
                                consumeHaptics()
                                if (state.axis == GestureAxis.Horizontal) {
                                    change.consume()
                                }
                                if (state != visual) publish()
                            }
                        }
                    }
                }
                .clickable(role = Role.Button) {
                    // 实时读取控制器状态：点击时 dragging 仍为 true，仅在未锁定方向时视为点击。
                    if (controller.state.axis == null) onOpenDetail()
                },
            shape = RoundedCornerShape(30.dp),
            color = palette.surface,
            border = BorderStroke(1.dp, palette.outline),
            shadowElevation = 9.dp,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = draft.summary.title,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = palette.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "${draft.summary.characterName} · 画师 ${draft.summary.artistName}",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Column(
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            StatusPill(draft.status)
                            ExpiryPill(draft)
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    DraftThumbnail(
                        draft = draft,
                        palette = palette,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        isServer = isServer,
                        session = mediaSession,
                        lowBandwidth = lowBandwidth,
                    )

                    if (showQuickActions) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ReviewButton(
                                text = "编辑示例",
                                onClick = {
                                    showQuickActions = false
                                    onEdit()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("card-edit-${draft.key}"),
                                fill = palette.editFill,
                                content = palette.editContent,
                            ) {
                                PencilIcon(palette.editContent, Modifier.size(14.dp))
                            }
                            ReviewButton(
                                text = "退回示例",
                                onClick = {
                                    showQuickActions = false
                                    onReject()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("card-reject-${draft.key}"),
                                fill = palette.returnFill,
                                content = palette.returnContent,
                            ) {
                                ReturnIcon(palette.returnContent, Modifier.size(14.dp))
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${draft.summary.stickerCount} 张 · ${draft.updatedLabel}" +
                                    if (position.isNotEmpty()) " · $position" else "",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val expiryHint = when {
                                draft.isExpired -> "已过期 · 需重建预览后再审"
                                draft.summary.isStale -> draft.summary.staleReason.ifBlank { "预览待重建" }
                                else -> ""
                            }
                            if (expiryHint.isNotEmpty()) {
                                Text(
                                    text = expiryHint,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.warningContent,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        RoundIconButton(
                            description = "显示编辑与退回快捷操作",
                            onClick = { showQuickActions = !showQuickActions },
                            size = 30,
                            fill = palette.surfaceSoft,
                            content = palette.textSecondary,
                            modifier = Modifier.testTag("card-more-${draft.key}"),
                        ) {
                            MoreIcon(palette.textSecondary, Modifier.size(16.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        RoundIconButton(
                            description = "查看详情",
                            onClick = onOpenDetail,
                            size = 36,
                            fill = palette.surfaceSoft,
                            content = palette.primary,
                            modifier = Modifier.testTag("card-open-${draft.key}"),
                        ) {
                            ArrowRightIcon(palette.primary, Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SwipeTrayAction(
    label: String,
    description: String,
    content: androidx.compose.ui.graphics.Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxHeight()
            .width(86.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        icon()
        Spacer(Modifier.height(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = content,
        )
    }
}
