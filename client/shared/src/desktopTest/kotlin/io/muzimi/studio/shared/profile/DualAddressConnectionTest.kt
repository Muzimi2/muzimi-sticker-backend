package io.muzimi.studio.shared.profile

import io.muzimi.studio.shared.api.generated.DraftListResponse
import io.muzimi.studio.shared.api.generated.HealthResponse
import io.muzimi.studio.shared.api.generated.StatusResponse
import io.muzimi.studio.shared.net.ApiBaseUrl
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.DraftQuery
import io.muzimi.studio.shared.net.StudioApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class DualMemoryStorage : ProfileStorage {
    var profileJson: String? = null
    val secrets = linkedMapOf<String, String>()
    override suspend fun loadProfileJson(): String? = profileJson
    override suspend fun saveProfileJson(json: String) {
        profileJson = json
    }
    override suspend fun loadSecret(profileId: String, canonicalUrl: String): String? =
        secrets["$profileId|$canonicalUrl"]
    override suspend fun saveSecret(profileId: String, canonicalUrl: String, token: String) {
        secrets["$profileId|$canonicalUrl"] = token
    }
    override suspend fun deleteSecret(profileId: String, canonicalUrl: String) {
        secrets.remove("$profileId|$canonicalUrl")
    }
}

class DualAddressConnectionTest {
    private fun fakeApi(
        base: ApiBaseUrl,
        token: String?,
        seen: MutableList<Pair<String, String?>>,
        instanceId: String?,
        failNetwork: Boolean,
    ): StudioApi = object : StudioApi {
        override suspend fun health(): ApiResult<HealthResponse> = ApiResult.Success(HealthResponse())
        override suspend fun status(): ApiResult<StatusResponse> {
            seen += base.origin to token
            if (failNetwork) return ApiResult.Failure(ApiError.Network("lan down"))
            if (token.isNullOrBlank()) return ApiResult.Failure(ApiError.Unauthorized(401, "missing"))
            return ApiResult.Success(
                StatusResponse(authMode = "bearer", instanceId = instanceId),
            )
        }
        override suspend fun listDrafts(query: DraftQuery): ApiResult<DraftListResponse> =
            ApiResult.Success(DraftListResponse())

        override suspend fun getDraft(draftKey: String) = throw UnsupportedOperationException()
    }

    private suspend fun awaitServer(manager: ConnectionManager): ConnectionState {
        val deadline = System.currentTimeMillis() + 4_000
        while (System.currentTimeMillis() < deadline) {
            val state = manager.state.value
            if (state.mode is ConnectionMode.Server && state.connectingProfileId == null) return state
            if (!state.isConnecting && state.error != null) return state
            delay(20)
        }
        return manager.state.value
    }

    @Test
    fun autoRouteFallsBackToHttpsWithItsOwnToken() = runBlocking {
        val storage = DualMemoryStorage()
        val repository = ProfileRepository(storage)
        val saved = repository.save(
            editingId = null,
            name = "家与云",
            baseUrl = "http://192.168.1.20:8000",
            allowLanHttp = true,
            token = "lan-token",
            remoteUrl = "https://studio.example.com",
            remoteToken = "https-token",
            verifiedInstanceId = "inst-1",
        )
        assertEquals("http://192.168.1.20:8000", saved.baseUrl)
        assertEquals("https://studio.example.com", saved.remoteUrl)
        assertFalse(storage.profileJson.orEmpty().contains("lane-token"))
        assertFalse(storage.profileJson.orEmpty().contains("https-token"))
        assertTrue(storage.secrets.values.containsAll(listOf("lan-token", "https-token")))

        val seen = mutableListOf<Pair<String, String?>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = ConnectionManager(
            repository = repository,
            apiFactory = { base, token ->
                val isLan = base.origin == "http://192.168.1.20:8000"
                fakeApi(base, token, seen, "inst-1", failNetwork = isLan)
            },
            scope = scope,
        )
        try {
            manager.refreshProfiles()
            manager.connect(saved, ConnectionRoute.AUTO)
            val state = withTimeout(5_000) { awaitServer(manager) }
            val mode = state.mode as? ConnectionMode.Server
            assertTrue(mode != null, "expected server mode, got ${state.mode} error=${state.error}")
            assertEquals("https://studio.example.com", mode!!.baseUrl)
            assertTrue(mode.isRemote)
            assertEquals(
                listOf(
                    "http://192.168.1.20:8000" to "lan-token",
                    "https://studio.example.com" to "https-token",
                ),
                seen.toList(),
            )

            // Explicit LAN route does not silently switch to the HTTPS endpoint.
            manager.useSample()
            seen.clear()
            manager.connect(saved, ConnectionRoute.PRIMARY)
            val primary = withTimeout(5_000) { awaitServer(manager) }
            assertTrue(primary.mode is ConnectionMode.Sample)
            assertTrue(seen.none { it.first == "https://studio.example.com" })
        } finally {
            manager.close()
            scope.cancel()
        }
    }

    @Test
    fun mismatchedRemoteInstanceStopsConnection() = runBlocking {
        val storage = DualMemoryStorage()
        val repository = ProfileRepository(storage)
        val saved = repository.save(
            editingId = null,
            name = "双地址",
            baseUrl = "http://192.168.1.20:8000",
            allowLanHttp = true,
            token = "lan-token",
            remoteUrl = "https://studio.example.com",
            remoteToken = "https-token",
            verifiedInstanceId = "inst-1",
        )
        val seen = mutableListOf<Pair<String, String?>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = ConnectionManager(
            repository = repository,
            apiFactory = { base, token ->
                fakeApi(base, token, seen, instanceId = "inst-other", failNetwork = false)
            },
            scope = scope,
        )
        try {
            manager.connect(saved, ConnectionRoute.REMOTE)
            val state = withTimeout(5_000) { awaitServer(manager) }
            assertTrue(state.mode is ConnectionMode.Sample)
            assertTrue(state.error.orEmpty().contains("实例"))
        } finally {
            manager.close()
            scope.cancel()
        }
    }
}
