package io.muzimi.studio.shared.jobs

import io.muzimi.studio.shared.api.generated.JobOut
import io.muzimi.studio.shared.net.ApiJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal data class JobLogDraft(
    val kind: JobLogKind,
    val text: String,
)

internal data class JobEventEffects(
    val status: String? = null,
    val stage: String? = null,
    val action: String? = null,
    val requiresGpu: Boolean? = null,
    val progressCurrent: Int? = null,
    val progressTotal: Int? = null,
    val progressMessage: String? = null,
    val errorMsg: String? = null,
    val result: JsonObject? = null,
)

internal data class ParsedJobEvent(
    val effects: JobEventEffects = JobEventEffects(),
    val needsSnapshot: Boolean = false,
    val log: JobLogDraft? = null,
    val mutatesState: Boolean = false,
)

internal object JobEventProcessor {
    private const val MAX_LOG_TEXT = 4000

    fun parse(frame: SseFrame): ParsedJobEvent {
        val element = runCatching { ApiJson.parseToJsonElement(frame.data) }.getOrNull()
        val obj = element as? JsonObject
        val primitive = element as? JsonPrimitive
        val event = frame.event.lowercase()
        return when (event) {
            "status" -> parseStatus(obj, frame)
            "progress" -> parseProgress(obj, frame)
            "log" -> parseLog(obj, primitive, frame)
            "result" -> parseResult(obj, frame)
            "error" -> parseError(obj, frame)
            else -> parseUnknown(event, element, primitive, frame)
        }
    }

    private fun parseStatus(obj: JsonObject?, frame: SseFrame): ParsedJobEvent {
        val status = obj?.stringField("status")?.takeIf { it.isNotBlank() }
        val message = obj?.stringField("message")?.takeIf { it.isNotBlank() }
        val errorMsg = obj?.stringField("error_msg")?.takeIf { it.isNotBlank() }
        val log = when {
            errorMsg != null -> JobLogDraft(JobLogKind.ERROR, truncate(errorMsg))
            message != null -> JobLogDraft(JobLogKind.STATUS, truncate(message))
            status != null -> JobLogDraft(JobLogKind.STATUS, "状态：$status")
            else -> null
        }
        val effects = JobEventEffects(
            status = status,
            stage = obj?.stringField("stage")?.takeIf { it.isNotBlank() },
            action = obj?.stringField("action")?.takeIf { it.isNotBlank() },
            requiresGpu = obj?.boolField("requires_gpu"),
            errorMsg = errorMsg,
        )
        return ParsedJobEvent(
            effects = effects,
            needsSnapshot = obj == null || status == null,
            log = log,
            mutatesState = true,
        )
    }

    private fun parseProgress(obj: JsonObject?, frame: SseFrame): ParsedJobEvent {
        val current = obj?.intField("current")?.takeIf { it >= 0 }
        val total = obj?.intField("total")?.takeIf { it >= 0 }
        val message = obj?.stringField("message")
        val complete = current != null && total != null
        val log = when {
            complete -> {
                val base = formatJobProgress(current!!, total!!, message.orEmpty().trim())
                JobLogDraft(JobLogKind.PROGRESS, truncate(base))
            }
            !message.isNullOrBlank() -> JobLogDraft(JobLogKind.PROGRESS, truncate(message))
            else -> null
        }
        return ParsedJobEvent(
            effects = JobEventEffects(
                progressCurrent = if (complete) current else null,
                progressTotal = if (complete) total else null,
                progressMessage = message,
            ),
            needsSnapshot = obj == null || !complete,
            log = log,
            mutatesState = true,
        )
    }

    private fun parseLog(obj: JsonObject?, primitive: JsonPrimitive?, frame: SseFrame): ParsedJobEvent {
        val text = obj?.stringField("message")
            ?: obj?.stringField("line")
            ?: obj?.stringField("text")
            ?: primitive?.takeIf { it.isString }?.contentOrNull
            ?: frame.data.takeIf { it.isNotBlank() }
        return ParsedJobEvent(
            log = text?.takeIf { it.isNotBlank() }?.let { JobLogDraft(JobLogKind.LOG, truncate(it)) },
        )
    }

    private fun parseResult(obj: JsonObject?, frame: SseFrame): ParsedJobEvent {
        val status = obj?.stringField("status")?.takeIf { it.isNotBlank() }
        val result = obj?.get("result") as? JsonObject
        val message = obj?.stringField("message")?.takeIf { it.isNotBlank() }
        val log = when {
            status != null -> JobLogDraft(JobLogKind.RESULT, "结果：$status")
            message != null -> JobLogDraft(JobLogKind.RESULT, truncate(message))
            else -> null
        }
        return ParsedJobEvent(
            effects = JobEventEffects(status = status, result = result),
            needsSnapshot = obj == null || status == null || result == null,
            log = log,
            mutatesState = true,
        )
    }

    private fun parseError(obj: JsonObject?, frame: SseFrame): ParsedJobEvent {
        val status = obj?.stringField("status")?.takeIf { it.isNotBlank() }
        val errorMsg = (obj?.stringField("error_msg") ?: obj?.stringField("message"))
            ?.takeIf { it.isNotBlank() }
        return ParsedJobEvent(
            effects = JobEventEffects(status = status, errorMsg = errorMsg),
            needsSnapshot = obj == null || status == null || errorMsg == null,
            log = errorMsg?.let { JobLogDraft(JobLogKind.ERROR, truncate(it)) },
            mutatesState = true,
        )
    }

    private fun parseUnknown(
        event: String,
        element: JsonElement?,
        primitive: JsonPrimitive?,
        frame: SseFrame,
    ): ParsedJobEvent {
        val raw = when {
            primitive != null && primitive.isString -> primitive.contentOrNull
            element is JsonObject -> frame.data
            primitive != null && primitive.contentOrNull != "null" -> primitive.contentOrNull
            else -> frame.data.takeIf { it.isNotBlank() && it.trim() != "null" }
        }
        val text = raw?.takeIf { it.isNotBlank() }?.let { value ->
            if (event == "message") value else "[$event] $value"
        }
        return ParsedJobEvent(log = text?.let { JobLogDraft(JobLogKind.EVENT, truncate(it)) })
    }

    fun applyEffects(snapshot: JobOut, effects: JobEventEffects): JobOut {
        var updated = snapshot
        effects.status?.let { updated = updated.copy(status = it) }
        effects.stage?.let { updated = updated.copy(stage = it) }
        effects.action?.let { updated = updated.copy(action = it) }
        effects.requiresGpu?.let { updated = updated.copy(requiresGpu = it) }
        effects.progressCurrent?.let { updated = updated.copy(progressCurrent = it) }
        effects.progressTotal?.let { updated = updated.copy(progressTotal = it) }
        effects.progressMessage?.let { updated = updated.copy(progressMessage = it) }
        effects.errorMsg?.let { updated = updated.copy(errorMsg = it) }
        effects.result?.let { updated = updated.copy(result = it) }
        return updated
    }

    private fun truncate(text: String): String =
        if (text.length <= MAX_LOG_TEXT) text else text.take(MAX_LOG_TEXT) + "…"

    private fun JsonObject.stringField(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.intField(name: String): Int? =
        (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.contentOrNull?.toIntOrNull()

    private fun JsonObject.boolField(name: String): Boolean? =
        (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.contentOrNull?.toBooleanStrictOrNull()
}
