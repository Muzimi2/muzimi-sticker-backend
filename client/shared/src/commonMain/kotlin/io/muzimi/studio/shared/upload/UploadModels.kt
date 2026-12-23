package io.muzimi.studio.shared.upload

import androidx.compose.runtime.Composable

/** A streaming byte source owned by one multipart upload attempt. */
interface UploadStream {
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
    fun close()
}

/** A picked local file. Opening the stream is deferred until the multipart body is written. */
data class UploadFile(
    val name: String,
    val sizeBytes: Long?,
    val open: () -> UploadStream,
)

sealed interface UploadPickResult {
    data class Picked(val files: List<UploadFile>) : UploadPickResult
    data object Cancelled : UploadPickResult
    data class Failed(val message: String) : UploadPickResult
}

/** Platform picker: Android offers gallery and SAF documents; Windows uses a multi-select dialog. */
interface UploadPicker {
    suspend fun pickGallery(): UploadPickResult
    suspend fun pickDocuments(): UploadPickResult
}

@Composable
expect fun rememberUploadPicker(): UploadPicker

class UploadLimitExceededException(message: String) : Exception(message)
class UploadInputException(message: String) : Exception(message)
