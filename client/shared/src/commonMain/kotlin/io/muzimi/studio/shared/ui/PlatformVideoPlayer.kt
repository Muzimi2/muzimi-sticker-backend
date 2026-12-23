package io.muzimi.studio.shared.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.muzimi.studio.shared.media.MediaPlayerError
import io.muzimi.studio.shared.media.MediaSession

/**
 * Cross-platform muted, looping video surface.
 * Android renders with Media3 ExoPlayer + OkHttpDataSource in a PlayerView.
 * Desktop renders with an ffmpeg process fed from a private, authenticated temp download.
 */
@Composable
expect fun PlatformVideoPlayer(
    session: MediaSession,
    mediaUrl: String,
    modifier: Modifier,
    onError: (MediaPlayerError) -> Unit,
)
