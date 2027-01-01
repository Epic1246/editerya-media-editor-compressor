package com.editerya.ui

import android.app.Application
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
import com.editerya.domain.EnglishStrings
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.MediaInfo
import com.editerya.domain.ProcessingMode
import com.editerya.domain.TurkishStrings
import com.editerya.ui.components.MediaHeroCard
import com.editerya.ui.theme.FFLabTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h2400dp-xxhdpi")
class MediaHeroCardCancelTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleMedia() = MediaInfo(
        uri = Uri.parse("content://test/sample_movie.mp4"),
        fileName = "sample_movie.mp4",
        baseName = "sample_movie",
        extension = "mp4",
        sizeBytes = 48_000_000L,
        durationSec = 90.0,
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
    fun cancelButtonClearsSelectedMediaAndReturnsHeroCardToEmptyInitialState() {
        assertEquals("İptal Et", TurkishStrings.changeFile)
        assertEquals("Seçili medyayı iptal et", TurkishStrings.changeFileCd)
        assertEquals("Cancel", EnglishStrings.changeFile)
        assertEquals("Clear selected media", EnglishStrings.changeFileCd)

        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val media = sampleMedia()
        vm.setMediaInfoForTests(media)
        vm.selectMode(ProcessingMode.DISCORD_20MB)
        val capsBefore = vm.uiState.value.capabilities
        val translationTargetBefore = vm.uiState.value.aiTranslationTarget

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    MediaHeroCard(
                        mediaInfo = state.mediaInfo,
                        isProbing = state.isProbing,
                        probeError = state.probeError,
                        onPickGalleryVideo = {},
                        onPickAnyFile = {},
                        onChangeMedia = { vm.clearSelectedMedia() }
                    )
                }
            }
        }

        composeRule.onNodeWithText("sample_movie.mp4").assertIsDisplayed()
        composeRule.onNodeWithTag("change_file_button").assertIsDisplayed()
        composeRule.onNodeWithText("İptal Et").assertIsDisplayed()

        composeRule.onNodeWithTag("change_file_button").performClick()
        composeRule.waitForIdle()

        val cleared = vm.uiState.value
        assertNull(cleared.mediaInfo)
        assertFalse(cleared.isProbing)
        assertNull(cleared.probeError)
        assertNull(cleared.activeConfig)
        assertNull(cleared.pendingTurboContinuation)
        assertNull(cleared.validationError)
        assertFalse(cleared.audioBitrateTouched)
        assertFalse(cleared.fpsTouched)
        assertFalse(cleared.resolutionTouched)
        assertFalse(cleared.isLoadingSubtitle)
        assertTrue(cleared.generatedSubtitles.isEmpty())
        assertNull(cleared.activeGeneratedSubtitleId)
        assertFalse(cleared.aiSubtitlesAutoAdded)
        assertNull(cleared.aiExportBanner)
        assertEquals(capsBefore, cleared.capabilities)
        assertEquals(translationTargetBefore, cleared.aiTranslationTarget)

        assertTrue(composeRule.onAllNodesWithTag("change_file_button").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText(TurkishStrings.selectSourceMedia).assertIsDisplayed()
        composeRule.onNodeWithTag("pick_gallery_button").assertIsDisplayed()
        composeRule.onNodeWithTag("pick_file_button").assertIsDisplayed()
    }
}
