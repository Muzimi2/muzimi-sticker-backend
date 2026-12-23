package io.muzimi.studio.shared.pack

import io.muzimi.studio.shared.api.generated.PackItemPatch
import io.muzimi.studio.shared.api.generated.PackItemsPatchRequest
import io.muzimi.studio.shared.api.generated.StickerTagPatchRequest
import io.muzimi.studio.shared.net.ApiError
import io.muzimi.studio.shared.net.userMessage
import io.muzimi.studio.shared.review.apiErrorOrNull
import io.muzimi.studio.shared.review.successValueOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

/**
 * Shared pack editor for title, cover, order, emoji, keywords, captions, and exclusion flags.
 * Batch edits go through PATCH /packs/{id}/items; single-sticker tags use the independent
 * PATCH /stickers/{item_key}/tags endpoint and never change cover selection.
 */
class PackEditor(
    private val client: PackClient,
    private val packId: String,
) {
    private val boundProfileId = client.profileId
    private val _state = MutableStateFlow(PackEditorState(profileId = boundProfileId, packId = packId))
    val state: StateFlow<PackEditorState> = _state.asStateFlow()
    private val entry = Mutex()

    private fun profileSwitched(): Boolean = client.profileId != boundProfileId

    fun invalidate(reason: String = "连接已切换，编辑内容已作废") {
        _state.value = _state.value.copy(
            invalidatedReason = reason,
            loading = false,
            saving = false,
            tagSavingItemKey = null,
        )
    }

    suspend fun load(): PackEditorState {
        if (profileSwitched()) {
            invalidate()
            return _state.value
        }
        if (!entry.tryLock()) return _state.value
        try {
            if (_state.value.saving) return _state.value
            _state.value = _state.value.copy(loading = true, error = null, invalidatedReason = null)
            val result = client.getPackDetail(packId)
            if (profileSwitched()) {
                invalidate()
                return _state.value
            }
            val detail = result.successValueOrNull()
            if (detail == null) {
                val failure = result.apiErrorOrNull() ?: ApiError.Protocol("贴纸包详情响应无效")
                _state.value = _state.value.copy(
                    loading = false,
                    error = "加载贴纸包失败：${failure.userMessage()}",
                )
                return _state.value
            }
            if (detail.pack.packId != packId) {
                _state.value = _state.value.copy(
                    loading = false,
                    error = "贴纸包响应与请求不一致，已停止加载",
                )
                return _state.value
            }
            val items = detail.items.sortedBy { it.order }.map { item ->
                EditablePackItem(
                    itemKey = item.itemKey,
                    emojiList = item.emojiList,
                    keywords = item.keywords,
                    caption = item.caption,
                    reviewed = item.reviewed,
                    excluded = item.excluded,
                    mediaUrl = item.mediaUrl,
                    remoteStatus = item.remoteStatus,
                    originalOrder = item.order,
                )
            }
            _state.value = PackEditorState(
                profileId = boundProfileId,
                packId = packId,
                loading = false,
                detail = detail,
                title = detail.pack.title,
                coverItemKey = detail.coverItemKey,
                items = items,
                dirty = false,
                staleDraftKeys = emptyList(),
                error = null,
                notice = null,
                invalidatedReason = null,
            )
            return _state.value
        } finally {
            entry.unlock()
        }
    }

    fun editTitle(title: String) {
        val current = _state.value
        if (current.invalidatedReason != null || current.title == title) return
        _state.value = current.copy(title = title, dirty = true, notice = null)
    }

    fun setCoverItemKey(itemKey: String) {
        val current = _state.value
        if (current.invalidatedReason != null) return
        if (current.items.none { it.itemKey == itemKey }) return
        if (current.coverItemKey == itemKey) return
        _state.value = current.copy(coverItemKey = itemKey, dirty = true, notice = null)
    }

    fun moveItem(itemKey: String, offset: Int) {
        val current = _state.value
        if (current.invalidatedReason != null) return
        val index = current.items.indexOfFirst { it.itemKey == itemKey }
        if (index < 0) return
        val target = index + offset
        if (target !in current.items.indices) return
        val mutable = current.items.toMutableList()
        val moved = mutable.removeAt(index)
        mutable.add(target, moved)
        _state.value = current.copy(items = mutable, dirty = true, notice = null)
    }

    fun updateEmoji(itemKey: String, emojiList: List<String>) {
        updateItem(itemKey) { it.copy(emojiList = emojiList.map { value -> value.trim() }.filter { value -> value.isNotEmpty() }) }
    }

    fun updateEmojiRaw(itemKey: String, raw: String) {
        updateEmoji(itemKey, parseTagTokens(raw))
    }

    fun updateKeywords(itemKey: String, keywords: List<String>) {
        updateItem(itemKey) { it.copy(keywords = keywords.map { value -> value.trim() }.filter { value -> value.isNotEmpty() }) }
    }

    fun updateKeywordsRaw(itemKey: String, raw: String) {
        updateKeywords(itemKey, parseTagTokens(raw))
    }

    fun updateCaption(itemKey: String, caption: String) {
        updateItem(itemKey) { it.copy(caption = caption) }
    }

    fun setReviewed(itemKey: String, reviewed: Boolean) {
        updateItem(itemKey) { it.copy(reviewed = reviewed) }
    }

    fun setExcluded(itemKey: String, excluded: Boolean) {
        updateItem(itemKey) { it.copy(excluded = excluded) }
    }

    private fun updateItem(itemKey: String, transform: (EditablePackItem) -> EditablePackItem) {
        val current = _state.value
        if (current.invalidatedReason != null) return
        var changed = false
        val next = current.items.map { item ->
            if (item.itemKey == itemKey) {
                val updated = transform(item)
                if (updated != item) changed = true
                updated
            } else {
                item
            }
        }
        if (changed) _state.value = current.copy(items = next, dirty = true, notice = null)
    }

    suspend fun saveBatch(): PackEditorState {
        if (profileSwitched()) {
            invalidate()
            return _state.value
        }
        if (!entry.tryLock()) return _state.value
        try {
            val current = _state.value
            if (current.saving || current.invalidatedReason != null) return current
            val title = current.title.trim()
            val validation = validateBatch(title, current)
            if (validation != null) {
                _state.value = current.copy(error = validation, notice = null)
                return _state.value
            }
            _state.value = current.copy(saving = true, error = null, notice = null)
            val request = PackItemsPatchRequest(
                title = title,
                coverItemKey = current.coverItemKey,
                items = current.items.mapIndexed { index, item ->
                    PackItemPatch(
                        itemKey = item.itemKey,
                        order = index,
                        emojiList = item.emojiList,
                        keywords = item.keywords,
                        caption = item.caption,
                        reviewed = item.reviewed,
                        excluded = item.excluded,
                    )
                },
            )
            val result = client.patchPackItems(packId, request)
            if (profileSwitched()) {
                invalidate()
                return _state.value
            }
            val response = result.successValueOrNull()
            if (response == null) {
                val failure = result.apiErrorOrNull() ?: ApiError.Protocol("保存响应无效")
                _state.value = _state.value.copy(
                    saving = false,
                    error = "批量保存失败：${failure.userMessage()}",
                )
                return _state.value
            }
            if (response.pack.packId != packId) {
                _state.value = _state.value.copy(
                    saving = false,
                    error = "保存响应与当前贴纸包不一致，未应用结果",
                )
                return _state.value
            }
            val stale = response.staleDraftKeys
            val staleNote = if (stale.isEmpty()) "" else "；已提示过期草稿：${stale.joinToString("、")}"
            val latest = _state.value
            _state.value = latest.copy(
                saving = false,
                detail = latest.detail?.copy(pack = response.pack, coverItemKey = latest.coverItemKey),
                title = response.pack.title.ifBlank { latest.title },
                dirty = false,
                staleDraftKeys = stale,
                error = null,
                notice = "已批量保存 ${response.updatedCount} 项$staleNote",
            )
            return _state.value
        } finally {
            entry.unlock()
        }
    }

    /**
     * Saves one sticker's tags through the single-sticker endpoint only. Cover preview
     * selection and pack ordering stay untouched and are saved separately through [saveBatch].
     */
    suspend fun saveStickerTags(itemKey: String): PackEditorState {
        if (profileSwitched()) {
            invalidate()
            return _state.value
        }
        val initial = _state.value
        if (initial.invalidatedReason != null) return initial
        if (initial.tagSavingItemKey != null) return initial
        val item = initial.items.firstOrNull { it.itemKey == itemKey }
        if (item == null) {
            _state.value = initial.copy(error = "未找到贴纸：$itemKey")
            return _state.value
        }
        val validation = validateStickerTags(item.emojiList, item.keywords)
        if (validation != null) {
            _state.value = initial.copy(error = validation, notice = null)
            return _state.value
        }
        _state.value = initial.copy(tagSavingItemKey = itemKey, error = null, notice = null)
        val request = StickerTagPatchRequest(
            emojiList = item.emojiList,
            keywords = item.keywords,
            caption = item.caption,
            reviewed = item.reviewed,
            excluded = item.excluded,
        )
        val result = client.patchStickerTags(itemKey, request)
        if (profileSwitched()) {
            invalidate()
            return _state.value
        }
        val response = result.successValueOrNull()
        if (response == null) {
            val failure = result.apiErrorOrNull() ?: ApiError.Protocol("标签响应无效")
            _state.value = _state.value.copy(
                tagSavingItemKey = null,
                error = "单贴纸标签保存失败：${failure.userMessage()}",
            )
            return _state.value
        }
        if (response.sticker.itemKey != itemKey) {
            _state.value = _state.value.copy(
                tagSavingItemKey = null,
                error = "标签响应与当前贴纸不一致，未应用结果",
            )
            return _state.value
        }
        val sticker = response.sticker
        val latest = _state.value
        val stale = response.staleDraftKeys
        val staleNote = if (stale.isEmpty()) "" else "；已提示过期草稿：${stale.joinToString("、")}"
        _state.value = latest.copy(
            tagSavingItemKey = null,
            items = latest.items.map { existing ->
                if (existing.itemKey == itemKey) {
                    existing.copy(
                        emojiList = sticker.emojiList,
                        keywords = sticker.keywords,
                        caption = sticker.caption,
                        reviewed = sticker.reviewed,
                        excluded = sticker.excluded,
                    )
                } else {
                    existing
                }
            },
            staleDraftKeys = stale,
            error = null,
            notice = "单贴纸标签已保存$staleNote",
        )
        return _state.value
    }

    private fun validateBatch(title: String, state: PackEditorState): String? {
        if (title.isBlank()) return "贴纸包标题不能为空"
        if (state.items.isEmpty()) return "贴纸包没有可保存的贴纸"
        val cover = state.coverItemKey
        if (cover != null && state.items.none { it.itemKey == cover }) {
            return "封面贴纸不在当前贴纸包内"
        }
        state.items.forEach { item ->
            val error = validateStickerTags(item.emojiList, item.keywords)
            if (error != null) return "${item.itemKey}：$error"
        }
        return null
    }
}
