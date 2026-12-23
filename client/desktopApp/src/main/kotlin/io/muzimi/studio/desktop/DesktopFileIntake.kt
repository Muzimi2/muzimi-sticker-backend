package io.muzimi.studio.desktop

import io.muzimi.studio.shared.upload.SharedIntake
import io.muzimi.studio.shared.upload.UploadFile
import io.muzimi.studio.shared.upload.UploadStream
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.io.FileInputStream

private class FileUploadStream(private val input: FileInputStream) : UploadStream {
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = input.read(buffer, offset, length)
    override fun close() = input.close()
}

internal fun filesToUploads(files: List<File>): List<UploadFile> =
    files.filter { it.isFile }.map { file ->
        UploadFile(name = file.name, sizeBytes = file.length()) {
            FileUploadStream(FileInputStream(file))
        }
    }

internal fun submitFiles(files: List<File>) {
    val uploads = filesToUploads(files)
    if (uploads.isNotEmpty()) SharedIntake.submit(uploads)
}

internal fun clipboardFiles(): List<File> {
    val clipboard = runCatching { Toolkit.getDefaultToolkit().systemClipboard }.getOrNull() ?: return emptyList()
    if (!clipboard.isDataFlavorAvailable(DataFlavor.javaFileListFlavor)) return emptyList()
    @Suppress("UNCHECKED_CAST")
    val files = runCatching { clipboard.getData(DataFlavor.javaFileListFlavor) as? List<File> }.getOrNull()
    return files.orEmpty()
}

internal fun pasteClipboardIntoIntake(): Boolean {
    val files = clipboardFiles()
    if (files.isEmpty()) return false
    submitFiles(files)
    return true
}
