package io.muzimi.studio.shared.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
actual fun rememberPlatformProfileStorage(): ProfileStorage {
    return remember { DesktopProfileStorage(defaultDesktopDataDir()) }
}

internal fun defaultDesktopDataDir(): File {
    val appData = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }
    return if (appData != null) {
        File(File(appData, "Muzimi2Studio"), "profiles")
    } else {
        File(File(System.getProperty("user.home"), ".muzimi2-studio"), "profiles")
    }
}

/**
 * Windows persistence: metadata JSON is a plain file; secrets are separate DPAPI-protected
 * blobs with per-profile+URL entropy, so changing the base URL never reuses old key material.
 */
internal class DesktopProfileStorage(private val dataDir: File) : ProfileStorage {
    private val profilesFile = File(dataDir, "profiles.json")
    private val secretsDir = File(dataDir, "secrets")

    override suspend fun loadProfileJson(): String? = withContext(Dispatchers.IO) {
        if (!profilesFile.isFile) null else profilesFile.readText(Charsets.UTF_8)
    }

    override suspend fun saveProfileJson(json: String) {
        withContext(Dispatchers.IO) {
            if (!dataDir.exists() && !dataDir.mkdirs()) {
                throw ProfileException("无法创建配置目录")
            }
            profilesFile.writeText(json, Charsets.UTF_8)
            Unit
        }
    }

    override suspend fun loadSecret(profileId: String, canonicalUrl: String): String? = withContext(Dispatchers.IO) {
        val file = secretFile(profileId, canonicalUrl)
        if (!file.isFile) return@withContext null
        runCatching {
            val plain = Crypt32Util.cryptUnprotectData(
                file.readBytes(),
                entropy(profileId, canonicalUrl),
                CRYPTPROTECT_UI_FORBIDDEN,
                null,
            )
            plain.decodeToString()
        }.getOrNull()
    }

    override suspend fun saveSecret(profileId: String, canonicalUrl: String, token: String) {
        withContext(Dispatchers.IO) {
            if (!secretsDir.exists() && !secretsDir.mkdirs()) {
                throw ProfileException("无法创建安全存储目录")
            }
            try {
                val protected = Crypt32Util.cryptProtectData(
                    token.toByteArray(Charsets.UTF_8),
                    entropy(profileId, canonicalUrl),
                    CRYPTPROTECT_UI_FORBIDDEN,
                    "",
                    null,
                )
                secretFile(profileId, canonicalUrl).writeBytes(protected)
            } catch (e: Exception) {
                throw ProfileException("无法安全保存令牌")
            }
            Unit
        }
    }

    override suspend fun deleteSecret(profileId: String, canonicalUrl: String) {
        withContext(Dispatchers.IO) {
            val file = secretFile(profileId, canonicalUrl)
            if (file.exists()) file.delete()
            Unit
        }
    }

    private fun secretFile(profileId: String, canonicalUrl: String): File =
        File(secretsDir, "secret_" + stableHashHex("muzimi-studio|$profileId|$canonicalUrl") + ".bin")

    private fun entropy(profileId: String, canonicalUrl: String): ByteArray =
        "muzimi-studio|$profileId|$canonicalUrl".toByteArray(Charsets.UTF_8)

    private companion object {
        /** WinCrypt CRYPTPROTECT_UI_FORBIDDEN: never show a DPAPI prompt. */
        const val CRYPTPROTECT_UI_FORBIDDEN = 0x1
    }
}
