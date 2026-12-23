package io.muzimi.studio.shared.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import io.muzimi.studio.shared.media.FfmpegFrameSource
import io.muzimi.studio.shared.media.MediaError
import io.muzimi.studio.shared.media.MediaLimits
import io.muzimi.studio.shared.media.MediaPlayerError
import io.muzimi.studio.shared.media.MediaResult
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.media.decodeDesktopImage
import io.muzimi.studio.shared.media.findFfmpegExecutable
import io.muzimi.studio.shared.media.userMessage
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

@Composable
actual fun PlatformArchivedVideoPlayer(
    session: MediaSession,
    mediaUrl: String,
    modifier: Modifier,
    onError: (MediaPlayerError) -> Unit,
) {
    val frameState = remember(session, mediaUrl) { mutableStateOf<ImageBitmap?>(null) }
    val latestOnError = rememberUpdatedState(onError)
    LaunchedEffect(session, mediaUrl) {
        var source: FfmpegFrameSource? = null
        var tempFile: File? = null
        var reported = false
        fun report(message: String, unauthorized: Boolean = false) {
            if (!reported) {
                reported = true
                latestOnError.value(MediaPlayerError(unauthorized, message))
            }
        }
        try {
            when (val loaded = session.fetchRange(mediaUrl, maxBytes = MediaLimits.MAX_VIDEO_BYTES)) {
                is MediaResult.Failure -> {
                    report(loaded.error.userMessage(), loaded.error is MediaError.Unauthorized)
                    return@LaunchedEffect
                }
                is MediaResult.Success -> {
                    tempFile = withContext(Dispatchers.IO) {
                        File.createTempFile("muzimi-archive-", ".mp4").apply {
                            writeBytes(loaded.value.bytes)
                            deleteOnExit()
                        }
                    }
                }
            }
            val file = tempFile ?: return@LaunchedEffect
            val executable = findFfmpegExecutable()
            if (executable == null) {
                report("Windows 端未找到 ffmpeg，请安装并加入 PATH")
                return@LaunchedEffect
            }
            val created = FfmpegFrameSource(
                input = file,
                executable = executable,
                fps = MediaLimits.DESKTOP_MAX_FPS,
                width = MediaLimits.DESKTOP_FRAME_WIDTH,
                height = MediaLimits.DESKTOP_FRAME_HEIGHT,
                loop = true,
            )
            source = created
            created.start()
            while (currentCoroutineContext().isActive) {
                val jpeg = withContext(Dispatchers.IO) { created.readFrame() } ?: break
                val bitmap = withContext(Dispatchers.Default) { decodeDesktopImage(jpeg) }
                if (bitmap != null) frameState.value = bitmap
            }
            if (currentCoroutineContext().isActive) {
                created.close()
                report(created.errorSummary().ifBlank { "ffmpeg 归档视频流已结束" })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            report("本地归档视频解码失败")
        } finally {
            source?.close()
            tempFile?.let { file -> runCatching { file.delete() } }
        }
    }
    val currentFrame = frameState.value
    if (currentFrame != null) {
        Image(
            bitmap = currentFrame,
            contentDescription = "归档动态视频",
            contentScale = ContentScale.Fit,
            modifier = modifier,
        )
    } else {
        Box(modifier = modifier)
    }
}
