package io.muzimi.studio.shared.pipeline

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
import io.muzimi.studio.shared.upload.UploadFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PipelineTest {

    private data class Recorded(
        val method: String,
        val path: String,
        val authorization: String?,
        val body: String,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun acceptedJson(
        jobId: String,
        stage: String,
        action: String,
        requiresGpu: Boolean = false,
        status: String = "queued",
    ): String =
        """{"job_id":"$jobId","status":"$status","stage":"$stage","action":"$action","requires_gpu":$requiresGpu}"""

    private fun clientWith(
        records: MutableList<Recorded>,
        handler: (Recorded) -> Pair<HttpStatusCode, String>,
    ): MuzimiApiClient {
        val engine = MockEngine { request ->
            val recorded = Recorded(
                method = request.method.value,
                path = request.url.encodedPath,
                authorization = request.headers[HttpHeaders.Authorization],
                body = request.body.toByteArray().decodeToString(),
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

    @Test
    fun allFiveStagesPostExactContractPathsAndParseAcceptedJobs(): Unit = runBlocking<Unit> {
        val records = mutableListOf<Recorded>()
        val client = clientWith(records) { request ->
            when (request.path) {
                "/api/v1/pipeline/collect/organize" ->
                    HttpStatusCode.Accepted to acceptedJson("job-collect", "collect", "organize")
                "/api/v1/pipeline/convert" ->
                    HttpStatusCode.Accepted to acceptedJson("job-convert", "convert", "convert", requiresGpu = true)
                "/api/v1/pipeline/tag" ->
                    HttpStatusCode.Accepted to acceptedJson("job-tag", "tag", "tag", requiresGpu = true)
                "/api/v1/pipeline/pack/plan" ->
                    HttpStatusCode.Accepted to acceptedJson("job-pack", "pack", "plan")
                "/api/v1/pipeline/draft/build" ->
                    HttpStatusCode.Accepted to acceptedJson("job-draft", "draft", "build")
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }

        val collect = assertIs<ApiResult.Success<JobAcceptedResponse>>(
            client.collectAction(
                CollectAction.ORGANIZE,
                PipelineCollectRequest(
                    artist = "artist1",
                    character = "char1",
                    limit = 3,
                    force = true,
                    dryRun = true,
                    extraArgs = buildJsonObject { put("key", "value") },
                ),
            ),
        ).value
        assertEquals("job-collect", collect.jobId)
        assertEquals("collect", collect.stage)
        assertEquals("organize", collect.action)
        assertFalse(collect.requiresGpu)

        val convert = assertIs<ApiResult.Success<JobAcceptedResponse>>(
            client.convert(
                PipelineConvertRequest(
                    artist = "artist1",
                    versions = listOf("v1", "v2"),
                    excludeVersions = listOf("v2"),
                    stickerIds = listOf(1, 2),
                    upscale = "none",
                    antiflicker = "none",
                    alphaMode = "lanczos",
                    workers = 2,
                    cpuUsed = 1,
                    force = false,
                    retryFailed = true,
                    dryRun = true,
                ),
            ),
        ).value
        assertEquals("job-convert", convert.jobId)
        assertTrue(convert.requiresGpu)

        val tag = assertIs<ApiResult.Success<JobAcceptedResponse>>(
            client.tag(
                PipelineTagRequest(
                    action = "tag",
                    provider = "local",
                    artist = "artist1",
                    versions = listOf("v1"),
                    force = true,
                    retagUnreviewed = true,
                ),
            ),
        ).value
        assertEquals("job-tag", tag.jobId)
        assertTrue(tag.requiresGpu)

        val pack = assertIs<ApiResult.Success<JobAcceptedResponse>>(
            client.planPack(
                PipelinePackPlanRequest(
                    character = "char1",
                    workMinor = "minor1",
                    autoTag = true,
                    provider = "local",
                    cleanStale = true,
                    dryRun = false,
                ),
            ),
        ).value
        assertEquals("job-pack", pack.jobId)

        val draft = assertIs<ApiResult.Success<JobAcceptedResponse>>(
            client.buildDrafts(
                PipelineDraftBuildRequest(
                    artist = "artist1",
                    mode = "per-pack",
                    maxTiles = 20,
                    withAnimated = true,
                    animatedFps = 15,
                    animatedDurationS = 3.0,
                    cleanStale = false,
                    dryRun = true,
                ),
            ),
        ).value
        assertEquals("job-draft", draft.jobId)

        assertEquals(
            listOf(
                "/api/v1/pipeline/collect/organize",
                "/api/v1/pipeline/convert",
                "/api/v1/pipeline/tag",
                "/api/v1/pipeline/pack/plan",
                "/api/v1/pipeline/draft/build",
            ),
            records.map { it.path },
        )
        assertTrue(records.all { it.method == "POST" })
        assertTrue(records.all { it.authorization == "Bearer fake-secret" })
        assertTrue(records.none { it.path.contains("publish") || it.path.contains("sync") })
        assertTrue(records.none { it.body.contains("fake-secret") })

        val collectBody = json.parseToJsonElement(records[0].body).jsonObject
        assertEquals("artist1", collectBody["artist"]?.let { (it as JsonPrimitive).content })
        assertEquals("char1", collectBody["character"]?.let { (it as JsonPrimitive).content })
        assertEquals("3", collectBody["limit"]?.let { (it as JsonPrimitive).content })
        assertEquals("true", collectBody["force"]?.let { (it as JsonPrimitive).content })
        assertEquals("true", collectBody["dry_run"]?.let { (it as JsonPrimitive).content })
        assertEquals("value", collectBody["extra_args"]?.jsonObject?.get("key")?.let { (it as JsonPrimitive).content })

        val convertBody = json.parseToJsonElement(records[1].body).jsonObject
        assertEquals("2", convertBody["workers"]?.let { (it as JsonPrimitive).content })
        assertEquals("true", convertBody["retry_failed"]?.let { (it as JsonPrimitive).content })
        assertEquals("lanczos", convertBody["alpha_mode"]?.let { (it as JsonPrimitive).content })

        val draftBody = json.parseToJsonElement(records[4].body).jsonObject
        assertEquals("per-pack", draftBody["mode"]?.let { (it as JsonPrimitive).content })
        assertEquals("20", draftBody["max_tiles"]?.let { (it as JsonPrimitive).content })
        assertEquals("3.0", draftBody["animated_duration_s"]?.let { (it as JsonPrimitive).content })
    }

    @Test
    fun formsValidateContractBoundsAndMapFields(): Unit = runBlocking<Unit> {
        assertNotNull(CollectActionForm(limit = "0").validate())
        assertNotNull(CollectActionForm(limit = "abc").validate())
        assertNotNull(CollectActionForm(extraArgs = "[1]").validate())
        assertNotNull(CollectActionForm(extraArgs = "{bad").validate())
        val collectForm = CollectActionForm(
            action = CollectAction.DOWNLOAD,
            artist = " artist1 ",
            character = " char1 ",
            limit = " 5 ",
            force = true,
            dryRun = true,
            extraArgs = """{"depth":2}""",
        )
        assertNull(collectForm.validate())
        val collectRequest = collectForm.toRequest()
        assertEquals("artist1", collectRequest.artist)
        assertEquals("char1", collectRequest.character)
        assertEquals(5, collectRequest.limit)
        assertEquals(2, (collectRequest.extraArgs["depth"] as JsonPrimitive).content.toInt())

        assertNotNull(ConvertForm(workers = "0").validate())
        assertNotNull(ConvertForm(workers = "17").validate())
        assertNotNull(ConvertForm(cpuUsed = "-1").validate())
        assertNotNull(ConvertForm(cpuUsed = "6").validate())
        assertNotNull(ConvertForm(stickerIds = "1,-2").validate())
        assertNotNull(ConvertForm(stickerIds = "abc").validate())
        assertNotNull(ConvertForm(upscale = " ").validate())
        val convertForm = ConvertForm(
            artist = " artist1 ",
            versions = " v1, v2 ",
            excludeVersions = "v2",
            stickerIds = " 3, 4 ",
            workers = "16",
            cpuUsed = "5",
            retryFailed = true,
            dryRun = true,
        )
        assertNull(convertForm.validate())
        val convertRequest = convertForm.toRequest()
        assertEquals("artist1", convertRequest.artist)
        assertEquals(listOf("v1", "v2"), convertRequest.versions)
        assertEquals(listOf("v2"), convertRequest.excludeVersions)
        assertEquals(listOf(3, 4), convertRequest.stickerIds)
        assertEquals(16, convertRequest.workers)
        assertEquals(5, convertRequest.cpuUsed)
        assertTrue(convertRequest.retryFailed)
        assertTrue(convertRequest.dryRun)
        val defaultConvert = ConvertForm().toRequest()
        assertEquals("none", defaultConvert.upscale)
        assertEquals("none", defaultConvert.antiflicker)
        assertEquals("lanczos", defaultConvert.alphaMode)
        assertEquals(4, defaultConvert.workers)
        assertEquals(2, defaultConvert.cpuUsed)
        assertNull(defaultConvert.versions)
        assertNull(defaultConvert.stickerIds)

        assertNotNull(TagForm(provider = " ").validate())
        assertNotNull(TagForm(artist = "a/b").validate())
        val tagRequest = TagForm(
            action = TagAction.RESTORE_HARUYA_GT,
            provider = " local ",
            model = " model-a ",
            artist = "artist1",
            versions = "v1",
            force = true,
            retagUnreviewed = true,
        ).toRequest()
        assertEquals("restore-haruya-gt", tagRequest.action)
        assertEquals("local", tagRequest.provider)
        assertEquals("model-a", tagRequest.model)
        assertEquals(listOf("v1"), tagRequest.versions)
        assertTrue(tagRequest.force)
        assertTrue(tagRequest.retagUnreviewed)

        assertNotNull(PackPlanForm(provider = " ").validate())
        assertNotNull(PackPlanForm(workMinor = "../x").validate())
        val packRequest = PackPlanForm(
            artist = "artist1",
            versions = "v1,v2",
            workMinor = "minor1",
            autoTag = true,
            provider = "local",
            cleanStale = true,
            dryRun = true,
        ).toRequest()
        assertEquals("minor1", packRequest.workMinor)
        assertTrue(packRequest.autoTag)
        assertTrue(packRequest.cleanStale)
        assertTrue(packRequest.dryRun)

        assertNotNull(DraftBuildForm(mode = " ").validate())
        assertNotNull(DraftBuildForm(maxTiles = "0").validate())
        assertNotNull(DraftBuildForm(maxTiles = "51").validate())
        assertNotNull(DraftBuildForm(animatedFps = "4").validate())
        assertNotNull(DraftBuildForm(animatedFps = "31").validate())
        assertNotNull(DraftBuildForm(animatedDurationS = "0.4").validate())
        assertNotNull(DraftBuildForm(animatedDurationS = "10.1").validate())
        assertNotNull(DraftBuildForm(animatedDurationS = "abc").validate())
        val draftForm = DraftBuildForm(
            artist = "artist1",
            versions = "v1",
            maxTiles = "50",
            withAnimated = false,
            animatedFps = "30",
            animatedDurationS = "10",
            cleanStale = true,
            dryRun = true,
        )
        assertNull(draftForm.validate())
        val draftRequest = draftForm.toRequest()
        assertEquals("per-pack", draftRequest.mode)
        assertEquals(50, draftRequest.maxTiles)
        assertFalse(draftRequest.withAnimated)
        assertEquals(30, draftRequest.animatedFps)
        assertEquals(10.0, draftRequest.animatedDurationS)
        assertTrue(draftRequest.cleanStale)
        assertTrue(draftRequest.dryRun)
    }

    @Test
    fun controllerValidatesGuardsDoubleSubmitAndNeverChainsStages(): Unit = runBlocking<Unit> {
        val calls = mutableListOf<String>()
        val convertStarted = CompletableDeferred<Unit>()
        val convertGate = CompletableDeferred<Unit>()
        val fake = object : PipelineClient {
            override val profileId: String = "p1"
            var blockConvert = true
            override suspend fun uploadCollect(
                files: List<UploadFile>,
                request: CollectUploadRequest,
                onProgress: (Long, Long?) -> Unit,
            ): ApiResult<CollectUploadResponse> = ApiResult.Failure(ApiError.InvalidRequest("unused"))
            override suspend fun collectAction(
                action: CollectAction,
                request: PipelineCollectRequest,
            ): ApiResult<JobAcceptedResponse> {
                calls += "collect:${action.wire}"
                return ApiResult.Success(
                    JobAcceptedResponse(jobId = "job-collect", stage = "collect", action = action.wire),
                )
            }
            override suspend fun convert(request: PipelineConvertRequest): ApiResult<JobAcceptedResponse> {
                calls += "convert"
                if (blockConvert) {
                    convertStarted.complete(Unit)
                    convertGate.await()
                }
                return ApiResult.Success(
                    JobAcceptedResponse(
                        jobId = "job-convert",
                        stage = "convert",
                        action = "convert",
                        requiresGpu = true,
                    ),
                )
            }
            override suspend fun tag(request: PipelineTagRequest): ApiResult<JobAcceptedResponse> {
                calls += "tag"
                return ApiResult.Success(JobAcceptedResponse(jobId = "job-tag", stage = "tag", action = "tag"))
            }
            override suspend fun planPack(request: PipelinePackPlanRequest): ApiResult<JobAcceptedResponse> {
                calls += "pack"
                return ApiResult.Success(JobAcceptedResponse(jobId = "job-pack", stage = "pack", action = "plan"))
            }
            override suspend fun buildDrafts(request: PipelineDraftBuildRequest): ApiResult<JobAcceptedResponse> {
                calls += "draft"
                return ApiResult.Success(JobAcceptedResponse(jobId = "job-draft", stage = "draft", action = "build"))
            }
        }
        val controller = PipelineController()
        controller.switchProfile("p1")

        val invalid = controller.submitConvert(ConvertForm(workers = "99"), fake)
        assertIs<PipelineSubmitResult.Invalid>(invalid)
        assertTrue(calls.isEmpty())
        assertNotNull(controller.state.value.error)

        val first = async { controller.submitConvert(ConvertForm(), fake) }
        convertStarted.await()
        assertEquals(PipelineStage.CONVERT, controller.state.value.busyStage)
        assertEquals(PipelineSubmitResult.Busy, controller.submitTag(TagForm(), fake))
        assertEquals(listOf("convert"), calls)

        controller.switchProfile("p2")
        convertGate.complete(Unit)
        assertEquals(PipelineSubmitResult.Stale, first.await())
        assertEquals(1, calls.size)
        assertNull(controller.state.value.accepted)
        assertNull(controller.state.value.busyStage)

        controller.switchProfile("other-profile")
        assertEquals(PipelineSubmitResult.Stale, controller.submitCollect(CollectActionForm(), fake))
        assertTrue(calls.size == 1)

        controller.switchProfile("p1")
        fake.blockConvert = false
        val beforeCollect = calls.size
        val accepted = assertIs<PipelineSubmitResult.Accepted>(
            controller.submitCollect(CollectActionForm(action = CollectAction.ORGANIZE), fake),
        )
        assertEquals("job-collect", accepted.job.jobId)
        assertEquals("job-collect", controller.state.value.accepted?.jobId)
        assertEquals(beforeCollect + 1, calls.size)
        assertEquals("collect:organize", calls.last())
        assertFalse(calls.drop(beforeCollect).any { it.startsWith("convert") || it == "tag" || it == "pack" || it == "draft" })

        val before = calls.size
        val convertAccepted = assertIs<PipelineSubmitResult.Accepted>(
            controller.submitConvert(ConvertForm(), fake),
        )
        assertEquals("job-convert", convertAccepted.job.jobId)
        assertTrue(convertAccepted.job.requiresGpu)
        assertEquals(before + 1, calls.size)
        assertEquals("convert", calls.last())
        assertNull(controller.state.value.error)
    }
}
