package io.muzimi.studio.shared.review

import io.muzimi.studio.shared.contract.DraftStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReviewQueueTest {
    @Test
    fun sampleDataCoversSixStatesAndIndependentExpiry() {
        val drafts = SampleDrafts.initial()
        assertEquals(DraftStatus.entries.toSet(), drafts.map { it.status }.toSet())
        assertEquals(8, drafts.countFor(ReviewFilter.PENDING))
        assertEquals(16, drafts.size)
        assertEquals(drafts.size, drafts.countFor(ReviewFilter.ALL))

        // Expiry is an independent sample flag, not inferred from status.
        assertTrue(drafts.any { it.isExpired && it.status == DraftStatus.PENDING_REVIEW })
        assertTrue(drafts.any { !it.isExpired && it.status == DraftStatus.PENDING_REVIEW })
        assertTrue(drafts.any { it.isExpired && it.status == DraftStatus.DRAFT })
        assertTrue(drafts.any { it.isExpired && it.status == DraftStatus.REJECTED })
        assertTrue(drafts.any { it.isExpired && it.status == DraftStatus.PUBLISHED })
        assertTrue(drafts.any { !it.isExpired && it.status == DraftStatus.PUBLISHED })
    }

    @Test
    fun filtersContainOnlyMatchingStatuses() {
        val drafts = SampleDrafts.initial()
        assertEquals(8, drafts.forFilter(ReviewFilter.PENDING).size)
        assertTrue(drafts.forFilter(ReviewFilter.PENDING).all { it.status == DraftStatus.PENDING_REVIEW })
        assertTrue(drafts.forFilter(ReviewFilter.DRAFTS).all { it.status == DraftStatus.DRAFT })
        assertTrue(drafts.forFilter(ReviewFilter.REJECTED).all { it.status == DraftStatus.REJECTED })
        assertEquals(ReviewFilter.PENDING, ReviewFilter.entries.first { it.key == "pending" })
        assertEquals("已退回", ReviewFilter.REJECTED.label)
    }

    @Test
    fun queueNavigationKeepsOrderAndBounds() {
        val pending = SampleDrafts.initial().forFilter(ReviewFilter.PENDING)
        val first = pending.first()
        assertEquals(SampleDrafts.FIRST_PENDING_KEY, first.key)
        assertEquals(pending[1], pending.neighbourOf(first.key, 1))
        assertEquals(first, pending.neighbourOf(first.key, -1))
        assertEquals(pending.last(), pending.neighbourOf(pending.last().key, 1))
        assertEquals("1 / 8", pending.positionLabel(first.key))
        assertEquals("8 / 8", pending.positionLabel(pending.last().key))
        assertEquals("", pending.positionLabel("missing"))
        assertNotNull(SampleDrafts.all.firstOrNull { it.key == first.key })
    }

    @Test
    fun templateCopyIsPreFilledFromSampleMetadata() {
        val draft = SampleDrafts.initial().first()
        assertEquals(draft.templateCopy, draft.currentCopy)
        assertTrue(draft.currentCopy.contains(draft.summary.characterName))
        assertTrue(draft.currentCopy.contains(draft.summary.artistName))
        assertTrue(draft.currentCopy.contains("${draft.summary.stickerCount} 张"))
        assertTrue(draft.currentCopy.contains("@muzimi2") || draft.currentCopy.contains("t.me/muzimi2"))
    }
}
