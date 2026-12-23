package io.muzimi.studio.shared.media

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Controlled local decode smoke test against the supervisor-provided fixed fixtures.
 * Requires FFmpeg (see docs/environment.md and client/README.md); reads the fixtures
 * only at test runtime and never copies or modifies them.
 */
class MediaDecodeSmokeTest {
    @Test
    fun fixedFixturesDecodeLocallyWithControlledLimits() {
        val fixtures = File(repositoryRoot(), "library/_inbox/muzimi-fixtures")
        val ffmpeg = findFfmpegExecutable()
            ?: error("未找到 ffmpeg：请安装 FFmpeg 或设置 MUZIMI_FFMPEG（见 docs/environment.md）")
        for (name in listOf("preview_grid.mp4", "sample.webm")) {
            val file = File(fixtures, name)
            assertTrue(file.isFile, "缺少固定夹具：${file.absolutePath}")
            assertTrue(file.length() <= MediaLimits.MAX_VIDEO_BYTES, "视频夹具超过大小上限：$name")
            val frames = smokeDecodeFfmpegFrames(file, ffmpeg, maxFrames = 2)
            assertTrue(frames > 0, "ffmpeg 未能从夹具解码出帧：$name")
        }
        val png = File(fixtures, "preview_grid.png")
        assertTrue(png.isFile, "缺少固定夹具：${png.absolutePath}")
        assertTrue(png.length() <= MediaLimits.MAX_IMAGE_BYTES, "PNG 夹具超过大小上限")
        val bytes = png.readBytes()
        assertTrue(smokeDecodeImage(bytes), "PNG 夹具解码失败")
    }

    private fun repositoryRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "docs/openapi.json").isFile && File(dir, "client").isDirectory) return dir
            dir = dir.parentFile
        }
        error("未找到仓库根目录")
    }
}
