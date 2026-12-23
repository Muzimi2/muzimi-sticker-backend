package io.muzimi.studio.shared.ui

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import io.muzimi.studio.shared.media.MediaLimits
import io.muzimi.studio.shared.media.MediaPlayerError
import io.muzimi.studio.shared.media.MediaResult
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.media.userMessage
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
actual fun PlatformArchivedVideoPlayer(
    session: MediaSession,
    mediaUrl: String,
    modifier: Modifier,
    onError: (MediaPlayerError) -> Unit,
) {
    val context = LocalContext.current
    val latestOnError = rememberUpdatedState(onError)
    var player by remember(session, mediaUrl) { mutableStateOf<ExoPlayer?>(null) }
    var tempFile by remember(session, mediaUrl) { mutableStateOf<File?>(null) }

    LaunchedEffect(session, mediaUrl) {
        when (val loaded = session.fetchRange(mediaUrl, maxBytes = MediaLimits.MAX_VIDEO_BYTES)) {
            is MediaResult.Failure -> {
                latestOnError.value(MediaPlayerError.from(loaded.error))
                return@LaunchedEffect
            }
            is MediaResult.Success -> {
                val file = File(context.cacheDir, "archive-${abs(mediaUrl.hashCode())}-${System.nanoTime()}.mp4")
                withContext(Dispatchers.IO) { file.writeBytes(loaded.value.bytes) }
                tempFile = file
                val exo = ExoPlayer.Builder(context).build().apply {
                    volume = 0f
                    repeatMode = Player.REPEAT_MODE_ONE
                    addListener(object : Player.Listener {
                        override fun onPlayerError(error: PlaybackException) {
                            latestOnError.value(MediaPlayerError(false, "归档视频播放失败"))
                        }
                    })
                }
                val dataSourceFactory = DefaultDataSource.Factory(context)
                val mediaSource = ProgressiveMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(MediaItem.fromUri(Uri.fromFile(file)))
                exo.setMediaSource(mediaSource)
                exo.prepare()
                exo.playWhenReady = true
                player = exo
            }
        }
    }

    DisposableEffect(session, mediaUrl) {
        onDispose {
            player?.release()
            player = null
            val file = tempFile
            tempFile = null
            if (file != null) {
                file.delete()
            }
        }
    }

    val current = player
    if (current != null) {
        AndroidView(
            modifier = modifier,
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    player = current
                }
            },
            update = { view -> view.player = current },
        )
    } else {
        Box(modifier = modifier)
    }
}
