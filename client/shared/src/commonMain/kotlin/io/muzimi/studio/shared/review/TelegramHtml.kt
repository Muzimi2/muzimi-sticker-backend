package io.muzimi.studio.shared.review

data class TelegramHtmlValidation(
    val isValid: Boolean,
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val charCount: Int = 0,
)

val TELEGRAM_ALLOWED_HTML_TAGS: Set<String> = setOf(
    "b", "strong", "i", "em", "u", "ins", "s", "strike", "del",
    "code", "pre", "a", "tg-spoiler", "blockquote",
)

private val SAFE_HREF_PREFIXES = listOf("http://", "https://", "tg://", "mailto:")

/**
 * Mirrors the server's Telegram HTML rules so the editor can warn locally before PUT:
 * only allowlisted tags, balanced tags, no self-closing tags, safe href schemes, and
 * Telegram caption/message length limits.
 */
fun validateTelegramHtml(
    htmlText: String,
    maxCaptionLen: Int = 1024,
    maxMessageLen: Int = 4096,
): TelegramHtmlValidation {
    val text = htmlText.trim()
    val errors = mutableListOf<String>()
    val warnings = mutableListOf<String>()
    if (text.isEmpty()) {
        return TelegramHtmlValidation(false, listOf("文案不能为空"), emptyList(), 0)
    }
    val stack = ArrayDeque<String>()
    var index = 0
    while (index < text.length) {
        val ch = text[index]
        if (ch != '<') {
            index += 1
            continue
        }
        val close = text.indexOf('>', index + 1)
        if (close < 0) {
            errors += "存在未闭合的 '<'"
            break
        }
        val raw = text.substring(index + 1, close).trim()
        index = close + 1
        if (raw.isEmpty()) {
            errors += "存在空标签 <>"
            continue
        }
        if (raw.startsWith("!") || raw.startsWith("?")) {
            errors += "不支持注释或处理指令"
            continue
        }
        if (raw.startsWith("/")) {
            val name = raw.drop(1).trim().lowercase()
            if (name !in TELEGRAM_ALLOWED_HTML_TAGS) {
                errors += "不支持的 Telegram HTML 结束标签：</$name>"
                continue
            }
            if (stack.isEmpty()) {
                errors += "多余的结束标签：</$name>"
            } else {
                val top = stack.removeLast()
                if (top != name) {
                    errors += "标签不匹配：</$name>，期望 </$top>"
                }
            }
            continue
        }
        if (raw.endsWith("/")) {
            val name = raw.dropLast(1).trim().substringBefore(' ').lowercase()
            errors += "不支持自闭合标签：<$name/>"
            continue
        }
        val name = raw.substringBefore(' ').substringBefore('\t').substringBefore('\n').lowercase()
        if (name !in TELEGRAM_ALLOWED_HTML_TAGS) {
            errors += "不支持的 Telegram HTML 标签：<$name>"
            continue
        }
        val attrText = raw.substring(name.length).trim()
        if (attrText.isNotEmpty()) {
            val attrError = validateAttributes(name, attrText)
            if (attrError != null) {
                errors += attrError
                continue
            }
        }
        stack.addLast(name)
    }
    if (stack.isNotEmpty()) {
        errors += "存在未闭合标签：${stack.reversed().joinToString(" ") { "<$it>" }}"
    }
    val charCount = text.length
    if (charCount > maxMessageLen) {
        errors += "文案长度 $charCount 超过 Telegram 消息上限 $maxMessageLen"
    } else if (charCount > maxCaptionLen) {
        warnings += "文案长度 $charCount 超过媒体配文 $maxCaptionLen，图文发布将另发文本消息"
    }
    return TelegramHtmlValidation(
        isValid = errors.isEmpty(),
        errors = errors,
        warnings = warnings,
        charCount = charCount,
    )
}

private fun validateAttributes(tag: String, attrText: String): String? {
    val attrRegex = Regex("""([A-Za-z_:][-A-Za-z0-9_:.]*)\s*=\s*("([^"]*)"|'([^']*)'|([^\s>]+))""")
    var remainder = attrText
    var href = ""
    val matches = attrRegex.findAll(attrText).toList()
    if (matches.isEmpty()) return "标签 <$tag> 属性格式不受支持"
    for (match in matches.reversed()) {
        remainder = remainder.removeRange(match.range)
    }
    if (remainder.isNotBlank()) return "标签 <$tag> 包含无法识别的属性内容"
    for (match in matches) {
        val name = match.groupValues[1].lowercase()
        if (name.startsWith("on")) return "标签 <$tag> 不允许事件属性 $name"
        val value = match.groupValues[3].ifEmpty { match.groupValues[4] }.ifEmpty { match.groupValues[5] }
        if (name == "href") href = value.trim()
        if (name != "href" && !(tag == "code" && name == "class" && value.startsWith("language-"))) {
            return "标签 <$tag> 不允许属性 $name"
        }
    }
    if (tag == "a") {
        if (href.isEmpty()) return "<a> 缺少 href"
        if (SAFE_HREF_PREFIXES.none { href.lowercase().startsWith(it) }) {
            return "不安全的链接协议：${href.take(40)}"
        }
    } else if (href.isNotEmpty()) {
        return "标签 <$tag> 不允许 href 属性"
    }
    return null
}

/** Escapes plain text for insertion into Telegram HTML source. */
fun escapeTelegramHtml(text: String): String = buildString {
    for (ch in text) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(ch)
        }
    }
}
