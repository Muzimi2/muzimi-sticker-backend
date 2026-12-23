package io.muzimi.studio.shared.upload

import io.muzimi.studio.shared.api.generated.CollectUploadResponse
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.PipelineClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class UploadTransferState(
    val active: Boolean = false,
    val sentBytes: Long = 0L,
    val totalBytes: Long? = null,
) {
    val fraction: Float?
        get() {
            val total = totalBytes
            if (total == null || total <= 0L) return null
            return (sentBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        }
}

sealed interface UploadActionResult {
    data class Ingested(val response: CollectUploadResponse) : UploadActionResult
    data class Failed(val error: ApiError) : UploadActionResult
    data class Invalid(val message: String) : UploadActionResult
    data object Busy : UploadActionResult
    data object Stale : UploadActionResult
}

data class CollectUploadViewState(
    val transfer: UploadTransferState = UploadTransferState(),
    val outcome: UploadActionResult? = null,
)

/**
 * Owns one explicit upload attempt for the current server profile. HTTP 200 ingestion
 * results are kept separate from transfer progress, and a profile switch invalidates
 * in-flight progress/results. No retry or resumable upload is attempted.
 */
class CollectUploadController {
    private val _state = MutableStateFlow(CollectUploadViewState())
    val state: StateFlow<CollectUploadViewState> = _state.asStateFlow()

    private var profileId: String? = null
    private var generation = 0L
    private var busyGeneration: Long? = null

    fun switchProfile(newProfileId: String?) {
        if (newProfileId == profileId) return
        generation += 1
        profileId = newProfileId
        busyGeneration = null
        _state.value = CollectUploadViewState()
    }

    suspend fun upload(
        form: CollectUploadForm,
        files: List<UploadFile>,
        client: PipelineClient,
    ): UploadActionResult {
        if (client.profileId != profileId) return UploadActionResult.Stale
        if (busyGeneration == generation) return UploadActionResult.Busy
        form.validate()?.let { message ->
            _state.value = CollectUploadViewState(outcome = UploadActionResult.Invalid(message))
            return UploadActionResult.Invalid(message)
        }
        validateUploadFiles(files)?.let { message ->
            _state.value = CollectUploadViewState(outcome = UploadActionResult.Invalid(message))
            return UploadActionResult.Invalid(message)
        }
        val request = form.toRequest()
        val myGeneration = generation
        busyGeneration = myGeneration
        _state.value = CollectUploadViewState(transfer = UploadTransferState(active = true))
        val result = try {
            client.uploadCollect(files, request) { sent, total ->
                if (myGeneration == generation) {
                    _state.update { state ->
                        state.copy(
                            transfer = state.transfer.copy(
                                active = true,
                                sentBytes = sent,
                                totalBytes = total,
                            ),
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            if (busyGeneration == myGeneration) busyGeneration = null
            if (myGeneration == generation) {
                _state.update { it.copy(transfer = it.transfer.copy(active = false)) }
            }
            throw e
        } catch (e: Exception) {
            ApiResult.Failure(ApiError.Network("上传请求失败"))
        } finally {
            if (busyGeneration == myGeneration) busyGeneration = null
        }
        if (myGeneration != generation || client.profileId != profileId) return UploadActionResult.Stale
        val outcome = when (result) {
            is ApiResult.Success -> UploadActionResult.Ingested(result.value)
            is ApiResult.Failure -> UploadActionResult.Failed(result.error)
        }
        _state.update { state ->
            state.copy(
                transfer = state.transfer.copy(active = false),
                outcome = outcome,
            )
        }
        return outcome
    }
}
