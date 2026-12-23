package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.profile.ApiProfile
import io.muzimi.studio.shared.profile.ConnectionManager
import io.muzimi.studio.shared.profile.ConnectionMode
import io.muzimi.studio.shared.profile.ConnectionRoute
import io.muzimi.studio.shared.profile.ConnectionTestResult
import io.muzimi.studio.shared.profile.ProfileException
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    manager: ConnectionManager,
    onClose: () -> Unit,
    preferences: @Composable () -> Unit = {},
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    val state by manager.state.collectAsState()
    var editingId by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var baseUrl by remember { mutableStateOf("http://127.0.0.1:8000") }
    var token by remember { mutableStateOf("") }
    var remoteUrl by remember { mutableStateOf("") }
    var remoteToken by remember { mutableStateOf("") }
    var allowLanHttp by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var testResult by remember { mutableStateOf<ConnectionTestResult?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(manager) {
        try {
            manager.refreshProfiles()
        } catch (e: Exception) {
            notice = e.userNotice("无法读取连接档案")
        }
    }

    PlatformBackHandler(enabled = true, onBack = onClose)

    fun resetForm() {
        editingId = null
        name = ""
        baseUrl = "http://127.0.0.1:8000"
        token = ""
        remoteUrl = ""
        remoteToken = ""
        allowLanHttp = false
        testResult = null
        notice = null
    }

    fun saveForm() {
        if (busy) return
        scope.launch {
            busy = true
            val tokenArg: String? = if (editingId == null) token else token.ifEmpty { null }
            val result = manager.saveProfile(
                editingId, name, baseUrl, allowLanHttp, tokenArg, remoteUrl, remoteToken.ifEmpty { null },
            )
            busy = false
            result.onSuccess { saved ->
                editingId = saved.id
                baseUrl = saved.baseUrl
                remoteUrl = saved.remoteUrl.orEmpty()
                remoteToken = ""
                token = ""
                testResult = null
                notice = "已保存连接：${saved.name}（${saved.baseUrl}）"
            }.onFailure {
                notice = it.userNotice("保存失败")
            }
        }
    }

    fun testForm() {
        if (busy) return
        scope.launch {
            busy = true
            testResult = null
            val result = manager.testProfile(
                baseUrlRaw = baseUrl,
                allowLanHttp = allowLanHttp,
                profileId = editingId,
                tokenOverride = token.ifEmpty { null },
                remoteUrl = remoteUrl,
                remoteTokenOverride = remoteToken.ifEmpty { null },
            )
            testResult = result
            busy = false
        }
    }

    fun testSaved(profile: ApiProfile) {
        if (busy) return
        scope.launch {
            busy = true
            testResult = null
            testResult = manager.testProfile(
                baseUrlRaw = profile.baseUrl,
                allowLanHttp = profile.allowLanHttp,
                profileId = profile.id,
                remoteUrl = profile.remoteUrl,
            )
            busy = false
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings-screen"),
        color = palette.backgroundTop,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RoundIconButton(
                        description = "返回",
                        onClick = onClose,
                        modifier = Modifier.testTag("settings-back"),
                    ) {
                        ArrowLeftIcon(palette.textPrimary, Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "设置",
                            style = MaterialTheme.typography.headlineSmall,
                            color = palette.textPrimary,
                        )
                        Text(
                            text = "多连接档案 · 令牌独立加密存储 · 不写入日志",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textMuted,
                        )
                    }
                    if (state.isServerMode || state.isConnecting) {
                        TextButton(onClick = { manager.useSample() }) {
                            Text("返回示例", color = palette.primary)
                        }
                    }
                }

                preferences()
                (state.mode as? ConnectionMode.Server)?.let { server ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${server.profileName} · ${if (server.isRemote) "远程 HTTPS" else "本地 / 局域网"}\n${server.baseUrl}",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textPrimary,
                        )
                        TextButton(onClick = { manager.reconnect() }, enabled = !busy, modifier = Modifier.testTag("profile-reconnect")) {
                            Text("重新连接")
                        }
                    }
                }
                if (notice != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = palette.surfaceSoft,
                    ) {
                        Text(
                            text = notice.orEmpty(),
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textSecondary,
                        )
                    }
                }
                if (state.error != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = palette.dangerFill,
                    ) {
                        Text(
                            text = "最近连接错误：${state.error}",
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.dangerContent,
                        )
                    }
                }
                if (testResult != null) {
                    val result = testResult!!
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("connection-test-result"),
                        shape = RoundedCornerShape(16.dp),
                        color = if (result.ok) palette.successFill else palette.dangerFill,
                    ) {
                        Text(
                            text = result.message,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (result.ok) palette.successContent else palette.dangerContent,
                        )
                    }
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    color = palette.surface,
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (editingId == null) "新建连接" else "编辑连接",
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = palette.textPrimary,
                            )
                            TextButton(
                                onClick = { resetForm() },
                                enabled = !busy,
                                modifier = Modifier.testTag("profile-new"),
                            ) {
                                Text("新建", color = palette.primary)
                            }
                        }
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            enabled = !busy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("profile-name"),
                            label = { Text("连接名称") },
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = baseUrl,
                            onValueChange = { baseUrl = it; token = ""; testResult = null },
                            enabled = !busy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("profile-url"),
                            label = { Text("主地址（局域网 / 单地址 Base URL）") },
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = token,
                            onValueChange = { token = it; testResult = null },
                            enabled = !busy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("profile-token"),
                            label = { Text("Bearer 令牌") },
                            placeholder = {
                                Text(if (editingId == null) "本地开放模式可留空" else "留空沿用已存令牌")
                            },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "允许局域网明文 HTTP（仅私网）",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.textPrimary,
                                )
                                Text(
                                    text = "默认仅 https 或回环 http；更换地址不会沿用旧令牌。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.textMuted,
                                )
                            }
                            Switch(
                                checked = allowLanHttp,
                                onCheckedChange = { allowLanHttp = it; testResult = null },
                                enabled = !busy,
                                modifier = Modifier.testTag("profile-lan"),
                            )
                        }
                        if (allowLanHttp) {
                            Text("HTTP 会明文传输令牌，仅限可信网络。外出时请直接选 HTTPS。", color = palette.dangerContent, style = MaterialTheme.typography.labelSmall)
                        }
                        OutlinedTextField(
                            value = remoteUrl,
                            onValueChange = { remoteUrl = it; remoteToken = ""; testResult = null },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth().testTag("profile-remote-url"),
                            label = { Text("远程 HTTPS 地址（可选）") },
                            singleLine = true,
                        )
                        if (remoteUrl.isNotBlank()) {
                            OutlinedTextField(
                                value = remoteToken,
                                onValueChange = { remoteToken = it; testResult = null },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth().testTag("profile-remote-token"),
                                label = { Text("HTTPS 专用设备令牌") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                            )
                            Text(
                                "两端使用不同令牌。保存会联网核实同一服务；自动连接只在主地址网络失败时尝试 HTTPS，不重试写入。",
                                color = palette.textSecondary,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Button(
                                onClick = { saveForm() },
                                enabled = !busy,
                                modifier = Modifier.testTag("profile-save"),
                            ) {
                                Text(if (editingId == null) "保存连接" else "保存修改")
                            }
                            TextButton(
                                onClick = { testForm() },
                                enabled = !busy,
                                modifier = Modifier.testTag("profile-test"),
                            ) {
                                Text("测试连接")
                            }
                            if (editingId != null) {
                                TextButton(
                                        onClick = {
                                        val id = editingId
                                        if (id != null && !busy) {
                                            scope.launch {
                                                busy = true
                                                val result = manager.clearToken(id)
                                                busy = false
                                                result.onSuccess {
                                                    token = ""
                                                    testResult = null
                                                    remoteToken = ""
                                                    notice = "已清除本机令牌。撤销设备授权还需在服务端移除对应令牌并重启。"
                                                }.onFailure {
                                                    notice = it.userNotice("清除令牌失败")
                                                }
                                            }
                                        }
                                    },
                                    enabled = !busy,
                                    modifier = Modifier.testTag("profile-clear-token"),
                                ) {
                                    Text("清除令牌")
                                }
                            }
                        }
                        if (busy) {
                            Text(
                                text = "处理中…",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textMuted,
                            )
                        }
                    }
                }

                Text(
                    text = "已保存连接（${state.profiles.size}）",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.textPrimary,
                )

                if (state.profiles.isEmpty()) {
                    Text(
                        text = "暂无连接档案。可先使用本地审核台示例模式，或在上方保存第一个连接。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textSecondary,
                    )
                }

                state.profiles.forEach { profile ->
                    val active = (state.mode as? ConnectionMode.Server)?.profileId == profile.id
                    val connecting = state.connectingProfileId == profile.id
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("profile-row-${profile.id}"),
                        shape = RoundedCornerShape(20.dp),
                        color = palette.surface,
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = profile.name,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = palette.textPrimary,
                                )
                                when {
                                    active -> ServerBadge("已连接")
                                    connecting -> ServerBadge("连接中")
                                    else -> Unit
                                }
                            }
                            Text(
                                text = profile.remoteUrl?.let { "${profile.baseUrl}\n$it · 已核实同一服务" } ?: profile.baseUrl,
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textMuted,
                            )
                            Text(
                                text = if (profile.allowLanHttp) "允许局域网明文 HTTP" else "仅 HTTPS / 回环 HTTP",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textMuted,
                            )
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    onClick = {
                                        editingId = profile.id
                                        name = profile.name
                                        baseUrl = profile.baseUrl
                                        remoteUrl = profile.remoteUrl.orEmpty()
                                        remoteToken = ""
                                        allowLanHttp = profile.allowLanHttp
                                        token = ""
                                        testResult = null
                                        notice = "编辑连接：令牌留空则沿用已存令牌；地址变更后不会沿用。"
                                    },
                                    enabled = !busy,
                                    modifier = Modifier.testTag("profile-edit-${profile.id}"),
                                ) {
                                    Text("编辑", color = palette.primary)
                                }
                                Button(
                                    onClick = {
                                        manager.connect(profile)
                                        onClose()
                                    },
                                    enabled = !busy && !connecting,
                                    modifier = Modifier.testTag("profile-connect-${profile.id}"),
                                ) {
                                    Text(if (profile.remoteUrl != null) "自动连接" else if (active) "重新连接" else "连接")
                                }
                                if (profile.remoteUrl != null) {
                                    TextButton(
                                        onClick = { manager.connect(profile, ConnectionRoute.PRIMARY) },
                                        enabled = !busy && !connecting,
                                        modifier = Modifier.testTag("profile-use-local-${profile.id}"),
                                    ) { Text("仅局域网") }
                                    TextButton(
                                        onClick = { manager.connect(profile, ConnectionRoute.REMOTE) },
                                        enabled = !busy && !connecting,
                                        modifier = Modifier.testTag("profile-use-remote-${profile.id}"),
                                    ) { Text("仅 HTTPS") }
                                }
                                TextButton(
                                    onClick = { testSaved(profile) },
                                    enabled = !busy,
                                    modifier = Modifier.testTag("profile-test-${profile.id}"),
                                ) {
                                    Text("测试连接", color = palette.secondary)
                                }
                                TextButton(
                                    onClick = {
                                        if (!busy) {
                                            scope.launch {
                                                busy = true
                                                val result = manager.deleteProfile(profile.id)
                                                busy = false
                                                result.onSuccess {
                                                    if (editingId == profile.id) resetForm()
                                                    notice = "已删除连接：${profile.name}"
                                                }.onFailure {
                                                    notice = it.userNotice("删除失败")
                                                }
                                            }
                                        }
                                    },
                                    enabled = !busy,
                                    modifier = Modifier.testTag("profile-delete-${profile.id}"),
                                ) {
                                    Text("删除", color = palette.dangerContent)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(18.dp))
            }
        }
    }
}

private fun Throwable.userNotice(fallback: String): String =
    (this as? ProfileException)?.message?.takeIf { it.isNotBlank() } ?: fallback
