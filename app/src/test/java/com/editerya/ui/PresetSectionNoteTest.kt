package com.editerya.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.editerya.domain.AppStrings
import com.editerya.domain.EnglishStrings
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.PresetOption
import com.editerya.domain.TurkishStrings
import com.editerya.ui.components.PresetSection
import com.editerya.ui.theme.FFLabTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h2400dp-xxhdpi")
class PresetSectionNoteTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun fastPresetShowsTargetSizeAndCrfSpeedNotesWhileSlowHidesNoteAndVerySlowStaysIntact() {
        val selectedPreset = mutableStateOf(PresetOption.FAST)
        val isTargetSizeMode = mutableStateOf(true)
        val activeStrings = mutableStateOf<AppStrings>(TurkishStrings)

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides activeStrings.value) {
                    PresetSection(
                        selectedPreset = selectedPreset.value,
                        recommendedPreset = if (isTargetSizeMode.value) PresetOption.SLOW else PresetOption.FAST,
                        isTargetSizeMode = isTargetSizeMode.value,
                        onSelectPreset = { selectedPreset.value = it }
                    )
                }
            }
        }

        // 1) 2-pass target-size mode + FAST (TR)
        composeRule.onNodeWithTag("fast_speed_note").assertIsDisplayed()
        composeRule.onNodeWithText(TurkishStrings.presetFastTargetSizeNote).assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("veryslow_quality_note").fetchSemanticsNodes().isEmpty())

        // 2) Single-pass CRF mode + FAST (TR)
        composeRule.runOnIdle { isTargetSizeMode.value = false }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("fast_speed_note").assertIsDisplayed()
        composeRule.onNodeWithText(TurkishStrings.presetFastCrfNote).assertIsDisplayed()

        // 3) English locale checks (both CRF and 2-pass target-size)
        composeRule.runOnIdle { activeStrings.value = EnglishStrings }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("fast_speed_note").assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.presetFastCrfNote).assertIsDisplayed()

        composeRule.runOnIdle { isTargetSizeMode.value = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("fast_speed_note").assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.presetFastTargetSizeNote).assertIsDisplayed()

        // 4) SLOW shows neither note box
        composeRule.runOnIdle { selectedPreset.value = PresetOption.SLOW }
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("fast_speed_note").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("veryslow_quality_note").fetchSemanticsNodes().isEmpty())

        // 5) VERYSLOW preserves veryslow_quality_note unchanged
        composeRule.runOnIdle { selectedPreset.value = PresetOption.VERYSLOW }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("veryslow_quality_note").assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.presetVerySlowNote).assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("fast_speed_note").fetchSemanticsNodes().isEmpty())
    }
}
