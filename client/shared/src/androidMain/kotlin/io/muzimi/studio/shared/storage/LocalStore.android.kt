package io.muzimi.studio.shared.storage

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
actual fun rememberLocalStore(): LocalStore {
    val context = LocalContext.current.applicationContext
    return remember(context) { AndroidLocalStore(context) }
}

private class AndroidLocalStore(context: Context) : LocalStore {
    private val prefs = context.getSharedPreferences("muzimi_local_v1", Context.MODE_PRIVATE)

    override suspend fun getString(key: String): String? = withContext(Dispatchers.IO) {
        prefs.getString(key, null)
    }

    override suspend fun putString(key: String, value: String) {
        withContext(Dispatchers.IO) {
            prefs.edit().putString(key, value).commit()
        }
    }

    override suspend fun remove(key: String) {
        withContext(Dispatchers.IO) {
            prefs.edit().remove(key).commit()
        }
    }
}
