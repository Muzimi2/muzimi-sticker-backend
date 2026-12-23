package io.muzimi.studio.shared.pipeline

import io.muzimi.studio.shared.api.generated.JobAcceptedResponse
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.PipelineClient
import io.muzimi.studio.shared.net.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class PipelineUiState(
    val busyStage: PipelineStage? = null,
    val accepted: JobAcceptedResponse? = null,
    val error: String? = null,
)

sealed interface PipelineSubmitResult {
    data class Accepted(val job: JobAcceptedResponse) : PipelineSubmitResult
    data class Rejected(val error: ApiError) : PipelineSubmitResult
    data class Invalid(val message: String) : PipelineSubmitResult
    data object Busy : PipelineSubmitResult
    data object Stale : PipelineSubmitResult
}

/**
 * One explicit stage submission at a time. Forms are validated before any network call,
 * responses are guarded against profile switches, and no stage chains into another stage.
 */
class PipelineController {
    private val _state = MutableStateFlow(PipelineUiState())
    val state: StateFlow<PipelineUiState> = _state.asStateFlow()

    private var profileId: String? = null
    private var generation = 0L
    private var busyGeneration: Long? = null

    fun switchProfile(newProfileId: String?) {
        if (newProfileId == profileId) return
        generation += 1
        profileId = newProfileId
        busyGeneration = null
        _state.value = PipelineUiState()
    }

    fun clearNotice() {
        _state.update { it.copy(accepted = null, error = null) }
    }

    suspend fun submitCollect(form: CollectActionForm, client: PipelineClient): PipelineSubmitResult =
        run(PipelineStage.COLLECT, client, { form.validate() }) {
            client.collectAction(form.action, form.toRequest())
        }

    suspend fun submitConvert(form: ConvertForm, client: PipelineClient): PipelineSubmitResult =
        run(PipelineStage.CONVERT, client, { form.validate() }) {
            client.convert(form.toRequest())
        }

    suspend fun submitTag(form: TagForm, client: PipelineClient): PipelineSubmitResult =
        run(PipelineStage.TAG, client, { form.validate() }) {
            client.tag(form.toRequest())
        }

    suspend fun submitPackPlan(form: PackPlanForm, client: PipelineClient): PipelineSubmitResult =
        run(PipelineStage.PACK, client, { form.validate() }) {
            client.planPack(form.toRequest())
        }

    suspend fun submitDraftBuild(form: DraftBuildForm, client: PipelineClient): PipelineSubmitResult =
        run(PipelineStage.DRAFT, client, { form.validate() }) {
            client.buildDrafts(form.toRequest())
        }

    private suspend fun run(
        stage: PipelineStage,
        client: PipelineClient,
        validate: () -> String?,
        call: suspend () -> ApiResult<JobAcceptedResponse>,
    ): PipelineSubmitResult {
        if (client.profileId != profileId) return PipelineSubmitResult.Stale
        if (busyGeneration == generation) return PipelineSubmitResult.Busy
        validate()?.let { message ->
            _state.value = PipelineUiState(error = message)
            return PipelineSubmitResult.Invalid(message)
        }
        val myGeneration = generation
        busyGeneration = myGeneration
        _state.value = PipelineUiState(busyStage = stage)
        val result = try {
            call()
        } catch (e: CancellationException) {
            if (busyGeneration == myGeneration) busyGeneration = null
            if (myGeneration == generation) {
                _state.update { it.copy(busyStage = null) }
            }
            throw e
        } catch (e: Exception) {
            ApiResult.Failure(ApiError.Network("网络请求失败"))
        } finally {
            if (busyGeneration == myGeneration) busyGeneration = null
        }
        if (myGeneration != generation || client.profileId != profileId) return PipelineSubmitResult.Stale
        return when (result) {
            is ApiResult.Success -> {
                val job = result.value
                _state.update { it.copy(busyStage = null, accepted = job, error = null) }
                PipelineSubmitResult.Accepted(job)
            }
            is ApiResult.Failure -> {
                _state.update { it.copy(busyStage = null, error = result.error.userMessage()) }
                PipelineSubmitResult.Rejected(result.error)
            }
        }
    }
}
