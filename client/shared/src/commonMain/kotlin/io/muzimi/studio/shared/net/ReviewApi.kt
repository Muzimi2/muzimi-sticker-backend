package io.muzimi.studio.shared.net

import io.muzimi.studio.shared.api.generated.DraftAIReviseResponse
import io.muzimi.studio.shared.api.generated.DraftCopyUpdateResponse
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

/** Write and audit operations used by the review/revision workflow. */
interface ReviewApi {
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

    /** Always sends `apply=false`; confirmation writes only through PUT copy. */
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

    suspend fun publishDraft(
        draftKey: String,
        request: DraftPublishRequest,
    ): ApiResult<DraftPublishResponse>

    /** Read-only server-locked template preview; never saves or publishes. */
    suspend fun previewDraftTemplate(
        draftKey: String,
        request: DraftTemplatePreviewRequest,
    ): ApiResult<DraftTemplatePreviewResponse>

    suspend fun listDraftEvents(draftKey: String): ApiResult<ReviewEventListResponse>
}

/** Read-only pack detail lookup used to choose real sticker keys for preview rebuilds. */
interface PackReadApi {
    suspend fun getPackDetail(packId: String): ApiResult<PackDetailResponse>
}
