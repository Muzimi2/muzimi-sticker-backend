package io.muzimi.studio.shared.net

import kotlinx.serialization.json.JsonObject

/** Raw authenticated resumable-transfer surface implemented by [MuzimiApiClient]. */
interface TransferApi {
    suspend fun createTransfer(request: JsonObject): ApiResult<JsonObject>
    suspend fun getTransfer(transferId: String): ApiResult<JsonObject>
    suspend fun putTransferChunk(
        transferId: String,
        index: Int,
        offset: Long,
        bytes: ByteArray,
    ): ApiResult<JsonObject>
    suspend fun completeTransfer(transferId: String): ApiResult<JsonObject>
    suspend fun deleteTransfer(transferId: String): ApiResult<Unit>
}

/** Profile-bound transfer client; stale responses after a profile switch are rejected. */
interface TransferClient {
    val profileId: String
    suspend fun createTransfer(request: JsonObject): ApiResult<JsonObject>
    suspend fun getTransfer(transferId: String): ApiResult<JsonObject>
    suspend fun putTransferChunk(
        transferId: String,
        index: Int,
        offset: Long,
        bytes: ByteArray,
    ): ApiResult<JsonObject>
    suspend fun completeTransfer(transferId: String): ApiResult<JsonObject>
    suspend fun deleteTransfer(transferId: String): ApiResult<Unit>
}
