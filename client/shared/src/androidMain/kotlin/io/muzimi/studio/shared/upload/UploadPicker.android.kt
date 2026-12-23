package io.muzimi.studio.shared.upload

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class AndroidUploadLauncherHolder {
    var context: Context? = null
    var galleryLauncher: ActivityResultLauncher<PickVisualMediaRequest>? = null
    var documentLauncher: ActivityResultLauncher<Array<String>>? = null
    var pending: CompletableDeferred<List<Uri>?>? = null

    fun begin(): CompletableDeferred<List<Uri>?>? {
        if (pending != null) return null
        val deferred = CompletableDeferred<List<Uri>?>()
        pending = deferred
        return deferred
    }

    fun complete(uris: List<Uri>?) {
        val deferred = pending
        pending = null
        deferred?.complete(uris)
    }
}

private class ContentUploadStream(private val input: InputStream) : UploadStream {
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        input.read(buffer, offset, length)

    override fun close() {
        input.close()
    }
}

private class AndroidUploadPicker(private val holder: AndroidUploadLauncherHolder) : UploadPicker {
    override suspend fun pickGallery(): UploadPickResult {
        val context = holder.context ?: return UploadPickResult.Failed("文件选择器不可用")
        val deferred = holder.begin() ?: return UploadPickResult.Failed("已有选择操作进行中")
        val launched = withContext(Dispatchers.Main.immediate) {
            val launcher = holder.galleryLauncher
            if (launcher == null) {
                false
            } else {
                runCatching {
                    launcher.launch(
                        PickVisualMediaRequest.Builder()
                            .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            .build(),
                    )
                }.isSuccess
            }
        }
        if (!launched) {
            if (holder.pending === deferred) holder.pending = null
            return UploadPickResult.Failed("无法打开相册选择器")
        }
        val uris = deferred.await() ?: return UploadPickResult.Failed("相册选择失败")
        if (uris.isEmpty()) return UploadPickResult.Cancelled
        return resolvePicked(context, uris)
    }

    override suspend fun pickDocuments(): UploadPickResult {
        val context = holder.context ?: return UploadPickResult.Failed("文件选择器不可用")
        val deferred = holder.begin() ?: return UploadPickResult.Failed("已有选择操作进行中")
        val launched = withContext(Dispatchers.Main.immediate) {
            val launcher = holder.documentLauncher
            if (launcher == null) {
                false
            } else {
                runCatching {
                    launcher.launch(
                        arrayOf(
                            "image/*",
                            "application/zip",
                            "application/x-zip-compressed",
                            "application/octet-stream",
                        ),
                    )
                }.isSuccess
            }
        }
        if (!launched) {
            if (holder.pending === deferred) holder.pending = null
            return UploadPickResult.Failed("无法打开系统文件选择器")
        }
        val uris = deferred.await() ?: return UploadPickResult.Failed("系统文件选择失败")
        if (uris.isEmpty()) return UploadPickResult.Cancelled
        return resolvePicked(context, uris)
    }

    private suspend fun resolvePicked(context: Context, uris: List<Uri>): UploadPickResult =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val files = runCatching {
                uris.map { uri ->
                    val name = queryDisplayName(resolver, uri)
                        ?: uri.lastPathSegment?.substringAfterLast('/')
                        ?: "upload"
                    val size = querySize(resolver, uri)
                    UploadFile(name = name, sizeBytes = size) {
                        val input = resolver.openInputStream(uri)
                            ?: throw IOException("无法打开所选文件")
                        ContentUploadStream(input)
                    }
                }
            }.getOrElse { error ->
                return@withContext UploadPickResult.Failed("读取所选文件失败：${error.message ?: "请重试"}")
            }
            if (files.isEmpty()) UploadPickResult.Failed("未选择文件") else UploadPickResult.Picked(files)
        }

    private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? {
        return runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index < 0) null else cursor.getString(index)
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun querySize(resolver: ContentResolver, uri: Uri): Long? {
        val queried = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index < 0 || cursor.isNull(index)) null else cursor.getLong(index)
            }
        }.getOrNull()
        if (queried != null && queried >= 0L) return queried
        return runCatching {
            resolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
                descriptor.length.takeIf { it >= 0L }
            }
        }.getOrNull()
    }
}

@Composable
actual fun rememberUploadPicker(): UploadPicker {
    val context = LocalContext.current
    val holder = remember { AndroidUploadLauncherHolder() }
    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(),
    ) { uris -> holder.complete(uris) }
    val documentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> holder.complete(uris) }
    holder.context = context.applicationContext
    holder.galleryLauncher = galleryLauncher
    holder.documentLauncher = documentLauncher
    return remember(holder) { AndroidUploadPicker(holder) }
}
