package io.muzimi.studio.shared.pack

import io.muzimi.studio.shared.api.generated.JobOut
import io.muzimi.studio.shared.api.generated.PackDetailResponse
import io.muzimi.studio.shared.api.generated.PackSyncRequest
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.userMessage
import io.muzimi.studio.shared.review.apiErrorOrNull
import io.muzimi.studio.shared.review.successValueOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonObject

fun interface PackSyncJobSource {
    suspend fun getJob(jobId: String): ApiResult<JobOut>
}

data class PackSyncOptions(
    val syncUpdates: Boolean = true,
    val uploadThumbnail: Boolean = false,
    val requireReviewed: Boolean = false,
    val skipFfprobe: Boolean = false,
)

data class PackFingerprint(
    val packId: String,
    val title: String,
    val coverItemKey: String?,
    val updatedAt: String,
    val items: List<String>,
)

fun PackDetailResponse.fingerprint(): PackFingerprint = PackFingerprint(
    packId = pack.packId,
    title = pack.title,
    coverItemKey = coverItemKey,
    updatedAt = pack.updatedAt,
    items = items.map { item ->
        listOf(
            item.itemKey,
            item.order.toString(),
            item.emojiList.joinToString(","),
            item.keywords.joinToString(","),
            item.caption,
            item.reviewed.toString(),
            item.excluded.toString(),
            item.remoteStatus,
            item.tgFileId,
        ).joinToString("|")
    },
)

data class PackSyncPrecheck(
    val id: String,
    val profileId: String,
    val packId: String,
    val options: PackSyncOptions,
    val valid: Boolean,
    val warnings: List<String>,
    val summary: JsonObject,
    val fingerprint: PackFingerprint,
    /** One-use server preflight id returned by the dry-run; sent back on the confirmed execute. */
    val preflightId: String? = null,
)

sealed interface PackSyncState {
    data object Idle : PackSyncState
    data object Checking : PackSyncState
    data class PreflightReady(val precheck: PackSyncPrecheck) : PackSyncState
    data class Blocked(val precheck: PackSyncPrecheck) : PackSyncState
    data object Rechecking : PackSyncState
    data class Executing(val precheck: PackSyncPrecheck) : PackSyncState
    data class Enqueued(val precheck: PackSyncPrecheck, val jobId: String) : PackSyncState
    data class Tracking(val precheck: PackSyncPrecheck, val jobId: String, val job: JobOut) : PackSyncState
    data class Succeeded(val precheck: PackSyncPrecheck, val jobId: String, val job: JobOut) : PackSyncState
    data class Failed(
        val message: String,
        val jobId: String? = null,
        val precheck: PackSyncPrecheck? = null,
    ) : PackSyncState
    data class Invalidated(val reason: String) : PackSyncState
    data class Unauthorized(val message: String) : PackSyncState
    data class UnknownResult(
        val message: String,
        val precheck: PackSyncPrecheck? = null,
        val jobId: String? = null,
    ) : PackSyncState
}

val PackSyncState.isBusy: Boolean
    get() = this is PackSyncState.Checking ||
        this is PackSyncState.Rechecking ||
        this is PackSyncState.Executing

val PackSyncState.isTracking: Boolean
    get() = this is PackSyncState.Enqueued ||
        this is PackSyncState.Tracking ||
        this is PackSyncState.Executing ||
        this is PackSyncState.Rechecking

/**
 * Two-step remote sync gate:
 * 1. preflight always sends execute=false / confirm=false and exposes valid plus warnings.
 * 2. confirm requires a fresh precheck, rechecks pack content, sends both flags once, and
 *    treats HTTP 200 with a job as enqueued only; success is shown after the job reaches a
 *    succeeded terminal state. Changes, profile switches, and unknown results invalidate or
 *    lock the gate; it never retries automatically.
 */
class PackSyncGate(
    private val client: PackClient,
    packId: String,
    private val jobSource: PackSyncJobSource? = null,
    private val pollIntervalMillis: Long = 1_000L,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) {
    private val boundProfileId = client.profileId
    private val boundPackId = packId
    private val _state = MutableStateFlow<PackSyncState>(PackSyncState.Idle)
    val state: StateFlow<PackSyncState> = _state.asStateFlow()
    private val entry = Mutex()
    private var generation: Long = 0L
    private var sequence: Long = 0L
    private var locked: Boolean = false
    private var currentOptions: PackSyncOptions? = null
    private var lastPrecheck: PackSyncPrecheck? = null

    val profileId: String get() = boundProfileId
    val packId: String get() = boundPackId
    val isLocked: Boolean get() = locked

    private fun profileSwitched(): Boolean = client.profileId != boundProfileId

    fun invalidate(reason: String = "已取消") {
        invalidateInternal(reason)
    }

    private fun invalidateInternal(reason: String) {
        generation += 1
        val current = _state.value
        _state.value = when (current) {
            is PackSyncState.Executing -> {
                locked = true
                PackSyncState.UnknownResult(
                    message = "$reason：同步请求已发出，结果未知；禁止自动重试，请到任务中心核对。",
                    precheck = current.precheck,
                )
            }
            is PackSyncState.Enqueued -> {
                locked = true
                PackSyncState.UnknownResult(
                    message = "$reason：同步任务已入队（${current.jobId}），已停止跟踪；不会自动重试，请到任务中心核对。",
                    precheck = current.precheck,
                    jobId = current.jobId,
                )
            }
            is PackSyncState.Tracking -> {
                locked = true
                PackSyncState.UnknownResult(
                    message = "$reason：同步任务已入队（${current.jobId}），已停止跟踪；不会自动重试，请到任务中心核对。",
                    precheck = current.precheck,
                    jobId = current.jobId,
                )
            }
            is PackSyncState.Succeeded,
            is PackSyncState.UnknownResult -> current
            else -> PackSyncState.Invalidated(reason)
        }
    }

    /** Any sync option change invalidates an existing precheck or confirmation. */
    fun changeOptions(options: PackSyncOptions) {
        val previous = currentOptions
        if (previous == options) return
        if (previous != null && !locked) {
            val current = _state.value
            if (current !is PackSyncState.Succeeded && current !is PackSyncState.UnknownResult) {
                invalidateInternal("同步选项已变化，请重新预检")
            }
        }
        currentOptions = options
    }

    suspend fun preflight(options: PackSyncOptions = currentOptions ?: PackSyncOptions()): PackSyncState {
        if (profileSwitched()) {
            invalidateInternal("服务器连接档案已切换，请重新预检")
            return _state.value
        }
        if (locked) return _state.value
        if (!entry.tryLock()) return _state.value
        try {
            if (locked) return _state.value
            val previousOptions = currentOptions
            if (previousOptions != null && previousOptions != options) generation += 1
            val gen = ++generation
            currentOptions = options
            _state.value = PackSyncState.Checking
            val detailResult = client.getPackDetail(boundPackId)
            if (gen != generation) return _state.value
            if (profileSwitched()) {
                invalidateInternal("服务器连接档案已切换，请重新预检")
                return _state.value
            }
            val detail = detailResult.successValueOrNull()
            if (detail == null) {
                val failure = simpleFailure(
                    detailResult.apiErrorOrNull() ?: ApiError.Protocol("贴纸包详情响应无效"),
                    "预检刷新贴纸包失败",
                )
                _state.value = failure
                return failure
            }
            if (detail.pack.packId != boundPackId) {
                val failure = PackSyncState.Failed("详情返回的贴纸包与当前贴纸包不一致，已停止预检")
                _state.value = failure
                return failure
            }
            val request = PackSyncRequest(
                execute = false,
                confirm = false,
                syncUpdates = options.syncUpdates,
                uploadThumbnail = options.uploadThumbnail,
                requireReviewed = options.requireReviewed,
                skipFfprobe = options.skipFfprobe,
            )
            val syncResult = client.syncPack(boundPackId, request)
            if (gen != generation) return _state.value
            if (profileSwitched()) {
                invalidateInternal("服务器连接档案已切换，请重新预检")
                return _state.value
            }
            val response = syncResult.successValueOrNull()
            if (response == null) {
                val failure = simpleFailure(
                    syncResult.apiErrorOrNull() ?: ApiError.Protocol("同步预检响应无效"),
                    "同步预检失败",
                )
                _state.value = failure
                return failure
            }
            if (response.packId != boundPackId) {
                val failure = PackSyncState.Failed("同步预检返回的贴纸包不一致，已停止")
                _state.value = failure
                return failure
            }
            if (response.dryRun != true || response.executed) {
                locked = true
                val failure = PackSyncState.UnknownResult(
                    message = "预检返回非预期执行状态（dry_run=${response.dryRun}，executed=${response.executed}），已锁定禁止重复提交，请核对任务中心。",
                    precheck = lastPrecheck,
                )
                _state.value = failure
                return failure
            }
            val precheck = PackSyncPrecheck(
                id = "spf-${++sequence}",
                profileId = boundProfileId,
                packId = boundPackId,
                options = options,
                valid = response.valid,
                warnings = response.warnings.distinct(),
                summary = response.summary,
                fingerprint = detail.fingerprint(),
                preflightId = response.preflightId,
            )
            lastPrecheck = precheck
            val next = if (precheck.valid) {
                PackSyncState.PreflightReady(precheck)
            } else {
                PackSyncState.Blocked(precheck)
            }
            _state.value = next
            return next
        } finally {
            entry.unlock()
        }
    }

    suspend fun confirm(snapshotId: String? = null): PackSyncState {
        if (profileSwitched()) {
            invalidateInternal("服务器连接档案已切换，请重新预检")
            return _state.value
        }
        if (locked) return _state.value
        if (!entry.tryLock()) return _state.value
        try {
            if (locked) return _state.value
            val ready = _state.value as? PackSyncState.PreflightReady ?: return _state.value
            val precheck = ready.precheck
            if (snapshotId != null && snapshotId != precheck.id) {
                val state = PackSyncState.Invalidated("确认框对应旧预检，已作废")
                _state.value = state
                return state
            }
            val activeOptions = currentOptions ?: precheck.options
            if (activeOptions != precheck.options) {
                generation += 1
                val state = PackSyncState.Invalidated("同步选项已变化，已作废确认")
                _state.value = state
                return state
            }
            if (profileSwitched()) {
                invalidateInternal("服务器连接档案已切换，请重新预检")
                return _state.value
            }
            val gen = ++generation
            _state.value = PackSyncState.Rechecking
            val freshResult = client.getPackDetail(boundPackId)
            if (gen != generation) return _state.value
            if (profileSwitched()) {
                invalidateInternal("服务器连接档案已切换，请重新预检")
                return _state.value
            }
            val fresh = freshResult.successValueOrNull()
            if (fresh == null) {
                val failure = simpleFailure(
                    freshResult.apiErrorOrNull() ?: ApiError.Protocol("贴纸包复查响应无效"),
                    "同步前复查失败",
                )
                _state.value = failure
                return failure
            }
            if (fresh.pack.packId != boundPackId || fresh.fingerprint() != precheck.fingerprint) {
                val state = PackSyncState.Invalidated("贴纸包内容已变化，已作废确认，请重新预检")
                _state.value = state
                return state
            }
            if (gen != generation) return _state.value
            _state.value = PackSyncState.Executing(precheck)
            val request = PackSyncRequest(
                execute = true,
                confirm = true,
                preflightId = precheck.preflightId,
                syncUpdates = precheck.options.syncUpdates,
                uploadThumbnail = precheck.options.uploadThumbnail,
                requireReviewed = precheck.options.requireReviewed,
                skipFfprobe = precheck.options.skipFfprobe,
            )
            val result = client.syncPack(boundPackId, request)
            if (gen != generation) {
                val current = _state.value
                if (current !is PackSyncState.UnknownResult) {
                    locked = true
                    val state = PackSyncState.UnknownResult(
                        message = "确认已作废且同步请求已发出，结果未知；禁止重复提交，请到任务中心核对。",
                        precheck = precheck,
                    )
                    _state.value = state
                    return state
                }
                return current
            }
            if (profileSwitched()) {
                locked = true
                val state = PackSyncState.UnknownResult(
                    message = "服务器连接档案在同步请求期间切换，结果未知；禁止重复提交，请到任务中心核对。",
                    precheck = precheck,
                )
                _state.value = state
                return state
            }
            val response = result.successValueOrNull()
            val next = if (response == null) {
                handleExecuteFailure(
                    result.apiErrorOrNull() ?: ApiError.Protocol("同步响应无效"),
                    precheck,
                )
            } else {
                handleExecuteSuccess(response, precheck)
            }
            _state.value = next
            if (next is PackSyncState.Enqueued) {
                return trackJob(gen, precheck, next.jobId)
            }
            return next
        } finally {
            entry.unlock()
        }
    }

    private suspend fun trackJob(
        gen: Long,
        precheck: PackSyncPrecheck,
        jobId: String,
    ): PackSyncState {
        while (true) {
            if (gen != generation) return _state.value
            if (profileSwitched()) {
                invalidateInternal("服务器连接档案已切换，已停止跟踪同步任务")
                return _state.value
            }
            val source = jobSource
            if (source == null) {
                locked = true
                val state = PackSyncState.UnknownResult(
                    message = "同步任务已入队（$jobId），但缺少任务查询能力，无法确认终态；禁止重复提交，请到任务中心核对。",
                    precheck = precheck,
                    jobId = jobId,
                )
                _state.value = state
                return state
            }
            val result = source.getJob(jobId)
            if (gen != generation) return _state.value
            if (profileSwitched()) {
                invalidateInternal("服务器连接档案已切换，已停止跟踪同步任务")
                return _state.value
            }
            val job = result.successValueOrNull()
            if (job == null) {
                val error = result.apiErrorOrNull() ?: ApiError.Protocol("任务查询响应无效")
                val state = if (error is ApiError.Unauthorized) {
                    PackSyncState.Unauthorized(
                        "401 未授权：${error.message}；同步任务 $jobId 已入队，跟踪已停止，请授权后到任务中心核对。",
                    )
                } else {
                    PackSyncState.UnknownResult(
                        message = "同步任务已入队（$jobId），跟踪失败：${error.userMessage()}；不会自动重试，请到任务中心核对。",
                        precheck = precheck,
                        jobId = jobId,
                    )
                }
                _state.value = state
                return state
            }
            if (job.jobId != jobId) {
                val state = PackSyncState.UnknownResult(
                    message = "任务查询返回了其他任务（${job.jobId}），已停止跟踪；禁止重复提交，请到任务中心核对。",
                    precheck = precheck,
                    jobId = jobId,
                )
                _state.value = state
                return state
            }
            when (job.status) {
                "succeeded" -> {
                    val state = PackSyncState.Succeeded(precheck, jobId, job)
                    _state.value = state
                    return state
                }
                "failed" -> {
                    val message = job.errorMsg.ifBlank { "failed" }
                    val lower = message.lowercase()
                    val uncertain = lower.contains("uncertain") || message.contains("待核对") || message.contains("核实")
                    val state = if (uncertain) {
                        locked = true
                        PackSyncState.UnknownResult(
                            "同步结果待核对：$message；禁止自动重试，请到任务中心核对。",
                            precheck,
                            jobId,
                        )
                    } else {
                        locked = false
                        PackSyncState.Failed("同步任务失败：$message", jobId, precheck)
                    }
                    _state.value = state
                    return state
                }
                "cancelled" -> {
                    locked = false
                    val state = PackSyncState.Failed("同步任务已取消", jobId, precheck)
                    _state.value = state
                    return state
                }
                else -> {
                    _state.value = PackSyncState.Tracking(precheck, jobId, job)
                    delayFn(pollIntervalMillis)
                }
            }
        }
    }

    private fun handleExecuteSuccess(
        response: io.muzimi.studio.shared.api.generated.PackSyncResponse,
        precheck: PackSyncPrecheck,
    ): PackSyncState {
        if (!response.valid) {
            locked = true
            return PackSyncState.UnknownResult(
                message = "同步响应 valid=false，结果未知；禁止重复提交，请到任务中心核对。",
                precheck = precheck,
            )
        }
        if (response.packId != boundPackId) {
            locked = true
            return PackSyncState.UnknownResult(
                message = "同步响应贴纸包键不一致，结果未知；禁止重复提交，请到任务中心核对。",
                precheck = precheck,
            )
        }
        if (response.dryRun || !response.executed) {
            locked = true
            return PackSyncState.UnknownResult(
                message = "执行请求返回非预期状态（dry_run=${response.dryRun}，executed=${response.executed}），已锁定禁止重复提交，请核对任务中心。",
                precheck = precheck,
            )
        }
        val job = response.job
        if (job == null) {
            locked = true
            return PackSyncState.UnknownResult(
                message = "HTTP 200 但未返回同步任务，无法确认终态；禁止重复提交，请到任务中心核对。",
                precheck = precheck,
            )
        }
        locked = true
        return PackSyncState.Enqueued(precheck, job.jobId)
    }

    private fun handleExecuteFailure(error: ApiError, precheck: PackSyncPrecheck): PackSyncState =
        when (error) {
            is ApiError.Unauthorized -> PackSyncState.Unauthorized("401 未授权：${error.message}")
            is ApiError.Http -> when (error.status) {
                400 -> PackSyncState.Failed("同步请求无效：${error.message}", precheck = precheck)
                401 -> PackSyncState.Unauthorized("401 未授权：${error.message}")
                409 -> {
                    val lower = error.message.lowercase()
                    if (lower.contains("preflight") && !lower.contains("uncertain")) {
                        PackSyncState.Invalidated("409：预检已缺失、过期或内容已变化（${error.message}）。未执行同步，请重新预检。")
                    } else {
                        locked = true
                        PackSyncState.UnknownResult(
                            message = "409 冲突：${error.message}。禁止自动重试，请到任务中心核对。",
                            precheck = precheck,
                        )
                    }
                }
                else -> {
                    locked = true
                    PackSyncState.UnknownResult(
                        message = "HTTP ${error.status}：${error.message}。同步结果未知，已锁定禁止重复提交。",
                        precheck = precheck,
                    )
                }
            }
            is ApiError.Network -> {
                locked = true
                PackSyncState.UnknownResult(
                    message = "请求超时或网络中断（${error.message}），结果未知；禁止自动重试，请到任务中心核对。",
                    precheck = precheck,
                )
            }
            is ApiError.Protocol -> {
                locked = true
                PackSyncState.UnknownResult(
                    message = "响应解析失败（${error.message}），结果未知；禁止自动重试，请到任务中心核对。",
                    precheck = precheck,
                )
            }
            is ApiError.InvalidRequest -> {
                locked = true
                PackSyncState.UnknownResult(
                    message = "请求状态不确定（${error.message}），已锁定禁止重复提交，请到任务中心核对。",
                    precheck = precheck,
                )
            }
        }

    private fun simpleFailure(error: ApiError, prefix: String): PackSyncState = when (error) {
        is ApiError.Unauthorized -> PackSyncState.Unauthorized("401 未授权：${error.message}")
        else -> PackSyncState.Failed("$prefix：${error.userMessage()}")
    }
}
