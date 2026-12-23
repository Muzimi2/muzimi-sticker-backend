package io.muzimi.studio.shared.pack

import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.PackQuery
import io.muzimi.studio.shared.net.userMessage
import io.muzimi.studio.shared.review.apiErrorOrNull
import io.muzimi.studio.shared.review.successValueOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

/** Shared pack list state bound to one server profile; switching profiles clears old packs. */
class PackCatalogController {
    private val _state = MutableStateFlow(PackCatalogState())
    val state: StateFlow<PackCatalogState> = _state.asStateFlow()
    private val entry = Mutex()
    private var client: PackClient? = null
    private var generation: Long = 0L

    fun updateClient(next: PackClient?) {
        generation += 1
        client = next
        _state.value = PackCatalogState(profileId = next?.profileId)
    }

    fun invalidate() {
        generation += 1
        client = null
        _state.value = PackCatalogState()
    }

    suspend fun refresh(query: PackQuery = _state.value.query): PackCatalogState {
        val active = client ?: return _state.value
        val myGeneration = generation
        if (!entry.tryLock()) return _state.value
        try {
            if (active !== client || myGeneration != generation) return _state.value
            _state.value = _state.value.copy(query = query, loading = true, error = null)
            val result = active.listPacks(query)
            if (active !== client || myGeneration != generation) return _state.value
            val response = result.successValueOrNull()
            if (response == null) {
                val failure = result.apiErrorOrNull() ?: ApiError.Protocol("贴纸包列表响应无效")
                _state.value = _state.value.copy(
                    loading = false,
                    error = "加载贴纸包列表失败：${failure.userMessage()}",
                )
                return _state.value
            }
            _state.value = _state.value.copy(
                profileId = active.profileId,
                packs = response.items,
                total = response.total,
                loading = false,
                error = null,
            )
            return _state.value
        } finally {
            entry.unlock()
        }
    }
}
