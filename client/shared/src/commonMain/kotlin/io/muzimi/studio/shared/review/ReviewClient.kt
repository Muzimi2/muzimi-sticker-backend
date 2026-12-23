package io.muzimi.studio.shared.review

import io.muzimi.studio.shared.api.generated.DraftAIReviseResponse
import io.muzimi.studio.shared.api.generated.DraftCopyUpdateResponse
import io.muzimi.studio.shared.api.generated.DraftDetailResponse
import io.muzimi.studio.shared.api.generated.DraftListResponse
import io.muzimi.studio.shared.api.generated.DraftPublishRequest
import io.muzimi.studio.shared.api.generated.DraftPublishResponse
import io.muzimi.studio.shared.api.generated.DraftRebuildPreviewRequest
import io.muzimi.studio.shared.api.generated.DraftRejectResponse
import io.muzimi.studio.shared.api.generated.DraftSubmitResponse
import io.muzimi.studio.shared.api.generated.DraftTemplatePreviewRequest
import io.muzimi.studio.shared.api.generated.DraftTemplatePreviewResponse
import io.muzimi.studio.shared.api.generated.JobAcceptedResponse
import io.muzimi.studio.shared.api.generated.PackDetailResponse
import io.muzimi.studio.shared.api.generated.ReviewEventListResponse
import io.muzimi.studio.shared.api.generated.RevisionListResponse
import io.muzimi.studio.shared.api.generated.RevisionRestoreResponse
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.DraftQuery

@Suppress("UNCHECKED_CAST")
fun <T> ApiResult<T>.successValueOrNull(): T? = when (this) {
    is ApiResult.Success<*> -> value as T
    is ApiResult.Failure -> null
}

fun ApiResult<*>.failureOrNull(): ApiResult.Failure? = this as? ApiResult.Failure

fun ApiResult<*>.apiErrorOrNull(): ApiError? = failureOrNull()?.error

/**
 * Profile-bound review transport. Implementations must reject calls after the active server
 * profile has changed, so late responses from an old server can never touch the new session.
 */
interface ReviewClient {
    val profileId: String

    suspend fun listDrafts(query: DraftQuery): ApiResult<DraftListResponse>
    suspend fun getDraft(draftKey: String): ApiResult<DraftDetailResponse>

    suspend fun submitDraft(draftKey: String, note: String = ""): ApiResult<DraftSubmitResponse>

    suspend fun rejectDraft(
        draftKey: String,
        feedback: String,
        scope: String,
        autoRevise: Boolean = false,
    ): ApiResult<DraftRejectResponse>

    suspend fun updateDraftCopy(
        draftKey: String,
        telegramHtml: String,
        note: String = "",
    ): ApiResult<DraftCopyUpdateResponse>

    suspend fun reviseDraftCopy(
        draftKey: String,
        feedback: String,
        provider: String? = null,
        model: String? = null,
    ): ApiResult<DraftAIReviseResponse>

    suspend fun rebuildDraftPreview(
        draftKey: String,
        request: DraftRebuildPreviewRequest,
    ): ApiResult<JobAcceptedResponse>

    suspend fun listDraftRevisions(draftKey: String): ApiResult<RevisionListResponse>

    suspend fun restoreDraftRevision(
        draftKey: String,
        revisionId: Int,
    ): ApiResult<RevisionRestoreResponse>

    suspend fun getPackDetail(packId: String): ApiResult<PackDetailResponse>

    suspend fun publishDraft(
        draftKey: String,
        request: DraftPublishRequest,
    ): ApiResult<DraftPublishResponse>

    suspend fun previewDraftTemplate(
        draftKey: String,
        request: DraftTemplatePreviewRequest,
    ): ApiResult<DraftTemplatePreviewResponse>

    suspend fun listDraftEvents(draftKey: String): ApiResult<ReviewEventListResponse>
}
