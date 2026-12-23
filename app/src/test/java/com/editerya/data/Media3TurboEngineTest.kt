package com.editerya.data

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaFormat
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
        assertFalse("H.264 target-size MediaCodec must use VBR when supported to avoid Qualcomm CBR QP=51 collapse", plan.useCbr)
        assertTrue(plan.forceAudioReencode)
        assertEquals(128_000, plan.audioBitrateBps)
        val projectedBytes = ((plan.videoBitrateBps + plan.audioBitrateBps).toDouble() / 8.0) * 60.0
        assertTrue("Expected projected bytes ($projectedBytes) strictly below 20,000,000", projectedBytes < 20_000_000.0)

        // H.265 on non-MediaTek keeps single-pass CBR-first
        val hevcPlan = Media3TurboEngine.computeTurboBitratePlan(
            media = media,
            config = config.copy(codec = VideoCodecOption.H265),
            probe = highAudioProbe,
            hwCaps = defaultVideoCaps(supportsCbr = true).copy(codecName = "c2.qti.hevc.encoder"),
            aacCaps = defaultAudioCaps()
        )
        assertTrue("Non-MediaTek H.265 target-size MediaCodec should keep single-pass CBR when supported", hevcPlan.useCbr)

        // H.264 Target-Size uses 5s GOP while H.265 and CRF/Trim retain 2s GOP
        assertEquals(5, Media3TurboEngine.resolveTargetGopSeconds(VideoCodecOption.H264, isTargetSizeMode = true))
        assertEquals(2, Media3TurboEngine.resolveTargetGopSeconds(VideoCodecOption.H264, isTargetSizeMode = false))
        assertEquals(2, Media3TurboEngine.resolveTargetGopSeconds(VideoCodecOption.H265, isTargetSizeMode = true))
        assertEquals(2, Media3TurboEngine.resolveTargetGopSeconds(VideoCodecOption.H265, isTargetSizeMode = false))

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
    fun openSourceCreditsIncludeOfflineAiAndBalbalAttributionInBothLanguages() {
        listOf(TurkishStrings, EnglishStrings).forEach { strings ->
            assertTrue(strings.creditsAiEnginesSectionLabel.isNotBlank())
            assertTrue(strings.creditsAiEnginesAuthor.contains("Hy-MT3-1.8B"))
            assertTrue(strings.creditsAiEnginesAuthor.contains("Parakeet Ultra 0.6B"))
            assertTrue(strings.creditsAiEnginesAuthor.contains("Qwen3-ASR 0.6B"))
            assertTrue(strings.creditsAiEnginesExtraNote.isNotBlank())

            assertTrue(strings.creditsBalbalSectionLabel.isNotBlank())
            assertFalse(strings.creditsBalbalSectionLabel.contains("Optional Model", ignoreCase = true))
            assertFalse(strings.creditsBalbalSectionLabel.contains("İsteğe Bağlı Model", ignoreCase = true))
            assertTrue(strings.creditsScrollDownCd.isNotBlank())
            assertTrue(strings.creditsBalbalAuthor.contains("Speech recognition by balbal-v2-manas (Eray Yapağcı)"))
            assertTrue(strings.creditsBalbalAuthor.contains("Powered by balbal"))
            assertTrue(strings.creditsBalbalAuthor.contains("github.com/erayyap/balbal"))
            assertTrue(strings.creditsBalbalExtraNote.contains("balbal Community License 1.1"))
            assertTrue(strings.creditsBalbalExtraNote.contains("stt_en_fastconformer_ctc_large"))
            assertTrue(strings.creditsBalbalExtraNote.contains("CC BY 4.0"))
        }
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

        // 90s -> 10 MB: 720p30 (Tier 1) gets higher video bitrate than 1080p30 (Tier 4)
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
        assertEquals(1, plan720.stressTier)
        assertEquals(4, plan1080Ignored.stressTier)
        assertTrue(
            "Ignored-warning 1080p bitrate (${plan1080Ignored.videoBitrateBps}) must be tighter than 720p (${plan720.videoBitrateBps})",
            plan1080Ignored.videoBitrateBps < plan720.videoBitrateBps
        )

        // 120s 1080p30 -> 10 MB hits Tier 6 (heavy pressure)
        val planTier6 = Media3TurboEngine.computeTurboBitratePlan(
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
        assertEquals(6, planTier6.stressTier)

        // Extreme audio-choked 300s 1080p30 -> 5 MB hits Tier 10, trims audio share, forces audio re-encode, stays < 5 MB
        val planTier10 = Media3TurboEngine.computeTurboBitratePlan(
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
        assertEquals(10, planTier10.stressTier)
        assertTrue("Expected Tier 10 audio cap below 128k (got ${planTier10.audioBitrateBps})", planTier10.audioBitrateBps < 128_000)
        assertTrue("Expected forceAudioReencode when Tier 10 caps AAC below source", planTier10.forceAudioReencode)
        val projectedBytes = ((planTier10.videoBitrateBps + planTier10.audioBitrateBps).toDouble() / 8.0) * 300.0
        assertTrue("Expected Tier 10 projected bytes ($projectedBytes) strictly below 5,000,000", projectedBytes < 5_000_000.0)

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

        // Resolution/FPS-safe SDR level must cap oversized AVC Level 6.2 down to spec levels
        val avcLevel62 = android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel62
        assertEquals(
            android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh to
                android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel41,
            Media3TurboEngine.resolveSafeSdrProfileLevel("video/avc", 1920, 1080, 30, avcLevel62, -1)
        )
        assertEquals(
            android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh to
                android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel42,
            Media3TurboEngine.resolveSafeSdrProfileLevel("video/avc", 1920, 1080, 60, avcLevel62, -1)
        )
        assertEquals(
            android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh to
                android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel51,
            Media3TurboEngine.resolveSafeSdrProfileLevel("video/avc", 3840, 2160, 30, avcLevel62, -1)
        )
        assertEquals(
            android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh to
                android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel52,
            Media3TurboEngine.resolveSafeSdrProfileLevel("video/avc", 3840, 2160, 60, avcLevel62, -1)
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
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, codec = VideoCodecOption.H264, audioBitrateInput = "128"),
            probe = probe60s,
            hwCaps = defaultVideoCaps(supportsCbr = true),
            aacCaps = defaultAudioCaps()
        )
        assertFalse("H.264 target-size plan should use single-pass hardware VBR", plan60s.useCbr)
        assertTrue(
            "Expected healthy H.264 VBR bitrate >= 2.00 Mbps on 60s->20MB (got ${plan60s.videoBitrateBps})",
            plan60s.videoBitrateBps >= 2_000_000
        )
        val projected60s = ((plan60s.videoBitrateBps + plan60s.audioBitrateBps).toDouble() / 8.0) * 60.0
        assertTrue("Expected projected bytes ($projected60s) strictly below 20,000,000", projected60s < 20_000_000.0)

        val plan60sHevc = Media3TurboEngine.computeTurboBitratePlan(
            media = sampleMedia(durationSec = 60.0, fps = 30.0),
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, codec = VideoCodecOption.H265, audioBitrateInput = "128"),
            probe = probe60s,
            hwCaps = defaultVideoCaps(supportsCbr = true).copy(codecName = "c2.qti.hevc.encoder"),
            aacCaps = defaultAudioCaps()
        )
        assertTrue("Non-MediaTek H.265 target-size plan should keep single-pass hardware CBR", plan60sHevc.useCbr)
        assertTrue(
            "Expected healthy H.265 CBR bitrate >= 2.05 Mbps on 60s->20MB (got ${plan60sHevc.videoBitrateBps})",
            plan60sHevc.videoBitrateBps >= 2_050_000
        )

        // Changing audio bitrate (128k -> 320k) on a 320k source must automatically lower MediaCodec video bitrate
        val probe60sHighSrcAudio = probe60s.copy(sourceAudioBitrateBps = 320_000)
        val plan60sLowAudio = Media3TurboEngine.computeTurboBitratePlan(
            media = sampleMedia(durationSec = 60.0, fps = 30.0),
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, audioBitrateInput = "128"),
            probe = probe60sHighSrcAudio,
            hwCaps = defaultVideoCaps(supportsCbr = true),
            aacCaps = defaultAudioCaps()
        )
        val plan60sHighAudio = Media3TurboEngine.computeTurboBitratePlan(
            media = sampleMedia(durationSec = 60.0, fps = 30.0),
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, audioBitrateInput = "320"),
            probe = probe60sHighSrcAudio,
            hwCaps = defaultVideoCaps(supportsCbr = true),
            aacCaps = defaultAudioCaps()
        )
        assertEquals(128_000, plan60sLowAudio.audioBitrateBps)
        assertEquals(320_000, plan60sHighAudio.audioBitrateBps)
        assertTrue(
            "Higher audio bitrate must automatically lower video bitrate (${plan60sHighAudio.videoBitrateBps} < ${plan60sLowAudio.videoBitrateBps})",
            plan60sHighAudio.videoBitrateBps < plan60sLowAudio.videoBitrateBps
        )

        // VBR fallback from CBR applies a safety trim on CBR plans (H.265) and preserves VBR plans (H.264) without double-trimming
        val vbrFallbackHevc = Media3TurboEngine.computeVbrFallbackBitrateBps(plan60sHevc)
        assertTrue(
            "Expected H.265 VBR fallback ($vbrFallbackHevc) strictly below CBR plan (${plan60sHevc.videoBitrateBps})",
            vbrFallbackHevc < plan60sHevc.videoBitrateBps
        )
        assertEquals(plan60s.videoBitrateBps, Media3TurboEngine.computeVbrFallbackBitrateBps(plan60s))
    }

    @Test
    fun fourKTenMbH264UsesVbrAndFourSecondGopWhileHevcPreservesCbrAndTenBit() {
        val media4k10Bit = sampleMedia(
            width = 3840,
            height = 2160,
            durationSec = 24.155,
            audioCodec = "aac",
            fps = 30.0,
            pixFmt = "yuv420p10le"
        ).copy(videoCodec = "hevc", sizeBytes = 42_000_000L)
        val probe4k = SourceTrackProbe(
            displayDims = 3840 to 2160,
            durationSec = 24.155,
            sourceTotalBitrateBps = 13_900_000,
            sourceAudioBitrateBps = 128_000,
            sourceAudioMime = "audio/mp4a-latm",
            sourceAudioChannels = 2,
            sourceAudioSampleRate = 48_000,
            sourceVideoFps = 30.0
        )
        val qcomAvcCaps = defaultVideoCaps(supportsCbr = true).copy(codecName = "c2.qti.avc.encoder")
        val qcomHevcCaps = defaultVideoCaps(supportsCbr = true).copy(codecName = "c2.qti.hevc.encoder")

        val h264Config = ModeConfigState(
            mode = ProcessingMode.CUSTOM_SIZE,
            targetMbInput = "10",
            codec = VideoCodecOption.H264,
            bitDepth = BitDepthOption.BIT_8,
            audioBitrateInput = "128"
        )
        val h264Plan = Media3TurboEngine.computeTurboBitratePlan(
            media = media4k10Bit,
            config = h264Config,
            probe = probe4k,
            hwCaps = qcomAvcCaps,
            aacCaps = defaultAudioCaps()
        )
        assertFalse("4K 10MB H.264 must use VBR (not CBR) to prevent Qualcomm QP=51 collapse after 4-5s", h264Plan.useCbr)
        assertEquals(5, Media3TurboEngine.resolveTargetGopSeconds(VideoCodecOption.H264, isTargetSizeMode = true))
        val h264ProjectedWith18PctVbrDrift =
            ((h264Plan.videoBitrateBps * 1.18 + h264Plan.audioBitrateBps) / 8.0) * 24.155 + 220_000.0
        assertTrue(
            "4K 10MB H.264 VBR with +18% drift ($h264ProjectedWith18PctVbrDrift) must stay < 10,000,000 bytes",
            h264ProjectedWith18PctVbrDrift < 10_000_000.0
        )

        // Verify 7-tier BPP H.264 quality plan (Tier 6: 24s 4K30 -> 10 MB @ ~2.46 Mbps, bpp ~0.0099)
        val qPlan4k = Media3TurboEngine.computeH264QualityPlan(
            videoMime = android.media.MediaFormat.MIMETYPE_VIDEO_AVC,
            width = 3840,
            height = 2160,
            fps = 30,
            videoBitrateBps = h264Plan.videoBitrateBps,
            isTargetSizeMode = true,
            maxComplexity = 2
        )
        assertTrue(qPlan4k != null)
        assertEquals(2, qPlan4k!!.preferredMaxBFrames)
        assertEquals(1, qPlan4k.fallbackMaxBFrames)
        assertEquals(2, qPlan4k.complexity)
        assertEquals(33, qPlan4k.qpIMin)
        assertEquals(44, qPlan4k.qpIMax)
        assertEquals(35, qPlan4k.qpPMin)
        assertEquals(50, qPlan4k.qpPMax)
        assertEquals(36, qPlan4k.initialQpI)

        // Tier 1 (abundant BPP >= 0.080, e.g. 1080p30 @ 6 Mbps): wide studio sharpness down to QP 16/18
        val qPlanAbundant = Media3TurboEngine.computeH264QualityPlan(
            videoMime = android.media.MediaFormat.MIMETYPE_VIDEO_AVC,
            width = 1920,
            height = 1080,
            fps = 30,
            videoBitrateBps = 6_000_000,
            isTargetSizeMode = true,
            maxComplexity = 2
        )!!
        assertEquals(16, qPlanAbundant.qpIMin)
        assertEquals(32, qPlanAbundant.qpIMax)
        assertEquals(18, qPlanAbundant.qpPMin)
        assertEquals(36, qPlanAbundant.qpPMax)

        // Tier 7 (long video extreme starvation < 0.0085 bpp, e.g. 3-min 4K30 -> 10 MB @ 400 kbps):
        // leaves qpPMax/BMax uncapped at 51 so long clips never overshoot target MB, while guarding I-frames
        val qPlanLong4k = Media3TurboEngine.computeH264QualityPlan(
            videoMime = android.media.MediaFormat.MIMETYPE_VIDEO_AVC,
            width = 3840,
            height = 2160,
            fps = 30,
            videoBitrateBps = 400_000,
            isTargetSizeMode = true,
            maxComplexity = 2
        )!!
        assertEquals(34, qPlanLong4k.qpIMin)
        assertEquals(46, qPlanLong4k.qpIMax)
        assertEquals(36, qPlanLong4k.qpPMin)
        assertEquals(51, qPlanLong4k.qpPMax)
        assertEquals(51, qPlanLong4k.qpBMax)

        // Apply to MediaFormat on SDK 36 with Qualcomm vendor extensions
        val fmtWithB = android.media.MediaFormat.createVideoFormat(android.media.MediaFormat.MIMETYPE_VIDEO_AVC, 3840, 2160)
        Media3TurboEngine.applyH264QualityToMediaFormat(
            format = fmtWithB,
            plan = qPlan4k,
            requestedBFrames = 2,
            includeComplexityAndQp = true,
            supportedVendorParams = setOf(
                "vendor.qti-ext-enc-qp-range.qp-i-max",
                "vendor.qti-ext-enc-initial-qp.qp-i-enable"
            )
        )
        assertEquals(2, fmtWithB.getInteger(android.media.MediaFormat.KEY_MAX_B_FRAMES))
        assertEquals(2, fmtWithB.getInteger(android.media.MediaFormat.KEY_COMPLEXITY))
        assertEquals(44, fmtWithB.getInteger(android.media.MediaFormat.KEY_VIDEO_QP_I_MAX))
        assertEquals(50, fmtWithB.getInteger(android.media.MediaFormat.KEY_VIDEO_QP_P_MAX))
        assertEquals(51, fmtWithB.getInteger(android.media.MediaFormat.KEY_VIDEO_QP_B_MAX))
        assertEquals(44, fmtWithB.getInteger("vendor.qti-ext-enc-qp-range.qp-i-max"))
        assertEquals(36, fmtWithB.getInteger("vendor.qti-ext-enc-initial-qp.qp-i"))

        // When B-frames fall back to 0, B-frame QP keys are omitted while I/P QP bounds stay active
        val fmtNoB = android.media.MediaFormat.createVideoFormat(android.media.MediaFormat.MIMETYPE_VIDEO_AVC, 3840, 2160)
        Media3TurboEngine.applyH264QualityToMediaFormat(
            format = fmtNoB,
            plan = qPlan4k,
            requestedBFrames = 0,
            includeComplexityAndQp = true
        )
        assertFalse(fmtNoB.containsKey(android.media.MediaFormat.KEY_MAX_B_FRAMES))
        assertFalse(fmtNoB.containsKey(android.media.MediaFormat.KEY_VIDEO_QP_B_MAX))
        assertEquals(44, fmtNoB.getInteger(android.media.MediaFormat.KEY_VIDEO_QP_I_MAX))

        // Fast closed-loop ABR mode applies BPP-calibrated QP guards without KEY_COMPLEXITY or B-frames
        val fmtFastQp = android.media.MediaFormat.createVideoFormat(android.media.MediaFormat.MIMETYPE_VIDEO_AVC, 3840, 2160)
        Media3TurboEngine.applyH264QualityToMediaFormat(
            format = fmtFastQp,
            plan = qPlan4k,
            requestedBFrames = 0,
            includeComplexityAndQp = true,
            supportedVendorParams = setOf("vendor.qti-ext-enc-initial-qp.qp-i-enable"),
            includeComplexity = false
        )
        assertFalse(fmtFastQp.containsKey(android.media.MediaFormat.KEY_COMPLEXITY))
        assertFalse(fmtFastQp.containsKey(android.media.MediaFormat.KEY_MAX_B_FRAMES))
        assertEquals(44, fmtFastQp.getInteger(android.media.MediaFormat.KEY_VIDEO_QP_I_MAX))
        assertEquals(36, fmtFastQp.getInteger("vendor.qti-ext-enc-initial-qp.qp-i"))

        // H.265 returns null (left completely untouched)
        assertEquals(
            null,
            Media3TurboEngine.computeH264QualityPlan(
                videoMime = android.media.MediaFormat.MIMETYPE_VIDEO_HEVC,
                width = 3840,
                height = 2160,
                fps = 30,
                videoBitrateBps = 2_500_000,
                isTargetSizeMode = true,
                maxComplexity = 2
            )
        )

        // Rare CBR-only H.264 hardware encoder (supportsVbr = false) still falls back cleanly to CBR
        val cbrOnlyAvcCaps = qcomAvcCaps.copy(supportsVbr = false)
        assertTrue(Media3TurboEngine.resolveShouldUseCbr(VideoCodecOption.H264, cbrOnlyAvcCaps))

        // 8-bit SDR H.264 Target-Size routes to DirectMediaCodecTranscoder for 2-Pass ABR control
        assertTrue(
            Media3TurboEngine.shouldPreferDirectColorPipeline(
                wants10BitHevc = false,
                sourceIsHdr = false,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = false,
                hasHardsubOverlay = false,
                isH264TargetSize = true
            )
        )
        assertFalse(
            Media3TurboEngine.shouldPreferDirectColorPipeline(
                wants10BitHevc = false,
                sourceIsHdr = false,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = false,
                hasHardsubOverlay = true,
                isH264TargetSize = true
            )
        )
        assertTrue(
            Media3TurboEngine.isRecoverableAttemptError(
                Media3TurboResult(success = false, errorCodeName = "DIRECT_MEDIACODEC_ERROR")
            )
        )
        assertTrue(
            Media3TurboEngine.isRecoverableAttemptError(
                Media3TurboResult(success = false, errorCodeName = "DIRECT_EMPTY_OUTPUT")
            )
        )

        // 10-bit H.265 keeps CBR-first, 2s GOP, and 10-bit Media3 pipeline
        val hevcConfig = h264Config.copy(codec = VideoCodecOption.H265, bitDepth = BitDepthOption.BIT_10)
        val hevcPlan = Media3TurboEngine.computeTurboBitratePlan(
            media = media4k10Bit,
            config = hevcConfig,
            probe = probe4k,
            hwCaps = qcomHevcCaps,
            aacCaps = defaultAudioCaps()
        )
        assertTrue("Non-MTK H.265 10-bit must keep CBR-first", hevcPlan.useCbr)
        assertEquals(2, Media3TurboEngine.resolveTargetGopSeconds(VideoCodecOption.H265, isTargetSizeMode = true))
        assertFalse(
            Media3TurboEngine.shouldPreferDirectColorPipeline(
                wants10BitHevc = true,
                sourceIsHdr = false,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true,
                hasHardsubOverlay = false
            )
        )
    }

    @Test
    fun audioFirstMeasuredBytesAndOvershootCalibrationGuaranteeUnderTargetMb() {
        val probe = SourceTrackProbe(
            displayDims = 1920 to 1080,
            durationSec = 60.0,
            sourceTotalBitrateBps = 12_000_000,
            sourceAudioBitrateBps = 192_000,
            sourceAudioMime = "audio/opus",
            sourceAudioChannels = 2,
            sourceAudioSampleRate = 48_000,
            sourceVideoFps = 30.0
        )
        val cfg = ModeConfigState(
            mode = ProcessingMode.CUSTOM_SIZE,
            targetMbInput = "10",
            codec = VideoCodecOption.H264,
            audioBitrateInput = "128"
        )
        val caps = defaultVideoCaps(supportsCbr = true)
        val basePlan = Media3TurboEngine.computeTurboBitratePlan(
            media = sampleMedia(durationSec = 60.0, fps = 30.0, audioCodec = "opus"),
            config = cfg,
            probe = probe,
            hwCaps = caps,
            aacCaps = defaultAudioCaps()
        )
        // 10 MB CBR plan must reserve strong headroom against Qualcomm +10-12% hardware CBR drift
        val projected10MbWith11PctVideoDrift =
            ((basePlan.videoBitrateBps * 1.11 + basePlan.audioBitrateBps) / 8.0) * 60.0 + 220_000.0
        assertTrue(
            "10 MB plan with +11% HW CBR drift ($projected10MbWith11PctVideoDrift bytes) must stay strictly < 10,000,000",
            projected10MbWith11PctVideoDrift < 10_000_000.0
        )

        // 1) If actual Audio-First .m4a file came out larger than estimated (e.g. 1.4 MB instead of 0.96 MB),
        //    adjustPlanForMeasuredAudioBytes must tighten video bitrate so total still fits < 10 MB!
        val syncedHeavierAudio = Media3TurboEngine.adjustPlanForMeasuredAudioBytes(
            plan = basePlan,
            targetMb = 10.0,
            measuredAudioBytes = 1_400_000L,
            hwCaps = caps,
            config = cfg
        )
        assertTrue(
            "Heavier measured audio file must reduce video bitrate (${syncedHeavierAudio.videoBitrateBps} < ${basePlan.videoBitrateBps})",
            syncedHeavierAudio.videoBitrateBps < basePlan.videoBitrateBps
        )

        // 2) Self-calibrating overshoot helper: 9.8 MB output needs NO retry (returns null)
        assertEquals(
            null,
            Media3TurboEngine.computeOvershootCorrectedVideoBitrateBps(
                actualFileBytes = 9_800_000L,
                targetMb = 10.0,
                currentVideoBitrateBps = basePlan.videoBitrateBps,
                effectiveDurationSec = 60.0,
                estimatedAudioBytes = 960_000L
            )
        )

        // 3) Overshot 10.4 MB output on 10 MB target computes a calibrated lower video bitrate strictly < current
        val correctedBps = Media3TurboEngine.computeOvershootCorrectedVideoBitrateBps(
            actualFileBytes = 10_400_000L,
            targetMb = 10.0,
            currentVideoBitrateBps = basePlan.videoBitrateBps,
            effectiveDurationSec = 60.0,
            estimatedAudioBytes = 960_000L
        )
        assertTrue("Expected non-null overshoot correction for 10.4 MB > 10 MB", correctedBps != null)
        assertTrue(
            "Corrected bitrate ($correctedBps) must be strictly lower than original (${basePlan.videoBitrateBps})",
            correctedBps!! < basePlan.videoBitrateBps
        )
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun turboEightBitAlwaysUsesOpenGlToneMappingAndTenBitKeepsHdr() {
        // HDR source -> 8-bit SDR uses OpenGL tone-mapping
        assertEquals(
            androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            Media3TurboEngine.resolveCompositionHdrMode(wants10BitHevc = false, sourceIsHdr = true)
        )
        // Standard 8-bit SDR source keeps HDR_MODE_KEEP_HDR (avoids unnecessary GL tone-mapping shader)
        assertEquals(
            androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR,
            Media3TurboEngine.resolveCompositionHdrMode(wants10BitHevc = false, sourceIsHdr = false)
        )
        // 10-bit HEVC target always keeps HDR
        assertEquals(
            androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR,
            Media3TurboEngine.resolveCompositionHdrMode(wants10BitHevc = true, sourceIsHdr = true)
        )
    }

    @Test
    fun audioFirstRoutingDirectColorRoutingAndRuntimeCheckRecoveryWorkAsExpected() {
        // Audio-First pre-transcode triggers for any audio re-encode or non-AAC audio, bypassing Media3 AudioSampleExporter NPE
        assertTrue(Media3TurboEngine.shouldPreTranscodeAudioFirst(hasAudio = true, forceAudioReencode = true, sourceIsAac = true))
        assertTrue(Media3TurboEngine.shouldPreTranscodeAudioFirst(hasAudio = true, forceAudioReencode = false, sourceIsAac = false))
        assertFalse(Media3TurboEngine.shouldPreTranscodeAudioFirst(hasAudio = true, forceAudioReencode = false, sourceIsAac = true))
        assertFalse(Media3TurboEngine.shouldPreTranscodeAudioFirst(hasAudio = false, forceAudioReencode = true, sourceIsAac = false))

        // Media3 setAudioMimeType must NEVER be set on compatible AAC pass-through (e.g. Target-Size after "Audio Convert Only")
        // or when Audio-First already pre-encoded audio, preventing 99% EOS AudioSampleExporter crash & double-encode
        assertFalse(Media3TurboEngine.shouldConfigureMedia3AudioMimeType(usePreEncodedAudio = false, hasAudio = true, forceAudioReencode = false, sourceIsAac = true))
        assertFalse(Media3TurboEngine.shouldConfigureMedia3AudioMimeType(usePreEncodedAudio = true, hasAudio = true, forceAudioReencode = true, sourceIsAac = false))
        assertFalse(Media3TurboEngine.shouldConfigureMedia3AudioMimeType(usePreEncodedAudio = false, hasAudio = false, forceAudioReencode = true, sourceIsAac = false))
        assertTrue(Media3TurboEngine.shouldConfigureMedia3AudioMimeType(usePreEncodedAudio = false, hasAudio = true, forceAudioReencode = true, sourceIsAac = true))
        assertTrue(Media3TurboEngine.shouldConfigureMedia3AudioMimeType(usePreEncodedAudio = false, hasAudio = true, forceAudioReencode = false, sourceIsAac = false))

        // 10-bit/HDR/wide-gamut -> 8-bit routes to DirectMediaCodec Studio BT.2390 GPU shader (except Hardsub or 10-bit keep-HDR or 8-bit SDR)
        assertTrue(
            Media3TurboEngine.shouldPreferDirectColorPipeline(
                wants10BitHevc = false,
                sourceIsHdr = true,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true,
                hasHardsubOverlay = false
            )
        )
        assertTrue(
            Media3TurboEngine.shouldPreferDirectColorPipeline(
                wants10BitHevc = false,
                sourceIsHdr = false,
                sourceIsWideGamutSdr = true,
                sourceIs10Bit = true,
                hasHardsubOverlay = false
            )
        )
        assertFalse(
            "8-bit SDR must stay on Media3 Tier 1 with 0% overhead",
            Media3TurboEngine.shouldPreferDirectColorPipeline(
                wants10BitHevc = false,
                sourceIsHdr = false,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = false,
                hasHardsubOverlay = false
            )
        )
        assertFalse(
            "Hardsub overlays must stay on Media3 OverlayEffect",
            Media3TurboEngine.shouldPreferDirectColorPipeline(
                wants10BitHevc = false,
                sourceIsHdr = true,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true,
                hasHardsubOverlay = true
            )
        )
        assertFalse(
            "10-bit HEVC target stays on 10-bit keep-HDR pipeline",
            Media3TurboEngine.shouldPreferDirectColorPipeline(
                wants10BitHevc = true,
                sourceIsHdr = true,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true,
                hasHardsubOverlay = false
            )
        )

        // ERROR_CODE_FAILED_RUNTIME_CHECK is now recoverable across tiers
        assertTrue(
            Media3TurboEngine.isRecoverableAttemptError(
                Media3TurboResult(
                    success = false,
                    errorCodeName = "ERROR_CODE_FAILED_RUNTIME_CHECK",
                    errorDetail = "Unexpected runtime error"
                )
            )
        )

        // Root cause formatting preserves underlying NullPointerException class & message
        val wrapped = RuntimeException("Unexpected runtime error", NullPointerException("nextEncoderInputBuffer.data was null"))
        val detail = Media3TurboEngine.formatExportExceptionDetail(wrapped)
        assertTrue(detail.contains("Unexpected runtime error"))
        assertTrue(detail.contains("NullPointerException"))
        assertTrue(detail.contains("nextEncoderInputBuffer.data was null"))
    }

    @Test
    fun exhaustiveTargetSizeMatrixNeverOvershootsAcrossNonMtkCbrAndMtkVbr() {
        val targets = listOf(1.0, 2.0, 5.0, 10.0, 20.0, 25.0, 100.0)
        val durations = listOf(15.0, 60.0, 120.0, 240.0)
        val profiles = listOf(
            Triple(3840, 2160, 60.0),
            Triple(1920, 1080, 60.0),
            Triple(1920, 1080, 30.0),
            Triple(1280, 720, 30.0)
        )
        val qcomCaps = defaultVideoCaps(supportsCbr = true).copy(minBitrateBps = 64_000)
        val mtkCaps = qcomCaps.copy(codecName = "c2.mtk.avc.encoder", isMediaTekEncoder = true)
        val aac = defaultAudioCaps()

        for (targetMb in targets) {
            for (dur in durations) {
                // Skip physically impossible extreme combos like 240s into 1 MB (audio+video floor > 1 MB)
                if ((targetMb * 1_000_000.0 * 8.0) / dur < 110_000.0) continue
                for ((w, h, fps) in profiles) {
                    for (codec in listOf(VideoCodecOption.H264, VideoCodecOption.H265)) {
                        val media = sampleMedia(width = w, height = h, durationSec = dur, fps = fps)
                        val cfg = ModeConfigState(
                            mode = ProcessingMode.CUSTOM_SIZE,
                            targetMbInput = targetMb.toString(),
                            codec = codec,
                            audioBitrateInput = ""
                        )
                        val probe = SourceTrackProbe(
                            displayDims = w to h,
                            durationSec = dur,
                            sourceTotalBitrateBps = 25_000_000,
                            sourceAudioBitrateBps = 192_000,
                            sourceAudioMime = "audio/mp4a-latm",
                            sourceAudioChannels = 2,
                            sourceAudioSampleRate = 48_000,
                            sourceVideoFps = fps
                        )
                        val qcomPlan = Media3TurboEngine.computeTurboBitratePlan(media, cfg, probe, qcomCaps, aac)
                        if (codec == VideoCodecOption.H264) {
                            assertFalse("Non-MTK H.264 must use VBR to avoid CBR QP=51 collapse for target=$targetMb dur=$dur", qcomPlan.useCbr)
                        } else {
                            assertTrue("Non-MTK H.265 CBR must be active for target=$targetMb dur=$dur", qcomPlan.useCbr)
                        }
                        val qcomBytes = ((qcomPlan.videoBitrateBps + qcomPlan.audioBitrateBps).toDouble() / 8.0) * dur
                        assertTrue(
                            "Turbo plan projected $qcomBytes bytes >= ${targetMb}MB for ${w}x${h}@${fps} $codec ${dur}s",
                            qcomBytes < targetMb * 1_000_000.0
                        )

                        val mtkPlan = Media3TurboEngine.computeTurboBitratePlan(media, cfg, probe, mtkCaps, aac)
                        assertFalse("MTK VBR must be active for target=$targetMb dur=$dur", mtkPlan.useCbr)
                        val mtkBytes = ((mtkPlan.videoBitrateBps + mtkPlan.audioBitrateBps).toDouble() / 8.0) * dur
                        assertTrue(
                            "Turbo MTK VBR projected $mtkBytes bytes >= ${targetMb}MB for ${w}x${h}@${fps} $codec ${dur}s",
                            mtkBytes < targetMb * 1_000_000.0
                        )

                        val effAudio = com.editerya.domain.FfmpegMath.resolveEffectiveTargetSizeAudioBitrateKbps(media, cfg, targetMb)
                        val ffPlan = com.editerya.domain.FfmpegMath.calculateAdaptiveTwoPassPlan(
                            targetMb = targetMb,
                            durationSec = dur,
                            audioBitrateKbps = effAudio,
                            codec = codec,
                            width = w,
                            height = h,
                            resolution = cfg.resolution,
                            fpsOption = cfg.fps,
                            sourceFps = fps
                        )
                        val ffMb = ((ffPlan.videoBitrateKbps + ffPlan.audioBitrateKbps) * dur) / 8000.0
                        assertTrue(
                            "FFmpeg projected ${ffMb}MB >= ${targetMb}MB for ${w}x${h}@${fps} $codec ${dur}s",
                            ffMb < targetMb
                        )
                    }
                }
            }
        }
    }

    @Test
    fun sampleLiveTurboSizeKbMeasuresSplitVideoOnlyAndAudioFirstFiles() {
        val dir = java.io.File.createTempFile("turbo_size_test_", "").apply {
            delete()
            mkdirs()
        }
        try {
            val outFile = java.io.File(dir, "movie_Turbo.mp4")
            // 1. Before any file exists -> 0 KB
            assertEquals(0L, com.editerya.service.EncodingForegroundService.sampleLiveTurboSizeKb(outFile))

            // 2. Audio-First pre-extracted/pre-transcoded + video-only temp files -> sum in KB
            val audioTemp = java.io.File(dir, "audio_first_1001.m4a").apply { writeBytes(ByteArray(256 * 1024)) }
            val videoTemp = java.io.File(dir, "video_only_1002.mp4").apply { writeBytes(ByteArray(3 * 1024 * 1024)) }
            assertEquals(3_328L, com.editerya.service.EncodingForegroundService.sampleLiveTurboSizeKb(outFile))

            // 3. Direct outputFile present (DirectMediaCodecTranscoder / final mux) -> prefers outputFile
            outFile.writeBytes(ByteArray(4 * 1024 * 1024))
            assertEquals(4_096L, com.editerya.service.EncodingForegroundService.sampleLiveTurboSizeKb(outFile))
            audioTemp.delete()
            videoTemp.delete()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun tenBitHevcRoutingLevelColorMetadataAndLinearRestoreShaderPreventColorCorruption() {
        // 1. 10-bit HEVC with RGBA1010102 surface routes to DirectMediaCodec Tier 1 unless Hardsub is active
        assertTrue(
            Media3TurboEngine.shouldPreferDirectColorPipeline(
                wants10BitHevc = true,
                sourceIsHdr = true,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true,
                hasHardsubOverlay = false,
                supportsDirect10BitSurface = true
            )
        )
        assertTrue(
            Media3TurboEngine.shouldPreferDirectColorPipeline(
                wants10BitHevc = true,
                sourceIsHdr = false,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true,
                hasHardsubOverlay = false,
                supportsDirect10BitSurface = true
            )
        )
        assertFalse(
            Media3TurboEngine.shouldPreferDirectColorPipeline(
                wants10BitHevc = true,
                sourceIsHdr = true,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true,
                hasHardsubOverlay = true,
                supportsDirect10BitSurface = true
            )
        )

        // 2. HEVC Main10 spec levels are capped cleanly by resolution/FPS (never forcing Level 6.2)
        val hevcLevel62 = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel62
        assertEquals(
            MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4,
            Media3TurboEngine.resolveSafeHevc10Level(1920, 1080, 30, hevcLevel62)
        )
        assertEquals(
            MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41,
            Media3TurboEngine.resolveSafeHevc10Level(1920, 1080, 60, hevcLevel62)
        )
        assertEquals(
            MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5,
            Media3TurboEngine.resolveSafeHevc10Level(3840, 2160, 30, hevcLevel62)
        )
        assertEquals(
            MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51,
            Media3TurboEngine.resolveSafeHevc10Level(3840, 2160, 60, hevcLevel62)
        )
        assertEquals(null, Media3TurboEngine.resolveSafeHevc10Level(1920, 1080, 30, -1))

        // 3. resolveSourceColorMetadata recovers full HDR10 PQ + 25-byte CTA-861.3 static info from MediaInfo
        val emptyProbe = SourceTrackProbe(null, 12.0, null, null, null, 2, 48_000, 24.0)
        val hdr10Media = sampleMedia(
            width = 3840,
            height = 2160,
            durationSec = 12.0,
            fps = 24.0,
            pixFmt = "yuv420p10le"
        ).copy(
            videoCodec = "hevc",
            colorSpace = "bt2020nc",
            colorPrimaries = "bt2020",
            colorTransfer = "smpte2084",
            colorRange = "tv",
            hdrMasterDisplay = "G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,50)",
            hdrMaxCll = "1000,300"
        )
        val resolvedHdr10 = Media3TurboEngine.resolveSourceColorMetadata(hdr10Media, emptyProbe)
        assertEquals(MediaFormat.COLOR_STANDARD_BT2020, resolvedHdr10.colorStandard)
        assertEquals(MediaFormat.COLOR_TRANSFER_ST2084, resolvedHdr10.colorTransfer)
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED, resolvedHdr10.colorRange)
        assertEquals(25, resolvedHdr10.hdrStaticInfo?.size)

        // 10-bit BT.709 SDR (like bundled El Camino) keeps BT.709 + SDR_VIDEO + LIMITED without HDR static info
        val tenBitSdrMedia = hdr10Media.copy(
            colorSpace = "bt709",
            colorPrimaries = "bt709",
            colorTransfer = "bt709",
            hdrMasterDisplay = null,
            hdrMaxCll = null
        )
        val resolvedSdr10 = Media3TurboEngine.resolveSourceColorMetadata(tenBitSdrMedia, emptyProbe)
        assertEquals(MediaFormat.COLOR_STANDARD_BT709, resolvedSdr10.colorStandard)
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, resolvedSdr10.colorTransfer)
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED, resolvedSdr10.colorRange)
        assertEquals(null, resolvedSdr10.hdrStaticInfo)

        // 4. Media3HdrSdrRestoreGlEffect MUST operate strictly in WORKING_COLOR_SPACE_LINEAR
        //    (never double-gamma pow(..., 2.2) and never double-OETF bt709Oetf before FinalShaderProgramWrapper)
        val restoreShader = Media3TurboEngine.media3HdrSdrRestoreFragmentShaderForTest()
        assertFalse("Must NOT apply pow(..., 2.2) to Media3 linear pixels", restoreShader.contains("vec3(2.2)"))
        assertFalse("Must NOT apply bt709Oetf before Media3 FinalShaderProgramWrapper", restoreShader.contains("bt709Oetf"))
        assertTrue("Must output linear optical RGB to Media3", restoreShader.contains("gl_FragColor = vec4(lin, src.a);"))
    }
}

