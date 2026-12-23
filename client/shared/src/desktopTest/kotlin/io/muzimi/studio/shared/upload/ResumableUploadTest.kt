package io.muzimi.studio.shared.upload

import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.TransferClient
import io.muzimi.studio.shared.storage.LocalStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class MemoryStore : LocalStore {
    val map = linkedMapOf<String, String>()
    override suspend fun getString(key: String): String? = map[key]
    override suspend fun putString(key: String, value: String) {
        map[key] = value
    }
    override suspend fun remove(key: String) {
        map.remove(key)
    }
}

private class MemoryStream(private val bytes: ByteArray) : UploadStream {
    private var position = 0
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (position >= bytes.size) return -1
        val count = minOf(length, bytes.size - position)
        System.arraycopy(bytes, position, buffer, offset, count)
        position += count
        return count
    }
    override fun close() {}
}

private class FakeTransferServer : TransferClient {
    override var profileId: String = "profile-1"
    var chunkBytes = 256
    var createCalls = 0
    var putCalls = 0
    var completeCalls = 0
    var failPutOnCall: Int? = null
    var failCompleteOnCall: Int? = null
    var forcedOffset: Long? = null
    val sentOffsets = mutableListOf<Long>()
    private var nextId = 0
    private val declared = mutableMapOf<String, List<Pair<Long, String>>>()
    private val chunks = mutableMapOf<String, MutableList<MutableList<ByteArray>>>()
    private val offsets = mutableMapOf<String, MutableList<Long>>()
    private val completed = mutableMapOf<String, JsonObject>()
    val uploadedBytes = mutableMapOf<Int, String>()

    override suspend fun createTransfer(request: JsonObject): ApiResult<JsonObject> {
        createCalls += 1
        val id = "t${++nextId}".padEnd(48, 'a')
        val files = request["files"]!!.jsonArray.map { item ->
            val obj = item.jsonObject
            obj["size"]!!.jsonPrimitive.contentOrNull!!.toLong() to obj["sha256"]!!.jsonPrimitive.contentOrNull!!
        }
        declared[id] = files
        chunks[id] = files.map { mutableListOf<ByteArray>() as MutableList<ByteArray> }.toMutableList()
        offsets[id] = files.map { 0L }.toMutableList()
        return ApiResult.Success(statusJson(id))
    }

    override suspend fun getTransfer(transferId: String): ApiResult<JsonObject> {
        if (transferId !in declared) {
            return ApiResult.Failure(ApiError.Http(404, "Transfer not found."))
        }
        return ApiResult.Success(statusJson(transferId))
    }

    private fun statusJson(id: String): JsonObject = buildJsonObject {
        put("transfer_id", id)
        put("chunk_bytes", chunkBytes)
        put("offsets", JsonArray(offsets.getValue(id).map { JsonPrimitive(it) }))
        put("complete", completed.containsKey(id))
    }

    override suspend fun putTransferChunk(
        transferId: String,
        index: Int,
        offset: Long,
        bytes: ByteArray,
    ): ApiResult<JsonObject> {
        putCalls += 1
        sentOffsets += offset
        if (failPutOnCall == putCalls) {
            return ApiResult.Failure(ApiError.Network("connection dropped"))
        }
        if (transferId !in declared) return ApiResult.Failure(ApiError.Http(404, "Transfer not found."))
        val forced = forcedOffset
        if (forced != null && offset < forced) {
            forcedOffset = null
            offsets.getValue(transferId)[index] = forced
            return ApiResult.Success(buildJsonObject {
                put("offset", forced)
                put("accepted", 0)
            })
        }
        val current = offsets.getValue(transferId)[index]
        if (offset != current) {
            return ApiResult.Success(buildJsonObject {
                put("offset", current)
                put("accepted", 0)
            })
        }
        chunks.getValue(transferId)[index].add(bytes)
        // chunks is per-file list of chunks; offsets track durable append position.
        offsets.getValue(transferId)[index] = current + bytes.size
        return ApiResult.Success(buildJsonObject {
            put("offset", current + bytes.size)
            put("accepted", bytes.size)
        })
    }

    override suspend fun completeTransfer(transferId: String): ApiResult<JsonObject> {
        completeCalls += 1
        if (failCompleteOnCall == completeCalls) {
            return ApiResult.Failure(ApiError.Network("timeout"))
        }
        if (transferId !in declared) return ApiResult.Failure(ApiError.Http(404, "Transfer not found."))
        completed[transferId]?.let { return ApiResult.Success(it) }
        val sizes = declared.getValue(transferId).map { it.first }
        val result = buildJsonObject {
            put("ok", true)
            put("uploaded_count", sizes.size)
            put("duplicate_count", 0)
            put("failed_count", 0)
            put("sticker_ids", JsonArray(sizes.indices.map { JsonPrimitive(it + 1) }))
            put("items", JsonArray(sizes.indices.map { index ->
                buildJsonObject {
                    put("filename", "file$index.png")
                    put("status", "organized")
                    put("sticker_id", index + 1)
                }
            }))
            put("convert_job", kotlinx.serialization.json.JsonNull)
        }
        completed[transferId] = result
        return ApiResult.Success(result)
    }

    override suspend fun deleteTransfer(transferId: String): ApiResult<Unit> {
        declared.remove(transferId)
        return ApiResult.Success(Unit)
    }

    fun storedBytes(transferId: String, index: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        chunks.getValue(transferId)[index].forEach { chunk -> out.write(chunk, 0, chunk.size) }
        return out.toByteArray()
    }
}

private class SwitchingTransferClient(
    private val delegate: FakeTransferServer,
    var currentProfileId: String,
    private val switchOnPutCall: Int,
) : TransferClient {
    override val profileId: String get() = currentProfileId
    private var puts = 0

    override suspend fun createTransfer(request: JsonObject): ApiResult<JsonObject> =
        delegate.createTransfer(request)

    override suspend fun getTransfer(transferId: String): ApiResult<JsonObject> =
        delegate.getTransfer(transferId)

    override suspend fun putTransferChunk(
        transferId: String,
        index: Int,
        offset: Long,
        bytes: ByteArray,
    ): ApiResult<JsonObject> {
        val result = delegate.putTransferChunk(transferId, index, offset, bytes)
        puts += 1
        if (puts == switchOnPutCall) currentProfileId = "profile-other"
        return result
    }

    override suspend fun completeTransfer(transferId: String): ApiResult<JsonObject> =
        delegate.completeTransfer(transferId)

    override suspend fun deleteTransfer(transferId: String): ApiResult<Unit> =
        delegate.deleteTransfer(transferId)
}

class ResumableUploadTest {
    private val data = ByteArray(1000) { index -> (index * 7 % 251).toByte() }

    private fun uploadFile(name: String = "sticker.png") = UploadFile(name, data.size.toLong()) {
        MemoryStream(data)
    }

    @Test
    fun pauseOnNetworkFailureThenResumeWithoutRecreatingTransfer() = runBlocking {
        val server = FakeTransferServer()
        val store = PendingTransferStore(MemoryStore())
        val progress = mutableListOf<Pair<Long, Long?>>()
        server.failPutOnCall = 2
        val options = buildJsonObject { put("artist", "a"); put("character", "c") }

        val first = uploadResumable(server, listOf(uploadFile()), options, store) { sent, total ->
            progress += sent to total
        }
        assertIs<ResumableUploadResult.Paused>(first)
        assertEquals(256L, first.entry.offsets.single())
        assertEquals(1, store.load(server.profileId).size)
        assertEquals(1, server.createCalls)

        server.failPutOnCall = null
        val second = uploadResumable(server, listOf(uploadFile()), options, store) { sent, total ->
            progress += sent to total
        }
        val completed = assertIs<ResumableUploadResult.Completed>(second)
        assertTrue(completed.resumed)
        assertEquals(1, server.createCalls)
        assertEquals(1, completed.response.stickerIds.single())
        assertTrue(store.load(server.profileId).isEmpty())
        assertEquals(data.toList(), server.storedBytes(first.entry.transferId, 0).toList())
        assertEquals(1000L, progress.last().first)
    }

    @Test
    fun unknownCompleteResultIsRecheckedWithoutReupload() = runBlocking {
        val server = FakeTransferServer()
        val store = PendingTransferStore(MemoryStore())
        server.failCompleteOnCall = 1
        val options = buildJsonObject { put("artist", "a") }

        val first = uploadResumable(server, listOf(uploadFile()), options, store) { _, _ -> }
        val paused = assertIs<ResumableUploadResult.Paused>(first)
        assertEquals(1000L, paused.entry.offsets.single())
        assertEquals(1, store.load(server.profileId).size)
        val putsAfterFirst = server.putCalls

        val second = uploadResumable(server, listOf(uploadFile()), options, store) { _, _ -> }
        assertIs<ResumableUploadResult.Completed>(second)
        assertEquals(1, server.createCalls)
        assertEquals(putsAfterFirst, server.putCalls)
        assertTrue(store.load(server.profileId).isEmpty())
    }

    @Test
    fun staleChunkOffsetSkipsForwardToServerOffset() = runBlocking {
        val server = FakeTransferServer()
        val store = PendingTransferStore(MemoryStore())
        server.forcedOffset = 512L
        val first = uploadResumable(
            server,
            listOf(uploadFile()),
            buildJsonObject { put("artist", "a") },
            store,
        ) { _, _ -> }
        val completed = assertIs<ResumableUploadResult.Completed>(first)
        assertTrue(completed.response.stickerIds.isNotEmpty())
        assertTrue(server.sentOffsets.contains(0L))
        assertTrue(server.sentOffsets.contains(512L))
        assertTrue(server.sentOffsets.none { it == 256L })
    }

    @Test
    fun existingMatchingTransferIsReusedAcrossCalls() = runBlocking {
        val server = FakeTransferServer()
        val store = PendingTransferStore(MemoryStore())
        server.chunkBytes = 400
        server.failPutOnCall = 2
        val options = buildJsonObject { put("artist", "a") }
        val paused = assertIs<ResumableUploadResult.Paused>(
            uploadResumable(server, listOf(uploadFile()), options, store) { _, _ -> },
        )
        assertEquals(400L, paused.entry.offsets.single())
        server.failPutOnCall = null
        val resumed = assertIs<ResumableUploadResult.Completed>(
            uploadResumable(server, listOf(uploadFile()), options, store) { _, _ -> },
        )
        assertTrue(resumed.resumed)
        assertEquals(1, server.createCalls)
    }

    @Test
    fun pendingTransferCacheAndResumeAreIsolatedPerProfile() = runBlocking {
        val server = FakeTransferServer()
        val store = PendingTransferStore(MemoryStore())
        val options = buildJsonObject { put("artist", "a") }
        server.failPutOnCall = 2
        val first = assertIs<ResumableUploadResult.Paused>(
            uploadResumable(server, listOf(uploadFile()), options, store) { _, _ -> },
        )
        assertEquals("profile-1", first.entry.profileId)
        assertEquals(1, store.load("profile-1").size)

        server.failPutOnCall = null
        server.profileId = "profile-2"
        val other = assertIs<ResumableUploadResult.Completed>(
            uploadResumable(server, listOf(uploadFile()), options, store) { _, _ -> },
        )
        assertTrue(!other.resumed)
        assertEquals(2, server.createCalls)
        assertEquals(1, store.load("profile-1").size)
        assertTrue(store.load("profile-2").isEmpty())

        server.profileId = "profile-1"
        val resumed = assertIs<ResumableUploadResult.Completed>(
            uploadResumable(server, listOf(uploadFile()), options, store) { _, _ -> },
        )
        assertTrue(resumed.resumed)
        assertEquals(2, server.createCalls)
        assertEquals(data.toList(), server.storedBytes(first.entry.transferId, 0).toList())
        assertTrue(store.load("profile-1").isEmpty())
    }

    @Test
    fun profileSwitchDuringUploadPausesWithoutCompletingOrLeakingEntry() = runBlocking {
        val server = FakeTransferServer()
        val store = PendingTransferStore(MemoryStore())
        val options = buildJsonObject { put("artist", "a") }
        val switching = SwitchingTransferClient(server, "profile-1", switchOnPutCall = 1)
        val paused = assertIs<ResumableUploadResult.Paused>(
            uploadResumable(switching, listOf(uploadFile()), options, store) { _, _ -> },
        )
        assertEquals("profile-1", paused.entry.profileId)
        assertEquals(1, server.putCalls)
        assertEquals(0, server.completeCalls)
        assertEquals(1, store.load("profile-1").size)
        assertTrue(store.load("profile-other").isEmpty())

        val resumed = assertIs<ResumableUploadResult.Completed>(
            uploadResumable(server, listOf(uploadFile()), options, store) { _, _ -> },
        )
        assertTrue(resumed.resumed)
        assertEquals(1, server.createCalls)
        assertEquals(data.toList(), server.storedBytes(paused.entry.transferId, 0).toList())
        assertTrue(store.load("profile-1").isEmpty())
    }
}
