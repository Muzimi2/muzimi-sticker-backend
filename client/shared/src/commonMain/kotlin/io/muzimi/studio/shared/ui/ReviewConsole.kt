package io.muzimi.studio.shared.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.StudioPlatform
import io.muzimi.studio.shared.api.generated.DraftRevisionOut
import io.muzimi.studio.shared.contract.DraftStatus
import io.muzimi.studio.shared.jobs.JobMonitor
import io.muzimi.studio.shared.jobs.isTerminalJobStatus
import io.muzimi.studio.shared.jobs.rememberJobEventIdStore
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.toReviewDraft
import io.muzimi.studio.shared.net.userMessage
import io.muzimi.studio.shared.profile.ConnectionManager
import io.muzimi.studio.shared.profile.ConnectionMode
import io.muzimi.studio.shared.profile.ConnectionState
import io.muzimi.studio.shared.review.DraftFilter
import io.muzimi.studio.shared.review.DraftReviewController
import io.muzimi.studio.shared.review.DraftRevisionController
import io.muzimi.studio.shared.review.PublishGate
import io.muzimi.studio.shared.review.PublishGateState
import io.muzimi.studio.shared.review.ReviewClient
import io.muzimi.studio.shared.review.ReviewDraft
import io.muzimi.studio.shared.review.ReviewFilter
import io.muzimi.studio.shared.review.SampleDrafts
import io.muzimi.studio.shared.review.forFilter
import io.muzimi.studio.shared.review.key
import io.muzimi.studio.shared.review.neighbourOf
import io.muzimi.studio.shared.review.positionLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.abs

private const val SESSION_ERROR = "服务器会话不可用，请重新连接。"

private data class ReviewNotice(val message: String, val error: Boolean = false)

private sealed interface ReviewDialog {
    data class Edit(val draft: ReviewDraft) : ReviewDialog
    data class Reject(val draft: ReviewDraft) : ReviewDialog
    data class Publish(val draft: ReviewDraft, val gate: PublishGate) : ReviewDialog
    data class Restore(val revision: DraftRevisionOut) : ReviewDialog
    data object Template : ReviewDialog
    data object Ai : ReviewDialog
    data object Rebuild : ReviewDialog
}

/**
 * Review queue and immersive review detail. Review routes own the whole screen: the top-level
 * navigation shell (and its home title / bottom bar) is hidden while this is visible.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun ReviewConsole(
    platform: StudioPlatform,
    darkTheme: Boolean = false,
    onThemeToggle: () -> Unit = {},
    reduceMotion: Boolean = false,
    onReduceMotionToggle: () -> Unit = {},
    manager: ConnectionManager? = null,
    onOpenSettings: () -> Unit = {},
    onExit: () -> Unit = {},
    initialDraftKey: String? = null,
    lowBandwidth: Boolean = false,
    hapticsEnabled: Boolean = true,
) {
    val connection = manager?.state?.collectAsState()?.value ?: ConnectionState()
    val server = connection.mode as? ConnectionMode.Server
    val entryServer = remember(initialDraftKey) { server }
    var samples by remember { mutableStateOf(SampleDrafts.initial()) }
    // Never carry a draft key, a pending confirmation or a late response into another profile.
    key(manager, server?.profileId, server?.baseUrl) {
        ReviewSession(
            platform = platform,
            reduceMotion = reduceMotion,
            manager = manager,
            connection = connection,
            samples = samples,
            onSamplesChanged = { samples = it },
            onOpenSettings = onOpenSettings,
            onExit = onExit,
            initialDraftKey = initialDraftKey?.takeIf { it.isNotBlank() && server == entryServer },
            lowBandwidth = lowBandwidth,
            hapticsEnabled = hapticsEnabled,
        )
    }
}

@Composable
private fun ReviewSession(
    platform: StudioPlatform,
    reduceMotion: Boolean,
    manager: ConnectionManager?,
    connection: ConnectionState,
    samples: List<ReviewDraft>,
    onSamplesChanged: (List<ReviewDraft>) -> Unit,
    onOpenSettings: () -> Unit,
    onExit: () -> Unit,
    initialDraftKey: String?,
    lowBandwidth: Boolean,
    hapticsEnabled: Boolean,
) {
    val server = connection.mode as? ConnectionMode.Server
    val isServer = server != null
    val media = if (isServer) manager?.activeMediaSession() else null
    val scope = rememberCoroutineScope()
    val review = remember { DraftReviewController().apply { switchProfile(server?.profileId) } }
    val queue by review.state.collectAsState()
    val revisions = remember { DraftRevisionController().apply { switchProfile(server?.profileId) } }
    val revision by revisions.state.collectAsState()
    val gates = remember { mutableMapOf<String, PublishGate>() }
    val listState = rememberLazyListState()
    var activeFilter by remember(initialDraftKey) {
        mutableStateOf(if (initialDraftKey == null) ReviewFilter.PENDING else ReviewFilter.ALL)
    }
    val filtered = if (isServer) queue.items else samples.forFilter(activeFilter)
    var selectedKey by remember(initialDraftKey) { mutableStateOf(initialDraftKey) }
    val currentKey = selectedKey
    var dialog by remember(initialDraftKey) { mutableStateOf<ReviewDialog?>(null) }
    var notice by remember { mutableStateOf<ReviewNotice?>(null) }
    var detailRefresh by remember { mutableStateOf(0) }
    var mediaRefresh by remember { mutableStateOf(0) }
    var detailFailure by remember(currentKey, detailRefresh) { mutableStateOf<String?>(null) }
    var detailPending by remember(currentKey, detailRefresh) { mutableStateOf(isServer && currentKey != null) }
    val selected = if (isServer) {
        revision.detail?.takeIf { it.draft.draftKey == currentKey }?.toReviewDraft()
    } else {
        samples.firstOrNull { it.key == currentKey }
    }
    val summary = selected ?: filtered.firstOrNull { it.key == currentKey }
    val detailError = when {
        currentKey == null -> null
        !isServer && selected == null -> "找不到这份示例草稿。"
        else -> detailFailure
    }
    val busy = queue.actionBusy != null || revision.actionBusy != null

    fun client(): ReviewClient? = manager?.activeReviewClient()?.takeIf { it.profileId == server?.profileId }

    fun reportError(message: String) { notice = ReviewNotice(message, error = true) }

    fun invalidateGates() {
        gates.values.forEach { it.invalidate("当前草稿或筛选已切换") }
        // An uncertain execution must remain locked, including after paging away and back.
        gates.entries.removeAll { it.value.state.value !is PublishGateState.UnknownResult }
    }

    fun select(key: String?) {
        if (selectedKey == key || dialog != null) return
        selectedKey = key
        notice = null
    }

    fun goBack() {
        if (currentKey == null || initialDraftKey != null) onExit() else select(null)
    }

    fun move(offset: Int) {
        if (currentKey != null && filtered.none { it.key == currentKey }) return
        filtered.neighbourOf(currentKey, offset)?.let { select(it.key) }
    }

    fun loadPage(filter: DraftFilter = queue.filter, offset: Int = queue.offset) {
        val active = client() ?: return reportError(SESSION_ERROR)
        scope.launch { review.loadPage(active, filter, offset) }
    }

    fun refreshAfterChange(message: String, refreshMedia: Boolean = false) {
        notice = ReviewNotice(message)
        if (refreshMedia) mediaRefresh++
        detailRefresh++
        loadPage()
    }

    val jobStore = rememberJobEventIdStore()
    val monitor = remember(jobStore) { JobMonitor(jobStore, listRefreshIntervalMillis = 60_000L) }
    val monitorState by monitor.state.collectAsState()
    DisposableEffect(monitor) {
        onDispose {
            gates.values.forEach { it.invalidate("已离开审核页") }
            monitor.close()
        }
    }
    LaunchedEffect(connection.isConnecting) {
        monitor.updateConnection(if (isServer && !connection.isConnecting) manager?.activeJobClient() else null)
    }
    LaunchedEffect(Unit) { if (isServer) loadPage() }
    LaunchedEffect(activeFilter, queue.filter, queue.offset) { listState.scrollToItem(0) }
    LaunchedEffect(currentKey) {
        invalidateGates()
        revisions.discardCandidate()
        revisions.discardTemplateCandidate()
    }
    // Selection is a route, not a property of the current queue page. Refreshes, edits,
    // a changed filter match and window resizing must never pop a detail route.
    LaunchedEffect(currentKey, detailRefresh) {
        if (!isServer || currentKey == null) return@LaunchedEffect
        try {
            val active = client()
            if (active == null) {
                detailFailure = SESSION_ERROR
            } else {
                val result = revisions.openDraft(active, currentKey)
                if (result is ApiResult.Failure) detailFailure = result.error.userMessage()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            detailFailure = "加载草稿详情失败"
        } finally {
            detailPending = false
        }
    }
    LaunchedEffect(queue.notice, queue.error, queue.actionBusy) {
        if (queue.actionBusy != null) return@LaunchedEffect
        queue.notice?.let {
            notice = ReviewNotice(it)
            review.clearNotice()
        }
        queue.error?.let {
            reportError(it)
            review.clearError()
        }
    }
    val job = revision.rebuildJob?.takeIf { it.draftKey == currentKey }
    LaunchedEffect(revision.notice) {
        revision.notice?.let {
            if (revision.draftKey == currentKey) {
                notice = ReviewNotice(it, error = job?.status == "failed")
            }
            revisions.clearNotice()
        }
    }
    LaunchedEffect(job?.jobId) {
        if (job != null && job.isActive) monitor.openDetail(job.jobId) else monitor.closeDetail()
    }
    val tracked = monitorState.detail
    LaunchedEffect(job?.jobId, tracked?.jobId, tracked?.snapshot?.status) {
        if (job == null || tracked?.jobId != job.jobId || !job.isActive) return@LaunchedEffect
        val snapshot = tracked.snapshot ?: return@LaunchedEffect
        val status = snapshot.status
        if (status.isBlank()) return@LaunchedEffect
        revisions.updateRebuildJobStatus(job.jobId, status, snapshot.errorMsg.orEmpty())
        if (isTerminalJobStatus(status)) {
            if (status == "succeeded") refreshAfterChange("预览重建完成", refreshMedia = true)
            monitor.closeDetail()
        }
    }

    fun openDialog(next: ReviewDialog) {
        if (dialog != null || busy || detailPending || detailError != null) return
        if (isServer && client() == null) return reportError(SESSION_ERROR)
        revisions.clearError()
        dialog = next
    }

    fun submit(draft: ReviewDraft) {
        if (!isServer || busy || detailPending || detailError != null) return
        val active = client() ?: return reportError(SESSION_ERROR)
        scope.launch {
            when (val result = review.submitDraft(active, draft.key)) {
                is ApiResult.Success -> refreshAfterChange("草稿已提交审核")
                is ApiResult.Failure -> reportError(result.error.userMessage())
            }
        }
    }

    fun preflight(draft: ReviewDraft) {
        if (!isServer || busy || detailPending || detailError != null) return
        val active = client() ?: return reportError(SESSION_ERROR)
        val gate = gates.getOrPut(draft.key) { PublishGate(active, draft.key) }
        openDialog(ReviewDialog.Publish(draft, gate))
    }

    PlatformBackHandler(enabled = dialog == null, onBack = ::goBack)
    val palette = studioPalette()
    val focus = remember { FocusRequester() }
    val desktop = platform == StudioPlatform.Desktop
    LaunchedEffect(desktop) { if (desktop) focus.requestFocus() }
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().background(palette.backgroundTop)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .focusRequester(focus)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape && dialog == null) {
                    goBack()
                    true
                } else false
            }
            .onKeyEvent { event ->
                if (!desktop || dialog != null || event.type != KeyEventType.KeyDown ||
                    event.isCtrlPressed || event.isMetaPressed || event.isAltPressed
                ) return@onKeyEvent false
                // Bubble unhandled shortcuts so typing J/K in a filter still edits the field.
                when (event.key) {
                    Key.J -> move(1)
                    Key.K -> move(-1)
                    else -> return@onKeyEvent false
                }
                true
            }
            .focusable(enabled = desktop),
    ) {
        val wide = maxWidth >= 900.dp
        Column(modifier = Modifier.fillMaxSize()) {
            ReviewHeader(
                title = if (currentKey == null) "审核队列" else "审核草稿",
                position = filtered.positionLabel(currentKey),
                detail = currentKey != null,
                exits = currentKey == null || initialDraftKey != null,
                server = server,
                wide = wide,
                onBack = ::goBack,
                onOpenSettings = onOpenSettings,
            )
            if (connection.isConnecting || connection.error != null) {
                ConnectionStatusBanner(connection, onOpenSettings) { manager?.useSample() }
            }
            notice?.let { LocalNoticeBanner(it) { notice = null } }
            ReviewTransition(currentKey, reduceMotion, Modifier.weight(1f).fillMaxWidth()) {
                val revisionPanel: @Composable (ReviewDraft) -> Unit = { draft ->
                    ServerRevisionPanel(
                        state = revision,
                        onOpenTemplateRevision = { openDialog(ReviewDialog.Template) },
                        onOpenAiRevision = { openDialog(ReviewDialog.Ai) },
                        onOpenRebuildPreview = { openDialog(ReviewDialog.Rebuild) },
                        onRefreshHistory = {
                            val active = client()
                            if (active == null) reportError(SESSION_ERROR) else scope.launch {
                                val result = revisions.loadHistory(active, draft.key)
                                if (result is ApiResult.Failure) reportError(result.error.userMessage())
                            }
                        },
                        onRestoreRevision = { openDialog(ReviewDialog.Restore(it)) },
                    )
                }
                if (desktop) {
                    DesktopReviewLayout(
                        allDrafts = if (isServer) queue.items else samples,
                        filtered = filtered,
                        activeFilter = activeFilter,
                        selectedDraft = selected,
                        reduceMotion = reduceMotion,
                        queueWidth = 300.dp,
                        detailWidth = 360.dp,
                        onFilterSelected = { activeFilter = it; notice = null },
                        onSelect = { select(it.key) },
                        onEdit = { openDialog(ReviewDialog.Edit(it)) },
                        onReject = { openDialog(ReviewDialog.Reject(it)) },
                        onPrev = { move(-1) },
                        onNext = { move(1) },
                        isServer = isServer,
                        mediaSession = media,
                        detailLoading = detailPending,
                        detailError = detailError,
                        onSubmit = { submit(it) },
                        onPublish = { preflight(it) },
                        serverFilter = queue.filter,
                        onServerFilterChange = { invalidateGates(); loadPage(it, 0) },
                        canPrevPage = queue.hasPrevious,
                        canNextPage = queue.hasNext,
                        pageLabel = "第 ${queue.pageIndex} 页 · 共 ${queue.total} 份",
                        onPrevPage = { invalidateGates(); loadPage(offset = queue.offset - queue.limit) },
                        onNextPage = { invalidateGates(); loadPage(offset = queue.offset + queue.limit) },
                        serverLoading = queue.loading,
                        actionBusy = queue.actionBusy ?: revision.actionBusy,
                        mediaRefreshKey = mediaRefresh,
                        revisionPanel = revisionPanel,
                        preferStatic = lowBandwidth,
                    )
                } else if (currentKey == null) {
                    MobileReviewList(
                        allDrafts = samples,
                        filtered = filtered,
                        activeFilter = activeFilter,
                        listState = listState,
                        reduceMotion = reduceMotion,
                        onFilterSelected = { activeFilter = it; notice = null },
                        onOpenDetail = { select(it.key) },
                        onEdit = { openDialog(ReviewDialog.Edit(it)) },
                        onReject = { openDialog(ReviewDialog.Reject(it)) },
                        isServer = isServer,
                        mediaSession = media,
                        onSubmit = { submit(it) },
                        onPublish = { preflight(it) },
                        serverFilter = queue.filter,
                        onServerFilterChange = { invalidateGates(); loadPage(it, 0) },
                        canPrevPage = queue.hasPrevious,
                        canNextPage = queue.hasNext,
                        pageLabel = "第 ${queue.pageIndex} 页 · 共 ${queue.total} 份",
                        onPrevPage = { invalidateGates(); loadPage(offset = queue.offset - queue.limit) },
                        onNextPage = { invalidateGates(); loadPage(offset = queue.offset + queue.limit) },
                        serverLoading = queue.loading,
                        actionBusy = queue.actionBusy ?: revision.actionBusy,
                        hapticsEnabled = hapticsEnabled,
                        lowBandwidth = lowBandwidth,
                    )
                } else if (detailError != null || selected == null) {
                    val loading = selected == null && detailError == null && detailPending
                    ReviewDetailStatus(
                        error = if (loading) null else detailError ?: "草稿暂不可用",
                        loading = loading,
                        onRetry = if (isServer) ({ detailRefresh++ }) else null,
                    )
                } else {
                    MobileReviewDetail(
                        draft = selected,
                        queue = filtered,
                        reduceMotion = reduceMotion,
                        onBack = ::goBack,
                        onPrev = { move(-1) },
                        onNext = { move(1) },
                        onEdit = { openDialog(ReviewDialog.Edit(selected)) },
                        onReject = { openDialog(ReviewDialog.Reject(selected)) },
                        isServer = isServer,
                        mediaSession = media,
                        detailLoading = detailPending,
                        detailError = detailError,
                        onSubmit = { submit(selected) },
                        onPublish = { preflight(selected) },
                        actionBusy = queue.actionBusy ?: revision.actionBusy,
                        mediaRefreshKey = mediaRefresh,
                        revisionPanel = revisionPanel,
                        preferStatic = lowBandwidth,
                    )
                }
            }
        }
    }

    fun dismiss() {
        dialog = null
        review.clearError()
        revisions.clearError()
    }
    suspend fun withClient(action: suspend (ReviewClient) -> ApiResult<*>): ApiResult<*> {
        val active = client() ?: return ApiResult.Failure(ApiError.InvalidRequest(SESSION_ERROR))
        return action(active)
    }
    when (val open = dialog) {
        null -> Unit
        is ReviewDialog.Edit -> if (isServer) {
            ServerCopyEditDialog(
                draft = open.draft,
                onDismiss = ::dismiss,
                onSave = { html, note -> withClient { review.updateDraftCopy(it, open.draft.key, html, note) } },
                onSaved = {
                    dismiss()
                    refreshAfterChange("文案已保存到服务器")
                },
            )
        } else {
            EditSampleDialog(open.draft, ::dismiss) { copy ->
                onSamplesChanged(samples.map { if (it.key == open.draft.key) it.copy(currentCopy = copy) else it })
                dismiss()
                notice = ReviewNotice("示例文案已更新，仅在本地生效。")
            }
        }
        is ReviewDialog.Reject -> if (isServer) {
            ServerRejectDialog(
                draft = open.draft,
                onDismiss = ::dismiss,
                onConfirm = { feedback, choice -> withClient { review.rejectDraft(it, open.draft.key, feedback, choice) } },
                onRejected = {
                    dismiss()
                    refreshAfterChange("草稿已退回，未自动修订。")
                },
            )
        } else {
            RejectSampleDialog(open.draft, ::dismiss) { feedback ->
                onSamplesChanged(samples.map { draft ->
                    if (draft.key != open.draft.key) draft else draft.copy(
                        summary = draft.summary.copy(
                            status = DraftStatus.REJECTED,
                            lastFeedback = feedback,
                            reviewNote = feedback,
                        ),
                    )
                })
                dismiss()
                notice = ReviewNotice("示例草稿已退回，仅在本地生效。")
            }
        }
        is ReviewDialog.Publish -> PublishDialog(
            draft = open.draft,
            gate = open.gate,
            onDismiss = ::dismiss,
            onPublished = { refreshAfterChange("服务器已确认发布到 @muzimi2") },
        )
        ReviewDialog.Template -> if (selected != null) {
            TemplateRevisionDialog(
                draft = selected,
                state = revision,
                onDismiss = { revisions.discardTemplateCandidate(); dismiss() },
                onRequest = { template, mode, feedback ->
                    withClient { revisions.requestTemplatePreview(it, selected.key, template, mode, feedback) }
                },
                onConfirm = { id -> withClient { revisions.confirmTemplateRevision(it, selected.key, id) } },
                onSaved = { dismiss(); refreshAfterChange("模板候选已保存为所见文案") },
                onDiscard = revisions::discardTemplateCandidate,
            )
        }
        ReviewDialog.Ai -> if (selected != null) {
            AiRevisionDialog(
                draft = selected,
                state = revision,
                onDismiss = ::dismiss,
                onRequest = { feedback -> withClient { revisions.requestAiRevision(it, selected.key, feedback) } },
                onConfirm = { id -> withClient { revisions.confirmAiRevision(it, selected.key, id) } },
                onSaved = { dismiss(); refreshAfterChange("AI 候选已保存为所见文案") },
                onDiscard = revisions::discardCandidate,
            )
        }
        ReviewDialog.Rebuild -> if (selected != null) {
            PreviewRebuildDialog(
                draft = selected,
                state = revision,
                mediaSession = media,
                onDismiss = ::dismiss,
                onLoadItems = { withClient { revisions.loadPreviewItems(it, selected.key) } },
                onTogglePin = revisions::togglePreviewPin,
                onToggleExclude = revisions::togglePreviewExclude,
                onMaxTilesChange = revisions::setPreviewMaxTiles,
                onWithAnimatedChange = revisions::setPreviewWithAnimated,
                onSubmit = { withClient { revisions.rebuildPreview(it, selected.key) } },
                onSubmitted = ::dismiss,
            )
        }
        is ReviewDialog.Restore -> if (selected != null) {
            RestoreRevisionDialog(
                revision = open.revision,
                onDismiss = ::dismiss,
                onConfirm = { withClient { revisions.restoreRevision(it, selected.key, open.revision.revisionId) } },
                onRestored = { dismiss(); refreshAfterChange("已回滚并刷新详情与媒体", refreshMedia = true) },
            )
        }
    }
}

/** Only one interactive page (and one media player) is composed at any time. */
@Composable
private fun ReviewTransition(
    draftKey: String?,
    reduceMotion: Boolean,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val offset = remember { Animatable(0f) }
    var previous by remember { mutableStateOf(draftKey) }
    LaunchedEffect(draftKey, reduceMotion) {
        val changed = previous != draftKey
        previous = draftKey
        if (reduceMotion) {
            offset.snapTo(0f)
        } else if (changed) {
            val direction = if (draftKey == null) -1f else 1f
            if (abs(offset.value) < 0.01f) offset.snapTo(direction)
            offset.animateTo(0f, spring(dampingRatio = 0.86f, stiffness = 420f))
        }
    }
    Box(modifier.graphicsLayer {
        translationX = 28.dp.toPx() * offset.value
        alpha = 1f - abs(offset.value) * 0.18f
    }) {
        key(draftKey) { content() }
    }
}

@Composable
private fun ReviewHeader(
    title: String,
    position: String,
    detail: Boolean,
    exits: Boolean,
    server: ConnectionMode.Server?,
    wide: Boolean,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val palette = studioPalette()
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundIconButton(
            description = if (exits) "返回创作" else "返回审核队列",
            onClick = onBack,
            modifier = Modifier.testTag(if (detail) "detail-back" else "review-back"),
            size = 44,
        ) { ArrowLeftIcon(palette.textPrimary, Modifier.size(20.dp)) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (position.isNotEmpty()) {
                Text("队列 $position", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
            }
        }
        Spacer(Modifier.width(8.dp))
        if (server == null) SampleBadge() else ServerBadge(if (wide) server.profileName.take(24) else "服务器")
        Spacer(Modifier.width(8.dp))
        RoundIconButton(
            description = "连接与设置",
            onClick = onOpenSettings,
            size = 44,
            modifier = Modifier.testTag("open-settings"),
        ) { SettingsIcon(palette.textPrimary, Modifier.size(18.dp)) }
    }
}

@Composable
private fun ReviewDetailStatus(
    error: String?,
    loading: Boolean = false,
    onRetry: (() -> Unit)?,
) {
    val palette = studioPalette()
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
    ) {
        Text(
            text = if (loading) "正在加载草稿详情…" else error ?: "草稿暂不可用",
            style = MaterialTheme.typography.titleMedium,
            color = palette.textPrimary,
        )
        if (onRetry != null) {
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onRetry) { Text("重试", color = palette.primary) }
        }
    }
}

@Composable
private fun ConnectionStatusBanner(state: ConnectionState, onOpenSettings: () -> Unit, onUseSample: () -> Unit) {
    val palette = studioPalette()
    val connecting = state.profiles.firstOrNull { it.id == state.connectingProfileId }
    val error = state.error
    val tone = if (error != null) palette.dangerContent else palette.warningContent
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
        shape = RoundedCornerShape(16.dp),
        color = if (error != null) palette.dangerFill else palette.warningFill,
    ) {
        Row(Modifier.padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (error != null) "连接失败：$error" else "正在连接 ${connecting?.name ?: "服务器"}…",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = tone,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (error != null) TextButton(onClick = onUseSample) { Text("示例", color = tone) }
            TextButton(onClick = onOpenSettings) { Text("设置", color = tone) }
        }
    }
}

@Composable
private fun LocalNoticeBanner(notice: ReviewNotice, onDismiss: () -> Unit) {
    val palette = studioPalette()
    val tone = if (notice.error) palette.dangerContent else palette.textSecondary
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(16.dp),
        color = if (notice.error) palette.dangerFill else palette.surfaceSoft,
    ) {
        Row(Modifier.padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = notice.message,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = tone,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(onClick = onDismiss) { Text("关闭", color = tone) }
        }
    }
}
