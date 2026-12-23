package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.ktor.http.HttpMethod
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.userMessage
import io.muzimi.studio.shared.profile.ConnectionManager
import io.muzimi.studio.shared.profile.ConnectionMode
import io.muzimi.studio.shared.storage.LocalStore
import io.muzimi.studio.shared.storage.rememberLocalStore
import io.muzimi.studio.shared.upload.PendingTransferStore
import io.muzimi.studio.shared.upload.ResumableUploadResult
import io.muzimi.studio.shared.upload.SharedIntake
import io.muzimi.studio.shared.upload.UploadFile
import io.muzimi.studio.shared.upload.UploadPickResult
import io.muzimi.studio.shared.upload.formatByteCount
import io.muzimi.studio.shared.upload.rememberUploadPicker
import io.muzimi.studio.shared.upload.uploadDisplayName
import io.muzimi.studio.shared.upload.uploadResumable
import io.muzimi.studio.shared.workflow.PLACEHOLDER_METADATA
import io.muzimi.studio.shared.workflow.Workflow
import io.muzimi.studio.shared.workflow.WorkflowCreateOutcome
import io.muzimi.studio.shared.workflow.WorkflowItem
import io.muzimi.studio.shared.workflow.createWorkflowOnce
import io.muzimi.studio.shared.workflow.linkIdeaToWorkflow
import io.muzimi.studio.shared.workflow.listWorkflows
import io.muzimi.studio.shared.workflow.nextStepHint
import io.muzimi.studio.shared.workflow.statusLabel
import io.muzimi.studio.shared.workflow.toWorkflowOrNull
import io.muzimi.studio.shared.workflow.workflowStatusLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private enum class ImportPhase { IDLE, UPLOADING, CREATING, LINKING }

internal val ImportUpscaleOptions = listOf(
    "none" to "关闭超分",
    "cugan_2x_d3" to "超分 2x",
    "cugan_4x_d3" to "超分 4x",
)
internal val ImportAntiflickerOptions = listOf(
    "none" to "不防闪烁",
    "hybrid_mc" to "防闪烁",
)

/** Server-valid upscale keys only; legacy UI values are migrated while preserving intent. */
internal fun normalizeImportUpscale(raw: String?): String = when (raw?.trim()?.lowercase()) {
    "none" -> "none"
    "cugan_2x_d3" -> "cugan_2x_d3"
    "cugan_4x_d3" -> "cugan_4x_d3"
    "cugan_2x_d2", "cugan_2x_cons" -> "cugan_2x_d3"
    "realesrgan_x4plus", "realesrgan_x4plus_anime_6b" -> "cugan_4x_d3"
    else -> "none"
}

/** hybrid_mc is rejected by the server when upscale is disabled. */
internal fun normalizeImportAntiflicker(raw: String?, upscale: String): String {
    if (normalizeImportUpscale(upscale) == "none") return "none"
    return when (raw?.trim()?.lowercase()) {
        "hybrid_mc" -> "hybrid_mc"
        else -> "none"
    }
}

internal fun antiflickerAllowedForUpscale(upscale: String): Boolean =
    normalizeImportUpscale(upscale) != "none"

/** Rewrites a stored per-profile import preset if it still holds legacy/unsafe keys. */
internal suspend fun migrateLegacyImportPreset(store: LocalStore, key: String): Boolean {
    val raw = store.getString(key) ?: return false
    val json = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return false
    val oldUpscale = json["upscale"]?.jsonPrimitive?.contentOrNull
    val oldAntiflicker = json["antiflicker"]?.jsonPrimitive?.contentOrNull
    val upscale = normalizeImportUpscale(oldUpscale)
    val antiflicker = normalizeImportAntiflicker(oldAntiflicker, upscale)
    if (oldUpscale == upscale && oldAntiflicker == antiflicker) return false
    val migrated = buildJsonObject {
        put("artist", json["artist"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "待确认")
        put("character", json["character"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "待确认")
        put("version", json["version"]?.jsonPrimitive?.contentOrNull ?: "")
        put("upscale", upscale)
        put("antiflicker", antiflicker)
    }
    store.putString(key, migrated.toString())
    return true
}

/**
 * Import sheet: pick files, upload through the resumable `/transfers` API, create one batch
 * (deduplicated on retry), and link it to an idea without ever re-creating the batch on a
 * link failure.
 */
@Composable
internal fun ImportMaterialSheet(
    manager: ConnectionManager,
    ideaId: String?,
    defaultUpscale: String = "none",
    defaultAntiflicker: String = "none",
    onDismiss: () -> Unit,
    onWorkflowChanged: () -> Unit,
    onOpenJob: (String) -> Unit,
    onReview: (String) -> Unit,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    val connection by manager.state.collectAsState()
    val server = connection.mode as? ConnectionMode.Server
    val profileId = server?.profileId
    val client = remember(server?.profileId, connection.isConnecting) {
        if (connection.isConnecting) null else manager.activeStudioClient()
    }
    val transferClient = remember(server?.profileId, connection.isConnecting) {
        if (connection.isConnecting) null else manager.activeTransferClient()
    }
    val localStore = rememberLocalStore()
    val store = remember(localStore) { PendingTransferStore(localStore) }
    val picker = rememberUploadPicker()
    val intake by SharedIntake.pending.collectAsState()
    var files by remember { mutableStateOf(emptyList<UploadFile>()) }
    val initialUpscale = normalizeImportUpscale(defaultUpscale)
    val initialAntiflicker = normalizeImportAntiflicker(defaultAntiflicker, initialUpscale)
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var artist by rememberSaveable { mutableStateOf("待确认") }
    var character by rememberSaveable { mutableStateOf("待确认") }
    var version by rememberSaveable { mutableStateOf("") }
    var upscale by rememberSaveable { mutableStateOf(initialUpscale) }
    var antiflicker by rememberSaveable { mutableStateOf(initialAntiflicker) }
    var phase by remember { mutableStateOf(ImportPhase.IDLE) }
    var sentBytes by remember { mutableStateOf(0L) }
    var totalBytes by remember { mutableStateOf<Long?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeError by remember { mutableStateOf(false) }
    var workflow by remember { mutableStateOf<Workflow?>(null) }
    var linkError by remember { mutableStateOf<String?>(null) }
    var uploadSummary by remember { mutableStateOf<String?>(null) }
    var hasPendingTransfer by remember { mutableStateOf(false) }

    fun acceptPicked(result: UploadPickResult) {
        when (result) {
            is UploadPickResult.Picked -> {
                files = result.files
                workflow = null
                linkError = null
                uploadSummary = null
                notice = "已选择 ${result.files.size} 个文件，点击开始制作后上传并自动分组"
                noticeError = false
            }
            UploadPickResult.Cancelled -> Unit
            is UploadPickResult.Failed -> {
                notice = result.message
                noticeError = true
            }
        }
    }

    LaunchedEffect(profileId) {
        hasPendingTransfer = profileId != null && store.load(profileId).isNotEmpty()
        if (files.isEmpty() && intake.isNotEmpty()) files = SharedIntake.consume()
        if (profileId != null) {
            val presetKey = "import_preset_v1_$profileId"
            val raw = localStore.getString(presetKey)
            val preset = runCatching { raw?.let { Json.parseToJsonElement(it) as? JsonObject } }.getOrNull()
            if (preset != null) {
                preset["artist"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { artist = it }
                preset["character"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { character = it }
                preset["version"]?.jsonPrimitive?.contentOrNull?.let { version = it }
                val savedUpscale = normalizeImportUpscale(preset["upscale"]?.jsonPrimitive?.contentOrNull)
                upscale = savedUpscale
                antiflicker = normalizeImportAntiflicker(preset["antiflicker"]?.jsonPrimitive?.contentOrNull, savedUpscale)
                migrateLegacyImportPreset(localStore, presetKey)
            }
        }
    }

    suspend fun savePreset() {
        val currentProfile = profileId ?: return
        val savedUpscale = normalizeImportUpscale(upscale)
        val preset = buildJsonObject {
            put("artist", artist.trim().ifBlank { "待确认" })
            put("character", character.trim().ifBlank { "待确认" })
            put("version", version.trim())
            put("upscale", savedUpscale)
            put("antiflicker", normalizeImportAntiflicker(antiflicker, savedUpscale))
        }
        runCatching { localStore.putString("import_preset_v1_$currentProfile", preset.toString()) }
    }

    fun selectUpscale(value: String) {
        val normalized = normalizeImportUpscale(value)
        upscale = normalized
        if (normalized == "none") antiflicker = "none"
    }
    LaunchedEffect(intake) {
        if (intake.isNotEmpty()) {
            files = SharedIntake.consume()
            notice = "已接收 ${files.size} 个文件，点击开始制作"
            noticeError = false
        }
    }

    fun startImport() {
        if (files.isEmpty()) {
            notice = "请先选择素材"
            noticeError = true
            return
        }
        val transfer = transferClient
        val studio = client
        if (transfer == null || studio == null) {
            notice = "尚未连接工作室服务器；素材不会在离线状态下被当作已提交"
            noticeError = true
            return
        }
        if (phase != ImportPhase.IDLE) return
        notice = null
        noticeError = false
        linkError = null
        workflow = null
        phase = ImportPhase.UPLOADING
        sentBytes = 0L
        totalBytes = null
        val options = buildJsonObject {
            put("artist", artist.trim().ifBlank { "待确认" })
            put("character", character.trim().ifBlank { "待确认" })
            put("work", "custom")
            put("work_major", "custom")
            put("work_minor", "uploads")
            if (version.isNotBlank()) put("version", version.trim())
        }
        val chosenUpscale = normalizeImportUpscale(upscale)
        val chosenAntiflicker = normalizeImportAntiflicker(antiflicker, chosenUpscale)
        val currentIdea = ideaId
        scope.launch {
            try {
                val result = uploadResumable(transfer, files, options, store) { sent, total ->
                    sentBytes = sent
                    totalBytes = total
                }
                when (result) {
                    is ResumableUploadResult.Invalid -> {
                        phase = ImportPhase.IDLE
                        notice = result.message
                        noticeError = true
                    }
                    is ResumableUploadResult.Failed -> {
                        phase = ImportPhase.IDLE
                        notice = result.message
                        noticeError = true
                    }
                    is ResumableUploadResult.Paused -> {
                        phase = ImportPhase.IDLE
                        sentBytes = result.transferredBytes
                        totalBytes = result.totalBytes
                        hasPendingTransfer = true
                        notice = result.message
                        noticeError = false
                    }
                    is ResumableUploadResult.Completed -> {
                        val upload = result.response
                        val ids = (upload.stickerIds + upload.items.mapNotNull { item ->
                            if (item.status == "organized") item.stickerId else null
                        }).distinct()
                        val summary = buildString {
                            append("已入库 ${upload.uploadedCount} 张")
                            if (upload.duplicateCount > 0) append(" · 复用 ${upload.duplicateCount} 张")
                            if (upload.failedCount > 0) append(" · 失败 ${upload.failedCount} 张")
                            if (result.resumed) append(" · 已续传完成")
                        }
                        uploadSummary = summary
                        savePreset()
                        if (ids.isEmpty()) {
                            phase = ImportPhase.IDLE
                            val failures = upload.items.filter { it.status == "failed" }
                                .joinToString { "${it.filename}: ${it.error}" }
                            notice = "上传完成，但没有可创建批次的贴纸。" + failures.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
                            noticeError = true
                            return@launch
                        }
                        phase = ImportPhase.CREATING
                        when (val outcome = createWorkflowOnce(studio, ids, chosenUpscale, chosenAntiflicker, currentIdea)) {
                            is WorkflowCreateOutcome.Rejected -> {
                                phase = ImportPhase.IDLE
                                notice = "批次创建失败：${outcome.message}"
                                noticeError = true
                            }
                            is WorkflowCreateOutcome.Uncertain -> {
                                phase = ImportPhase.IDLE
                                notice = outcome.message
                                noticeError = true
                                onWorkflowChanged()
                            }
                            is WorkflowCreateOutcome.Created -> {
                                val created = outcome.workflow
                                workflow = created
                                hasPendingTransfer = false
                                phase = ImportPhase.IDLE
                                notice = if (outcome.adopted) {
                                    "已匹配到现有批次 ${created.workflowId}，未重复创建"
                                } else {
                                    "已创建批次 ${created.workflowId}（${ids.size} 张），自动制作中"
                                }
                                noticeError = false
                                onWorkflowChanged()
                                if (!currentIdea.isNullOrBlank()) {
                                    phase = ImportPhase.LINKING
                                    when (val link = linkIdeaToWorkflow(studio, currentIdea, created.workflowId, "in_progress")) {
                                        is ApiResult.Success -> Unit
                                        is ApiResult.Failure -> linkError = link.error.userMessage()
                                    }
                                    phase = ImportPhase.IDLE
                                }
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                phase = ImportPhase.IDLE
                notice = "导入未完成；已上传部分会保留为可续传，不会自动重复创建批次"
                noticeError = true
            }
        }
    }

    fun retryIdeaLink() {
        val target = workflow ?: return
        val activeIdea = ideaId
        val studio = client
        if (activeIdea.isNullOrBlank() || studio == null) return
        phase = ImportPhase.LINKING
        scope.launch {
            linkError = when (val link = linkIdeaToWorkflow(studio, activeIdea, target.workflowId, "in_progress")) {
                is ApiResult.Success -> null
                is ApiResult.Failure -> link.error.userMessage()
            }
            phase = ImportPhase.IDLE
        }
    }

    StudioSheet(onDismiss = { if (phase == ImportPhase.IDLE) onDismiss() }) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SheetHeader(
                title = if (files.isEmpty()) "导入素材" else "导入 ${files.size} 张",
                subtitle = "选图后自动分类、编包并生成草稿；不会发布到频道",
                onClose = { if (phase == ImportPhase.IDLE) onDismiss() },
            )
            if (server == null) {
                WorkflowNotice("尚未连接工作室服务器。请先在设置中连接服务器后再导入，离线时不会创建任务。", true)
                WorkflowAction("打开设置", true) { onDismiss() }
            }
            if (files.isEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    WorkflowAction("选择图片", phase == ImportPhase.IDLE) {
                        scope.launch { acceptPicked(picker.pickGallery()) }
                    }
                    WorkflowAction("选择文件", phase == ImportPhase.IDLE) {
                        scope.launch { acceptPicked(picker.pickDocuments()) }
                    }
                }
                Text("手机支持相册、系统文件与分享菜单；Windows 支持多选、拖放与粘贴。单文件上限 50 MiB，GIF / 图片 / ZIP。", style = MaterialTheme.typography.labelMedium, color = palette.textMuted)
                if (hasPendingTransfer) {
                    WorkflowNotice("发现上次未完成的传输；重新选择同一批素材后点击继续即可续传。", false)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    files.take(4).forEach { file ->
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(palette.surfaceSoft)
                                .padding(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("✦", style = MaterialTheme.typography.titleMedium, color = palette.primary)
                            Text(
                                text = uploadDisplayName(file.name),
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            file.sizeBytes?.let {
                                Text(formatByteCount(it), style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
                            }
                        }
                    }
                    if (files.size > 4) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(palette.surfaceSoft)
                                .padding(vertical = 16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("+${files.size - 4}", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("处理方式", modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    Text(
                        "我的电脑 · ${if (upscale == "none") "关闭超分" else upscale} · 防闪烁 ${antiflicker.ifBlank { "none" }}",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.textPrimary,
                    )
                }
                Text(
                    text = if (phase == ImportPhase.UPLOADING && totalBytes != null) {
                        "上传中 ${formatByteCount(sentBytes)} / ${formatByteCount(totalBytes ?: 0L)}"
                    } else if (phase != ImportPhase.IDLE) {
                        "正在处理…"
                    } else if (hasPendingTransfer) {
                        "可继续上次未完成的传输"
                    } else {
                        "自动完成到草稿，不会发布到频道"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.textSecondary,
                )
                if (phase == ImportPhase.UPLOADING) {
                    val total = totalBytes
                    val fraction = if (total != null && total > 0) (sentBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
                    if (fraction != null) {
                        Box(
                            Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(palette.surfaceSoft),
                        ) {
                            Box(Modifier.fillMaxWidth(fraction).height(6.dp).background(palette.primary))
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    WorkflowAction(
                        label = when {
                            phase == ImportPhase.UPLOADING -> "上传中…"
                            phase == ImportPhase.CREATING -> "创建批次…"
                            phase == ImportPhase.LINKING -> "关联选题…"
                            hasPendingTransfer -> "继续传输"
                            else -> "开始制作"
                        },
                        enabled = phase == ImportPhase.IDLE,
                        onClick = ::startImport,
                    )
                    TextButton(enabled = phase == ImportPhase.IDLE, onClick = {
                        files = emptyList()
                        workflow = null
                        notice = null
                        linkError = null
                        uploadSummary = null
                    }) { Text("重新选择") }
                }
                TextButton(onClick = { showAdvanced = !showAdvanced }) {
                    Text(if (showAdvanced) "收起高级选项" else "高级选项 · 分类与画质")
                }
                if (showAdvanced) {
                    WorkflowCard {
                        OutlinedTextField(artist, { artist = it }, label = { Text("画师（不确定可保持待确认）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(character, { character = it }, label = { Text("角色（不确定可保持待确认）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(version, { version = it }, label = { Text("版本（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ImportUpscaleOptions.forEach { (value, label) ->
                                WorkflowChip(label, upscale == value) { selectUpscale(value) }
                            }
                        }
                        val antiflickerEnabled = antiflickerAllowedForUpscale(upscale)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ImportAntiflickerOptions.forEach { (value, label) ->
                                val disabled = value == "hybrid_mc" && !antiflickerEnabled
                                WorkflowChip(label, antiflicker == value, enabled = !disabled) {
                                    if (!disabled) antiflicker = normalizeImportAntiflicker(value, upscale)
                                }
                            }
                        }
                        if (!antiflickerEnabled) {
                            Text("关闭超分时防闪烁固定为 none。", style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
                        }
                        Text("导入成功后会按当前服务器档案记住这组分类与画质预设。", style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
                    }
                }
            }
            uploadSummary?.let { WorkflowNotice(it, false) }
            notice?.let { WorkflowNotice(it, noticeError) }
            workflow?.let { created ->
                WorkflowCard {
                    Text("识别与分组结果", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.textPrimary)
                    created.items.groupBy { Triple(it.artist, it.character, it.status) }.forEach { (group, items) ->
                        val (itemArtist, itemCharacter, status) = group
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "${itemArtist.ifBlank { "待确认" }} · ${itemCharacter.ifBlank { "待确认" }}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.textPrimary,
                                )
                                Text(
                                    "${items.size} 张 · ${WorkflowItem(items.first().stickerId, status, "", itemArtist, itemCharacter, "", "", "", "", "").statusLabel()}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.textSecondary,
                                )
                            }
                            Text("#${items.first().stickerId}", style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
                        }
                    }
                    if (created.pendingConfirmation.isNotEmpty()) {
                        WorkflowNotice("${created.pendingConfirmation.size} 项分类不确定，等待补充画师/角色后继续制作", false)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (created.jobId.isNotBlank()) {
                            TextButton(onClick = { onDismiss(); onOpenJob(created.jobId) }) { Text("查看任务") }
                        }
                        created.draftKeys.firstOrNull()?.let { key ->
                            TextButton(onClick = { onDismiss(); onReview(key) }) { Text("审核草稿") }
                        }
                    }
                }
            }
            linkError?.let { error ->
                WorkflowNotice("批次已创建，但选题关联失败：$error", true)
                WorkflowAction("重试关联选题（不会重复创建批次）", phase == ImportPhase.IDLE, ::retryIdeaLink)
            }
            Spacer(Modifier.height(18.dp))
        }
    }
}

/** Creation-home sections: pending confirmations, active batches and failed/next steps. */
@Composable
internal fun WorkflowOverview(
    manager: ConnectionManager,
    refreshKey: Int,
    onOpenJob: (String) -> Unit,
    onReview: (String) -> Unit,
    onCreateImport: () -> Unit,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    val connection by manager.state.collectAsState()
    val server = connection.mode as? ConnectionMode.Server
    val profileId = server?.profileId
    val client = remember(profileId, connection.isConnecting) {
        if (connection.isConnecting) null else manager.activeStudioClient()
    }
    var workflows by remember { mutableStateOf<List<Workflow>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var localRefresh by remember { mutableStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Map<String, Set<Int>>>(emptyMap()) }
    var confirmArtist by rememberSaveable { mutableStateOf("") }
    var confirmCharacter by rememberSaveable { mutableStateOf("") }
    var confirmVersion by rememberSaveable { mutableStateOf("") }
    var loadedProfile by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(profileId, refreshKey, localRefresh) {
        if (loadedProfile != profileId) {
            workflows = emptyList()
            loadedProfile = profileId
        }
        notice = null
        if (client == null) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        when (val result = listWorkflows(client, 100)) {
            is ApiResult.Success -> workflows = result.value
            is ApiResult.Failure -> notice = result.error.userMessage()
        }
        loading = false
    }
    // Foreground refresh while a batch is active; server holds the task even if the app sleeps.
    LaunchedEffect(profileId, workflows.any { it.isActive }) {
        if (profileId == null || workflows.none { it.isActive }) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(3_000L)
            localRefresh++
        }
    }

    if (client == null) return
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        notice?.let { WorkflowNotice(it, true) }
        val pending = workflows.filter { it.pendingConfirmation.isNotEmpty() }
        val active = workflows.filter { it.isActive }
        val failed = workflows.filter { !it.isActive && it.pendingConfirmation.isEmpty() && (it.status == "failed" || it.failed.isNotEmpty()) }
        val completed = workflows.filter { it.status == "completed" && it.pendingConfirmation.isEmpty() && it.failed.isEmpty() }

        if (pending.isNotEmpty()) {
            SectionHeading("待你确认", "${pending.sumOf { it.pendingConfirmation.size }} 项")
            pending.forEach { workflow ->
                val items = workflow.pendingConfirmation
                val ids = items.map { it.stickerId }.toSet()
                val checked = selected[workflow.workflowId]?.containsAll(ids) == true
                WorkflowCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = checked, onCheckedChange = { on ->
                            selected = selected + (workflow.workflowId to if (on) ids else emptySet())
                        })
                        Column(Modifier.weight(1f)) {
                            Text("批次 ${workflow.workflowId.take(8)}", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                            val labels = items.groupBy { it.artist to it.character }.entries.joinToString("；") { (group, list) ->
                                "${group.first.ifBlank { "待确认" }} · ${group.second.ifBlank { "待确认" }} ${list.size} 张"
                            }
                            Text(labels.ifBlank { "${items.size} 项待补充" }, style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                        }
                        TextButton(onClick = { onCreateImport() }) { Text("继续导入") }
                    }
                    Text("补充画师与角色", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    OutlinedTextField(confirmArtist, { confirmArtist = it }, label = { Text("画师") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(confirmCharacter, { confirmCharacter = it }, label = { Text("角色") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(confirmVersion, { confirmVersion = it }, label = { Text("版本（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    WorkflowAction("确认所选分组", !busy && checked) {
                        if (confirmArtist.isBlank() || confirmCharacter.isBlank()) {
                            notice = "确认前请填写画师和角色。"
                            return@WorkflowAction
                        }
                        val api = client ?: return@WorkflowAction
                        val body = buildJsonObject {
                            put("sticker_ids", JsonArray(ids.map(::JsonPrimitive)))
                            put("artist", JsonPrimitive(confirmArtist.trim()))
                            put("character", JsonPrimitive(confirmCharacter.trim()))
                            if (confirmVersion.isNotBlank()) put("version", JsonPrimitive(confirmVersion.trim()))
                        }
                        scope.launch {
                            busy = true
                            when (val result = api.studioRequest("/api/v1/workflows/${workflow.workflowId}/confirm", HttpMethod.Post, body)) {
                                is ApiResult.Success -> {
                                    result.value.toWorkflowOrNull()?.let { updated ->
                                        workflows = workflows.map { if (it.workflowId == updated.workflowId) updated else it }
                                    }
                                    selected = selected - workflow.workflowId
                                    notice = null
                                    confirmArtist = ""; confirmCharacter = ""; confirmVersion = ""
                                }
                                is ApiResult.Failure -> notice = "确认失败：${result.error.userMessage()}"
                            }
                            busy = false
                        }
                    }
                }
            }
        }

        if (active.isNotEmpty()) {
            SectionHeading("正在制作", "${active.size} 个批次")
            active.forEach { workflow ->
                WorkflowCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = palette.primary)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("批次 ${workflow.workflowId.take(8)}", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                            Text(
                                "${workflow.items.size} 项 · ${workflow.items.groupingBy { it.status }.eachCount().entries.joinToString(" ")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(onClick = { workflow.jobId.takeIf { it.isNotBlank() }?.let(onOpenJob) ?: Unit }) {
                            Text(if (workflow.jobId.isNotBlank()) "展开任务中心" else "查看批次")
                        }
                    }
                    val failureHint = workflow.items.map { it.nextStepHint() }.distinct().joinToString(" / ")
                    if (failureHint.isNotBlank()) {
                        Text("下一步：$failureHint", style = MaterialTheme.typography.labelSmall, color = palette.warningContent)
                    }
                }
            }
        }

        if (failed.isNotEmpty()) {
            SectionHeading("需要处理", "${failed.size} 个批次")
            failed.forEach { workflow ->
                WorkflowCard {
                    Text("批次 ${workflow.workflowId.take(8)} · ${workflowStatusLabel(workflow.status)}", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                    workflow.items.filter { it.status == "failed" }.take(3).forEach { item ->
                        val hint = item.nextStepHint()
                        val raw = item.errorMessage.take(180)
                        Text("贴纸 #${item.stickerId} · 下一步：$hint" + if (raw.isNotBlank()) "（$raw）" else "", style = MaterialTheme.typography.labelSmall, color = palette.dangerContent)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val retryIds = workflow.failed.map { it.stickerId }
                        if (retryIds.isNotEmpty()) {
                            WorkflowAction("重试失败项", !busy) {
                                val api = client ?: return@WorkflowAction
                                scope.launch {
                                    busy = true
                                    val body = buildJsonObject {
                                        put("sticker_ids", JsonArray(retryIds.map(::JsonPrimitive)))
                                    }
                                    when (val result = api.studioRequest("/api/v1/workflows/${workflow.workflowId}/retry", HttpMethod.Post, body)) {
                                        is ApiResult.Success -> {
                                            result.value.toWorkflowOrNull()?.let { updated ->
                                                workflows = workflows.map { if (it.workflowId == updated.workflowId) updated else it }
                                            }
                                            notice = null
                                        }
                                        is ApiResult.Failure -> notice = "重试失败：${result.error.userMessage()}"
                                    }
                                    busy = false
                                }
                            }
                        }
                        if (workflow.jobId.isNotBlank()) {
                            TextButton(onClick = { onOpenJob(workflow.jobId) }) { Text("查看任务") }
                        }
                    }
                }
            }
        }

        if (completed.isNotEmpty()) {
            SectionHeading("草稿已就绪", "${completed.size} 个批次")
            completed.forEach { workflow ->
                val keys = workflow.draftKeys
                WorkflowCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("批次 ${workflow.workflowId.take(8)}", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                            Text("${workflow.items.size} 张 · 草稿 ${keys.size} 份", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                        }
                        keys.firstOrNull()?.let { key ->
                            WorkflowAction("去预览", true) { onReview(key) }
                        }
                    }
                    keys.drop(1).forEach { key ->
                        TextButton(onClick = { onReview(key) }) { Text("审核草稿 $key") }
                    }
                }
            }
        }
        if (loading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = palette.primary)
                Spacer(Modifier.width(8.dp))
                Text("正在加载批次…", style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
            }
        }
        if (client != null && !loading && workflows.isEmpty() && notice == null) {
            Text("还没有制作批次。导入素材后会自动分类、编包并生成草稿。", style = MaterialTheme.typography.labelMedium, color = palette.textMuted)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !loading, onClick = { localRefresh++ }) { Text("刷新批次") }
        }
    }
}

@Composable
private fun SectionHeading(title: String, meta: String) {
    val palette = studioPalette()
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = palette.textPrimary)
        Text(meta, style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
    }
}

@Composable
private fun WorkflowCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = palette.surface,
        shadowElevation = 1.dp,
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp), content = content)
    }
}

@Composable
private fun WorkflowNotice(message: String, error: Boolean) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = if (error) palette.dangerFill else palette.successFill,
    ) {
        Text(
            message,
            modifier = Modifier.padding(12.dp),
            style = MaterialTheme.typography.labelMedium,
            color = if (error) palette.dangerContent else palette.successContent,
        )
    }
}

@Composable
private fun WorkflowAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    val palette = studioPalette()
    Text(
        text = label,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (enabled) palette.primary else palette.textMuted)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
        color = palette.onPrimary,
        maxLines = 1,
    )
}

@Composable
private fun WorkflowChip(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val palette = studioPalette()
    Text(
        label,
        modifier = Modifier
            .clip(CircleShape)
            .background(if (selected && enabled) palette.editFill else palette.surfaceSoft)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        style = MaterialTheme.typography.labelSmall,
        color = when {
            !enabled -> palette.textMuted.copy(alpha = 0.55f)
            selected -> palette.editContent
            else -> palette.textSecondary
        },
    )
}

private fun placeholder(value: String): Boolean = value.trim().lowercase() in PLACEHOLDER_METADATA
