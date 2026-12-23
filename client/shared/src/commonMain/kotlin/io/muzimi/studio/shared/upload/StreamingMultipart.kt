package io.muzimi.studio.shared.upload

import io.ktor.http.ContentType
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.*
import kotlin.random.Random

internal fun newMultipartBoundary(): String {
    val a = Random.nextLong().toULong().toString(16)
    val b = Random.nextLong().toULong().toString(16)
    return "muzimi-$a$b"
}

internal fun multipartHeaderValue(value: String): String = buildString {
    for (ch in value) {
        when {
            ch == '"' -> append("%22")
            ch == '\\' -> append('_')
            ch.code < 0x20 || ch.code == 0x7f -> Unit
            else -> append(ch)
        }
    }
}

/**
 * Streams multipart/form-data directly from each [UploadFile] in 64 KiB chunks.
 * File contents are never buffered whole in memory. Content-Length is only sent when
 * every picked file has a known size; otherwise the request uses chunked transfer encoding.
 */
class StreamingMultipartContent(
    private val boundary: String,
    private val fields: List<Pair<String, String>>,
    private val files: List<UploadFile>,
    private val onProgress: (sentBytes: Long, totalBytes: Long?) -> Unit = { _, _ -> },
) : OutgoingContent.WriteChannelContent() {

    private val fieldHeaders: List<ByteArray> = fields.map { (name, _) ->
        ("--$boundary\r\nContent-Disposition: form-data; name=\"${multipartHeaderValue(name)}\"\r\n\r\n")
            .encodeToByteArray()
    }
    private val fieldValues: List<ByteArray> = fields.map { (_, value) -> value.encodeToByteArray() }
    private val fileHeaders: List<ByteArray> = files.map { file ->
        buildString {
            append("--").append(boundary).append("\r\n")
            append("Content-Disposition: form-data; name=\"files\"; filename=\"")
            append(multipartHeaderValue(uploadDisplayName(file.name))).append("\"\r\n")
            append("Content-Type: ").append(uploadContentType(file.name)).append("\r\n\r\n")
        }.encodeToByteArray()
    }
    private val separator = "\r\n".encodeToByteArray()
    private val closing = "--$boundary--\r\n".encodeToByteArray()

    private val knownTotalBytes: Long? = run {
        var total = closing.size.toLong()
        for (index in fields.indices) {
            total += fieldHeaders[index].size + fieldValues[index].size + separator.size
        }
        for (index in files.indices) {
            val size = files[index].sizeBytes ?: return@run null
            if (size < 0L) return@run null
            total += fileHeaders[index].size + size + separator.size
        }
        total
    }

    override val contentType: ContentType =
        ContentType.parse("multipart/form-data; boundary=$boundary")

    override val contentLength: Long? = knownTotalBytes

    override suspend fun writeTo(channel: ByteWriteChannel) {
        var sent = 0L
        val total = knownTotalBytes
        onProgress(0L, total)

        suspend fun writeBytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
            if (length <= 0) return
            channel.writeFully(bytes, offset, length)
            sent += length
            onProgress(sent, total)
        }

        for (index in fields.indices) {
            writeBytes(fieldHeaders[index])
            writeBytes(fieldValues[index])
            writeBytes(separator)
        }

        val buffer = ByteArray(CHUNK_BYTES)
        for (index in files.indices) {
            val file = files[index]
            writeBytes(fileHeaders[index])
            var fileBytes = 0L
            val stream = try {
                file.open()
            } catch (e: Exception) {
                throw UploadInputException("无法读取文件：${uploadDisplayName(file.name)}")
            }
            try {
                while (true) {
                    val read = try {
                        stream.read(buffer, 0, buffer.size)
                    } catch (e: Exception) {
                        throw UploadInputException("读取文件失败：${uploadDisplayName(file.name)}")
                    }
                    if (read < 0) break
                    if (read == 0) continue
                    if (read > buffer.size) {
                        throw UploadInputException("文件流返回无效长度：${uploadDisplayName(file.name)}")
                    }
                    fileBytes += read
                    if (fileBytes > MAX_UPLOAD_FILE_BYTES) {
                        throw UploadLimitExceededException("文件超过 50 MiB：${uploadDisplayName(file.name)}")
                    }
                    writeBytes(buffer, 0, read)
                }
            } finally {
                runCatching { stream.close() }
            }
            if (fileBytes == 0L) {
                throw UploadInputException("文件为空：${uploadDisplayName(file.name)}")
            }
            writeBytes(separator)
        }
        writeBytes(closing)
    }

    private companion object {
        const val CHUNK_BYTES = 64 * 1024
    }
}
