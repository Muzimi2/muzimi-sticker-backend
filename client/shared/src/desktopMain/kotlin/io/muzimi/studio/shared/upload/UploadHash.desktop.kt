package io.muzimi.studio.shared.upload

import java.security.MessageDigest

internal actual fun sha256Upload(file: UploadFile): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val stream = file.open()
    val buffer = ByteArray(64 * 1024)
    try {
        while (true) {
            val count = stream.read(buffer, 0, buffer.size)
            if (count < 0) break
            if (count > 0) digest.update(buffer, 0, count)
        }
    } finally {
        stream.close()
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
