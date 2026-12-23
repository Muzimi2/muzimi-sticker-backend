package io.muzimi.studio.shared

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Platform-provided foreground flag. Background releases subscriptions; foreground rechecks. */
class AppForegroundState(initial: Boolean = true) {
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<Boolean> = _state.asStateFlow()

    fun update(foreground: Boolean) {
        _state.value = foreground
    }
}
