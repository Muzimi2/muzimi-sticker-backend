package io.muzimi.studio.shared.upload

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.muzimi.studio.shared.api.generated.CollectUploadResponse
import io.muzimi.studio.shared.api.generated.JobAcceptedResponse
import io.muzimi.studio.shared.api.generated.PipelineCollectRequest
import io.muzimi.studio.shared.api.generated.PipelineConvertRequest
import io.muzimi.studio.shared.api.generated.PipelineDraftBuildRequest
import io.muzimi.studio.shared.api.generated.PipelinePackPlanRequest
import io.muzimi.studio.shared.api.generated.PipelineTagRequest
import io.muzimi.studio.shared.net.ApiBaseUrl
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.CollectUploadRequest
import io.muzimi.studio.shared.net.MuzimiApiClient
import io.muzimi.studio.shared.net.PipelineClient
import io.muzimi.studio.shared.net.configureApiClient
import io.muzimi.studio.shared.pipeline.CollectAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CollectUploadTest {

    private data class Recorded(
        val method: String,
        val path: String,
        val authorization: String?,
        val contentType: String?,
        val body: ByteArray,
    )

    private fun clientWith(
        records: MutableList<Recorded>,
        handler: (Recorded) -> Pair<HttpStatusCode, String>,
    ): MuzimiApiClient {
        val engine = MockEngine { request ->
            val recorded = Recorded(
                method = request.method.value,
                path = request.url.encodedPath,
                authorization = request.headers[HttpHeaders.Authorization],
                contentType = request.headers[HttpHeaders.ContentType] ?: request.body.contentType?.toString(),
                body = request.body.toByteArray(),
            )
            records += recorded
            val (status, content) = handler(recorded)
            respond(
                content = content,
                status = status,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        return MuzimiApiClient(
            baseUrl = ApiBaseUrl.parse("http://127.0.0.1:8000", false),
            token = "fake-secret",
            httpClient = HttpClient(engine) { configureApiClient() },
        )
    }

    private fun memoryFile(
        name: String,
        data: ByteArray,
        maxRequested: MutableList<Int>? = null,
    ): UploadFile = UploadFile(name = name, sizeBytes = data.size.toLong()) {
        object : UploadStream {
            private var offset = 0
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                maxRequested?.add(length)
                if (this.offset >= data.size) return -1
                val count = minOf(length, data.size - this.offset)
                data.copyInto(buffer, offset, this.offset, this.offset + count)
                this.offset += count
                return count
            }
            override fun close() = Unit
        }
    }

    private fun uploadResponseJson(
        ok: Boolean = true,
        uploaded: Int = 0,
        duplicates: Int = 0,
        failed: Int = 0,
        itemsJson: String = "",
        convertJobJson: String? = null,
        stickerIds: List<Int> = emptyList(),
    ): String = buildString {
        append("{\"ok\":").append(ok)
        append(",\"uploaded_count\":").append(uploaded)
        append(",\"duplicate_count\":").append(duplicates)
        append(",\"failed_count\":").append(failed)
        append(",\"sticker_ids\":[").append(stickerIds.joinToString(",")).append("]")
        append(",\"items\":[").append(itemsJson).append("]")
        append(",\"convert_job\":").append(convertJobJson ?: "null")
        append("}")
    }

    @Test
    fun uploadStreamsCollectionMultipartAndSeparatesProgressFromIngestResult(): Unit = runBlocking<Unit> {
        val records = mutableListOf<Recorded>()
        val gifBytes = "GIFDATA-".repeat(25_000).encodeToByteArray()
        val zipBytes = "ZIPDATA-".repeat(2_000).encodeToByteArray()
        val requestedBuffers = mutableListOf<Int>()
        val files = listOf(
            memoryFile("cute.gif", gifBytes, requestedBuffers),
            memoryFile("pack.zip", zipBytes, requestedBuffers),
        )
        val responseJson = uploadResponseJson(
            uploaded = 1,
            duplicates = 1,
            failed = 0,
            stickerIds = listOf(7),
            itemsJson = """
                {"filename":"cute.gif","status":"organized","sticker_id":7,"media_url":"/api/v1/media/stickers/7?kind=raw"},
                {"filename":"pack.zip","status":"duplicate_skipped","duplicate_of_sticker_id":3}
            """.trimIndent(),
            convertJobJson = """
                {"job_id":"job-conv-1","stage":"convert","action":"convert","status":"queued","requires_gpu":true}
            """.trimIndent(),
        )
        val client = clientWith(records) { HttpStatusCode.OK to responseJson }
        val progress = mutableListOf<Pair<Long, Long?>>()
        val result = client.uploadCollect(
            files = files,
            request = CollectUploadRequest(
                collectionName = "my_custom_pack",
                keepDuplicates = false,
                autoConvert = true,
                upscale = "none",
                antiflicker = "none",
            ),
            onProgress = { sent, total -> progress += sent to total },
        )
        val response = assertIs<ApiResult.Success<CollectUploadResponse>>(result).value
        assertTrue(response.ok)
        assertEquals(1, response.uploadedCount)
        assertEquals(1, response.duplicateCount)
        assertEquals(0, response.failedCount)
        assertEquals(listOf(7), response.stickerIds)
        assertEquals("organized", response.items[0].status)
        assertEquals("duplicate_skipped", response.items[1].status)
        assertEquals(3, response.items[1].duplicateOfStickerId)
        val convertJob = assertNotNull(response.convertJob)
        assertEquals("job-conv-1", convertJob.jobId)
        assertEquals("queued", convertJob.status)
        assertTrue(convertJob.requiresGpu)

        val request = records.single()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/pipeline/collect/upload", request.path)
        assertEquals("Bearer fake-secret", request.authorization)
        assertTrue(request.contentType.orEmpty().startsWith("multipart/form-data"))
        val bodyText = request.body.decodeToString()
        assertFalse(bodyText.contains("fake-secret"))
        assertTrue(bodyText.contains("name=\"collection_name\"\r\n\r\nmy_custom_pack"))
        assertFalse(bodyText.contains("name=\"work\""))
        assertFalse(bodyText.contains("name=\"artist\""))
        assertTrue(bodyText.contains("name=\"auto_convert\"\r\n\r\ntrue"))
        assertTrue(bodyText.contains("name=\"upscale\"\r\n\r\nnone"))
        assertEquals(2, Regex("name=\"files\"").findAll(bodyText).count())
        assertTrue(bodyText.contains("cute.gif"))
        assertTrue(bodyText.contains("GIFDATA-"))
        assertTrue(bodyText.contains("pack.zip"))

        assertTrue(progress.isNotEmpty())
        assertEquals(0L, progress.first().first)
        val total = progress.first().second
        assertNotNull(total)
        assertEquals(total, progress.last().second)
        assertEquals(request.body.size.toLong(), total)
        assertEquals(total, progress.last().first)
        assertTrue(progress.zipWithNext().all { (a, b) -> b.first >= a.first })
        assertTrue(requestedBuffers.isNotEmpty())
        assertTrue(requestedBuffers.all { it <= 64 * 1024 }, "multipart must stream in bounded chunks")
        assertTrue(gifBytes.size > 100_000)
    }

    @Test
    fun uploadTaxonomyFieldsReportPartialFailureAndDuplicateSeparately(): Unit = runBlocking<Unit> {
        val records = mutableListOf<Recorded>()
        val responseJson = uploadResponseJson(
            ok = false,
            uploaded = 0,
            duplicates = 1,
            failed = 1,
            stickerIds = emptyList(),
            itemsJson = """
                {"filename":"dup.png","status":"duplicate_skipped","duplicate_of_sticker_id":9},
                {"filename":"bad.webp","status":"failed","error":"Pillow verify failed"}
            """.trimIndent(),
            convertJobJson = null,
        )
        val client = clientWith(records) { HttpStatusCode.OK to responseJson }
        val form = CollectUploadForm(
            targetMode = UploadTargetMode.TAXONOMY,
            work = "work1",
            workMajor = "major1",
            workMinor = "minor1",
            character = "char1",
            artist = "artist1",
            version = "v1",
        )
        assertNull(form.validate())
        val result = client.uploadCollect(
            files = listOf(memoryFile("dup.png", "PNGDATA".encodeToByteArray())),
            request = form.toRequest(),
        )
        val response = assertIs<ApiResult.Success<CollectUploadResponse>>(result).value
        assertFalse(response.ok)
        assertEquals(1, response.duplicateCount)
        assertEquals(1, response.failedCount)
        assertNull(response.convertJob)
        assertEquals("duplicate_skipped", response.items[0].status)
        assertEquals("Pillow verify failed", response.items[1].error)

        val bodyText = records.single().body.decodeToString()
        assertTrue(bodyText.contains("name=\"work\"\r\n\r\nwork1"))
        assertTrue(bodyText.contains("name=\"work_major\"\r\n\r\nmajor1"))
        assertTrue(bodyText.contains("name=\"work_minor\"\r\n\r\nminor1"))
        assertTrue(bodyText.contains("name=\"character\"\r\n\r\nchar1"))
        assertTrue(bodyText.contains("name=\"artist\"\r\n\r\nartist1"))
        assertTrue(bodyText.contains("name=\"version\"\r\n\r\nv1"))
        assertTrue(bodyText.contains("name=\"keep_duplicates\"\r\n\r\nfalse"))
        assertTrue(bodyText.contains("name=\"auto_convert\"\r\n\r\nfalse"))
        assertFalse(bodyText.contains("name=\"collection_name\""))
    }

    @Test
    fun formAndFilePolicyEnforceRequiredTargetAnd50MiBLimit(): Unit = runBlocking<Unit> {
        assertNotNull(CollectUploadForm(targetMode = UploadTargetMode.COLLECTION, collectionName = " ").validate())
        assertNotNull(CollectUploadForm(targetMode = UploadTargetMode.COLLECTION, collectionName = "../x").validate())
        assertNull(CollectUploadForm(targetMode = UploadTargetMode.COLLECTION, collectionName = "coll").validate())
        assertNotNull(CollectUploadForm(character = "").validate())
        assertNotNull(CollectUploadForm(work = "a/b").validate())
        assertNotNull(CollectUploadForm(version = "..").validate())
        assertNull(CollectUploadForm(version = "").validate())

        assertNotNull(validateUploadFiles(emptyList()))
        assertNotNull(validateUploadFiles(listOf(UploadFile("empty.gif", 0L) { error("unused") })))
        assertNotNull(
            validateUploadFiles(listOf(UploadFile("too-big.zip", MAX_UPLOAD_FILE_BYTES + 1L) { error("unused") })),
        )
        assertNull(
            validateUploadFiles(listOf(UploadFile("exact.zip", MAX_UPLOAD_FILE_BYTES) { error("unused") })),
        )
        assertNotNull(validateUploadFiles(listOf(UploadFile("note.txt", 10L) { error("unused") })))
        for (ext in ALLOWED_UPLOAD_EXTENSIONS) {
            assertNull(validateUploadFiles(listOf(UploadFile("ok.$ext", 1L) { error("unused") })))
        }

        val records = mutableListOf<Recorded>()
        val client = clientWith(records) { error("network must not be called") }
        val overLimit = client.uploadCollect(
            files = listOf(UploadFile("big.zip", MAX_UPLOAD_FILE_BYTES + 1L) { error("unused") }),
            request = CollectUploadRequest(),
        )
        val failure = assertIs<ApiResult.Failure>(overLimit)
        assertIs<ApiError.InvalidRequest>(failure.error)
        assertTrue(records.isEmpty())
    }

    @Test
    fun httpErrorsStayFailuresAndNeverLeakToken(): Unit = runBlocking<Unit> {
        val records413 = mutableListOf<Recorded>()
        val client413 = clientWith(records413) {
            HttpStatusCode.PayloadTooLarge to """{"detail":"File exceeds 50 MiB per file"}"""
        }
        val tooLarge = client413.uploadCollect(
            files = listOf(memoryFile("big.gif", "DATA".encodeToByteArray())),
            request = CollectUploadRequest(),
        )
        val httpError = assertIs<ApiError.Http>(assertIs<ApiResult.Failure>(tooLarge).error)
        assertEquals(413, httpError.status)
        assertTrue(httpError.message.contains("50 MiB"))

        val records401 = mutableListOf<Recorded>()
        val client401 = clientWith(records401) {
            HttpStatusCode.Unauthorized to """{"detail":"bad token fake-secret"}"""
        }
        val unauthorized = client401.uploadCollect(
            files = listOf(memoryFile("a.gif", "DATA".encodeToByteArray())),
            request = CollectUploadRequest(),
        )
        val authError = assertIs<ApiError.Unauthorized>(assertIs<ApiResult.Failure>(unauthorized).error)
        assertFalse(authError.message.contains("fake-secret"))

        val records400 = mutableListOf<Recorded>()
        val client400 = clientWith(records400) {
            HttpStatusCode.BadRequest to """{"detail":"No files uploaded"}"""
        }
        val empty = client400.uploadCollect(
            files = listOf(memoryFile("a.gif", "DATA".encodeToByteArray())),
            request = CollectUploadRequest(),
        )
        val badRequest = assertIs<ApiError.Http>(assertIs<ApiResult.Failure>(empty).error)
        assertEquals(400, badRequest.status)
    }

    @Test
    fun controllerBlocksDoubleSubmitAndDiscardsStaleProfileResults(): Unit = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val fake = object : PipelineClient {
            override val profileId: String = "p1"
            override suspend fun uploadCollect(
                files: List<UploadFile>,
                request: CollectUploadRequest,
                onProgress: (Long, Long?) -> Unit,
            ): ApiResult<CollectUploadResponse> {
                calls += "upload"
                onProgress(10L, 100L)
                started.complete(Unit)
                gate.await()
                return ApiResult.Success(CollectUploadResponse(ok = true, uploadedCount = 1, stickerIds = listOf(1)))
            }
            override suspend fun collectAction(action: CollectAction, request: PipelineCollectRequest): ApiResult<JobAcceptedResponse> =
                ApiResult.Failure(ApiError.InvalidRequest("unused"))
            override suspend fun convert(request: PipelineConvertRequest): ApiResult<JobAcceptedResponse> =
                ApiResult.Failure(ApiError.InvalidRequest("unused"))
            override suspend fun tag(request: PipelineTagRequest): ApiResult<JobAcceptedResponse> =
                ApiResult.Failure(ApiError.InvalidRequest("unused"))
            override suspend fun planPack(request: PipelinePackPlanRequest): ApiResult<JobAcceptedResponse> =
                ApiResult.Failure(ApiError.InvalidRequest("unused"))
            override suspend fun buildDrafts(request: PipelineDraftBuildRequest): ApiResult<JobAcceptedResponse> =
                ApiResult.Failure(ApiError.InvalidRequest("unused"))
        }
        val controller = CollectUploadController()
        controller.switchProfile("p1")
        val files = listOf(memoryFile("a.gif", "DATA".encodeToByteArray()))
        val form = CollectUploadForm()
        val first = async { controller.upload(form, files, fake) }
        started.await()
        assertTrue(controller.state.value.transfer.active)
        assertEquals(UploadActionResult.Busy, controller.upload(form, files, fake))
        assertEquals(1, calls.size)
        controller.switchProfile("p2")
        gate.complete(Unit)
        assertEquals(UploadActionResult.Stale, first.await())
        assertNull(controller.state.value.outcome)
        assertFalse(controller.state.value.transfer.active)
    }
}
