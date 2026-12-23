package io.muzimi.studio.shared.net

import io.muzimi.studio.shared.api.generated.CollectUploadResponse
import io.muzimi.studio.shared.api.generated.JobAcceptedResponse
import io.muzimi.studio.shared.api.generated.PipelineCollectRequest
import io.muzimi.studio.shared.api.generated.PipelineConvertRequest
import io.muzimi.studio.shared.api.generated.PipelineDraftBuildRequest
import io.muzimi.studio.shared.api.generated.PipelinePackPlanRequest
import io.muzimi.studio.shared.api.generated.PipelineTagRequest
import io.muzimi.studio.shared.pipeline.CollectAction
import io.muzimi.studio.shared.upload.UploadFile

/** Upload form fields defined by Contract A Body_upload_collect_files. */
data class CollectUploadRequest(
    val artist: String = "manual",
    val character: String = "general",
    val work: String = "custom",
    val workMinor: String = "uploads",
    val workMajor: String = "custom",
    val version: String = "",
    val collectionName: String? = null,
    val keepDuplicates: Boolean = false,
    val autoConvert: Boolean = false,
    val upscale: String = "none",
    val antiflicker: String = "none",
) {
    fun multipartFields(): List<Pair<String, String>> = buildList {
        if (collectionName != null) {
            add("collection_name" to collectionName)
        } else {
            add("artist" to artist)
            add("character" to character)
            add("work" to work)
            add("work_minor" to workMinor)
            add("work_major" to workMajor)
            add("version" to version)
        }
        add("keep_duplicates" to keepDuplicates.toString())
        add("auto_convert" to autoConvert.toString())
        add("upscale" to upscale)
        add("antiflicker" to antiflicker)
    }
}

/** Contract A Stage 1 upload plus Stage 1-4 async pipeline triggers. */
interface PipelineApi {
    suspend fun uploadCollect(
        files: List<UploadFile>,
        request: CollectUploadRequest,
        onProgress: (sentBytes: Long, totalBytes: Long?) -> Unit = { _, _ -> },
    ): ApiResult<CollectUploadResponse>

    suspend fun collectAction(
        action: CollectAction,
        request: PipelineCollectRequest,
    ): ApiResult<JobAcceptedResponse>

    suspend fun convert(request: PipelineConvertRequest): ApiResult<JobAcceptedResponse>
    suspend fun tag(request: PipelineTagRequest): ApiResult<JobAcceptedResponse>
    suspend fun planPack(request: PipelinePackPlanRequest): ApiResult<JobAcceptedResponse>
    suspend fun buildDrafts(request: PipelineDraftBuildRequest): ApiResult<JobAcceptedResponse>
}

/** Profile-bound pipeline transport; stale responses from a previous server are rejected. */
interface PipelineClient : PipelineApi {
    val profileId: String
}
