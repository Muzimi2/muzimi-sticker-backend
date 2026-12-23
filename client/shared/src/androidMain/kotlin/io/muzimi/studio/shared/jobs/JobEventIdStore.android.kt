package io.muzimi.studio.shared.jobs

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.muzimi.studio.shared.profile.stableHashHex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
actual fun rememberJobEventIdStore(): JobEventIdStore {
    val context = LocalContext.current.applicationContext
    return remember(context) { AndroidJobEventIdStore(context) }
}

internal class AndroidJobEventIdStore(context: Context) : JobEventIdStore {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override suspend fun load(serverKey: String, jobId: String): Long? = withContext(Dispatchers.IO) {
        if (!prefs.contains(key(serverKey, jobId))) return@withContext null
        prefs.getLong(key(serverKey, jobId), -1L).takeIf { it >= 0 }
    }

    override suspend fun save(serverKey: String, jobId: String, eventId: Long) {
        withContext(Dispatchers.IO) {
            if (!prefs.edit().putLong(key(serverKey, jobId), eventId).commit()) {
                throw IllegalStateException("无法保存任务游标")
            }
        }
    }

    private fun key(serverKey: String, jobId: String): String =
        "cursor_" + stableHashHex("muzimi-studio-job|$serverKey|$jobId")

    private companion object {
        const val PREFS = "muzimi_job_cursors_v1"
    }
}
