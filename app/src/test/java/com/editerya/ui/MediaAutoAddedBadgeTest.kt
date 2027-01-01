package com.editerya.ui

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.editerya.domain.CompletedOutput
import com.editerya.domain.EnglishStrings
import com.editerya.domain.MediaInfo
import com.editerya.domain.TurkishStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MediaAutoAddedBadgeTest {

    private fun sampleMedia(uri: Uri, name: String = "edited_out.mp4") = MediaInfo(
        uri = uri,
        fileName = name,
        baseName = name.substringBeforeLast('.'),
        extension = "mp4",
        sizeBytes = 12_000_000L,
        durationSec = 25.0,
        videoCodec = "h264",
        width = 1920,
        height = 1080,
        pixFmt = "yuv420p",
        audioCodec = "aac",
        fps = 30.0,
        audioBitrateKbps = 128,
        audioChannels = 2
    )

    private fun sampleCompletedOutput(uriString: String) = CompletedOutput(
        id = "out-1",
        fileName = "edited_out.mp4",
        displayPath = "Movies/Editerya/edited_out.mp4",
        contentUriString = uriString,
        mimeType = "video/mp4",
        outputSizeBytes = 12_000_000L,
        inputSizeBytes = 40_000_000L,
        modeLabel = "Discord 20 MB",
        timestampMs = 1_700_000_000_000L
    )

    @Test
    fun editCompletedOutputSetsAutoAddedFlagAndManualSelectionOrClearResetsIt() {
        assertEquals("Otomatik eklendi", TurkishStrings.mediaAutoAddedBadge)
        assertEquals("Auto-added", EnglishStrings.mediaAutoAddedBadge)

        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        vm.probeMediaOverrideForTests = { uri ->
            sampleMedia(uri = uri, name = uri.lastPathSegment ?: "clip.mp4")
        }

        val editedUri = Uri.parse("content://media/external/video/media/101")
        vm.editCompletedOutput(sampleCompletedOutput(editedUri.toString()))
        shadowOf(Looper.getMainLooper()).idle()

        assertNotNull(vm.uiState.value.mediaInfo)
        assertEquals(editedUri, vm.uiState.value.mediaInfo?.uri)
        assertTrue(vm.uiState.value.mediaAutoAddedFromEdit)

        // Manual onMediaSelected resets auto-added badge to false
        val manualUri = Uri.parse("content://media/external/video/media/202")
        vm.onMediaSelected(manualUri)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(manualUri, vm.uiState.value.mediaInfo?.uri)
        assertFalse(vm.uiState.value.mediaAutoAddedFromEdit)

        // Edit again -> true, then clearSelectedMedia -> false
        vm.editCompletedOutput(sampleCompletedOutput(editedUri.toString()))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(vm.uiState.value.mediaAutoAddedFromEdit)

        vm.clearSelectedMedia()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(vm.uiState.value.mediaInfo)
        assertFalse(vm.uiState.value.mediaAutoAddedFromEdit)
    }

    @Test
    fun probeFailureAfterEditCompletedOutputResetsAutoAddedFlag() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        vm.probeMediaOverrideForTests = {
            throw IllegalStateException("Simulated probe failure")
        }

        vm.editCompletedOutput(sampleCompletedOutput("content://media/external/video/media/404"))
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(vm.uiState.value.isProbing)
        assertFalse(vm.uiState.value.mediaAutoAddedFromEdit)
    }
}
