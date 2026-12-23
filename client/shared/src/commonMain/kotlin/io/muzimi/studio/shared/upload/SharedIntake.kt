package io.muzimi.studio.shared.upload

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Files handed to the app by Android share intents or Windows drag/drop and clipboard paste. */
object SharedIntake {
    private val _pending = MutableStateFlow<List<UploadFile>>(emptyList())
    val pending: StateFlow<List<UploadFile>> = _pending.asStateFlow()

    fun submit(files: List<UploadFile>) {
        if (files.isNotEmpty()) _pending.value = files
    }

    fun consume(): List<UploadFile> {
        val value = _pending.value
        _pending.value = emptyList()
        return value
    }

    fun clear() {
        _pending.value = emptyList()
    }
}
