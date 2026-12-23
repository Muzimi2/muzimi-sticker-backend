package io.muzimi.studio.shared.review

import io.muzimi.studio.shared.contract.DraftMediaUrls
import io.muzimi.studio.shared.contract.DraftStatus
import io.muzimi.studio.shared.contract.DraftSummary

/** One isolated sample row on the local review desk. Never backed by a server. */
data class ReviewDraft(
    val summary: DraftSummary,
    val isExpired: Boolean = false,
    val templateCopy: String,
    val currentCopy: String = templateCopy,
    val previewSeed: Int = 0,
    val updatedLabel: String = "刚刚",
)

val ReviewDraft.key: String get() = summary.draftKey
val ReviewDraft.status: DraftStatus get() = summary.status

enum class ReviewFilter(val key: String, val label: String, val matches: (ReviewDraft) -> Boolean) {
    PENDING("pending", "待审核", { it.status == DraftStatus.PENDING_REVIEW }),
    DRAFTS("drafts", "草稿", { it.status == DraftStatus.DRAFT }),
    REJECTED("rejected", "已退回", { it.status == DraftStatus.REJECTED }),
    ALL("all", "全部", { true }),
}

fun List<ReviewDraft>.forFilter(selected: ReviewFilter): List<ReviewDraft> =
    filter { selected.matches(it) }

fun List<ReviewDraft>.countFor(selected: ReviewFilter): Int = count(selected.matches)

fun List<ReviewDraft>.neighbourOf(key: String?, offset: Int): ReviewDraft? {
    if (isEmpty()) return null
    val index = indexOfFirst { it.key == key }
    if (index < 0) return if (offset > 0) firstOrNull() else lastOrNull()
    return getOrNull((index + offset).coerceIn(0, lastIndex))
}

fun List<ReviewDraft>.positionLabel(key: String?): String {
    val index = indexOfFirst { it.key == key }
    return if (index < 0) "" else "${index + 1} / $size"
}

object SampleDrafts {
    const val FIRST_PENDING_KEY = "cat_orange_hat_v1"

    val all: List<ReviewDraft> = listOf(
        pending(
            key = "cat_orange_hat_v1",
            title = "橘子帽白猫 · 午后小憩",
            character = "白猫",
            artist = "Haru",
            variant = "v1",
            count = 8,
            updated = "10 分钟前",
            seed = 0,
            tags = listOf("白猫", "橘子帽", "表情包"),
        ),
        pending(
            key = "penguin_snack_v1",
            title = "围巾企鹅 · 冬季加餐",
            character = "企鹅",
            artist = "Mori",
            variant = "v1",
            count = 12,
            updated = "25 分钟前",
            seed = 1,
            expired = true,
            tags = listOf("企鹅", "冬季", "表情包"),
        ),
        pending(
            key = "bunny_garden_v1",
            title = "花园兔兔 · 早安",
            character = "兔兔",
            artist = "Aki",
            variant = "v2",
            count = 8,
            updated = "1 小时前",
            seed = 2,
            tags = listOf("兔兔", "花园", "早安"),
        ),
        pending(
            key = "bear_honey_v1",
            title = "蜂蜜小熊 · 打盹",
            character = "小熊",
            artist = "Nao",
            variant = "v1",
            count = 10,
            updated = "2 小时前",
            seed = 3,
            expired = true,
            tags = listOf("小熊", "蜂蜜", "表情包"),
        ),
        pending(
            key = "frog_rain_v1",
            title = "雨靴青蛙 · 发呆",
            character = "青蛙",
            artist = "Sora",
            variant = "v1",
            count = 9,
            updated = "3 小时前",
            seed = 4,
            tags = listOf("青蛙", "雨天", "表情包"),
        ),
        pending(
            key = "fox_star_v1",
            title = "星夜狐狸 · 晚安",
            character = "狐狸",
            artist = "Haru",
            variant = "v3",
            count = 16,
            updated = "4 小时前",
            seed = 5,
            stale = true,
            staleReason = "贴纸包条目已变更，预览待重建",
            tags = listOf("狐狸", "星夜", "晚安"),
        ),
        pending(
            key = "chick_flower_v1",
            title = "花花小鸡 · 春日",
            character = "小鸡",
            artist = "Mori",
            variant = "v1",
            count = 8,
            updated = "5 小时前",
            seed = 6,
            tags = listOf("小鸡", "春日", "表情包"),
        ),
        pending(
            key = "seal_soda_v1",
            title = "苏打海豹 · 气泡",
            character = "海豹",
            artist = "Aki",
            variant = "v2",
            count = 12,
            updated = "6 小时前",
            seed = 7,
            expired = true,
            tags = listOf("海豹", "苏打", "表情包"),
        ),
        draft(
            key = "cat_rain_v1",
            title = "雨伞白猫 · 初稿",
            character = "白猫",
            artist = "Haru",
            variant = "v1",
            count = 8,
            updated = "昨天",
            seed = 1,
            tags = listOf("白猫", "雨天", "草稿"),
        ),
        draft(
            key = "penguin_tea_v1",
            title = "晚茶企鹅 · 初稿",
            character = "企鹅",
            artist = "Sora",
            variant = "v1",
            count = 8,
            updated = "昨天",
            seed = 2,
            expired = true,
            tags = listOf("企鹅", "晚茶", "草稿"),
        ),
        rejected(
            key = "fox_lantern_v1",
            title = "灯笼小狐 · 文案待改",
            character = "狐狸",
            artist = "Nao",
            variant = "v1",
            count = 8,
            updated = "2 天前",
            seed = 3,
            feedback = "标题需要更简洁，突出灯笼元素",
            tags = listOf("狐狸", "灯笼", "表情包"),
        ),
        rejected(
            key = "bear_pancake_v1",
            title = "松饼小熊 · 预览待重做",
            character = "小熊",
            artist = "Aki",
            variant = "v2",
            count = 10,
            updated = "2 天前",
            seed = 4,
            expired = true,
            feedback = "预览已过期，重建后再提交审核",
            tags = listOf("小熊", "松饼", "表情包"),
        ),
        revising(
            key = "bunny_moon_v1",
            title = "月亮兔兔 · 修订中",
            character = "兔兔",
            artist = "Mori",
            variant = "v1",
            count = 12,
            updated = "3 天前",
            seed = 5,
            tags = listOf("兔兔", "月亮", "表情包"),
        ),
        published(
            key = "seal_cloud_v1",
            title = "云朵海豹 · 已发布",
            character = "海豹",
            artist = "Haru",
            variant = "v1",
            count = 8,
            updated = "5 天前",
            seed = 6,
            publishedAt = "2026-12-18 20:30",
            tags = listOf("海豹", "云朵", "表情包"),
        ),
        published(
            key = "cat_mint_v1",
            title = "薄荷白猫 · 已发布",
            character = "白猫",
            artist = "Haru",
            variant = "v2",
            count = 16,
            updated = "6 天前",
            seed = 7,
            expired = true,
            publishedAt = "2026-12-17 19:00",
            tags = listOf("白猫", "薄荷", "表情包"),
        ),
        failed(
            key = "penguin_party_v1",
            title = "派对企鹅 · 发布失败",
            character = "企鹅",
            artist = "Sora",
            variant = "v1",
            count = 8,
            updated = "8 天前",
            seed = 0,
            feedback = "示例失败状态：未连接网络，未发生任何远端写入",
            tags = listOf("企鹅", "派对", "表情包"),
        ),
    ).mapIndexed { index, draft -> draft.copy(previewSeed = (draft.previewSeed + index) % 8) }

    fun initial(): List<ReviewDraft> = all

    private fun base(
        key: String,
        title: String,
        character: String,
        artist: String,
        variant: String,
        count: Int,
        updated: String,
        seed: Int,
        tags: List<String>,
    ): ReviewDraft {
        val pack = "$character · $variant"
        val copy = templateCopy(title, character, artist, count, tags)
        return ReviewDraft(
            summary = DraftSummary(
                draftKey = key,
                characterName = character,
                artistName = artist,
                variant = variant,
                title = title,
                stickerCount = count,
                packNames = listOf(pack),
                packUrls = listOf("https://t.me/addstickers/${key.removeSuffix("_v1").removeSuffix("_v2").removeSuffix("_v3")}"),
                revisionCount = 1 + (seed % 3),
                currentRevisionId = 1 + (seed % 3),
                mediaUrls = DraftMediaUrls(
                    animatedGridUrl = "/api/v1/media/drafts/$key/preview_grid.mp4",
                    staticGridUrl = "/api/v1/media/drafts/$key/preview_grid.png",
                    postDraftUrl = "/api/v1/media/drafts/$key/post_draft.md",
                ),
                channelId = "@muzimi2",
                updatedAt = updated,
            ),
            isExpired = false,
            templateCopy = copy,
            previewSeed = seed,
            updatedLabel = updated,
        )
    }

    private fun pending(
        key: String,
        title: String,
        character: String,
        artist: String,
        variant: String,
        count: Int,
        updated: String,
        seed: Int,
        tags: List<String>,
        expired: Boolean = false,
        stale: Boolean = false,
        staleReason: String = "",
    ): ReviewDraft = base(key, title, character, artist, variant, count, updated, seed, tags).let {
        it.copy(
            summary = it.summary.copy(
                status = DraftStatus.PENDING_REVIEW,
                isStale = stale,
                staleReason = staleReason,
            ),
            isExpired = expired,
        )
    }

    private fun draft(
        key: String,
        title: String,
        character: String,
        artist: String,
        variant: String,
        count: Int,
        updated: String,
        seed: Int,
        tags: List<String>,
        expired: Boolean = false,
    ): ReviewDraft = base(key, title, character, artist, variant, count, updated, seed, tags).let {
        it.copy(summary = it.summary.copy(status = DraftStatus.DRAFT), isExpired = expired)
    }

    private fun rejected(
        key: String,
        title: String,
        character: String,
        artist: String,
        variant: String,
        count: Int,
        updated: String,
        seed: Int,
        feedback: String,
        tags: List<String>,
        expired: Boolean = false,
    ): ReviewDraft = base(key, title, character, artist, variant, count, updated, seed, tags).let {
        it.copy(
            summary = it.summary.copy(status = DraftStatus.REJECTED, lastFeedback = feedback, reviewNote = feedback),
            isExpired = expired,
        )
    }

    private fun revising(
        key: String,
        title: String,
        character: String,
        artist: String,
        variant: String,
        count: Int,
        updated: String,
        seed: Int,
        tags: List<String>,
    ): ReviewDraft = base(key, title, character, artist, variant, count, updated, seed, tags).let {
        it.copy(summary = it.summary.copy(status = DraftStatus.REVISING))
    }

    private fun published(
        key: String,
        title: String,
        character: String,
        artist: String,
        variant: String,
        count: Int,
        updated: String,
        seed: Int,
        publishedAt: String,
        tags: List<String>,
        expired: Boolean = false,
    ): ReviewDraft = base(key, title, character, artist, variant, count, updated, seed, tags).let {
        it.copy(
            summary = it.summary.copy(
                status = DraftStatus.PUBLISHED,
                publishedAt = publishedAt,
                tgMessageIds = listOf(1000 + seed),
            ),
            isExpired = expired,
        )
    }

    private fun failed(
        key: String,
        title: String,
        character: String,
        artist: String,
        variant: String,
        count: Int,
        updated: String,
        seed: Int,
        feedback: String,
        tags: List<String>,
    ): ReviewDraft = base(key, title, character, artist, variant, count, updated, seed, tags).let {
        it.copy(
            summary = it.summary.copy(
                status = DraftStatus.FAILED,
                lastFeedback = feedback,
                reviewNote = feedback,
                errorMsg = feedback,
            ),
        )
    }

    fun templateCopy(
        title: String,
        character: String,
        artist: String,
        count: Int,
        tags: List<String>,
    ): String = buildString {
        appendLine("✨ $title")
        appendLine("角色：$character")
        appendLine("画师：$artist")
        appendLine("收录：$count 张表情 · 4×2 静态预览")
        appendLine("频道：https://t.me/muzimi2")
        append(tags.joinToString(" ") { "#$it" })
    }
}
