package io.muzimi.studio.shared.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import io.muzimi.studio.shared.media.AndroidMediaPlayback
import io.muzimi.studio.shared.media.MediaError
import io.muzimi.studio.shared.media.MediaPlayerError
import io.muzimi.studio.shared.media.MediaResult
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.media.MediaTarget
import io.muzimi.studio.shared.media.userMessage

@Composable
actual fun PlatformVideoPlayer(
    session: MediaSession,
    mediaUrl: String,
    modifier: Modifier,
    onError: (MediaPlayerError) -> Unit,
) {
    val context = LocalContext.current
    val latestOnError = rememberUpdatedState(onError)
    val resolution = remember(session, mediaUrl) { session.resolve(mediaUrl) }
    val target = (resolution as? MediaResult.Success<*>)
        ?.let { (it as MediaResult.Success<MediaTarget>).value }

    if (target == null) {
        LaunchedEffect(session, mediaUrl, resolution) {
            val error = (resolution as? MediaResult.Failure)?.error
            latestOnError.value(
                MediaPlayerError(
                    unauthorized = error is MediaError.Unauthorized,
                    message = error?.userMessage() ?: "媒体地址无效",
                ),
            )
        }
        return
    }
    if (!target.kind.isVideo) {
        LaunchedEffect(session, mediaUrl, target) {
            latestOnError.value(MediaPlayerError(false, "不支持的媒体类型"))
        }
        return
    }

    val handle = remember(context, session, target.resolvedUrl) {
        runCatching { AndroidMediaPlayback.createPlayer(context, session, target.resolvedUrl) }.getOrNull()
    }
    if (handle == null) {
        LaunchedEffect(session, mediaUrl, target) {
            latestOnError.value(MediaPlayerError(false, "无法创建播放器"))
        }
        return
    }
    val listener = remember(handle) {
        object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                latestOnError.value(AndroidMediaPlayback.toPlayerError(error))
            }
        }
    }
    DisposableEffect(handle, listener) {
        handle.player.addListener(listener)
        handle.player.playerError?.let { error ->
            latestOnError.value(AndroidMediaPlayback.toPlayerError(error))
        }
        onDispose {
            handle.player.removeListener(listener)
            handle.release()
        }
    }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = false
                player = handle.player
            }
        },
        update = { view ->
            view.player = handle.player
        },
    )
}
