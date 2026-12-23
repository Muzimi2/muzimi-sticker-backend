package io.muzimi.studio.shared.upload

import io.muzimi.studio.shared.api.generated.CollectUploadResponse
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiJson
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.TransferClient
import io.muzimi.studio.shared.net.userMessage
import io.muzimi.studio.shared.storage.LocalStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

const val MAX_TRANSFER_BATCH_BYTES: Long = 100L * 1024L * 1024L

@Serializable
data class PendingTransferFile(
    val name: String,
    val size: Long,
    val sha256: String,
)

@Serializable
data class PendingTransferEntry(
    val profileId: String,
    val transferId: String,
    val files: List<PendingTransferFile>,
    val optionsJson: String,
    val chunkBytes: Int,
    val offsets: List<Long>,
)

/** Persists resumable transfer ids and durable offsets per server profile. */
class PendingTransferStore(
    private val store: LocalStore,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private fun key(profileId: String): String = "pending_transfers_v1_$profileId"

    suspend fun load(profileId: String): List<PendingTransferEntry> {
        val raw = store.getString(key(profileId)) ?: return emptyList()
        return runCatching { json.decodeFromString<List<PendingTransferEntry>>(raw) }.getOrElse { emptyList() }
    }

    suspend fun save(profileId: String, entries: List<PendingTransferEntry>) {
        if (entries.isEmpty()) store.remove(key(profileId))
        else store.putString(key(profileId), json.encodeToString(entries))
    }

    suspend fun upsert(entry: PendingTransferEntry) {
        val current = load(entry.profileId).filterNot { it.transferId == entry.transferId }
        save(entry.profileId, listOf(entry) + current)
    }

    suspend fun remove(profileId: String, transferId: String) {
        val current = load(profileId)
        val next = current.filterNot { it.transferId == transferId }
        if (next.size != current.size) save(profileId, next)
    }
}

sealed interface ResumableUploadResult {
    data class Completed(
        val response: CollectUploadResponse,
        val resumed: Boolean,
    ) : ResumableUploadResult

    data class Paused(
        val entry: PendingTransferEntry,
        val message: String,
        val transferredBytes: Long,
        val totalBytes: Long?,
    ) : ResumableUploadResult

    data class Failed(val message: String, val error: ApiError? = null) : ResumableUploadResult

    data class Invalid(val message: String) : ResumableUploadResult
}

private data class PreparedUpload(
    val file: UploadFile,
    val name: String,
    val size: Long,
    val sha256: String,
)

private class StreamUploadException(message: String) : Exception(message)

/**
 * Low-bandwidth, resumable chunk upload using `/api/v1/transfers`.
 *
 * - Hashes files locally and resumes an existing server-side transfer when the same files
 *   and options are picked again after an interruption or restart.
 * - Never automatically retries a failed chunk request; it returns [ResumableUploadResult.Paused]
 *   with durable offsets so an explicit user action can continue.
 * - `complete` is idempotent on the server and is only called after every file is fully sent.
 */
suspend fun uploadResumable(
    client: TransferClient,
    files: List<UploadFile>,
    options: JsonObject,
    store: PendingTransferStore,
    onProgress: (Long, Long?) -> Unit,
): ResumableUploadResult {
    validateUploadFiles(files)?.let { return ResumableUploadResult.Invalid(it) }
    val profileId = client.profileId
    fun profileSwitched() = client.profileId != profileId
    val prepared = try {
        withContext(Dispatchers.Default) {
            var total = 0L
            val result = files.map { file ->
                val name = uploadDisplayName(file.name)
                val scanned = scanFile(file)
                if (scanned.size <= 0L) throw StreamUploadException("文件为空：$name")
                if (scanned.size > MAX_UPLOAD_FILE_BYTES) throw StreamUploadException("文件超过 50 MiB：$name")
                total += scanned.size
                if (total > MAX_TRANSFER_BATCH_BYTES) {
                    throw StreamUploadException("本批次超过 100 MiB，请分批导入")
                }
                PreparedUpload(file, name, scanned.size, scanned.sha256)
            }
            result
        }
    } catch (e: StreamUploadException) {
        return ResumableUploadResult.Invalid(e.message ?: "无法读取所选文件")
    } catch (_: Exception) {
        return ResumableUploadResult.Invalid("无法读取所选文件，请重试")
    }
    val specs = prepared.map { PendingTransferFile(it.name, it.size, it.sha256) }
    val optionsJson = options.toString()
    val totalBytes = specs.sumOf { it.size }
    if (profileSwitched()) {
        return ResumableUploadResult.Failed("服务器连接档案已切换，请重新选择素材")
    }
    val existing = store.load(profileId).firstOrNull { entry ->
        entry.files == specs && entry.optionsJson == optionsJson
    }

    var transferId: String
    var chunkBytes: Int
    var offsets: MutableList<Long>
    var resumed = false

    if (existing != null) {
        if (profileSwitched()) {
            return pauseSwitchedProfile(store, existing, "服务器连接档案已切换，传输已暂停")
        }
        val status = client.getTransfer(existing.transferId)
        if (profileSwitched()) {
            return pauseSwitchedProfile(store, existing, "服务器连接档案已切换，传输已暂停")
        }
        when (status) {
            is ApiResult.Success -> {
                val root = status.value
                val serverOffsets = parseOffsets(root, specs.size)
                if (serverOffsets == null) {
                    store.remove(profileId, existing.transferId)
                    return ResumableUploadResult.Failed("传输状态响应无效")
                }
                transferId = existing.transferId
                chunkBytes = parseChunkBytes(root) ?: existing.chunkBytes.coerceAtLeast(1)
                offsets = serverOffsets.toMutableList()
                resumed = true
                if (parseComplete(root)) {
                    return finishTransfer(client, store, profileId, transferId, specs, optionsJson, chunkBytes, offsets, resumed, onProgress)
                }
            }
            is ApiResult.Failure -> {
                val error = status.error
                if (error is ApiError.Http && (error.status == 404 || error.status == 410)) {
                    store.remove(profileId, existing.transferId)
                    if (profileSwitched()) {
                        return ResumableUploadResult.Failed("服务器连接档案已切换，请重新选择素材")
                    }
                    val created = createTransfer(client, specs, options)
                    if (profileSwitched()) {
                        val parsed = (created as? ApiResult.Success)?.value?.let { parseCreated(it, specs.size) }
                        if (parsed != null) {
                            val entry = PendingTransferEntry(profileId, parsed.first, specs, optionsJson, parsed.second, parsed.third)
                            return pauseSwitchedProfile(store, entry, "服务器连接档案已切换，传输已创建并暂停")
                        }
                        return ResumableUploadResult.Failed("服务器连接档案已切换，请重新选择素材")
                    }
                    val createdFailure = created as? ApiResult.Failure
                    if (createdFailure != null) {
                        return ResumableUploadResult.Failed("创建续传失败：${createdFailure.error.userMessage()}", createdFailure.error)
                    }
                    val parsed = parseCreated((created as ApiResult.Success).value, specs.size)
                        ?: return ResumableUploadResult.Failed("传输创建响应无效")
                    transferId = parsed.first
                    chunkBytes = parsed.second
                    offsets = parsed.third.toMutableList()
                } else {
                    val sent = existing.offsets.sum()
                    return ResumableUploadResult.Paused(
                        entry = existing,
                        message = "上次传输尚未完成，暂时无法核对续传状态：${error.userMessage()}",
                        transferredBytes = sent,
                        totalBytes = totalBytes,
                    )
                }
            }
        }
    } else {
        val created = createTransfer(client, specs, options)
        if (profileSwitched()) {
            val parsed = (created as? ApiResult.Success)?.value?.let { parseCreated(it, specs.size) }
            if (parsed != null) {
                val entry = PendingTransferEntry(profileId, parsed.first, specs, optionsJson, parsed.second, parsed.third)
                return pauseSwitchedProfile(store, entry, "服务器连接档案已切换，传输已创建并暂停")
            }
            return ResumableUploadResult.Failed("服务器连接档案已切换，请重新选择素材")
        }
        val createdFailure = created as? ApiResult.Failure
        if (createdFailure != null) {
            return ResumableUploadResult.Failed("创建传输失败：${createdFailure.error.userMessage()}", createdFailure.error)
        }
        val parsed = parseCreated((created as ApiResult.Success).value, specs.size)
            ?: return ResumableUploadResult.Failed("传输创建响应无效")
        transferId = parsed.first
        chunkBytes = parsed.second
        offsets = parsed.third.toMutableList()
    }

    var entry = PendingTransferEntry(profileId, transferId, specs, optionsJson, chunkBytes, offsets.toList())
    store.upsert(entry)
    onProgress(offsets.sum(), totalBytes)

    for ((index, item) in prepared.withIndex()) {
        var current = offsets[index]
        while (current < item.size) {
            if (profileSwitched()) {
                offsets[index] = current
                entry = entry.copy(offsets = offsets.toList())
                return pauseSwitchedProfile(store, entry, "服务器连接档案已切换，传输已暂停")
            }
            val chunk = try {
                withContext(Dispatchers.Default) {
                    readChunk(item.file, current, minOf(chunkBytes.toLong(), item.size - current).toInt())
                }
            } catch (e: Exception) {
                offsets[index] = current
                entry = entry.copy(offsets = offsets.toList())
                store.upsert(entry)
                return ResumableUploadResult.Paused(
                    entry = entry,
                    message = "读取本地文件失败，传输已暂停：${e.message ?: "请重新选择素材"}",
                    transferredBytes = offsets.sum(),
                    totalBytes = totalBytes,
                )
            }
            if (chunk.isEmpty()) break
            val put = client.putTransferChunk(transferId, index, current, chunk)
            if (profileSwitched()) {
                offsets[index] = current
                entry = entry.copy(offsets = offsets.toList())
                return pauseSwitchedProfile(store, entry, "服务器连接档案已切换，传输已暂停")
            }
            when (put) {
                is ApiResult.Failure -> {
                    val error = put.error
                    if (error is ApiError.Http && (error.status == 404 || error.status == 410)) {
                        store.remove(profileId, transferId)
                        return ResumableUploadResult.Failed("传输已失效：${error.userMessage()}", error)
                    }
                    offsets[index] = current
                    entry = entry.copy(offsets = offsets.toList())
                    store.upsert(entry)
                    return ResumableUploadResult.Paused(
                        entry = entry,
                        message = "传输已暂停：${error.userMessage()}。点击继续可续传，不会丢失已传分片。",
                        transferredBytes = offsets.sum(),
                        totalBytes = totalBytes,
                    )
                }
                is ApiResult.Success -> {
                    val root = put.value
                    val serverOffset = root["offset"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    val accepted = root["accepted"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
                    if (serverOffset == null) {
                        return ResumableUploadResult.Failed("分片响应无效")
                    }
                    if (accepted > 0L && serverOffset == current + accepted) {
                        current = serverOffset
                    } else if (serverOffset > current) {
                        // Stale retransmission: server already has more bytes; skip forward.
                        current = serverOffset
                    } else if (serverOffset == current) {
                        offsets[index] = current
                        entry = entry.copy(offsets = offsets.toList())
                        store.upsert(entry)
                        return ResumableUploadResult.Paused(
                            entry = entry,
                            message = "服务器未接受该分片，传输已暂停；点击继续可续传。",
                            transferredBytes = offsets.sum(),
                            totalBytes = totalBytes,
                        )
                    } else {
                        return ResumableUploadResult.Failed("服务器返回了无效的分片偏移")
                    }
                    offsets[index] = current
                    entry = entry.copy(offsets = offsets.toList())
                    store.upsert(entry)
                    onProgress(offsets.sum(), totalBytes)
                }
            }
        }
    }

    if (profileSwitched()) {
        return pauseSwitchedProfile(store, entry, "服务器连接档案已切换，传输已暂停")
    }
    return finishTransfer(client, store, profileId, transferId, specs, optionsJson, chunkBytes, offsets, resumed, onProgress)
}

private suspend fun pauseSwitchedProfile(
    store: PendingTransferStore,
    entry: PendingTransferEntry,
    message: String,
): ResumableUploadResult {
    store.upsert(entry)
    return ResumableUploadResult.Paused(
        entry = entry,
        message = "$message；切回原连接档案后可继续续传，不会重复上传。",
        transferredBytes = entry.offsets.sum(),
        totalBytes = entry.files.sumOf { it.size },
    )
}

private suspend fun finishTransfer(
    client: TransferClient,
    store: PendingTransferStore,
    profileId: String,
    transferId: String,
    specs: List<PendingTransferFile>,
    optionsJson: String,
    chunkBytes: Int,
    offsets: List<Long>,
    resumed: Boolean,
    onProgress: (Long, Long?) -> Unit,
): ResumableUploadResult {
    val entry = PendingTransferEntry(profileId, transferId, specs, optionsJson, chunkBytes, offsets)
    val total = specs.sumOf { it.size }
    if (client.profileId != profileId) {
        store.upsert(entry)
        return ResumableUploadResult.Paused(
            entry = entry,
            message = "服务器连接档案已切换，文件已上传完毕但入库结果待核验；切回原档案后可继续，不会重复上传。",
            transferredBytes = total,
            totalBytes = total,
        )
    }
    val completed = client.completeTransfer(transferId)
    if (client.profileId != profileId) {
        store.upsert(entry)
        return ResumableUploadResult.Paused(
            entry = entry,
            message = "服务器连接档案已切换，文件已上传完毕但入库结果待核验；切回原档案后可继续，不会重复上传。",
            transferredBytes = total,
            totalBytes = total,
        )
    }
    return when (completed) {
        is ApiResult.Success -> {
            val parsed = runCatching {
                ApiJson.decodeFromJsonElement(CollectUploadResponse.serializer(), completed.value)
            }.getOrNull()
            if (parsed == null) {
                store.upsert(entry)
                ResumableUploadResult.Paused(
                    entry = entry,
                    message = "服务器已接收文件但入库结果无法解析；请继续核验，不会重复上传。",
                    transferredBytes = total,
                    totalBytes = total,
                )
            } else {
                store.remove(profileId, transferId)
                onProgress(total, total)
                ResumableUploadResult.Completed(parsed, resumed)
            }
        }
        is ApiResult.Failure -> {
            val error = completed.error
            val keep = error is ApiError.Network || (error is ApiError.Http && error.status >= 500)
            if (keep) {
                store.upsert(entry)
                ResumableUploadResult.Paused(
                    entry = entry,
                    message = "文件已上传完毕，但入库结果未确认：${error.userMessage()}。点击继续核验结果，不会重复上传。",
                    transferredBytes = total,
                    totalBytes = total,
                )
            } else {
                if (error is ApiError.Http && (error.status == 404 || error.status == 410)) {
                    store.remove(profileId, transferId)
                }
                ResumableUploadResult.Failed("入库失败：${error.userMessage()}", error)
            }
        }
    }
}

private suspend fun createTransfer(
    client: TransferClient,
    specs: List<PendingTransferFile>,
    options: JsonObject,
): ApiResult<JsonObject> {
    val body = buildJsonObject {
        put("files", JsonArray(specs.map { spec ->
            buildJsonObject {
                put("filename", spec.name)
                put("size", spec.size)
                put("sha256", spec.sha256)
            }
        }))
        put("options", options)
    }
    return client.createTransfer(body)
}

private fun parseCreated(root: JsonObject, expected: Int): Triple<String, Int, List<Long>>? {
    val id = root["transfer_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
    val chunk = parseChunkBytes(root) ?: return null
    val offsets = parseOffsets(root, expected) ?: return null
    if (chunk <= 0) return null
    return Triple(id, chunk, offsets)
}

private fun parseChunkBytes(root: JsonObject): Int? =
    root["chunk_bytes"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.takeIf { it > 0 }

private fun parseComplete(root: JsonObject): Boolean =
    root["complete"]?.jsonPrimitive?.contentOrNull == "true"

private fun parseOffsets(root: JsonObject, expected: Int): List<Long>? {
    val array = root["offsets"] as? JsonArray ?: return null
    if (array.size != expected) return null
    val offsets = array.map { it.jsonPrimitive.contentOrNull?.toLongOrNull() ?: return null }
    if (offsets.any { it < 0L }) return null
    return offsets
}

private data class ScannedFile(val size: Long, val sha256: String)

private fun scanFile(file: UploadFile): ScannedFile {
    val sha = sha256Upload(file)
    val stream = file.open()
    var size = 0L
    val buffer = ByteArray(64 * 1024)
    try {
        while (true) {
            val count = stream.read(buffer, 0, buffer.size)
            if (count < 0) break
            if (count > 0) size += count
        }
    } finally {
        stream.close()
    }
    return ScannedFile(size, sha)
}

private fun readChunk(file: UploadFile, offset: Long, length: Int): ByteArray {
    if (length <= 0) return ByteArray(0)
    val stream = file.open()
    try {
        var toSkip = offset
        val scratch = ByteArray(64 * 1024)
        while (toSkip > 0L) {
            val step = minOf(toSkip, scratch.size.toLong()).toInt()
            val read = stream.read(scratch, 0, step)
            if (read < 0) throw StreamUploadException("文件长度不足")
            toSkip -= read
        }
        val out = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val read = stream.read(out, filled, length - filled)
            if (read < 0) break
            if (read > 0) filled += read
        }
        return if (filled == length) out else out.copyOf(filled)
    } finally {
        stream.close()
    }
}
