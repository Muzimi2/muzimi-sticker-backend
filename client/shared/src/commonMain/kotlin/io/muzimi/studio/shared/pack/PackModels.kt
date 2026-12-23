package io.muzimi.studio.shared.pack

enum class PackLifecycle {
    PLANNED,
    SYNCED,
    UNKNOWN,
}

fun packLifecycle(status: String): PackLifecycle = when (status.trim().lowercase()) {
    "planned" -> PackLifecycle.PLANNED
    "synced" -> PackLifecycle.SYNCED
    else -> PackLifecycle.UNKNOWN
}

fun packStatusLabel(status: String): String = when (packLifecycle(status)) {
    PackLifecycle.PLANNED -> "planned · 已规划"
    PackLifecycle.SYNCED -> "synced · 已同步"
    PackLifecycle.UNKNOWN -> "未知状态（${status.ifBlank { "未提供" }}）"
}

fun itemRemoteStatusLabel(status: String): String = when (status.trim().lowercase()) {
    "planned" -> "planned"
    "synced" -> "synced"
    "pending" -> "pending"
    else -> "未知（${status.ifBlank { "未提供" }}）"
}

fun parseTagTokens(raw: String): List<String> =
    raw.split(Regex("[\\s,，、]+"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

fun validateStickerTags(emojiList: List<String>, keywords: List<String>): String? {
    val emoji = emojiList.map { it.trim() }.filter { it.isNotEmpty() }
    if (emoji.isEmpty()) return "至少需要 1 个 Emoji"
    if (emoji.size > 20) return "Emoji 最多 20 个"
    val terms = keywords.map { it.trim() }.filter { it.isNotEmpty() }
    if (terms.size > 20) return "关键词最多 20 个"
    val totalChars = terms.sumOf { it.length }
    if (totalChars > 64) return "关键词总长度最多 64 个字符（当前 $totalChars）"
    return null
}

data class EditablePackItem(
    val itemKey: String,
    val emojiList: List<String>,
    val keywords: List<String>,
    val caption: String,
    val reviewed: Boolean,
    val excluded: Boolean,
    val mediaUrl: String?,
    val remoteStatus: String,
    val originalOrder: Int,
)

data class PackEditorState(
    val profileId: String? = null,
    val packId: String = "",
    val loading: Boolean = false,
    val detail: io.muzimi.studio.shared.api.generated.PackDetailResponse? = null,
    val title: String = "",
    val coverItemKey: String? = null,
    val items: List<EditablePackItem> = emptyList(),
    val dirty: Boolean = false,
    val saving: Boolean = false,
    val tagSavingItemKey: String? = null,
    val staleDraftKeys: List<String> = emptyList(),
    val error: String? = null,
    val notice: String? = null,
    val invalidatedReason: String? = null,
)

data class PackCatalogState(
    val profileId: String? = null,
    val query: io.muzimi.studio.shared.net.PackQuery = io.muzimi.studio.shared.net.PackQuery(),
    val packs: List<io.muzimi.studio.shared.api.generated.PackSummary> = emptyList(),
    val total: Int = 0,
    val loading: Boolean = false,
    val error: String? = null,
)
