package io.muzimi.studio.shared.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File

internal sealed class TempMediaDownload {
    data class Success(val file: File) : TempMediaDownload()
    data class Failure(val error: MediaError) : TempMediaDownload()
}

/**
 * Downloads authenticated bytes through [MediaSession] and stores them in a private temp file.
 * ffmpeg only ever receives this local path; no URL or token appears on its command line.
 */
internal suspend fun MediaSession.downloadToPrivateTempFile(
    rawUrl: String,
    maxBytes: Long,
): TempMediaDownload {
    val resolution = resolve(rawUrl)
    if (resolution is MediaResult.Failure) return TempMediaDownload.Failure(resolution.error)
    val target = (resolution as MediaResult.Success<MediaTarget>).value
    if (!target.kind.isVideo) {
        return TempMediaDownload.Failure(MediaError.InvalidUrl("不是视频媒体"))
    }
    val loaded = loadBytes(rawUrl, maxBytes)
    if (loaded is MediaResult.Failure) return TempMediaDownload.Failure(loaded.error)
    val bytes = (loaded as MediaResult.Success<ByteArray>).value
    return withContext(Dispatchers.IO) {
        val suffix = when (target.kind) {
            MediaKind.MP4 -> ".mp4"
            MediaKind.WEBM -> ".webm"
            else -> ".bin"
        }
        val file = try {
            File.createTempFile("muzimi-studio-media-", suffix)
        } catch (e: Exception) {
            return@withContext TempMediaDownload.Failure(MediaError.Network("无法创建私有临时文件"))
        }
        try {
            file.writeBytes(bytes)
            restrictPrivateFile(file)
            file.deleteOnExit()
            TempMediaDownload.Success(file)
        } catch (e: Exception) {
            runCatching { file.delete() }
            TempMediaDownload.Failure(MediaError.Network("无法写入私有临时文件"))
        }
    }
}

internal fun findFfmpegExecutable(): File? {
    val explicit = System.getenv("MUZIMI_FFMPEG")?.takeIf { it.isNotBlank() }
    if (explicit != null) {
        val file = File(explicit)
        if (file.isFile) return file
    }
    val exeName = if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) {
        "ffmpeg.exe"
    } else {
        "ffmpeg"
    }
    val path = System.getenv("PATH").orEmpty()
    for (dir in path.split(File.pathSeparator)) {
        if (dir.isBlank()) continue
        val candidate = File(dir, exeName)
        if (candidate.isFile) return candidate
    }
    val localAppData = System.getenv("LOCALAPPDATA")
    if (!localAppData.isNullOrBlank()) {
        val candidate = File(localAppData, "Microsoft/WinGet/Links/$exeName")
        if (candidate.isFile) return candidate
    }
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    repeat(4) {
        val current = dir ?: return@repeat
        val candidate = File(current, "tools/ffmpeg/bin/$exeName")
        if (candidate.isFile) return candidate
        dir = current.parentFile
    }
    return null
}

/** Streams MJPEG frames from ffmpeg stdout; bounded by caller-provided fps/size and maxFrames. */
internal class FfmpegFrameSource(
    private val input: File,
    private val executable: File,
    private val fps: Int,
    private val width: Int,
    private val height: Int,
    private val loop: Boolean,
    private val maxFrames: Int? = null,
) {
    private var process: Process? = null
    private var errorThread: Thread? = null
    private var stream: BufferedInputStream? = null
    private val errorBuffer = StringBuilder()

    fun start() {
        val command = buildList {
            add(executable.absolutePath)
            addAll(listOf("-hide_banner", "-loglevel", "error", "-nostdin"))
            if (loop) addAll(listOf("-stream_loop", "-1"))
            addAll(listOf("-i", input.absolutePath))
            if (maxFrames != null) addAll(listOf("-frames:v", maxFrames.toString()))
            addAll(
                listOf(
                    "-an",
                    "-vf",
                    "fps=$fps,scale=$width:$height:force_original_aspect_ratio=decrease," +
                        "pad=$width:$height:(ow-iw)/2:(oh-ih)/2",
                    "-f",
                    "image2pipe",
                    "-vcodec",
                    "mjpeg",
                    "-q:v",
                    "6",
                    "pipe:1",
                ),
            )
        }
        val started = ProcessBuilder(command).redirectErrorStream(false).start()
        process = started
        runCatching { started.outputStream.close() }
        val errThread = Thread {
            runCatching {
                started.errorStream.bufferedReader().use { reader ->
                    val buf = CharArray(512)
                    while (true) {
                        val read = reader.read(buf)
                        if (read < 0) break
                        synchronized(errorBuffer) {
                            if (errorBuffer.length < 2048) {
                                errorBuffer.append(buf, 0, minOf(read, 2048 - errorBuffer.length))
                            }
                        }
                    }
                }
            }
        }
        errThread.isDaemon = true
        errThread.name = "muzimi-ffmpeg-stderr"
        errorThread = errThread
        errThread.start()
        stream = BufferedInputStream(started.inputStream, 64 * 1024)
    }

    fun readFrame(): ByteArray? {
        val inputStream = stream ?: return null
        val output = ByteArrayOutputStream()
        var previous = -1
        while (true) {
            val value = inputStream.read()
            if (value < 0) return null
            if (previous == 0xFF && value == 0xD8) {
                output.write(0xFF)
                output.write(0xD8)
                break
            }
            previous = value
        }
        previous = -1
        while (true) {
            val value = inputStream.read()
            if (value < 0) return null
            output.write(value)
            if (previous == 0xFF && value == 0xD9) return output.toByteArray()
            previous = value
        }
    }

    fun errorSummary(): String = synchronized(errorBuffer) {
        errorBuffer.toString().trim().take(500)
    }

    fun close() {
        runCatching { stream?.close() }
        val current = process
        if (current != null) {
            runCatching { current.destroy() }
            if (current.isAlive) runCatching { current.destroyForcibly() }
            runCatching { current.inputStream.close() }
            runCatching { current.errorStream.close() }
            runCatching { current.outputStream.close() }
        }
        runCatching { errorThread?.join(300) }
        stream = null
        process = null
    }
}

private fun restrictPrivateFile(file: File) {
    runCatching {
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
    }
}

internal fun smokeDecodeFfmpegFrames(
    input: File,
    executable: File,
    maxFrames: Int = 2,
): Int {
    val source = FfmpegFrameSource(
        input = input,
        executable = executable,
        fps = MediaLimits.DESKTOP_MAX_FPS,
        width = MediaLimits.DESKTOP_FRAME_WIDTH,
        height = MediaLimits.DESKTOP_FRAME_HEIGHT,
        loop = false,
        maxFrames = maxFrames,
    )
    return try {
        source.start()
        var decoded = 0
        while (decoded < maxFrames) {
            val frame = source.readFrame() ?: break
            if (decodeDesktopImage(frame) != null) decoded += 1
        }
        decoded
    } finally {
        source.close()
    }
}

internal fun smokeDecodeImage(bytes: ByteArray): Boolean = decodeDesktopImage(bytes) != null
