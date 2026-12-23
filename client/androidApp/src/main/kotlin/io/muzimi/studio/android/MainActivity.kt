package io.muzimi.studio.android

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import io.muzimi.studio.shared.AppForegroundState
import io.muzimi.studio.shared.StudioPlatform
import io.muzimi.studio.shared.ui.StudioApp
import io.muzimi.studio.shared.upload.SharedIntake
import io.muzimi.studio.shared.upload.UploadFile
import io.muzimi.studio.shared.upload.UploadStream
import java.io.IOException
import java.io.InputStream

class MainActivity : ComponentActivity() {
    private val foreground = AppForegroundState(true)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        handleShareIntent(intent)
        setContent {
            StudioApp(
                platform = StudioPlatform.Android,
                foreground = foreground.state,
                onDarkThemeChanged = { darkTheme ->
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !darkTheme
                        isAppearanceLightNavigationBars = !darkTheme
                    }
                },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        foreground.update(true)
    }

    override fun onStop() {
        foreground.update(false)
        super.onStop()
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> singleUri(intent)?.let { listOf(it) }.orEmpty()
            Intent.ACTION_SEND_MULTIPLE -> multipleUris(intent)
            else -> return
        }
        if (uris.isEmpty()) return
        val files = uris.mapNotNull { uri -> uploadFileFor(uri) }
        if (files.isNotEmpty()) SharedIntake.submit(files)
    }

    private fun singleUri(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }

    private fun multipleUris(intent: Intent): List<Uri> =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
        }

    private fun uploadFileFor(uri: Uri): UploadFile? {
        val resolver = contentResolver
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index < 0) null else cursor.getString(index)
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "shared"
        val size = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index < 0 || cursor.isNull(index)) null else cursor.getLong(index)
            }
        }.getOrNull()?.takeIf { it >= 0L }
        return UploadFile(name = name, sizeBytes = size) {
            val input = resolver.openInputStream(uri) ?: throw IOException("无法打开分享的文件")
            object : UploadStream {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    input.read(buffer, offset, length)

                override fun close() {
                    input.close()
                }
            }
        }
    }
}
