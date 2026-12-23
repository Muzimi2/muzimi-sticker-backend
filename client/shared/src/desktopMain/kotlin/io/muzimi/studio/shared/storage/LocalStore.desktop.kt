package io.muzimi.studio.shared.storage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

@Composable
actual fun rememberLocalStore(): LocalStore = remember { DesktopLocalStore(defaultStoreFile()) }

internal fun defaultStoreFile(): File {
    val appData = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }
    val root = if (appData != null) File(appData, "Muzimi2Studio") else File(System.getProperty("user.home"), ".muzimi2-studio")
    return File(root, "local_store.json")
}

/** Plain JSON map for non-sensitive preferences and resumable transfer metadata. */
internal class DesktopLocalStore(private val file: File) : LocalStore {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    private fun readMap(): MutableMap<String, String> {
        if (!file.isFile) return linkedMapOf()
        return runCatching {
            val element = json.parseToJsonElement(file.readText(Charsets.UTF_8))
            val obj = element as? kotlinx.serialization.json.JsonObject ?: return linkedMapOf()
            obj.entries.associate { (k, v) -> k to ((v as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "") }
                .toMutableMap()
        }.getOrElse { linkedMapOf() }
    }

    private fun writeMap(values: Map<String, String>) {
        file.parentFile?.mkdirs()
        val obj = kotlinx.serialization.json.JsonObject(values.mapValues { (_, v) -> kotlinx.serialization.json.JsonPrimitive(v) })
        file.writeText(json.encodeToString(JsonElement.serializer(), obj), Charsets.UTF_8)
    }

    override suspend fun getString(key: String): String? = withContext(Dispatchers.IO) {
        mutex.withLock { readMap()[key] }
    }

    override suspend fun putString(key: String, value: String) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val map = readMap()
                map[key] = value
                writeMap(map)
            }
        }
    }

    override suspend fun remove(key: String) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val map = readMap()
                if (map.remove(key) != null) writeMap(map)
            }
        }
    }
}
