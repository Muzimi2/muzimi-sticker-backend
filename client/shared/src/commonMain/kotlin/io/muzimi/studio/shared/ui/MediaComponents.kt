package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.media.MediaError
import io.muzimi.studio.shared.media.MediaPlayerError
import io.muzimi.studio.shared.media.MediaResult
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.media.MediaTarget
import io.muzimi.studio.shared.media.userMessage
import io.muzimi.studio.shared.review.ReviewDraft
import io.muzimi.studio.shared.review.key

/**
 * Display-only draft static thumbnail URL. Only `/api/v1/media/drafts/.../preview_grid.png`
 * receives an optional `thumb` parameter, and the original URL is never mutated.
 */
internal fun draftStaticThumbUrl(rawUrl: String?, thumbPx: Int): String? {
    if (rawUrl.isNullOrBlank() || thumbPx <= 0) return rawUrl
    val queryIndex = rawUrl.indexOf('?')
    val base = if (queryIndex >= 0) rawUrl.substring(0, queryIndex) else rawUrl
    val marker = "/api/v1/media/drafts/"
    val index = base.indexOf(marker)
    if (index < 0) return rawUrl
    val parts = base.substring(index + marker.length).split('/')
    if (parts.size != 2 || parts[1] != "preview_grid.png") return rawUrl
    val query = if (queryIndex >= 0) rawUrl.substring(queryIndex + 1) else ""
    if (query.split('&').any { it.startsWith("thumb=") }) return rawUrl
    val separator = if (queryIndex >= 0) "&" else "?"
    return "$rawUrl${separator}thumb=$thumbPx"
}

/** Sample mode keeps the local Canvas art; server mode always uses the real static_grid_url. */
@Composable
fun DraftThumbnail(
    draft: ReviewDraft,
    palette: StudioPalette,
    modifier: Modifier = Modifier,
    gap: Dp = 6.dp,
    corner: Dp = 14.dp,
    isServer: Boolean = false,
    session: MediaSession? = null,
    lowBandwidth: Boolean = false,
) {
    if (!isServer) {
        StickerGrid(draft = draft, palette = palette, modifier = modifier, gap = gap, corner = corner)
        return
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(corner))
            .background(palette.previewCell),
        contentAlignment = Alignment.Center,
    ) {
        if (session == null) {
            Text(
                text = "媒体会话不可用",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
                textAlign = TextAlign.Center,
            )
        } else {
            val staticUrl = draft.summary.mediaUrls.staticGridUrl
            val preferredUrl = if (lowBandwidth) draftStaticThumbUrl(staticUrl, 320) else staticUrl
            val displayUrl = remember(session, preferredUrl, staticUrl) {
                if (session == null || preferredUrl == staticUrl) {
                    preferredUrl
                } else if (session.resolve(preferredUrl) is MediaResult.Failure) {
                    staticUrl
                } else {
                    preferredUrl
                }
            }
            RemoteMediaImage(
                session = session,
                rawUrl = displayUrl,
                modifier = Modifier.fillMaxSize(),
                contentDescription = "静态预览缩略图",
            )
        }
    }
}

/** Real server media: muted looping MP4/WebM with automatic static fallback and manual toggle. */
@Composable
fun RemoteDraftMediaContent(
    draft: ReviewDraft,
    session: MediaSession,
    modifier: Modifier = Modifier,
    refreshKey: Any? = null,
    preferStatic: Boolean = false,
    lowBandwidth: Boolean = false,
) {
    val palette = studioPalette()
    val animatedRaw = draft.summary.mediaUrls.animatedGridUrl
    val staticRaw = draft.summary.mediaUrls.staticGridUrl
    val useThumbnails = lowBandwidth || preferStatic
    var showOriginal by remember(session, draft.key, staticRaw, refreshKey, useThumbnails) {
        mutableStateOf(false)
    }
    val animatedResolution = remember(session, animatedRaw, refreshKey) { session.resolve(animatedRaw) }
    val staticResolution = remember(session, staticRaw, refreshKey, useThumbnails, showOriginal) {
        val candidate = if (useThumbnails && !showOriginal) draftStaticThumbUrl(staticRaw, 640) else staticRaw
        val resolved = session.resolve(candidate)
        if (resolved is MediaResult.Failure && candidate != staticRaw) {
            session.resolve(staticRaw)
        } else {
            resolved
        }
    }
    val animatedTarget = (animatedResolution as? MediaResult.Success<*>)
        ?.let { (it as MediaResult.Success<MediaTarget>).value }
        ?.takeIf { it.kind.isVideo }
    val staticTarget = (staticResolution as? MediaResult.Success<*>)
        ?.let { (it as MediaResult.Success<MediaTarget>).value }
        ?.takeIf { it.kind.isImage }
    val animatedInvalid = (animatedResolution as? MediaResult.Failure)?.error
    val staticInvalid = (staticResolution as? MediaResult.Failure)?.error
    var showStatic by remember(session, draft.key, animatedRaw, staticRaw, refreshKey, preferStatic) {
        mutableStateOf(preferStatic)
    }
    var playbackError by remember(session, draft.key, animatedRaw, refreshKey) {
        mutableStateOf<MediaPlayerError?>(null)
    }
    val useStatic = showStatic || playbackError != null || animatedTarget == null
    val animatedFailureText = when {
        playbackError != null -> playbackError?.message
        animatedRaw != null && animatedTarget == null -> animatedInvalid?.userMessage() ?: "不支持的动态媒体"
        else -> null
    }
    val fallbackFailureText = when {
        animatedFailureText != null -> animatedFailureText
        staticRaw != null && staticTarget == null -> staticInvalid?.userMessage() ?: "不支持的静态媒体"
        else -> null
    }
    val errorIsUnauthorized = animatedInvalid is MediaError.Unauthorized ||
        playbackError?.unauthorized == true ||
        staticInvalid is MediaError.Unauthorized

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(244.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(palette.previewCell),
            contentAlignment = Alignment.Center,
        ) {
            when {
                !useStatic && animatedTarget != null -> {
                    key(refreshKey) {
                        PlatformVideoPlayer(
                            session = session,
                            mediaUrl = animatedTarget.resolvedUrl,
                            modifier = Modifier.fillMaxSize(),
                            onError = { playbackError = it },
                        )
                    }
                }
                staticTarget != null -> {
                    RemoteMediaImage(
                        session = session,
                        rawUrl = staticTarget.resolvedUrl,
                        modifier = Modifier.fillMaxSize(),
                        contentDescription = "草稿静态预览",
                        reloadKey = refreshKey,
                    )
                }
                else -> {
                    Text(
                        text = fallbackFailureText ?: "该草稿暂无可用预览",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (errorIsUnauthorized) palette.dangerContent else palette.textMuted,
                        textAlign = TextAlign.Center,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().height(60.dp).padding(8.dp),
                    )
                }
            }
        }
        if (staticTarget != null && fallbackFailureText != null) {
            Text(
                text = "已退回静图：$fallbackFailureText",
                style = MaterialTheme.typography.labelSmall,
                color = if (errorIsUnauthorized) palette.dangerContent else palette.warningContent,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val hasThumbAlternative = useThumbnails &&
            staticRaw != null &&
            draftStaticThumbUrl(staticRaw, 640) != staticRaw
        if ((animatedTarget != null && staticTarget != null) || hasThumbAlternative) {

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasThumbAlternative) {
                    TextButton(
                        onClick = { showOriginal = !showOriginal },
                        modifier = Modifier.testTag("media-original-toggle"),
                    ) {
                        Text(
                            text = if (showOriginal) "查看压缩静图" else "查看原图",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.primary,
                        )
                    }
                }
                if (animatedTarget != null && staticTarget != null) {
                    TextButton(
                        onClick = {
                            if (showStatic || playbackError != null) {
                                showStatic = false
                                playbackError = null
                            } else {
                                showStatic = true
                            }
                        },
                        modifier = Modifier.testTag("media-toggle"),
                    ) {
                        Text(
                            text = if (showStatic || playbackError != null) "播放动态" else "切换静图",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.primary,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Publication archive media is immutable and may be an MP4/WebM snapshot. Never hand it to
 * the image decoder: play it inline only when the media policy resolves a video target,
 * otherwise expose an explicit open-video action.
 */
@Composable
fun ArchivedPublicationVideo(
    session: MediaSession?,
    rawUrl: String,
    modifier: Modifier = Modifier,
    mediaType: String = "animated",
) {
    val palette = studioPalette()
    val uriHandler = LocalUriHandler.current
    val resolution = remember(session, rawUrl) { session?.resolve(rawUrl) }
    val target = (resolution as? MediaResult.Success<*>)
        ?.let { (it as MediaResult.Success<MediaTarget>).value }
    var playbackError by remember(session, rawUrl) { mutableStateOf<MediaPlayerError?>(null) }

    Surface(
        modifier = modifier.fillMaxWidth().testTag("publication-archived-video"),
        shape = RoundedCornerShape(18.dp),
        color = palette.surfaceSoft,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "发布时的动态视频（归档 ${mediaType.ifBlank { "animated" }}）",
                style = MaterialTheme.typography.labelLarge,
                color = palette.textPrimary,
            )
            Text(
                text = "归档视频不会按图片解码。",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
            )
            if (session != null && target != null && publicationMediaIsAnimated(mediaType) && playbackError == null) {
                key(rawUrl) {
                    PlatformArchivedVideoPlayer(
                        session = session,
                        mediaUrl = target.resolvedUrl,
                        modifier = Modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(14.dp)),
                        onError = { playbackError = it },
                    )
                }
            }
            playbackError?.let { error ->
                Text(
                    text = error.message,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (error.unauthorized) palette.dangerContent else palette.warningContent,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val openUrl = target?.resolvedUrl
            if (openUrl != null) {
                Text(
                    text = "打开视频",
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.successFill)
                        .clickable {
                            runCatching { uriHandler.openUri(openUrl) }
                        }
                        .testTag("publication-open-video")
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.successContent,
                )
            }
        }
    }
}
