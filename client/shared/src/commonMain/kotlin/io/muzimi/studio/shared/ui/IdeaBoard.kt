package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val IDEAS_PAGE_SIZE = 50
private val IdeaJson = Json { ignoreUnknownKeys = true }

private data class BoardIdea(
    val id: String,
    val title: String,
    val notes: String,
    val feedback: String,
    val priority: String,
    val publicationId: String,
    val batchId: String,
    val draftKey: String,
    val status: String,
    val completionNote: String,
    val createdAt: String,
    val updatedAt: String,
)

private fun JsonObject.toBoardIdea() = BoardIdea(
    id = this["idea_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
    title = this["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
    notes = this["notes"]?.jsonPrimitive?.contentOrNull.orEmpty(),
    feedback = this["feedback"]?.jsonPrimitive?.contentOrNull.orEmpty(),
    priority = this["priority"]?.jsonPrimitive?.contentOrNull ?: "normal",
    publicationId = this["publication_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
    batchId = this["batch_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
    draftKey = this["draft_key"]?.jsonPrimitive?.contentOrNull.orEmpty(),
    status = this["status"]?.jsonPrimitive?.contentOrNull ?: "planned",
    completionNote = this["completion_note"]?.jsonPrimitive?.contentOrNull.orEmpty(),
    createdAt = this["created_at"]?.jsonPrimitive?.contentOrNull.orEmpty(),
    updatedAt = this["updated_at"]?.jsonPrimitive?.contentOrNull.orEmpty(),
)

private data class IdeaBoardKey(val profileId: String?, val search: String, val status: String)

@Composable
internal fun IdeaBoard(
    manager: ConnectionManager,
    sourcePost: String?,
    onImport: (String) -> Unit,
    onOpenSettings: () -> Unit = {},
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    val mode = manager.state.collectAsState().value.mode
    val profileId = (mode as? io.muzimi.studio.shared.profile.ConnectionMode.Server)?.profileId
    var search by rememberSaveable(profileId) { mutableStateOf("") }
    var filter by rememberSaveable(profileId) { mutableStateOf("planned") }
    var ideas by remember(profileId) { mutableStateOf<List<BoardIdea>>(emptyList()) }
    var loading by remember(profileId) { mutableStateOf(false) }
    var loaded by remember(profileId) { mutableStateOf(false) }
    var error by remember(profileId) { mutableStateOf<String?>(null) }
    var activeKey by remember(profileId) { mutableStateOf<IdeaBoardKey?>(null) }
    var editingId by rememberSaveable(profileId) { mutableStateOf<String?>(null) }
    var createNew by rememberSaveable(profileId) { mutableStateOf(false) }
    var saving by remember(profileId) { mutableStateOf(false) }
    var mutationError by remember(profileId) { mutableStateOf<String?>(null) }
    var title by rememberSaveable(profileId) { mutableStateOf("") }
    var notes by rememberSaveable(profileId) { mutableStateOf("") }
    var feedback by rememberSaveable(profileId) { mutableStateOf("") }
    var priority by rememberSaveable(profileId) { mutableStateOf("normal") }
    var status by rememberSaveable(profileId) { mutableStateOf("planned") }
    var completionNote by rememberSaveable(profileId) { mutableStateOf("") }
    var attachSource by rememberSaveable(profileId, sourcePost) { mutableStateOf(sourcePost.orEmpty()) }

    val currentKey = IdeaBoardKey(profileId, search.trim(), filter)
    LaunchedEffect(currentKey, manager) {
        activeKey = currentKey
        if (profileId == null) {
            loaded = true
            loading = false
            ideas = emptyList()
            error = "请先连接服务器以查看隔离的选题库"
            return@LaunchedEffect
        }
        loading = true
        loaded = false
        error = null
        try {
            val client = manager.activeStudioClient()
            if (client == null) {
                error = "当前连接不可用，请重新连接"
            } else {
                val query = linkedMapOf<String, String?>(
                    "q" to currentKey.search.ifBlank { null },
                    "limit" to IDEAS_PAGE_SIZE.toString(),
                    "offset" to "0",
                )
                if (currentKey.status != "all") query["status"] = currentKey.status
                when (val result = client.studioRequest("/api/v1/ideas", query = query)) {
                    is ApiResult.Failure -> if (activeKey == currentKey) error = result.error.userMessage()
                    is ApiResult.Success -> if (activeKey == currentKey && manager.activeStudioClient() === client) {
                        ideas = result.value["items"]?.jsonArray?.map { it.jsonObject.toBoardIdea() }.orEmpty()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (activeKey == currentKey) error = "加载选题失败，请重试"
        } finally {
            if (activeKey == currentKey) {
                loading = false
                loaded = true
            }
        }
    }

    Column(Modifier.fillMaxSize().fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("选题", style = MaterialTheme.typography.headlineSmall, color = palette.textPrimary)
                Text("从反馈到创作，逐步归档每个灵感", style = MaterialTheme.typography.labelMedium, color = palette.textMuted)
            }
            BoardAction("设置", onClick = onOpenSettings)
            Spacer(Modifier.width(6.dp))
            BoardAction("＋ 新建选题", onClick = {
                prepareIdeaEditor(null, "") { t, n, f, p, s, c -> title = t; notes = n; feedback = f; priority = p; status = s; completionNote = c }
                attachSource = ""
                editingId = null
                createNew = true
                mutationError = null
            })
        }
        SearchField(search, { search = it }, "搜索选题与反馈", Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 4.dp))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 8.dp).clip(CircleShape)
                .background(palette.surfaceSoft).padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            listOf("planned" to "想做", "in_progress" to "制作中", "done" to "已完成", "all" to "全部").forEach { (value, label) ->
                val selected = filter == value
                Box(Modifier.weight(1f).clip(CircleShape).background(if (selected) palette.surface else palette.surfaceSoft)
                    .clickable { filter = value }.padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                    Text(label, style = MaterialTheme.typography.labelSmall, color = if (selected) palette.textPrimary else palette.textMuted, maxLines = 1)
                }
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when {
                loading && !loaded -> androidx.compose.material3.CircularProgressIndicator(Modifier.align(Alignment.Center), color = palette.primary)
                error != null && ideas.isEmpty() -> Column(Modifier.fillMaxSize().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Text(error.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = palette.dangerContent)
                    Spacer(Modifier.height(12.dp))
                    BoardAction("重试", onClick = { loaded = false; activeKey = null })
                }
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 22.dp, top = 8.dp, end = 22.dp, bottom = 110.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (!sourcePost.isNullOrBlank()) item(key = "source-publication") {
                        SourcePublicationCard(sourcePost, onAdd = {
                            prepareIdeaEditor(null, "") { t, n, f, p, s, c -> title = t; notes = n; feedback = f; priority = p; status = s; completionNote = c }
                            attachSource = sourcePost
                            editingId = null
                            createNew = true
                            mutationError = null
                        })
                    }
                    if (error != null) item(key = "ideas-refresh-warning") {
                        Text(error.orEmpty(), Modifier.fillMaxWidth().padding(8.dp), style = MaterialTheme.typography.labelSmall, color = palette.warningContent)
                    }
                    if (ideas.isEmpty() && loaded) item(key = "ideas-empty") {
                        Column(Modifier.fillMaxWidth().padding(vertical = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(if (filter == "done") "还没有完成的选题" else "还没有匹配的选题", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                            Spacer(Modifier.height(6.dp))
                            Text("频道发布与创作灵感可以在这里拆成可跟进的计划。", style = MaterialTheme.typography.bodyMedium, color = palette.textMuted)
                        }
                    }
                    items(ideas, key = { "idea:${it.id}" }) { idea ->
                        IdeaCard(
                            idea,
                            onClick = {
                                editingId = idea.id
                                createNew = false
                                title = idea.title; notes = idea.notes; feedback = idea.feedback
                                priority = idea.priority; status = idea.status; completionNote = idea.completionNote
                                attachSource = idea.publicationId
                                mutationError = null
                            },
                            onImport = { onImport(idea.id) },
                        )
                    }
                }
            }
            if (loading && loaded) androidx.compose.material3.CircularProgressIndicator(Modifier.align(Alignment.TopEnd).padding(12.dp), color = palette.primary, strokeWidth = 2.dp)
        }
    }

    if (createNew || editingId != null) {
        val existing = ideas.firstOrNull { it.id == editingId }
        AlertDialog(
            onDismissRequest = { if (!saving) { createNew = false; editingId = null; mutationError = null } },
            title = { Text(if (existing == null) "新建选题" else "编辑选题", color = palette.textPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), label = { Text("选题") }, singleLine = true, enabled = !saving)
                    OutlinedTextField(notes, { notes = it }, Modifier.fillMaxWidth(), label = { Text("创作备注") }, minLines = 2, maxLines = 4, enabled = !saving)
                    OutlinedTextField(feedback, { feedback = it }, Modifier.fillMaxWidth(), label = { Text("频道反馈") }, minLines = 2, maxLines = 4, enabled = !saving)
                    Text("优先级", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        listOf("low" to "稍后", "normal" to "普通", "high" to "优先").forEach { (value, label) ->
                            BoardChip(label, priority == value) { priority = value }
                        }
                    }
                    Text("进度", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        listOf("planned" to "想做", "in_progress" to "制作中", "done" to "已完成").forEach { (value, label) ->
                            BoardChip(label, status == value) { status = value }
                        }
                    }
                    if (status == "done") OutlinedTextField(completionNote, { completionNote = it }, Modifier.fillMaxWidth(), label = { Text("完成说明") }, minLines = 1, maxLines = 3, enabled = !saving)
                    if (!attachSource.isNullOrBlank()) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("关联发布记录", style = MaterialTheme.typography.labelMedium, color = palette.successContent)
                            Text("移除关联", Modifier.clickable { attachSource = "" }.padding(5.dp), style = MaterialTheme.typography.labelSmall, color = palette.dangerContent)
                        }
                    }
                    mutationError?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = palette.dangerContent) }
                }
            },
            confirmButton = {
                TextButton(enabled = !saving && title.isNotBlank() && (editingId == null || existing != null), onClick = {
                    val editing = existing
                    val editingIdSnapshot = editingId
                    val selectedPublication = attachSource
                    saving = true
                    mutationError = null
                    scope.launch {
                        try {
                            val client = manager.activeStudioClient()
                            if (client == null) {
                                mutationError = "连接已更换，请先重新连接后再保存"
                            } else {
                                val payload = buildJsonObject {
                                    put("title", title.trim()); put("notes", notes.trim()); put("feedback", feedback.trim())
                                    put("priority", priority); put("status", status); put("completion_note", completionNote.trim())
                                    put("publication_id", selectedPublication)
                                    put("draft_key", editing?.draftKey.orEmpty()); put("batch_id", editing?.batchId.orEmpty())
                                }
                                val path = editingIdSnapshot?.let { "/api/v1/ideas/${encodeIdeaPath(it)}" } ?: "/api/v1/ideas"
                                val method = if (editing == null) HttpMethod.Post else HttpMethod.Patch
                                when (val result = client.studioRequest(path, method, payload)) {
                                    is ApiResult.Failure -> mutationError = result.error.userMessage()
                                    is ApiResult.Success -> {
                                        if (manager.activeStudioClient() === client) {
                                            val saved = result.value.toBoardIdea()
                                            ideas = if (ideas.any { it.id == saved.id }) ideas.map { if (it.id == saved.id) saved else it } else listOf(saved) + ideas
                                            createNew = false; editingId = null; mutationError = null
                                            onImport(saved.id)
                                        } else mutationError = "连接已更换；已忽略旧档案响应"
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            mutationError = "保存失败，请检查连接后重试"
                        } finally {
                            saving = false
                        }
                    }
                }) { Text(if (saving) "保存中…" else "保存选题") }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = { createNew = false; editingId = null; mutationError = null }) { Text("取消") }
            },
            containerColor = palette.surface,
        )
    }
}

private inline fun prepareIdeaEditor(
    idea: BoardIdea?,
    initialTitle: String,
    fill: (title: String, notes: String, feedback: String, priority: String, status: String, completion: String) -> Unit,
) {
    fill(idea?.title ?: initialTitle, idea?.notes.orEmpty(), idea?.feedback.orEmpty(), idea?.priority ?: "normal", idea?.status ?: "planned", idea?.completionNote.orEmpty())
}

private fun encodeIdeaPath(id: String): String = id.map { character ->
    if (character.isLetterOrDigit() || character in "-._~") character.toString() else character.code.toString(16).uppercase().padStart(2, '0').let { "%$it" }
}.joinToString("")

@Composable
private fun SourcePublicationCard(publicationId: String, onAdd: () -> Unit) {
    val palette = studioPalette()
    Surface(Modifier.fillMaxWidth(), color = palette.editFill, shape = RoundedCornerShape(21.dp)) {
        Row(Modifier.fillMaxWidth().padding(17.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("来自频道", style = MaterialTheme.typography.labelMedium, color = palette.editContent)
                Spacer(Modifier.height(4.dp))
                Text("把反馈整理成下一步选题", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                Text("关联发布记录 · ${publicationId.take(14)}", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            BoardAction("加入选题", onAdd)
        }
    }
}

@Composable
private fun IdeaCard(idea: BoardIdea, onClick: () -> Unit, onImport: () -> Unit) {
    val palette = studioPalette()
    Surface(Modifier.fillMaxWidth().clickable(onClick = onClick), shape = RoundedCornerShape(18.dp), color = palette.surface, shadowElevation = 1.dp) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(45.dp).height(51.dp).clip(RoundedCornerShape(14.dp)).background(when (idea.status) { "done" -> palette.successFill; "in_progress" -> palette.editFill; else -> palette.previewCell }), contentAlignment = Alignment.Center) {
                Text(when (idea.status) { "done" -> "✓"; "in_progress" -> "…"; else -> "✳" }, style = MaterialTheme.typography.titleMedium, color = when (idea.status) { "done" -> palette.successContent; "in_progress" -> palette.editContent; else -> palette.primary })
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(idea.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = palette.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(when (idea.priority) { "high" -> "优先"; "low" -> "稍后"; else -> "普通" }, style = MaterialTheme.typography.labelSmall, color = if (idea.priority == "high") palette.warningContent else palette.textMuted)
                }
                Spacer(Modifier.height(3.dp))
                Text(idea.feedback.ifBlank { idea.notes.ifBlank { "可补充反馈与创作备注" } }, style = MaterialTheme.typography.labelMedium, color = palette.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(5.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(if (idea.publicationId.isNotBlank()) "已关联频道发布" else when (idea.status) { "done" -> "已完成"; "in_progress" -> "正在制作"; else -> "创作待办" }, style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
                    Text("导入创作", Modifier.clickable(onClick = onImport).padding(start = 8.dp), style = MaterialTheme.typography.labelSmall, color = palette.successContent)
                }
            }
        }
    }
}

@Composable
private fun BoardChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val palette = studioPalette()
    Text(label, Modifier.clip(CircleShape).background(if (selected) palette.editFill else palette.surfaceSoft).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 7.dp), style = MaterialTheme.typography.labelSmall, color = if (selected) palette.editContent else palette.textSecondary)
}

@Composable
private fun BoardAction(label: String, onClick: () -> Unit) {
    val palette = studioPalette()
    Text(label, Modifier.clip(CircleShape).background(palette.surface).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 9.dp), style = MaterialTheme.typography.labelMedium, color = palette.successContent, maxLines = 1)
}
