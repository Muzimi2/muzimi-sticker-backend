package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.StudioPlatform
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.PackCsvQuery
import io.muzimi.studio.shared.net.userMessage
import io.muzimi.studio.shared.pack.EditablePackItem
import io.muzimi.studio.shared.pack.PackCatalogController
import io.muzimi.studio.shared.pack.PackEditor
import io.muzimi.studio.shared.pack.PackEditorState
import io.muzimi.studio.shared.pack.PackLifecycle
import io.muzimi.studio.shared.pack.PackSyncGate
import io.muzimi.studio.shared.pack.PackSyncJobSource
import io.muzimi.studio.shared.pack.itemRemoteStatusLabel
import io.muzimi.studio.shared.pack.packLifecycle
import io.muzimi.studio.shared.pack.packStatusLabel
import io.muzimi.studio.shared.profile.ConnectionManager
import io.muzimi.studio.shared.profile.ConnectionMode
import kotlinx.coroutines.launch

@Composable
fun PackLibraryScreen(
    platform: StudioPlatform,
    manager: ConnectionManager,
    darkTheme: Boolean,
    onThemeToggle: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    val connectionState by manager.state.collectAsState()
    val serverMode = connectionState.mode as? ConnectionMode.Server
    val profileId = serverMode?.profileId
    val catalog = remember { PackCatalogController() }
    val catalogState by catalog.state.collectAsState()
    val mediaSession: MediaSession? = if (serverMode != null) manager.activeMediaSession() else null
    val csvSaver = rememberCsvSaver()
    var csvBusy by remember { mutableStateOf(false) }
    var csvMessage by remember { mutableStateOf<String?>(null) }
    var actionMessage by remember { mutableStateOf<String?>(null) }
    var selectedPackId by remember { mutableStateOf<String?>(null) }
    var editor by remember { mutableStateOf<PackEditor?>(null) }
    var syncGate by remember { mutableStateOf<PackSyncGate?>(null) }
    var showSyncDialog by remember { mutableStateOf(false) }

    fun resetForProfile() {
        catalog.updateClient(null)
        selectedPackId = null
        editor?.invalidate("连接已切换，已作废编辑")
        editor = null
        syncGate?.invalidate("连接已切换，已作废同步")
        syncGate = null
        showSyncDialog = false
        actionMessage = null
    }

    LaunchedEffect(profileId, connectionState.isConnecting) {
        if (profileId == null || connectionState.isConnecting) {
            resetForProfile()
        } else {
            val client = manager.activePackClient()
            selectedPackId = null
            editor?.invalidate("连接已切换，已作废编辑")
            editor = null
            syncGate?.invalidate("连接已切换，已作废同步")
            syncGate = null
            showSyncDialog = false
            actionMessage = null
            catalog.updateClient(client)
            if (client != null) catalog.refresh()
        }
    }

    fun openPack(packId: String) {
        val client = manager.activePackClient() ?: return
        selectedPackId = packId
        editor?.invalidate("已切换贴纸包")
        syncGate?.invalidate("已切换贴纸包")
        syncGate = null
        showSyncDialog = false
        actionMessage = null
        val nextEditor = PackEditor(client, packId)
        editor = nextEditor
        scope.launch { nextEditor.load() }
    }

    fun exportCsv() {
        val client = manager.activePackClient()
        if (client == null || csvBusy) return
        scope.launch {
            csvBusy = true
            csvMessage = null
            when (val result = client.downloadPackCsv(PackCsvQuery())) {
                is ApiResult.Success -> {
                    csvMessage = when (val saved = csvSaver.saveCsv("muzimi_packs.csv", result.value)) {
                        is CsvSaveResult.Saved -> "CSV 已保存到：${saved.location}"
                        is CsvSaveResult.Cancelled -> "已取消保存 CSV"
                        is CsvSaveResult.Failed -> saved.message
                    }
                }
                is ApiResult.Failure -> csvMessage = "导出 CSV 失败：${result.error.userMessage()}"
            }
            csvBusy = false
        }
    }

    fun openSync() {
        val client = manager.activePackClient() ?: return
        val packId = selectedPackId ?: return
        val jobClient = manager.activeJobClient()
        syncGate?.invalidate("重新打开同步预检")
        val gate = PackSyncGate(
            client = client,
            packId = packId,
            jobSource = jobClient?.let { jobs ->
                PackSyncJobSource { jobId -> jobs.getJob(jobId) }
            },
            pollIntervalMillis = 1_000L,
        )
        syncGate = gate
        showSyncDialog = true
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(listOf(palette.backgroundTop, palette.backgroundBottom)),
            ),
    ) {
        val wide = maxWidth >= 900.dp
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            PackHeader(
                profileLabel = serverMode?.profileName,
                darkTheme = darkTheme,
                onThemeToggle = onThemeToggle,
                onOpenSettings = onOpenSettings,
                onRefresh = {
                    scope.launch {
                        val client = manager.activePackClient() ?: return@launch
                        catalog.updateClient(client)
                        catalog.refresh()
                    }
                },
                onExportCsv = ::exportCsv,
                csvBusy = csvBusy,
            )
            val notice = csvMessage
            if (!notice.isNullOrBlank()) {
                InfoBanner(text = notice, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            val actionNotice = actionMessage
            if (!actionNotice.isNullOrBlank()) {
                InfoBanner(text = actionNotice, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            if (serverMode == null) {
                OfflinePackBody(onOpenSettings = onOpenSettings, modifier = Modifier.fillMaxSize())
            } else if (wide) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    PackListPane(
                        state = catalogState,
                        selectedPackId = selectedPackId,
                        onSelect = ::openPack,
                        modifier = Modifier
                            .width(330.dp)
                            .fillMaxHeight(),
                    )
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(palette.outline),
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    ) {
                        PackDetailHost(
                            editor = editor,
                            mediaSession = mediaSession,
                            onSaveBatch = { active ->
                                scope.launch {
                                    val result = active.saveBatch()
                                    if (result.error == null) {
                                        syncGate?.invalidate("贴纸包内容已变更，请重新预检")
                                        actionMessage = result.notice
                                    }
                                }
                            },
                            onSaveStickerTags = { active, itemKey ->
                                scope.launch {
                                    val result = active.saveStickerTags(itemKey)
                                    if (result.error == null) {
                                        syncGate?.invalidate("贴纸包内容已变更，请重新预检")
                                        actionMessage = result.notice
                                    }
                                }
                            },
                            onOpenSync = ::openSync,
                        )
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    PackListPane(
                        state = catalogState,
                        selectedPackId = selectedPackId,
                        onSelect = ::openPack,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 230.dp),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(palette.outline),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    ) {
                        PackDetailHost(
                            editor = editor,
                            mediaSession = mediaSession,
                            onSaveBatch = { active ->
                                scope.launch {
                                    val result = active.saveBatch()
                                    if (result.error == null) {
                                        syncGate?.invalidate("贴纸包内容已变更，请重新预检")
                                        actionMessage = result.notice
                                    }
                                }
                            },
                            onSaveStickerTags = { active, itemKey ->
                                scope.launch {
                                    val result = active.saveStickerTags(itemKey)
                                    if (result.error == null) {
                                        syncGate?.invalidate("贴纸包内容已变更，请重新预检")
                                        actionMessage = result.notice
                                    }
                                }
                            },
                            onOpenSync = ::openSync,
                        )
                    }
                }
            }
        }
    }

    val activeGate = syncGate
    if (showSyncDialog && activeGate != null) {
        val title = editor?.state?.value?.title ?: selectedPackId ?: "贴纸包"
        PackSyncDialog(
            gate = activeGate,
            packTitle = title,
            onDismiss = {
                activeGate.invalidate("用户关闭同步预检")
                showSyncDialog = false
                syncGate = null
            },
        )
    }
}

@Composable
private fun PackHeader(
    profileLabel: String?,
    darkTheme: Boolean,
    onThemeToggle: () -> Unit,
    onOpenSettings: () -> Unit,
    onRefresh: () -> Unit,
    onExportCsv: () -> Unit,
    csvBusy: Boolean,
) {
    val palette = studioPalette()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "贴纸库",
                style = MaterialTheme.typography.headlineSmall,
                color = palette.textPrimary,
            )
            Text(
                text = profileLabel?.let { "服务器：$it" } ?: "未连接服务器",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
            TextButton(onClick = onRefresh, enabled = profileLabel != null) { Text("刷新") }
            TextButton(onClick = onExportCsv, enabled = profileLabel != null && !csvBusy) {
                Text(if (csvBusy) "导出中…" else "导出 CSV")
            }
            TextButton(onClick = onThemeToggle) { Text(if (darkTheme) "浅色" else "深色") }
            TextButton(onClick = onOpenSettings) { Text("设置") }
        }
    }
}

@Composable
private fun OfflinePackBody(onOpenSettings: () -> Unit, modifier: Modifier = Modifier) {
    val palette = studioPalette()
    Column(
        modifier = modifier.padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "连接服务器后浏览真实贴纸库",
            style = MaterialTheme.typography.titleMedium,
            color = palette.textPrimary,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "贴纸包列表、详情、标签与同步都会使用当前连接档案；不会展示示例生产数据。",
            style = MaterialTheme.typography.bodyMedium,
            color = palette.textSecondary,
        )
        Spacer(Modifier.height(12.dp))
        Button(onClick = onOpenSettings) { Text("打开连接设置") }
    }
}

@Composable
private fun PackListPane(
    state: io.muzimi.studio.shared.pack.PackCatalogState,
    selectedPackId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Column(modifier = modifier) {
        Text(
            text = "贴纸包（${state.total}）",
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            style = MaterialTheme.typography.titleSmall,
            color = palette.textSecondary,
        )
        val error = state.error
        if (!error.isNullOrBlank()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                shape = RoundedCornerShape(14.dp),
                color = palette.warningFill,
            ) {
                Text(
                    text = error,
                    modifier = Modifier.padding(10.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.warningContent,
                )
            }
        }
        if (state.loading && state.packs.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(26.dp), color = palette.primary)
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    horizontal = 12.dp,
                    vertical = 6.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.packs.isEmpty()) {
                    item("empty") {
                        Text(
                            text = if (state.loading) "正在加载贴纸包…" else "暂无贴纸包",
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textMuted,
                        )
                    }
                }
                items(state.packs, key = { it.packId }) { pack ->
                    val selected = pack.packId == selectedPackId
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(if (selected) palette.surfaceSoft else palette.surface)
                            .clickable { onSelect(pack.packId) }
                            .testTag("pack-row-${pack.packId}")
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = pack.title.ifBlank { pack.packId },
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = palette.textPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.width(8.dp))
                            PackStatusPill(pack.status)
                        }
                        Text(
                            text = listOf(pack.characterName, pack.artistName, "${pack.stickerCount} 张")
                                .filter { it.isNotBlank() }
                                .joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = packStatusLabel(pack.status),
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textMuted,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PackStatusPill(status: String) {
    val palette = studioPalette()
    val (fill, content) = when (packLifecycle(status)) {
        PackLifecycle.PLANNED -> palette.warningFill to palette.warningContent
        PackLifecycle.SYNCED -> palette.successFill to palette.successContent
        PackLifecycle.UNKNOWN -> palette.surfaceSoft to palette.textSecondary
    }
    Surface(shape = RoundedCornerShape(999.dp), color = fill) {
        Text(
            text = when (packLifecycle(status)) {
                PackLifecycle.PLANNED -> "planned"
                PackLifecycle.SYNCED -> "synced"
                PackLifecycle.UNKNOWN -> "未知"
            },
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            color = content,
        )
    }
}

@Composable
private fun PackDetailHost(
    editor: PackEditor?,
    mediaSession: MediaSession?,
    onSaveBatch: (PackEditor) -> Unit,
    onSaveStickerTags: (PackEditor, String) -> Unit,
    onOpenSync: () -> Unit,
) {
    val palette = studioPalette()
    if (editor == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "选择左侧贴纸包查看详情",
                style = MaterialTheme.typography.bodyMedium,
                color = palette.textMuted,
            )
        }
        return
    }
    val state by editor.state.collectAsState()
    PackEditorPane(
        editor = editor,
        state = state,
        mediaSession = mediaSession,
        onSaveBatch = { onSaveBatch(editor) },
        onSaveStickerTags = { itemKey -> onSaveStickerTags(editor, itemKey) },
        onOpenSync = onOpenSync,
    )
}

@Composable
private fun PackEditorPane(
    editor: PackEditor,
    state: PackEditorState,
    mediaSession: MediaSession?,
    onSaveBatch: () -> Unit,
    onSaveStickerTags: (String) -> Unit,
    onOpenSync: () -> Unit,
) {
    val palette = studioPalette()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val detail = state.detail
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = detail?.pack?.title?.ifBlank { state.packId } ?: state.packId,
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detail != null) {
                    Text(
                        text = "${detail.pack.characterName} · ${detail.pack.artistName} · ${packStatusLabel(detail.pack.status)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary,
                    )
                }
            }
            if (detail != null) PackStatusPill(detail.pack.status)
        }
        val invalidated = state.invalidatedReason
        if (!invalidated.isNullOrBlank()) {
            StatusBanner(text = invalidated, isError = true)
        }
        val error = state.error
        if (!error.isNullOrBlank()) {
            StatusBanner(text = error, isError = true)
        }
        val notice = state.notice
        if (!notice.isNullOrBlank()) {
            StatusBanner(text = notice, isError = false)
        }
        if (state.staleDraftKeys.isNotEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = palette.warningFill,
            ) {
                Text(
                    text = "已提示过期草稿：${state.staleDraftKeys.joinToString("、")}。请重新同步贴纸包并重建预览后再发布。",
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.warningContent,
                )
            }
        }
        if (state.loading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), color = palette.primary)
                Spacer(Modifier.width(8.dp))
                Text("正在加载贴纸包详情…", style = MaterialTheme.typography.bodyMedium, color = palette.textSecondary)
            }
        }
        val editable = !state.loading && !state.saving && state.invalidatedReason == null
        OutlinedTextField(
            value = state.title,
            onValueChange = editor::editTitle,
            modifier = Modifier.fillMaxWidth(),
            enabled = editable,
            singleLine = true,
            label = { Text("贴纸包标题") },
        )
        Text(
            text = "封面/预览选图：${state.coverItemKey ?: "默认首张"}（在下方单张贴纸点击“设为封面”，随批量保存提交）",
            style = MaterialTheme.typography.labelSmall,
            color = palette.textSecondary,
        )
        state.items.forEachIndexed { index, item ->
            key(item.itemKey) {
                EditableItemCard(
                    item = item,
                    index = index,
                    total = state.items.size,
                    isCover = state.coverItemKey == item.itemKey,
                    mediaSession = mediaSession,
                    editable = editable,
                    tagSaving = state.tagSavingItemKey != null,
                    onMoveUp = { editor.moveItem(item.itemKey, -1) },
                    onMoveDown = { editor.moveItem(item.itemKey, 1) },
                    onSetCover = { editor.setCoverItemKey(item.itemKey) },
                    onEmojiChange = { editor.updateEmojiRaw(item.itemKey, it) },
                    onKeywordsChange = { editor.updateKeywordsRaw(item.itemKey, it) },
                    onExcludedChange = { editor.setExcluded(item.itemKey, it) },
                    onSaveTags = { onSaveStickerTags(item.itemKey) },
                )
            }
        }
        Button(
            onClick = onSaveBatch,
            enabled = editable && state.dirty && state.items.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (state.saving) "批量保存中…" else "批量保存标题 / 封面 / 顺序 / Emoji / 关键词 / 排除")
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = palette.surface,
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "远程同步",
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.textPrimary,
                )
                Text(
                    text = "同步先执行 dry-run 预检并展示 valid 与警告，再经用户二次确认；HTTP 200 仅代表入队，任务终态成功后才显示完成。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary,
                )
                Button(
                    onClick = onOpenSync,
                    enabled = detail != null && !state.loading,
                ) {
                    Text("同步预检（dry-run）")
                }
            }
        }
    }
}

@Composable
private fun EditableItemCard(
    item: EditablePackItem,
    index: Int,
    total: Int,
    isCover: Boolean,
    mediaSession: MediaSession?,
    editable: Boolean,
    tagSaving: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onSetCover: () -> Unit,
    onEmojiChange: (String) -> Unit,
    onKeywordsChange: (String) -> Unit,
    onExcludedChange: (Boolean) -> Unit,
    onSaveTags: () -> Unit,
) {
    val palette = studioPalette()
    var emojiInput by remember(item.itemKey) { mutableStateOf(item.emojiList.joinToString(" ")) }
    var keywordsInput by remember(item.itemKey) { mutableStateOf(item.keywords.joinToString(" ")) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RemoteMediaImage(
                    session = mediaSession,
                    rawUrl = item.mediaUrl,
                    modifier = Modifier.size(56.dp),
                    contentDescription = "贴纸预览",
                    showErrorText = false,
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${index + 1}. ${item.itemKey}",
                        style = MaterialTheme.typography.titleSmall,
                        color = palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "远端：${itemRemoteStatusLabel(item.remoteStatus)}" + if (isCover) " · 当前封面/预览" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isCover) palette.primary else palette.textSecondary,
                    )
                }
            }
            Text(
                text = item.emojiList.joinToString(" ").ifBlank { "（无 Emoji）" },
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            OutlinedTextField(
                value = emojiInput,
                onValueChange = {
                    emojiInput = it
                    onEmojiChange(it)
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = editable,
                singleLine = true,
                label = { Text("Emoji（空格或逗号分隔，1–20 个）") },
            )
            OutlinedTextField(
                value = keywordsInput,
                onValueChange = {
                    keywordsInput = it
                    onKeywordsChange(it)
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = editable,
                singleLine = true,
                label = { Text("关键词（最多 20 个，总长 ≤64 字符）") },
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onMoveUp, enabled = editable && index > 0) { Text("上移") }
                TextButton(onClick = onMoveDown, enabled = editable && index < total - 1) { Text("下移") }
                TextButton(onClick = onSetCover, enabled = editable && !isCover) { Text("设为封面 / 预览") }
                TextButton(onClick = onSaveTags, enabled = editable && !tagSaving) {
                    Text(if (tagSaving) "标签保存中…" else "保存单贴纸标签")
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = item.excluded,
                    onCheckedChange = onExcludedChange,
                    enabled = editable,
                )
                Text(
                    text = "排除（excluded）",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.textPrimary,
                )
            }
            Text(
                text = "“保存单贴纸标签”调用单贴纸接口，不改变封面或顺序；封面、顺序、排除等请使用底部批量保存。",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
            )
        }
    }
}

@Composable
private fun InfoBanner(text: String, modifier: Modifier = Modifier) {
    val palette = studioPalette()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = palette.surfaceSoft,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelMedium,
            color = palette.textSecondary,
        )
    }
}

@Composable
private fun StatusBanner(text: String, isError: Boolean) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = if (isError) palette.dangerFill else palette.successFill,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            style = MaterialTheme.typography.labelMedium,
            color = if (isError) palette.dangerContent else palette.successContent,
        )
    }
}
