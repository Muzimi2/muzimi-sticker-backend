package io.muzimi.studio.shared.upload

const val MAX_UPLOAD_FILE_BYTES: Long = 50L * 1024L * 1024L

val ALLOWED_UPLOAD_EXTENSIONS: Set<String> = setOf(
    "gif", "webp", "png", "jpg", "jpeg", "apng", "zip",
)

fun uploadDisplayName(raw: String): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\')
    return buildString {
        for (ch in base) {
            if (ch.code >= 0x20 && ch.code != 0x7f) append(ch)
        }
    }.trim().ifBlank { "upload" }
}

fun uploadExtension(name: String): String? =
    uploadDisplayName(name).substringAfterLast('.', "").lowercase().takeIf { it.isNotEmpty() }

fun validateUploadFile(file: UploadFile, limitBytes: Long = MAX_UPLOAD_FILE_BYTES): String? {
    val name = uploadDisplayName(file.name)
    val ext = uploadExtension(name) ?: return "文件缺少扩展名：$name"
    if (ext !in ALLOWED_UPLOAD_EXTENSIONS) return "不支持的文件类型（.$ext）：$name"
    val size = file.sizeBytes
    if (size != null) {
        if (size == 0L) return "文件为空：$name"
        if (size < 0L) return "文件大小无效：$name"
        if (size > limitBytes) return "文件超过 50 MiB：$name"
    }
    return null
}

fun validateUploadFiles(files: List<UploadFile>, limitBytes: Long = MAX_UPLOAD_FILE_BYTES): String? {
    if (files.isEmpty()) return "请至少选择一个 GIF、图片或 ZIP 文件"
    for (file in files) {
        validateUploadFile(file, limitBytes)?.let { return it }
    }
    return null
}

fun uploadContentType(name: String): String = when (uploadExtension(name)) {
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "apng" -> "image/apng"
    "zip" -> "application/zip"
    else -> "application/octet-stream"
}

fun formatByteCount(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> {
        val tenths = (bytes * 10L) / (1024L * 1024L)
        "${tenths / 10}.${tenths % 10} MiB"
    }
    bytes >= 1024L -> "${bytes / 1024L} KiB"
    else -> "$bytes B"
}
