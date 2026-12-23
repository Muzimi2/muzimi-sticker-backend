package io.muzimi.studio.shared.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.muzimi.studio.shared.media.MediaPlayerError
import io.muzimi.studio.shared.media.MediaSession

/**
 * Plays archived publication video snapshots through the normal authenticated
 * [MediaSession] request path (which validates the URL and attaches the token).
 * Only used for publication records whose server media_type is animated/video.
 */
@Composable
expect fun PlatformArchivedVideoPlayer(
    session: MediaSession,
    mediaUrl: String,
    modifier: Modifier,
    onError: (MediaPlayerError) -> Unit,
)
