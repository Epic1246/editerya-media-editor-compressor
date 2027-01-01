package com.editerya.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.editerya.domain.AppStrings
import com.editerya.domain.EncodingState
import com.editerya.domain.EnglishStrings
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.TurkishStrings
import com.editerya.ui.screens.ProcessingScreen
import com.editerya.ui.theme.FFLabTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h2400dp-xxhdpi")
class ProcessingFinalizingInfoCardTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun runningState(
        percent: Int?,
        passIndex: Int = 1,
        totalPasses: Int = 1,
        isSavingToStorage: Boolean = false
    ) = EncodingState.Running(
        modeTitle = "Discord 20 MB",
        outputFileName = "video_20mb.mp4",
        passIndex = passIndex,
        totalPasses = totalPasses,
        statusMessage = "Kodlanıyor",
        currentTimeSec = (percent ?: 0).toDouble(),
        totalDurationSec = 100.0,
        percent = percent,
        speed = "2.40x",
        sizeKb = 10_240L,
        logs = emptyList(),
        summaryBanner = "H.264 · slow · 1080p",
        isSavingToStorage = isSavingToStorage
    )

    @Test
    fun finalizingInfoCardIsHiddenBelow100AndShowsContextualCopyAt100AndWhileSaving() {
        val activeState = mutableStateOf<EncodingState>(runningState(percent = 99))
        val activeStrings = mutableStateOf<AppStrings>(TurkishStrings)

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides activeStrings.value) {
                    ProcessingScreen(
                        state = activeState.value,
                        onCancel = {},
                        onOpenOutput = {},
                        onShareOutput = {},
                        onDoneReturnHome = {},
                        onRetryEdit = {}
                    )
                }
            }
        }

        // 1) Below 100% (99% and null) -> card is NOT rendered at all
        assertTrue(composeRule.onAllNodesWithTag("ffmpeg_finalizing_info_card").fetchSemanticsNodes().isEmpty())

        composeRule.runOnIdle { activeState.value = runningState(percent = null) }
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("ffmpeg_finalizing_info_card").fetchSemanticsNodes().isEmpty())

        // 2) Single-pass 100% -> shows mux/faststart copy (TR)
        composeRule.runOnIdle { activeState.value = runningState(percent = 100, passIndex = 1, totalPasses = 1) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ffmpeg_finalizing_info_card").assertIsDisplayed()
        composeRule.onNodeWithText(TurkishStrings.processingFinalizingInfoTitle).assertIsDisplayed()
        composeRule.onNodeWithText(TurkishStrings.processingFinalizingMuxBody).assertIsDisplayed()

        // 3) 2-pass Pass 1 at 100% -> shows Pass 1 copy (TR)
        composeRule.runOnIdle { activeState.value = runningState(percent = 100, passIndex = 1, totalPasses = 2) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ffmpeg_finalizing_info_card").assertIsDisplayed()
        composeRule.onNodeWithText(TurkishStrings.processingFinalizingPass1Body).assertIsDisplayed()

        // 4) 2-pass Pass 2 at 100% -> shows mux/faststart copy (EN)
        composeRule.runOnIdle {
            activeStrings.value = EnglishStrings
            activeState.value = runningState(percent = 100, passIndex = 2, totalPasses = 2)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ffmpeg_finalizing_info_card").assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.processingFinalizingInfoTitle).assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.processingFinalizingMuxBody).assertIsDisplayed()

        // 5) Saving to gallery -> shows saving copy (EN & TR)
        composeRule.runOnIdle {
            activeState.value = runningState(percent = 100, passIndex = 2, totalPasses = 2, isSavingToStorage = true)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ffmpeg_finalizing_info_card").assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.processingFinalizingSavingBody).assertIsDisplayed()

        composeRule.runOnIdle { activeStrings.value = TurkishStrings }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(TurkishStrings.processingFinalizingSavingBody).assertIsDisplayed()
    }

    @Test
    fun nearEndStallShowsFinalizingInfoCardAfterFourSecondsWhileMidProgressNeverTriggers() {
        val activeState = mutableStateOf<EncodingState>(runningState(percent = 50))

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    ProcessingScreen(
                        state = activeState.value,
                        onCancel = {},
                        onOpenOutput = {},
                        onShareOutput = {},
                        onDoneReturnHome = {},
                        onRetryEdit = {}
                    )
                }
            }
        }

        // At 50%, even after 5 seconds the card must NEVER appear
        assertTrue(composeRule.onAllNodesWithTag("ffmpeg_finalizing_info_card").fetchSemanticsNodes().isEmpty())
        composeRule.mainClock.advanceTimeBy(5_000L)
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("ffmpeg_finalizing_info_card").fetchSemanticsNodes().isEmpty())

        // At 95%, card is hidden at t = 0 and appears after 4s stall
        composeRule.runOnIdle { activeState.value = runningState(percent = 95) }
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("ffmpeg_finalizing_info_card").fetchSemanticsNodes().isEmpty())

        composeRule.mainClock.advanceTimeBy(4_100L)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ffmpeg_finalizing_info_card").assertIsDisplayed()
        composeRule.onNodeWithText(TurkishStrings.processingFinalizingInfoTitle).assertIsDisplayed()
        composeRule.onNodeWithText(TurkishStrings.processingFinalizingMuxBody).assertIsDisplayed()
    }
}
