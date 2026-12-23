package io.muzimi.studio.shared.jobs

import io.muzimi.studio.shared.api.generated.JobCancelResponse
import io.muzimi.studio.shared.api.generated.JobOut
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.DEFAULT_SSE_HEARTBEAT_TIMEOUT_MILLIS
import io.muzimi.studio.shared.net.JobClient
import io.muzimi.studio.shared.net.JobQuery
import io.muzimi.studio.shared.net.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class JobRetryPolicy(
    val initialBackoffMillis: Long = 1_000L,
    val maxBackoffMillis: Long = 30_000L,
) {
    fun delayFor(attempt: Int): Long {
        if (initialBackoffMillis <= 0L) return 0L
        val max = maxBackoffMillis.coerceAtLeast(initialBackoffMillis)
        val exponent = attempt.coerceIn(0, 20)
        val factor = 1L shl exponent
        val raw = if (initialBackoffMillis > Long.MAX_VALUE / factor) Long.MAX_VALUE else initialBackoffMillis * factor
        return raw.coerceAtMost(max)
    }
}

/**
 * Foreground-only job center monitor. List polling and detail SSE are released when the
 * app backgrounds, the task screen hides, or the server profile switches. Reconnect uses
 * persisted Last-Event-ID cursors, REST reconciliation and bounded exponential backoff.
 */
class JobMonitor(
    private val cursorStore: JobEventIdStore,
    private val retryPolicy: JobRetryPolicy = JobRetryPolicy(),
    val listRefreshIntervalMillis: Long = 15_000L,
    private val heartbeatTimeoutMillis: Long = DEFAULT_SSE_HEARTBEAT_TIMEOUT_MILLIS,
    scope: CoroutineScope? = null,
) {
    private val ownsScope = scope == null
    private val scope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(JobCenterState())
    val state: StateFlow<JobCenterState> = _state.asStateFlow()

    private var activeClient: JobClient? = null
    private var detailJob: Job? = null
    private var overviewJob: Job? = null
    private val listMutex = Mutex()
    private val statusMutex = Mutex()
    private val cancelMutex = Mutex()
    private var subscriptionCounter = 0L

    private sealed interface FrameDecision {
        val cursor: Long?
        data class Continue(override val cursor: Long?) : FrameDecision
        data class StopTerminal(override val cursor: Long?) : FrameDecision
        data class StopUnauthorized(override val cursor: Long?) : FrameDecision
        data class Retry(override val cursor: Long?) : FrameDecision
    }

    /** Binds the monitor to the current server transport; null means offline sample mode. */
    fun updateConnection(client: JobClient?) {
        val current = _state.value
        val key = client?.serverKey
        cancelActivity()
        activeClient = client
        if (key == null) {
            _state.value = JobCenterState(
                serverKey = null,
                foreground = current.foreground,
                visible = current.visible,
                stageFilter = current.stageFilter,
                statusFilter = current.statusFilter,
            )
            return
        }
        _state.value = JobCenterState(
            serverKey = key,
            foreground = current.foreground,
            visible = current.visible,
            stageFilter = current.stageFilter,
            statusFilter = current.statusFilter,
        )
        syncActivity()
    }

    fun setForeground(value: Boolean) {
        if (_state.value.foreground == value) return
        _state.update { it.copy(foreground = value) }
        if (value) syncActivity() else suspendActivity()
    }

    fun setJobsScreenVisible(value: Boolean) {
        if (_state.value.visible == value) return
        _state.update { it.copy(visible = value) }
        if (value) syncActivity() else suspendActivity()
    }

    fun openDetail(jobId: String) {
        val current = _state.value
        if (current.serverKey == null || activeClient == null) return
        if (current.activeDetailJobId == jobId) return
        detailJob?.cancel()
        detailJob = null
        val fromList = current.jobs.firstOrNull { it.jobId == jobId }
        _state.update { state ->
            state.copy(
                activeDetailJobId = jobId,
                detail = JobDetailState(
                    jobId = jobId,
                    snapshot = fromList,
                    stream = JobStreamPhase.Idle,
                ),
            )
        }
        syncActivity()
    }

    fun closeDetail() {
        detailJob?.cancel()
        detailJob = null
        _state.update { state ->
            state.copy(activeDetailJobId = null, detail = null)
        }
    }

    suspend fun setFilters(stage: JobStageFilter, status: JobStatusFilter) {
        _state.update { it.copy(stageFilter = stage, statusFilter = status, listError = null) }
        refreshList()
    }

    suspend fun refreshNow() {
        refreshList()
        if (!_state.value.unauthorized) refreshStatus()
    }

    suspend fun refreshList() {
        val initial = _state.value
        val client = activeClient ?: return
        if (!initial.foreground || !initial.visible || initial.unauthorized) return
        if (initial.serverKey != client.serverKey) return
        val stageFilter = initial.stageFilter
        val statusFilter = initial.statusFilter
        listMutex.withLock {
            val guarded = _state.value
            if (!guarded.foreground || !guarded.visible || guarded.unauthorized) return
            if (guarded.serverKey != client.serverKey || activeClient !== client) return
            if (guarded.stageFilter != stageFilter || guarded.statusFilter != statusFilter) return
            _state.update { it.copy(listLoading = true, listError = null) }
            try {
                val result = safeCall {
                    client.listJobs(
                        JobQuery(
                            stage = stageFilter.wire,
                            status = statusFilter.wire,
                            limit = 50,
                        ),
                    )
                }
                if (!isOverviewWorkActive(client)) return
                when (result) {
                    is ApiResult.Success -> {
                        val response = result.value
                        _state.update { state ->
                            if (state.serverKey != client.serverKey) {
                                state
                            } else if (state.stageFilter != stageFilter || state.statusFilter != statusFilter) {
                                state.copy(listLoading = false)
                            } else {
                                val activeId = state.activeDetailJobId
                                val detailSnapshot = state.detail
                                    ?.takeIf { it.jobId == activeId }
                                    ?.snapshot
                                val items = response.items.map { item ->
                                    if (activeId != null && item.jobId == activeId && detailSnapshot != null) {
                                        detailSnapshot
                                    } else {
                                        item
                                    }
                                }
                                state.copy(
                                    jobs = items,
                                    total = response.total,
                                    listLoading = false,
                                    listError = null,
                                )
                            }
                        }
                    }
                    is ApiResult.Failure -> {
                        if (result.error is ApiError.Unauthorized) {
                            markOverviewUnauthorized(result.error.userMessage())
                        } else {
                            _state.update { state ->
                                state.copy(listError = result.error.userMessage(), listLoading = false)
                            }
                        }
                    }
                }
            } finally {
                _state.update { state ->
                    if (state.serverKey == client.serverKey && state.listLoading) {
                        state.copy(listLoading = false)
                    } else {
                        state
                    }
                }
            }
        }
    }

    suspend fun refreshStatus() {
        val initial = _state.value
        val client = activeClient ?: return
        if (!initial.foreground || !initial.visible || initial.unauthorized) return
        if (initial.serverKey != client.serverKey) return
        statusMutex.withLock {
            val guarded = _state.value
            if (!guarded.foreground || !guarded.visible || guarded.unauthorized) return
            if (guarded.serverKey != client.serverKey || activeClient !== client) return
            _state.update { it.copy(gpu = it.gpu.copy(loading = true, error = null)) }
            try {
                val result = safeCall { client.status() }
                if (!isOverviewWorkActive(client)) return
                when (result) {
                    is ApiResult.Success -> {
                        val status = result.value
                        _state.update { state ->
                            if (state.serverKey != client.serverKey) state else state.copy(
                                gpu = GpuUiState(
                                    busy = status.gpuBusy,
                                    activeJobs = status.activeJobs,
                                    queuedJobs = status.queuedJobs,
                                    loading = false,
                                    error = null,
                                ),
                            )
                        }
                    }
                    is ApiResult.Failure -> {
                        if (result.error is ApiError.Unauthorized) {
                            markOverviewUnauthorized(result.error.userMessage())
                        } else {
                            _state.update { state ->
                                state.copy(
                                    gpu = state.gpu.copy(
                                        loading = false,
                                        error = result.error.userMessage(),
                                    ),
                                )
                            }
                        }
                    }
                }
            } finally {
                _state.update { state ->
                    if (state.serverKey == client.serverKey && state.gpu.loading) {
                        state.copy(gpu = state.gpu.copy(loading = false))
                    } else {
                        state
                    }
                }
            }
        }
    }

    suspend fun cancelJob(jobId: String) {
        val current = _state.value
        val client = activeClient ?: return
        if (!current.foreground || !current.visible || current.unauthorized) return
        if (current.serverKey != client.serverKey) return
        if (current.activeDetailJobId != jobId) return
        val detail = current.detail ?: return
        if (detail.jobId != jobId) return
        val snapshot = detail.snapshot ?: return
        if (!isCancellableJobStatus(snapshot.status)) return
        if (detail.cancelBusy || detail.cancelRequested) return
        if (!cancelMutex.tryLock()) return
        val serverKey = client.serverKey
        updateDetail(detail.subscriptionId) { it.copy(cancelBusy = true, notice = null) }
        try {
            val result = safeCall { client.cancelJob(jobId) }
            if (_state.value.serverKey != serverKey) return
            when (result) {
                is ApiResult.Success -> applyCancelResponse(serverKey, jobId, result.value)
                is ApiResult.Failure -> {
                    if (result.error is ApiError.Unauthorized) {
                        clearCancelFlags(serverKey, jobId)
                        markOverviewUnauthorized(result.error.userMessage())
                    } else {
                        updateDetailIfCurrent(serverKey, jobId) {
                            it.copy(
                                cancelBusy = false,
                                cancelRequested = false,
                                notice = result.error.userMessage(),
                            )
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            clearCancelFlags(serverKey, jobId)
            throw e
        } finally {
            cancelMutex.unlock()
            clearBusyOnly(serverKey, jobId)
        }
    }

    fun close() {
        cancelActivity()
        if (ownsScope) scope.cancel()
        activeClient = null
    }

    private fun applyCancelResponse(serverKey: String, jobId: String, response: JobCancelResponse) {
        var becameTerminal = false
        _state.update { state ->
            val d = state.detail
            if (state.serverKey != serverKey || state.activeDetailJobId != jobId || d == null || d.jobId != jobId) {
                return@update state
            }
            val currentSnapshot = d.snapshot
            val updatedSnapshot = when {
                currentSnapshot == null -> null
                response.status.isBlank() -> currentSnapshot
                isTerminalJobStatus(currentSnapshot.status) && !isTerminalJobStatus(response.status) -> currentSnapshot
                else -> currentSnapshot.copy(status = response.status)
            }
            val terminal = isTerminalJobStatus(updatedSnapshot?.status)
            becameTerminal = terminal
            val notice = response.message.ifBlank {
                if (response.cancelled) "已发送协作取消请求" else "任务当前状态不可取消"
            }
            state.copy(
                detail = d.copy(
                    snapshot = updatedSnapshot,
                    cancelBusy = false,
                    cancelRequested = response.cancelled && !terminal,
                    notice = notice,
                    stream = if (terminal) JobStreamPhase.Closed else d.stream,
                    error = if (response.cancelled || terminal) null else d.error,
                ),
            )
        }
        if (becameTerminal) {
            detailJob?.cancel()
            detailJob = null
        }
    }

    private fun clearCancelFlags(serverKey: String, jobId: String) {
        updateDetailIfCurrent(serverKey, jobId) {
            it.copy(cancelBusy = false, cancelRequested = false)
        }
    }

    private fun clearBusyOnly(serverKey: String, jobId: String) {
        updateDetailIfCurrent(serverKey, jobId) {
            if (it.cancelBusy) it.copy(cancelBusy = false) else it
        }
    }

    private fun updateDetailIfCurrent(
        serverKey: String,
        jobId: String,
        transform: (JobDetailState) -> JobDetailState,
    ) {
        _state.update { state ->
            val d = state.detail
            if (state.serverKey != serverKey || state.activeDetailJobId != jobId || d == null || d.jobId != jobId) {
                state
            } else {
                state.copy(detail = transform(d))
            }
        }
    }

    private fun markOverviewUnauthorized(message: String) {
        detailJob?.cancel()
        detailJob = null
        _state.update { state ->
            val d = state.detail
            val updatedDetail = if (d != null && !isTerminalJobStatus(d.snapshot?.status)) {
                d.copy(stream = JobStreamPhase.Unauthorized, error = message, cancelBusy = false, cancelRequested = false)
            } else {
                d
            }
            state.copy(
                unauthorized = true,
                listLoading = false,
                listError = message,
                gpu = state.gpu.copy(loading = false, error = message),
                detail = updatedDetail,
            )
        }
    }

    private fun markDetailUnauthorized(serverKey: String, jobId: String, runId: Long, message: String) {
        _state.update { state ->
            val d = state.detail
            if (state.serverKey != serverKey) return@update state
            val updatedDetail = if (d != null && d.jobId == jobId && d.subscriptionId == runId) {
                d.copy(stream = JobStreamPhase.Unauthorized, error = message, cancelBusy = false, cancelRequested = false)
            } else {
                d
            }
            state.copy(
                unauthorized = true,
                listLoading = false,
                listError = message,
                gpu = state.gpu.copy(loading = false, error = message),
                detail = updatedDetail,
            )
        }
    }

    private fun cancelActivity() {
        detailJob?.cancel()
        detailJob = null
        overviewJob?.cancel()
        overviewJob = null
    }

    private fun suspendActivity() {
        cancelActivity()
        _state.update { state ->
            val d = state.detail
            val paused = if (d != null && d.stream in ACTIVE_STREAM_PHASES) {
                d.copy(stream = JobStreamPhase.Paused)
            } else {
                d
            }
            state.copy(
                listLoading = false,
                gpu = state.gpu.copy(loading = false),
                detail = paused,
            )
        }
    }

    private fun syncActivity() {
        val state = _state.value
        val client = activeClient
        val active = state.foreground &&
            state.visible &&
            state.serverKey != null &&
            client != null &&
            state.serverKey == client.serverKey &&
            !state.unauthorized
        if (!active) {
            if (detailJob?.isActive == true || overviewJob?.isActive == true) suspendActivity()
            return
        }
        if (overviewJob?.isActive != true) startOverviewLoop(client)
        val detailId = state.activeDetailJobId
        val detail = state.detail
        if (detailId != null && detail != null && detail.jobId == detailId) {
            if (detail.stream != JobStreamPhase.Closed &&
                detail.stream != JobStreamPhase.Unauthorized &&
                detailJob?.isActive != true
            ) {
                startDetailLoop(client, detailId)
            }
        }
    }

    private fun startOverviewLoop(client: JobClient) {
        overviewJob?.cancel()
        overviewJob = scope.launch {
            refreshList()
            if (!isOverviewWorkActive(client)) return@launch
            refreshStatus()
            while (isActive) {
                delay(listRefreshIntervalMillis.coerceAtLeast(1L))
                if (!isOverviewWorkActive(client)) break
                refreshList()
                if (!isOverviewWorkActive(client)) break
                refreshStatus()
            }
        }
    }

    private fun startDetailLoop(client: JobClient, jobId: String) {
        detailJob?.cancel()
        val runId = ++subscriptionCounter
        _state.update { state ->
            val base = state.detail?.takeIf { it.jobId == jobId } ?: JobDetailState(jobId = jobId)
            if (state.serverKey != client.serverKey || state.activeDetailJobId != jobId) {
                state
            } else {
                state.copy(
                    detail = base.copy(
                        subscriptionId = runId,
                        stream = JobStreamPhase.Connecting,
                        error = null,
                        cancelBusy = false,
                    ),
                )
            }
        }
        val serverKey = client.serverKey
        detailJob = scope.launch {
            runDetailLoop(client, serverKey, jobId, runId)
        }
    }

    private suspend fun runDetailLoop(
        client: JobClient,
        serverKey: String,
        jobId: String,
        runId: Long,
    ) {
        var cursor: Long? = _state.value.detail
            ?.takeIf { it.jobId == jobId && it.subscriptionId == runId }
            ?.lastEventId
        if (cursor == null) {
            cursor = try {
                cursorStore.load(serverKey, jobId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (cursor != null) {
                updateDetail(runId) { it.copy(lastEventId = cursor) }
            }
        }
        var backoffAttempt = 0
        var waitBeforeStream = 0L
        var streamAttempted = false
        while (isDetailWorkCurrent(serverKey, jobId, runId)) {
            val snapshotResult = safeCall { client.getJob(jobId) }
            if (!isDetailWorkCurrent(serverKey, jobId, runId)) return
            when (snapshotResult) {
                is ApiResult.Failure -> {
                    if (snapshotResult.error is ApiError.Unauthorized) {
                        markDetailUnauthorized(serverKey, jobId, runId, snapshotResult.error.userMessage())
                        return
                    }
                    updateDetail(runId) {
                        it.copy(stream = JobStreamPhase.Reconnecting, error = snapshotResult.error.userMessage())
                    }
                    val wait = retryPolicy.delayFor(backoffAttempt)
                    backoffAttempt = (backoffAttempt + 1).coerceAtMost(20)
                    if (wait > 0L) delay(wait)
                    continue
                }
                is ApiResult.Success -> {
                    val snapshot = snapshotResult.value
                    updateDetail(runId) { it.copy(snapshot = snapshot, error = null) }
                    val terminalSnapshot = isTerminalJobStatus(snapshot.status)
                    if (terminalSnapshot && streamAttempted) {
                        updateDetail(runId) { it.copy(stream = JobStreamPhase.Closed, error = null) }
                        return
                    }
                    if (waitBeforeStream > 0L) {
                        if (!isDetailWorkCurrent(serverKey, jobId, runId)) return
                        updateDetail(runId) { it.copy(stream = JobStreamPhase.Reconnecting) }
                        delay(waitBeforeStream)
                        waitBeforeStream = 0L
                        if (!isDetailWorkCurrent(serverKey, jobId, runId)) return
                    }
                    updateDetail(runId) { it.copy(stream = JobStreamPhase.Connecting) }
                    streamAttempted = true
                    var madeProgress = false
                    val streamResult = safeCall {
                        client.streamJobEvents(
                            jobId = jobId,
                            lastEventId = cursor,
                            onOpen = {
                                if (isDetailWorkCurrent(serverKey, jobId, runId)) {
                                    updateDetail(runId) { it.copy(stream = JobStreamPhase.Live, error = null) }
                                }
                            },
                            onHeartbeat = {
                                if (isDetailWorkCurrent(serverKey, jobId, runId)) {
                                    madeProgress = true
                                    updateDetail(runId) { it.copy(heartbeatCount = it.heartbeatCount + 1) }
                                }
                            },
                            onEvent = { frame ->
                                if (!isDetailWorkCurrent(serverKey, jobId, runId)) return@streamJobEvents false
                                val decision = handleFrame(client, serverKey, jobId, runId, cursor, frame)
                                decision.cursor?.let { cursor = it }
                                when (decision) {
                                    is FrameDecision.Continue -> {
                                        madeProgress = true
                                        true
                                    }
                                    is FrameDecision.StopTerminal -> {
                                        madeProgress = true
                                        false
                                    }
                                    is FrameDecision.StopUnauthorized,
                                    is FrameDecision.Retry -> false
                                }
                            },
                            heartbeatTimeoutMillis = heartbeatTimeoutMillis,
                        )
                    }
                    if (madeProgress) backoffAttempt = 0
                    if (!isDetailWorkCurrent(serverKey, jobId, runId)) return
                    val detailNow = _state.value.detail
                    if (detailNow?.stream == JobStreamPhase.Unauthorized || _state.value.unauthorized) return
                    if (streamResult is ApiResult.Failure && streamResult.error is ApiError.Unauthorized) {
                        markDetailUnauthorized(serverKey, jobId, runId, streamResult.error.userMessage())
                        return
                    }
                    if (isTerminalJobStatus(detailNow?.snapshot?.status)) {
                        updateDetail(runId) { it.copy(stream = JobStreamPhase.Closed, error = null) }
                        return
                    }
                    when (streamResult) {
                        is ApiResult.Success -> {
                            updateDetail(runId) {
                                it.copy(stream = JobStreamPhase.Reconnecting, error = "事件流已断开，正在核对任务状态")
                            }
                        }
                        is ApiResult.Failure -> {
                            updateDetail(runId) {
                                it.copy(stream = JobStreamPhase.Reconnecting, error = streamResult.error.userMessage())
                            }
                        }
                    }
                    waitBeforeStream = retryPolicy.delayFor(backoffAttempt)
                    backoffAttempt = (backoffAttempt + 1).coerceAtMost(20)
                }
            }
        }
    }

    private suspend fun handleFrame(
        client: JobClient,
        serverKey: String,
        jobId: String,
        runId: Long,
        cursor: Long?,
        frame: SseFrame,
    ): FrameDecision {
        val eventId = if (frame.hasExplicitId) {
            frame.id?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
        } else {
            null
        }
        val current = _state.value.detail
        if (eventId != null && cursor != null && eventId <= cursor) {
            return if (isTerminalJobStatus(current?.snapshot?.status)) {
                FrameDecision.StopTerminal(cursor)
            } else {
                FrameDecision.Continue(cursor)
            }
        }
        val parsed = JobEventProcessor.parse(frame)
        var snapshot = current?.snapshot
        val needsSnapshot = parsed.mutatesState && (parsed.needsSnapshot || snapshot == null)
        if (needsSnapshot) {
            val result = safeCall { client.getJob(jobId) }
            if (!isDetailWorkCurrent(serverKey, jobId, runId)) return FrameDecision.Continue(cursor)
            when (result) {
                is ApiResult.Failure -> {
                    if (result.error is ApiError.Unauthorized) {
                        markDetailUnauthorized(serverKey, jobId, runId, result.error.userMessage())
                        return FrameDecision.StopUnauthorized(cursor)
                    }
                    updateDetail(runId) {
                        it.copy(stream = JobStreamPhase.Reconnecting, error = result.error.userMessage())
                    }
                    return FrameDecision.Retry(cursor)
                }
                is ApiResult.Success -> snapshot = result.value
            }
        }
        if (!isDetailWorkCurrent(serverKey, jobId, runId)) return FrameDecision.Continue(cursor)
        val resolvedSnapshot = snapshot
        val updatedSnapshot = if (resolvedSnapshot == null) {
            null
        } else if (needsSnapshot) {
            resolvedSnapshot
        } else {
            JobEventProcessor.applyEffects(resolvedSnapshot, parsed.effects)
        }
        var log = parsed.log
        if (log == null && frame.event.equals("error", ignoreCase = true)) {
            val errorMsg = updatedSnapshot?.errorMsg
            if (!errorMsg.isNullOrBlank()) {
                log = JobLogDraft(JobLogKind.ERROR, errorMsg.take(4000))
            }
        }
        val terminal = isTerminalJobStatus(updatedSnapshot?.status)
        updateDetail(runId) { detail ->
            val logs = if (log != null) {
                val appended = detail.logs + JobLogLine(eventId, log.kind, log.text)
                if (appended.size > MAX_LOGS) appended.takeLast(MAX_LOGS) else appended
            } else {
                detail.logs
            }
            detail.copy(
                snapshot = updatedSnapshot ?: detail.snapshot,
                logs = logs,
                lastEventId = if (eventId != null) eventId else detail.lastEventId,
                error = if (needsSnapshot) null else detail.error,
            )
        }
        var newCursor = cursor
        if (eventId != null && eventId != cursor && isDetailWorkCurrent(serverKey, jobId, runId)) {
            val saved = try {
                cursorStore.save(serverKey, jobId, eventId)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!saved) {
                updateDetail(runId) {
                    it.copy(cursorNotice = "无法保存事件游标，重连时可能重复处理")
                }
            }
            newCursor = eventId
        }
        if (terminal) {
            updateDetail(runId) { it.copy(stream = JobStreamPhase.Closed) }
            return FrameDecision.StopTerminal(newCursor)
        }
        return FrameDecision.Continue(newCursor)
    }

    private fun updateDetail(runId: Long, transform: (JobDetailState) -> JobDetailState) {
        _state.update { state ->
            val detail = state.detail
            if (state.serverKey == null ||
                !state.foreground ||
                !state.visible ||
                state.unauthorized ||
                detail == null ||
                detail.subscriptionId != runId
            ) {
                state
            } else {
                state.copy(detail = transform(detail))
            }
        }
    }

    private fun isDetailWorkCurrent(
        serverKey: String,
        jobId: String,
        runId: Long,
    ): Boolean {
        val state = _state.value
        val detail = state.detail
        return state.serverKey == serverKey &&
            state.foreground &&
            state.visible &&
            !state.unauthorized &&
            state.activeDetailJobId == jobId &&
            detail != null &&
            detail.jobId == jobId &&
            detail.subscriptionId == runId
    }

    private fun isOverviewWorkActive(client: JobClient): Boolean {
        val state = _state.value
        return state.foreground &&
            state.visible &&
            !state.unauthorized &&
            state.serverKey == client.serverKey &&
            activeClient === client
    }

    private suspend fun <T> safeCall(block: suspend () -> ApiResult<T>): ApiResult<T> =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Failure(ApiError.Network("网络请求失败"))
        }

    private companion object {
        const val MAX_LOGS = 500
        val ACTIVE_STREAM_PHASES = setOf(
            JobStreamPhase.Connecting,
            JobStreamPhase.Live,
            JobStreamPhase.Reconnecting,
        )
    }
}
