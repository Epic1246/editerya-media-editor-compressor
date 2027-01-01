package com.editerya.ui

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ApplicationProvider
import com.editerya.domain.EncoderCapabilities
import com.editerya.domain.FfmpegMath
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.MediaInfo
import com.editerya.domain.ProcessingMode
import com.editerya.domain.TurkishStrings
import com.editerya.ui.screens.ModeConfigScreen
import com.editerya.ui.theme.FFLabTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h2400dp-xxhdpi")
class PreviewTerminalCustomizeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleMedia() = MediaInfo(
        uri = Uri.parse("content://test/video.mp4"),
        fileName = "demo_video.mp4",
        baseName = "demo_video",
        extension = "mp4",
        sizeBytes = 32_000_000L,
        durationSec = 45.0,
        videoCodec = "h264",
        width = 1920,
        height = 1080,
        pixFmt = "yuv420p",
        audioCodec = "aac",
        fps = 30.0,
        audioBitrateKbps = 128,
        audioChannels = 2
    )

    @Test
    fun expandingPreviewShowsCopyAndCustomizeAndNavigatesToCustomFfmpegWithCode() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val media = sampleMedia()
        vm.setMediaInfoForTests(media)
        vm.selectMode(ProcessingMode.VIDEO_AND_AUDIO_CRF)

        val initialConfig = vm.uiState.value.activeConfig!!
        val expectedOutName = FfmpegMath.computeOutputFileName(media, initialConfig, TurkishStrings)
        val expectedPreview = FfmpegMath.formatCommandPreview(
            FfmpegMath.buildFfmpegSteps(
                media = media,
                config = initialConfig,
                inputTokenProvider = { "\$IN" },
                outputPath = expectedOutName,
                passLogPrefix = "\$PASSDIR/ff2pass",
                strings = TurkishStrings
            )
        )

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    val cfg = state.activeConfig
                    if (cfg != null) {
                        ModeConfigScreen(
                            media = media,
                            config = cfg,
                            capabilities = EncoderCapabilities(),
                            validationError = state.validationError,
                            viewModel = vm,
                            onStartClick = {}
                        )
                    }
                }
            }
        }

        // Open preview terminal
        composeRule.onNodeWithTag("command_preview_toggle").performClick()
        composeRule.waitForIdle()

        // Both Copy Code and Customize boxes appear at bottom of expanded terminal
        composeRule.onNodeWithTag("copy_preview_command_button").assertIsDisplayed()
        composeRule.onNodeWithTag("customize_preview_command_button").assertIsDisplayed()
        composeRule.onNodeWithText(TurkishStrings.actionCopyCode).assertIsDisplayed()
        composeRule.onNodeWithText(TurkishStrings.actionCustomizeCode).assertIsDisplayed()

        // Tapping Copy Code writes exact preview text into clipboard
        composeRule.onNodeWithTag("copy_preview_command_button").performClick()
        composeRule.waitForIdle()
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals(expectedPreview, cm.primaryClip?.getItemAt(0)?.text?.toString())
        composeRule.onNodeWithText(TurkishStrings.actionCopied).assertIsDisplayed()

        // Tapping Customize jumps directly to CUSTOM_COMMAND with the exact preview command prefilled
        composeRule.onNodeWithTag("customize_preview_command_button").performClick()
        composeRule.waitForIdle()

        val afterConfig = vm.uiState.value.activeConfig!!
        assertEquals(ProcessingMode.CUSTOM_COMMAND, afterConfig.mode)
        assertEquals(expectedPreview, afterConfig.customCommandInput)

        // Inside CUSTOM_COMMAND, expanding preview shows Copy Code only (no redundant Customize button)
        composeRule.onNodeWithTag("command_preview_toggle").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("copy_preview_command_button").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("customize_preview_command_button").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun customFfmpegProcessingScreenShowsMediaCodecButtonOnlyWhenCompatible() {
        val media = sampleMedia()
        val compatibleCmd = com.editerya.domain.ModeConfigState(
            mode = ProcessingMode.CUSTOM_COMMAND,
            customCommandInput = "ffmpeg -y -i \$IN -c:v libx264 -crf 22 -c:a aac -b:a 128k out.mp4"
        )
        val blockedCmd = com.editerya.domain.ModeConfigState(
            mode = ProcessingMode.CUSTOM_COMMAND,
            customCommandInput = "ffmpeg -y -i \$IN -vf \"crop=640:480:0:0\" -c:v libx264 out.mp4"
        )

        val canSwitchCompatible = com.editerya.domain.supportsMedia3HardwareTurbo(media, compatibleCmd)
        val canSwitchBlocked = com.editerya.domain.supportsMedia3HardwareTurbo(media, blockedCmd)
        assertTrue(canSwitchCompatible)
        assertTrue(!canSwitchBlocked)

        var activeCanSwitch = androidx.compose.runtime.mutableStateOf(canSwitchCompatible)
        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    com.editerya.ui.screens.ProcessingScreen(
                        state = com.editerya.domain.EncodingState.Running(
                            modeTitle = TurkishStrings.modeCustomCmdTitle,
                            outputFileName = "out.mp4",
                            passIndex = 1,
                            totalPasses = 1,
                            statusMessage = TurkishStrings.customCmdStepSingle,
                            currentTimeSec = 5.0,
                            totalDurationSec = 45.0,
                            percent = 11,
                            speed = "1.5x",
                            sizeKb = 512L,
                            logs = emptyList(),
                            summaryBanner = TurkishStrings.bannerCustomCmd,
                            canSwitchToTurbo = activeCanSwitch.value
                        ),
                        onCancel = {},
                        onOpenOutput = {},
                        onShareOutput = {},
                        onDoneReturnHome = {},
                        onRetryEdit = {}
                    )
                }
            }
        }

        // Compatible custom FFmpeg command -> MediaCodec switch box is displayed at bottom
        composeRule.onNodeWithTag("in_a_hurry_turbo_button").assertIsDisplayed()

        // FFmpeg-only blocker command -> MediaCodec switch box is hidden
        composeRule.runOnIdle { activeCanSwitch.value = canSwitchBlocked }
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("in_a_hurry_turbo_button").fetchSemanticsNodes().isEmpty())
    }
}
