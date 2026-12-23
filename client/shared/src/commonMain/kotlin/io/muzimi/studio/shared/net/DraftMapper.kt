package io.muzimi.studio.shared.net

import io.muzimi.studio.shared.api.generated.DraftDetailResponse
import io.muzimi.studio.shared.api.generated.DraftMediaUrls as DraftMediaUrlsDto
import io.muzimi.studio.shared.api.generated.DraftSummary as DraftSummaryDto
import io.muzimi.studio.shared.contract.DraftMediaUrls
import io.muzimi.studio.shared.contract.DraftStatus
import io.muzimi.studio.shared.contract.DraftSummary
import io.muzimi.studio.shared.review.ReviewDraft

fun String.toDraftStatus(): DraftStatus =
    DraftStatus.entries.firstOrNull { it.wireName == this } ?: DraftStatus.DRAFT

fun DraftMediaUrlsDto?.toContract(): DraftMediaUrls = DraftMediaUrls(
    animatedGridUrl = this?.animatedGridUrl,
    staticGridUrl = this?.staticGridUrl,
    postDraftUrl = this?.postDraftUrl,
)

fun DraftSummaryDto.toContract(): DraftSummary = DraftSummary(
    draftKey = draftKey,
    characterName = characterName,
    artistName = artistName,
    variant = variant,
    title = title,
    status = status.toDraftStatus(),
    isStale = isStale,
    staleReason = staleReason,
    stickerCount = stickerCount,
    packNames = packNames,
    packUrls = packUrls,
    revisionCount = revisionCount,
    currentRevisionId = currentRevisionId,
    lastFeedback = lastFeedback,
    reviewNote = reviewNote,
    mediaUrls = mediaUrls.toContract(),
    channelId = channelId,
    tgMessageIds = tgMessageIds,
    errorMsg = errorMsg,
    publishedAt = publishedAt,
    updatedAt = updatedAt,
)

fun DraftSummaryDto.toReviewDraft(copy: String = ""): ReviewDraft = ReviewDraft(
    summary = toContract(),
    isExpired = false,
    templateCopy = copy,
    currentCopy = copy,
    previewSeed = (draftKey.hashCode() and 0x7fffffff) % 8,
    updatedLabel = updatedAt,
)

fun DraftDetailResponse.toReviewDraft(): ReviewDraft =
    draft.toReviewDraft(copy = telegramHtml)
