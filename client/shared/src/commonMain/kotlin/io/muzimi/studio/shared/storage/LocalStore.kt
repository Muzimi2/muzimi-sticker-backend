package io.muzimi.studio.shared.storage

import androidx.compose.runtime.Composable

/** Non-sensitive device-local key/value persistence (preferences, pending transfer queue). */
interface LocalStore {
    suspend fun getString(key: String): String?
    suspend fun putString(key: String, value: String)
    suspend fun remove(key: String)
}

@Composable
expect fun rememberLocalStore(): LocalStore
