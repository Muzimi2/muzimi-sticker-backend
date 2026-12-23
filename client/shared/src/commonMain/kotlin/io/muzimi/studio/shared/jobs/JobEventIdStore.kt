package io.muzimi.studio.shared.jobs

import androidx.compose.runtime.Composable

/** Non-sensitive replay cursor storage keyed by canonical server identity and job id. */
interface JobEventIdStore {
    suspend fun load(serverKey: String, jobId: String): Long?
    suspend fun save(serverKey: String, jobId: String, eventId: Long)
}

@Composable
expect fun rememberJobEventIdStore(): JobEventIdStore
