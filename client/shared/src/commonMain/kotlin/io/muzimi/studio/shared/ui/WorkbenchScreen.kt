package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.StudioPlatform
import io.muzimi.studio.shared.api.generated.CollectUploadItemOut
import io.muzimi.studio.shared.jobs.jobStatusLabel
import io.muzimi.studio.shared.net.userMessage
import io.muzimi.studio.shared.pipeline.CollectAction
import io.muzimi.studio.shared.pipeline.CollectActionForm
import io.muzimi.studio.shared.pipeline.ConvertForm
import io.muzimi.studio.shared.pipeline.DraftBuildForm
import io.muzimi.studio.shared.pipeline.PackPlanForm
import io.muzimi.studio.shared.pipeline.PipelineController
import io.muzimi.studio.shared.pipeline.PipelineStage
import io.muzimi.studio.shared.pipeline.PipelineSubmitResult
import io.muzimi.studio.shared.pipeline.PipelineUiState
import io.muzimi.studio.shared.pipeline.TagAction
import io.muzimi.studio.shared.pipeline.TagForm
import io.muzimi.studio.shared.profile.ConnectionManager
import io.muzimi.studio.shared.profile.ConnectionMode
import io.muzimi.studio.shared.upload.CollectUploadController
import io.muzimi.studio.shared.upload.CollectUploadForm
import io.muzimi.studio.shared.upload.UploadActionResult
import io.muzimi.studio.shared.upload.UploadFile
import io.muzimi.studio.shared.upload.UploadPickResult
import io.muzimi.studio.shared.upload.UploadTargetMode
import io.muzimi.studio.shared.upload.formatByteCount
import io.muzimi.studio.shared.upload.rememberUploadPicker
import kotlinx.coroutines.launch

private enum class WorkbenchTab(val label: String) {
    UPLOAD("上传入库"),
    COLLECT("采集"),
    CONVERT("转码"),
    TAG("打标"),
    PACK("编包"),
    DRAFT("出稿"),
}

@Composable
fun WorkbenchScreen(
    platform: StudioPlatform,
    manager: ConnectionManager,
    darkTheme: Boolean,
    onThemeToggle: () -> Unit,
    onOpenSettings: () -> Unit,
    onJobAccepted: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    val connectionState by manager.state.collectAsState()
    val serverMode = connectionState.mode as? ConnectionMode.Server
    val profileId = serverMode?.profileId
    val uploadController = remember { CollectUploadController() }
    val pipelineController = remember { PipelineController() }
    val uploadState by uploadController.state.collectAsState()
    val pipelineState by pipelineController.state.collectAsState()
    val picker = rememberUploadPicker()
    var activeTab by remember { mutableStateOf(WorkbenchTab.UPLOAD) }
    var uploadForm by remember { mutableStateOf(CollectUploadForm()) }
    var selectedFiles by remember { mutableStateOf<List<UploadFile>>(emptyList()) }
    var selectionMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(profileId, connectionState.isConnecting) {
        val activeProfile = if (connectionState.isConnecting) null else profileId
        uploadController.switchProfile(activeProfile)
        pipelineController.switchProfile(activeProfile)
        uploadForm = CollectUploadForm()
        activeTab = WorkbenchTab.UPLOAD
        selectedFiles = emptyList()
        selectionMessage = null
    }

    fun applyPick(result: UploadPickResult) {
        when (result) {
            is UploadPickResult.Picked -> {
                selectedFiles = result.files
                selectionMessage = "已选择 ${result.files.size} 个文件"
            }
            is UploadPickResult.Cancelled -> Unit
            is UploadPickResult.Failed -> {
                selectedFiles = emptyList()
                selectionMessage = result.message
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(listOf(palette.backgroundTop, palette.backgroundBottom)),
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            WorkbenchHeader(
                profileLabel = serverMode?.profileName,
                darkTheme = darkTheme,
                onThemeToggle = onThemeToggle,
                onOpenSettings = onOpenSettings,
            )
            if (serverMode == null) {
                OfflineWorkbenchBody(
                    connecting = connectionState.isConnecting,
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    WorkbenchTab.entries.forEach { tab ->
                        val active = tab == activeTab
                        Text(
                            text = tab.label,
                            modifier = Modifier
                                .testTag("workbench-tab-${tab.name.lowercase()}")
                                .clip(RoundedCornerShape(999.dp))
                                .background(if (active) palette.primary else palette.surface)
                                .clickable(role = Role.Tab) {
                                    activeTab = tab
                                    pipelineController.clearNotice()
                                }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = if (active) palette.onPrimary else palette.textSecondary,
                            maxLines = 1,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 900.dp)
                            .fillMaxWidth()
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        when (activeTab) {
                            WorkbenchTab.UPLOAD -> UploadPanel(
                                platform = platform,
                                form = uploadForm,
                                onFormChange = { uploadForm = it },
                                files = selectedFiles,
                                onClearFiles = {
                                    selectedFiles = emptyList()
                                    selectionMessage = null
                                },
                                selectionMessage = selectionMessage,
                                transferActive = uploadState.transfer.active,
                                onPickGallery = {
                                    scope.launch {
                                        selectionMessage = null
                                        applyPick(picker.pickGallery())
                                    }
                                },
                                onPickDocuments = {
                                    scope.launch {
                                        selectionMessage = null
                                        applyPick(picker.pickDocuments())
                                    }
                                },
                                onSubmit = {
                                    val client = manager.activePipelineClient()
                                    if (client == null) {
                                        selectionMessage = "当前连接不可用，请重新连接服务器"
                                    } else {
                                        scope.launch {
                                            uploadController.upload(uploadForm, selectedFiles, client)
                                        }
                                    }
                                },
                                state = uploadState,
                                onOpenJob = onJobAccepted,
                            )
                            WorkbenchTab.COLLECT -> CollectPanel(pipelineController, pipelineState, manager, scope, onJobAccepted)
                            WorkbenchTab.CONVERT -> ConvertPanel(pipelineController, pipelineState, manager, scope, onJobAccepted)
                            WorkbenchTab.TAG -> TagPanel(pipelineController, pipelineState, manager, scope, onJobAccepted)
                            WorkbenchTab.PACK -> PackPlanPanel(pipelineController, pipelineState, manager, scope, onJobAccepted)
                            WorkbenchTab.DRAFT -> DraftBuildPanel(pipelineController, pipelineState, manager, scope, onJobAccepted)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkbenchHeader(
    profileLabel: String?,
    darkTheme: Boolean,
    onThemeToggle: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val palette = studioPalette()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StickerGlyph(
            palette = palette,
            modifier = Modifier.size(32.dp),
            description = "Muzimi2 Studio 标志",
        )
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "工作台",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = palette.textPrimary,
                maxLines = 1,
            )
            Text(
                text = profileLabel?.let { "服务器：$it" } ?: "未连接服务器",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = onThemeToggle) { Text(if (darkTheme) "浅色" else "深色") }
        TextButton(onClick = onOpenSettings) { Text("设置") }
    }
}

@Composable
private fun OfflineWorkbenchBody(
    connecting: Boolean,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Column(
        modifier = modifier.padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = if (connecting) "正在连接服务器…" else "连接服务器后使用生产工作台",
            style = MaterialTheme.typography.titleMedium,
            color = palette.textPrimary,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "上传、采集、转码、打标、编包与出稿只作用于当前服务器档案；示例模式不会创建任务或上传文件。",
            style = MaterialTheme.typography.bodyMedium,
            color = palette.textSecondary,
        )
        Spacer(Modifier.height(10.dp))
        ReviewButton(
            text = "打开连接设置",
            onClick = onOpenSettings,
            contentBlock = {},
        )
    }
}

@Composable
private fun UploadPanel(
    platform: StudioPlatform,
    form: CollectUploadForm,
    onFormChange: (CollectUploadForm) -> Unit,
    files: List<UploadFile>,
    onClearFiles: () -> Unit,
    selectionMessage: String?,
    transferActive: Boolean,
    onPickGallery: () -> Unit,
    onPickDocuments: () -> Unit,
    onSubmit: () -> Unit,
    state: io.muzimi.studio.shared.upload.CollectUploadViewState,
    onOpenJob: (String) -> Unit,
) {
    val palette = studioPalette()
    WorkbenchCard {
        SectionTitle("直接上传入库", "GIF、WebP、PNG、JPG、APNG 或 ZIP；单文件上限 50 MiB。")
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (platform == StudioPlatform.Android) {
                ReviewButton(
                    text = "相册多选",
                    onClick = onPickGallery,
                    enabled = !transferActive,
                    modifier = Modifier.weight(1f).testTag("upload-pick-gallery"),
                    contentBlock = {},
                )
            }
            ReviewButton(
                text = if (platform == StudioPlatform.Desktop) "选择文件（多选）" else "系统文件",
                onClick = onPickDocuments,
                enabled = !transferActive,
                modifier = Modifier.weight(1f).testTag("upload-pick-files"),
                fill = palette.secondary,
                content = palette.onPrimary,
                contentBlock = {},
            )
        }
        val notice = selectionMessage
        if (!notice.isNullOrBlank()) {
            Text(notice, style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
        }
        if (files.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                files.forEach { file ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.surfaceSoft)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = file.name,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = file.sizeBytes?.let(::formatByteCount) ?: "大小未知",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textMuted,
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "共 ${files.size} 个文件",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textMuted,
                    )
                    TextButton(onClick = onClearFiles, enabled = !transferActive) { Text("清除选择") }
                }
            }
        }
        Text("入库位置（必需字段）", style = MaterialTheme.typography.labelLarge, color = palette.textPrimary)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            UploadTargetMode.entries.forEach { mode ->
                val active = form.targetMode == mode
                Text(
                    text = mode.label,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (active) palette.primary else palette.surfaceSoft)
                        .clickable(enabled = !transferActive, role = Role.RadioButton) {
                            onFormChange(form.copy(targetMode = mode))
                        }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (active) palette.onPrimary else palette.textSecondary,
                )
            }
        }
        Text(
            text = if (form.targetMode == UploadTargetMode.COLLECTION) {
                "集合模式写入 library/_collections/<集合名称>/raw/，仅集合名称必填。"
            } else {
                "分类模式写入 taxonomy 路径；以下作品、主类、篇目、角色、画师均必填，版本可选。"
            },
            style = MaterialTheme.typography.labelSmall,
            color = palette.textMuted,
        )
        if (form.targetMode == UploadTargetMode.COLLECTION) {
            FormField(
                label = "集合名称 collection_name *",
                value = form.collectionName,
                onChange = { onFormChange(form.copy(collectionName = it)) },
                enabled = !transferActive,
            )
        } else {
            FormField(
                label = "作品 work *",
                value = form.work,
                onChange = { onFormChange(form.copy(work = it)) },
                enabled = !transferActive,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FormField(
                    label = "作品主类 work_major *",
                    value = form.workMajor,
                    onChange = { onFormChange(form.copy(workMajor = it)) },
                    enabled = !transferActive,
                    modifier = Modifier.weight(1f),
                )
                FormField(
                    label = "作品篇目 work_minor *",
                    value = form.workMinor,
                    onChange = { onFormChange(form.copy(workMinor = it)) },
                    enabled = !transferActive,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FormField(
                    label = "角色 character *",
                    value = form.character,
                    onChange = { onFormChange(form.copy(character = it)) },
                    enabled = !transferActive,
                    modifier = Modifier.weight(1f),
                )
                FormField(
                    label = "画师 artist *",
                    value = form.artist,
                    onChange = { onFormChange(form.copy(artist = it)) },
                    enabled = !transferActive,
                    modifier = Modifier.weight(1f),
                )
            }
            FormField(
                label = "版本 version（可选）",
                value = form.version,
                onChange = { onFormChange(form.copy(version = it)) },
                enabled = !transferActive,
            )
        }
        FormSwitch(
            label = "保留重复文件 keep_duplicates",
            checked = form.keepDuplicates,
            enabled = !transferActive,
            onChange = { onFormChange(form.copy(keepDuplicates = it)) },
        )
        FormSwitch(
            label = "显式附加转码 convert_job（auto_convert）",
            checked = form.autoConvert,
            enabled = !transferActive,
            onChange = { onFormChange(form.copy(autoConvert = it)) },
        )
        Text(
            text = "auto_convert 默认关闭；开启后由同一次上传响应附带 convert_job，但不会自动继续后续阶段。",
            style = MaterialTheme.typography.labelSmall,
            color = palette.textMuted,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField(
                label = "upscale（默认 none）",
                value = form.upscale,
                onChange = { onFormChange(form.copy(upscale = it)) },
                enabled = !transferActive,
                modifier = Modifier.weight(1f),
            )
            FormField(
                label = "antiflicker（默认 none）",
                value = form.antiflicker,
                onChange = { onFormChange(form.copy(antiflicker = it)) },
                enabled = !transferActive,
                modifier = Modifier.weight(1f),
            )
        }
        ReviewButton(
            text = if (transferActive) "上传中…" else "上传并入库",
            onClick = onSubmit,
            enabled = !transferActive && files.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().testTag("upload-submit"),
            contentBlock = {},
        )
        UploadProgressBlock(state.transfer)
        UploadOutcomeBlock(state.outcome, onOpenJob)
    }
}

@Composable
private fun UploadProgressBlock(transfer: io.muzimi.studio.shared.upload.UploadTransferState) {
    if (!transfer.active && transfer.sentBytes == 0L) return
    val palette = studioPalette()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.surfaceSoft)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "传输进度（仅表示字节发送，不代表入库完成）",
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = palette.textPrimary,
        )
        val fraction = transfer.fraction
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(palette.outline),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction ?: if (transfer.active) 0.35f else 0f)
                    .fillMaxHeight()
                    .background(palette.primary),
            )
        }
        val total = transfer.totalBytes
        val label = when {
            total != null && total > 0L -> "已发送 ${formatByteCount(transfer.sentBytes)} / ${formatByteCount(total)}"
            else -> "已发送 ${formatByteCount(transfer.sentBytes)}（总大小未知，流式发送）"
        }
        Text(
            text = if (transfer.active) label else "$label · 传输已结束",
            style = MaterialTheme.typography.labelSmall,
            color = palette.textSecondary,
        )
    }
}

@Composable
private fun UploadOutcomeBlock(outcome: UploadActionResult?, onOpenJob: (String) -> Unit) {
    val palette = studioPalette()
    when (outcome) {
        null -> Unit
        is UploadActionResult.Invalid -> StatusBanner(outcome.message, isError = true)
        is UploadActionResult.Failed -> StatusBanner("上传失败：${outcome.error.userMessage()}", isError = true)
        is UploadActionResult.Busy -> StatusBanner("已有上传进行中，请等待当前请求结束", isError = true)
        is UploadActionResult.Stale -> StatusBanner("连接已切换，旧上传统计已作废", isError = true)
        is UploadActionResult.Ingested -> {
            val response = outcome.response
            val hasPartialFailure = !response.ok || response.failedCount > 0
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("upload-ingest-result"),
                shape = RoundedCornerShape(20.dp),
                color = if (hasPartialFailure) palette.warningFill else palette.successFill,
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = if (hasPartialFailure) "入库结果（HTTP 200，存在失败项）" else "入库结果（HTTP 200 同步响应）",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = if (hasPartialFailure) palette.warningContent else palette.successContent,
                    )
                    Text(
                        text = "已入库 ${response.uploadedCount} · 重复跳过 ${response.duplicateCount} · 失败 ${response.failedCount}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textPrimary,
                    )
                    if (response.items.isNotEmpty()) {
                        response.items.forEach { item -> UploadItemRow(item) }
                    }
                    val convertJob = response.convertJob
                    if (convertJob != null) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = palette.surface,
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "可选转码任务 convert_job（已入队，终态请在任务中心查看）",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = palette.textPrimary,
                                )
                                Text(
                                    text = "${convertJob.jobId} · ${jobStatusLabel(convertJob.status)}" +
                                        if (convertJob.requiresGpu) " · 需要 GPU" else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.textSecondary,
                                )
                                Row {
                                    Spacer(Modifier.weight(1f))
                                    TextButton(
                                        onClick = { onOpenJob(convertJob.jobId) },
                                        modifier = Modifier.testTag("upload-open-convert-job"),
                                    ) { Text("在任务中心查看") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UploadItemRow(item: CollectUploadItemOut) {
    val palette = studioPalette()
    val statusText = when (item.status) {
        "organized" -> "已入库" + (item.stickerId?.let { " · #$it" } ?: "")
        "duplicate_skipped" -> "重复跳过" + (item.duplicateOfStickerId?.let { " · 原贴纸 #$it" } ?: "")
        "failed" -> "失败" + if (item.error.isNotBlank()) "：${item.error}" else ""
        else -> item.status
    }
    val tone = when (item.status) {
        "organized" -> palette.successContent
        "duplicate_skipped" -> palette.warningContent
        "failed" -> palette.dangerContent
        else -> palette.textSecondary
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(palette.surface.copy(alpha = 0.65f))
            .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = item.filename,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium,
            color = palette.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = statusText,
            style = MaterialTheme.typography.labelSmall,
            color = tone,
            maxLines = 2,
        )
    }
}

@Composable
private fun CollectPanel(
    controller: PipelineController,
    state: PipelineUiState,
    manager: ConnectionManager,
    scope: kotlinx.coroutines.CoroutineScope,
    onAccepted: (String) -> Unit,
) {
    val palette = studioPalette()
    var form by remember { mutableStateOf(CollectActionForm()) }
    val busy = state.busyStage != null
    WorkbenchCard {
        SectionTitle("采集任务（Stage 1）", "选择动作并创建独立异步任务；HTTP 202 只表示已入队。")
        Text("动作 action", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CollectAction.entries.forEach { action ->
                val active = form.action == action
                Text(
                    text = action.label,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (active) palette.primary else palette.surfaceSoft)
                        .clickable(enabled = !busy, role = Role.RadioButton) {
                            form = form.copy(action = action)
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (active) palette.onPrimary else palette.textSecondary,
                    maxLines = 1,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("artist（可选）", form.artist, { form = form.copy(artist = it) }, !busy, Modifier.weight(1f))
            FormField("character（可选）", form.character, { form = form.copy(character = it) }, !busy, Modifier.weight(1f))
        }
        FormField("limit（可选，≥1）", form.limit, { form = form.copy(limit = it) }, !busy)
        FormField("extra_args（JSON 对象，默认 {}）", form.extraArgs, { form = form.copy(extraArgs = it) }, !busy)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FormSwitch("force", form.force, !busy, { form = form.copy(force = it) }, Modifier.weight(1f))
            FormSwitch("dry_run（预演）", form.dryRun, !busy, { form = form.copy(dryRun = it) }, Modifier.weight(1f))
        }
        PipelineNotice(state, onAccepted)
        PipelineSubmitButton("创建采集任务", "collect-submit", PipelineStage.COLLECT, state, enabled = !busy) {
            val client = manager.activePipelineClient() ?: return@PipelineSubmitButton
            scope.launch {
                val result = controller.submitCollect(form, client)
                if (result is PipelineSubmitResult.Accepted) onAccepted(result.job.jobId)
            }
        }
    }
}

@Composable
private fun ConvertPanel(
    controller: PipelineController,
    state: PipelineUiState,
    manager: ConnectionManager,
    scope: kotlinx.coroutines.CoroutineScope,
    onAccepted: (String) -> Unit,
) {
    var form by remember { mutableStateOf(ConvertForm()) }
    val busy = state.busyStage != null
    WorkbenchCard {
        SectionTitle("转码任务（Stage 2）", "VP9 WebM 批量转码；所有参数按契约提交。")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("artist（可选）", form.artist, { form = form.copy(artist = it) }, !busy, Modifier.weight(1f))
            FormField("character（可选）", form.character, { form = form.copy(character = it) }, !busy, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("versions（逗号分隔）", form.versions, { form = form.copy(versions = it) }, !busy, Modifier.weight(1f))
            FormField("exclude_versions", form.excludeVersions, { form = form.copy(excludeVersions = it) }, !busy, Modifier.weight(1f))
        }
        FormField("sticker_ids（正整数，逗号分隔）", form.stickerIds, { form = form.copy(stickerIds = it) }, !busy)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("upscale", form.upscale, { form = form.copy(upscale = it) }, !busy, Modifier.weight(1f))
            FormField("antiflicker", form.antiflicker, { form = form.copy(antiflicker = it) }, !busy, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("alpha_mode", form.alphaMode, { form = form.copy(alphaMode = it) }, !busy, Modifier.weight(1f))
            FormField("workers（1–16）", form.workers, { form = form.copy(workers = it) }, !busy, Modifier.weight(1f))
            FormField("cpu_used（0–5）", form.cpuUsed, { form = form.copy(cpuUsed = it) }, !busy, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormSwitch("force", form.force, !busy, { form = form.copy(force = it) }, Modifier.weight(1f))
            FormSwitch("retry_failed", form.retryFailed, !busy, { form = form.copy(retryFailed = it) }, Modifier.weight(1f))
            FormSwitch("dry_run", form.dryRun, !busy, { form = form.copy(dryRun = it) }, Modifier.weight(1f))
        }
        PipelineNotice(state, onAccepted)
        PipelineSubmitButton("创建转码任务", "convert-submit", PipelineStage.CONVERT, state, enabled = !busy) {
            val client = manager.activePipelineClient() ?: return@PipelineSubmitButton
            scope.launch {
                val result = controller.submitConvert(form, client)
                if (result is PipelineSubmitResult.Accepted) onAccepted(result.job.jobId)
            }
        }
    }
}

@Composable
private fun TagPanel(
    controller: PipelineController,
    state: PipelineUiState,
    manager: ConnectionManager,
    scope: kotlinx.coroutines.CoroutineScope,
    onAccepted: (String) -> Unit,
) {
    var form by remember { mutableStateOf(TagForm()) }
    val busy = state.busyStage != null
    val palette = studioPalette()
    WorkbenchCard {
        SectionTitle("打标任务（Stage 3a）", "本地 provider 会占用 GPU 队列。")
        Text("动作 action", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TagAction.entries.forEach { action ->
                val active = form.action == action
                Text(
                    text = action.label,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (active) palette.primary else palette.surfaceSoft)
                        .clickable(enabled = !busy, role = Role.RadioButton) {
                            form = form.copy(action = action)
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (active) palette.onPrimary else palette.textSecondary,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("provider（必填，默认 local）", form.provider, { form = form.copy(provider = it) }, !busy, Modifier.weight(1f))
            FormField("model（可选）", form.model, { form = form.copy(model = it) }, !busy, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("artist（可选）", form.artist, { form = form.copy(artist = it) }, !busy, Modifier.weight(1f))
            FormField("character（可选）", form.character, { form = form.copy(character = it) }, !busy, Modifier.weight(1f))
        }
        FormField("versions（逗号分隔）", form.versions, { form = form.copy(versions = it) }, !busy)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FormSwitch("force", form.force, !busy, { form = form.copy(force = it) }, Modifier.weight(1f))
            FormSwitch("retag_unreviewed", form.retagUnreviewed, !busy, { form = form.copy(retagUnreviewed = it) }, Modifier.weight(1f))
        }
        PipelineNotice(state, onAccepted)
        PipelineSubmitButton("创建打标任务", "tag-submit", PipelineStage.TAG, state, enabled = !busy) {
            val client = manager.activePipelineClient() ?: return@PipelineSubmitButton
            scope.launch {
                val result = controller.submitTag(form, client)
                if (result is PipelineSubmitResult.Accepted) onAccepted(result.job.jobId)
            }
        }
    }
}

@Composable
private fun PackPlanPanel(
    controller: PipelineController,
    state: PipelineUiState,
    manager: ConnectionManager,
    scope: kotlinx.coroutines.CoroutineScope,
    onAccepted: (String) -> Unit,
) {
    var form by remember { mutableStateOf(PackPlanForm()) }
    val busy = state.busyStage != null
    WorkbenchCard {
        SectionTitle("编包任务（Stage 3b）", "生成 manifest 与 CSV 索引；auto_tag 与本地 provider 会占用 GPU。")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("artist（可选）", form.artist, { form = form.copy(artist = it) }, !busy, Modifier.weight(1f))
            FormField("character（可选）", form.character, { form = form.copy(character = it) }, !busy, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("versions（逗号分隔）", form.versions, { form = form.copy(versions = it) }, !busy, Modifier.weight(1f))
            FormField("work_minor（可选）", form.workMinor, { form = form.copy(workMinor = it) }, !busy, Modifier.weight(1f))
        }
        FormField("provider（必填，默认 local）", form.provider, { form = form.copy(provider = it) }, !busy)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormSwitch("auto_tag", form.autoTag, !busy, { form = form.copy(autoTag = it) }, Modifier.weight(1f))
            FormSwitch("clean_stale", form.cleanStale, !busy, { form = form.copy(cleanStale = it) }, Modifier.weight(1f))
            FormSwitch("dry_run", form.dryRun, !busy, { form = form.copy(dryRun = it) }, Modifier.weight(1f))
        }
        PipelineNotice(state, onAccepted)
        PipelineSubmitButton("创建编包任务", "pack-submit", PipelineStage.PACK, state, enabled = !busy) {
            val client = manager.activePipelineClient() ?: return@PipelineSubmitButton
            scope.launch {
                val result = controller.submitPackPlan(form, client)
                if (result is PipelineSubmitResult.Accepted) onAccepted(result.job.jobId)
            }
        }
    }
}

@Composable
private fun DraftBuildPanel(
    controller: PipelineController,
    state: PipelineUiState,
    manager: ConnectionManager,
    scope: kotlinx.coroutines.CoroutineScope,
    onAccepted: (String) -> Unit,
) {
    var form by remember { mutableStateOf(DraftBuildForm()) }
    val busy = state.busyStage != null
    WorkbenchCard {
        SectionTitle("出稿任务（Stage 4）", "生成预览网格与频道草稿；不会自动发布或同步远端。")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("artist（可选）", form.artist, { form = form.copy(artist = it) }, !busy, Modifier.weight(1f))
            FormField("character（可选）", form.character, { form = form.copy(character = it) }, !busy, Modifier.weight(1f))
        }
        FormField("versions（逗号分隔）", form.versions, { form = form.copy(versions = it) }, !busy)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("mode（默认 per-pack）", form.mode, { form = form.copy(mode = it) }, !busy, Modifier.weight(1f))
            FormField("max_tiles（1–50）", form.maxTiles, { form = form.copy(maxTiles = it) }, !busy, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("animated_fps（5–30）", form.animatedFps, { form = form.copy(animatedFps = it) }, !busy, Modifier.weight(1f))
            FormField("animated_duration_s（0.5–10）", form.animatedDurationS, { form = form.copy(animatedDurationS = it) }, !busy, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormSwitch("with_animated", form.withAnimated, !busy, { form = form.copy(withAnimated = it) }, Modifier.weight(1f))
            FormSwitch("clean_stale", form.cleanStale, !busy, { form = form.copy(cleanStale = it) }, Modifier.weight(1f))
            FormSwitch("dry_run", form.dryRun, !busy, { form = form.copy(dryRun = it) }, Modifier.weight(1f))
        }
        PipelineNotice(state, onAccepted)
        PipelineSubmitButton("创建出稿任务", "draft-submit", PipelineStage.DRAFT, state, enabled = !busy) {
            val client = manager.activePipelineClient() ?: return@PipelineSubmitButton
            scope.launch {
                val result = controller.submitDraftBuild(form, client)
                if (result is PipelineSubmitResult.Accepted) onAccepted(result.job.jobId)
            }
        }
    }
}

@Composable
private fun PipelineNotice(state: PipelineUiState, onAccepted: (String) -> Unit) {
    val palette = studioPalette()
    val error = state.error
    if (!error.isNullOrBlank()) {
        StatusBanner(error, isError = true)
    }
    val accepted = state.accepted
    if (accepted != null) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = palette.successFill,
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "任务已入队（HTTP 202，仅表示已入队，不代表完成）",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.successContent,
                )
                Text(
                    text = "${accepted.stage} / ${accepted.action} · ${accepted.jobId}" +
                        if (accepted.requiresGpu) " · 需要 GPU" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary,
                )
                Row {
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { onAccepted(accepted.jobId) }) { Text("查看任务详情") }
                }
            }
        }
    }
}

@Composable
private fun PipelineSubmitButton(
    label: String,
    testTag: String,
    stage: PipelineStage,
    state: PipelineUiState,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val busy = state.busyStage == stage
    ReviewButton(
        text = if (busy) "创建任务中…" else label,
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().testTag(testTag),
        contentBlock = {},
    )
}

@Composable
private fun WorkbenchCard(content: @Composable () -> Unit) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = palette.surface,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            content()
        }
    }
}

@Composable
private fun SectionTitle(title: String, subtitle: String) {
    val palette = studioPalette()
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = palette.textPrimary,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelMedium,
            color = palette.textSecondary,
        )
    }
}

@Composable
private fun FormField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier.fillMaxWidth(),
        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
        singleLine = true,
        enabled = enabled,
    )
}

@Composable
private fun FormSwitch(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium,
            color = palette.textSecondary,
        )
        Spacer(Modifier.width(6.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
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
