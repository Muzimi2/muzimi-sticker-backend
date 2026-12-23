package io.muzimi.studio.shared.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class AndroidCsvLauncherHolder {
    var context: Context? = null
    var launcher: ActivityResultLauncher<String>? = null
    var pending: CompletableDeferred<Uri?>? = null
}

private class AndroidCsvSaver(
    private val holder: AndroidCsvLauncherHolder,
) : CsvSaver {
    override suspend fun saveCsv(suggestedName: String, content: String): CsvSaveResult {
        val context = holder.context ?: return CsvSaveResult.Failed("文件选择器不可用")
        val deferred = CompletableDeferred<Uri?>()
        if (holder.pending != null) return CsvSaveResult.Failed("已有保存操作进行中")
        holder.pending = deferred
        val launched = withContext(Dispatchers.Main.immediate) {
            val launcher = holder.launcher
            if (launcher == null) {
                false
            } else {
                runCatching { launcher.launch(suggestedName) }.isSuccess
            }
        }
        if (!launched) {
            holder.pending = null
            return CsvSaveResult.Failed("无法打开保存位置选择器")
        }
        val uri = deferred.await()
        holder.pending = null
        if (uri == null) return CsvSaveResult.Cancelled
        return withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openOutputStream(uri, "wt")?.use { output ->
                    output.write(content.toByteArray(Charsets.UTF_8))
                } ?: error("无法写入所选位置")
            }.fold(
                onSuccess = { CsvSaveResult.Saved(uri.toString()) },
                onFailure = { CsvSaveResult.Failed("保存 CSV 失败：${it.message ?: "写入错误"}") },
            )
        }
    }
}

@Composable
actual fun rememberCsvSaver(): CsvSaver {
    val context = LocalContext.current
    val holder = remember { AndroidCsvLauncherHolder() }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri ->
        val pending = holder.pending
        holder.pending = null
        pending?.complete(uri)
    }
    holder.context = context
    holder.launcher = launcher
    return remember(holder) { AndroidCsvSaver(holder) }
}
