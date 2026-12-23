package io.muzimi.studio.shared.upload

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import java.awt.FileDialog
import java.awt.Frame
import java.io.FileInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class FileUploadStream(private val input: FileInputStream) : UploadStream {
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        input.read(buffer, offset, length)

    override fun close() {
        input.close()
    }
}

private class DesktopUploadPicker : UploadPicker {
    override suspend fun pickGallery(): UploadPickResult = pickDocuments()

    override suspend fun pickDocuments(): UploadPickResult = withContext(Dispatchers.IO) {
        val dialog = FileDialog(null as Frame?, "选择 GIF、图片或 ZIP（可多选）", FileDialog.LOAD)
        dialog.isMultipleMode = true
        dialog.isVisible = true
        val selected = dialog.files?.toList().orEmpty()
        dialog.dispose()
        val files = selected.filter { it.isFile }
        if (files.isEmpty()) return@withContext UploadPickResult.Cancelled
        val uploads = files.map { file ->
            UploadFile(name = file.name, sizeBytes = file.length()) {
                FileUploadStream(FileInputStream(file))
            }
        }
        UploadPickResult.Picked(uploads)
    }
}

@Composable
actual fun rememberUploadPicker(): UploadPicker = remember { DesktopUploadPicker() }
