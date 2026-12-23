package io.muzimi.studio.shared.upload

import io.muzimi.studio.shared.net.CollectUploadRequest

enum class UploadTargetMode(val label: String) {
    TAXONOMY("分类目录"),
    COLLECTION("集合"),
}

data class CollectUploadForm(
    val targetMode: UploadTargetMode = UploadTargetMode.TAXONOMY,
    val collectionName: String = "",
    val work: String = "custom",
    val workMinor: String = "uploads",
    val workMajor: String = "custom",
    val character: String = "general",
    val artist: String = "manual",
    val version: String = "",
    val keepDuplicates: Boolean = false,
    val autoConvert: Boolean = false,
    val upscale: String = "none",
    val antiflicker: String = "none",
) {
    fun validate(): String? {
        when (targetMode) {
            UploadTargetMode.COLLECTION -> {
                validateSegment(collectionName, "集合名称", required = true)?.let { return it }
            }
            UploadTargetMode.TAXONOMY -> {
                validateSegment(work, "作品 (work)", required = true)?.let { return it }
                validateSegment(workMajor, "作品主类 (work_major)", required = true)?.let { return it }
                validateSegment(workMinor, "作品篇目 (work_minor)", required = true)?.let { return it }
                validateSegment(character, "角色 (character)", required = true)?.let { return it }
                validateSegment(artist, "画师 (artist)", required = true)?.let { return it }
                validateSegment(version, "版本 (version)", required = false)?.let { return it }
            }
        }
        val upscaleTrim = upscale.trim()
        val antiflickerTrim = antiflicker.trim()
        if (upscaleTrim.isEmpty()) return "upscale 不能为空（默认 none）"
        if (antiflickerTrim.isEmpty()) return "antiflicker 不能为空（默认 none）"
        return null
    }

    fun toRequest(): CollectUploadRequest = CollectUploadRequest(
        artist = artist.trim(),
        character = character.trim(),
        work = work.trim(),
        workMinor = workMinor.trim(),
        workMajor = workMajor.trim(),
        version = version.trim(),
        collectionName = if (targetMode == UploadTargetMode.COLLECTION) {
            collectionName.trim().takeIf { it.isNotEmpty() }
        } else {
            null
        },
        keepDuplicates = keepDuplicates,
        autoConvert = autoConvert,
        upscale = upscale.trim(),
        antiflicker = antiflicker.trim(),
    )

    private fun validateSegment(raw: String, label: String, required: Boolean): String? {
        val value = raw.trim()
        if (value.isEmpty()) return if (required) "$label 为必需字段" else null
        if (value == "." || value == "..") return "$label 不能是 . 或 .."
        if (value.contains('/') || value.contains('\\')) return "$label 不能包含路径分隔符"
        if (value.any { it.code < 0x20 || it.code == 0x7f }) return "$label 包含控制字符"
        return null
    }
}
