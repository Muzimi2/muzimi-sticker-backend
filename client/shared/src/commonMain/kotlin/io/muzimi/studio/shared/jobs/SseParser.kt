package io.muzimi.studio.shared.jobs

/** One dispatched Server-Sent Event frame. [event] falls back to the SSE default `message`. */
data class SseFrame(
    val id: String?,
    val event: String,
    val data: String,
    val hasExplicitId: Boolean = id != null,
)

sealed interface SseLineResult {
    data object None : SseLineResult
    data object Heartbeat : SseLineResult
    data class Dispatch(val frame: SseFrame) : SseLineResult
}

/**
 * Incremental SSE line decoder: UTF-8 text is decoded by the transport, this class joins
 * multi-line `data:` fields, keeps explicit event ids and event names, and treats comment
 * lines (including keepalive) as heartbeats. No event fields are invented.
 */
class SseDecoder {
    private val data = StringBuilder()
    private var hasData = false
    private var eventName: String? = null
    private var lastEventId: String? = null
    private var idExplicit = false
    private var firstLine = true

    fun feedLine(rawLine: String): SseLineResult {
        var line = rawLine
        if (firstLine) {
            firstLine = false
            if (line.startsWith("﻿")) line = line.substring(1)
        }
        if (line.endsWith("\r")) line = line.dropLast(1)
        if (line.isEmpty()) return dispatch()
        if (line.startsWith(":")) return SseLineResult.Heartbeat
        val colon = line.indexOf(':')
        val field = if (colon < 0) line else line.substring(0, colon)
        var value = if (colon < 0) "" else line.substring(colon + 1)
        if (value.startsWith(" ")) value = value.substring(1)
        when (field) {
            "data" -> {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
            "event" -> eventName = value
            "id" -> if (!value.contains('\u0000')) {
                lastEventId = value.ifEmpty { null }
                idExplicit = lastEventId != null
            }
        }
        return SseLineResult.None
    }

    private fun dispatch(): SseLineResult {
        if (!hasData) {
            eventName = null
            idExplicit = false
            return SseLineResult.None
        }
        val frame = SseFrame(
            id = lastEventId,
            event = eventName?.takeIf { it.isNotEmpty() } ?: "message",
            data = data.toString(),
            hasExplicitId = idExplicit && lastEventId != null,
        )
        data.clear()
        hasData = false
        eventName = null
        idExplicit = false
        return SseLineResult.Dispatch(frame)
    }
}
