package io.muzimi.studio.shared.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.media.MediaError
import io.muzimi.studio.shared.media.MediaLimits
import io.muzimi.studio.shared.media.MediaResult
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.media.decodePlatformImage
import io.muzimi.studio.shared.media.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface MediaImageState {
    data object Empty : MediaImageState
    data object Loading : MediaImageState
    data class Ready(val bitmap: ImageBitmap) : MediaImageState
    data class Failed(val error: MediaError) : MediaImageState
}

@Composable
fun rememberMediaImage(
    session: MediaSession?,
    rawUrl: String?,
    maxBytes: Long = MediaLimits.MAX_IMAGE_BYTES,
    reloadKey: Any? = null,
): MediaImageState {
    var state by remember(session, rawUrl, maxBytes, reloadKey) {
        mutableStateOf<MediaImageState>(if (rawUrl.isNullOrBlank() || session == null) MediaImageState.Empty else MediaImageState.Loading)
    }
    LaunchedEffect(session, rawUrl, maxBytes, reloadKey) {
        if (session == null || rawUrl.isNullOrBlank()) {
            state = MediaImageState.Empty
            return@LaunchedEffect
        }
        state = MediaImageState.Loading
        try {
            val loaded = session.loadBytes(rawUrl, maxBytes)
            if (loaded is MediaResult.Failure) {
                state = MediaImageState.Failed(loaded.error)
            } else {
                val bytes = (loaded as MediaResult.Success<ByteArray>).value
                val bitmap = withContext(Dispatchers.Default) { decodePlatformImage(bytes) }
                state = if (bitmap != null) {
                    MediaImageState.Ready(bitmap)
                } else {
                    MediaImageState.Failed(MediaError.Protocol("无法解码图片"))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state = MediaImageState.Failed(MediaError.Network("图片加载失败"))
        }
    }
    return state
}

/** Authenticated remote image with explicit loading/error states (never synthesizes sample art). */
@Composable
fun RemoteMediaImage(
    session: MediaSession?,
    rawUrl: String?,
    modifier: Modifier = Modifier,
    contentDescription: String? = "静态预览",
    showErrorText: Boolean = true,
    reloadKey: Any? = null,
) {
    val palette = studioPalette()
    val state = rememberMediaImage(session, rawUrl, reloadKey = reloadKey)
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(palette.previewCell),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            is MediaImageState.Ready -> {
                Image(
                    bitmap = state.bitmap,
                    contentDescription = contentDescription,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            is MediaImageState.Loading -> {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = palette.primary,
                )
            }
            is MediaImageState.Empty -> {
                if (showErrorText) {
                    Text(
                        text = "暂无静态预览",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textMuted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }
            is MediaImageState.Failed -> {
                if (showErrorText) {
                    Text(
                        text = state.error.userMessage(),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.error is MediaError.Unauthorized) palette.dangerContent else palette.textMuted,
                        textAlign = TextAlign.Center,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }
        }
    }
}
