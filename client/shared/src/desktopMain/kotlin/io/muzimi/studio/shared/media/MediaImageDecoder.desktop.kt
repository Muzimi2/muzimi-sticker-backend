package io.muzimi.studio.shared.media

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap

internal fun decodeDesktopImage(bytes: ByteArray): ImageBitmap? {
    if (bytes.isEmpty()) return null
    return runCatching {
        org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()
    }.getOrNull()
}

internal actual fun decodePlatformImage(bytes: ByteArray): ImageBitmap? = decodeDesktopImage(bytes)
