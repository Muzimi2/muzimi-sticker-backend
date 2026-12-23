package io.muzimi.studio.shared.analytics

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.muzimi.studio.shared.api.generated.AnalyticsImportRequest
import io.muzimi.studio.shared.api.generated.AnalyticsImportResponse
import io.muzimi.studio.shared.api.generated.AnalyticsQueryResponse
import io.muzimi.studio.shared.api.generated.AnalyticsSuggestRequest
import io.muzimi.studio.shared.api.generated.AnalyticsSuggestResponse
import io.muzimi.studio.shared.net.AnalyticsQuery
import io.muzimi.studio.shared.net.ApiBaseUrl
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.MuzimiApiClient
import io.muzimi.studio.shared.net.configureApiClient
import io.muzimi.studio.shared.review.MockHttpRequest
import io.muzimi.studio.shared.review.TestJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnalyticsTest {

    private class ApiBackedAnalyticsClient(
        override val profileId: String,
        private val api: MuzimiApiClient,
    ) : AnalyticsClient {
        override suspend fun importAnalytics(request: AnalyticsImportRequest): ApiResult<AnalyticsImportResponse> =
            api.importAnalytics(request)
        override suspend fun queryAnalytics(query: AnalyticsQuery): ApiResult<AnalyticsQueryResponse> =
            api.queryAnalytics(query)
        override suspend fun suggestAnalytics(request: AnalyticsSuggestRequest): ApiResult<AnalyticsSuggestResponse> =
            api.suggestAnalytics(request)
    }

    private fun buildMockClient(
        profileId: String = "p-analytics",
        records: MutableList<MockHttpRequest>,
        handler: (MockHttpRequest) -> Pair<HttpStatusCode, String>,
    ): AnalyticsClient {
        val engine = MockEngine { request ->
            val bodyText = (request.body as? io.ktor.http.content.OutgoingContent.ByteArrayContent)
                ?.bytes()?.decodeToString() ?: ""
            val fullUrl = request.url.toString()
            val pathAndQuery = fullUrl.substringAfter("://").substringAfter('/', "")
            val path = "/" + pathAndQuery.substringBefore('?')
            val query = pathAndQuery.substringAfter('?', "")
            val rec = MockHttpRequest(
                method = request.method.value,
                path = path,
                query = query,
                url = fullUrl,
                authorization = request.headers[HttpHeaders.Authorization],
                body = bodyText,
            )
            records += rec
            val (status, content) = handler(rec)
            respond(
                content = content,
                status = status,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val base = ApiBaseUrl.parse("http://127.0.0.1:8000", false)
        val api = MuzimiApiClient(base, "fake-token", HttpClient(engine) { configureApiClient() })
        return ApiBackedAnalyticsClient(profileId, api)
    }

    private fun snapshotJson(
        snapshotId: Int = 1,
        source: String = "manual_import",
        entityType: String = "pack",
        entityKey: String = "pack_ab",
        semantics: String = "cumulative",
        capturedAtUtc: String = "2026-01-01T00:00:00Z",
        windowStartUtc: String? = null,
        windowEndUtc: String? = null,
        metrics: Map<String, Int?> = mapOf("views" to 10),
        missingMetrics: List<String> = emptyList(),
        contentHash: String = "hash-1",
        importedAt: String = "2026-01-01T00:01:00Z",
    ): String {
        val metricPairs = metrics.entries.joinToString(",") { (k, v) ->
            "\"$k\":${v?.toString() ?: "null"}"
        }
        val missing = missingMetrics.joinToString(",") { JsonPrimitive(it).toString() }
        val ws = windowStartUtc?.let { JsonPrimitive(it).toString() } ?: "null"
        val we = windowEndUtc?.let { JsonPrimitive(it).toString() } ?: "null"
        return """{"snapshot_id":$snapshotId,"source":"$source","entity_type":"$entityType","entity_key":"$entityKey","semantics":"$semantics","captured_at_utc":"$capturedAtUtc","window_start_utc":$ws,"window_end_utc":$we,"metrics":{$metricPairs},"missing_metrics":[$missing],"content_hash":"$contentHash","imported_at":"$importedAt"}"""
    }

    private fun entityJson(
        entityType: String = "pack",
        entityKey: String = "pack_ab",
        sources: List<String> = listOf("manual_import"),
        snapshotIds: List<Int> = listOf(1),
        snapshotCount: Int = snapshotIds.size,
        latestCumulative: String? = null,
        latestInterval: String? = null,
        intervalTotals: Map<String, Int?> = emptyMap(),
        latestMetrics: Map<String, Int?> = mapOf("views" to 10),
        missingMetrics: List<String> = emptyList(),
        latestCapturedAtUtc: String? = "2026-01-01T00:00:00Z",
    ): String {
        val src = sources.joinToString(",") { JsonPrimitive(it).toString() }
        val ids = snapshotIds.joinToString(",")
        val totals = intervalTotals.entries.joinToString(",") { (k, v) ->
            "\"$k\":${v?.toString() ?: "null"}"
        }
        val latest = latestMetrics.entries.joinToString(",") { (k, v) ->
            "\"$k\":${v?.toString() ?: "null"}"
        }
        val missing = missingMetrics.joinToString(",") { JsonPrimitive(it).toString() }
        val captured = latestCapturedAtUtc?.let { JsonPrimitive(it).toString() } ?: "null"
        return """{"entity_type":"$entityType","entity_key":"$entityKey","sources":[$src],"snapshot_ids":[$ids],"snapshot_count":$snapshotCount,"latest_cumulative":${latestCumulative ?: "null"},"latest_interval":${latestInterval ?: "null"},"interval_totals":{$totals},"latest_metrics":{$latest},"missing_metrics":[$missing],"latest_captured_at_utc":$captured}"""
    }

    private fun suggestionJson(
        suggestionId: String = "rule:missing:pack:pack_ab",
        origin: String = "rule",
        title: String = "缺失指标保持缺失",
        rationale: String = "installs 缺失应保持 null。",
        evidenceIds: List<String> = listOf("entity:pack:pack_ab", "snapshot:1"),
        readOnly: Boolean = true,
        applied: Boolean = false,
    ): String {
        val evidence = evidenceIds.joinToString(",") { JsonPrimitive(it).toString() }
        return """{"suggestion_id":"$suggestionId","origin":"$origin","title":${JsonPrimitive(title)},"rationale":${JsonPrimitive(rationale)},"evidence_ids":[$evidence],"read_only":$readOnly,"applied":$applied}"""
    }

    private fun queryResponseJson(
        generatedAtUtc: String = "2026-01-02T00:00:00Z",
        items: List<String> = emptyList(),
        total: Int = items.size,
        limit: Int = 100,
        offset: Int = 0,
        entities: List<String> = emptyList(),
        suggestions: List<String> = emptyList(),
    ): String = """{"generated_at_utc":"$generatedAtUtc","items":[${items.joinToString(",")}],"total":$total,"limit":$limit,"offset":$offset,"entities":[${entities.joinToString(",")}],"suggestions":[${suggestions.joinToString(",")}]}"""

    private fun suggestResponseJson(
        mode: String = "rules",
        aiRequested: Boolean = false,
        aiUsed: Boolean = false,
        aiStatus: String = "not_requested",
        modelUsed: String = "none",
        message: String = "",
        warnings: List<String> = emptyList(),
        allowedEvidenceIds: List<String> = listOf("entity:pack:pack_ab", "snapshot:1"),
        suggestions: List<String> = emptyList(),
        readOnly: Boolean = true,
        applied: Boolean = false,
    ): String {
        val warns = warnings.joinToString(",") { JsonPrimitive(it).toString() }
        val allowed = allowedEvidenceIds.joinToString(",") { JsonPrimitive(it).toString() }
        return """{"mode":"$mode","ai_requested":$aiRequested,"ai_used":$aiUsed,"ai_status":"$aiStatus","model_used":${JsonPrimitive(modelUsed)},"message":${JsonPrimitive(message)},"warnings":[$warns],"allowed_evidence_ids":[$allowed],"suggestions":[${suggestions.joinToString(",")}],"read_only":$readOnly,"applied":$applied}"""
    }

    private fun importResponseJson(
        importedCount: Int = 1,
        duplicateCount: Int = 1,
        items: List<String>,
    ): String = """{"ok":true,"imported_count":$importedCount,"duplicate_count":$duplicateCount,"items":[${items.joinToString(",")}]}"""

    private fun importItemJson(
        index: Int,
        status: String,
        snapshotId: Int? = index + 1,
        entityKey: String = "example_pack",
    ): String {
        val id = snapshotId?.toString() ?: "null"
        return """{"index":$index,"status":"$status","snapshot_id":$id,"source":"manual_import","entity_type":"pack","entity_key":"$entityKey","content_hash":"hash-$index"}"""
    }

    @Test
    fun emptyQueryStateAndNoAutomaticAiRequest(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val client = buildMockClient(records = records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/analytics" ->
                    HttpStatusCode.OK to queryResponseJson()
                else -> HttpStatusCode.NotFound to """{"detail":"unexpected request"}"""
            }
        }
        val controller = AnalyticsController()
        controller.updateClient(client)
        val state = controller.refresh()
        val result = assertNotNull(state.result)
        assertTrue(result.items.isEmpty())
        assertTrue(result.entities.isEmpty())
        assertTrue(result.suggestions.isEmpty())
        assertEquals(0, result.total)
        assertNull(state.error)
        assertFalse(state.unauthorized)
        assertEquals(1, records.size)
        assertEquals("GET", records[0].method)
        assertEquals("/api/v1/analytics", records[0].path)
        assertEquals("Bearer fake-token", records[0].authorization)
        assertTrue(records.none { it.path == "/api/v1/analytics/suggest" })
    }

    @Test
    fun missingMetricsStayNullAndExplicitZeroIsPreserved(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val snap = snapshotJson(
            entityType = "pack",
            entityKey = "pack_missing",
            metrics = mapOf("views" to 0, "installs" to null, "sends" to null, "shares" to null),
            missingMetrics = listOf("installs", "sends", "shares"),
        )
        val entity = entityJson(
            entityType = "pack",
            entityKey = "pack_missing",
            latestCumulative = snap,
            intervalTotals = mapOf("views" to null, "installs" to null, "sends" to null, "shares" to null),
            latestMetrics = mapOf("views" to 0, "installs" to null, "sends" to null, "shares" to null),
            missingMetrics = listOf("installs", "sends", "shares"),
        )
        val client = buildMockClient(records = records) { req ->
            if (req.method == "GET" && req.path == "/api/v1/analytics") {
                HttpStatusCode.OK to queryResponseJson(items = listOf(snap), entities = listOf(entity))
            } else {
                HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = AnalyticsController()
        controller.updateClient(client)
        val state = controller.refresh()
        val result = assertNotNull(state.result)
        val stored = result.items.single()
        assertEquals(0, stored.metrics["views"])
        assertNull(stored.metrics["installs"])
        assertEquals(setOf("installs", "sends", "shares"), stored.missingMetrics.toSet())
        val cells = metricCells(stored.entityType, stored.metrics, stored.missingMetrics)
        assertEquals("0", cells.first { it.name == "views" }.display)
        assertEquals("缺失（null）", cells.first { it.name == "installs" }.display)
        assertEquals("缺失（null）", analyticsMetricValue(stored.metrics, "sends"))
        val aggregate = result.entities.single()
        assertEquals("pack_missing", aggregate.entityKey)
        assertNull(aggregate.intervalTotals["views"])
        assertNull(aggregate.latestInterval)
        assertNotNull(aggregate.latestCumulative)
        assertTrue(analyticsSemanticsLabel("cumulative").contains("累计"))
        assertTrue(analyticsSemanticsLabel("interval").contains("区间"))
    }

    @Test
    fun importParserStrictlyValidatesDuplicatesAndConflicts(): Unit = runBlocking<Unit> {
        assertIs<ImportParseResult.Invalid>(AnalyticsImportParser.parse("   "))

        val sample = assertIs<ImportParseResult.Valid>(AnalyticsImportParser.parse(ANALYTICS_IMPORT_SAMPLE_JSON))
        assertEquals(2, sample.request.snapshots.size)
        assertEquals(0, sample.duplicateCount)
        assertEquals("2026-01-01T00:00:00Z", sample.request.snapshots[0].capturedAtUtc)

        val missingField = """{"snapshots":[{"source":"manual_import","entity_type":"pack","entity_key":"p1","semantics":"cumulative","metrics":{"views":1}}]}"""
        assertIs<ImportParseResult.Invalid>(AnalyticsImportParser.parse(missingField))

        val extraIdentity = """{"snapshots":[{"source":"manual_import","entity_type":"pack","entity_key":"p1","semantics":"cumulative","captured_at_utc":"2026-01-01T00:00:00Z","metrics":{"views":1},"username":"private"}]}"""
        assertIs<ImportParseResult.Invalid>(AnalyticsImportParser.parse(extraIdentity))

        val wrongMetric = """{"snapshots":[{"source":"manual_import","entity_type":"pack","entity_key":"p1","semantics":"cumulative","captured_at_utc":"2026-01-01T00:00:00Z","metrics":{"subscribers":1}}]}"""
        assertIs<ImportParseResult.Invalid>(AnalyticsImportParser.parse(wrongMetric))

        val naiveTime = """{"snapshots":[{"source":"manual_import","entity_type":"pack","entity_key":"p1","semantics":"cumulative","captured_at_utc":"2026-01-01T00:00:00","metrics":{"views":1}}]}"""
        assertIs<ImportParseResult.Invalid>(AnalyticsImportParser.parse(naiveTime))

        val intervalMissingWindow = """{"snapshots":[{"source":"manual_import","entity_type":"pack","entity_key":"p1","semantics":"interval","captured_at_utc":"2026-01-02T00:00:00Z","metrics":{"views":1}}]}"""
        assertIs<ImportParseResult.Invalid>(AnalyticsImportParser.parse(intervalMissingWindow))

        val cumulativeWithWindow = """{"snapshots":[{"source":"manual_import","entity_type":"pack","entity_key":"p1","semantics":"cumulative","captured_at_utc":"2026-01-01T00:00:00Z","window_start_utc":"2026-01-01T00:00:00Z","window_end_utc":"2026-01-02T00:00:00Z","metrics":{"views":1}}]}"""
        assertIs<ImportParseResult.Invalid>(AnalyticsImportParser.parse(cumulativeWithWindow))

        val duplicateBatch = """{"snapshots":[
            {"source":"manual_import","entity_type":"channel","entity_key":"@c","semantics":"cumulative","captured_at_utc":"2026-01-01T00:00:00Z","metrics":{"subscribers":5}},
            {"source":"manual_import","entity_type":"channel","entity_key":"@c","semantics":"cumulative","captured_at_utc":"2026-01-01T00:00:00+00:00","metrics":{"subscribers":5,"views":null}}
        ]}"""
        val parsedDuplicates = assertIs<ImportParseResult.Valid>(AnalyticsImportParser.parse(duplicateBatch))
        assertEquals(1, parsedDuplicates.duplicateCount)
        assertEquals(
            listOf("2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z"),
            parsedDuplicates.request.snapshots.map { it.capturedAtUtc },
        )

        val conflictBatch = """{"snapshots":[
            {"source":"manual_import","entity_type":"channel","entity_key":"@c","semantics":"cumulative","captured_at_utc":"2026-01-01T00:00:00Z","metrics":{"subscribers":5}},
            {"source":"manual_import","entity_type":"channel","entity_key":"@c","semantics":"cumulative","captured_at_utc":"2026-01-01T00:00:00Z","metrics":{"subscribers":9}}
        ]}"""
        val conflict = assertIs<ImportParseResult.Invalid>(AnalyticsImportParser.parse(conflictBatch))
        assertTrue(conflict.message.contains("冲突"))
        assertTrue(conflict.message.contains("409"))
    }

    @Test
    fun importRequiresSecondConfirmationAndReportsDuplicatesAndConflict(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        var conflictMode = false
        val client = buildMockClient(records = records) { req ->
            if (req.method == "POST" && req.path == "/api/v1/analytics/import") {
                if (conflictMode) {
                    HttpStatusCode.Conflict to """{"detail":"Conflicting duplicate analytics snapshot"}"""
                } else {
                    HttpStatusCode.OK to importResponseJson(
                        importedCount = 1,
                        duplicateCount = 1,
                        items = listOf(
                            importItemJson(0, "imported"),
                            importItemJson(1, "duplicate", snapshotId = 1, entityKey = "example_channel"),
                        ),
                    )
                }
            } else {
                HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = AnalyticsController()
        controller.updateClient(client)
        val parsed = assertIs<ImportParseResult.Valid>(AnalyticsImportParser.parse(ANALYTICS_IMPORT_SAMPLE_JSON))

        val refused = controller.importSnapshots(parsed.request, confirmed = false)
        assertIs<ImportOutcome.NotConfirmed>(refused)
        assertTrue(records.isEmpty())
        assertNull(controller.state.value.importResult)

        val imported = assertIs<ImportOutcome.Imported>(
            controller.importSnapshots(parsed.request, confirmed = true),
        )
        assertEquals(1, imported.response.importedCount)
        assertEquals(1, imported.response.duplicateCount)
        val post = records.single()
        assertEquals("POST", post.method)
        assertEquals("/api/v1/analytics/import", post.path)
        assertEquals("Bearer fake-token", post.authorization)
        val snapshots = post.jsonBody?.get("snapshots")
        assertNotNull(snapshots)
        assertTrue(post.body.contains("example_channel"))
        val state = controller.state.value
        assertFalse(state.importing)
        assertFalse(state.importConflict)
        assertNotNull(state.importResult)
        val notice = assertNotNull(state.importNotice)
        assertTrue(notice.contains("新增 1 条"))
        assertTrue(notice.contains("重复 1 条"))

        conflictMode = true
        val conflict = assertIs<ImportOutcome.Conflict>(
            controller.importSnapshots(parsed.request, confirmed = true),
        )
        assertTrue(conflict.message.contains("409"))
        val conflictState = controller.state.value
        assertTrue(conflictState.importConflict)
        assertNull(conflictState.importResult)
        assertNull(conflictState.importNotice)
        val conflictError = assertNotNull(conflictState.importError)
        assertTrue(conflictError.contains("整批"))
        assertTrue(conflictError.contains("回滚"))
        assertEquals(2, records.count { it.path == "/api/v1/analytics/import" })
    }

    @Test
    fun switchingServerClearsOldAnalyticsDataAndDiscardsStaleResponse(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val oldSnapshot = snapshotJson(snapshotId = 7, entityKey = "old_pack")
        val oldClient = buildMockClient(profileId = "p-old", records = records) { req ->
            if (req.method == "GET" && req.path == "/api/v1/analytics") {
                HttpStatusCode.OK to queryResponseJson(items = listOf(oldSnapshot), total = 1)
            } else {
                HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = AnalyticsController()
        controller.updateClient(oldClient)
        val loaded = controller.refresh()
        assertEquals(1, assertNotNull(loaded.result).items.size)
        assertEquals("p-old", loaded.profileId)

        controller.updateClient(null)
        assertNull(controller.state.value.result)
        assertNull(controller.state.value.profileId)
        assertTrue(controller.state.value.profileId == null)

        val newClient = buildMockClient(profileId = "p-new", records = records) { req ->
            if (req.method == "GET" && req.path == "/api/v1/analytics") {
                HttpStatusCode.OK to queryResponseJson()
            } else {
                HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        controller.updateClient(newClient)
        assertNull(controller.state.value.result)
        assertEquals("p-new", controller.state.value.profileId)
        val refetched = controller.refresh()
        assertTrue(assertNotNull(refetched.result).items.isEmpty())
        assertEquals("p-new", refetched.profileId)

        val gate = CompletableDeferred<ApiResult<AnalyticsQueryResponse>>()
        val slowClient = object : AnalyticsClient {
            override val profileId: String = "p-slow"
            override suspend fun importAnalytics(request: AnalyticsImportRequest): ApiResult<AnalyticsImportResponse> =
                ApiResult.Failure(ApiError.Network("unused"))
            override suspend fun queryAnalytics(query: AnalyticsQuery): ApiResult<AnalyticsQueryResponse> =
                gate.await()
            override suspend fun suggestAnalytics(request: AnalyticsSuggestRequest): ApiResult<AnalyticsSuggestResponse> =
                ApiResult.Failure(ApiError.Network("unused"))
        }
        val staleController = AnalyticsController()
        staleController.updateClient(slowClient)
        val job = launch(Dispatchers.Default) { staleController.refresh() }
        withTimeout(2_000) { staleController.state.first { it.loading } }
        staleController.updateClient(newClient)
        gate.complete(
            ApiResult.Success(
                TestJson.decodeFromString(
                    AnalyticsQueryResponse.serializer(),
                    queryResponseJson(items = listOf(snapshotJson(entityKey = "late_pack")), total = 1),
                ),
            ),
        )
        job.join()
        assertNull(staleController.state.value.result)
        assertEquals("p-new", staleController.state.value.profileId)
    }

    @Test
    fun aiSuggestionsRequireExplicitConsentAndDistinguishRulesFromFallback(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val client = buildMockClient(records = records) { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/analytics" ->
                    HttpStatusCode.OK to queryResponseJson()
                req.method == "POST" && req.path == "/api/v1/analytics/suggest" -> {
                    val useAi = req.boolField("use_ai") == true
                    if (useAi) {
                        HttpStatusCode.OK to suggestResponseJson(
                            mode = "rules",
                            aiRequested = true,
                            aiUsed = false,
                            aiStatus = "failed",
                            message = "AI analytics request failed; returned verifiable rule-based suggestions only.",
                            warnings = listOf("AI analytics request failed; returned verifiable rule-based suggestions only."),
                            suggestions = listOf(suggestionJson()),
                        )
                    } else {
                        HttpStatusCode.OK to suggestResponseJson(
                            mode = "rules",
                            aiRequested = false,
                            aiUsed = false,
                            aiStatus = "not_requested",
                            message = "Rule-based suggestions only; AI was not requested.",
                            suggestions = listOf(suggestionJson()),
                        )
                    }
                }
                else -> HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = AnalyticsController()
        controller.updateClient(client)
        controller.refresh()
        assertTrue(records.none { it.path == "/api/v1/analytics/suggest" })

        val refused = controller.requestSuggestions(useAi = true, aiConsent = false)
        assertIs<SuggestOutcome.AiConsentRequired>(refused)
        assertTrue(records.none { it.path == "/api/v1/analytics/suggest" })
        assertNull(controller.state.value.suggestion)

        val rules = assertIs<SuggestOutcome.Completed>(
            controller.requestSuggestions(
                useAi = false,
                entityType = "pack",
                entityKey = "pack_ab",
                source = "manual_import",
            ),
        )
        val rulesReq = records.single { it.path == "/api/v1/analytics/suggest" }
        assertEquals("POST", rulesReq.method)
        assertTrue(rulesReq.boolField("use_ai") == false)
        assertEquals("pack", rulesReq.stringField("entity_type"))
        assertEquals("pack_ab", rulesReq.stringField("entity_key"))
        assertEquals("manual_import", rulesReq.stringField("source"))
        assertEquals("Bearer fake-token", rulesReq.authorization)
        assertEquals("rules", rules.response.mode)
        assertFalse(rules.response.aiRequested)
        assertFalse(rules.response.aiUsed)
        assertEquals("rule", rules.response.suggestions.single().origin)
        assertTrue(analyticsSuggestionModeLabel(rules.response).contains("未调用 AI"))
        assertNull(analyticsAiFallbackNotice(rules.response))

        val fallback = assertIs<SuggestOutcome.Completed>(
            controller.requestSuggestions(useAi = true, aiConsent = true),
        )
        val aiReq = records.last { it.path == "/api/v1/analytics/suggest" }
        assertTrue(aiReq.boolField("use_ai") == true)
        assertEquals("rules", fallback.response.mode)
        assertTrue(fallback.response.aiRequested)
        assertFalse(fallback.response.aiUsed)
        assertEquals("failed", fallback.response.aiStatus)
        assertEquals("rule", fallback.response.suggestions.single().origin)
        assertTrue(analyticsSuggestionModeLabel(fallback.response).contains("回落"))
        val fallbackNotice = assertNotNull(analyticsAiFallbackNotice(fallback.response))
        assertTrue(fallbackNotice.contains("回落"))
        assertTrue(analyticsAiStatusLabel("unavailable_not_configured").contains("回落"))
        assertTrue(analyticsAiStatusLabel("rejected_out_of_bounds").contains("越界"))
        assertTrue(analyticsAiStatusLabel("skipped_no_source").contains("未调用"))
        assertEquals(2, records.count { it.path == "/api/v1/analytics/suggest" })

        val usedResponse = TestJson.decodeFromString(
            AnalyticsSuggestResponse.serializer(),
            suggestResponseJson(
                mode = "ai",
                aiRequested = true,
                aiUsed = true,
                aiStatus = "used",
                modelUsed = "fake/fake-model",
                suggestions = listOf(
                    suggestionJson(suggestionId = "rule:1", origin = "rule"),
                    suggestionJson(suggestionId = "ai:0", origin = "ai"),
                ),
            ),
        )
        assertTrue(analyticsSuggestionModeLabel(usedResponse).contains("AI"))
        assertNull(analyticsAiFallbackNotice(usedResponse))
        assertEquals(
            listOf("规则建议", "AI 建议"),
            usedResponse.suggestions.map { analyticsSuggestionOriginLabel(it.origin) },
        )
    }

    @Test
    fun queryEncodesFiltersAndRejectsInvalidUtcBeforeNetwork(): Unit = runBlocking<Unit> {
        val records = mutableListOf<MockHttpRequest>()
        val client = buildMockClient(records = records) { req ->
            if (req.method == "GET" && req.path == "/api/v1/analytics") {
                HttpStatusCode.OK to queryResponseJson()
            } else {
                HttpStatusCode.NotFound to """{"detail":"not found"}"""
            }
        }
        val controller = AnalyticsController()
        controller.updateClient(client)
        controller.refresh(
            AnalyticsQuery(
                entityType = "sticker",
                entityKey = "sid:101",
                source = "user_export",
                semantics = "interval",
                fromUtc = "2026-01-01T00:00:00+00:00",
                toUtc = "2026-01-02T00:00:00Z",
                limit = 50,
                offset = 5,
            ),
        )
        val query = records.single().query
        assertTrue(query.contains("entity_type=sticker"))
        assertTrue(query.contains("entity_key=sid%3A101"))
        assertTrue(query.contains("source=user_export"))
        assertTrue(query.contains("semantics=interval"))
        assertTrue(query.contains("from_utc=2026-01-01T00%3A00%3A00Z"))
        assertTrue(query.contains("to_utc=2026-01-02T00%3A00%3A00Z"))
        assertTrue(query.contains("limit=50"))
        assertTrue(query.contains("offset=5"))

        val before = records.size
        val invalidState = controller.refresh(
            AnalyticsQuery(fromUtc = "2026-01-01 00:00:00", toUtc = "2026-01-02T00:00:00Z"),
        )
        assertEquals(before, records.size)
        assertTrue(assertNotNull(invalidState.error).contains("UTC"))
    }
}
