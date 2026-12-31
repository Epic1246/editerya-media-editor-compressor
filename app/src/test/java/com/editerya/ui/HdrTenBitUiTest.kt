package com.editerya.ui

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.editerya.domain.BitDepthOption
import com.editerya.domain.EncoderCapabilities
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.MediaInfo
import com.editerya.domain.TurkishStrings
import com.editerya.domain.VideoCodecOption
import com.editerya.ui.components.CodecAndBitDepthSection
import com.editerya.ui.components.MediaHeroCard
import com.editerya.ui.theme.FFLabTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h2400dp-xxhdpi")
class HdrTenBitUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun baseMedia(
        videoCodec: String = "hevc",
        pixFmt: String = "yuv420p10le",
        videoProfile: String? = "Main 10",
        colorTransfer: String? = "bt709",
        colorSpace: String? = "bt709",
        colorPrimaries: String? = "bt709",
        hdrMasterDisplay: String? = null,
        hdrMaxCll: String? = null
    ) = MediaInfo(
        uri = Uri.parse("content://test/clip.mp4"),
        fileName = "clip.mp4",
        baseName = "clip",
        extension = "mp4",
        sizeBytes = 64_000_000L,
        durationSec = 30.0,
        videoCodec = videoCodec,
        width = 3840,
        height = 2160,
        pixFmt = pixFmt,
        audioCodec = "aac",
        fps = 60.0,
        audioBitrateKbps = 192,
        audioChannels = 2,
        videoProfile = videoProfile,
        colorTransfer = colorTransfer,
        colorSpace = colorSpace,
        colorPrimaries = colorPrimaries,
        hdrMasterDisplay = hdrMasterDisplay,
        hdrMaxCll = hdrMaxCll
    )

    @Test
    fun isRealHdrSourceDistinguishesTrueHdrFromTenBitAndBt2020Sdr() {
        val sdr8Bit = baseMedia(videoCodec = "h264", pixFmt = "yuv420p", videoProfile = "High")
        val sdr10BitBt709 = baseMedia(colorTransfer = "bt709", colorSpace = "bt709", colorPrimaries = "bt709")
        val sdr10BitUnknown = baseMedia(colorTransfer = "unknown", colorSpace = "bt709", colorPrimaries = "unknown")
        val sdrBt2020WideGamut = baseMedia(colorTransfer = "bt2020-10", colorSpace = "bt2020nc", colorPrimaries = "bt2020")

        val hdr10Pq = baseMedia(colorTransfer = "smpte2084", colorSpace = "bt2020nc", colorPrimaries = "bt2020")
        val hlg = baseMedia(colorTransfer = "arib-std-b67", colorSpace = "bt2020nc", colorPrimaries = "bt2020")
        val dolbyVision = baseMedia(videoCodec = "dvhe", colorTransfer = "unknown", colorSpace = "unknown", colorPrimaries = "unknown")
        val hdrSeiOnly = baseMedia(colorTransfer = "unknown", hdrMaxCll = "1000,400")

        assertFalse(sdr8Bit.isRealHdrSource)
        assertFalse(sdr10BitBt709.isRealHdrSource)
        assertFalse(sdr10BitUnknown.isRealHdrSource)
        assertFalse(sdrBt2020WideGamut.isRealHdrSource)

        assertTrue(hdr10Pq.isRealHdrSource)
        assertTrue(hlg.isRealHdrSource)
        assertTrue(dolbyVision.isRealHdrSource)
        assertTrue(hdrSeiOnly.isRealHdrSource)
    }

    @Test
    fun mediaHeroCardShowsHdrLabelOnlyForRealHdrSource() {
        val hdrMedia = baseMedia(colorTransfer = "smpte2084", colorSpace = "bt2020nc", colorPrimaries = "bt2020")
        val tenBitSdrMedia = baseMedia(colorTransfer = "bt709", colorSpace = "bt709", colorPrimaries = "bt709")
        val activeMedia = mutableStateOf(hdrMedia)

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    MediaHeroCard(
                        mediaInfo = activeMedia.value,
                        isProbing = false,
                        probeError = null,
                        onPickGalleryVideo = {},
                        onPickAnyFile = {}
                    )
                }
            }
        }

        composeRule.onNodeWithText("HEVC 10bit HDR", substring = true).assertIsDisplayed()

        composeRule.runOnIdle { activeMedia.value = tenBitSdrMedia }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("HEVC 10bit", substring = true).assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("HDR", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun tenBitPreserveBannerAppearsOnlyForHdrWhileNonTenBitWarningRemainsUnchanged() {
        val hdrMedia = baseMedia(colorTransfer = "smpte2084", colorSpace = "bt2020nc", colorPrimaries = "bt2020")
        val tenBitSdrMedia = baseMedia(colorTransfer = "bt709", colorSpace = "bt709", colorPrimaries = "bt709")
        val eightBitSdrMedia = baseMedia(videoCodec = "h264", pixFmt = "yuv420p", videoProfile = "High")

        val activeMedia = mutableStateOf(hdrMedia)
        val activeCodec = mutableStateOf(VideoCodecOption.H264)
        val activeBitDepth = mutableStateOf(BitDepthOption.BIT_8)

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    Column {
                        CodecAndBitDepthSection(
                            media = activeMedia.value,
                            capabilities = EncoderCapabilities(x265Supports10Bit = true),
                            selectedCodec = activeCodec.value,
                            selectedBitDepth = activeBitDepth.value,
                            showCrfBadge = false,
                            onSelectCodec = { activeCodec.value = it },
                            onSelectBitDepth = { activeBitDepth.value = it }
                        )
                    }
                }
            }
        }

        // 1) Real HDR + H.264 -> HDR 10-bit recommendation banner is shown
        composeRule.onNodeWithTag("native_10bit_source_banner").assertIsDisplayed()
        composeRule.onNodeWithText("HDR'yi korumak", substring = true).assertIsDisplayed()

        // 2) Real HDR + H.265 + 8-bit -> HDR 10-bit recommendation banner & 10-bit (Koru) label shown
        composeRule.runOnIdle {
            activeCodec.value = VideoCodecOption.H265
            activeBitDepth.value = BitDepthOption.BIT_8
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("native_10bit_source_banner").assertIsDisplayed()
        composeRule.onNodeWithText(TurkishStrings.bit10Preserve).assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("non_native_10bit_warning").fetchSemanticsNodes().isEmpty())

        // 3) 10-bit SDR (non-HDR) + H.264 & H.265 -> NO 10-bit recommendation banner, NO non-10-bit warning
        composeRule.runOnIdle {
            activeMedia.value = tenBitSdrMedia
            activeCodec.value = VideoCodecOption.H264
            activeBitDepth.value = BitDepthOption.BIT_8
        }
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("native_10bit_source_banner").fetchSemanticsNodes().isEmpty())

        composeRule.runOnIdle {
            activeCodec.value = VideoCodecOption.H265
            activeBitDepth.value = BitDepthOption.BIT_10
        }
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("native_10bit_source_banner").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("non_native_10bit_warning").fetchSemanticsNodes().isEmpty())

        // 4) 8-bit SDR + H.265 + 10-bit -> non-10-bit warning MUST still appear unchanged
        composeRule.runOnIdle {
            activeMedia.value = eightBitSdrMedia
            activeCodec.value = VideoCodecOption.H265
            activeBitDepth.value = BitDepthOption.BIT_10
        }
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("native_10bit_source_banner").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithTag("non_native_10bit_warning").assertIsDisplayed()
    }
}
