package io.muzimi.studio.shared.profile

import androidx.compose.runtime.Composable

/**
 * Persistence boundary. Non-sensitive metadata JSON and encrypted secret records live in
 * separate locations; secret records are bound to both profile id and canonical base URL.
 */
interface ProfileStorage {
    suspend fun loadProfileJson(): String?
    suspend fun saveProfileJson(json: String)
    suspend fun loadSecret(profileId: String, canonicalUrl: String): String?
    suspend fun saveSecret(profileId: String, canonicalUrl: String, token: String)
    suspend fun deleteSecret(profileId: String, canonicalUrl: String)
}

@Composable
expect fun rememberPlatformProfileStorage(): ProfileStorage
