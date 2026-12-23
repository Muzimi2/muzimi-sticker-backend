package io.muzimi.studio.shared.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class DesktopCsvSaver : CsvSaver {
    override suspend fun saveCsv(suggestedName: String, content: String): CsvSaveResult =
        withContext(Dispatchers.IO) {
            val dialog = FileDialog(null as Frame?, "保存贴纸包 CSV", FileDialog.SAVE)
            dialog.file = suggestedName
            dialog.isVisible = true
            val selected = dialog.file
            val directory = dialog.directory
            dialog.dispose()
            if (selected.isNullOrBlank() || directory.isNullOrBlank()) {
                return@withContext CsvSaveResult.Cancelled
            }
            val target = File(directory, selected)
            runCatching {
                target.writeText(content, Charsets.UTF_8)
            }.fold(
                onSuccess = { CsvSaveResult.Saved(target.absolutePath) },
                onFailure = { CsvSaveResult.Failed("保存 CSV 失败：${it.message ?: "写入错误"}") },
            )
        }
}

@Composable
actual fun rememberCsvSaver(): CsvSaver = remember { DesktopCsvSaver() }
