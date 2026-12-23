package io.muzimi.studio.shared.jobs

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.muzimi.studio.shared.profile.defaultDesktopDataDir
import io.muzimi.studio.shared.profile.stableHashHex
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
actual fun rememberJobEventIdStore(): JobEventIdStore {
    return remember { DesktopJobEventIdStore(defaultDesktopJobDataDir()) }
}

private fun defaultDesktopJobDataDir(): File {
    val base = defaultDesktopDataDir().parentFile
    return File(base, "job_cursors")
}

internal class DesktopJobEventIdStore(private val dataDir: File) : JobEventIdStore {
    override suspend fun load(serverKey: String, jobId: String): Long? = withContext(Dispatchers.IO) {
        val file = cursorFile(serverKey, jobId)
        if (!file.isFile) return@withContext null
        file.readText(Charsets.UTF_8).trim().toLongOrNull()?.takeIf { it >= 0 }
    }

    override suspend fun save(serverKey: String, jobId: String, eventId: Long) {
        withContext(Dispatchers.IO) {
            if (!dataDir.exists() && !dataDir.mkdirs()) {
                throw IllegalStateException("无法创建任务游标目录")
            }
            cursorFile(serverKey, jobId).writeText(eventId.toString(), Charsets.UTF_8)
        }
    }

    private fun cursorFile(serverKey: String, jobId: String): File {
        val key = stableHashHex("muzimi-studio-job|$serverKey|$jobId")
        return File(dataDir, "cursor_$key.txt")
    }
}
