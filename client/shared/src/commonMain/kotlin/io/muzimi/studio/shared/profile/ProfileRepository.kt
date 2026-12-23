package io.muzimi.studio.shared.profile

import io.muzimi.studio.shared.net.ApiBaseUrl
import io.muzimi.studio.shared.net.ApiConfigException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.random.Random

class ProfileRepository(
    private val storage: ProfileStorage,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    suspend fun list(): List<ApiProfile> {
        val raw = storage.loadProfileJson() ?: return emptyList()
        return runCatching { json.decodeFromString<List<ApiProfile>>(raw) }.getOrElse { emptyList() }
    }

    suspend fun create(
        name: String,
        baseUrl: String,
        allowLanHttp: Boolean,
        token: String?,
    ): ApiProfile = save(null, name, baseUrl, allowLanHttp, token, null, null, null)

    suspend fun update(
        id: String,
        name: String,
        baseUrl: String,
        allowLanHttp: Boolean,
        token: String?,
    ): ApiProfile = save(id, name, baseUrl, allowLanHttp, token, null, null, null)

    internal suspend fun save(
        editingId: String?,
        name: String,
        baseUrl: String,
        allowLanHttp: Boolean,
        token: String?,
        remoteUrl: String?,
        remoteToken: String?,
        verifiedInstanceId: String?,
    ): ApiProfile {
        val current = list()
        val previous = editingId?.let { id ->
            current.firstOrNull { it.id == id } ?: throw ProfileException("连接档案不存在")
        }
        val id = editingId ?: newId(current)
        val saved = try {
            val local = ApiBaseUrl.parse(baseUrl, allowLanHttp)
            val remote = local.remoteEndpoint(remoteUrl)
            if (remote != null && verifiedInstanceId.isNullOrBlank()) throw ProfileException("请先核实两个地址")
            ApiProfile(id, validateName(name), local.canonical, allowLanHttp, remote?.canonical, verifiedInstanceId)
        } catch (e: ApiConfigException) {
            throw ProfileException(e.message ?: "地址无效")
        }
        // Delete changed bindings before writing either replacement, including a role swap.
        if (previous != null) {
            if (previous.baseUrl != saved.baseUrl) storage.deleteSecret(id, previous.baseUrl)
            previous.remoteUrl?.takeIf { it != saved.remoteUrl }?.let { storage.deleteSecret(id, it) }
        }
        suspend fun store(url: String, oldUrl: String?, value: String?) {
            when {
                !value.isNullOrBlank() -> storage.saveSecret(id, url, value)
                value != null || oldUrl != url -> storage.deleteSecret(id, url)
            }
        }
        store(saved.baseUrl, previous?.baseUrl, token)
        saved.remoteUrl?.let { store(it, previous?.remoteUrl, remoteToken) }
        val updated = if (previous == null) current + saved else current.map { if (it.id == id) saved else it }
        storage.saveProfileJson(json.encodeToString(updated))
        return saved
    }

    suspend fun delete(id: String) {
        val current = list()
        val existing = current.firstOrNull { it.id == id } ?: return
        clearBindings(existing)
        storage.saveProfileJson(json.encodeToString(current.filterNot { it.id == id }))
    }

    suspend fun tokenFor(profile: ApiProfile): String? = storage.loadSecret(profile.id, profile.baseUrl)

    internal suspend fun remoteTokenFor(profile: ApiProfile): String? =
        profile.remoteUrl?.let { storage.loadSecret(profile.id, it) }

    suspend fun hasToken(profile: ApiProfile): Boolean =
        !tokenFor(profile).isNullOrBlank() || !remoteTokenFor(profile).isNullOrBlank()

    suspend fun clearToken(id: String): ApiProfile {
        val existing = list().firstOrNull { it.id == id } ?: throw ProfileException("连接档案不存在")
        clearBindings(existing)
        return existing
    }

    private suspend fun clearBindings(profile: ApiProfile) {
        storage.deleteSecret(profile.id, profile.baseUrl)
        profile.remoteUrl?.let { storage.deleteSecret(profile.id, it) }
    }

    suspend fun bindingChanged(previous: ApiProfile, updated: ApiProfile): Boolean =
        previous.baseUrl != updated.baseUrl || previous.remoteUrl != updated.remoteUrl

    private fun validateName(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) throw ProfileException("连接名称不能为空")
        if (trimmed.length > 80) throw ProfileException("连接名称过长")
        return trimmed
    }

    private fun newId(existing: List<ApiProfile>): String {
        val taken = existing.map { it.id }.toSet()
        while (true) {
            val bytes = Random.nextBytes(8)
            val id = bytes.joinToString("") { byte ->
                val value = byte.toInt() and 0xFF
                HEX[value shr 4].toString() + HEX[value and 0x0F]
            }
            if (id !in taken) return id
        }
    }

    private companion object {
        const val HEX = "0123456789abcdef"
    }
}
