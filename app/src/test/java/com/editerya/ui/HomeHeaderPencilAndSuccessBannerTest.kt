package com.editerya.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.editerya.domain.CompletedOutput
import com.editerya.domain.EncodingState
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.ModeCategory
import com.editerya.domain.PresetOption
import com.editerya.domain.TurkishStrings
import com.editerya.domain.localizedTitle
import com.editerya.ui.components.AudioBitrateSection
import com.editerya.ui.components.ModeCategoryHeader
import com.editerya.ui.components.PresetSection
import com.editerya.ui.components.SelectableOptionTile
import com.editerya.ui.screens.ProcessingScreen
import com.editerya.ui.screens.TurboProcessingScreen
import com.editerya.ui.theme.FFLabTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1200dp-xxhdpi")
class HomeHeaderPencilAndSuccessBannerTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun modeCategoryHeaderMovesTitleCloserToPencilWhilePreservingRightDivider() {
        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                    ) {
                        ModeCategory.entries.forEach { category ->
                            ModeCategoryHeader(category = category)
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        ModeCategory.entries.forEach { category ->
            val titleText = category.localizedTitle(TurkishStrings)
            val pencilBounds = composeRule
                .onNodeWithTag("category_header_pencil_${category.name}")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
            val titleBounds = composeRule
                .onNodeWithText(titleText)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
            val dividerBounds = composeRule
                .onNodeWithTag("category_header_divider_${category.name}")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()

            val leftGap = titleBounds.left - pencilBounds.right
            val rightGap = dividerBounds.left - titleBounds.right

            assertTrue(
                "Expected title closer to pencil (~2dp) for ${category.name}, got $leftGap",
                leftGap >= 1.5.dp && leftGap <= 2.5.dp
            )
            assertTrue(
                "Expected right divider gap preserved (~8dp) for ${category.name}, got $rightGap",
                rightGap >= 7.5.dp && rightGap <= 8.5.dp
            )
            assertTrue(
                "Expected intact right divider width for ${category.name}, got ${dividerBounds.width}",
                dividerBounds.width > 40.dp
            )
            assertTrue(
                "Expected enlarged section pencil size (~24dp x 30.5dp) for ${category.name}, got ${pencilBounds.width} x ${pencilBounds.height}",
                pencilBounds.width >= 23.5.dp && pencilBounds.width <= 24.5.dp &&
                    pencilBounds.height >= 30.dp && pencilBounds.height <= 31.dp
            )
            assertTrue(
                "Expected right gap strictly larger than left gap for ${category.name}",
                rightGap > leftGap
            )
        }
    }

    @Test
    fun enlargedPencilSilhouetteFitsInsideCompactOptionChipsWithoutOverflow() {
        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                    ) {
                        PresetSection(
                            selectedPreset = PresetOption.SLOW,
                            recommendedPreset = PresetOption.SLOW,
                            isTargetSizeMode = true,
                            onSelectPreset = {}
                        )
                        AudioBitrateSection(
                            bitrateInput = "128",
                            defaultKbps = 128,
                            onBitrateChange = {},
                            maxKbps = 768,
                            isLosslessSource = true
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val slowChipBounds = composeRule
            .onNodeWithTag("preset_slow")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        val fastChipBounds = composeRule
            .onNodeWithTag("preset_fast")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertTrue(
            "Recommended preset chip should stay same compact height as sibling chip (${slowChipBounds.height} vs ${fastChipBounds.height})",
            kotlin.math.abs((slowChipBounds.height - fastChipBounds.height).value) <= 1f
        )

        val audioRecBounds = composeRule
            .onNodeWithTag("audio_kbps_128")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        val audioPeerBounds = composeRule
            .onNodeWithTag("audio_kbps_192")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertTrue(
            "Recommended 5-column audio chip should stay same compact height as peer (${audioRecBounds.height} vs ${audioPeerBounds.height})",
            kotlin.math.abs((audioRecBounds.height - audioPeerBounds.height).value) <= 1f
        )
    }

    @Test
    fun processingSuccessBannerKeepsSuccessTitleAndHidesMediaStoreNote() {
        val output = CompletedOutput(
            id = "out_1",
            fileName = "clip_compressed.mp4",
            displayPath = "Movies/Editerya/clip_compressed.mp4",
            contentUriString = "content://media/external/video/media/101",
            mimeType = "video/mp4",
            outputSizeBytes = 8_500_000L,
            inputSizeBytes = 32_000_000L,
            modeLabel = "Discord 10 MB",
            timestampMs = 1_700_000_000_000L
        )
        val successState = EncodingState.Success(
            outputs = listOf(output),
            modeTitle = "Discord 10 MB",
            summaryMessage = "8.1 MB · 1080p · H.264",
            logs = emptyList()
        )

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    ProcessingScreen(
                        state = successState,
                        onCancel = {},
                        onOpenOutput = {},
                        onShareOutput = {},
                        onDoneReturnHome = {},
                        onRetryEdit = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(TurkishStrings.successTitle).assertIsDisplayed()
        composeRule.onNodeWithText("8.1 MB · 1080p · H.264").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText(TurkishStrings.successMediaStoreNote, substring = true)
                .fetchSemanticsNodes().isEmpty()
        )
        assertTrue(
            composeRule.onAllNodesWithText("MediaStore", substring = true)
                .fetchSemanticsNodes().isEmpty()
        )
    }

    @Test
    fun turboSuccessBannerKeepsSuccessTitleAndHidesMediaStoreNote() {
        val output = CompletedOutput(
            id = "turbo_out_1",
            fileName = "clip_turbo.mp4",
            displayPath = "Movies/Editerya/clip_turbo.mp4",
            contentUriString = "content://media/external/video/media/202",
            mimeType = "video/mp4",
            outputSizeBytes = 9_200_000L,
            inputSizeBytes = 40_000_000L,
            modeLabel = "Discord 10 MB",
            timestampMs = 1_700_000_000_000L
        )
        val successState = EncodingState.Success(
            outputs = listOf(output),
            modeTitle = "Discord 10 MB",
            summaryMessage = "8.8 MB · MediaCodec",
            logs = emptyList(),
            isHardwareTurbo = true,
            elapsedSec = 4.2
        )

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    TurboProcessingScreen(
                        state = successState,
                        isActiveStage = true,
                        onCancel = {},
                        onOpenOutput = {},
                        onShareOutput = {},
                        onDoneReturnHome = {},
                        onFallbackToFfmpeg = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(TurkishStrings.turboSuccessBadge).assertIsDisplayed()
        composeRule.onNodeWithText(TurkishStrings.successTitle).assertIsDisplayed()
        composeRule.onNodeWithText("8.8 MB · MediaCodec", substring = true).assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText(TurkishStrings.successMediaStoreNote, substring = true)
                .fetchSemanticsNodes().isEmpty()
        )
        assertTrue(
            composeRule.onAllNodesWithText("MediaStore", substring = true)
                .fetchSemanticsNodes().isEmpty()
        )
    }

    @Test
    fun pencilSilhouetteFollowsSelectedOptionBoxWhileKeepingRecommendedDefaults() {
        val selectedPreset = mutableStateOf(PresetOption.SLOW)
        val bitrateInput = mutableStateOf("128")
        val selectedTileIndex = mutableStateOf(0)

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                    ) {
                        PresetSection(
                            selectedPreset = selectedPreset.value,
                            recommendedPreset = PresetOption.SLOW,
                            isTargetSizeMode = true,
                            onSelectPreset = { selectedPreset.value = it }
                        )
                        AudioBitrateSection(
                            bitrateInput = bitrateInput.value,
                            defaultKbps = 128,
                            onBitrateChange = { bitrateInput.value = it },
                            maxKbps = 768,
                            isLosslessSource = true
                        )
                        SelectableOptionTile(
                            title = "H.264",
                            subtitle = "libx264",
                            selected = selectedTileIndex.value == 0,
                            onClick = { selectedTileIndex.value = 0 },
                            modifier = Modifier.fillMaxWidth()
                        )
                        SelectableOptionTile(
                            title = "H.265",
                            subtitle = "libx265",
                            selected = selectedTileIndex.value == 1,
                            onClick = { selectedTileIndex.value = 1 },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Initially pre-selected recommended boxes display the pencil silhouette
        composeRule.onNode(
            hasTestTag("preset_slow") and hasAnyDescendant(hasTestTag("option_chip_pencil")),
            useUnmergedTree = true
        ).assertExists()
        composeRule.onNode(
            hasTestTag("preset_veryslow") and hasAnyDescendant(hasTestTag("option_chip_pencil")),
            useUnmergedTree = true
        ).assertDoesNotExist()
        composeRule.onNode(
            hasTestTag("audio_kbps_128") and hasAnyDescendant(hasTestTag("option_chip_pencil")),
            useUnmergedTree = true
        ).assertExists()
        composeRule.onNode(
            hasTestTag("audio_kbps_192") and hasAnyDescendant(hasTestTag("option_chip_pencil")),
            useUnmergedTree = true
        ).assertDoesNotExist()

        // Switching boxes moves the pencil silhouette to the newly selected box
        composeRule.onNodeWithTag("preset_veryslow").performClick()
        composeRule.onNodeWithTag("audio_kbps_192").performClick()
        composeRule.onNodeWithText("H.265").performClick()
        composeRule.waitForIdle()

        composeRule.onNode(
            hasTestTag("preset_veryslow") and hasAnyDescendant(hasTestTag("option_chip_pencil")),
            useUnmergedTree = true
        ).assertExists()
        composeRule.onNode(
            hasTestTag("preset_slow") and hasAnyDescendant(hasTestTag("option_chip_pencil")),
            useUnmergedTree = true
        ).assertDoesNotExist()
        composeRule.onNode(
            hasTestTag("audio_kbps_192") and hasAnyDescendant(hasTestTag("option_chip_pencil")),
            useUnmergedTree = true
        ).assertExists()
        composeRule.onNode(
            hasTestTag("audio_kbps_128") and hasAnyDescendant(hasTestTag("option_chip_pencil")),
            useUnmergedTree = true
        ).assertDoesNotExist()
        composeRule.onNodeWithTag("option_tile_pencil", useUnmergedTree = true).assertExists()
    }
}
