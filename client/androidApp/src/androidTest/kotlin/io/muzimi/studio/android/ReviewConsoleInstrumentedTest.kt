package io.muzimi.studio.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.muzimi.studio.shared.review.SampleDrafts
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReviewConsoleInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private fun openQueue() {
        composeRule.onNodeWithTag("create-open-queue").performScrollTo().assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("review-list").assertIsDisplayed()
        composeRule.onNodeWithTag("nav-create").assertDoesNotExist()
    }

    @Test
    fun tapCardOpensDetailAndBackReturnsToList() {
        openQueue()
        val firstKey = SampleDrafts.FIRST_PENDING_KEY
        composeRule.onNodeWithTag("review-card-$firstKey").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("review-detail").assertIsDisplayed()
        composeRule.onNodeWithTag("detail-back").performClick()
        composeRule.onNodeWithTag("review-list").assertIsDisplayed()
        composeRule.onNodeWithTag("review-card-$firstKey").assertIsDisplayed()
    }

    @Test
    fun filterPillShowsDraftSamples() {
        openQueue()
        composeRule.onNodeWithTag("filter-drafts").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("review-card-cat_rain_v1").assertIsDisplayed()
    }

    @Test
    fun horizontalDragReleaseRevealsActionWithoutAutoTrigger() {
        openQueue()
        val firstKey = SampleDrafts.FIRST_PENDING_KEY
        composeRule.onNodeWithTag("review-card-$firstKey")
            .assertIsDisplayed()
            .performTouchInput {
                swipeRight(
                    startX = left + width * 0.08f,
                    endX = left + width * 0.78f,
                    durationMillis = 300L,
                )
            }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("编辑（本地示例）").assertIsDisplayed()
        composeRule.onNodeWithTag("review-card-$firstKey").assertIsDisplayed()
        composeRule.onNodeWithTag("review-detail").assertDoesNotExist()
        composeRule.onNodeWithTag("edit-copy-field").assertDoesNotExist()
        composeRule.onNodeWithTag("reject-note-field").assertDoesNotExist()
        composeRule.onNodeWithTag("publish-dialog").assertDoesNotExist()
        composeRule.onNodeWithTag("detail-publish").assertDoesNotExist()
    }

    @Test
    fun detailBackReturnsToQueueThenQueueBackReturnsHome() {
        openQueue()
        val firstKey = SampleDrafts.FIRST_PENDING_KEY
        composeRule.onNodeWithTag("review-card-$firstKey").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("review-detail").assertIsDisplayed()
        // Fixed bottom review bar is visible without scrolling.
        composeRule.onNodeWithTag("detail-edit").assertIsDisplayed()
        composeRule.onNodeWithTag("detail-reject").assertIsDisplayed()
        composeRule.onNodeWithTag("detail-back").performClick()
        composeRule.onNodeWithTag("review-list").assertIsDisplayed()
        composeRule.onNodeWithTag("review-back").performClick()
        composeRule.onNodeWithTag("create-import-hero").assertIsDisplayed()
        composeRule.onNodeWithTag("nav-create").assertIsDisplayed()
    }
}
