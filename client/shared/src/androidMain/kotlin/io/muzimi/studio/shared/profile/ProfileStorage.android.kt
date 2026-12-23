package io.muzimi.studio.shared.profile

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
actual fun rememberPlatformProfileStorage(): ProfileStorage {
    val context = LocalContext.current.applicationContext
    return remember(context) { AndroidProfileStorage(context) }
}

/**
 * Android persistence: metadata lives in one SharedPreferences file, ciphertext in another,
 * and the AES-GCM key is isolated in Android Keystore under an alias bound to profile + URL.
 */
internal class AndroidProfileStorage(context: Context) : ProfileStorage {
    private val metadata = context.getSharedPreferences(PREFS_METADATA, Context.MODE_PRIVATE)
    private val secrets = context.getSharedPreferences(PREFS_SECRETS, Context.MODE_PRIVATE)

    override suspend fun loadProfileJson(): String? = withContext(Dispatchers.IO) {
        metadata.getString(KEY_PROFILES, null)
    }

    override suspend fun saveProfileJson(json: String) {
        withContext(Dispatchers.IO) {
            if (!metadata.edit().putString(KEY_PROFILES, json).commit()) {
                throw ProfileException("无法保存连接档案")
            }
            Unit
        }
    }

    override suspend fun loadSecret(profileId: String, canonicalUrl: String): String? = withContext(Dispatchers.IO) {
        val binding = binding(profileId, canonicalUrl)
        val stored = secrets.getString(secretKey(binding), null) ?: return@withContext null
        runCatching {
            val combined = Base64.decode(stored, Base64.NO_WRAP)
            if (combined.size <= IV_LENGTH) return@runCatching null
            val keyStore = loadKeyStore()
            val alias = alias(binding)
            val key = keyStore.getKey(alias, null) as? SecretKey ?: return@runCatching null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, combined.copyOfRange(0, IV_LENGTH)))
            cipher.updateAAD(binding.toByteArray(Charsets.UTF_8))
            val plain = cipher.doFinal(combined.copyOfRange(IV_LENGTH, combined.size))
            plain.decodeToString()
        }.getOrNull()
    }

    override suspend fun saveSecret(profileId: String, canonicalUrl: String, token: String) {
        withContext(Dispatchers.IO) {
            val binding = binding(profileId, canonicalUrl)
            try {
                val key = getOrCreateKey(alias(binding))
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, key)
                cipher.updateAAD(binding.toByteArray(Charsets.UTF_8))
                val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
                val iv = cipher.iv ?: throw ProfileException("无法安全保存令牌")
                val combined = iv + encrypted
                val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
                if (!secrets.edit().putString(secretKey(binding), encoded).commit()) {
                    throw ProfileException("无法保存安全令牌")
                }
            } catch (e: ProfileException) {
                throw e
            } catch (e: Exception) {
                throw ProfileException("无法安全保存令牌")
            }
            Unit
        }
    }

    override suspend fun deleteSecret(profileId: String, canonicalUrl: String) {
        withContext(Dispatchers.IO) {
            val binding = binding(profileId, canonicalUrl)
            secrets.edit().remove(secretKey(binding)).commit()
            runCatching {
                val keyStore = loadKeyStore()
                val alias = alias(binding)
                if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
            }
            Unit
        }
    }

    private fun binding(profileId: String, canonicalUrl: String): String =
        "muzimi-studio|$profileId|$canonicalUrl"

    private fun alias(binding: String): String = "muzimi_secret_" + stableHashHex(binding)

    private fun secretKey(binding: String): String = "secret_" + stableHashHex(binding)

    private fun loadKeyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun getOrCreateKey(alias: String): SecretKey {
        val keyStore = loadKeyStore()
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val PREFS_METADATA = "muzimi_profiles_v1"
        const val PREFS_SECRETS = "muzimi_secrets_v1"
        const val KEY_PROFILES = "profiles_json"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
    }
}
