package io.muzimi.studio.shared.net

import io.muzimi.studio.shared.api.generated.PackDetailResponse
import io.muzimi.studio.shared.api.generated.PackItemsPatchRequest
import io.muzimi.studio.shared.api.generated.PackItemsPatchResponse
import io.muzimi.studio.shared.api.generated.PackListResponse
import io.muzimi.studio.shared.api.generated.PackSyncRequest
import io.muzimi.studio.shared.api.generated.PackSyncResponse
import io.muzimi.studio.shared.api.generated.StickerListResponse
import io.muzimi.studio.shared.api.generated.StickerTagPatchRequest
import io.muzimi.studio.shared.api.generated.StickerTagPatchResponse

data class PackQuery(
    val artist: String? = null,
    val character: String? = null,
    val status: String? = null,
) {
    internal fun toQueryMap(): Map<String, String?> = linkedMapOf(
        "artist" to artist,
        "character" to character,
        "status" to status,
    ).filterValues { it != null }
}

data class PackCsvQuery(
    val artist: String? = null,
    val character: String? = null,
) {
    internal fun toQueryMap(): Map<String, String?> = linkedMapOf(
        "artist" to artist,
        "character" to character,
    ).filterValues { it != null }
}

data class StickerQuery(
    val artist: String? = null,
    val character: String? = null,
    val version: String? = null,
    val reviewed: Boolean? = null,
    val limit: Int? = null,
    val offset: Int? = null,
) {
    internal fun toQueryMap(): Map<String, String?> = linkedMapOf(
        "artist" to artist,
        "character" to character,
        "version" to version,
        "reviewed" to reviewed?.toString(),
        "limit" to limit?.toString(),
        "offset" to offset?.toString(),
    ).filterValues { it != null }
}

/** Contract A pack, sticker tag, sync, and CSV operations. */
interface PackApi : PackReadApi {
    suspend fun listPacks(query: PackQuery = PackQuery()): ApiResult<PackListResponse>
    override suspend fun getPackDetail(packId: String): ApiResult<PackDetailResponse>
    suspend fun patchPackItems(
        packId: String,
        request: PackItemsPatchRequest,
    ): ApiResult<PackItemsPatchResponse>
    suspend fun syncPack(
        packId: String,
        request: PackSyncRequest,
    ): ApiResult<PackSyncResponse>
    suspend fun downloadPackCsv(query: PackCsvQuery = PackCsvQuery()): ApiResult<String>
    suspend fun listStickers(query: StickerQuery = StickerQuery()): ApiResult<StickerListResponse>
    suspend fun patchStickerTags(
        itemKey: String,
        request: StickerTagPatchRequest,
    ): ApiResult<StickerTagPatchResponse>
}
