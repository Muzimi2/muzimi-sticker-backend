package io.muzimi.studio.shared.ui

import androidx.compose.runtime.Composable

sealed interface CsvSaveResult {
    data class Saved(val location: String) : CsvSaveResult
    data object Cancelled : CsvSaveResult
    data class Failed(val message: String) : CsvSaveResult
}

interface CsvSaver {
    suspend fun saveCsv(suggestedName: String, content: String): CsvSaveResult
}

@Composable
expect fun rememberCsvSaver(): CsvSaver
