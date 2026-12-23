package io.muzimi.studio.shared.media

import androidx.compose.ui.graphics.ImageBitmap

internal expect fun decodePlatformImage(bytes: ByteArray): ImageBitmap?
