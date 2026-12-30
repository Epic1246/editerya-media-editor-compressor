package com.editerya.data

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.editerya.R
import com.editerya.domain.BitDepthOption
import com.editerya.domain.EnglishStrings
import com.editerya.domain.FpsOption
import com.editerya.domain.MediaInfo
import com.editerya.domain.ModeConfigState
import com.editerya.domain.ProcessingMode
import com.editerya.domain.ResolutionOption
import com.editerya.domain.TurkishStrings
import com.editerya.domain.VideoCodecOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Media3TurboEngineTest {

    private fun sampleMedia(
        width: Int = 1920,
        height: Int = 1080,
        durationSec: Double = 60.0,
        audioCodec: String? = "aac",
        fps: Double? = 60.0,
        pixFmt: String? = "yuv420p"
    ) = MediaInfo(
        uri = Uri.EMPTY,
        fileName = "sample.mp4",
        baseName = "sample",
        extension = "mp4",
        sizeBytes = 80_000_000L,
        durationSec = durationSec,
        videoCodec = "h264",
        width = width,
        height = height,
        pixFmt = pixFmt,
        audioCodec = audioCodec,
        fps = fps
    )

    private fun defaultVideoCaps(supportsCbr: Boolean = true) = HardwareVideoEncoderCaps(
        codecName = "c2.qti.avc.encoder",
        minBitrateBps = 100_000,
        maxBitrateBps = 50_000_000,
        supportsCbr = supportsCbr,
        supportsVbr = true,
        supportsAvcHighLevel52 = true,
        supportsHevc10Bit = true,
        videoCapabilities = null
    )

    private fun defaultAudioCaps() = HardwareAudioEncoderCaps(
        minBitrateBps = 32_000,
        maxBitrateBps = 510_000,
        maxChannelCount = 6,
        minSampleRateHz = 8_000,
        maxSampleRateHz = 48_000
    )

    @Test
    fun targetSizeBitratePlanEnforcesStrictDecimalMbAndAacAntiLeak() {
        val media = sampleMedia(durationSec = 60.0)
        val config = ModeConfigState(
            mode = ProcessingMode.DISCORD_20MB,
            codec = VideoCodecOption.H264,
            audioBitrateInput = "128"
        )
        // Source AAC is 320 kbps while user requested 128k -> must force AAC re-encode to prevent size leak
        val highAudioProbe = SourceTrackProbe(
            displayDims = 1920 to 1080,
            durationSec = 60.0,
            sourceTotalBitrateBps = 10_000_000,
            sourceAudioBitrateBps = 320_000,
            sourceAudioMime = "audio/mp4a-latm",
            sourceAudioChannels = 2,
            sourceAudioSampleRate = 48_000,
            sourceVideoFps = 60.0
        )

        val plan = Media3TurboEngine.computeTurboBitratePlan(
            media = media,
            config = config,
            probe = highAudioProbe,
            hwCaps = defaultVideoCaps(supportsCbr = true),
            aacCaps = defaultAudioCaps()
        )
        assertTrue(plan.isTargetSizeMode)
        assertTrue(plan.useCbr)
        assertTrue(plan.forceAudioReencode)
        assertEquals(128_000, plan.audioBitrateBps)
        val projectedBytes = ((plan.videoBitrateBps + plan.audioBitrateBps).toDouble() / 8.0) * 60.0
        assertTrue("Expected projected bytes ($projectedBytes) strictly below 20,000,000", projectedBytes < 20_000_000.0)

        // When source AAC is already <= requested + 12k, pass-through cleanly without re-encoding audio
        val matchingAudioProbe = highAudioProbe.copy(sourceAudioBitrateBps = 128_000)
        val passThroughPlan = Media3TurboEngine.computeTurboBitratePlan(
            media = media,
            config = config,
            probe = matchingAudioProbe,
            hwCaps = defaultVideoCaps(supportsCbr = true),
            aacCaps = defaultAudioCaps()
        )
        assertFalse(passThroughPlan.forceAudioReencode)
        assertEquals(128_000, passThroughPlan.audioBitrateBps)
    }

    @Test
    fun channelAwareAacClampPreventsStereoInitFailures() {
        val aacCaps = defaultAudioCaps()
        // Stereo 512k request must clamp to 320k (160k per channel)
        assertEquals(320_000, aacCaps.clampBitrateForChannels(512_000, channelCount = 2))
        // Mono 256k request clamps to 160k
        assertEquals(160_000, aacCaps.clampBitrateForChannels(256_000, channelCount = 1))
        // 5.1 surround 448k request is preserved below 510k hardware ceiling
        assertEquals(448_000, aacCaps.clampBitrateForChannels(448_000, channelCount = 6))
        // 5.1 surround low bitrate floors cleanly to 144k (24k/ch) so FDK-AAC never throws AACENC_INVALID_CONFIG
        assertEquals(144_000, aacCaps.clampBitrateForChannels(96_000, channelCount = 6))
        // Very low request clamps up to minBitrateBps
        assertEquals(32_000, aacCaps.clampBitrateForChannels(8_000, channelCount = 2))
    }

    @Test
    fun turboResolveTargetDimensionsMatchesThreeWayAspectProtection() {
        val baseCfg = ModeConfigState(mode = ProcessingMode.GMAIL_25MB, fps = FpsOption.ORIGINAL)

        // Portrait 9:16 -> 720p => 720x1280
        assertEquals(
            720 to 1280,
            Media3TurboEngine.resolveTargetDimensions(
                sampleMedia(width = 1080, height = 1920),
                baseCfg.copy(resolution = ResolutionOption.P720)
            )
        )
        // Cinema ultrawide 3840x1600 -> 1080p => 1920x800 (long edge capped to 1920)
        assertEquals(
            1920 to 800,
            Media3TurboEngine.resolveTargetDimensions(
                sampleMedia(width = 3840, height = 1600),
                baseCfg.copy(resolution = ResolutionOption.P1080)
            )
        )
        // Standard 16:9 1920x1080 -> 720p => 1280x720
        assertEquals(
            1280 to 720,
            Media3TurboEngine.resolveTargetDimensions(
                sampleMedia(width = 1920, height = 1080),
                baseCfg.copy(resolution = ResolutionOption.P720)
            )
        )
        // Odd dimensions with Original -> even dimensions
        assertEquals(
            1078 to 1918,
            Media3TurboEngine.resolveTargetDimensions(
                sampleMedia(width = 1079, height = 1919),
                baseCfg.copy(resolution = ResolutionOption.ORIGINAL)
            )
        )
    }

    @Test
    fun fileProviderConfigDeclaresAllPublicOutputSubfolders() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val declaredPaths = mutableSetOf<String>()
        val parser = context.resources.getXml(R.xml.file_paths)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "external-path") {
                parser.getAttributeValue(null, "path")?.let { declaredPaths.add(it) }
            }
            event = parser.next()
        }
        parser.close()

        assertEquals("Editerya", MediaStoreSaver.SUBFOLDER)
        assertTrue(declaredPaths.contains("Movies/Editerya/"))
        assertTrue(declaredPaths.contains("Music/Editerya/"))
        assertTrue(declaredPaths.contains("Pictures/Editerya/"))
        assertTrue(declaredPaths.contains("Download/Editerya/"))
    }

    @Test
    fun openSourceCreditsIncludeMedia3InBothLanguages() {
        assertTrue(TurkishStrings.creditsMedia3SectionLabel.isNotBlank())
        assertTrue(TurkishStrings.creditsMedia3Author.isNotBlank())
        assertTrue(EnglishStrings.creditsMedia3SectionLabel.isNotBlank())
        assertTrue(EnglishStrings.creditsMedia3Author.isNotBlank())
    }

    @Test
    fun turboPreventsUpscalingUses8MbCustomDefaultAndShowsAudioCopySpecs() {
        // 720p source with 1080p selected must NOT upscale to 1920x1080
        assertEquals(
            1280 to 720,
            Media3TurboEngine.resolveTargetDimensions(
                sampleMedia(width = 1280, height = 720),
                ModeConfigState(mode = ProcessingMode.DISCORD_20MB, resolution = ResolutionOption.P1080)
            )
        )
        // Blank CUSTOM_SIZE target defaults to 10.0 MB matching UI default
        assertEquals(
            10.0,
            Media3TurboEngine.resolveTargetMb(ModeConfigState(mode = ProcessingMode.CUSTOM_SIZE, targetMbInput = ""))!!,
            0.001
        )
        // VIDEO_ONLY_CRF Turbo specs strip must show Ses copy / Audio copy rather than AAC
        val trSpecs = com.editerya.service.EncodingForegroundService.buildTurboUnifiedSpecs(
            media = sampleMedia(),
            config = ModeConfigState(mode = ProcessingMode.VIDEO_ONLY_CRF),
            s = TurkishStrings
        )
        val enSpecs = com.editerya.service.EncodingForegroundService.buildTurboUnifiedSpecs(
            media = sampleMedia(),
            config = ModeConfigState(mode = ProcessingMode.VIDEO_ONLY_CRF),
            s = EnglishStrings
        )
        assertTrue("Expected 'Ses copy' in '$trSpecs'", trSpecs.contains("Ses copy"))
        assertTrue("Expected 'Audio copy' in '$enSpecs'", enSpecs.contains("Audio copy"))
    }

    @Test
    fun cancelConfirmationAndAudioWarningStringsExistInBothLanguages() {
        listOf(TurkishStrings, EnglishStrings).forEach { s ->
            assertTrue(s.cancelConfirmTitle.isNotBlank())
            assertTrue(s.cancelConfirmBody.isNotBlank())
            assertTrue(s.cancelConfirmYes.isNotBlank())
            assertTrue(s.cancelConfirmKeepRunning.isNotBlank())
            assertTrue(s.audioBitrateSourceCapSub(128, 128).contains("128"))
            assertTrue(s.audioBitrateUpscaleWarning(128, "AAC", 256).contains("128"))
            assertTrue(s.errUnsupportedMediaFile.isNotBlank())
            assertTrue(s.errEncodingInProgress.isNotBlank())
        }
    }

    @Test
    fun turboAppliesSmallTargetNotchOnlyForOneAndTwoMb() {
        val media = sampleMedia(durationSec = 30.0)
        val probe = SourceTrackProbe(
            displayDims = 1280 to 720,
            durationSec = 30.0,
            sourceTotalBitrateBps = 4_000_000,
            sourceAudioBitrateBps = 128_000,
            sourceAudioMime = "audio/mp4a-latm",
            sourceAudioChannels = 2,
            sourceAudioSampleRate = 48_000,
            sourceVideoFps = 30.0
        )
        val plan1Mb = Media3TurboEngine.computeTurboBitratePlan(
            media = media,
            config = ModeConfigState(mode = ProcessingMode.CUSTOM_SIZE, targetMbInput = "1", audioBitrateInput = "64"),
            probe = probe,
            hwCaps = defaultVideoCaps(supportsCbr = true),
            aacCaps = defaultAudioCaps()
        )
        val projected1MbBytes = ((plan1Mb.videoBitrateBps + plan1Mb.audioBitrateBps).toDouble() / 8.0) * 30.0
        assertTrue("Expected 1 MB projected bytes ($projected1MbBytes) safely below 940 KB", projected1MbBytes < 940_000.0)
    }

    @Test
    fun turboStressTiersKeepNormalUnchangedAndProtectHighResStarvation() {
        val baseProbe = SourceTrackProbe(
            displayDims = 1920 to 1080,
            durationSec = 60.0,
            sourceTotalBitrateBps = 12_000_000,
            sourceAudioBitrateBps = 128_000,
            sourceAudioMime = "audio/mp4a-latm",
            sourceAudioChannels = 2,
            sourceAudioSampleRate = 48_000,
            sourceVideoFps = 30.0
        )

        // Normal 60s 1080p30 -> 20 MB stays Tier 0
        val normalPlan = Media3TurboEngine.computeTurboBitratePlan(
            media = sampleMedia(durationSec = 60.0, fps = 30.0),
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, audioBitrateInput = "128"),
            probe = baseProbe,
            hwCaps = defaultVideoCaps(supportsCbr = true),
            aacCaps = defaultAudioCaps()
        )
        assertEquals(0, normalPlan.stressTier)

        // 90s -> 10 MB: 720p30 (heeded warning) stays Tier 0; 1080p30 (ignored warning) gets Tier 1 tighter bitrate
        val probe90s = baseProbe.copy(durationSec = 90.0)
        val plan720 = Media3TurboEngine.computeTurboBitratePlan(
            media = sampleMedia(durationSec = 90.0, fps = 30.0),
            config = ModeConfigState(
                mode = ProcessingMode.CUSTOM_SIZE,
                targetMbInput = "10",
                resolution = ResolutionOption.P720,
                fps = FpsOption.FPS_30,
                audioBitrateInput = "128"
            ),
            probe = probe90s,
            hwCaps = defaultVideoCaps(supportsCbr = true),
            aacCaps = defaultAudioCaps()
        )
        val plan1080Ignored = Media3TurboEngine.computeTurboBitratePlan(
            media = sampleMedia(durationSec = 90.0, fps = 30.0),
            config = ModeConfigState(
                mode = ProcessingMode.CUSTOM_SIZE,
                targetMbInput = "10",
                resolution = ResolutionOption.ORIGINAL,
                fps = FpsOption.ORIGINAL,
                audioBitrateInput = "128"
            ),
            probe = probe90s,
            hwCaps = defaultVideoCaps(supportsCbr = true),
            aacCaps = defaultAudioCaps()
        )
        assertEquals(0, plan720.stressTier)
        assertEquals(1, plan1080Ignored.stressTier)
        assertTrue(
            "Ignored-warning 1080p bitrate (${plan1080Ignored.videoBitrateBps}) must be tighter than 720p (${plan720.videoBitrateBps})",
            plan1080Ignored.videoBitrateBps < plan720.videoBitrateBps
        )

        // 120s 1080p30 -> 10 MB hits Tier 3 (heavy pressure)
        val planTier3 = Media3TurboEngine.computeTurboBitratePlan(
            media = sampleMedia(durationSec = 120.0, fps = 30.0),
            config = ModeConfigState(
                mode = ProcessingMode.CUSTOM_SIZE,
                targetMbInput = "10",
                resolution = ResolutionOption.ORIGINAL,
                fps = FpsOption.ORIGINAL,
                audioBitrateInput = "128"
            ),
            probe = baseProbe.copy(durationSec = 120.0),
            hwCaps = defaultVideoCaps(supportsCbr = true),
            aacCaps = defaultAudioCaps()
        )
        assertEquals(3, planTier3.stressTier)

        // Extreme audio-choked 300s 1080p30 -> 5 MB hits Tier 6, trims audio share, forces audio re-encode, stays < 5 MB
        val planTier6 = Media3TurboEngine.computeTurboBitratePlan(
            media = sampleMedia(durationSec = 300.0, fps = 30.0),
            config = ModeConfigState(
                mode = ProcessingMode.CUSTOM_SIZE,
                targetMbInput = "5",
                resolution = ResolutionOption.ORIGINAL,
                fps = FpsOption.ORIGINAL,
                audioBitrateInput = "128"
            ),
            probe = baseProbe.copy(durationSec = 300.0),
            hwCaps = defaultVideoCaps(supportsCbr = true).copy(minBitrateBps = 64_000),
            aacCaps = defaultAudioCaps()
        )
        assertEquals(6, planTier6.stressTier)
        assertTrue("Expected Tier 6 audio cap below 128k (got ${planTier6.audioBitrateBps})", planTier6.audioBitrateBps < 128_000)
        assertTrue("Expected forceAudioReencode when Tier 6 caps AAC below source", planTier6.forceAudioReencode)
        val projectedBytes = ((planTier6.videoBitrateBps + planTier6.audioBitrateBps).toDouble() / 8.0) * 300.0
        assertTrue("Expected Tier 6 projected bytes ($projectedBytes) strictly below 5,000,000", projectedBytes < 5_000_000.0)

        // Tall portrait 9:20 (1080x2400 -> 1080p / 720p) caps long edge symmetrically to maxLong
        val tallPortraitMedia = sampleMedia().copy(width = 1080, height = 2400)
        assertEquals(
            864 to 1920,
            Media3TurboEngine.resolveTargetDimensions(
                media = tallPortraitMedia,
                config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, resolution = ResolutionOption.P1080)
            )
        )
        assertEquals(
            576 to 1280,
            Media3TurboEngine.resolveTargetDimensions(
                media = tallPortraitMedia,
                config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, resolution = ResolutionOption.P720)
            )
        )
    }

    @Test
    fun turboTenBitAndProgressiveRecoveryStringsExistInBothLanguages() {
        val hevcMain10NoPixFmt = sampleMedia().copy(
            videoCodec = "hevc",
            pixFmt = null,
            videoProfile = "Main 10",
            colorTransfer = "arib-std-b67"
        )
        assertEquals("10bit", hevcMain10NoPixFmt.bitDepthIn)
        assertTrue(hevcMain10NoPixFmt.isHdrVideo)

        listOf(TurkishStrings, EnglishStrings).forEach { s ->
            assertTrue(s.turboStatusRestoringAudio.isNotBlank())
            assertTrue(s.turboTrimPreCutStatus.isNotBlank())
            assertTrue(s.turbo10BitNotPreservedTitle.isNotBlank())
            assertTrue(s.turbo10BitNotPreservedBody.isNotBlank())
            assertTrue(s.turbo10BitNotPreservedHint.isNotBlank())
            assertTrue(s.turboAudioLostBody.isNotBlank())
            assertTrue(s.turboDiagAudioIncompatible("DTS").contains("DTS"))
            assertTrue(s.turboDiagVideoIncompatible("PRORES").contains("PRORES"))
            assertTrue(s.turboDiagVideoAndAudioIncompatible("MPEG2", "DTS").contains("DTS"))
            assertTrue(s.turboDiagContainerOnly("VOB").contains("VOB"))
            assertTrue(s.turboAudioConvertPromptTitle.isNotBlank())
            assertTrue(s.turboAudioConvertPromptBody(true).isNotBlank())
            assertTrue(s.turboAudioConvertPromptBody(false).isNotBlank())
            assertTrue(s.turboAudioConvertSourceHint(256, false, 256).contains("256"))
            assertTrue(s.turboVideoOnlyPromptTitle.isNotBlank())
            assertTrue(s.turboVideoOnlyPromptBody(true).isNotBlank())
            assertTrue(s.turboVideoOnlyPromptBody(false).isNotBlank())
            assertTrue(s.turboVideoOnlyPromptYes.isNotBlank())
            assertTrue(s.turboTryVideoOnlyButton.isNotBlank())
            assertTrue(s.turboVideoOnlyPrepModeTitle.isNotBlank())
            assertTrue(s.turboDiagVideoOnlyIncompatible("H.264 10bit", "AAC").contains("AAC"))
            assertTrue(s.turboVideoAudioPromptTitle.isNotBlank())
            assertTrue(s.turboVideoAudioPromptBody(true).isNotBlank())
            assertTrue(s.turboVideoAudioPrepBannerBody("Discord").contains("Discord"))
            assertTrue(s.turboAfterVideoAudioFailedTitle.isNotBlank())
            assertTrue(s.turboAfterVideoAudioFailedBody.isNotBlank())
        }
    }

    @Test
    fun bitShortAndCompactSpecsUseFullBitSuffixAndSourceBannersExist() {
        val m8 = sampleMedia(pixFmt = "yuv420p", width = 1920, height = 1080)
        val m10 = sampleMedia(pixFmt = "yuv420p10le", width = 3840, height = 2160)
        val m12 = sampleMedia(pixFmt = "yuv420p12le", width = 3840, height = 1600)

        assertEquals("8bit", m8.bitShort)
        assertEquals("10bit", m10.bitShort)
        assertEquals("12bit", m12.bitShort)

        val ffmpegBanner8 = com.editerya.service.EncodingForegroundService.buildSummaryBanner(
            media = m8,
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, fps = FpsOption.FPS_30),
            s = TurkishStrings
        )
        assertTrue("Expected 8bit in '$ffmpegBanner8'", ffmpegBanner8.contains("8bit"))
        assertTrue("Expected 1080p in '$ffmpegBanner8'", ffmpegBanner8.contains("1080p"))
        assertTrue("Expected 30fps in '$ffmpegBanner8'", ffmpegBanner8.contains("30fps"))
        assertTrue("Expected explicit AAC bitrate in '$ffmpegBanner8'", ffmpegBanner8.contains("AAC 128k"))
        assertFalse("Did not expect abbreviated '8b' in '$ffmpegBanner8'", Regex("\\b8b\\b").containsMatchIn(ffmpegBanner8))

        val videoAudioBanner = com.editerya.service.EncodingForegroundService.buildSummaryBanner(
            media = m8,
            config = ModeConfigState(mode = ProcessingMode.VIDEO_AND_AUDIO_CRF, audioBitrateInput = "256"),
            s = TurkishStrings
        )
        assertTrue("Expected 'AAC 256k' in '$videoAudioBanner'", videoAudioBanner.contains("AAC 256k"))

        val turboVideoAudioSpecs = com.editerya.service.EncodingForegroundService.buildTurboUnifiedSpecs(
            media = m8,
            config = ModeConfigState(mode = ProcessingMode.VIDEO_AND_AUDIO_CRF, audioBitrateInput = "192"),
            s = TurkishStrings
        )
        assertTrue("Expected 'AAC 192k' in '$turboVideoAudioSpecs'", turboVideoAudioSpecs.contains("AAC 192k"))

        val turboSpecs10 = com.editerya.service.EncodingForegroundService.buildTurboUnifiedSpecs(
            media = m10,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10
            ),
            s = EnglishStrings
        )
        assertTrue("Expected 10bit in '$turboSpecs10'", turboSpecs10.contains("10bit"))
        assertTrue("Expected 4K in '$turboSpecs10'", turboSpecs10.contains("4K"))
        assertFalse("Did not expect abbreviated '10b' in '$turboSpecs10'", Regex("\\b10b\\b").containsMatchIn(turboSpecs10))

        // Non-standard CinemaScope dimensions stay explicit
        val cinemaParts = com.editerya.service.EncodingForegroundService.formatCompactVideoSpecsParts(
            media = m12,
            config = ModeConfigState(mode = ProcessingMode.REMUX_FORMAT),
            isTurbo = false
        )
        assertTrue(cinemaParts.contains("3840×1600"))
        assertTrue(cinemaParts.contains("12bit"))

        // Green 10-bit source banner + universal source audio quality banner in both TR & EN
        listOf(TurkishStrings, EnglishStrings).forEach { s ->
            assertTrue(s.nativeTenBitSourceBanner("10bit", true).contains("10bit"))
            assertTrue(s.nativeTenBitSourceBanner("10bit", false).contains("10bit"))
            assertTrue(s.nativeTenBitSwitchToHevcHint("10bit").contains("H.265"))

            val dtsBanner = s.audioSourceQualityBanner("dts", 754, false, 6)
            assertTrue("Expected DTS in '$dtsBanner'", dtsBanner.contains("DTS"))
            assertTrue("Expected 754k in '$dtsBanner'", dtsBanner.contains("754k"))
            assertTrue("Expected 5.1 in '$dtsBanner'", dtsBanner.contains("5.1"))

            val flacBanner = s.audioSourceQualityBanner("flac", 980, true, 2)
            assertTrue("Expected FLAC in '$flacBanner'", flacBanner.contains("FLAC"))
            assertTrue("Expected 980k in '$flacBanner'", flacBanner.contains("980k"))
        }
    }

    @Test
    fun effectiveEncoderFrameRateMatchesPostDropFpsAndPreservesSub30Sources() {
        assertEquals(30f, Media3TurboEngine.resolveEffectiveEncoderFrameRate(60.0, dropTo30Fps = true), 0.01f)
        assertEquals(30f, Media3TurboEngine.resolveEffectiveEncoderFrameRate(120.0, dropTo30Fps = true), 0.01f)
        assertEquals(24f, Media3TurboEngine.resolveEffectiveEncoderFrameRate(24.0, dropTo30Fps = true), 0.01f)
        assertEquals(59.94f, Media3TurboEngine.resolveEffectiveEncoderFrameRate(59.94, dropTo30Fps = false), 0.01f)
        assertEquals(29.8f, Media3TurboEngine.resolveEffectiveEncoderFrameRate(29.8, dropTo30Fps = false), 0.01f)
        assertEquals(30f, Media3TurboEngine.resolveEffectiveEncoderFrameRate(null, dropTo30Fps = false), 0.01f)
    }

    @Test
    fun mediaTekHardwareDetectionSwitchesToVbrWhileQualcommKeepsCbr() {
        assertTrue(Media3TurboEngine.isMediaTekHardware("mt6893", "", "Xiaomi", "", "c2.mtk.avc.encoder"))
        assertTrue(Media3TurboEngine.isMediaTekHardware("qcom", "", "OPPO", "Dimensity 9300", "c2.android.avc.encoder"))
        assertTrue(Media3TurboEngine.isMediaTekHardware("generic", "mt6789", "Vivo", "", null))
        assertFalse(Media3TurboEngine.isMediaTekHardware("qcom", "kalama", "HONOR", "SM7550", "c2.qti.avc.encoder"))
        assertFalse(Media3TurboEngine.isMediaTekHardware("exynos2400", "s5e9945", "samsung", "S5E9945", "c2.exynos.hevc.encoder"))

        val probe = SourceTrackProbe(
            displayDims = 1920 to 1080,
            durationSec = 60.0,
            sourceTotalBitrateBps = 12_000_000,
            sourceAudioBitrateBps = 128_000,
            sourceAudioMime = "audio/mp4a-latm",
            sourceAudioChannels = 2,
            sourceAudioSampleRate = 48_000,
            sourceVideoFps = 30.0
        )
        val mtkPlan = Media3TurboEngine.computeTurboBitratePlan(
            media = sampleMedia(durationSec = 60.0, fps = 30.0),
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, audioBitrateInput = "128"),
            probe = probe,
            hwCaps = defaultVideoCaps(supportsCbr = true).copy(
                codecName = "c2.mtk.avc.encoder",
                isMediaTekEncoder = true
            ),
            aacCaps = defaultAudioCaps()
        )
        assertFalse("MediaTek hardware encoders must use VBR instead of CBR", mtkPlan.useCbr)
        val mtkProjected = ((mtkPlan.videoBitrateBps + mtkPlan.audioBitrateBps).toDouble() / 8.0) * 60.0
        assertTrue("Expected MediaTek VBR projected bytes ($mtkProjected) strictly under 20 MB", mtkProjected < 20_000_000.0)
    }

    @Test
    fun preferredSdrProfileLevelSelectsAvcHighAndHevcMain() {
        val avcProfile = Media3TurboEngine.resolvePreferredSdrProfileLevel(
            videoMime = "video/avc",
            highestAvcHighLevel = android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel52,
            highestHevcMainLevel = -1
        )
        assertEquals(
            android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh to
                android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel52,
            avcProfile
        )

        val hevcProfile = Media3TurboEngine.resolvePreferredSdrProfileLevel(
            videoMime = "video/hevc",
            highestAvcHighLevel = -1,
            highestHevcMainLevel = android.media.MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
        )
        assertEquals(
            android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain to
                android.media.MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51,
            hevcProfile
        )

        assertEquals(
            null,
            Media3TurboEngine.resolvePreferredSdrProfileLevel("video/avc", -1, -1)
        )
    }

    @Test
    fun targetSizeBitratePlanMaximizesUsableBudgetWhileStayingStrictlyBelowDecimalMb() {
        val probe60s = SourceTrackProbe(
            displayDims = 1920 to 1080,
            durationSec = 60.0,
            sourceTotalBitrateBps = 16_000_000,
            sourceAudioBitrateBps = 128_000,
            sourceAudioMime = "audio/mp4a-latm",
            sourceAudioChannels = 2,
            sourceAudioSampleRate = 48_000,
            sourceVideoFps = 30.0
        )
        val plan60s = Media3TurboEngine.computeTurboBitratePlan(
            media = sampleMedia(durationSec = 60.0, fps = 30.0),
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, audioBitrateInput = "128"),
            probe = probe60s,
            hwCaps = defaultVideoCaps(supportsCbr = true),
            aacCaps = defaultAudioCaps()
        )
        assertTrue(
            "Expected healthy CBR bitrate >= 2.35 Mbps on 60s->20MB (got ${plan60s.videoBitrateBps})",
            plan60s.videoBitrateBps >= 2_350_000
        )
        val projected60s = ((plan60s.videoBitrateBps + plan60s.audioBitrateBps).toDouble() / 8.0) * 60.0
        assertTrue("Expected projected bytes ($projected60s) strictly below 20,000,000", projected60s < 20_000_000.0)

        val vbrFallback = Media3TurboEngine.computeVbrFallbackBitrateBps(plan60s)
        assertTrue(
            "Expected gentle VBR fallback (~95% of CBR, got $vbrFallback vs ${plan60s.videoBitrateBps})",
            vbrFallback in ((plan60s.videoBitrateBps * 0.94).toInt())..((plan60s.videoBitrateBps * 0.96).toInt())
        )
    }

    @Test
    fun extractorTenBitVerificationRequiresExplicitHevcProfileAndFallsBackWhenHdrLacksProfile() {
        // Explicit HEVC Main10 / Main10HDR10 / Main10HDR10Plus -> true
        val main10Fmt = android.media.MediaFormat.createVideoFormat("video/hevc", 1920, 1080).apply {
            setInteger(
                android.media.MediaFormat.KEY_PROFILE,
                android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            )
        }
        assertEquals(true, Media3TurboEngine.evaluateExtractorTenBitFormat(main10Fmt))

        val main10Hdr10Fmt = android.media.MediaFormat.createVideoFormat("video/hevc", 1920, 1080).apply {
            setInteger(
                android.media.MediaFormat.KEY_PROFILE,
                android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
            )
        }
        assertEquals(true, Media3TurboEngine.evaluateExtractorTenBitFormat(main10Hdr10Fmt))

        val main10Hdr10PlusFmt = android.media.MediaFormat.createVideoFormat("video/hevc", 1920, 1080).apply {
            setInteger(
                android.media.MediaFormat.KEY_PROFILE,
                android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
            )
        }
        assertEquals(true, Media3TurboEngine.evaluateExtractorTenBitFormat(main10Hdr10PlusFmt))

        // Explicit HEVC Main (8-bit) -> false
        val main8Fmt = android.media.MediaFormat.createVideoFormat("video/hevc", 1920, 1080).apply {
            setInteger(
                android.media.MediaFormat.KEY_PROFILE,
                android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
            )
        }
        assertEquals(false, Media3TurboEngine.evaluateExtractorTenBitFormat(main8Fmt))

        // Missing KEY_PROFILE with HDR color tags (BT.2020 + ST2084 / HLG) must return null (NOT true!)
        // so verifyTenBitSatisfied falls back to FfmpegEngine.probeEncodedOutput() for real pix_fmt/profile check.
        val hdrNoProfileFmt = android.media.MediaFormat.createVideoFormat("video/hevc", 3840, 2160).apply {
            setInteger(
                android.media.MediaFormat.KEY_COLOR_STANDARD,
                android.media.MediaFormat.COLOR_STANDARD_BT2020
            )
            setInteger(
                android.media.MediaFormat.KEY_COLOR_TRANSFER,
                android.media.MediaFormat.COLOR_TRANSFER_ST2084
            )
        }
        assertTrue(DirectTranscodeMath.isMediaFormatHdr(hdrNoProfileFmt))
        assertEquals(null, Media3TurboEngine.evaluateExtractorTenBitFormat(hdrNoProfileFmt))

        val hlgNoProfileFmt = android.media.MediaFormat.createVideoFormat("video/hevc", 3840, 2160).apply {
            setInteger(
                android.media.MediaFormat.KEY_COLOR_TRANSFER,
                android.media.MediaFormat.COLOR_TRANSFER_HLG
            )
        }
        assertTrue(DirectTranscodeMath.isMediaFormatHdr(hlgNoProfileFmt))
        assertEquals(null, Media3TurboEngine.evaluateExtractorTenBitFormat(hlgNoProfileFmt))

        // Missing KEY_PROFILE on SDR BT.709 HEVC or audio track -> null
        val sdrNoProfileFmt = android.media.MediaFormat.createVideoFormat("video/hevc", 1920, 1080).apply {
            setInteger(
                android.media.MediaFormat.KEY_COLOR_STANDARD,
                android.media.MediaFormat.COLOR_STANDARD_BT709
            )
        }
        assertEquals(null, Media3TurboEngine.evaluateExtractorTenBitFormat(sdrNoProfileFmt))

        val audioFmt = android.media.MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 2)
        assertEquals(null, Media3TurboEngine.evaluateExtractorTenBitFormat(audioFmt))
    }

    @Test
    fun tenBitNonHdrPrefersDirectOnApi33PlusWhileExplicitHdrAndHardsubKeepMedia3First() {
        // 10-bit non-explicit-HDR (10-bit SDR / 4K BT.2020-primaries SDR) on API 33+ with ABGR2101010 -> Direct FIRST
        assertTrue(
            Media3TurboEngine.shouldPreferDirectForTenBit(
                wants10BitHevc = true,
                sourceHasExplicitHdrTransfer = false,
                hasHardsubOverlay = false,
                supportsAbgr2101010 = true,
                sdkInt = 33
            )
        )
        // Explicit HDR10 (PQ) / HLG -> keep Media3 Transformer FIRST
        assertFalse(
            Media3TurboEngine.shouldPreferDirectForTenBit(
                wants10BitHevc = true,
                sourceHasExplicitHdrTransfer = true,
                hasHardsubOverlay = false,
                supportsAbgr2101010 = true,
                sdkInt = 35
            )
        )
        // Hardsub overlay -> keep Media3 Transformer FIRST so GPU subtitle overlay runs
        assertFalse(
            Media3TurboEngine.shouldPreferDirectForTenBit(
                wants10BitHevc = true,
                sourceHasExplicitHdrTransfer = false,
                hasHardsubOverlay = true,
                supportsAbgr2101010 = true,
                sdkInt = 35
            )
        )
        // Missing ABGR2101010 or API < 33 or 8-bit target -> keep Media3 Transformer FIRST
        assertFalse(
            Media3TurboEngine.shouldPreferDirectForTenBit(
                wants10BitHevc = true,
                sourceHasExplicitHdrTransfer = false,
                hasHardsubOverlay = false,
                supportsAbgr2101010 = false,
                sdkInt = 35
            )
        )
        assertFalse(
            Media3TurboEngine.shouldPreferDirectForTenBit(
                wants10BitHevc = true,
                sourceHasExplicitHdrTransfer = false,
                hasHardsubOverlay = false,
                supportsAbgr2101010 = true,
                sdkInt = 32
            )
        )
        assertFalse(
            Media3TurboEngine.shouldPreferDirectForTenBit(
                wants10BitHevc = false,
                sourceHasExplicitHdrTransfer = false,
                hasHardsubOverlay = false,
                supportsAbgr2101010 = true,
                sdkInt = 35
            )
        )
    }

    @Test
    fun deepColorProbeParsersDecodeFrameZeroSeiAndAndroidExtendedStandards() {
        // 1) Frame-0 JSON with HLG SEI transfer + Mastering Display + MaxCLL
        val hlgFrameJson = """
            {
              "frames": [
                {
                  "color_space": "bt2020nc",
                  "color_primaries": "bt2020",
                  "color_transfer": "arib-std-b67",
                  "color_range": "tv",
                  "side_data_list": [
                    {
                      "side_data_type": "Content light level metadata",
                      "max_content": 1000,
                      "max_average": 400
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val parsedHlg = FfmpegEngine.parseFrameZeroColorJson(hlgFrameJson)!!
        assertEquals("bt2020", parsedHlg.colorPrimaries)
        assertEquals("arib-std-b67", parsedHlg.colorTransfer)
        assertEquals("bt2020nc", parsedHlg.colorSpace)
        assertEquals("tv", parsedHlg.colorRange)
        assertEquals("1000,400", parsedHlg.hdrMaxCll)

        // 2) Frame-0 JSON with unknown top-level tags + Dolby Vision Profile 8.1 BL compat = 1
        val doviFrameJson = """
            {
              "frames": [
                {
                  "color_space": "unknown",
                  "color_primaries": "unknown",
                  "color_transfer": "unknown",
                  "color_range": "unknown",
                  "side_data_list": [
                    {
                      "side_data_type": "DOVI configuration record",
                      "dv_profile": 8,
                      "dv_bl_signal_compatibility_id": 1
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val parsedDovi = FfmpegEngine.parseFrameZeroColorJson(doviFrameJson)!!
        assertEquals("bt2020", parsedDovi.colorPrimaries)
        assertEquals("smpte2084", parsedDovi.colorTransfer)
        assertEquals("bt2020nc", parsedDovi.colorSpace)
        assertEquals("tv", parsedDovi.colorRange)

        // 3) Android MediaExtractor extended standard 0x10007 (PrimariesUnspecified + MatrixBT709) -> only space=bt709 + range=tv
        val mapped0x10007 = FfmpegEngine.mapAndroidColorMetadataToFfmpeg(
            colorStandard = 0x10007,
            colorTransfer = null,
            colorRange = android.media.MediaFormat.COLOR_RANGE_LIMITED
        )!!
        assertEquals(null, mapped0x10007.colorPrimaries)
        assertEquals(null, mapped0x10007.colorTransfer)
        assertEquals("bt709", mapped0x10007.colorSpace)
        assertEquals("tv", mapped0x10007.colorRange)

        // 4) Android extended 0x1000D (PrimariesBT2020 + MatrixBT709) -> prim=bt2020, space=bt709
        val mapped0x1000D = FfmpegEngine.mapAndroidColorMetadataToFfmpeg(
            colorStandard = 0x1000D,
            colorTransfer = android.media.MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
            colorRange = android.media.MediaFormat.COLOR_RANGE_LIMITED
        )!!
        assertEquals("bt2020", mapped0x1000D.colorPrimaries)
        assertEquals("bt709", mapped0x1000D.colorTransfer)
        assertEquals("bt709", mapped0x1000D.colorSpace)
        assertEquals("tv", mapped0x1000D.colorRange)
    }

    @Test
    fun hevcCsdParserAndExtractorDetectTenBitAndEightBitWithoutJni() {
        // 1) ISO/IEC 14496-15 hvcC (10-bit Main 10: version=1, general_profile_idc=2, bitDepthLumaMinus8=2)
        val hvcc10Bit = ByteArray(23).apply {
            this[0] = 1
            this[1] = 0x02 // general_profile_idc = 2 (Main 10)
            this[17] = (0xF8 or 2).toByte() // bit_depth_luma_minus8 = 2 -> 10-bit
            this[18] = (0xF8 or 2).toByte()
        }
        assertEquals(true, Media3TurboEngine.parseHevcCsdIsTenBit(hvcc10Bit))
        val fmtHvcc10 = android.media.MediaFormat.createVideoFormat("video/hevc", 3840, 2160).apply {
            setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(hvcc10Bit))
        }
        assertEquals(true, Media3TurboEngine.evaluateExtractorTenBitFormat(fmtHvcc10))

        // 2) ISO/IEC 14496-15 hvcC (8-bit Main: version=1, general_profile_idc=1, bitDepthLumaMinus8=0)
        val hvcc8Bit = ByteArray(23).apply {
            this[0] = 1
            this[1] = 0x01 // general_profile_idc = 1 (Main)
            this[17] = 0xF8.toByte() // bit_depth_luma_minus8 = 0 -> 8-bit
            this[18] = 0xF8.toByte()
        }
        assertEquals(false, Media3TurboEngine.parseHevcCsdIsTenBit(hvcc8Bit))
        val fmtHvcc8 = android.media.MediaFormat.createVideoFormat("video/hevc", 3840, 2160).apply {
            setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(hvcc8Bit))
        }
        assertEquals(false, Media3TurboEngine.evaluateExtractorTenBitFormat(fmtHvcc8))

        // 3) Annex-B VPS (nal 32 = 0x40) + 10-bit SPS (nal 33 = 0x42, profile_idc=2) with 4-byte start codes
        val annexB10Bit = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0x0C, 0x01,
            0x00, 0x00, 0x00, 0x01, 0x42, 0x01, 0x01, 0x02, 0x20, 0x00
        )
        assertEquals(true, Media3TurboEngine.parseHevcCsdIsTenBit(annexB10Bit))
        val fmtAnnexB10 = android.media.MediaFormat.createVideoFormat("video/hevc", 3840, 2160).apply {
            setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(annexB10Bit))
        }
        assertEquals(true, Media3TurboEngine.evaluateExtractorTenBitFormat(fmtAnnexB10))

        // 4) Annex-B 8-bit SPS (nal 33 = 0x42, profile_idc=1) with 3-byte start code
        val annexB8Bit = byteArrayOf(0x00, 0x00, 0x01, 0x42, 0x01, 0x01, 0x01, 0x60)
        assertEquals(false, Media3TurboEngine.parseHevcCsdIsTenBit(annexB8Bit))
        val fmtAnnexB8 = android.media.MediaFormat.createVideoFormat("video/hevc", 1920, 1080).apply {
            setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(annexB8Bit))
        }
        assertEquals(false, Media3TurboEngine.evaluateExtractorTenBitFormat(fmtAnnexB8))

        // 5) Truncated / garbage CSD safely returns null
        assertEquals(null, Media3TurboEngine.parseHevcCsdIsTenBit(byteArrayOf()))
        assertEquals(null, Media3TurboEngine.parseHevcCsdIsTenBit(byteArrayOf(0x00, 0x00, 0x01, 0x44, 0x01)))
    }

    @Test
    fun tenBitRoutingPrefersDirectWhenMedia3CannotPreserveHdrAndGuardsFrameZeroDowngrade() {
        // Explicit PQ/HLG HDR where Media3 lacks HDR editing for this transfer -> Direct FIRST
        assertTrue(
            Media3TurboEngine.shouldPreferDirectForTenBit(
                wants10BitHevc = true,
                sourceHasExplicitHdrTransfer = true,
                hasHardsubOverlay = false,
                supportsAbgr2101010 = true,
                sdkInt = 35,
                media3SupportsSourceHdrEditing = false,
                probeHasExplicitHdrTransfer = true,
                isDolbyVision = false
            )
        )
        // Explicit HDR (e.g. VP9 in MKV/WebM) where Android MediaExtractor lacks KEY_COLOR_TRANSFER -> Direct FIRST
        assertTrue(
            Media3TurboEngine.shouldPreferDirectForTenBit(
                wants10BitHevc = true,
                sourceHasExplicitHdrTransfer = true,
                hasHardsubOverlay = false,
                supportsAbgr2101010 = true,
                sdkInt = 35,
                media3SupportsSourceHdrEditing = true,
                probeHasExplicitHdrTransfer = false,
                isDolbyVision = false
            )
        )
        // Explicit HDR supported by both MediaExtractor and Media3 HDR editing -> Media3 FIRST
        assertFalse(
            Media3TurboEngine.shouldPreferDirectForTenBit(
                wants10BitHevc = true,
                sourceHasExplicitHdrTransfer = true,
                hasHardsubOverlay = false,
                supportsAbgr2101010 = true,
                sdkInt = 35,
                media3SupportsSourceHdrEditing = true,
                probeHasExplicitHdrTransfer = true,
                isDolbyVision = false
            )
        )
        // Dolby Vision stays on Media3 FIRST even if Media3 PQ HDR editing flag is false
        assertFalse(
            Media3TurboEngine.shouldPreferDirectForTenBit(
                wants10BitHevc = true,
                sourceHasExplicitHdrTransfer = true,
                hasHardsubOverlay = false,
                supportsAbgr2101010 = true,
                sdkInt = 35,
                media3SupportsSourceHdrEditing = false,
                probeHasExplicitHdrTransfer = false,
                isDolbyVision = true
            )
        )

        // Per-transfer Media3 HDR editing check distinguishes PQ (Main10HDR10) from HLG (Main10)
        val hlgOnlyCaps = HardwareVideoEncoderCaps(
            codecName = "c2.qti.hevc.encoder",
            minBitrateBps = 100_000,
            maxBitrateBps = 60_000_000,
            supportsCbr = true,
            supportsVbr = true,
            supportsAvcHighLevel52 = false,
            supportsHevc10Bit = true,
            videoCapabilities = null,
            hdrCodecName = "c2.qti.hevc.encoder",
            supportsHdrEditing = true,
            supportsAbgr2101010 = true,
            highestHevc10Level = android.media.MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51,
            highestHevc10HdrLevel = -1,
            supportsPqHdrEditing = false,
            supportsHlgHdrEditing = true
        )
        assertFalse(hlgOnlyCaps.supportsMedia3HdrEditingForTransfer(DirectTranscodeMath.COLOR_TRANSFER_ST2084))
        assertTrue(hlgOnlyCaps.supportsMedia3HdrEditingForTransfer(DirectTranscodeMath.COLOR_TRANSFER_HLG))

        // Frame-0 TenBitGuardedVideoCodec aborts immediately on 8-bit SPS and passes on 10-bit SPS
        val sps8Bit = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x42, 0x01, 0x01, 0x01, 0x60)
        val sps10Bit = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x42, 0x01, 0x01, 0x02, 0x20)

        fun fakeCodec(csd: ByteArray): androidx.media3.transformer.Codec {
            val fmt = androidx.media3.common.Format.Builder()
                .setSampleMimeType(androidx.media3.common.MimeTypes.VIDEO_H265)
                .setInitializationData(listOf(csd))
                .build()
            return object : androidx.media3.transformer.Codec {
                override fun getConfigurationFormat() = fmt
                override fun getName() = "c2.test.hevc.encoder"
                override fun getInputSurface(): android.view.Surface = throw UnsupportedOperationException()
                override fun maybeDequeueInputBuffer(inputBuffer: androidx.media3.decoder.DecoderInputBuffer) = false
                override fun queueInputBuffer(inputBuffer: androidx.media3.decoder.DecoderInputBuffer) {}
                override fun signalEndOfInputStream() {}
                override fun getInputFormat() = fmt
                override fun getOutputFormat() = fmt
                override fun getOutputBuffer(): java.nio.ByteBuffer? = null
                override fun getOutputBufferInfo(): android.media.MediaCodec.BufferInfo? = null
                override fun releaseOutputBuffer(render: Boolean) {}
                override fun releaseOutputBuffer(renderPresentationTimeUs: Long) {}
                override fun isEnded() = false
                override fun release() {}
            }
        }

        var downgraded8 = false
        val guard8 = Media3TurboEngine.TenBitGuardedVideoCodec(fakeCodec(sps8Bit)) { downgraded8 = true }
        var threw8 = false
        try {
            guard8.outputFormat
        } catch (_: androidx.media3.transformer.ExportException) {
            threw8 = true
        }
        assertTrue("8-bit HEVC Frame-0 output must abort immediately", threw8)
        assertTrue("Frame-0 downgrade callback must fire on 8-bit SPS", downgraded8)

        var downgraded10 = false
        val guard10 = Media3TurboEngine.TenBitGuardedVideoCodec(fakeCodec(sps10Bit)) { downgraded10 = true }
        assertTrue(guard10.outputFormat != null)
        assertFalse("10-bit HEVC Frame-0 output must not trigger downgrade", downgraded10)
    }

    @Test
    fun eightBitH264AndHevc8RouteHdrAndWideGamutToDirectGlslWhilePreservingHardsubDvAndTenBit() {
        // 1) 8-bit H.264 and 8-bit H.265 (hevc8) -> Direct Tier 1 for PQ, HLG, and 4K wide-gamut BT.2020 SDR
        for (mode in listOf(
            ShaderColorMode.HDR_PQ_TO_SDR_BT2390,
            ShaderColorMode.HDR_HLG_TO_SDR_BT2390,
            ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709
        )) {
            assertTrue(
                "8-bit target with $mode must prefer Direct GLSL Tier 1",
                Media3TurboEngine.shouldPreferDirectForEightBitColorMapping(
                    wants10BitHevc = false,
                    shaderColorMode = mode,
                    hasHardsubOverlay = false,
                    isDolbyVision = false
                )
            )
            // Hardsub must stay on Media3 FIRST so GPU subtitle overlay runs
            assertFalse(
                Media3TurboEngine.shouldPreferDirectForEightBitColorMapping(
                    wants10BitHevc = false,
                    shaderColorMode = mode,
                    hasHardsubOverlay = true,
                    isDolbyVision = false
                )
            )
            // Dolby Vision must stay on Media3 FIRST
            assertFalse(
                Media3TurboEngine.shouldPreferDirectForEightBitColorMapping(
                    wants10BitHevc = false,
                    shaderColorMode = mode,
                    hasHardsubOverlay = false,
                    isDolbyVision = true
                )
            )
            // 10-bit HEVC never enters the 8-bit GLSL mapping branch
            assertFalse(
                Media3TurboEngine.shouldPreferDirectForEightBitColorMapping(
                    wants10BitHevc = true,
                    shaderColorMode = mode,
                    hasHardsubOverlay = false,
                    isDolbyVision = false
                )
            )
        }

        // Normal 8-bit SDR (PASSTHROUGH) stays on existing Media3 Tier 1 (0% overhead)
        assertFalse(
            Media3TurboEngine.shouldPreferDirectForEightBitColorMapping(
                wants10BitHevc = false,
                shaderColorMode = ShaderColorMode.PASSTHROUGH,
                hasHardsubOverlay = false,
                isDolbyVision = false
            )
        )

        // 2) Media3 fallback hdrMode:
        //    - 10-bit HEVC ALWAYS keeps HDR_MODE_KEEP_HDR
        assertEquals(
            androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR,
            Media3TurboEngine.resolveMedia3HdrMode(
                wants10BitHevc = true,
                isOptimizedAttempt = true,
                isDolbyVision = false,
                sdkInt = 35
            )
        )
        assertEquals(
            androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR,
            Media3TurboEngine.resolveMedia3HdrMode(
                wants10BitHevc = true,
                isOptimizedAttempt = false,
                isDolbyVision = true,
                sdkInt = 35
            )
        )
        //    - Non-DV 8-bit (H.264 & hevc8) uses deterministic OPEN_GL tone-mapping across all tiers & API levels
        assertEquals(
            androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            Media3TurboEngine.resolveMedia3HdrMode(
                wants10BitHevc = false,
                isOptimizedAttempt = true,
                isDolbyVision = false,
                sdkInt = 35
            )
        )
        assertEquals(
            androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            Media3TurboEngine.resolveMedia3HdrMode(
                wants10BitHevc = false,
                isOptimizedAttempt = false,
                isDolbyVision = false,
                sdkInt = 30
            )
        )
        //    - Dolby Vision 8-bit Tier 1 on API 31+ keeps MEDIACODEC (for hardware DV RPU), Tier 3 uses OPEN_GL
        assertEquals(
            androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC,
            Media3TurboEngine.resolveMedia3HdrMode(
                wants10BitHevc = false,
                isOptimizedAttempt = true,
                isDolbyVision = true,
                sdkInt = 35
            )
        )
        assertEquals(
            androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            Media3TurboEngine.resolveMedia3HdrMode(
                wants10BitHevc = false,
                isOptimizedAttempt = false,
                isDolbyVision = true,
                sdkInt = 35
            )
        )
    }
}



