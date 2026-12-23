package io.muzimi.studio.shared.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import io.muzimi.studio.shared.review.TELEGRAM_ALLOWED_HTML_TAGS

private data class OpenHtmlTag(val name: String, val href: String = "")

/**
 * Renders the same safe Telegram HTML subset the server accepts (bold/italic/underline/
 * strike/code/pre/link/spoiler/blockquote). Unknown tags are ignored as plain text so
 * previews never execute anything.
 */
fun renderTelegramHtml(html: String, palette: StudioPalette): AnnotatedString = buildAnnotatedString {
    val stack = ArrayDeque<OpenHtmlTag>()
    var index = 0
    fun currentStyle(): SpanStyle {
        var bold = false
        var italic = false
        var underline = false
        var strike = false
        var mono = false
        var spoiler = false
        var quote = false
        var link = false
        for (tag in stack) {
            when (tag.name) {
                "b", "strong" -> bold = true
                "i", "em" -> italic = true
                "u", "ins" -> underline = true
                "s", "strike", "del" -> strike = true
                "code", "pre" -> mono = true
                "tg-spoiler" -> spoiler = true
                "blockquote" -> quote = true
                "a" -> link = tag.href.isNotBlank()
            }
        }
        val decorations = buildList {
            if (underline) add(TextDecoration.Underline)
            if (strike) add(TextDecoration.LineThrough)
            if (link) add(TextDecoration.Underline)
        }
        return SpanStyle(
            fontWeight = if (bold) FontWeight.Bold else null,
            fontStyle = if (italic) FontStyle.Italic else null,
            textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations),
            fontFamily = if (mono) FontFamily.Monospace else null,
            color = when {
                link -> palette.primary
                quote -> palette.textSecondary
                else -> Color.Unspecified
            },
            background = when {
                spoiler -> palette.surfaceSoft
                mono -> palette.surfaceSoft.copy(alpha = 0.55f)
                else -> Color.Unspecified
            },
        )
    }
    fun appendText(text: String) {
        if (text.isEmpty()) return
        val style = currentStyle()
        if (style == SpanStyle()) {
            append(text)
        } else {
            withStyle(style) { append(text) }
        }
    }
    while (index < html.length) {
        val ch = html[index]
        if (ch == '<') {
            val end = html.indexOf('>', index + 1)
            if (end < 0) {
                appendText(decodeTelegramEntities(html.substring(index + 1)))
                break
            }
            val raw = html.substring(index + 1, end).trim()
            index = end + 1
            if (raw.startsWith("/")) {
                val name = raw.drop(1).trim().substringBefore(' ').lowercase()
                val pos = stack.indexOfLast { it.name == name }
                if (pos >= 0) {
                    while (stack.size > pos) stack.removeLast()
                }
            } else {
                val name = raw.substringBefore(' ').substringBefore('\t').substringBefore('\n').lowercase()
                if (name in TELEGRAM_ALLOWED_HTML_TAGS) {
                    val href = if (name == "a") extractHref(raw) else ""
                    stack.addLast(OpenHtmlTag(name, href))
                }
            }
        } else {
            val nextTag = html.indexOf('<', index)
            val end = if (nextTag < 0) html.length else nextTag
            appendText(decodeTelegramEntities(html.substring(index, end)))
            index = end
        }
    }
}

private fun extractHref(raw: String): String {
    val match = Regex("""href\s*=\s*("([^"]*)"|'([^']*)')""").find(raw) ?: return ""
    return match.groupValues[2].ifEmpty { match.groupValues[3] }
}

private fun decodeTelegramEntities(text: String): String = buildString {
    var i = 0
    while (i < text.length) {
        if (text[i] == '&') {
            val semi = text.indexOf(';', i + 1)
            if (semi > i && semi - i <= 10) {
                val entity = text.substring(i + 1, semi)
                val decoded = when {
                    entity == "amp" -> "&"
                    entity == "lt" -> "<"
                    entity == "gt" -> ">"
                    entity == "quot" -> "\""
                    entity == "apos" || entity == "#39" -> "'"
                    entity.startsWith("#x") || entity.startsWith("#X") -> {
                        entity.drop(2).toIntOrNull(16)?.takeIf { it in 0..0x10FFFF }?.let { code ->
                            if (code in 0xD800..0xDFFF) null else code.toChar().toString()
                        }
                    }
                    entity.startsWith("#") -> {
                        entity.drop(1).toIntOrNull()?.takeIf { it in 0..0x10FFFF }?.let { code ->
                            if (code in 0xD800..0xDFFF) null else code.toChar().toString()
                        }
                    }
                    else -> null
                }
                if (decoded != null) {
                    append(decoded)
                    i = semi + 1
                    continue
                }
            }
        }
        append(text[i])
        i += 1
    }
}
