package io.muzimi.studio.android

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.core.view.WindowCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.muzimi.studio.shared.review.SampleDrafts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Phase10RegressionInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun primaryDestinationsRenderDemoOrOfflineStateWithoutRemoteWrites() {
        composeRule.onNodeWithTag("create-import-hero").assertIsDisplayed()
        composeRule.onNodeWithTag("nav-create").assertIsDisplayed()
        composeRule.onNodeWithTag("nav-library").assertIsDisplayed()
        composeRule.onNodeWithTag("nav-ideas").assertIsDisplayed()
        // Theme switch lives in settings; home has a single import entry point.
        composeRule.onNodeWithTag("theme-toggle").assertDoesNotExist()
        composeRule.onNodeWithTag("create-import-button").assertIsDisplayed()

        composeRule.onNodeWithTag("nav-library").performClick()
        composeRule.onNodeWithText("请先连接服务器以查看作品库").assertIsDisplayed()
        composeRule.onNodeWithText("连接服务器后才能读取隔离的发布档案").assertIsDisplayed()
        composeRule.onNodeWithTag("pack-sync-dialog").assertDoesNotExist()

        composeRule.onNodeWithTag("nav-ideas").performClick()
        composeRule.onNodeWithText("请先连接服务器以查看隔离的选题库").assertIsDisplayed()
        composeRule.onNodeWithText("＋ 新建选题").assertIsDisplayed()

        composeRule.onNodeWithTag("nav-create").performClick()
        composeRule.onNodeWithTag("create-import-hero").assertIsDisplayed()
        composeRule.onNodeWithTag("create-import-button").assertIsDisplayed()
    }

    @Test
    fun demoReviewActionsStayLocalAndExposeNoRemoteWriteControls() {
        val firstKey = SampleDrafts.FIRST_PENDING_KEY
        composeRule.onNodeWithTag("home-draft-$firstKey").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("review-detail").assertIsDisplayed()
        composeRule.onNodeWithTag("nav-create").assertDoesNotExist()
        composeRule.onNodeWithText("本地示例数据 · 不连接后端 · 编辑与退回仅更新界面")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("detail-publish").assertDoesNotExist()
        composeRule.onNodeWithTag("detail-submit").assertDoesNotExist()
        composeRule.onNodeWithTag("publish-dialog").assertDoesNotExist()

        composeRule.onNodeWithTag("detail-edit").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("仅修改本地示例文案，不会上传或写入后端。").assertIsDisplayed()
        composeRule.onNodeWithTag("edit-copy-field").assertIsDisplayed()
        composeRule.onNodeWithText("取消").performClick()
        composeRule.onNodeWithTag("edit-copy-field").assertDoesNotExist()

        composeRule.onNodeWithTag("detail-reject").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("仅将本地示例状态改为“已退回”，不会发送到服务器或写入任何远端。")
            .assertIsDisplayed()
        composeRule.onNodeWithText("本地退回").assertIsDisplayed()
        composeRule.onNodeWithText("取消").performClick()
        composeRule.onNodeWithTag("reject-confirm").assertDoesNotExist()

        composeRule.onNodeWithTag("detail-back").performClick()
        composeRule.onNodeWithTag("create-import-hero").assertIsDisplayed()
        composeRule.onNodeWithTag("home-draft-$firstKey").assertIsDisplayed()
    }

    private fun isOn(tag: String): Boolean =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode()
            .config[SemanticsProperties.ToggleableState] == ToggleableState.On

    @Test
    fun settingsOverlayAndThemeToggleWorkInSampleMode() {
        composeRule.onNodeWithTag("open-settings").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("settings-screen").assertIsDisplayed()
        composeRule.onNodeWithText("多连接档案 · 令牌独立加密存储 · 不写入日志").assertIsDisplayed()
        composeRule.onNodeWithTag("pref-low-bandwidth").assertExists()
        composeRule.onNodeWithTag("pref-glass-overlay").assertExists()
        composeRule.onNodeWithTag("pref-haptics").assertExists()
        composeRule.onNodeWithTag("pref-upscale-cugan_2x_d3").assertExists()
        composeRule.onNodeWithTag("pref-upscale-cugan_4x_d3").assertExists()
        composeRule.onNodeWithTag("pref-antiflicker-hybrid_mc").assertExists()

        val before = isOn("pref-dark-theme")
        composeRule.onNodeWithTag("pref-dark-theme").performClick()
        composeRule.waitForIdle()
        val after = isOn("pref-dark-theme")
        assertNotEquals(before, after)

        val controller = WindowCompat.getInsetsController(
            composeRule.activity.window,
            composeRule.activity.window.decorView,
        )
        if (after) {
            assertFalse(controller.isAppearanceLightStatusBars)
            assertFalse(controller.isAppearanceLightNavigationBars)
        } else {
            assertTrue(controller.isAppearanceLightStatusBars)
            assertTrue(controller.isAppearanceLightNavigationBars)
        }

        composeRule.onNodeWithTag("settings-back").performClick()
        composeRule.onNodeWithTag("settings-screen").assertDoesNotExist()
        composeRule.onNodeWithTag("create-import-hero").assertIsDisplayed()
    }

    @Test
    fun bottomBarSwipeBetweenFirstAndSecondCentersSelectsLibraryThenBackToCreate() {
        composeRule.onNodeWithTag("nav-create").assertIsSelected()
        composeRule.onNodeWithText("请先连接服务器以查看作品库").assertDoesNotExist()

        fun swipeBetween(fromTag: String, toTag: String) {
            val bar = composeRule.onNodeWithTag("mobile-bottom-bar").fetchSemanticsNode()
            val from = composeRule.onNodeWithTag(fromTag).fetchSemanticsNode()
            val to = composeRule.onNodeWithTag(toTag).fetchSemanticsNode()
            val barLeft = bar.boundsInRoot.left
            val barTop = bar.boundsInRoot.top
            val start = Offset(
                from.boundsInRoot.center.x - barLeft,
                from.boundsInRoot.center.y - barTop,
            )
            val end = Offset(
                to.boundsInRoot.center.x - barLeft,
                to.boundsInRoot.center.y - barTop,
            )
            composeRule.onNodeWithTag("mobile-bottom-bar").performTouchInput {
                swipe(start = start, end = end, durationMillis = 370L)
            }
            composeRule.waitForIdle()
        }

        swipeBetween("nav-create", "nav-library")
        composeRule.onNodeWithTag("nav-library").assertIsSelected()
        composeRule.onNodeWithText("请先连接服务器以查看作品库").assertIsDisplayed()

        swipeBetween("nav-library", "nav-create")
        composeRule.onNodeWithTag("nav-create").assertIsSelected()
        composeRule.onNodeWithTag("create-import-hero").assertIsDisplayed()
    }

    @Test
    fun settingsPersistAcrossActivityRecreation() {
        val prefs = InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences("muzimi_local_v1", 0)
        composeRule.onNodeWithTag("open-settings").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("settings-screen").assertIsDisplayed()

        val before = isOn("pref-haptics")
        composeRule.onNodeWithTag("pref-haptics").performScrollTo().performClick()
        composeRule.waitForIdle()
        val expected = isOn("pref-haptics")
        assertNotEquals(before, expected)
        composeRule.waitUntil(5_000) {
            prefs.getString("pref_haptics", null) == expected.toString()
        }

        composeRule.onNodeWithTag("pref-upscale-cugan_4x_d3").performScrollTo().performClick()
        composeRule.waitUntil(5_000) {
            prefs.getString("pref_import_upscale", null) == "cugan_4x_d3"
        }
        composeRule.onNodeWithTag("pref-antiflicker-hybrid_mc").performScrollTo().performClick()
        composeRule.waitUntil(5_000) {
            prefs.getString("pref_import_antiflicker", null) == "hybrid_mc"
        }
        // Turning upscale off must also clear antiflicker to none.
        composeRule.onNodeWithTag("pref-upscale-none").performScrollTo().performClick()
        composeRule.waitUntil(5_000) {
            prefs.getString("pref_import_upscale", null) == "none" &&
                prefs.getString("pref_import_antiflicker", null) == "none"
        }
        composeRule.onNodeWithTag("pref-upscale-cugan_4x_d3").performScrollTo().performClick()
        composeRule.waitUntil(5_000) {
            prefs.getString("pref_import_upscale", null) == "cugan_4x_d3"
        }

        composeRule.activityRule.scenario.recreate()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("open-settings").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("settings-screen").assertIsDisplayed()
        composeRule.waitUntil(5_000) {
            runCatching { isOn("pref-haptics") == expected }.getOrDefault(false)
        }
        assertTrue(isOn("pref-haptics") == expected)
        assertEquals("cugan_4x_d3", prefs.getString("pref_import_upscale", null))
    }
}
