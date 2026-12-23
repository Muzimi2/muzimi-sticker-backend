package io.muzimi.studio.shared.workflow

import io.ktor.http.HttpMethod
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.MuzimiApiClient
import io.muzimi.studio.shared.net.userMessage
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

data class WorkflowItem(
    val stickerId: Int,
    val status: String,
    val stage: String,
    val artist: String,
    val character: String,
    val version: String,
    val source: String,
    val errorMessage: String,
    val packId: String,
    val draftKey: String,
)

data class Workflow(
    val workflowId: String,
    val jobId: String,
    val status: String,
    val upscale: String,
    val antiflicker: String,
    val ideaId: String,
    val createdAt: String,
    val updatedAt: String,
    val errorMessage: String,
    val items: List<WorkflowItem>,
) {
    val pendingConfirmation: List<WorkflowItem> get() = items.filter { it.status == "needs_confirmation" }
    val failed: List<WorkflowItem> get() = items.filter { it.status == "failed" }
    val draftKeys: List<String> get() = items.map { it.draftKey }.filter { it.isNotBlank() }.distinct()
    val isActive: Boolean get() = status == "queued" || status == "running"
}

fun WorkflowItem.nextStepHint(): String = when {
    status == "needs_confirmation" -> "补充画师"
    errorMessage.contains("offline", ignoreCase = true) || errorMessage.contains("离线") -> "电脑离线"
    errorMessage.contains("preview", ignoreCase = true) || errorMessage.contains("预览") -> "重新制作预览"
    artist.isBlank() || artist.lowercase() in PLACEHOLDER_METADATA -> "补充画师"
    else -> "重新制作"
}

val PLACEHOLDER_METADATA: Set<String> = setOf(
    "", "manual", "general", "unknown", "unclassified", "未分类", "未分类_待核验", "待确认",
)

fun workflowStatusLabel(status: String): String = when (status) {
    "queued" -> "排队中"
    "running" -> "制作中"
    "needs_confirmation" -> "待确认"
    "failed" -> "失败"
    "completed" -> "已完成"
    else -> status.ifBlank { "未知状态" }
}

fun WorkflowItem.statusLabel(): String = when (status) {
    "queued" -> "排队中"
    "running" -> "制作中"
    "needs_confirmation" -> "待确认"
    "failed" -> "失败"
    "completed" -> "已完成"
    else -> status.ifBlank { "未知状态" }
}

fun JsonObject.toWorkflowOrNull(): Workflow? = runCatching {
    val items = this["items"]?.jsonArray.orEmpty().map { element ->
        val item = element.jsonObject
        fun string(key: String) = item[key]?.jsonPrimitive?.contentOrNull.orEmpty()
        WorkflowItem(
            stickerId = item["sticker_id"]?.jsonPrimitive?.intOrNull ?: return null,
            status = string("status"),
            stage = string("stage"),
            artist = string("artist"),
            character = string("character"),
            version = string("version"),
            source = string("source"),
            errorMessage = string("error_msg"),
            packId = string("pack_id"),
            draftKey = string("draft_key"),
        )
    }
    fun string(key: String) = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
    val id = string("workflow_id")
    if (id.isBlank()) return null
    Workflow(
        workflowId = id,
        jobId = string("job_id"),
        status = string("status"),
        upscale = string("upscale"),
        antiflicker = string("antiflicker"),
        ideaId = string("idea_id"),
        createdAt = string("created_at"),
        updatedAt = string("updated_at"),
        errorMessage = string("error_msg"),
        items = items,
    )
}.getOrNull()

suspend fun listWorkflows(
    client: MuzimiApiClient,
    limit: Int = 100,
): ApiResult<List<Workflow>> {
    val result = client.studioRequest("/api/v1/workflows", query = mapOf("limit" to limit.toString()))
    return when (result) {
        is ApiResult.Failure -> result
        is ApiResult.Success -> {
            val items = result.value["items"]?.let { element ->
                runCatching { element.jsonArray }.getOrNull()
            }.orEmpty().mapNotNull { runCatching { it.jsonObject.toWorkflowOrNull() }.getOrNull() }
            ApiResult.Success(items)
        }
    }
}

/** Finds an already-created batch covering exactly the selected sticker ids (and idea, if given). */
suspend fun findExistingWorkflow(
    client: MuzimiApiClient,
    stickerIds: List<Int>,
    ideaId: String?,
): Workflow? {
    val wanted = stickerIds.toSet()
    if (wanted.isEmpty()) return null
    val listed = listWorkflows(client, limit = 500)
    val workflows = (listed as? ApiResult.Success)?.value ?: return null
    return workflows.firstOrNull { workflow ->
        val ids = workflow.items.map { it.stickerId }.toSet()
        ids == wanted && (ideaId.isNullOrBlank() || workflow.ideaId == ideaId || workflow.ideaId.isBlank())
    }
}

sealed interface WorkflowCreateOutcome {
    data class Created(val workflow: Workflow, val adopted: Boolean = false) : WorkflowCreateOutcome
    /** Request failed in a way where the server may have created the batch; never auto-recreate. */
    data class Uncertain(val message: String) : WorkflowCreateOutcome
    data class Rejected(val message: String, val error: ApiError? = null) : WorkflowCreateOutcome
}

/**
 * Creates one batch for the uploaded stickers. Before creating it checks the server for an
 * existing batch covering the same stickers (dedupe), and after an ambiguous failure it only
 * re-checks the list instead of sending another create request.
 */
suspend fun createWorkflowOnce(
    client: MuzimiApiClient,
    stickerIds: List<Int>,
    upscale: String = "none",
    antiflicker: String = "none",
    ideaId: String? = null,
): WorkflowCreateOutcome {
    val ids = stickerIds.distinct()
    if (ids.isEmpty()) return WorkflowCreateOutcome.Rejected("没有可创建批次的贴纸")
    findExistingWorkflow(client, ids, ideaId)?.let { existing ->
        return WorkflowCreateOutcome.Created(existing, adopted = true)
    }
    val body = buildJsonObject {
        put("sticker_ids", JsonArray(ids.map(::JsonPrimitive)))
        put("upscale", JsonPrimitive(upscale.ifBlank { "none" }))
        put("antiflicker", JsonPrimitive(antiflicker.ifBlank { "none" }))
        if (!ideaId.isNullOrBlank()) put("idea_id", JsonPrimitive(ideaId))
    }
    return when (val created = client.studioRequest("/api/v1/workflows", HttpMethod.Post, body)) {
        is ApiResult.Success -> {
            val workflow = created.value.toWorkflowOrNull()
            if (workflow == null) {
                val existing = findExistingWorkflow(client, ids, ideaId)
                if (existing != null) {
                    WorkflowCreateOutcome.Created(existing, adopted = true)
                } else {
                    WorkflowCreateOutcome.Uncertain("批次创建响应无效；请刷新批次列表核对，不会自动重复创建。")
                }
            } else {
                WorkflowCreateOutcome.Created(workflow, adopted = false)
            }
        }
        is ApiResult.Failure -> {
            val error = created.error
            val definiteRejection = error is ApiError.Http && error.status in 400..499
            if (definiteRejection) {
                WorkflowCreateOutcome.Rejected(error.userMessage(), error)
            } else {
                // Network/timeout/5xx: the server may have created the batch. Reconcile first.
                val existing = findExistingWorkflow(client, ids, ideaId)
                if (existing != null) {
                    WorkflowCreateOutcome.Created(existing, adopted = true)
                } else {
                    WorkflowCreateOutcome.Uncertain(
                        "批次创建请求结果未确认（${error.userMessage()}）。请刷新批次列表核对，不会自动重复创建。",
                    )
                }
            }
        }
    }
}

/** Links an idea to an existing batch; failure never triggers another batch creation. */
suspend fun linkIdeaToWorkflow(
    client: MuzimiApiClient,
    ideaId: String,
    workflowId: String,
    currentStatus: String,
): ApiResult<JsonObject> {
    val body = buildJsonObject {
        put("batch_id", JsonPrimitive(workflowId))
        if (currentStatus != "done") put("status", JsonPrimitive("in_progress"))
    }
    val path = "/api/v1/ideas/" + encodeWorkflowPathSegment(ideaId)
    return client.studioRequest(path, HttpMethod.Patch, body)
}

/** Marks an idea done when the user explicitly confirms its goals are completed. */
suspend fun finishIdeaForDraft(
    client: MuzimiApiClient,
    ideaId: String,
    draftKey: String,
): ApiResult<JsonObject> {
    val path = "/api/v1/ideas/" + encodeWorkflowPathSegment(ideaId)
    return client.studioRequest(
        path,
        HttpMethod.Patch,
        buildJsonObject {
            put("draft_key", JsonPrimitive(draftKey))
            put("status", JsonPrimitive("done"))
        },
    )
}

fun encodeWorkflowPathSegment(value: String): String = buildString {
    value.encodeToByteArray().forEach { byte ->
        val code = byte.toInt() and 0xff
        val char = code.toChar()
        if (char.isLetterOrDigit() || char in "-._~") append(char)
        else append("%${code.toString(16).uppercase().padStart(2, '0')}")
    }
}

fun JsonObject.workflowErrorMessage(): String =
    this["detail"]?.jsonPrimitive?.contentOrNull
        ?: this["message"]?.jsonPrimitive?.contentOrNull
        ?: ""
