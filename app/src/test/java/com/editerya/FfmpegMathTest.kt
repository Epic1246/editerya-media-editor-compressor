package com.editerya

import com.editerya.domain.BitDepthOption
import com.editerya.domain.FfmpegMath
import com.editerya.domain.FpsOption
import com.editerya.domain.KeyframePointResult
import com.editerya.domain.MediaInfo
import com.editerya.domain.ModeConfigState
import com.editerya.domain.PresetOption
import com.editerya.domain.ProcessingMode
import com.editerya.domain.ResolutionOption
import com.editerya.domain.SubtitleEmbedMode
import com.editerya.domain.TrimCutStrategy
import com.editerya.domain.TrimScanState
import com.editerya.domain.TrimSubMode
import com.editerya.domain.TrimTimeChoice
import com.editerya.domain.VideoCodecOption
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FfmpegMathTest {

    @Test
    fun twoPassBitrateFormulaMatchesScript() {
        // 20 MB, 120s, 128k audio => floor((20 * 8000 * 0.96 / 120) - 128) = floor(1280 - 128) = 1152
        assertEquals(1152, FfmpegMath.calculateTwoPassVideoBitrateKbps(20.0, 120.0, 128))
        // Minimum clamp to 80 kbps
        assertEquals(80, FfmpegMath.calculateTwoPassVideoBitrateKbps(1.0, 3600.0, 128))
        assertTrue(FfmpegMath.isBitrateWarningLow(120))
        assertFalse(FfmpegMath.isBitrateWarningLow(121))
    }

    @Test
    fun threeWayAspectRatioScaleAndOddPixelGuard() {
        // Portrait 1080x1920 -> 720p => scale=720:-2
        assertEquals("scale=720:-2", FfmpegMath.buildScaleFilter(1080, 1920, ResolutionOption.P720, false))
        // Cinema ultrawide 3840x1600 -> 1080p => scale=1920:-2 (prevents 2592 width overflow)
        assertEquals("scale=1920:-2", FfmpegMath.buildScaleFilter(3840, 1600, ResolutionOption.P1080, false))
        // Standard 16:9 1920x1080 -> 720p => scale=-2:720
        assertEquals("scale=-2:720", FfmpegMath.buildScaleFilter(1920, 1080, ResolutionOption.P720, false))
        // Odd dimensions with Original => EVEN_VF
        assertEquals(
            "scale=trunc(iw/2)*2:trunc(ih/2)*2",
            FfmpegMath.buildScaleFilter(1079, 1920, ResolutionOption.ORIGINAL, true)
        )
        // Even dimensions with Original => null
        assertNull(FfmpegMath.buildScaleFilter(1920, 1080, ResolutionOption.ORIGINAL, false))
    }

    @Test
    fun keyframeParserComputesStartBufferAndEndPts() {
        val sampleProbe = """
            pts_time=54.200000|dts_time=54.100000|flags=K_
            pts_time=58.000000|dts_time=57.900000|flags=K_
            pts_time=59.500000|dts_time=59.400000|flags=__
            pts_time=62.400000|dts_time=62.300000|flags=K_
        """.trimIndent()

        val startRes = FfmpegMath.parseKeyframePackets(sampleProbe, 60.0, isStart = true)
        assertEquals(58.0, startRes.prevKf!!, 0.0001)
        assertEquals(62.4, startRes.nextKf!!, 0.0001)
        // Start uses adaptive MKV/B-frame-safe seek probe (+0.45s inside [58.0, 62.4))
        assertEquals(58.45, startRes.recommendedRawSec!!, 0.0001)
        assertEquals("00:58.0", startRes.recommendedDisplay)

        val endRes = FfmpegMath.parseKeyframePackets(sampleProbe, 60.0, isStart = false)
        // End snaps to raw next_kf
        assertEquals(62.4, endRes.recommendedRawSec!!, 0.0001)
        assertEquals("01:02.4", endRes.recommendedDisplay)
    }

    @Test
    fun originalAudioExtensionMappingMatchesScript() {
        assertEquals("m4a", FfmpegMath.resolveOriginalAudioExtension("aac"))
        assertEquals("opus", FfmpegMath.resolveOriginalAudioExtension("opus"))
        assertEquals("ogg", FfmpegMath.resolveOriginalAudioExtension("vorbis"))
        assertEquals("wav", FfmpegMath.resolveOriginalAudioExtension("pcm_s16le"))
        assertEquals("mka", FfmpegMath.resolveOriginalAudioExtension("dts"))
    }

    @Test
    fun customCommandChainSplitsOutsideQuotes() {
        val chain = FfmpegMath.parseCustomCommandChain(
            """ffmpeg -y -i "${'$'}IN" -c:v libx264 -b:v 2000k -pass 1 -an -f null /dev/null && ffmpeg -y -i "${'$'}IN" -c:v libx264 -b:v 2000k -pass 2 -c:a aac "out file.mp4""""
        )
        assertEquals(2, chain.size)
        assertEquals("-y", chain[0][0])
        assertEquals("\$IN", chain[0][2])
        assertEquals("out file.mp4", chain[1].last())
    }

    @Test
    fun h265TwoPassUsesX265ParamsAndHvc1Tag() {
        val fakeMedia = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "clip.mkv",
            baseName = "clip",
            extension = "mkv",
            sizeBytes = 50_000_000,
            durationSec = 60.0,
            videoCodec = "hevc",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p10le",
            audioCodec = "opus"
        )
        val cfg = ModeConfigState(
            mode = ProcessingMode.DISCORD_20MB,
            codec = VideoCodecOption.H265,
            bitDepth = BitDepthOption.BIT_10,
            fps = FpsOption.FPS_30,
            resolution = ResolutionOption.P1080,
            preset = PresetOption.FAST,
            audioBitrateInput = "128"
        )
        val steps = FfmpegMath.buildFfmpegSteps(
            media = fakeMedia,
            config = cfg,
            inputTokenProvider = { "saf:1" },
            outputPath = "/tmp/out.mp4",
            passLogPrefix = "/tmp/ff2pass"
        )
        assertEquals(2, steps.size)
        assertTrue(steps[0].args.contains("log-level=warning:pools=+:open-gop=0:repeat-headers=1:pass=1:stats=/tmp/ff2pass.log"))
        assertTrue(steps[0].args.contains("-profile:v") && steps[0].args.contains("main10"))
        assertTrue(steps[1].args.contains("-tag:v"))
        assertTrue(steps[1].args.contains("hvc1"))
        assertTrue(steps[1].args.contains("yuv420p10le"))
        assertEquals("clip_H265_10bit_20MB.mp4", FfmpegMath.computeOutputFileName(fakeMedia, cfg))
    }

    @Test
    fun cancelActiveRunIgnoresLateProgressUpdates() {
        val runId = com.editerya.service.EncodingJobController.beginNewRun()
        assertTrue(com.editerya.service.EncodingJobController.isRunActive(runId))

        com.editerya.service.EncodingJobController.cancelActiveRun()
        assertFalse(com.editerya.service.EncodingJobController.isRunActive(runId))
        assertEquals(com.editerya.domain.EncodingState.Idle, com.editerya.service.EncodingJobController.state.value)

        // Late FFmpegKit callback arriving after cancel must NEVER reopen Running state
        com.editerya.service.EncodingJobController.updateStateIfActive(
            runId,
            com.editerya.domain.EncodingState.Running(
                modeTitle = "01 · Discord",
                outputFileName = "out.mp4",
                passIndex = 1,
                totalPasses = 2,
                statusMessage = "late",
                currentTimeSec = 10.0,
                totalDurationSec = 60.0,
                percent = 16,
                speed = "1.0x",
                sizeKb = 500L,
                logs = emptyList(),
                summaryBanner = ""
            )
        )
        assertEquals(com.editerya.domain.EncodingState.Idle, com.editerya.service.EncodingJobController.state.value)
    }

    @Test
    fun centeredKeyframesIncludesBeforeAndAfterTarget() {
        // Dense 1-second GOP gallery video from 3s to 27s with target = 15.0s
        val allKeyframes = (3..27).map { it.toDouble() }
        val centered = FfmpegMath.selectCenteredKeyframes(allKeyframes, targetSec = 15.0, maxCount = 12)
        assertEquals(12, centered.size)
        assertTrue(centered.contains(12.0))
        assertTrue(centered.contains(13.0))
        assertTrue(centered.contains(14.0))
        assertTrue(centered.contains(15.0))
        assertTrue(centered.contains(16.0))
        assertTrue(centered.contains(17.0))
        assertTrue(centered.contains(18.0))
    }

    @Test
    fun processingModesHaveSequentialNumbers() {
        val numbers = ProcessingMode.entries.map { it.number }
        assertEquals((1..12).toList(), numbers)
        assertEquals("Gmail", ProcessingMode.GMAIL_25MB.title)
        assertEquals(3, ProcessingMode.GMAIL_25MB.number)
        assertEquals("Altyazı Göm", ProcessingMode.EMBED_SUBTITLES.title)
        assertEquals(6, ProcessingMode.EMBED_SUBTITLES.number)
        assertEquals("Sesi Çıkart", ProcessingMode.EXTRACT_AUDIO.title)
        assertEquals(7, ProcessingMode.EXTRACT_AUDIO.number)
        assertEquals(8, ProcessingMode.REMUX_FORMAT.number)
        assertEquals(12, ProcessingMode.CUSTOM_COMMAND.number)
    }

    @Test
    fun telemetryFormatsLiveSizeInDecimalMegabytes() {
        // 15.6 MB = ~15974 KB
        val line156 = FfmpegMath.formatTelemetryLine(
            currentSec = 30.0,
            totalDurationSec = 60.0,
            percent = 50,
            speed = "3.40x",
            sizeKb = 15974L,
            includePercent = false
        )
        assertTrue("Expected 15.6mb in '$line156'", line156.contains("15.6mb"))
        assertFalse("Should no longer emit kb suffix in '$line156'", line156.contains("kb"))

        // Tiny positive write floors cleanly to 0.1mb
        val lineSmall = FfmpegMath.formatTelemetryLine(
            currentSec = 1.0,
            totalDurationSec = 60.0,
            percent = 2,
            speed = "1.20x",
            sizeKb = 32L,
            includePercent = false
        )
        assertTrue("Expected 0.1mb floor in '$lineSmall'", lineSmall.contains("0.1mb"))

        // Zero bytes hides size segment cleanly
        val lineZero = FfmpegMath.formatTelemetryLine(
            currentSec = 0.0,
            totalDurationSec = 60.0,
            percent = 0,
            speed = "...",
            sizeKb = 0L,
            includePercent = false
        )
        assertFalse(lineZero.contains("mb"))
    }

    @Test
    fun audioBitrateOptionsAndWarningsRespectSourceQuality() {
        // 128k lossy source caps quick chips to [64, 96, 128] and caps 256k default to 128k
        assertEquals(
            listOf(64, 96, 128),
            FfmpegMath.resolveAudioBitrateQuickOptions(sourceKbps = 128, isLosslessSource = false)
        )
        assertEquals(
            128,
            FfmpegMath.resolveDefaultAudioBitrate(baseDefaultKbps = 256, sourceKbps = 128, isLosslessSource = false)
        )
        assertFalse(FfmpegMath.isAudioBitrateAboveSource(128, sourceKbps = 128, isLosslessSource = false))
        assertTrue(FfmpegMath.isAudioBitrateAboveSource(192, sourceKbps = 128, isLosslessSource = false))

        // 126k phone/YouTube AAC still keeps 128k chip (+12k tolerance) without warning, warns at 192k
        assertEquals(
            listOf(64, 96, 128),
            FfmpegMath.resolveAudioBitrateQuickOptions(sourceKbps = 126, isLosslessSource = false, sourceCodec = "aac")
        )
        assertEquals(
            128,
            FfmpegMath.resolveDefaultAudioBitrate(baseDefaultKbps = 128, sourceKbps = 126, isLosslessSource = false, sourceCodec = "aac")
        )
        assertFalse(FfmpegMath.isAudioBitrateAboveSource(128, sourceKbps = 126, isLosslessSource = false, sourceCodec = "aac"))
        assertTrue(FfmpegMath.isAudioBitrateAboveSource(192, sourceKbps = 126, isLosslessSource = false, sourceCodec = "aac"))

        // 91k Opus -> AAC perceptual equivalence (~132k): offers [64, 96, 128] chips (never odd 91k),
        // picks 128k default in 2-Pass, and does NOT warn at 128k (warns at 192k)
        assertEquals(
            listOf(64, 96, 128),
            FfmpegMath.resolveAudioBitrateQuickOptions(sourceKbps = 91, isLosslessSource = false, sourceCodec = "opus")
        )
        assertEquals(
            128,
            FfmpegMath.resolveDefaultAudioBitrate(baseDefaultKbps = 128, sourceKbps = 91, isLosslessSource = false, sourceCodec = "opus")
        )
        assertFalse(FfmpegMath.isAudioBitrateAboveSource(128, sourceKbps = 91, isLosslessSource = false, sourceCodec = "opus"))
        assertTrue(FfmpegMath.isAudioBitrateAboveSource(192, sourceKbps = 91, isLosslessSource = false, sourceCodec = "opus"))

        // 96k AAC offers [64, 96] chips, picks exact 96k default (never drops to 64k), and warns at 128k
        assertEquals(
            listOf(64, 96),
            FfmpegMath.resolveAudioBitrateQuickOptions(sourceKbps = 96, isLosslessSource = false, sourceCodec = "aac")
        )
        assertEquals(
            96,
            FfmpegMath.resolveDefaultAudioBitrate(baseDefaultKbps = 128, sourceKbps = 96, isLosslessSource = false, sourceCodec = "aac")
        )
        assertTrue(FfmpegMath.isAudioBitrateAboveSource(128, sourceKbps = 96, isLosslessSource = false, sourceCodec = "aac"))

        // Low non-standard lossy sources (< 128k) preserve their real quality without upscaling or dropping
        assertEquals(
            80,
            FfmpegMath.resolveDefaultAudioBitrate(baseDefaultKbps = 128, sourceKbps = 80, isLosslessSource = false, sourceCodec = "aac")
        )
        assertEquals(
            48,
            FfmpegMath.resolveDefaultAudioBitrate(baseDefaultKbps = 128, sourceKbps = 48, isLosslessSource = false, sourceCodec = "aac")
        )
        assertEquals(
            listOf(64),
            FfmpegMath.resolveAudioBitrateQuickOptions(sourceKbps = 48, isLosslessSource = false, sourceCodec = "aac")
        )

        // 2-Pass default audio bitrate tiers: <5 MB -> 64k, 5..<10 MB -> 96k, >=10 MB -> 128k
        assertEquals(64, FfmpegMath.defaultAudioBitrateForTwoPass(1.0))
        assertEquals(64, FfmpegMath.defaultAudioBitrateForTwoPass(4.9))
        assertEquals(96, FfmpegMath.defaultAudioBitrateForTwoPass(5.0))
        assertEquals(96, FfmpegMath.defaultAudioBitrateForTwoPass(8.0))
        assertEquals(96, FfmpegMath.defaultAudioBitrateForTwoPass(9.9))
        assertEquals(128, FfmpegMath.defaultAudioBitrateForTwoPass(10.0))
        assertEquals(128, FfmpegMath.defaultAudioBitrateForTwoPass(20.0))
        assertEquals(128, FfmpegMath.defaultAudioBitrateForTwoPass(100.0))

        // Compact FPS formatting for MediaHeroCard
        assertEquals("60fps", FfmpegMath.formatFpsCompact(60.0))
        assertEquals("30fps", FfmpegMath.formatFpsCompact(29.99))
        assertEquals("29.97fps", FfmpegMath.formatFpsCompact(29.97))
        assertEquals("23.98fps", FfmpegMath.formatFpsCompact(23.976))
        assertNull(FfmpegMath.formatFpsCompact(null))

        // Lossless FLAC keeps full options including 64 & 96 up to maxKbps and never warns
        assertEquals(
            listOf(64, 96, 128, 192, 256, 320),
            FfmpegMath.resolveAudioBitrateQuickOptions(sourceKbps = 900, isLosslessSource = true, maxKbps = 320)
        )
        assertEquals(
            listOf(64, 96, 128, 192, 256, 320, 384, 512, 640, 768),
            FfmpegMath.resolveAudioBitrateQuickOptions(sourceKbps = 900, isLosslessSource = true, maxKbps = 768)
        )
        assertFalse(FfmpegMath.isAudioBitrateAboveSource(768, sourceKbps = 900, isLosslessSource = true))

        // Positive out-of-range inputs clamp cleanly instead of resetting to default
        assertEquals(320, FfmpegMath.normalizeAudioBitrate("512", defaultKbps = 128, maxKbps = 320))
        assertEquals(32, FfmpegMath.normalizeAudioBitrate("12", defaultKbps = 128, maxKbps = 768))
    }

    @Test
    fun antiUpscalingTurkishCommasAndCustomSizeDefault() {
        // 720p source targeting 1080p must NOT upscale
        assertNull(FfmpegMath.buildScaleFilter(1280, 720, ResolutionOption.P1080, false))
        // Odd 720p source targeting 1080p falls back to EVEN_VF instead of upscaling
        assertEquals(
            "scale=trunc(iw/2)*2:trunc(ih/2)*2",
            FfmpegMath.buildScaleFilter(1279, 719, ResolutionOption.P1080, true)
        )

        // Turkish decimal commas in trim inputs normalize to dots cleanly
        val trimCfg = ModeConfigState(
            mode = ProcessingMode.TRIM_VIDEO,
            startTimeInput = "10,5",
            endTimeInput = "25,75"
        )
        val (startStr, endStr, durSec) = FfmpegMath.resolveTrimRange(trimCfg, 60.0)
        assertEquals("10.5", startStr)
        assertEquals("25.75", endStr)
        assertEquals(15.25, durSec!!, 0.001)

        // Blank CUSTOM_SIZE input unifies on 10 MB default across UI & backend
        val fakeMedia = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "clip.mp4",
            baseName = "clip",
            extension = "mp4",
            sizeBytes = 30_000_000L,
            durationSec = 30.0,
            videoCodec = "h264",
            width = 1280,
            height = 720,
            pixFmt = "yuv420p",
            audioCodec = "aac",
            audioBitrateKbps = 128
        )
        val blankCustom = ModeConfigState(mode = ProcessingMode.CUSTOM_SIZE, targetMbInput = "")
        assertEquals("clip_H264_10MB.mp4", FfmpegMath.computeOutputFileName(fakeMedia, blankCustom))
    }

    @Test
    fun oneAndTwoMbTargetsHaveExtraSafetyNotchWhileLargerTargetsStayUnchanged() {
        // 1 MB, 30s, 64k audio => 0.91 factor: floor((1 * 8000 * 0.91 / 30) - 64) = floor(242.66 - 64) = 178 kbps
        assertEquals(178, FfmpegMath.calculateTwoPassVideoBitrateKbps(1.0, 30.0, 64))
        // 2 MB, 60s, 64k audio => 0.935 factor: floor((2 * 8000 * 0.935 / 60) - 64) = floor(249.33 - 64) = 185 kbps
        assertEquals(185, FfmpegMath.calculateTwoPassVideoBitrateKbps(2.0, 60.0, 64))
        // > 2 MB targets stay 100% untouched at 0.96
        assertEquals(704, FfmpegMath.calculateTwoPassVideoBitrateKbps(3.0, 30.0, 64))
        assertEquals(1152, FfmpegMath.calculateTwoPassVideoBitrateKbps(20.0, 120.0, 128))
    }

    @Test
    fun applyAutoScannedKeyframesSnapsStartBelowAndEndAboveWithoutClobberingManualPick() {
        val baseCfg = ModeConfigState(
            mode = ProcessingMode.TRIM_VIDEO,
            startTimeInput = "00:10.0",
            endTimeInput = "00:20.0"
        )
        val startScan = com.editerya.domain.KeyframePointResult(
            targetSec = 10.0,
            prevKf = 8.0,
            nextKf = 12.0,
            recommendedRawSec = 8.005,
            recommendedDisplay = "00:08.0",
            nearbyKeyframes = listOf(8.0, 12.0)
        )
        val endScan = com.editerya.domain.KeyframePointResult(
            targetSec = 20.0,
            prevKf = 18.0,
            nextKf = 22.0,
            recommendedRawSec = 22.0,
            recommendedDisplay = "00:22.0",
            nearbyKeyframes = listOf(18.0, 22.0)
        )

        val snapped = FfmpegMath.applyAutoScannedKeyframes(baseCfg, 60.0, startScan, endScan)
        val (effStart, effEnd, clipDur) = FfmpegMath.resolveTrimRange(snapped, 60.0)
        // Seek probe is safely inside [8.0, 12.0) (+0.45s) while clipDur stays exact 22.0 - 8.0 = 14.0s
        assertEquals("8.450", effStart)
        assertEquals("22.000", effEnd)
        assertEquals(14.0, clipDur!!, 0.001)

        // Manual start keyframe selection must be preserved even when auto-scan supplies startScan
        val manualStart = baseCfg.copy(selectedStartKfSec = 12.0)
        val snappedManual = FfmpegMath.applyAutoScannedKeyframes(manualStart, 60.0, startScan, endScan)
        val (manStart, manEnd, manDur) = FfmpegMath.resolveTrimRange(snappedManual, 60.0)
        assertEquals("12.350", manStart)
        assertEquals("22.000", manEnd)
        assertEquals(10.0, manDur!!, 0.001)
    }

    @Test
    fun turkishModeTitlesUseDonusturAndEnglishRemainsUntouched() {
        assertEquals("Formatı Dönüştür", com.editerya.domain.TurkishStrings.modeRemuxTitle)
        assertEquals("Formatı Dönüştür", com.editerya.domain.TurkishStrings.modeRemuxShortTitle)
        assertEquals("Sadece Sesi Dönüştür", com.editerya.domain.TurkishStrings.modeAudioOnlyTitle)
        assertEquals("Sadece Görüntüyü Dönüştür", com.editerya.domain.TurkishStrings.modeVideoOnlyTitle)
        assertEquals("Görüntüyü + Sesi Dönüştür", com.editerya.domain.TurkishStrings.modeVideoAndAudioTitle)
        assertEquals("Oynat", com.editerya.domain.TurkishStrings.actionPlayOutput)
        assertEquals("Editle", com.editerya.domain.TurkishStrings.actionEditOutput)

        // English mode titles remain unchanged
        assertEquals("Change Format", com.editerya.domain.EnglishStrings.modeRemuxTitle)
        assertEquals("Re-encode Audio Only", com.editerya.domain.EnglishStrings.modeAudioOnlyTitle)
        assertEquals("Re-encode Video Only", com.editerya.domain.EnglishStrings.modeVideoOnlyTitle)
        assertEquals("Re-encode Video + Audio", com.editerya.domain.EnglishStrings.modeVideoAndAudioTitle)
        assertEquals("Play", com.editerya.domain.EnglishStrings.actionPlayOutput)
        assertEquals("Edit", com.editerya.domain.EnglishStrings.actionEditOutput)
    }

    @Test
    fun adaptiveTwoPassLeavesNormalEncodesUntouchedAndProtectsAllSixTiers() {
        // Tier 0: Normal/safe encodes (60s AND 120s 1080p30 -> 20 MB) stay 100% untouched at 0.96 (~19.2 MB payload)
        val normalBase60 = FfmpegMath.calculateTwoPassVideoBitrateKbps(20.0, 60.0, 128)
        val normalPlan60 = FfmpegMath.calculateAdaptiveTwoPassPlan(
            targetMb = 20.0,
            durationSec = 60.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            width = 1920,
            height = 1080,
            resolution = ResolutionOption.ORIGINAL,
            fpsOption = FpsOption.ORIGINAL,
            sourceFps = 30.0
        )
        assertEquals(0, normalPlan60.stress.tier)
        assertEquals(normalBase60, normalPlan60.videoBitrateKbps)
        assertEquals(128, normalPlan60.audioBitrateKbps)

        val safe120Base = FfmpegMath.calculateTwoPassVideoBitrateKbps(20.0, 120.0, 128)
        val safe120Plan = FfmpegMath.calculateAdaptiveTwoPassPlan(
            targetMb = 20.0,
            durationSec = 120.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            width = 1920,
            height = 1080,
            resolution = ResolutionOption.ORIGINAL,
            fpsOption = FpsOption.ORIGINAL,
            sourceFps = 30.0
        )
        assertEquals(0, safe120Plan.stress.tier)
        assertEquals(safe120Base, safe120Plan.videoBitrateKbps)
        val safe120PayloadMb = ((safe120Plan.videoBitrateKbps + safe120Plan.audioBitrateKbps) * 120.0) / 8000.0
        assertTrue("Safe 20 MB encode should target ~19.2 MB payload (got $safe120PayloadMb)", safe120PayloadMb in 19.0..19.3)

        // User followed warning (90s 720p30 -> 10 MB): stays Tier 0, 100% untouched
        val heededBase = FfmpegMath.calculateTwoPassVideoBitrateKbps(10.0, 90.0, 128)
        val heededPlan = FfmpegMath.calculateAdaptiveTwoPassPlan(
            targetMb = 10.0,
            durationSec = 90.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            width = 1920,
            height = 1080,
            resolution = ResolutionOption.P720,
            fpsOption = FpsOption.FPS_30,
            sourceFps = 30.0
        )
        assertEquals(0, heededPlan.stress.tier)
        assertEquals(heededBase, heededPlan.videoBitrateKbps)

        // Tier 1: Mild pressure (90s 1080p30 -> 10 MB, 180s 1080p30 -> 20 MB) trims only 0.8% (~19.04 MB payload on 20 MB)
        val tier1Plan = FfmpegMath.calculateAdaptiveTwoPassPlan(
            targetMb = 10.0,
            durationSec = 90.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            width = 1920,
            height = 1080,
            resolution = ResolutionOption.ORIGINAL,
            fpsOption = FpsOption.ORIGINAL,
            sourceFps = 30.0
        )
        assertEquals(1, tier1Plan.stress.tier)
        assertTrue(tier1Plan.videoBitrateKbps < heededBase)
        assertEquals(128, tier1Plan.audioBitrateKbps)

        val tier1On20Mb = FfmpegMath.calculateAdaptiveTwoPassPlan(
            targetMb = 20.0,
            durationSec = 180.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            width = 1920,
            height = 1080,
            resolution = ResolutionOption.ORIGINAL,
            fpsOption = FpsOption.ORIGINAL,
            sourceFps = 30.0
        )
        assertEquals(1, tier1On20Mb.stress.tier)
        val tier1PayloadMb = ((tier1On20Mb.videoBitrateKbps + tier1On20Mb.audioBitrateKbps) * 180.0) / 8000.0
        assertTrue("Tier 1 20 MB encode should stay right near ~19 MB (got $tier1PayloadMb)", tier1PayloadMb in 18.95..19.15)

        // Tier 2: Moderate pressure (120s 1080p60 -> 20 MB @ 1152k, BPP=0.0093) -> gentle -1.8% (~18.84 MB payload)
        val tier2Plan = FfmpegMath.calculateAdaptiveTwoPassPlan(
            targetMb = 20.0,
            durationSec = 120.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            width = 1920,
            height = 1080,
            resolution = ResolutionOption.ORIGINAL,
            fpsOption = FpsOption.ORIGINAL,
            sourceFps = 60.0
        )
        assertEquals(2, tier2Plan.stress.tier)
        val tier2PayloadMb = ((tier2Plan.videoBitrateKbps + tier2Plan.audioBitrateKbps) * 120.0) / 8000.0
        assertTrue("Tier 2 20 MB encode should stay near ~18.84 MB payload (got $tier2PayloadMb)", tier2PayloadMb in 18.75..18.95)

        // Tier 3: Heavy pressure (120s 1080p30 -> 10 MB @ 512k, BPP=0.0082) -> -2.8%, NO VBV clamp
        val media1080 = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "long.mp4",
            baseName = "long",
            extension = "mp4",
            sizeBytes = 120_000_000L,
            durationSec = 120.0,
            videoCodec = "h264",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p",
            audioCodec = "aac",
            audioBitrateKbps = 128,
            fps = 30.0
        )
        val tier3Cfg = ModeConfigState(
            mode = ProcessingMode.CUSTOM_SIZE,
            targetMbInput = "10",
            codec = VideoCodecOption.H264,
            resolution = ResolutionOption.ORIGINAL,
            fps = FpsOption.ORIGINAL,
            audioBitrateInput = "128"
        )
        val tier3Plan = FfmpegMath.calculateAdaptiveTwoPassPlan(
            targetMb = 10.0,
            durationSec = 120.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            width = 1920,
            height = 1080,
            resolution = ResolutionOption.ORIGINAL,
            fpsOption = FpsOption.ORIGINAL,
            sourceFps = 30.0
        )
        assertEquals(3, tier3Plan.stress.tier)
        val tier3Steps = FfmpegMath.buildFfmpegSteps(
            media = media1080,
            config = tier3Cfg,
            inputTokenProvider = { "in.mp4" },
            outputPath = "/tmp/out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertFalse("2-Pass H.264 must never clamp inter-scene bursts with -maxrate", tier3Steps[0].args.contains("-maxrate"))
        assertFalse("2-Pass H.264 must never clamp inter-scene bursts with -bufsize", tier3Steps[0].args.contains("-bufsize"))
        assertFalse("2-Pass H.264 must never clamp inter-scene bursts with -maxrate", tier3Steps[1].args.contains("-maxrate"))
        assertFalse("2-Pass H.264 must never clamp inter-scene bursts with -bufsize", tier3Steps[1].args.contains("-bufsize"))

        val tier3HevcSteps = FfmpegMath.buildFfmpegSteps(
            media = media1080,
            config = tier3Cfg.copy(codec = VideoCodecOption.H265),
            inputTokenProvider = { "in.mp4" },
            outputPath = "/tmp/out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertFalse(
            "2-Pass H.265 must never emit vbv-maxrate/vbv-bufsize",
            tier3HevcSteps.any { step -> step.args.any { it.contains("vbv-maxrate") || it.contains("vbv-bufsize") } }
        )

        // Tier 4: Severe QP saturation (180s 1080p60 -> 20 MB @ 725k, BPP=0.0058)
        val tier4Plan = FfmpegMath.calculateAdaptiveTwoPassPlan(
            targetMb = 20.0,
            durationSec = 180.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            width = 1920,
            height = 1080,
            resolution = ResolutionOption.ORIGINAL,
            fpsOption = FpsOption.ORIGINAL,
            sourceFps = 60.0
        )
        assertEquals(4, tier4Plan.stress.tier)

        // Tier 5: Extreme starvation (240s 1080p60 -> 20 MB @ 512k, BPP=0.0041)
        val tier5Plan = FfmpegMath.calculateAdaptiveTwoPassPlan(
            targetMb = 20.0,
            durationSec = 240.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            width = 1920,
            height = 1080,
            resolution = ResolutionOption.ORIGINAL,
            fpsOption = FpsOption.ORIGINAL,
            sourceFps = 60.0
        )
        assertEquals(5, tier5Plan.stress.tier)

        // Tier 6: Critical QP-51 floor (210s 4K60 -> 20 MB, BPP=0.0012) & audio-choked (300s 1080p -> 5 MB)
        val tier64k60Plan = FfmpegMath.calculateAdaptiveTwoPassPlan(
            targetMb = 20.0,
            durationSec = 210.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            width = 3840,
            height = 2160,
            resolution = ResolutionOption.ORIGINAL,
            fpsOption = FpsOption.ORIGINAL,
            sourceFps = 60.0
        )
        assertEquals(6, tier64k60Plan.stress.tier)
        assertEquals(0.085, tier64k60Plan.stress.ffmpegExtraMarginDrop, 1e-6)

        val tier6AudioChoked = FfmpegMath.calculateAdaptiveTwoPassPlan(
            targetMb = 5.0,
            durationSec = 300.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            width = 1920,
            height = 1080,
            resolution = ResolutionOption.ORIGINAL,
            fpsOption = FpsOption.ORIGINAL,
            sourceFps = 30.0
        )
        assertEquals(6, tier6AudioChoked.stress.tier)
        assertTrue("Expected critical starvation to trim 128k audio share (got ${tier6AudioChoked.audioBitrateKbps}k)", tier6AudioChoked.audioBitrateKbps < 128)
        val totalEstimatedMb = ((tier6AudioChoked.videoBitrateKbps + tier6AudioChoked.audioBitrateKbps) * 300.0) / 8000.0
        assertTrue("Expected total estimated MB ($totalEstimatedMb) strictly below 5.0 MB", totalEstimatedMb < 5.0)
    }

    @Test
    fun smartAspectRatioScalingHandlesUnusualAndAnamorphicRatios() {
        // 1) Tall / Ultra-tall phone & scroll portrait (taller than 9:16) -> cap long vertical edge to maxLong
        assertEquals("scale=-2:1920", FfmpegMath.buildScaleFilter(1264, 2736, ResolutionOption.P1080, false))
        assertEquals(888 to 1920, FfmpegMath.resolveEffectiveOutputDimensions(1264, 2736, ResolutionOption.P1080))
        assertEquals("scale=-2:1920", FfmpegMath.buildScaleFilter(1080, 2400, ResolutionOption.P1080, false))
        assertEquals(864 to 1920, FfmpegMath.resolveEffectiveOutputDimensions(1080, 2400, ResolutionOption.P1080))
        assertEquals("scale=-2:1280", FfmpegMath.buildScaleFilter(1080, 2400, ResolutionOption.P720, false))
        assertEquals(576 to 1280, FfmpegMath.resolveEffectiveOutputDimensions(1080, 2400, ResolutionOption.P720))
        assertEquals("scale=-2:1280", FfmpegMath.buildScaleFilter(1080, 3240, ResolutionOption.P720, false))
        assertEquals(426 to 1280, FfmpegMath.resolveEffectiveOutputDimensions(1080, 3240, ResolutionOption.P720))

        // 2) Standard / social portrait (9:16, 4:5, 3:4, 2:3) -> cap short horizontal edge
        assertNull(FfmpegMath.buildScaleFilter(1080, 1920, ResolutionOption.P1080, false))
        assertEquals("scale=720:-2", FfmpegMath.buildScaleFilter(1080, 1920, ResolutionOption.P720, false))
        assertEquals("scale=720:-2", FfmpegMath.buildScaleFilter(1080, 1350, ResolutionOption.P720, false))
        assertEquals(720 to 900, FfmpegMath.resolveEffectiveOutputDimensions(1080, 1350, ResolutionOption.P720))

        // 3) Wide / Univisium / CinemaScope / Super-Ultrawide (18:9, 20:9, 21:9, 32:9) -> cap long horizontal edge
        assertEquals("scale=1920:-2", FfmpegMath.buildScaleFilter(2160, 1080, ResolutionOption.P1080, false))
        assertEquals(1920 to 960, FfmpegMath.resolveEffectiveOutputDimensions(2160, 1080, ResolutionOption.P1080))
        assertEquals("scale=1920:-2", FfmpegMath.buildScaleFilter(3840, 1080, ResolutionOption.P1080, false))
        assertEquals(1920 to 540, FfmpegMath.resolveEffectiveOutputDimensions(3840, 1080, ResolutionOption.P1080))
        assertEquals("scale=1280:-2", FfmpegMath.buildScaleFilter(3840, 1080, ResolutionOption.P720, false))

        // 4) Classic / Square / Tablet (1:1, 4:3, 16:10, 16:9) -> cap vertical edge
        assertEquals("scale=-2:720", FfmpegMath.buildScaleFilter(1080, 1080, ResolutionOption.P720, false))
        assertEquals(720 to 720, FfmpegMath.resolveEffectiveOutputDimensions(1080, 1080, ResolutionOption.P720))
        assertEquals("scale=-2:1080", FfmpegMath.buildScaleFilter(1920, 1200, ResolutionOption.P1080, false))
        assertEquals(1728 to 1080, FfmpegMath.resolveEffectiveOutputDimensions(1920, 1200, ResolutionOption.P1080))
        assertEquals("scale=-2:720", FfmpegMath.buildScaleFilter(1440, 1080, ResolutionOption.P720, false))
        assertEquals(960 to 720, FfmpegMath.resolveEffectiveOutputDimensions(1440, 1080, ResolutionOption.P720))

        // 5) Anamorphic non-square pixels (SAR != 1:1) -> square-pixel DAR scaling with setsar=1
        val sar43 = FfmpegMath.parseSampleAspectRatio("4:3")!!
        assertEquals(4.0 / 3.0, sar43, 1e-6)
        assertNull(FfmpegMath.parseSampleAspectRatio("0:1"))
        assertNull(FfmpegMath.parseSampleAspectRatio("N/A"))
        // HDV 1440x1080 SAR 4:3 -> display 1920x1080: 1080p is a no-op, 720p normalizes cleanly to 1280x720
        assertNull(FfmpegMath.buildScaleFilter(1440, 1080, ResolutionOption.P1080, false, sar43))
        assertEquals("scale=1280:720,setsar=1", FfmpegMath.buildScaleFilter(1440, 1080, ResolutionOption.P720, false, sar43))
        assertEquals(1280 to 720, FfmpegMath.resolveEffectiveOutputDimensions(1440, 1080, ResolutionOption.P720, sar43))
        // PAL 16:9 DVD 720x576 SAR 64:45 -> display 1024x576 -> 480p normalizes to 854x480
        val sarPalWide = FfmpegMath.parseSampleAspectRatio("64:45")!!
        assertEquals("scale=854:480,setsar=1", FfmpegMath.buildScaleFilter(720, 576, ResolutionOption.P480, false, sarPalWide))

        // 6) Aspect-ratio classifier detects standard, unusual, and anamorphic formats cleanly
        assertEquals("9:19.5", FfmpegMath.describeAspectRatio(1264, 2736)?.ratioTag)
        assertEquals("9:20", FfmpegMath.describeAspectRatio(1080, 2400)?.ratioTag)
        assertEquals("1:3", FfmpegMath.describeAspectRatio(1080, 3240)?.ratioTag)
        assertEquals("32:9", FfmpegMath.describeAspectRatio(3840, 1080)?.ratioTag)
        assertEquals("21:9", FfmpegMath.describeAspectRatio(3840, 1600)?.ratioTag)
        assertEquals("16:10", FfmpegMath.describeAspectRatio(1920, 1200)?.ratioTag)
        assertEquals("1:1", FfmpegMath.describeAspectRatio(1080, 1080)?.ratioTag)
        val anamorphicDesc = FfmpegMath.describeAspectRatio(1440, 1080, sar43)!!
        assertEquals("16:9", anamorphicDesc.ratioTag)
        assertTrue(anamorphicDesc.isAnamorphic)
        assertEquals(1920, anamorphicDesc.displayWidth)
    }

    @Test
    fun sparseGopKeyframesAlwaysExposePreviousAndNextOptionsEvenBeyondTenSeconds() {
        // 15-second GOP video: keyframes at 0s, 15s, 30s, 45s
        val probe15s = """
            pts_time=0.000000|dts_time=0.000000|flags=K_
            pts_time=15.000000|dts_time=15.000000|flags=K_
            pts_time=30.000000|dts_time=30.000000|flags=K_
            pts_time=45.000000|dts_time=45.000000|flags=K_
        """.trimIndent()

        // Target 16s: next keyframe is 14s away (30s) -> MUST still be offered while prevKf (15s) auto-selects
        val startAt16 = FfmpegMath.parseKeyframePackets(probe15s, targetSec = 16.0, isStart = true)
        assertEquals(15.0, startAt16.prevKf!!, 0.001)
        assertEquals(30.0, startAt16.nextKf!!, 0.001)
        assertEquals(15.45, startAt16.recommendedRawSec!!, 0.001)
        assertTrue("Previous keyframe 0s must be selectable", startAt16.nearbyKeyframes.contains(0.0))
        assertTrue("Auto-selected prevKf 15s must be selectable", startAt16.nearbyKeyframes.contains(15.0))
        assertTrue("Next keyframe 30s (14s away) must be selectable", startAt16.nearbyKeyframes.contains(30.0))
        assertTrue("Subsequent keyframe 45s must be selectable", startAt16.nearbyKeyframes.contains(45.0))

        // Target landing directly on 15s keyframe: MUST still expose both 0s (prev) and 30s (next)
        val exactAt15 = FfmpegMath.parseKeyframePackets(probe15s, targetSec = 15.0, isStart = true)
        assertTrue(exactAt15.nearbyKeyframes.contains(0.0))
        assertTrue(exactAt15.nearbyKeyframes.contains(15.0))
        assertTrue(exactAt15.nearbyKeyframes.contains(30.0))

        // Ultra-sparse 25-second GOP video: target at 5s -> next keyframe is 20s away (25s)
        val probe25s = """
            pts_time=0.000000|dts_time=0.000000|flags=K_
            pts_time=25.000000|dts_time=25.000000|flags=K_
            pts_time=50.000000|dts_time=50.000000|flags=K_
        """.trimIndent()
        val endAt5 = FfmpegMath.parseKeyframePackets(probe25s, targetSec = 5.0, isStart = false)
        assertEquals(0.0, endAt5.prevKf!!, 0.001)
        assertEquals(25.0, endAt5.nextKf!!, 0.001)
        assertEquals(25.0, endAt5.recommendedRawSec!!, 0.001)
        assertTrue("25s keyframe (20s away) must be included in nearby options", endAt5.nearbyKeyframes.contains(25.0))
        assertTrue("50s keyframe must also be included in nearby options", endAt5.nearbyKeyframes.contains(50.0))
    }

    @Test
    fun videoOnlyCrfEnforcesAvSyncGuardsAndAdtsFilterForTransportStreams() {
        val mkvAac = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "anime.mkv",
            baseName = "anime",
            extension = "mkv",
            sizeBytes = 90_000_000L,
            durationSec = 120.0,
            videoCodec = "h264",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p10le",
            audioCodec = "aac",
            audioBitrateKbps = 256
        )
        val mkvSteps = FfmpegMath.buildFfmpegSteps(
            media = mkvAac,
            config = ModeConfigState(mode = ProcessingMode.VIDEO_ONLY_CRF, codec = VideoCodecOption.H264),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "pass"
        )
        val mkvArgs = mkvSteps.single().args
        assertTrue(mkvArgs.contains("-fps_mode"))
        assertTrue(mkvArgs.contains("passthrough"))
        assertTrue(mkvArgs.contains("-avoid_negative_ts"))
        assertTrue(mkvArgs.contains("make_zero"))
        assertTrue(mkvArgs.contains("-max_muxing_queue_size"))
        assertTrue(mkvArgs.contains("1024"))
        assertTrue(mkvArgs.contains("-c:a"))
        assertTrue(mkvArgs.contains("copy"))
        assertFalse("MKV AAC should not force aac_adtstoasc", mkvArgs.contains("aac_adtstoasc"))

        // Transport stream (.ts) with AAC requires aac_adtstoasc when copying into MP4
        val tsAac = mkvAac.copy(fileName = "broadcast.ts", baseName = "broadcast", extension = "ts")
        val tsArgs = FfmpegMath.buildFfmpegSteps(
            media = tsAac,
            config = ModeConfigState(mode = ProcessingMode.VIDEO_ONLY_CRF, codec = VideoCodecOption.H264),
            inputTokenProvider = { "in.ts" },
            outputPath = "out.mp4",
            passLogPrefix = "pass"
        ).single().args
        assertTrue("TS AAC must include aac_adtstoasc for MP4 copy", tsArgs.contains("aac_adtstoasc"))

        // VIDEO_AND_AUDIO_CRF includes aresample=async=1:first_pts=0 for zero A/V drift on pre-cut clips
        val vaArgs = FfmpegMath.buildFfmpegSteps(
            media = mkvAac,
            config = ModeConfigState(mode = ProcessingMode.VIDEO_AND_AUDIO_CRF, codec = VideoCodecOption.H264),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "pass"
        ).single().args
        assertTrue(vaArgs.contains("-af"))
        assertTrue(vaArgs.contains("aresample=async=1:first_pts=0"))
    }

    @Test
    fun manualKeyframeTakesFinalAuthorityAndUsesMkvSafeSeekOffsetWithoutSkewingPreview() {
        val startScan = KeyframePointResult(
            targetSec = 20.0,
            prevKf = 16.0,
            nextKf = 22.0,
            recommendedRawSec = 16.45,
            recommendedDisplay = "00:16.0",
            nearbyKeyframes = listOf(16.0, 18.447, 22.0)
        )
        val endScan = KeyframePointResult(
            targetSec = 40.0,
            prevKf = 36.0,
            nextKf = 42.0,
            recommendedRawSec = 42.0,
            recommendedDisplay = "00:42.0",
            nearbyKeyframes = listOf(36.0, 39.2, 42.0)
        )
        // User manually overrides both start (18.447) and end (39.2) away from auto safe prev/next
        val cfg = ModeConfigState(
            mode = ProcessingMode.TRIM_VIDEO,
            startTimeInput = FfmpegMath.formatKeyframeTime(18.447),
            endTimeInput = FfmpegMath.formatKeyframeTime(39.2),
            trimCutStrategy = TrimCutStrategy.LOSSLESS_KEYFRAME,
            trimTimeChoice = TrimTimeChoice.SNAP_KEYFRAMES,
            trimScan = TrimScanState(panelExpanded = true, startScan = startScan, endScan = endScan),
            selectedStartKfSec = 18.447,
            selectedEndKfSec = 39.2
        )

        // FFmpeg range applies MKV/B-frame-safe seek offset (+0.45s inside [18.447, 22.0)) on the
        // USER'S manual keyframe (never prevKf=16.0), while clipDur stays exact (39.2 - 18.447)!
        val (ffStart, ffEnd, ffDur) = FfmpegMath.resolveTrimRange(cfg, 120.0)
        assertEquals("18.897", ffStart)
        assertEquals("39.200", ffEnd)
        assertEquals(20.753, ffDur!!, 0.001)

        // Preview range exposes exact 18.447 (formats as 00:18.4, matching the chip 1:1!)
        val (prevStart, prevEnd, prevDur) = FfmpegMath.resolveTrimPreviewSeconds(cfg, 120.0)
        assertEquals(18.447, prevStart!!, 0.0001)
        assertEquals(39.2, prevEnd!!, 0.0001)
        assertEquals(20.753, prevDur!!, 0.001)
        assertEquals("00:18.4", FfmpegMath.formatKeyframeTime(prevStart))

        // Adaptive seek offset scales cleanly across 10s, 1s, 0.5s, and 0.0s GOPs
        assertEquals(0.0, FfmpegMath.computeSafeNoAccurateSeekSec(0.0, listOf(0.0, 5.0)), 0.0001)
        assertEquals(10.45, FfmpegMath.computeSafeNoAccurateSeekSec(10.0, listOf(5.0, 10.0, 20.0)), 0.0001)
        assertEquals(5.45, FfmpegMath.computeSafeNoAccurateSeekSec(5.0, listOf(4.0, 5.0, 6.0)), 0.0001)
        assertEquals(5.24, FfmpegMath.computeSafeNoAccurateSeekSec(5.0, listOf(4.5, 5.0, 5.5)), 0.0001)
    }

    @Test
    fun trimPreCutComputesMillimetricSyncOffsetsAndRecoversPriorKeyframeLandings() {
        val movieDur = 7200.0 // 2-hour 4K MKV movie
        val targetCfg = ModeConfigState(
            mode = ProcessingMode.TRIM_VIDEO,
            trimCutStrategy = TrimCutStrategy.PRECISE_REENCODE,
            trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES,
            trimSubMode = TrimSubMode.CRF_AUDIO_COPY,
            startTimeInput = "1:10:00", // 4200.000s
            endTimeInput = "1:12:00"    // 4320.000s (120.000s requested clip)
        )
        assertTrue(FfmpegMath.shouldPreCutTrimForTurboPrep(targetCfg, movieDur))

        // Nearly full-length trim should NOT pre-cut unnecessarily
        val fullMovieCfg = targetCfg.copy(startTimeInput = "00:00.2", endTimeInput = "1:59:59")
        assertFalse(FfmpegMath.shouldPreCutTrimForTurboPrep(fullMovieCfg, movieDur))

        val startScan = KeyframePointResult(
            targetSec = 4200.0,
            prevKf = 4197.420,
            nextKf = 4201.500,
            recommendedRawSec = 4197.870,
            recommendedDisplay = "1:09:57.4",
            nearbyKeyframes = listOf(4193.0, 4197.420, 4201.500)
        )
        val endScan = KeyframePointResult(
            targetSec = 4320.0,
            prevKf = 4318.0,
            nextKf = 4323.180,
            recommendedRawSec = 4323.180,
            recommendedDisplay = "1:12:03.2",
            nearbyKeyframes = listOf(4318.0, 4323.180, 4327.0)
        )
        val bracket = FfmpegMath.resolveTrimPreCutBracket(
            origStartSec = 4200.0,
            origEndSec = 4320.0,
            mediaDurationSec = movieDur,
            startScan = startScan,
            endScan = endScan
        )!!
        assertEquals(4197.420, bracket.safeStartKfSec, 0.0001)
        assertEquals(4323.180, bracket.safeEndKfSec!!, 0.0001)
        assertEquals(125.760, bracket.expectedSpanSec!!, 0.001)
        assertEquals(4201.500, bracket.nextKfAfterStartSec!!, 0.0001)
        assertEquals(listOf(4193.0), bracket.priorStartCandidates)

        // Pre-cut args use MKV-safe -noaccurate_seek (+0.450s inside [4197.420, 4201.500)), -c copy, make_zero
        val mkvPreCutArgs = FfmpegMath.buildTrimPreCutArgs("movie.mkv", "precut.mkv", bracket, hasAudio = true)
        assertTrue(mkvPreCutArgs.contains("-noaccurate_seek"))
        assertEquals("4197.870", mkvPreCutArgs[mkvPreCutArgs.indexOf("-ss") + 1])
        assertEquals("4323.180", mkvPreCutArgs[mkvPreCutArgs.indexOf("-to") + 1])
        assertTrue(mkvPreCutArgs.contains("make_zero"))
        assertFalse("MKV intermediate must not force MP4 +faststart", mkvPreCutArgs.contains("+faststart"))

        val mp4PreCutArgs = FfmpegMath.buildTrimPreCutArgs("movie.mkv", "remux.mp4", bracket, hasAudio = true)
        assertTrue("MP4 remux pre-cut includes +faststart", mp4PreCutArgs.contains("+faststart"))

        // Case 1: Clean alignment (v0 = 0.000) -> exact [2.580, 122.580], duration = 120.000s
        val adjustedClean = FfmpegMath.computeAdjustedTrimConfigAfterPreCut(
            originalTargetConfig = targetCfg,
            bracket = bracket,
            preparedDurationSec = 125.760,
            preparedFirstVideoPtsSec = 0.0
        )!!
        assertEquals("2.580", adjustedClean.startTimeInput)
        assertEquals("122.580", adjustedClean.endTimeInput)

        // Case 2: Leading audio packet preceded video keyframe by 25ms (v0 = +0.025)
        // Adjusted clip shifts by exact +0.025 -> [2.605, 122.605], duration STILL exact 120.000s!
        val adjustedAudioLead = FfmpegMath.computeAdjustedTrimConfigAfterPreCut(
            originalTargetConfig = targetCfg,
            bracket = bracket,
            preparedDurationSec = 125.785,
            preparedFirstVideoPtsSec = 0.025
        )!!
        assertEquals("2.605", adjustedAudioLead.startTimeInput)
        assertEquals("122.605", adjustedAudioLead.endTimeInput)

        // Case 3: Exotic Open-GOP landed on prior keyframe (4193.0 -> span = 130.180s) -> auto-recovers
        // exact offset relative to 4193.0 ([7.000, 127.000]) instead of falling back to the full movie!
        val recoveredPrior = FfmpegMath.computeAdjustedTrimConfigAfterPreCut(
            originalTargetConfig = targetCfg,
            bracket = bracket,
            preparedDurationSec = 130.250,
            preparedFirstVideoPtsSec = 0.083
        )!!
        assertEquals("7.083", recoveredPrior.startTimeInput)
        assertEquals("127.083", recoveredPrior.endTimeInput)

        // Case 4: Truly corrupt demuxer seek index (duration off from every keyframe) -> returns null
        val corruptFallback = FfmpegMath.computeAdjustedTrimConfigAfterPreCut(
            originalTargetConfig = targetCfg,
            bracket = bracket,
            preparedDurationSec = 160.0,
            preparedFirstVideoPtsSec = 0.0
        )
        assertEquals(null, corruptFallback)

        // Case 5: Trim from 00:00 to 00:30 of a 2-hour movie -> no -ss seek needed, only -to!
        val frontOnlyCfg = targetCfg.copy(startTimeInput = "0", endTimeInput = "30")
        assertTrue(FfmpegMath.shouldPreCutTrimForTurboPrep(frontOnlyCfg, movieDur))
        val end30Scan = endScan.copy(targetSec = 30.0, nextKf = 32.5, nearbyKeyframes = listOf(28.0, 32.5, 36.0))
        val frontBracket = FfmpegMath.resolveTrimPreCutBracket(0.0, 30.0, movieDur, null, end30Scan)!!
        assertEquals(0.0, frontBracket.safeStartKfSec, 0.0001)
        assertEquals(32.5, frontBracket.safeEndKfSec!!, 0.0001)
        val frontArgs = FfmpegMath.buildTrimPreCutArgs("movie.mkv", "precut.mkv", frontBracket, hasAudio = true)
        assertFalse("Starting at 0.0 must omit -ss", frontArgs.contains("-ss"))
        assertTrue(frontArgs.contains("-to"))
    }

    @Test
    fun losslessTrimPreservesMkvForTheaterAudioAndTagsHevcMp4WithHvc1() {
        val dummyUri = android.net.Uri.EMPTY
        val mkvHevcDts = MediaInfo(
            uri = dummyUri,
            fileName = "movie_4k_hdr.mkv",
            baseName = "movie_4k_hdr",
            extension = "mkv",
            sizeBytes = 5_000_000_000L,
            durationSec = 3600.0,
            videoCodec = "hevc",
            width = 3840,
            height = 2160,
            pixFmt = "yuv420p10le",
            audioCodec = "dts",
            audioBitrateKbps = 754,
            audioChannels = 6
        )
        val mkvHevcAac = mkvHevcDts.copy(fileName = "clip_aac.mkv", baseName = "clip_aac", audioCodec = "aac", audioBitrateKbps = 256)
        val mp4HevcEac3 = mkvHevcDts.copy(fileName = "clip_eac3.mp4", baseName = "clip_eac3", extension = "mp4", audioCodec = "eac3")

        val fullLosslessCfg = ModeConfigState(
            mode = ProcessingMode.TRIM_VIDEO,
            trimCutStrategy = TrimCutStrategy.LOSSLESS_KEYFRAME,
            trimSubMode = TrimSubMode.FULL_LOSSLESS,
            startTimeInput = "00:01:00",
            endTimeInput = "00:02:00"
        )

        // 1) MKV + HEVC 10-bit + DTS -> stays .mkv losslessly (no MP4 faststart / no invalid mp4a DTS wrap)
        val mkvOutName = FfmpegMath.computeOutputFileName(mkvHevcDts, fullLosslessCfg)
        assertTrue("MKV with DTS must stay .mkv in FULL_LOSSLESS", mkvOutName.endsWith(".mkv"))
        val mkvSteps = FfmpegMath.buildFfmpegSteps(mkvHevcDts, fullLosslessCfg, { "\$IN" }, mkvOutName, "/tmp/p")
        val mkvArgs = mkvSteps.single().args
        assertTrue(mkvArgs.contains("-map") && mkvArgs.contains("0:V:0"))
        assertFalse("MKV output must not include MP4-only -movflags", mkvArgs.contains("-movflags"))
        assertFalse("MKV output must not inject MP4-only hvc1 tag", mkvArgs.contains("hvc1"))

        // 2) MKV + HEVC 10-bit + AAC -> .mp4 WITH -tag:v hvc1 (never hev1!)
        val mp4FromMkvAac = FfmpegMath.computeOutputFileName(mkvHevcAac, fullLosslessCfg)
        assertTrue(mp4FromMkvAac.endsWith(".mp4"))
        val mp4AacArgs = FfmpegMath.buildFfmpegSteps(mkvHevcAac, fullLosslessCfg, { "\$IN" }, mp4FromMkvAac, "/tmp/p").single().args
        assertTrue("HEVC MP4 lossless trim must include -tag:v hvc1", mp4AacArgs.contains("-tag:v") && mp4AacArgs.contains("hvc1"))
        assertTrue(mp4AacArgs.contains("-movflags") && mp4AacArgs.contains("+faststart"))

        // 3) MP4 + HEVC 10-bit + EAC3 -> .mp4 WITH -tag:v hvc1
        val mp4TrimName = FfmpegMath.computeOutputFileName(mp4HevcEac3, fullLosslessCfg)
        assertTrue(mp4TrimName.endsWith(".mp4"))
        val mp4TrimArgs = FfmpegMath.buildFfmpegSteps(mp4HevcEac3, fullLosslessCfg, { "\$IN" }, mp4TrimName, "/tmp/p").single().args
        assertTrue(mp4TrimArgs.contains("-tag:v") && mp4TrimArgs.contains("hvc1"))

        // 4) Trim Sub-mode 2 (VIDEO_LOSSLESS_AUDIO_AAC), REMUX_FORMAT, and AUDIO_ONLY_AAC on HEVC -> all get -tag:v hvc1
        val trimAacCfg = fullLosslessCfg.copy(trimSubMode = TrimSubMode.VIDEO_LOSSLESS_AUDIO_AAC, audioBitrateInput = "256")
        val trimAacArgs = FfmpegMath.buildFfmpegSteps(mkvHevcDts, trimAacCfg, { "\$IN" }, "out.mp4", "/tmp/p").single().args
        assertTrue(trimAacArgs.contains("-tag:v") && trimAacArgs.contains("hvc1"))

        val remuxArgs = FfmpegMath.buildFfmpegSteps(mkvHevcDts, ModeConfigState(mode = ProcessingMode.REMUX_FORMAT), { "\$IN" }, "out.mp4", "/tmp/p").single().args
        assertTrue(remuxArgs.contains("-tag:v") && remuxArgs.contains("hvc1"))

        val audioOnlyArgs = FfmpegMath.buildFfmpegSteps(mkvHevcDts, ModeConfigState(mode = ProcessingMode.AUDIO_ONLY_AAC, audioBitrateInput = "256"), { "\$IN" }, "out.mp4", "/tmp/p").single().args
        assertTrue(audioOnlyArgs.contains("-tag:v") && audioOnlyArgs.contains("hvc1"))
    }

    @Test
    fun estimateAudioBitrateBpsFromPacketsComputesExactOpusBitrate() {
        // Simulate 20ms Opus frames of 320 bytes each -> 320 * 8 / 0.020 = 128,000 bps (128 kbps)
        val opusPackets = (0 until 20).joinToString("\n") { i ->
            val pts = String.format(java.util.Locale.US, "%.6f", i * 0.020)
            "pts_time=$pts|dts_time=$pts|duration_time=0.020000|size=320"
        }
        val bps = FfmpegMath.estimateAudioBitrateBpsFromPackets(opusPackets)
        assertEquals(128_000L, bps)

        // Fallback when duration_time is N/A -> uses PTS span across packets
        val noDurPackets = (0 until 11).joinToString("\n") { i ->
            val pts = String.format(java.util.Locale.US, "%.6f", i * 0.020)
            "pts_time=$pts|dts_time=$pts|duration_time=N/A|size=400"
        }
        val spanBps = FfmpegMath.estimateAudioBitrateBpsFromPackets(noDurPackets)
        assertEquals(160_000L, spanBps)

        assertEquals(null, FfmpegMath.estimateAudioBitrateBpsFromPackets(""))
    }

    @Test
    fun formatCommandForTerminalSanitizesSafAndWorkDirCleanly() {
        val cmd = FfmpegMath.formatCommandForTerminal(
            toolBinary = "ffmpeg",
            args = listOf(
                "-y", "-i", "__FFMPEG_LAZY_INPUT__",
                "-c:v", "libx265", "-pix_fmt", "yuv420p10le",
                "-x265-params", "log-level=warning:pools=+:pass=1:stats=/data/cache/fflab_work_1/ff2pass.log",
                "/data/cache/fflab_work_1/my clip_H265_10bit.mp4"
            ),
            mediaFileName = "my clip.mkv",
            workDirPath = "/data/cache/fflab_work_1",
            inputPlaceholder = "__FFMPEG_LAZY_INPUT__"
        )
        assertEquals(
            "ffmpeg -y -i \"my clip.mkv\" -c:v libx265 -pix_fmt yuv420p10le -x265-params log-level=warning:pools=+:pass=1:stats=ff2pass.log \"my clip_H265_10bit.mp4\"",
            cmd
        )
    }

    @Test
    fun preserveSubtitlesMapsSafelyAcrossMkvMp4WebmAndSkipsBitmapInMp4() {
        val mixedSubs = listOf(
            com.editerya.domain.SubtitleTrackInfo(0, 2, "subrip", "tur"),
            com.editerya.domain.SubtitleTrackInfo(1, 3, "hdmv_pgs_subtitle", "eng"),
            com.editerya.domain.SubtitleTrackInfo(2, 4, "ass", "jpn")
        )
        val mkvWithSubs = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "anime.mkv",
            baseName = "anime",
            extension = "mkv",
            sizeBytes = 500_000_000L,
            durationSec = 1440.0,
            videoCodec = "hevc",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p10le",
            audioCodec = "aac",
            audioBitrateKbps = 256,
            subtitleTracks = mixedSubs
        )

        // 1) Default OFF -> -sn -dn (0 change to existing fast path)
        val offArgs = FfmpegMath.buildFfmpegSteps(
            media = mkvWithSubs,
            config = ModeConfigState(mode = ProcessingMode.VIDEO_ONLY_CRF, preserveSubtitles = false),
            inputTokenProvider = { "\$IN" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertTrue(offArgs.contains("-sn") && offArgs.contains("-dn"))

        // 2) MP4 CRF with preserveSubtitles = true -> maps ONLY text tracks (0:s:0 and 0:s:2) as mov_text, skips PGS (0:s:1)!
        val mp4SubArgs = FfmpegMath.buildFfmpegSteps(
            media = mkvWithSubs,
            config = ModeConfigState(mode = ProcessingMode.VIDEO_ONLY_CRF, preserveSubtitles = true),
            inputTokenProvider = { "\$IN" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertTrue(mp4SubArgs.contains("0:s:0"))
        assertTrue(mp4SubArgs.contains("0:s:2"))
        assertFalse("Bitmap PGS track 0:s:1 must never be mapped into MP4", mp4SubArgs.contains("0:s:1"))
        assertTrue(mp4SubArgs.contains("-c:s") && mp4SubArgs.contains("mov_text"))

        // 3) TRIM_VIDEO FULL_LOSSLESS with preserveSubtitles = true on ASS/PGS source -> keeps .mkv + copies fonts!
        val trimCfg = ModeConfigState(
            mode = ProcessingMode.TRIM_VIDEO,
            trimSubMode = TrimSubMode.FULL_LOSSLESS,
            startTimeInput = "00:01:00",
            endTimeInput = "00:02:00",
            preserveSubtitles = true
        )
        val trimOutName = FfmpegMath.computeOutputFileName(mkvWithSubs, trimCfg)
        assertTrue("Preserving ASS/PGS in FULL_LOSSLESS trim must keep .mkv", trimOutName.endsWith(".mkv"))
        val trimMkvArgs = FfmpegMath.buildFfmpegSteps(mkvWithSubs, trimCfg, { "\$IN" }, trimOutName, "/tmp/p").single().args
        assertTrue(trimMkvArgs.contains("0:s?") && trimMkvArgs.contains("-c:s"))
        assertTrue("MKV with ASS must also copy embedded fonts (0:t?)", trimMkvArgs.contains("0:t?") && trimMkvArgs.contains("-c:t"))
    }

    @Test
    fun remuxMultiFormatAppliesContainerSpecificFlagsAndPopularityOrder() {
        assertEquals(com.editerya.domain.RemuxOutputFormat.MP4, com.editerya.domain.RemuxOutputFormat.entries.first())
        assertTrue(com.editerya.domain.RemuxOutputFormat.MP4.isRecommended)
        assertEquals(com.editerya.domain.RemuxOutputFormat.MKV, com.editerya.domain.RemuxOutputFormat.entries[1])

        val hevcMedia = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "movie.mkv",
            baseName = "movie",
            extension = "mkv",
            sizeBytes = 100_000_000L,
            durationSec = 60.0,
            videoCodec = "hevc",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p",
            audioCodec = "aac"
        )

        // MKV remux must NOT emit ISO-BMFF -movflags or hvc1
        val mkvCfg = ModeConfigState(mode = ProcessingMode.REMUX_FORMAT, remuxFormat = com.editerya.domain.RemuxOutputFormat.MKV)
        assertEquals("movie_Remux.mkv", FfmpegMath.computeOutputFileName(hevcMedia, mkvCfg))
        val mkvArgs = FfmpegMath.buildFfmpegSteps(hevcMedia, mkvCfg, { "\$IN" }, "movie_Remux.mkv", "/tmp/p").single().args
        assertFalse(mkvArgs.contains("-movflags"))
        assertFalse(mkvArgs.contains("hvc1"))

        // MOV remux MUST emit ISO-BMFF -movflags +faststart and hvc1
        val movCfg = ModeConfigState(mode = ProcessingMode.REMUX_FORMAT, remuxFormat = com.editerya.domain.RemuxOutputFormat.MOV)
        assertEquals("movie_Remux.mov", FfmpegMath.computeOutputFileName(hevcMedia, movCfg))
        val movArgs = FfmpegMath.buildFfmpegSteps(hevcMedia, movCfg, { "\$IN" }, "movie_Remux.mov", "/tmp/p").single().args
        assertTrue(movArgs.contains("-movflags") && movArgs.contains("+faststart"))
        assertTrue(movArgs.contains("-tag:v") && movArgs.contains("hvc1"))
        assertEquals("video/mp2t", FfmpegMath.resolveMimeType("clip.ts"))
        assertEquals("video/x-flv", FfmpegMath.resolveMimeType("clip.flv"))
        assertEquals("video/3gpp", FfmpegMath.resolveMimeType("clip.3gp"))
    }

    @Test
    fun embedSubtitlesSoftsubHardsubAndTurboEligibility() {
        val sampleVideo = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "clip.mp4",
            baseName = "clip",
            extension = "mp4",
            sizeBytes = 20_000_000L,
            durationSec = 45.0,
            videoCodec = "h264",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p",
            audioCodec = "aac"
        )
        val cues = listOf(com.editerya.domain.SubtitleCue(1L, 1.0, 4.0, "Merhaba!"))

        // Softsub MP4: -c:v copy, -c:a copy, -c:s mov_text, Turbo = false
        val softCfg = ModeConfigState(
            mode = ProcessingMode.EMBED_SUBTITLES,
            subtitleEmbedMode = com.editerya.domain.SubtitleEmbedMode.SOFTSUB,
            subtitleSoftsubContainer = com.editerya.domain.SubtitleSoftsubContainer.MP4,
            subtitleCues = cues
        )
        assertFalse(com.editerya.domain.supportsMedia3HardwareTurbo(sampleVideo, softCfg))
        assertEquals("clip_Softsub.mp4", FfmpegMath.computeOutputFileName(sampleVideo, softCfg))
        val softArgs = FfmpegMath.buildFfmpegSteps(
            media = sampleVideo,
            config = softCfg,
            inputTokenProvider = { "\$IN" },
            outputPath = "/tmp/clip_Softsub.mp4",
            passLogPrefix = "/tmp/p",
            subtitleFilePath = "/tmp/subtitles.srt"
        ).single().args
        assertTrue(softArgs.contains("/tmp/subtitles.srt"))
        assertTrue(softArgs.contains("-c:s") && softArgs.contains("mov_text"))
        assertTrue(softArgs.contains("-c:v") && softArgs.contains("copy"))

        // Hardsub: ass='...':fontsdir='...', libx264 CRF 16, Turbo = true!
        val hardCfg = ModeConfigState(
            mode = ProcessingMode.EMBED_SUBTITLES,
            subtitleEmbedMode = com.editerya.domain.SubtitleEmbedMode.HARDSUB,
            subtitleCues = cues,
            codec = VideoCodecOption.H264,
            preset = PresetOption.FAST
        )
        assertTrue(com.editerya.domain.supportsMedia3HardwareTurbo(sampleVideo, hardCfg))
        assertEquals("clip_Hardsub_H264_CRF16.mp4", FfmpegMath.computeOutputFileName(sampleVideo, hardCfg))
        val hardArgs = FfmpegMath.buildFfmpegSteps(
            media = sampleVideo,
            config = hardCfg,
            inputTokenProvider = { "\$IN" },
            outputPath = "/tmp/clip_Hardsub_H264_CRF16.mp4",
            passLogPrefix = "/tmp/p",
            subtitleFilePath = "/tmp/subtitles.ass",
            subtitleFontsDirPath = "/tmp/fonts"
        ).single().args
        val vfIdx = hardArgs.indexOf("-vf")
        assertTrue(vfIdx >= 0)
        assertTrue(hardArgs[vfIdx + 1].contains("ass='/tmp/subtitles.ass':fontsdir='/tmp/fonts'"))
        assertTrue(hardArgs.contains("-c:v") && hardArgs.contains("libx264"))
        assertTrue(hardArgs.contains("-c:a") && hardArgs.contains("copy"))
    }

    @Test
    fun lowBitrateRecommendationTriggersSmartResolutionAndExtremeFpsChecks() {
        assertTrue(FfmpegMath.shouldRecommend30Fps720p(699, VideoCodecOption.H264, 60.0))
        assertTrue(FfmpegMath.shouldRecommend30Fps720p(543, VideoCodecOption.H264, 216.0))
        assertTrue(FfmpegMath.shouldRecommend30Fps720p(320, VideoCodecOption.H265, 180.0))
        assertFalse(FfmpegMath.shouldRecommend30Fps720p(700, VideoCodecOption.H264, 600.0))
        assertFalse(FfmpegMath.shouldRecommend30Fps720p(850, VideoCodecOption.H265, 900.0))
        assertEquals(700, FfmpegMath.LOW_BITRATE_RECOMMEND_THRESHOLD_KBPS)

        // 4K 30fps at 2895k -> proactively recommends 1080p; 4K 30fps at 12000k -> stays ORIGINAL
        assertTrue(
            FfmpegMath.shouldRecommend30Fps720p(
                videoBitrateKbps = 2895,
                codec = VideoCodecOption.H264,
                durationSec = 26.0,
                width = 3840,
                height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0
            )
        )
        assertFalse(
            FfmpegMath.shouldRecommend30Fps720p(
                videoBitrateKbps = 12000,
                codec = VideoCodecOption.H264,
                durationSec = 26.0,
                width = 3840,
                height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0
            )
        )
        // 1080p60 at 700k recommends resolution reduction while keeping 60fps
        assertTrue(
            FfmpegMath.shouldRecommend30Fps720p(
                videoBitrateKbps = 700,
                codec = VideoCodecOption.H264,
                durationSec = 60.0,
                width = 1920,
                height = 1080,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 60.0
            )
        )
        // 1080p30 at 2500k has healthy BPP -> stays ORIGINAL
        assertFalse(
            FfmpegMath.shouldRecommend30Fps720p(
                videoBitrateKbps = 2500,
                codec = VideoCodecOption.H264,
                durationSec = 60.0,
                width = 1920,
                height = 1080,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0
            )
        )
        assertEquals("1080p", FfmpegMath.formatRecommendedTargetLabel(FpsOption.ORIGINAL, ResolutionOption.P1080))
        assertEquals("30 FPS · 480p", FfmpegMath.formatRecommendedTargetLabel(FpsOption.FPS_30, ResolutionOption.P480))
        assertEquals(null, FfmpegMath.formatRecommendedTargetLabel(FpsOption.ORIGINAL, ResolutionOption.ORIGINAL))
        assertTrue(
            FfmpegMath.isTargetRecommendationSatisfied(
                selectedFps = FpsOption.ORIGINAL,
                selectedRes = ResolutionOption.P1080,
                recommendedFps = FpsOption.ORIGINAL,
                recommendedRes = ResolutionOption.P1080
            )
        )
        assertFalse(
            FfmpegMath.isTargetRecommendationSatisfied(
                selectedFps = FpsOption.ORIGINAL,
                selectedRes = ResolutionOption.ORIGINAL,
                recommendedFps = FpsOption.ORIGINAL,
                recommendedRes = ResolutionOption.P1080
            )
        )
        listOf(com.editerya.domain.TurkishStrings, com.editerya.domain.EnglishStrings).forEach { strings ->
            val msg = strings.recommendSmartTargetText(2895, "1080p")
            assertTrue(msg.contains("2895k"))
            assertTrue(msg.contains("1080p"))
            assertFalse(msg.contains("700k"))
        }
    }

    @Test
    fun smartTargetSizeRecommendationRespondsToCodecAudioFpsAndResolutionChanges() {
        val media1080p60 = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "clip60.mp4",
            baseName = "clip60",
            extension = "mp4",
            sizeBytes = 90_000_000L,
            durationSec = 60.0,
            videoCodec = "h264",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p",
            audioCodec = "aac",
            audioBitrateKbps = 192,
            fps = 60.0
        )

        // 1) 60s 1080p60 -> 10 MB H.264 @ 128k audio (~1152k): keeps 60 FPS (ORIGINAL) and smartly steps to 720p
        val (fps60sH264, res60sH264) = FfmpegMath.recommendTargetSizeFpsAndResolution(
            media = media1080p60,
            targetMb = 10.0,
            durationSec = 60.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            fpsTouched = false,
            resolutionTouched = false,
            currentFps = FpsOption.ORIGINAL,
            currentResolution = ResolutionOption.ORIGINAL
        )
        assertEquals(FpsOption.ORIGINAL, fps60sH264)
        assertEquals(ResolutionOption.P720, res60sH264)

        // 2) 120s 1080p60 -> 10 MB H.264 @ 128k audio (~512k >= 500k): still preserves 60 FPS by stepping to 480p
        val (fps120sLow, res120sLow) = FfmpegMath.recommendTargetSizeFpsAndResolution(
            media = media1080p60,
            targetMb = 10.0,
            durationSec = 120.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            fpsTouched = false,
            resolutionTouched = false,
            currentFps = FpsOption.ORIGINAL,
            currentResolution = ResolutionOption.ORIGINAL
        )
        assertEquals(FpsOption.ORIGINAL, fps120sLow)
        assertEquals(ResolutionOption.P480, res120sLow)

        // 3) 400s 1080p60 -> 10 MB H.264 @ 64k audio (~128k < 500k, extreme starvation) -> drops to 30 FPS + 480p
        val (fpsVeryLow, resVeryLow) = FfmpegMath.recommendTargetSizeFpsAndResolution(
            media = media1080p60,
            targetMb = 10.0,
            durationSec = 400.0,
            audioBitrateKbps = 64,
            codec = VideoCodecOption.H264,
            fpsTouched = false,
            resolutionTouched = false,
            currentFps = FpsOption.ORIGINAL,
            currentResolution = ResolutionOption.ORIGINAL
        )
        assertEquals(FpsOption.FPS_30, fpsVeryLow)
        assertEquals(ResolutionOption.P480, resVeryLow)

        // 4) 4K 30fps 30s -> 20 MB H.264 (~5 Mbps): proactively pre-selects 1080p while keeping ORIGINAL FPS
        val media4k30 = media1080p60.copy(width = 3840, height = 2160, fps = 30.0)
        val (fps4k30, res4k30) = FfmpegMath.recommendTargetSizeFpsAndResolution(
            media = media4k30,
            targetMb = 20.0,
            durationSec = 30.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            fpsTouched = false,
            resolutionTouched = false,
            currentFps = FpsOption.ORIGINAL,
            currentResolution = ResolutionOption.ORIGINAL
        )
        assertEquals(FpsOption.ORIGINAL, fps4k30)
        assertEquals(ResolutionOption.P1080, res4k30)

        // 5) 4K 60fps 20s -> 20 MB H.264 (~7.5 Mbps): proactively pre-selects 1080p AND keeps 60 FPS (ORIGINAL)
        val media4k60 = media1080p60.copy(width = 3840, height = 2160, fps = 60.0)
        val (fps4k60, res4k60) = FfmpegMath.recommendTargetSizeFpsAndResolution(
            media = media4k60,
            targetMb = 20.0,
            durationSec = 20.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            fpsTouched = false,
            resolutionTouched = false,
            currentFps = FpsOption.ORIGINAL,
            currentResolution = ResolutionOption.ORIGINAL
        )
        assertEquals(FpsOption.ORIGINAL, fps4k60)
        assertEquals(ResolutionOption.P1080, res4k60)

        // 6) 4K 30fps 10s -> 20 MB H.264 (~15 Mbps): abundant bitrate -> stays ORIGINAL (4K)
        val (fps4kAbundant, res4kAbundant) = FfmpegMath.recommendTargetSizeFpsAndResolution(
            media = media4k30,
            targetMb = 20.0,
            durationSec = 10.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            fpsTouched = false,
            resolutionTouched = false,
            currentFps = FpsOption.ORIGINAL,
            currentResolution = ResolutionOption.ORIGINAL
        )
        assertEquals(FpsOption.ORIGINAL, fps4kAbundant)
        assertEquals(ResolutionOption.ORIGINAL, res4kAbundant)

        // 7) Locking FPS to Original (60fps) preserves user choice while still adapting untouched resolution
        val (fpsLocked60, resAdapted60) = FfmpegMath.recommendTargetSizeFpsAndResolution(
            media = media1080p60,
            targetMb = 10.0,
            durationSec = 150.0,
            audioBitrateKbps = 128,
            codec = VideoCodecOption.H264,
            fpsTouched = true,
            resolutionTouched = false,
            currentFps = FpsOption.ORIGINAL,
            currentResolution = ResolutionOption.ORIGINAL
        )
        assertEquals(FpsOption.ORIGINAL, fpsLocked60)
        assertEquals(ResolutionOption.P480, resAdapted60)

        // 8) resolveEffectiveTargetSizeAudioBitrateKbps honors explicit user input & caps blank fallback to source
        val lowAudioMedia = media1080p60.copy(audioBitrateKbps = 96)
        assertEquals(
            96,
            FfmpegMath.resolveEffectiveTargetSizeAudioBitrateKbps(
                media = lowAudioMedia,
                config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, audioBitrateInput = ""),
                targetMb = 20.0
            )
        )
        assertEquals(
            64,
            FfmpegMath.resolveEffectiveTargetSizeAudioBitrateKbps(
                media = lowAudioMedia,
                config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, audioBitrateInput = "64"),
                targetMb = 20.0
            )
        )
    }

    @Test
    fun extractAudioFlacSupportsCopy16BitAnd24BitSources() {
        val flacSource = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "concert.mkv",
            baseName = "concert",
            extension = "mkv",
            sizeBytes = 50_000_000L,
            durationSec = 120.0,
            videoCodec = "h264",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p",
            audioCodec = "flac",
            audioBitsPerRawSample = 24,
            audioSampleFmt = "s32"
        )
        val pcm24Source = flacSource.copy(
            fileName = "master_24bit.mkv",
            baseName = "master_24bit",
            audioCodec = "pcm_s24le",
            audioBitsPerRawSample = 24,
            audioSampleFmt = "s32"
        )
        val aac16Source = flacSource.copy(
            fileName = "clip_aac.mp4",
            baseName = "clip_aac",
            extension = "mp4",
            audioCodec = "aac",
            audioBitsPerRawSample = null,
            audioSampleFmt = "fltp"
        )
        val flacCfg = ModeConfigState(
            mode = ProcessingMode.EXTRACT_AUDIO,
            audioExtractFormat = com.editerya.domain.AudioExtractFormat.FLAC
        )

        assertTrue(pcm24Source.is24BitCapableAudioSource)
        assertFalse(aac16Source.is24BitCapableAudioSource)
        assertEquals("audio/flac", FfmpegMath.resolveMimeType("concert_Audio.flac"))

        // 1) Already FLAC -> lossless stream copy (-c:a copy)
        assertEquals("concert_Audio.flac", FfmpegMath.computeOutputFileName(flacSource, flacCfg))
        val copyArgs = FfmpegMath.buildFfmpegSteps(flacSource, flacCfg, { "\$IN" }, "concert_Audio.flac", "/tmp/p").single().args
        assertTrue(copyArgs.contains("-c:a") && copyArgs.contains("copy"))
        assertFalse(copyArgs.contains("-sample_fmt"))

        // 2) 24-bit PCM/TrueHD/ALAC source -> FLAC 24-bit (-c:a flac -sample_fmt s32)
        val hiResArgs = FfmpegMath.buildFfmpegSteps(pcm24Source, flacCfg, { "\$IN" }, "master_24bit_Audio.flac", "/tmp/p").single().args
        assertTrue(hiResArgs.contains("-c:a") && hiResArgs.contains("flac"))
        assertEquals("s32", hiResArgs[hiResArgs.indexOf("-sample_fmt") + 1])

        // 3) Standard AAC source -> FLAC 16-bit (-c:a flac -sample_fmt s16)
        val stdArgs = FfmpegMath.buildFfmpegSteps(aac16Source, flacCfg, { "\$IN" }, "clip_aac_Audio.flac", "/tmp/p").single().args
        assertTrue(stdArgs.contains("-c:a") && stdArgs.contains("flac"))
        assertEquals("s16", stdArgs[stdArgs.indexOf("-sample_fmt") + 1])
    }

    @Test
    fun otherCategoryMenuOrderPlacesSmartSubtitlesExtractAudioRemuxFirst() {
        val otherModes = ProcessingMode.entries.filter { it.category == com.editerya.domain.ModeCategory.OTHER }
        assertEquals(
            listOf(
                ProcessingMode.EMBED_SUBTITLES,
                ProcessingMode.EXTRACT_AUDIO,
                ProcessingMode.REMUX_FORMAT,
                ProcessingMode.AUDIO_ONLY_AAC,
                ProcessingMode.VIDEO_ONLY_CRF,
                ProcessingMode.VIDEO_AND_AUDIO_CRF,
                ProcessingMode.CUSTOM_COMMAND
            ),
            otherModes
        )
    }

    @Test
    fun twoPassLocksBothPassesToVfrAndExplicitStreamMapsOnOriginalFps() {
        val media = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "phone_vfr.mp4",
            baseName = "phone_vfr",
            extension = "mp4",
            sizeBytes = 60_000_000L,
            durationSec = 90.0,
            videoCodec = "h264",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p",
            audioCodec = "aac",
            fps = 40.375,
            rFrameRate = 60.0
        )

        val origSteps = FfmpegMath.buildFfmpegSteps(
            media = media,
            config = ModeConfigState(
                mode = ProcessingMode.DISCORD_20MB,
                codec = VideoCodecOption.H264,
                fps = FpsOption.ORIGINAL,
                audioBitrateInput = "128"
            ),
            inputTokenProvider = { "saf:1" },
            outputPath = "/tmp/out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertEquals(2, origSteps.size)
        // Both passes must share -fps_mode vfr + -map 0:V:0 so Pass 1 (-f null) and Pass 2 (.mp4)
        // never diverge on VFR frame count or cover-art stream indices.
        assertTrue(origSteps[0].args.contains("-map") && origSteps[0].args.contains("0:V:0"))
        assertFalse(origSteps[0].args.contains("0:a:0?"))
        assertTrue(origSteps[0].args.contains("-fps_mode") && origSteps[0].args.contains("vfr"))
        assertTrue(origSteps[1].args.contains("-map") && origSteps[1].args.contains("0:V:0"))
        assertTrue(origSteps[1].args.contains("0:a:0?"))
        assertTrue(origSteps[1].args.contains("-fps_mode") && origSteps[1].args.contains("vfr"))

        // Silent source must omit -map 0:a:0? on Pass 2 and emit -an
        val silentSteps = FfmpegMath.buildFfmpegSteps(
            media = media.copy(audioCodec = null),
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, fps = FpsOption.ORIGINAL),
            inputTokenProvider = { "saf:1" },
            outputPath = "/tmp/out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertFalse(silentSteps[1].args.contains("0:a:0?"))
        assertTrue(silentSteps[1].args.contains("-an"))

        // Forced 30 FPS (-r 30) must NEVER emit -fps_mode vfr (contradictory in FFmpeg)
        val fps30Steps = FfmpegMath.buildFfmpegSteps(
            media = media,
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, fps = FpsOption.FPS_30),
            inputTokenProvider = { "saf:1" },
            outputPath = "/tmp/out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertTrue(fps30Steps[0].args.contains("-r") && fps30Steps[0].args.contains("30"))
        assertTrue(fps30Steps[1].args.contains("-r") && fps30Steps[1].args.contains("30"))
        assertFalse(fps30Steps[0].args.contains("-fps_mode"))
        assertFalse(fps30Steps[1].args.contains("-fps_mode"))
    }

    @Test
    fun twoPassH265OverridesX265FpsOnlyWhenVfrRateMismatchExists() {
        val cfrMedia = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "cfr.mp4",
            baseName = "cfr",
            extension = "mp4",
            sizeBytes = 60_000_000L,
            durationSec = 90.0,
            videoCodec = "hevc",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p",
            audioCodec = "aac",
            fps = 30.0,
            rFrameRate = 30.0
        )
        assertFalse(cfrMedia.hasVfrRateMismatch)
        val cfrSteps = FfmpegMath.buildFfmpegSteps(
            media = cfrMedia,
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, codec = VideoCodecOption.H265, fps = FpsOption.ORIGINAL),
            inputTokenProvider = { "saf:1" },
            outputPath = "/tmp/out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertFalse(cfrSteps[0].args.any { it.contains(":fps=") })
        assertFalse(cfrSteps[1].args.any { it.contains(":fps=") })

        // Android VFR camera (avg=40.375, r_frame_rate=60/1) -> both passes receive :fps=40.375
        val vfrCamera = cfrMedia.copy(fps = 40.375, rFrameRate = 60.0)
        assertTrue(vfrCamera.hasVfrRateMismatch)
        val vfrSteps = FfmpegMath.buildFfmpegSteps(
            media = vfrCamera,
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, codec = VideoCodecOption.H265, fps = FpsOption.ORIGINAL),
            inputTokenProvider = { "saf:1" },
            outputPath = "/tmp/out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertTrue(vfrSteps[0].args.contains("log-level=warning:pools=+:open-gop=0:repeat-headers=1:pass=1:stats=/tmp/p.log:fps=40.375"))
        assertTrue(vfrSteps[1].args.contains("log-level=warning:pools=+:open-gop=0:repeat-headers=1:pass=2:stats=/tmp/p.log:fps=40.375"))

        // 1000-tbr MKV/WebM VFR (avg=30.0, r_frame_rate=1000/1) -> clean integer :fps=30
        val vfrMkv = cfrMedia.copy(fps = 30.0, rFrameRate = 1000.0)
        assertTrue(vfrMkv.hasVfrRateMismatch)
        val mkvSteps = FfmpegMath.buildFfmpegSteps(
            media = vfrMkv,
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, codec = VideoCodecOption.H265, fps = FpsOption.ORIGINAL),
            inputTokenProvider = { "saf:1" },
            outputPath = "/tmp/out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertTrue(mkvSteps[0].args.contains("log-level=warning:pools=+:open-gop=0:repeat-headers=1:pass=1:stats=/tmp/p.log:fps=30"))
        assertTrue(mkvSteps[1].args.contains("log-level=warning:pools=+:open-gop=0:repeat-headers=1:pass=2:stats=/tmp/p.log:fps=30"))

        // Forced 30 FPS (-r 30) already normalizes CFR framerate -> omit :fps=
        val forced30Steps = FfmpegMath.buildFfmpegSteps(
            media = vfrCamera,
            config = ModeConfigState(mode = ProcessingMode.DISCORD_20MB, codec = VideoCodecOption.H265, fps = FpsOption.FPS_30),
            inputTokenProvider = { "saf:1" },
            outputPath = "/tmp/out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertFalse(forced30Steps[0].args.any { it.contains(":fps=") })
        assertFalse(forced30Steps[1].args.any { it.contains(":fps=") })
    }

    @Test
    fun resolveVideoFrameRatesHandlesMp4Vfr1000TbrAndMatroskaDefaultDuration() {
        // 1) Normal CFR MP4
        val (cfrAvg, cfrR) = FfmpegMath.resolveVideoFrameRates("30000/1001", "30000/1001", containerExt = "mp4")
        assertEquals(29.970029, cfrAvg!!, 0.001)
        assertEquals(29.970029, cfrR!!, 0.001)

        // 2) Android VFR MP4 (r_frame_rate=120/1, avg=42/1)
        val (vfrAvg, vfrR) = FfmpegMath.resolveVideoFrameRates("42/1", "120/1", containerExt = "mp4")
        assertEquals(42.0, vfrAvg!!, 0.001)
        assertEquals(120.0, vfrR!!, 0.001)

        // 3) 1000-tbr WebM/MKV (raw r_frame_rate must NOT be discarded by 240-fps cap!)
        val (webmAvg, webmR) = FfmpegMath.resolveVideoFrameRates("30/1", "1000/1", containerExt = "webm")
        assertEquals(30.0, webmAvg!!, 0.001)
        assertEquals(1000.0, webmR!!, 0.001)

        // 4) MKV DefaultDuration header reporting avg==r==60 while actual frameCount/dur = 36 fps
        val (mkvAvg, mkvR) = FfmpegMath.resolveVideoFrameRates(
            avgFrameRateRaw = "60/1",
            rFrameRateRaw = "60/1",
            frameCount = 216L,
            durationSec = 6.0,
            containerExt = "mkv"
        )
        assertEquals(36.0, mkvAvg!!, 0.001)
        assertEquals(60.0, mkvR!!, 0.001)

        // 5) Locale-safe x265 fps formatting
        assertEquals("42", FfmpegMath.formatX265Fps(42.0))
        assertEquals("29.97", FfmpegMath.formatX265Fps(29.97002997))
        assertEquals("40.375", FfmpegMath.formatX265Fps(40.375))
    }

    @Test
    fun preciseTrim4kHevc10BitMkvWith29SubtitlesAndEac3UsesMkvCopyAndPreservesHdrAndClosedGop() {
        val twentyNineSubs = (0 until 29).map { idx ->
            com.editerya.domain.SubtitleTrackInfo(idx, idx + 2, "subrip", if (idx == 0) "tur" else "eng")
        }
        val masterDisplay = FfmpegMath.parseMasteringDisplayToX265(
            greenXRaw = "13250/50000",
            greenYRaw = "34500/50000",
            blueXRaw = "7500/50000",
            blueYRaw = "3000/50000",
            redXRaw = "34000/50000",
            redYRaw = "16000/50000",
            whiteXRaw = "15635/50000",
            whiteYRaw = "16450/50000",
            maxLumRaw = "1000/1",
            minLumRaw = "50/10000"
        )
        assertEquals("G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,50)", masterDisplay)

        val sampleHdrMkv = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "SampleFilm (2160p NV 10bit).mkv",
            baseName = "SampleFilm (2160p NV 10bit)",
            extension = "mkv",
            sizeBytes = 6_500_000_000L,
            durationSec = 7362.4,
            videoCodec = "hevc",
            width = 3840,
            height = 1600,
            pixFmt = "yuv420p10le",
            audioCodec = "eac3",
            audioBitrateKbps = 768,
            videoProfile = "Main 10",
            colorTransfer = "smpte2084",
            colorSpace = "bt2020nc",
            colorPrimaries = "bt2020",
            colorRange = "tv",
            hdrMasterDisplay = masterDisplay,
            hdrMaxCll = "1000,400",
            bitsPerRawSample = 10,
            subtitleTracks = twentyNineSubs
        )

        // 1) Precise Trim (CRF_AUDIO_COPY) WITH 29 subtitles -> outputs .mkv, uses -c:s copy (ZERO mov_text OOM!),
        //    preserves closed-GOP main10 + HDR10 VUI/SEI, and avoids MP4-only tags/faststart.
        val trimCopyWithSubs = ModeConfigState(
            mode = ProcessingMode.TRIM_VIDEO,
            trimCutStrategy = TrimCutStrategy.PRECISE_REENCODE,
            trimSubMode = TrimSubMode.CRF_AUDIO_COPY,
            codec = VideoCodecOption.H265,
            bitDepth = BitDepthOption.BIT_10,
            fps = FpsOption.FPS_30,
            resolution = ResolutionOption.P720,
            preset = PresetOption.FAST,
            startTimeInput = "01:29.8",
            endTimeInput = "02:26.3",
            preserveSubtitles = true
        )
        val outWithSubs = FfmpegMath.computeOutputFileName(sampleHdrMkv, trimCopyWithSubs)
        assertTrue("MKV with 29 subtitles must stay .mkv (not .mp4 mov_text)", outWithSubs.endsWith(".mkv"))
        assertFalse(com.editerya.domain.supportsMedia3HardwareTurbo(sampleHdrMkv, trimCopyWithSubs))

        val argsWithSubs = FfmpegMath.buildFfmpegSteps(
            media = sampleHdrMkv,
            config = trimCopyWithSubs,
            inputTokenProvider = { "\$IN" },
            outputPath = outWithSubs,
            passLogPrefix = "/tmp/p"
        ).single().args
        assertTrue(argsWithSubs.contains("-map") && argsWithSubs.contains("0:s?"))
        assertTrue(argsWithSubs.contains("-c:s") && argsWithSubs.contains("copy"))
        assertFalse("Must never encode 29 MKV subs to mov_text", argsWithSubs.contains("mov_text"))
        assertFalse("MKV must not include MP4-only hvc1 tag", argsWithSubs.contains("hvc1"))
        assertFalse("MKV must not include MP4-only -movflags", argsWithSubs.contains("-movflags"))
        assertTrue(argsWithSubs.contains("-avoid_negative_ts") && argsWithSubs.contains("make_zero"))
        assertTrue(argsWithSubs.contains("-profile:v") && argsWithSubs.contains("main10"))
        assertTrue(argsWithSubs.contains("-color_primaries") && argsWithSubs.contains("bt2020"))
        assertTrue(argsWithSubs.contains("-color_trc") && argsWithSubs.contains("smpte2084"))
        assertTrue(argsWithSubs.contains("-colorspace") && argsWithSubs.contains("bt2020nc"))
        val x265Idx = argsWithSubs.indexOf("-x265-params")
        assertTrue(x265Idx >= 0)
        val x265Str = argsWithSubs[x265Idx + 1]
        assertTrue(x265Str.contains("open-gop=0:repeat-headers=1"))
        assertTrue(x265Str.contains("colorprim=bt2020"))
        assertTrue(x265Str.contains("transfer=smpte2084"))
        assertTrue(x265Str.contains("colormatrix=bt2020nc"))
        assertTrue(x265Str.contains("hdr10=1:hdr10-opt=1"))
        assertTrue(x265Str.contains("master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,50)"))
        assertTrue(x265Str.contains("max-cll=1000,400"))

        // 2) Precise Trim (CRF_AUDIO_COPY) WITHOUT subtitles -> MKV+eac3 STILL stays .mkv so Android HW
        //    never chokes on broken MP4 eac3 frame size (`track 1: codec frame size is not set`).
        val trimCopyNoSubs = trimCopyWithSubs.copy(preserveSubtitles = false)
        assertTrue(FfmpegMath.computeOutputFileName(sampleHdrMkv, trimCopyNoSubs).endsWith(".mkv"))

        // 3) Precise Trim (CRF_AUDIO_AAC) WITHOUT subtitles -> transcodes audio to AAC, so .mp4 IS valid
        //    with -tag:v hvc1, -movflags +faststart, -af aresample=async=1:first_pts=0, and closed-GOP!
        val trimAacNoSubs = trimCopyNoSubs.copy(trimSubMode = TrimSubMode.CRF_AUDIO_AAC)
        val aacOut = FfmpegMath.computeOutputFileName(sampleHdrMkv, trimAacNoSubs)
        assertTrue(aacOut.endsWith(".mp4"))
        val aacArgs = FfmpegMath.buildFfmpegSteps(
            media = sampleHdrMkv,
            config = trimAacNoSubs,
            inputTokenProvider = { "\$IN" },
            outputPath = aacOut,
            passLogPrefix = "/tmp/p"
        ).single().args
        assertTrue(aacArgs.contains("-tag:v") && aacArgs.contains("hvc1"))
        assertTrue(aacArgs.contains("-movflags") && aacArgs.contains("+faststart"))
        assertTrue(aacArgs.contains("-af") && aacArgs.contains("aresample=async=1:first_pts=0"))
        assertTrue(aacArgs.contains("-avoid_negative_ts") && aacArgs.contains("make_zero"))

        // 4) Explicit HDR10 -> 8-bit SDR with tonemap enabled: downscales first, then zscale+tonemap -> BT.709!
        val trimHdrTo8Bit = trimAacNoSubs.copy(bitDepth = BitDepthOption.BIT_8)
        val hdrToSdrArgs = FfmpegMath.buildFfmpegSteps(
            media = sampleHdrMkv,
            config = trimHdrTo8Bit,
            inputTokenProvider = { "\$IN" },
            outputPath = FfmpegMath.computeOutputFileName(sampleHdrMkv, trimHdrTo8Bit),
            passLogPrefix = "/tmp/p",
            enableHdrToSdrTonemap = true
        ).single().args
        val vfIdx = hdrToSdrArgs.indexOf("-vf")
        assertTrue(vfIdx >= 0)
        val vfStr = hdrToSdrArgs[vfIdx + 1]
        assertTrue("Scale must run before HDR->SDR tonemap for speed", vfStr.startsWith("scale=1280:-2,zscale="))
        assertTrue(vfStr.contains("tonemap=tonemap=hable:desat=0"))
        assertTrue(vfStr.endsWith("zscale=p=bt709:t=bt709:m=bt709:r=tv,format=yuv420p"))
        assertTrue(hdrToSdrArgs.contains("-color_primaries") && hdrToSdrArgs.contains("bt709"))
        assertTrue(hdrToSdrArgs.contains("-profile:v") && hdrToSdrArgs.contains("main"))

        // 5) Existing MP4 mov_text subtitles copy losslessly instead of re-encoding mov_text
        val mp4WithMovText = sampleHdrMkv.copy(
            fileName = "clip.mp4",
            baseName = "clip",
            extension = "mp4",
            audioCodec = "aac",
            subtitleTracks = listOf(com.editerya.domain.SubtitleTrackInfo(0, 2, "mov_text", "tur"))
        )
        val mp4CopySubArgs = FfmpegMath.buildFfmpegSteps(
            media = mp4WithMovText,
            config = trimCopyWithSubs,
            inputTokenProvider = { "\$IN" },
            outputPath = FfmpegMath.computeOutputFileName(mp4WithMovText, trimCopyWithSubs),
            passLogPrefix = "/tmp/p"
        ).single().args
        val csIdx = mp4CopySubArgs.indexOf("-c:s")
        assertTrue(csIdx >= 0 && mp4CopySubArgs[csIdx + 1] == "copy")
    }

    @Test
    fun hardwareH264LowBppGuardFlags4kLowBitrateAndAllows1080p2kAndH265() {
        // 4K 30fps H.264 @ 2900 kbps -> must warn
        assertTrue(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 3840, height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 2900,
                codec = VideoCodecOption.H264
            )
        )
        // 2K (1440p) 30fps H.264 @ 2900 kbps -> clean
        assertFalse(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 2560, height = 1440,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 2900,
                codec = VideoCodecOption.H264
            )
        )
        // 1080p 30fps H.264 @ 2900 kbps -> clean
        assertFalse(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 3840, height = 2160,
                resolution = ResolutionOption.P1080,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 2900,
                codec = VideoCodecOption.H264
            )
        )
        // 4K 30fps H.265 @ 2900 kbps -> clean (HEVC 64x64 CTUs handle 4K cleanly)
        assertFalse(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 3840, height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 2900,
                codec = VideoCodecOption.H265
            )
        )
        // 4K 30fps H.264 @ 4800 kbps -> clean (no false alarm)
        assertFalse(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 3840, height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 4800,
                codec = VideoCodecOption.H264,
                durationSec = 24.0
            )
        )
        // Very tight 3-min 1080p 30fps @ 350 kbps -> must warn
        assertTrue(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 1920, height = 1080,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 350,
                codec = VideoCodecOption.H264,
                durationSec = 180.0
            )
        )
        // Healthy 90s 1080p 30fps @ 750 kbps -> clean (no false alarm)
        assertFalse(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 1920, height = 1080,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 750,
                codec = VideoCodecOption.H264,
                durationSec = 90.0
            )
        )
        // Short <= 5s clip stays inside a single GOP -> never warns
        assertFalse(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 3840, height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 2900,
                codec = VideoCodecOption.H264,
                durationSec = 4.5
            )
        )
        // Unsimulated fallback ladder (videoBitrateKbps = null) steps down strictly one notch
        assertEquals(ResolutionOption.P1440, FfmpegMath.resolveHardwareH264SafeStepDown(3840, 2160, ResolutionOption.ORIGINAL))
        assertEquals(ResolutionOption.P1080, FfmpegMath.resolveHardwareH264SafeStepDown(2560, 1440, ResolutionOption.ORIGINAL))
        assertEquals(ResolutionOption.P720, FfmpegMath.resolveHardwareH264SafeStepDown(1920, 1080, ResolutionOption.ORIGINAL))
        assertEquals(ResolutionOption.P480, FfmpegMath.resolveHardwareH264SafeStepDown(1280, 720, ResolutionOption.ORIGINAL))
        assertEquals(null, FfmpegMath.resolveHardwareH264SafeStepDown(854, 480, ResolutionOption.ORIGINAL))
    }

    @Test
    fun hardwareH264OverflowCovers480pTo4kFpsDurationsTargetMbAndSimulatedStepDown() {
        // 1) 4K 30fps vs 60fps @ 20 MB (24s, ~6272 kbps): 30fps is clean, 60fps overflows and 2K clears it
        assertFalse(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 3840, height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 6272,
                codec = VideoCodecOption.H264,
                durationSec = 24.0,
                targetMb = 20.0
            )
        )
        assertTrue(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 3840, height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 60.0,
                videoBitrateKbps = 6272,
                codec = VideoCodecOption.H264,
                durationSec = 24.0,
                targetMb = 20.0
            )
        )
        assertEquals(
            ResolutionOption.P1440,
            FfmpegMath.resolveHardwareH264SafeStepDown(
                width = 3840, height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 60.0,
                videoBitrateKbps = 6272,
                durationSec = 24.0,
                targetMb = 20.0
            )
        )

        // 2) 4K 30fps @ 2900 kbps (24s -> 10 MB): 2K clears overflow -> suggests P1440 (2K)
        assertEquals(
            ResolutionOption.P1440,
            FfmpegMath.resolveHardwareH264SafeStepDown(
                width = 3840, height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 2900,
                durationSec = 24.0,
                targetMb = 10.0
            )
        )

        // 3) 4K 30fps @ 1200 kbps (60s -> 10 MB): 2K still overflows, 1080p clears -> skips 2K, suggests P1080
        assertTrue(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 3840, height = 2160,
                resolution = ResolutionOption.P1440,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 1200,
                codec = VideoCodecOption.H264,
                durationSec = 60.0,
                targetMb = 10.0
            )
        )
        assertEquals(
            ResolutionOption.P1080,
            FfmpegMath.resolveHardwareH264SafeStepDown(
                width = 3840, height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 1200,
                durationSec = 60.0,
                targetMb = 10.0
            )
        )

        // 4) 4K 30fps @ 500 kbps (5 min -> 20 MB): 2K & 1080p still overflow -> skips straight to P720
        assertEquals(
            ResolutionOption.P720,
            FfmpegMath.resolveHardwareH264SafeStepDown(
                width = 3840, height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 500,
                durationSec = 300.0,
                targetMb = 20.0
            )
        )

        // 5) 1080p 60fps vs 30fps @ 1152 kbps (60s -> 10 MB): 30fps is clean, 60fps overflows -> suggests P720
        assertFalse(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 1920, height = 1080,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.FPS_30,
                sourceFps = 60.0,
                videoBitrateKbps = 1152,
                codec = VideoCodecOption.H264,
                durationSec = 60.0,
                targetMb = 10.0
            )
        )
        assertTrue(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 1920, height = 1080,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 60.0,
                videoBitrateKbps = 1152,
                codec = VideoCodecOption.H264,
                durationSec = 60.0,
                targetMb = 10.0
            )
        )
        assertEquals(
            ResolutionOption.P720,
            FfmpegMath.resolveHardwareH264SafeStepDown(
                width = 1920, height = 1080,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 60.0,
                videoBitrateKbps = 1152,
                durationSec = 60.0,
                targetMb = 10.0
            )
        )

        // 6) Multi-GOP long-video pressure: 1080p 30fps @ 760 kbps is clean at 30s, but overflows at 180s (20 MB)
        assertFalse(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 1920, height = 1080,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 760,
                codec = VideoCodecOption.H264,
                durationSec = 30.0,
                targetMb = 20.0
            )
        )
        assertTrue(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 1920, height = 1080,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 760,
                codec = VideoCodecOption.H264,
                durationSec = 180.0,
                targetMb = 20.0
            )
        )

        // 7) 720p 30fps @ 300 kbps (5 min -> 12 MB): overflows at 720p, 480p clears -> suggests P480
        assertTrue(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 1280, height = 720,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 300,
                codec = VideoCodecOption.H264,
                durationSec = 300.0,
                targetMb = 12.0
            )
        )
        assertEquals(
            ResolutionOption.P480,
            FfmpegMath.resolveHardwareH264SafeStepDown(
                width = 1280, height = 720,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 300,
                durationSec = 300.0,
                targetMb = 12.0
            )
        )

        // 8) 480p healthy vs extreme long-video starvation (fixed header/MV floor):
        assertFalse(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 854, height = 480,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 256,
                codec = VideoCodecOption.H264,
                durationSec = 120.0,
                targetMb = 5.0
            )
        )
        assertTrue(
            FfmpegMath.shouldWarnHardwareH264LowBpp(
                width = 854, height = 480,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 192,
                codec = VideoCodecOption.H264,
                durationSec = 600.0,
                targetMb = 20.0
            )
        )
        assertEquals(
            null,
            FfmpegMath.resolveHardwareH264SafeStepDown(
                width = 1920, height = 1080,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 192,
                durationSec = 600.0,
                targetMb = 20.0
            )
        )
        assertEquals(
            null,
            FfmpegMath.resolveHardwareH264SafeStepDown(
                width = 3840, height = 2160,
                resolution = ResolutionOption.ORIGINAL,
                fpsOption = FpsOption.ORIGINAL,
                sourceFps = 30.0,
                videoBitrateKbps = 107,
                durationSec = 900.0,
                targetMb = 20.0
            )
        )

        // 9) Resolution badge recognizes both 16:9 and CinemaScope/ultrawide long-edge tiers without false 2K on 20:9 phones
        assertEquals("4K", FfmpegMath.formatEffectiveResolutionBadge(3840, 2160, ResolutionOption.ORIGINAL))
        assertEquals("4K", FfmpegMath.formatEffectiveResolutionBadge(3840, 1600, ResolutionOption.ORIGINAL))
        assertEquals("2K", FfmpegMath.formatEffectiveResolutionBadge(2560, 1080, ResolutionOption.ORIGINAL))
        assertEquals("1080p", FfmpegMath.formatEffectiveResolutionBadge(1920, 800, ResolutionOption.ORIGINAL))
        assertEquals("1080p", FfmpegMath.formatEffectiveResolutionBadge(1080, 2400, ResolutionOption.ORIGINAL))
        assertEquals("720p", FfmpegMath.formatEffectiveResolutionBadge(1280, 534, ResolutionOption.ORIGINAL))
        assertEquals("480p", FfmpegMath.formatEffectiveResolutionBadge(854, 480, ResolutionOption.ORIGINAL))
    }

    @Test
    fun ffmpegAacMultichannelDownmixesToStereoAtCompactBitratesAcrossAllModes() {
        // Direct helper coverage: 5.1/7.1 downmix to stereo at <= 192k, cap 7.1 -> 5.1 at > 192k,
        // keep 5.1 intact at >= 256k, and never alter mono/stereo/unknown.
        assertEquals(2, FfmpegMath.resolveSafeAacTargetChannels(6, 64))
        assertEquals(2, FfmpegMath.resolveSafeAacTargetChannels(6, 96))
        assertEquals(2, FfmpegMath.resolveSafeAacTargetChannels(6, 128))
        assertEquals(2, FfmpegMath.resolveSafeAacTargetChannels(6, 192))
        assertEquals(null, FfmpegMath.resolveSafeAacTargetChannels(6, 256))
        assertEquals(null, FfmpegMath.resolveSafeAacTargetChannels(6, 384))
        assertEquals(2, FfmpegMath.resolveSafeAacTargetChannels(8, 96))
        assertEquals(6, FfmpegMath.resolveSafeAacTargetChannels(8, 384))
        assertEquals(null, FfmpegMath.resolveSafeAacTargetChannels(2, 96))
        assertEquals(null, FfmpegMath.resolveSafeAacTargetChannels(1, 96))
        assertEquals(null, FfmpegMath.resolveSafeAacTargetChannels(null, 96))

        val surround51Media = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "surround_10bit_51.mkv",
            baseName = "surround_10bit_51",
            extension = "mkv",
            sizeBytes = 8_066_864L,
            durationSec = 60.0,
            videoCodec = "hevc",
            width = 3840,
            height = 1600,
            pixFmt = "yuv420p10le",
            audioCodec = "eac3",
            fps = 23.976,
            audioBitrateKbps = 640,
            audioChannels = 6
        )

        fun assertHasStereoDownmix(args: List<String>, expectedBitrate: String) {
            val baIdx = args.indexOf("-b:a")
            assertTrue("Expected -b:a $expectedBitrate in $args", baIdx >= 0 && args.getOrNull(baIdx + 1) == expectedBitrate)
            val acIdx = args.indexOf("-ac")
            assertTrue("Expected -ac 2 for 5.1 at $expectedBitrate in $args", acIdx >= 0 && args.getOrNull(acIdx + 1) == "2")
        }

        // 1) Target-size 2-Pass (Custom 10 MB @ 96k AAC -> Pass 2 must emit -ac 2)
        val twoPassSteps = FfmpegMath.buildFfmpegSteps(
            media = surround51Media,
            config = ModeConfigState(
                mode = ProcessingMode.CUSTOM_SIZE,
                targetMbInput = "10",
                audioBitrateInput = "96"
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertEquals(2, twoPassSteps.size)
        assertHasStereoDownmix(twoPassSteps[1].args, "96k")

        // 2) Trim lossless video + AAC 96k
        val trimLosslessSteps = FfmpegMath.buildFfmpegSteps(
            media = surround51Media,
            config = ModeConfigState(
                mode = ProcessingMode.TRIM_VIDEO,
                trimSubMode = TrimSubMode.VIDEO_LOSSLESS_AUDIO_AAC,
                startTimeInput = "00:05.0",
                endTimeInput = "00:25.0",
                audioBitrateInput = "96"
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertHasStereoDownmix(trimLosslessSteps[0].args, "96k")

        // 3) Trim CRF + AAC 96k
        val trimCrfSteps = FfmpegMath.buildFfmpegSteps(
            media = surround51Media,
            config = ModeConfigState(
                mode = ProcessingMode.TRIM_VIDEO,
                trimSubMode = TrimSubMode.CRF_AUDIO_AAC,
                startTimeInput = "00:05.0",
                endTimeInput = "00:25.0",
                audioBitrateInput = "96"
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertHasStereoDownmix(trimCrfSteps[0].args, "96k")

        // 4) Audio-Only AAC 96k
        val audioOnly96 = FfmpegMath.buildFfmpegSteps(
            media = surround51Media,
            config = ModeConfigState(
                mode = ProcessingMode.AUDIO_ONLY_AAC,
                audioBitrateInput = "96"
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertHasStereoDownmix(audioOnly96[0].args, "96k")

        // 4b) Audio-Only AAC 384k on 5.1 preserves original 5.1 surround (no -ac flag)
        val audioOnly384 = FfmpegMath.buildFfmpegSteps(
            media = surround51Media,
            config = ModeConfigState(
                mode = ProcessingMode.AUDIO_ONLY_AAC,
                audioBitrateInput = "384"
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertFalse("5.1 at 384k must preserve surround layout", audioOnly384[0].args.contains("-ac"))

        // 5) Video + Audio CRF @ 96k
        val videoAudioCrfSteps = FfmpegMath.buildFfmpegSteps(
            media = surround51Media,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_AND_AUDIO_CRF,
                audioBitrateInput = "96"
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertHasStereoDownmix(videoAudioCrfSteps[0].args, "96k")

        // 6) Extract Audio -> AAC @ 96k
        val extractAacSteps = FfmpegMath.buildFfmpegSteps(
            media = surround51Media,
            config = ModeConfigState(
                mode = ProcessingMode.EXTRACT_AUDIO,
                audioExtractFormat = com.editerya.domain.AudioExtractFormat.AAC,
                audioBitrateInput = "96"
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.m4a",
            passLogPrefix = "/tmp/p"
        )
        assertHasStereoDownmix(extractAacSteps[0].args, "96k")

        // 7) Stereo input @ 96k does not emit redundant -ac flag
        val stereoMedia = surround51Media.copy(audioChannels = 2)
        val stereoSteps = FfmpegMath.buildFfmpegSteps(
            media = stereoMedia,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_AND_AUDIO_CRF,
                audioBitrateInput = "96"
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertFalse("Stereo input must not emit redundant -ac", stereoSteps[0].args.contains("-ac"))
    }

    @Test
    fun partialSdrColorMetadataCompletesVuiAndScaleMatrixWhilePreservingUnknownAndHdr10() {
        fun assertArgPair(args: List<String>, flag: String, expected: String) {
            val idx = args.indexOf(flag)
            assertTrue("Expected $flag $expected in $args", idx >= 0 && args.getOrNull(idx + 1) == expected)
        }

        // 1) Reported bug case: 10-bit SDR source with only color_space=bt709 & color_range=tv
        //    (color_primaries=unknown, color_transfer=unknown) -> must emit complete BT.709 VUI,
        //    complete x265 color params, and explicit swscale matrix/range on scale filter.
        val partialBt709Media = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "clip_10bit_sdr.mp4",
            baseName = "clip_10bit_sdr",
            extension = "mp4",
            sizeBytes = 60_000_000L,
            durationSec = 45.0,
            videoCodec = "hevc",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p10le",
            videoProfile = "Main 10",
            colorRange = "tv",
            colorSpace = "bt709",
            colorTransfer = "unknown",
            colorPrimaries = "unknown",
            audioCodec = "aac",
            audioBitrateKbps = 192,
            fps = 30.0
        )
        assertFalse("10-bit BT.709 SDR source must not be classified as HDR", partialBt709Media.isHdrVideo)

        val hevc10Steps = FfmpegMath.buildFfmpegSteps(
            media = partialBt709Media,
            config = ModeConfigState(
                mode = ProcessingMode.DISCORD_20MB,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10,
                resolution = ResolutionOption.P720,
                preset = PresetOption.FAST
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        )
        assertEquals(2, hevc10Steps.size)
        for (step in hevc10Steps) {
            val args = step.args
            assertArgPair(args, "-color_primaries", "bt709")
            assertArgPair(args, "-color_trc", "bt709")
            assertArgPair(args, "-colorspace", "bt709")
            assertArgPair(args, "-color_range", "tv")
            val x265Idx = args.indexOf("-x265-params")
            assertTrue("Expected -x265-params in $args", x265Idx >= 0)
            val x265Str = args[x265Idx + 1]
            assertTrue(
                "Expected full BT.709 x265 color params in '$x265Str'",
                x265Str.contains("colorprim=bt709:transfer=bt709:colormatrix=bt709:range=limited")
            )
            val vfIdx = args.indexOf("-vf")
            assertTrue("Expected -vf scale+setparams in $args", vfIdx >= 0)
            assertEquals(
                "scale=-2:720:in_color_matrix=bt709:out_color_matrix=bt709:in_range=tv:out_range=tv," +
                    "setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709:range=tv",
                args[vfIdx + 1]
            )
        }

        // 1b) Partial BT.709 via primaries only with null range -> defaults range to tv/limited + setparams
        val partialPrimOnly = partialBt709Media.copy(
            colorSpace = null,
            colorTransfer = null,
            colorPrimaries = "bt709",
            colorRange = null
        )
        val primOnlyArgs = FfmpegMath.buildFfmpegSteps(
            media = partialPrimOnly,
            config = ModeConfigState(
                mode = ProcessingMode.TRIM_VIDEO,
                trimCutStrategy = TrimCutStrategy.PRECISE_REENCODE,
                trimSubMode = TrimSubMode.CRF_AUDIO_COPY,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10,
                resolution = ResolutionOption.P720,
                startTimeInput = "00:05.0",
                endTimeInput = "00:15.0"
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertArgPair(primOnlyArgs, "-color_primaries", "bt709")
        assertArgPair(primOnlyArgs, "-color_trc", "bt709")
        assertArgPair(primOnlyArgs, "-colorspace", "bt709")
        assertArgPair(primOnlyArgs, "-color_range", "tv")
        assertTrue(
            primOnlyArgs[primOnlyArgs.indexOf("-x265-params") + 1]
                .contains("colorprim=bt709:transfer=bt709:colormatrix=bt709:range=limited")
        )
        assertEquals(
            "scale=-2:720:in_color_matrix=bt709:out_color_matrix=bt709:in_range=tv:out_range=tv," +
                "setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709:range=tv",
            primOnlyArgs[primOnlyArgs.indexOf("-vf") + 1]
        )

        // 1c) Partial SD Rec.601 (smpte170m & bt470bg) complete missing tags, map swscale matrix to bt601, emit setparams
        val smpte170mMedia = partialBt709Media.copy(
            colorSpace = "smpte170m",
            colorPrimaries = "unknown",
            colorTransfer = "unknown",
            colorRange = null
        )
        val smpteArgs = FfmpegMath.buildFfmpegSteps(
            media = smpte170mMedia,
            config = ModeConfigState(
                mode = ProcessingMode.TRIM_VIDEO,
                trimCutStrategy = TrimCutStrategy.PRECISE_REENCODE,
                trimSubMode = TrimSubMode.CRF_AUDIO_AAC,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10,
                resolution = ResolutionOption.P720,
                startTimeInput = "00:05.0",
                endTimeInput = "00:15.0"
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertArgPair(smpteArgs, "-color_primaries", "smpte170m")
        assertArgPair(smpteArgs, "-color_trc", "smpte170m")
        assertArgPair(smpteArgs, "-colorspace", "smpte170m")
        assertArgPair(smpteArgs, "-color_range", "tv")
        assertTrue(
            smpteArgs[smpteArgs.indexOf("-x265-params") + 1]
                .contains("colorprim=smpte170m:transfer=smpte170m:colormatrix=smpte170m:range=limited")
        )
        assertEquals(
            "scale=-2:720:in_color_matrix=bt601:out_color_matrix=bt601:in_range=tv:out_range=tv," +
                "setparams=color_primaries=smpte170m:color_trc=smpte170m:colorspace=smpte170m:range=tv",
            smpteArgs[smpteArgs.indexOf("-vf") + 1]
        )

        val bt470bgPcMedia = partialBt709Media.copy(
            width = 1919,
            height = 1080,
            colorSpace = "bt470bg",
            colorPrimaries = null,
            colorTransfer = null,
            colorRange = "pc"
        )
        val bt470Args = FfmpegMath.buildFfmpegSteps(
            media = bt470bgPcMedia,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertArgPair(bt470Args, "-color_primaries", "bt470bg")
        assertArgPair(bt470Args, "-color_trc", "bt470bg")
        assertArgPair(bt470Args, "-colorspace", "bt470bg")
        assertArgPair(bt470Args, "-color_range", "pc")
        assertTrue(
            bt470Args[bt470Args.indexOf("-x265-params") + 1]
                .contains("colorprim=bt470bg:transfer=bt470bg:colormatrix=bt470bg:range=full")
        )
        assertEquals(
            "scale=trunc(iw/2)*2:trunc(ih/2)*2:in_color_matrix=bt601:out_color_matrix=bt601:in_range=pc:out_range=pc," +
                "setparams=color_primaries=bt470bg:color_trc=bt470bg:colorspace=bt470bg:range=pc",
            bt470Args[bt470Args.indexOf("-vf") + 1]
        )

        // Anamorphic scale puts color options on scale before ,setsar=1
        assertEquals(
            "scale=1280:720:in_color_matrix=bt709:out_color_matrix=bt709:in_range=tv:out_range=tv,setsar=1",
            FfmpegMath.buildScaleFilter(
                width = 1440,
                height = 1080,
                resolution = ResolutionOption.P720,
                needsEvenScale = false,
                sampleAspectRatio = 4.0 / 3.0,
                colorSpace = "bt709",
                colorRange = "tv"
            )
        )

        // 2) All unknown / null color tags -> NEVER fabricate VUI/colr tags, setparams, or scale color options
        val allUnknownMedia = partialBt709Media.copy(
            colorRange = "unknown",
            colorSpace = "unknown",
            colorTransfer = "unknown",
            colorPrimaries = "unknown"
        )
        val unknownSteps = FfmpegMath.buildFfmpegSteps(
            media = allUnknownMedia,
            config = ModeConfigState(
                mode = ProcessingMode.DISCORD_20MB,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10,
                resolution = ResolutionOption.P720
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        )
        for (step in unknownSteps) {
            val args = step.args
            assertFalse(args.contains("-color_primaries"))
            assertFalse(args.contains("-color_trc"))
            assertFalse(args.contains("-colorspace"))
            assertFalse(args.contains("-color_range"))
            val x265Str = args[args.indexOf("-x265-params") + 1]
            assertFalse(x265Str.contains("colorprim="))
            assertFalse(x265Str.contains("transfer="))
            assertFalse(x265Str.contains("colormatrix="))
            assertFalse(x265Str.contains("range="))
            assertEquals("scale=-2:720", args[args.indexOf("-vf") + 1])
        }

        // 3) HDR10 (smpte2084 / bt2020 / bt2020nc) 10-bit path remains fully intact with bt2020 swscale matrix
        //    and setparams (so FFmpeg 9.0.2 writes full MP4 colr box), while HDR10 -> 8-bit tonemap leaves
        //    pre-tonemap scale untouched before zscale!
        val hdr10Media = partialBt709Media.copy(
            width = 3840,
            height = 2160,
            colorPrimaries = "bt2020",
            colorTransfer = "smpte2084",
            colorSpace = "bt2020nc",
            colorRange = "tv",
            hdrMaxCll = "1000,400"
        )
        assertTrue(hdr10Media.isHdrVideo)
        val hdr10Pass2Args = FfmpegMath.buildFfmpegSteps(
            media = hdr10Media,
            config = ModeConfigState(
                mode = ProcessingMode.DISCORD_20MB,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10,
                resolution = ResolutionOption.P1080
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        )[1].args
        assertArgPair(hdr10Pass2Args, "-color_primaries", "bt2020")
        assertArgPair(hdr10Pass2Args, "-color_trc", "smpte2084")
        assertArgPair(hdr10Pass2Args, "-colorspace", "bt2020nc")
        assertArgPair(hdr10Pass2Args, "-color_range", "tv")
        val hdrX265 = hdr10Pass2Args[hdr10Pass2Args.indexOf("-x265-params") + 1]
        assertTrue(hdrX265.contains("colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:range=limited:hdr10=1:hdr10-opt=1:max-cll=1000,400"))
        assertEquals(
            "scale=-2:1080:in_color_matrix=bt2020:out_color_matrix=bt2020:in_range=tv:out_range=tv," +
                "setparams=color_primaries=bt2020:color_trc=smpte2084:colorspace=bt2020nc:range=tv",
            hdr10Pass2Args[hdr10Pass2Args.indexOf("-vf") + 1]
        )

        val hdrTonemapArgs = FfmpegMath.buildFfmpegSteps(
            media = hdr10Media,
            config = ModeConfigState(
                mode = ProcessingMode.DISCORD_20MB,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_8,
                resolution = ResolutionOption.P1080
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            enableHdrToSdrTonemap = true
        )[1].args
        val tonemapVf = hdrTonemapArgs[hdrTonemapArgs.indexOf("-vf") + 1]
        assertTrue("Pre-tonemap scale must not inject BT.709 matrix before zscale: $tonemapVf", tonemapVf.startsWith("scale=-2:1080,zscale="))
    }

    @Test
    fun uhd4kTenBitPartialBt709PreservesAospBt2020WideGamutAndSetparamsAcrossModes() {
        fun assertArgPair(args: List<String>, flag: String, expected: String) {
            val idx = args.indexOf(flag)
            assertTrue("Expected $flag $expected in $args", idx >= 0 && args.getOrNull(idx + 1) == expected)
        }

        val uhd4kPartial = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "clip_4k_10bit.mp4",
            baseName = "clip_4k_10bit",
            extension = "mp4",
            sizeBytes = 120_000_000L,
            durationSec = 30.0,
            videoCodec = "hevc",
            width = 3840,
            height = 2160,
            pixFmt = "yuv420p10le",
            videoProfile = "Main 10",
            colorRange = "tv",
            colorSpace = "bt709",
            colorTransfer = "unknown",
            colorPrimaries = "unknown",
            audioCodec = "aac",
            audioBitrateKbps = 192,
            fps = 30.0
        )
        assertTrue(uhd4kPartial.isUhd4kOrLarger)
        assertFalse(uhd4kPartial.isHdrVideo)

        // 1) Original 4K resolution (no scale filter) -> still emits -vf setparams with bt2020 primaries
        val origArgs = FfmpegMath.buildFfmpegSteps(
            media = uhd4kPartial,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertArgPair(origArgs, "-color_primaries", "bt2020")
        assertArgPair(origArgs, "-color_trc", "bt709")
        assertArgPair(origArgs, "-colorspace", "bt709")
        assertArgPair(origArgs, "-color_range", "tv")
        assertTrue(
            origArgs[origArgs.indexOf("-x265-params") + 1]
                .contains("colorprim=bt2020:transfer=bt709:colormatrix=bt709:range=limited")
        )
        assertEquals(
            "setparams=color_primaries=bt2020:color_trc=bt709:colorspace=bt709:range=tv",
            origArgs[origArgs.indexOf("-vf") + 1]
        )

        // 2) Downscaled 4K -> 1080p 10-bit -> preserves bt2020 primaries + bt709 scale matrix & setparams
        val scaledArgs = FfmpegMath.buildFfmpegSteps(
            media = uhd4kPartial,
            config = ModeConfigState(
                mode = ProcessingMode.DISCORD_20MB,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10,
                resolution = ResolutionOption.P1080
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        )[1].args
        assertEquals(
            "scale=-2:1080:in_color_matrix=bt709:out_color_matrix=bt709:in_range=tv:out_range=tv," +
                "setparams=color_primaries=bt2020:color_trc=bt709:colorspace=bt709:range=tv",
            scaledArgs[scaledArgs.indexOf("-vf") + 1]
        )

        // 3) Explicit 4K color_primaries=bt709 is honored untouched (NOT upgraded to bt2020)
        val explicit4kBt709 = uhd4kPartial.copy(colorPrimaries = "bt709")
        val explicitArgs = FfmpegMath.buildFfmpegSteps(
            media = explicit4kBt709,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertArgPair(explicitArgs, "-color_primaries", "bt709")
        assertEquals(
            "setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709:range=tv",
            explicitArgs[explicitArgs.indexOf("-vf") + 1]
        )

        // 4) 8-bit target on 4K partial-tag never stamps bt2020 primaries
        val bit8Args = FfmpegMath.buildFfmpegSteps(
            media = uhd4kPartial,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H264,
                bitDepth = BitDepthOption.BIT_8
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertArgPair(bit8Args, "-color_primaries", "bt709")
        assertEquals(
            "setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709:range=tv",
            bit8Args[bit8Args.indexOf("-vf") + 1]
        )

        // 5) Hardsub mode places setparams BEFORE ass filter
        val hardsubArgs = FfmpegMath.buildFfmpegSteps(
            media = uhd4kPartial,
            config = ModeConfigState(
                mode = ProcessingMode.EMBED_SUBTITLES,
                subtitleEmbedMode = SubtitleEmbedMode.HARDSUB,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            subtitleFilePath = "/tmp/subs.ass"
        ).single().args
        assertEquals(
            "setparams=color_primaries=bt2020:color_trc=bt709:colorspace=bt709:range=tv,ass='/tmp/subs.ass'",
            hardsubArgs[hardsubArgs.indexOf("-vf") + 1]
        )

        // 6) Partial HDR10 (transfer=smpte2084 with unknown primaries/space) completes bt2020/bt2020nc + setparams
        val partialHdr = uhd4kPartial.copy(
            colorTransfer = "smpte2084",
            colorPrimaries = "unknown",
            colorSpace = "unknown",
            colorRange = null
        )
        assertTrue(partialHdr.isHdrVideo)
        val partialHdrArgs = FfmpegMath.buildFfmpegSteps(
            media = partialHdr,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertArgPair(partialHdrArgs, "-color_primaries", "bt2020")
        assertArgPair(partialHdrArgs, "-color_trc", "smpte2084")
        assertArgPair(partialHdrArgs, "-colorspace", "bt2020nc")
        assertArgPair(partialHdrArgs, "-color_range", "tv")
        assertEquals(
            "setparams=color_primaries=bt2020:color_trc=smpte2084:colorspace=bt2020nc:range=tv",
            partialHdrArgs[partialHdrArgs.indexOf("-vf") + 1]
        )

        // 7) Mastering display / MaxCLL SEI alone marks MediaInfo.isHdrVideo = true
        val seiOnlyHdr = uhd4kPartial.copy(
            colorSpace = "unknown",
            hdrMaxCll = "1000,400"
        )
        assertTrue(seiOnlyHdr.isHdrVideo)
    }

    @Test
    fun libplaceboHdrToSdrProducesReferenceBt2390ProfileAndTargetedSideDataCleanup() {
        fun assertArgPair(args: List<String>, flag: String, expected: String) {
            val idx = args.indexOf(flag)
            assertTrue("Expected $flag $expected in $args", idx >= 0 && args.getOrNull(idx + 1) == expected)
        }

        val expectedLibplaceboChain =
            "libplacebo=tonemapping=bt.2390:peak_detect=true:contrast_recovery=0.3:gamut_mode=perceptual:" +
                "colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=tv:format=yuv420p," +
                "sidedata=mode=delete:type=MASTERING_DISPLAY_METADATA," +
                "sidedata=mode=delete:type=CONTENT_LIGHT_LEVEL"

        val hdr10Media = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "movie_4k_hdr10.mkv",
            baseName = "movie_4k_hdr10",
            extension = "mkv",
            sizeBytes = 250_000_000L,
            durationSec = 60.0,
            videoCodec = "hevc",
            width = 3840,
            height = 2160,
            pixFmt = "yuv420p10le",
            videoProfile = "Main 10",
            colorRange = "tv",
            colorSpace = "bt2020nc",
            colorTransfer = "smpte2084",
            colorPrimaries = "bt2020",
            hdrMasterDisplay = "G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,1)",
            hdrMaxCll = "1000,400",
            audioCodec = "aac",
            audioBitrateKbps = 192,
            fps = 24.0
        )

        // 1) 4K HDR10 -> 1080p 8-bit H.265 2-pass with useLibplaceboTonemap = true
        val twoPassSteps = FfmpegMath.buildFfmpegSteps(
            media = hdr10Media,
            config = ModeConfigState(
                mode = ProcessingMode.DISCORD_20MB,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_8,
                resolution = ResolutionOption.P1080
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            useLibplaceboTonemap = true
        )
        assertEquals(2, twoPassSteps.size)
        for (step in twoPassSteps) {
            val args = step.args
            val vf = args[args.indexOf("-vf") + 1]
            assertEquals("scale=-2:1080,$expectedLibplaceboChain", vf)
            assertFalse("Must never use bare sidedata=mode=delete that strips DISPLAYMATRIX: $vf",
                Regex("sidedata=mode=delete(?:$|,)").containsMatchIn(vf))
            assertFalse("libplacebo path must not emit zscale: $vf", vf.contains("zscale"))
            assertArgPair(args, "-color_primaries", "bt709")
            assertArgPair(args, "-color_trc", "bt709")
            assertArgPair(args, "-colorspace", "bt709")
            assertArgPair(args, "-color_range", "tv")
            val x265Str = args[args.indexOf("-x265-params") + 1]
            assertTrue(x265Str.contains("colorprim=bt709:transfer=bt709:colormatrix=bt709:range=limited"))
            assertFalse(x265Str.contains("hdr10=1"))
            assertFalse(x265Str.contains("master-display="))
            assertFalse(x265Str.contains("max-cll="))
        }

        // 2) Original resolution HLG -> 8-bit H.264 CRF emits bare libplacebo + targeted sidedata chain
        val hlgMedia = hdr10Media.copy(colorTransfer = "arib-std-b67", hdrMasterDisplay = null, hdrMaxCll = null)
        val hlgArgs = FfmpegMath.buildFfmpegSteps(
            media = hlgMedia,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H264,
                bitDepth = BitDepthOption.BIT_8
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            enableHdrToSdrTonemap = true,
            useLibplaceboTonemap = true
        ).single().args
        assertEquals(expectedLibplaceboChain, hlgArgs[hlgArgs.indexOf("-vf") + 1])
        assertArgPair(hlgArgs, "-color_primaries", "bt709")
        assertArgPair(hlgArgs, "-color_trc", "bt709")
        assertArgPair(hlgArgs, "-colorspace", "bt709")
        assertArgPair(hlgArgs, "-color_range", "tv")

        // 3) Hardsub mode places ass filter AFTER libplacebo + sidedata cleanup
        val hardsubArgs = FfmpegMath.buildFfmpegSteps(
            media = hdr10Media,
            config = ModeConfigState(
                mode = ProcessingMode.EMBED_SUBTITLES,
                subtitleEmbedMode = SubtitleEmbedMode.HARDSUB,
                codec = VideoCodecOption.H264,
                bitDepth = BitDepthOption.BIT_8
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            subtitleFilePath = "/tmp/subs.ass",
            useLibplaceboTonemap = true
        ).single().args
        assertEquals("$expectedLibplaceboChain,ass='/tmp/subs.ass'", hardsubArgs[hardsubArgs.indexOf("-vf") + 1])

        // 4) 10-bit HEVC target NEVER runs libplacebo HDR->SDR tonemap (preserves HDR10 intact)
        val hdr10TenBitArgs = FfmpegMath.buildFfmpegSteps(
            media = hdr10Media,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            enableHdrToSdrTonemap = true,
            useLibplaceboTonemap = true
        ).single().args
        val tenBitVf = hdr10TenBitArgs[hdr10TenBitArgs.indexOf("-vf") + 1]
        assertFalse("10-bit HDR preservation must not invoke libplacebo: $tenBitVf", tenBitVf.contains("libplacebo"))
        assertArgPair(hdr10TenBitArgs, "-color_primaries", "bt2020")
        assertArgPair(hdr10TenBitArgs, "-color_trc", "smpte2084")
    }

    @Test
    fun libplaceboDisabledPreservesZscaleHableAndNeverTriggersOn4kSdrSources() {
        fun assertArgPair(args: List<String>, flag: String, expected: String) {
            val idx = args.indexOf(flag)
            assertTrue("Expected $flag $expected in $args", idx >= 0 && args.getOrNull(idx + 1) == expected)
        }

        val hdr10Media = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "hdr10.mkv",
            baseName = "hdr10",
            extension = "mkv",
            sizeBytes = 120_000_000L,
            durationSec = 30.0,
            videoCodec = "hevc",
            width = 3840,
            height = 2160,
            pixFmt = "yuv420p10le",
            videoProfile = "Main 10",
            colorRange = "tv",
            colorSpace = "bt2020nc",
            colorTransfer = "smpte2084",
            colorPrimaries = "bt2020",
            hdrMaxCll = "1000,400",
            audioCodec = "aac",
            audioBitrateKbps = 192,
            fps = 30.0
        )

        // 1) useLibplaceboTonemap = false + enableHdrToSdrTonemap = true keeps exact zscale+hable chain unchanged
        val zscaleArgs = FfmpegMath.buildFfmpegSteps(
            media = hdr10Media,
            config = ModeConfigState(
                mode = ProcessingMode.DISCORD_20MB,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_8,
                resolution = ResolutionOption.P1080
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            enableHdrToSdrTonemap = true,
            useLibplaceboTonemap = false
        )[1].args
        val zscaleVf = zscaleArgs[zscaleArgs.indexOf("-vf") + 1]
        assertEquals(
            "scale=-2:1080," +
                "zscale=tin=smpte2084:min=bt2020nc:pin=bt2020:rin=tv:t=linear:npl=100," +
                "format=gbrpf32le," +
                "tonemap=tonemap=hable:desat=0," +
                "zscale=p=bt709:t=bt709:m=bt709:r=tv," +
                "format=yuv420p",
            zscaleVf
        )
        assertFalse(zscaleVf.contains("libplacebo"))
        assertArgPair(zscaleArgs, "-color_primaries", "bt709")
        assertArgPair(zscaleArgs, "-color_trc", "bt709")
        assertArgPair(zscaleArgs, "-colorspace", "bt709")
        assertArgPair(zscaleArgs, "-color_range", "tv")

        // 2) Normal SDR sources (8-bit 1080p/4K, 1080p 10-bit BT.709, 4K 10-bit explicit bt709, SD Rec.601)
        //    NEVER trigger libplacebo or zscale even when both flags are enabled.
        val normalSdr1080p8Bit = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "clip_1080p_8bit_sdr.mp4",
            baseName = "clip_1080p_8bit_sdr",
            extension = "mp4",
            sizeBytes = 60_000_000L,
            durationSec = 30.0,
            videoCodec = "h264",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p",
            videoProfile = "High",
            colorRange = "tv",
            colorSpace = "bt709",
            colorTransfer = "bt709",
            colorPrimaries = "bt709",
            audioCodec = "aac",
            audioBitrateKbps = 192,
            fps = 30.0
        )
        val normalSdrCases = listOf(
            normalSdr1080p8Bit,
            normalSdr1080p8Bit.copy(width = 3840, height = 2160, colorTransfer = "unknown", colorPrimaries = "unknown"),
            normalSdr1080p8Bit.copy(pixFmt = "yuv420p10le", videoProfile = "Main 10", colorTransfer = "unknown", colorPrimaries = "unknown"),
            normalSdr1080p8Bit.copy(width = 3840, height = 2160, pixFmt = "yuv420p10le", videoProfile = "Main 10"),
            normalSdr1080p8Bit.copy(width = 720, height = 480, colorSpace = "smpte170m", colorTransfer = "unknown", colorPrimaries = "unknown"),
            normalSdr1080p8Bit.copy(width = 720, height = 576, colorSpace = "bt470bg", colorTransfer = "unknown", colorPrimaries = "unknown")
        )
        for (sdrCase in normalSdrCases) {
            val sdr8BitArgs = FfmpegMath.buildFfmpegSteps(
                media = sdrCase,
                config = ModeConfigState(
                    mode = ProcessingMode.VIDEO_ONLY_CRF,
                    codec = VideoCodecOption.H264,
                    bitDepth = BitDepthOption.BIT_8
                ),
                inputTokenProvider = { "in.mp4" },
                outputPath = "out.mp4",
                passLogPrefix = "/tmp/p",
                enableHdrToSdrTonemap = true,
                useLibplaceboTonemap = true
            ).single().args
            val sdr8Vf = sdr8BitArgs[sdr8BitArgs.indexOf("-vf") + 1]
            assertFalse("Normal SDR must never invoke libplacebo: $sdr8Vf", sdr8Vf.contains("libplacebo"))
            assertFalse("Normal SDR must never invoke zscale: $sdr8Vf", sdr8Vf.contains("zscale"))
            assertFalse("Normal SDR must never delete sidedata: $sdr8Vf", sdr8Vf.contains("sidedata"))
        }

        // 3) 4K 10-bit SDR (bt709/unknown/unknown) -> 10-bit HEVC keeps existing AOSP wide-gamut bt2020 primaries untouched
        val uhd4kSdrPartial = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "clip_4k_10bit_sdr.mp4",
            baseName = "clip_4k_10bit_sdr",
            extension = "mp4",
            sizeBytes = 120_000_000L,
            durationSec = 30.0,
            videoCodec = "hevc",
            width = 3840,
            height = 2160,
            pixFmt = "yuv420p10le",
            videoProfile = "Main 10",
            colorRange = "tv",
            colorSpace = "bt709",
            colorTransfer = "unknown",
            colorPrimaries = "unknown",
            audioCodec = "aac",
            audioBitrateKbps = 192,
            fps = 30.0
        )
        assertFalse(uhd4kSdrPartial.hasExplicitHdrTransfer)
        val sdr10BitArgs = FfmpegMath.buildFfmpegSteps(
            media = uhd4kSdrPartial,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            enableHdrToSdrTonemap = true,
            useLibplaceboTonemap = true
        ).single().args
        val sdr10Vf = sdr10BitArgs[sdr10BitArgs.indexOf("-vf") + 1]
        assertEquals("setparams=color_primaries=bt2020:color_trc=bt709:colorspace=bt709:range=tv", sdr10Vf)
        assertFalse(sdr10Vf.contains("libplacebo"))
        assertFalse(sdr10Vf.contains("zscale"))
        assertArgPair(sdr10BitArgs, "-color_primaries", "bt2020")
        assertArgPair(sdr10BitArgs, "-color_trc", "bt709")
        assertArgPair(sdr10BitArgs, "-colorspace", "bt709")
    }

    @Test
    fun wideGamutSdrTo8BitBt709UsesLibplaceboPerceptualWithZscaleFallback() {
        fun assertArgPair(args: List<String>, flag: String, expected: String) {
            val idx = args.indexOf(flag)
            assertTrue("Expected $flag $expected in $args", idx >= 0 && args.getOrNull(idx + 1) == expected)
        }

        val uhd4kSdrPartial = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "El_Camino_4k_10bit.mkv",
            baseName = "El_Camino_4k_10bit",
            extension = "mkv",
            sizeBytes = 180_000_000L,
            durationSec = 45.0,
            videoCodec = "hevc",
            width = 3840,
            height = 2160,
            pixFmt = "yuv420p10le",
            videoProfile = "Main 10",
            colorRange = "tv",
            colorSpace = "bt709",
            colorTransfer = "unknown",
            colorPrimaries = "unknown",
            audioCodec = "aac",
            audioBitrateKbps = 192,
            fps = 24.0
        )

        // 1) Case A (4K 10-bit bt709/unknown/unknown -> 8-bit) with Vulkan libplacebo GPU
        val caseAGpuArgs = FfmpegMath.buildFfmpegSteps(
            media = uhd4kSdrPartial,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H264,
                bitDepth = BitDepthOption.BIT_8
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            useLibplaceboTonemap = true
        ).single().args
        val expectedCaseAGpuVf =
            "setparams=color_primaries=bt2020:color_trc=bt709:colorspace=bt709:range=tv," +
                "libplacebo=gamut_mode=perceptual:colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=tv:format=yuv420p"
        val caseAGpuVf = caseAGpuArgs[caseAGpuArgs.indexOf("-vf") + 1]
        assertEquals(expectedCaseAGpuVf, caseAGpuVf)
        assertFalse("Wide-gamut SDR must not apply HDR bt.2390 tonemapping: $caseAGpuVf", caseAGpuVf.contains("bt.2390"))
        assertFalse("Wide-gamut SDR must not apply peak_detect: $caseAGpuVf", caseAGpuVf.contains("peak_detect"))
        assertFalse("Wide-gamut SDR must not delete sidedata: $caseAGpuVf", caseAGpuVf.contains("sidedata"))
        assertArgPair(caseAGpuArgs, "-color_primaries", "bt709")
        assertArgPair(caseAGpuArgs, "-color_trc", "bt709")
        assertArgPair(caseAGpuArgs, "-colorspace", "bt709")
        assertArgPair(caseAGpuArgs, "-color_range", "tv")

        // 2) Case A with 4K -> 1080p downscale (H.265 2-pass): scale runs first without scaleColorSpace injection
        val caseADownscaleSteps = FfmpegMath.buildFfmpegSteps(
            media = uhd4kSdrPartial,
            config = ModeConfigState(
                mode = ProcessingMode.DISCORD_20MB,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_8,
                resolution = ResolutionOption.P1080
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            useLibplaceboTonemap = true
        )
        assertEquals(2, caseADownscaleSteps.size)
        for (step in caseADownscaleSteps) {
            val args = step.args
            assertEquals("scale=-2:1080,$expectedCaseAGpuVf", args[args.indexOf("-vf") + 1])
            assertArgPair(args, "-color_primaries", "bt709")
            assertArgPair(args, "-color_trc", "bt709")
            assertArgPair(args, "-colorspace", "bt709")
            assertArgPair(args, "-color_range", "tv")
            val x265Str = args[args.indexOf("-x265-params") + 1]
            assertTrue(x265Str.contains("colorprim=bt709:transfer=bt709:colormatrix=bt709:range=limited"))
            assertFalse(x265Str.contains("hdr10=1"))
        }

        // 3) Case A Hardsub places ass filter AFTER setparams + libplacebo
        val caseAHardsubArgs = FfmpegMath.buildFfmpegSteps(
            media = uhd4kSdrPartial,
            config = ModeConfigState(
                mode = ProcessingMode.EMBED_SUBTITLES,
                subtitleEmbedMode = SubtitleEmbedMode.HARDSUB,
                codec = VideoCodecOption.H264,
                bitDepth = BitDepthOption.BIT_8
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            subtitleFilePath = "/tmp/subs.ass",
            useLibplaceboTonemap = true
        ).single().args
        assertEquals("$expectedCaseAGpuVf,ass='/tmp/subs.ass'", caseAHardsubArgs[caseAHardsubArgs.indexOf("-vf") + 1])

        // 4) Case A CPU fallback (useLibplaceboTonemap = false, enableHdrToSdrTonemap = true) uses zscale
        val caseACpuArgs = FfmpegMath.buildFfmpegSteps(
            media = uhd4kSdrPartial,
            config = ModeConfigState(
                mode = ProcessingMode.DISCORD_20MB,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_8,
                resolution = ResolutionOption.P1080
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            enableHdrToSdrTonemap = true,
            useLibplaceboTonemap = false
        )[1].args
        assertEquals(
            "scale=-2:1080,zscale=pin=bt2020:tin=bt709:min=bt709:rin=tv:p=bt709:t=bt709:m=bt709:r=tv,format=yuv420p",
            caseACpuArgs[caseACpuArgs.indexOf("-vf") + 1]
        )
        assertArgPair(caseACpuArgs, "-color_primaries", "bt709")
        assertArgPair(caseACpuArgs, "-color_trc", "bt709")
        assertArgPair(caseACpuArgs, "-colorspace", "bt709")
        assertArgPair(caseACpuArgs, "-color_range", "tv")

        // 5) Case A 12-bit full-range preserves pc input range into setparams/zscale and outputs tv range
        val uhd4k12BitPc = uhd4kSdrPartial.copy(pixFmt = "yuv420p12le", videoProfile = "Main 12", colorRange = "pc")
        val caseA12BitCpuArgs = FfmpegMath.buildFfmpegSteps(
            media = uhd4k12BitPc,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H264,
                bitDepth = BitDepthOption.BIT_8
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            enableHdrToSdrTonemap = true,
            useLibplaceboTonemap = false
        ).single().args
        assertEquals(
            "zscale=pin=bt2020:tin=bt709:min=bt709:rin=pc:p=bt709:t=bt709:m=bt709:r=tv,format=yuv420p",
            caseA12BitCpuArgs[caseA12BitCpuArgs.indexOf("-vf") + 1]
        )
        assertArgPair(caseA12BitCpuArgs, "-color_range", "tv")

        // 6) Case B: Explicit BT.2020 SDR (no HDR transfer) -> 8-bit GPU & CPU
        val bt2020Sdr = uhd4kSdrPartial.copy(
            width = 1920,
            height = 1080,
            colorPrimaries = "bt2020",
            colorTransfer = "bt2020-10",
            colorSpace = "bt2020nc",
            colorRange = "tv"
        )
        assertFalse(bt2020Sdr.hasExplicitHdrTransfer)
        val bt2020GpuArgs = FfmpegMath.buildFfmpegSteps(
            media = bt2020Sdr,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H264,
                bitDepth = BitDepthOption.BIT_8
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            useLibplaceboTonemap = true
        ).single().args
        assertEquals(
            "setparams=color_primaries=bt2020:color_trc=bt2020-10:colorspace=bt2020nc:range=tv," +
                "libplacebo=gamut_mode=perceptual:colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=tv:format=yuv420p",
            bt2020GpuArgs[bt2020GpuArgs.indexOf("-vf") + 1]
        )
        assertArgPair(bt2020GpuArgs, "-color_primaries", "bt709")
        assertArgPair(bt2020GpuArgs, "-color_trc", "bt709")
        assertArgPair(bt2020GpuArgs, "-colorspace", "bt709")
        assertArgPair(bt2020GpuArgs, "-color_range", "tv")

        val bt2020CpuArgs = FfmpegMath.buildFfmpegSteps(
            media = bt2020Sdr,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H264,
                bitDepth = BitDepthOption.BIT_8
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            enableHdrToSdrTonemap = true,
            useLibplaceboTonemap = false
        ).single().args
        assertEquals(
            "zscale=pin=bt2020:tin=bt2020-10:min=bt2020nc:rin=tv:p=bt709:t=bt709:m=bt709:r=tv,format=yuv420p",
            bt2020CpuArgs[bt2020CpuArgs.indexOf("-vf") + 1]
        )

        // 7) Case B: Display P3 (smpte432) and matrix-only bt2020c SDR -> 8-bit
        val displayP3Sdr = bt2020Sdr.copy(
            pixFmt = "yuv420p",
            videoProfile = "High",
            colorPrimaries = "smpte432",
            colorTransfer = "bt709",
            colorSpace = "bt709"
        )
        val p3GpuArgs = FfmpegMath.buildFfmpegSteps(
            media = displayP3Sdr,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H264,
                bitDepth = BitDepthOption.BIT_8
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            useLibplaceboTonemap = true
        ).single().args
        assertEquals(
            "setparams=color_primaries=smpte432:color_trc=bt709:colorspace=bt709:range=tv," +
                "libplacebo=gamut_mode=perceptual:colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=tv:format=yuv420p",
            p3GpuArgs[p3GpuArgs.indexOf("-vf") + 1]
        )

        val bt2020cMatrixOnly = bt2020Sdr.copy(
            colorPrimaries = "unknown",
            colorTransfer = "unknown",
            colorSpace = "bt2020c",
            colorRange = null
        )
        val bt2020cCpuArgs = FfmpegMath.buildFfmpegSteps(
            media = bt2020cMatrixOnly,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H264,
                bitDepth = BitDepthOption.BIT_8
            ),
            inputTokenProvider = { "in.mp4" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            enableHdrToSdrTonemap = true,
            useLibplaceboTonemap = false
        ).single().args
        assertEquals(
            "zscale=pin=bt2020:tin=bt709:min=bt2020c:rin=tv:p=bt709:t=bt709:m=bt709:r=tv,format=yuv420p",
            bt2020cCpuArgs[bt2020cCpuArgs.indexOf("-vf") + 1]
        )

        // 8) Case B targeting 10-bit HEVC NEVER invokes libplacebo/zscale (preserves source wide-gamut tags)
        val bt2020TenBitArgs = FfmpegMath.buildFfmpegSteps(
            media = bt2020Sdr,
            config = ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10
            ),
            inputTokenProvider = { "in.mkv" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p",
            enableHdrToSdrTonemap = true,
            useLibplaceboTonemap = true
        ).single().args
        val bt2020TenBitVf = bt2020TenBitArgs[bt2020TenBitArgs.indexOf("-vf") + 1]
        assertFalse(bt2020TenBitVf.contains("libplacebo"))
        assertFalse(bt2020TenBitVf.contains("zscale"))
        assertArgPair(bt2020TenBitArgs, "-color_primaries", "bt2020")
        assertArgPair(bt2020TenBitArgs, "-colorspace", "bt2020nc")
    }

    private fun assertHasArgPair(args: List<String>, flag: String, value: String) {
        val found = (0 until args.size - 1).any { i -> args[i] == flag && args[i + 1] == value }
        assertTrue("Expected ($flag, $value) in args: $args", found)
    }

    @Test
    fun allFourTrimSubModesStripChaptersAndStaleStreamMetadataClampDurationAndRestoreMultiSubTags() {
        val multiSubs = listOf(
            com.editerya.domain.SubtitleTrackInfo(0, 2, "subrip", "tur", "Türkçe"),
            com.editerya.domain.SubtitleTrackInfo(1, 3, "subrip", "eng", "English (SDH)"),
            com.editerya.domain.SubtitleTrackInfo(2, 4, "ass", "jpn", "Japanese Signs")
        )
        val longMovieMkv = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "EpicMovie_2h23m.mkv",
            baseName = "EpicMovie_2h23m",
            extension = "mkv",
            sizeBytes = 12_000_000_000L,
            durationSec = 8619.0, // 02:23:39
            videoCodec = "hevc",
            width = 3840,
            height = 2160,
            pixFmt = "yuv420p10le",
            audioCodec = "eac3",
            audioBitrateKbps = 640,
            audioChannels = 6,
            subtitleTracks = multiSubs,
            audioLanguage = "eng",
            audioTitle = "English 5.1",
            attachmentStreamCount = 2
        )

        // 1) All 4 TrimSubModes with 12-second clip & preserved multi-subtitles on MKV
        for (subMode in TrimSubMode.entries) {
            val cfg = ModeConfigState(
                mode = ProcessingMode.TRIM_VIDEO,
                trimCutStrategy = if (subMode.requiresLosslessKeyframes) {
                    TrimCutStrategy.LOSSLESS_KEYFRAME
                } else {
                    TrimCutStrategy.PRECISE_REENCODE
                },
                trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES,
                trimSubMode = subMode,
                startTimeInput = "01:10:00",
                endTimeInput = "01:10:12",
                preserveSubtitles = true
            )
            val outName = FfmpegMath.computeOutputFileName(longMovieMkv, cfg)
            assertTrue("$subMode with ASS + 3 subs must keep .mkv (got $outName)", outName.endsWith(".mkv"))
            val args = FfmpegMath.buildFfmpegSteps(longMovieMkv, cfg, { "\$IN" }, outName, "/tmp/p").single().args
            val inputIdx = args.indexOf("-i")
            val outDurIdx = args.indexOf("-t")
            assertTrue("$subMode must emit output-side -t after -i", outDurIdx > inputIdx && args[outDurIdx + 1] == "12.000")
            assertHasArgPair(args, "-map_chapters", "-1")
            assertHasArgPair(args, "-map_metadata:s", "-1")
            assertHasArgPair(args, "-map", "0:s?")
            assertHasArgPair(args, "-c:s", "copy")
            assertHasArgPair(args, "-map", "0:t?")
            assertHasArgPair(args, "-c:t", "copy")
            // Embedded ASS font attachment metadata preserved 1-to-1 so matroskaenc never fails with missing filename
            assertHasArgPair(args, "-map_metadata:s:t:0", "0:s:t:0")
            assertHasArgPair(args, "-map_metadata:s:t:1", "0:s:t:1")
            // Primary audio language + title restored
            assertHasArgPair(args, "-metadata:s:a:0", "language=eng")
            assertHasArgPair(args, "-metadata:s:a:0", "title=English 5.1")
            // Every preserved subtitle track keeps its exact language + title
            assertHasArgPair(args, "-metadata:s:s:0", "language=tur")
            assertHasArgPair(args, "-metadata:s:s:0", "title=Türkçe")
            assertHasArgPair(args, "-metadata:s:s:1", "language=eng")
            assertHasArgPair(args, "-metadata:s:s:1", "title=English (SDH)")
            assertHasArgPair(args, "-metadata:s:s:2", "language=jpn")
            assertHasArgPair(args, "-metadata:s:s:2", "title=Japanese Signs")
        }

        // 2) MP4 output with mixed text + bitmap subtitles: skips bitmap track 1 and restores
        //    metadata at compact OUTPUT subtitle indices (s:0 -> tur, s:1 -> deu, never s:2!)
        val mp4MixedSubs = longMovieMkv.copy(
            fileName = "clip.mp4",
            baseName = "clip",
            extension = "mp4",
            audioCodec = "aac",
            subtitleTracks = listOf(
                com.editerya.domain.SubtitleTrackInfo(0, 2, "subrip", "tur", "Türkçe"),
                com.editerya.domain.SubtitleTrackInfo(1, 3, "hdmv_pgs_subtitle", "eng", "English PGS"),
                com.editerya.domain.SubtitleTrackInfo(2, 4, "subrip", "deu", "Deutsch")
            ),
            attachmentStreamCount = 0
        )
        val mp4TrimCfg = ModeConfigState(
            mode = ProcessingMode.TRIM_VIDEO,
            trimCutStrategy = TrimCutStrategy.PRECISE_REENCODE,
            trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES,
            trimSubMode = TrimSubMode.CRF_AUDIO_AAC,
            startTimeInput = "00:10:00",
            endTimeInput = "00:10:15",
            preserveSubtitles = true
        )
        val mp4Args = FfmpegMath.buildFfmpegSteps(mp4MixedSubs, mp4TrimCfg, { "\$IN" }, "out.mp4", "/tmp/p").single().args
        assertHasArgPair(mp4Args, "-map", "0:s:0")
        assertHasArgPair(mp4Args, "-map", "0:s:2")
        assertFalse(mp4Args.contains("0:s:1"))
        assertHasArgPair(mp4Args, "-metadata:s:s:0", "language=tur")
        assertHasArgPair(mp4Args, "-metadata:s:s:0", "title=Türkçe")
        assertHasArgPair(mp4Args, "-metadata:s:s:1", "language=deu")
        assertHasArgPair(mp4Args, "-metadata:s:s:1", "title=Deutsch")
        assertFalse("Filtered MP4 subtitles must not target skipped index s:2", mp4Args.contains("-metadata:s:s:2"))
        assertHasArgPair(mp4Args, "-t", "15.000")

        // 3) Open-ended trim (empty end input -> to EOF) strips chapters & stream metadata without forcing -t
        val openEndCfg = mp4TrimCfg.copy(startTimeInput = "02:23:26", endTimeInput = "")
        val openEndArgs = FfmpegMath.buildFfmpegSteps(longMovieMkv, openEndCfg, { "\$IN" }, "out.mkv", "/tmp/p").single().args
        assertHasArgPair(openEndArgs, "-map_chapters", "-1")
        assertHasArgPair(openEndArgs, "-map_metadata:s", "-1")
        assertFalse("Open-ended trim must not prematurely cap EOF with -t", openEndArgs.contains("-t"))

        // 4) Silent video never emits -metadata:s:a:0
        val silentMedia = longMovieMkv.copy(audioCodec = null, subtitleTracks = emptyList())
        val silentArgs = FfmpegMath.buildFfmpegSteps(silentMedia, mp4TrimCfg, { "\$IN" }, "out.mp4", "/tmp/p").single().args
        assertFalse(silentArgs.contains("-metadata:s:a:0"))

        // 5) Turbo lossless pre-cut intermediate also strips chapters and stale stream statistics
        val preCutArgs = FfmpegMath.buildTrimPreCutArgs(
            inputPath = "movie.mkv",
            outputPath = "precut.mkv",
            bracket = FfmpegMath.TrimPreCutBracket(4200.0, 4212.0, 4198.0, 4214.0, 16.0),
            hasAudio = true
        )
        assertHasArgPair(preCutArgs, "-map_chapters", "-1")
        assertHasArgPair(preCutArgs, "-map_metadata:s", "-1")
    }

    @Test
    fun trimEndRoundingAtDurationBoundaryDoesNotTriggerFalseOutOfRangeAndClampsForFfmpeg() {
        val durationSec = 8700.68 // Displays at 0.1s precision as "2:25:00.7"

        // 1) Slider formatter floors at 0.1s precision when rounding would exceed durationSec
        assertEquals("2:25:00.6", FfmpegMath.formatSliderTimestamp(8700.68, maxDurationSec = durationSec))
        assertEquals("2:25:00.6", FfmpegMath.formatSliderTimestamp(8700.65, maxDurationSec = 8700.65))
        assertEquals("2:25:00.7", FfmpegMath.formatSliderTimestamp(8700.70, maxDurationSec = 8700.70))
        assertEquals("01:00", FfmpegMath.formatSliderTimestamp(60.0, maxDurationSec = 60.0))
        assertEquals("00:12.4", FfmpegMath.formatSliderTimestamp(12.37, maxDurationSec = durationSec))

        // 2) Validation accepts 0.1s-rounded end timestamp (2:25:00.7 == 8700.7) without false "SÜRE AŞILDI",
        //    while genuinely out-of-range values still fail validation
        val roundedEndSec = FfmpegMath.parseTimestampToSeconds("2:25:00.7")!!
        assertEquals(8700.7, roundedEndSec, 1e-6)
        assertFalse(FfmpegMath.isTrimEndBeyondDuration(roundedEndSec, durationSec))
        assertFalse(FfmpegMath.isTrimEndBeyondDuration(8700.7, 8700.60))
        assertTrue(FfmpegMath.isTrimEndBeyondDuration(8700.9, durationSec))
        assertTrue(FfmpegMath.isTrimEndBeyondDuration(8701.0, durationSec))

        // 3) FFmpeg trim range clamps rounded-up end timestamp (8700.7) down to exact durationSec (8700.680)
        val cfg = ModeConfigState(
            mode = ProcessingMode.TRIM_VIDEO,
            trimCutStrategy = TrimCutStrategy.PRECISE_REENCODE,
            trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES,
            trimSubMode = TrimSubMode.CRF_AUDIO_AAC,
            startTimeInput = "2:24:50",
            endTimeInput = "2:25:00.7"
        )
        val (ffStart, ffEnd, ffDur) = FfmpegMath.resolveTrimRange(cfg, durationSec)
        assertEquals("2:24:50", ffStart)
        assertEquals("8700.680", ffEnd)
        assertEquals(10.68, ffDur!!, 0.001)

        val (prevStart, prevEnd, prevDur) = FfmpegMath.resolveTrimPreviewSeconds(cfg, durationSec)
        assertEquals(8690.0, prevStart!!, 1e-6)
        assertEquals(8700.7, prevEnd!!, 1e-6)
        assertEquals(10.68, prevDur!!, 0.001)

        val media = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "long.mkv",
            baseName = "long",
            extension = "mkv",
            sizeBytes = 4_000_000_000L,
            durationSec = durationSec,
            videoCodec = "hevc",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p",
            audioCodec = "aac"
        )
        val trimArgs = FfmpegMath.buildFfmpegSteps(media, cfg, { "\$IN" }, "out.mp4", "/tmp/p").single().args
        assertHasArgPair(trimArgs, "-to", "8700.680")
        assertHasArgPair(trimArgs, "-t", "10.680")
    }

    @Test
    fun mp4With39MovTextSubtitlesStaysMp4WithStreamCopyOnTrim() {
        val thirtyNineMovText = (0 until 39).map { idx ->
            com.editerya.domain.SubtitleTrackInfo(
                subtitleStreamIndex = idx,
                globalStreamIndex = idx + 2,
                codec = if (idx % 5 == 0) "tx3g" else "mov_text",
                language = "eng",
                title = "Track ${idx + 1}"
            )
        }
        val mp4With39Subs = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "movie_39subs.mp4",
            baseName = "movie_39subs",
            extension = "mp4",
            sizeBytes = 3_500_000_000L,
            durationSec = 7200.0,
            videoCodec = "h264",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p",
            audioCodec = "aac",
            audioBitrateKbps = 192,
            audioChannels = 2,
            subtitleTracks = thirtyNineMovText
        )

        assertFalse(
            "ISO-BMFF with exclusively mov_text/tx3g subtitles must stay MP4 even with >2 tracks",
            FfmpegMath.shouldPreferMkvForSubtitles(mp4With39Subs, preserveSubtitles = true)
        )

        for (subMode in listOf(
            TrimSubMode.FULL_LOSSLESS,
            TrimSubMode.VIDEO_LOSSLESS_AUDIO_AAC,
            TrimSubMode.CRF_AUDIO_COPY,
            TrimSubMode.CRF_AUDIO_AAC
        )) {
            val trimCfg = ModeConfigState(
                mode = ProcessingMode.TRIM_VIDEO,
                trimCutStrategy = if (subMode == TrimSubMode.FULL_LOSSLESS || subMode == TrimSubMode.VIDEO_LOSSLESS_AUDIO_AAC) {
                    TrimCutStrategy.LOSSLESS_KEYFRAME
                } else {
                    TrimCutStrategy.PRECISE_REENCODE
                },
                trimSubMode = subMode,
                startTimeInput = "00:10",
                endTimeInput = "00:30",
                preserveSubtitles = true
            )
            val outName = FfmpegMath.computeOutputFileName(mp4With39Subs, trimCfg)
            assertTrue("Trim ($subMode) on 39-mov_text MP4 must output .mp4 (got $outName)", outName.endsWith(".mp4"))

            val args = FfmpegMath.buildFfmpegSteps(
                media = mp4With39Subs,
                config = trimCfg,
                inputTokenProvider = { "\$IN" },
                outputPath = outName,
                passLogPrefix = "/tmp/p"
            ).single().args
            assertHasArgPair(args, "-c:s", "copy")
            assertHasArgPair(args, "-map", "0:s:0")
            assertHasArgPair(args, "-map", "0:s:38")
            assertFalse("Must copy mov_text losslessly instead of re-encoding mov_text", args.contains("mov_text"))
        }
    }

    @Test
    fun forcedMkvOutputTranscodesMovTextAndTx3gToSrtWhileCopyingOtherCodecs() {
        val allMovTextMedia = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "source.mp4",
            baseName = "source",
            extension = "mp4",
            sizeBytes = 500_000_000L,
            durationSec = 600.0,
            videoCodec = "h264",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p",
            audioCodec = "aac",
            subtitleTracks = listOf(
                com.editerya.domain.SubtitleTrackInfo(0, 2, "mov_text", "tur", "Türkçe"),
                com.editerya.domain.SubtitleTrackInfo(1, 3, "tx3g", "eng", "English")
            )
        )

        // 1) All mov_text/tx3g tracks forced to .mkv (e.g. Remux to MKV) -> -c:s srt, never -c:s copy
        val remuxToMkvCfg = ModeConfigState(
            mode = ProcessingMode.REMUX_FORMAT,
            remuxFormat = com.editerya.domain.RemuxOutputFormat.MKV,
            preserveSubtitles = true
        )
        val remuxArgs = FfmpegMath.buildFfmpegSteps(
            media = allMovTextMedia,
            config = remuxToMkvCfg,
            inputTokenProvider = { "\$IN" },
            outputPath = "source_remux.mkv",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertHasArgPair(remuxArgs, "-map", "0:s?")
        assertHasArgPair(remuxArgs, "-c:s", "srt")
        val csIdx = remuxArgs.indexOf("-c:s")
        assertTrue(csIdx >= 0 && remuxArgs[csIdx + 1] == "srt")
        assertFalse(
            "All-mov_text MKV must not emit -c:s copy",
            remuxArgs.zipWithNext().any { it == ("-c:s" to "copy") }
        )

        // 2) Mixed codecs into .mkv/.mka -> -c:s copy baseline + per-stream -c:s:<idx> srt ONLY for mov_text/tx3g
        val mixedMedia = allMovTextMedia.copy(
            subtitleTracks = listOf(
                com.editerya.domain.SubtitleTrackInfo(0, 2, "ass", "jpn", "Signs"),
                com.editerya.domain.SubtitleTrackInfo(1, 3, "mov_text", "tur", "Türkçe"),
                com.editerya.domain.SubtitleTrackInfo(2, 4, "hdmv_pgs_subtitle", "eng", "PGS"),
                com.editerya.domain.SubtitleTrackInfo(3, 5, "tx3g", "deu", "Deutsch")
            )
        )
        assertTrue(
            "Mixed ASS/PGS + mov_text MP4 must still prefer MKV",
            FfmpegMath.shouldPreferMkvForSubtitles(mixedMedia, preserveSubtitles = true)
        )
        val mixedArgs = mutableListOf<String>()
        FfmpegMath.appendSubtitlePreservationArgs(mixedArgs, mixedMedia, "mkv", preserveSubtitles = true)
        assertHasArgPair(mixedArgs, "-map", "0:s?")
        assertHasArgPair(mixedArgs, "-c:s", "copy")
        assertHasArgPair(mixedArgs, "-c:s:1", "srt")
        assertHasArgPair(mixedArgs, "-c:s:3", "srt")
        assertFalse("ASS track 0 must stay copy", mixedArgs.contains("-c:s:0"))
        assertFalse("PGS track 2 must stay copy", mixedArgs.contains("-c:s:2"))
        assertHasArgPair(mixedArgs, "-map", "0:t?")
        assertHasArgPair(mixedArgs, "-c:t", "copy")
    }

    @Test
    fun trimPreserveSubtitlesEmitsSettsBsfOnlyWhenSubtitlesArePreserved() {
        val movTextMp4 = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "movie_hevc_movtext.mp4",
            baseName = "movie_hevc_movtext",
            extension = "mp4",
            sizeBytes = 2_000_000_000L,
            durationSec = 3600.0,
            videoCodec = "hevc",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p10le",
            audioCodec = "aac",
            audioBitrateKbps = 192,
            audioChannels = 2,
            audioLanguage = "eng",
            audioTitle = "English AAC",
            subtitleTracks = listOf(
                com.editerya.domain.SubtitleTrackInfo(0, 2, "mov_text", "tur", "Türkçe"),
                com.editerya.domain.SubtitleTrackInfo(1, 3, "tx3g", "eng", "English")
            )
        )
        val expectedBoundedSetts =
            "setts=ts=max(0\\,PTS):duration=min(max(1\\,DURATION+min(0\\,PTS))\\,max(1\\,12.000/TB-max(0\\,PTS)))"
        val expectedOpenEndSetts =
            "setts=ts=max(0\\,PTS):duration=max(1\\,DURATION+min(0\\,PTS))"

        // 1) Bounded trim (start + end -> clipDur = 12.000s) with preserveSubtitles = true emits
        //    bounded setts -bsf:s across all 4 TrimSubModes without breaking existing tags/flags.
        for (subMode in TrimSubMode.entries) {
            val boundedCfg = ModeConfigState(
                mode = ProcessingMode.TRIM_VIDEO,
                trimCutStrategy = if (subMode.requiresLosslessKeyframes) {
                    TrimCutStrategy.LOSSLESS_KEYFRAME
                } else {
                    TrimCutStrategy.PRECISE_REENCODE
                },
                trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES,
                trimSubMode = subMode,
                startTimeInput = "00:10:00",
                endTimeInput = "00:10:12",
                preserveSubtitles = true
            )
            val outName = FfmpegMath.computeOutputFileName(movTextMp4, boundedCfg)
            assertTrue("$subMode on mov_text MP4 should stay .mp4", outName.endsWith(".mp4"))
            val args = FfmpegMath.buildFfmpegSteps(
                media = movTextMp4,
                config = boundedCfg,
                inputTokenProvider = { "\$IN" },
                outputPath = outName,
                passLogPrefix = "/tmp/p"
            ).single().args
            assertHasArgPair(args, "-t", "12.000")
            assertHasArgPair(args, "-bsf:s", expectedBoundedSetts)
            assertHasArgPair(args, "-c:s", "copy")
            assertHasArgPair(args, "-map_chapters", "-1")
            assertHasArgPair(args, "-map_metadata:s", "-1")
            assertHasArgPair(args, "-metadata:s:a:0", "language=eng")
            assertHasArgPair(args, "-metadata:s:a:0", "title=English AAC")
            assertHasArgPair(args, "-metadata:s:s:0", "language=tur")
            assertHasArgPair(args, "-metadata:s:s:0", "title=Türkçe")
            assertHasArgPair(args, "-metadata:s:s:1", "language=eng")
            assertHasArgPair(args, "-metadata:s:s:1", "title=English")
            assertHasArgPair(args, "-movflags", "+faststart")
            if (subMode.requiresLosslessKeyframes) {
                assertHasArgPair(args, "-tag:v", "hvc1")
            }
        }

        // 2) Open-ended trim (start cut only, endT == null) with preserveSubtitles = true emits
        //    negative-PTS clamp setts without capping tail duration or emitting -t.
        val openEndCfg = ModeConfigState(
            mode = ProcessingMode.TRIM_VIDEO,
            trimCutStrategy = TrimCutStrategy.LOSSLESS_KEYFRAME,
            trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES,
            trimSubMode = TrimSubMode.FULL_LOSSLESS,
            startTimeInput = "00:10:00",
            endTimeInput = "",
            preserveSubtitles = true
        )
        val openEndArgs = FfmpegMath.buildFfmpegSteps(
            media = movTextMp4,
            config = openEndCfg,
            inputTokenProvider = { "\$IN" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertFalse("Open-ended trim must not emit -t", openEndArgs.contains("-t"))
        assertHasArgPair(openEndArgs, "-bsf:s", expectedOpenEndSetts)
        assertHasArgPair(openEndArgs, "-c:s", "copy")
        assertHasArgPair(openEndArgs, "-metadata:s:s:0", "language=tur")
        assertHasArgPair(openEndArgs, "-metadata:s:s:1", "language=eng")

        // 3) Direct appendTrimDurationAndMetadataArgs with missing clipDur also falls back to open-end setts.
        val noClipDurArgs = mutableListOf<String>()
        FfmpegMath.appendTrimDurationAndMetadataArgs(
            args = noClipDurArgs,
            media = movTextMp4,
            outputExtension = "mp4",
            preserveSubtitles = true,
            endT = "00:10:12",
            clipDur = null
        )
        assertFalse(noClipDurArgs.contains("-t"))
        assertHasArgPair(noClipDurArgs, "-bsf:s", expectedOpenEndSetts)

        // 4) preserveSubtitles = false NEVER emits -bsf:s (keeps -sn path untouched).
        val subsOffCfg = ModeConfigState(
            mode = ProcessingMode.TRIM_VIDEO,
            trimCutStrategy = TrimCutStrategy.LOSSLESS_KEYFRAME,
            trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES,
            trimSubMode = TrimSubMode.FULL_LOSSLESS,
            startTimeInput = "00:10:00",
            endTimeInput = "00:10:12",
            preserveSubtitles = false
        )
        val subsOffArgs = FfmpegMath.buildFfmpegSteps(
            media = movTextMp4,
            config = subsOffCfg,
            inputTokenProvider = { "\$IN" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertTrue(subsOffArgs.contains("-sn"))
        assertFalse("preserveSubtitles = false must never emit -bsf:s", subsOffArgs.contains("-bsf:s"))

        // 5) preserveSubtitles = true when preservedSubs is empty (bitmap-only tracks targeting MP4
        //    or subtitle-less media) NEVER emits -bsf:s.
        val bitmapOnlyMp4 = movTextMp4.copy(
            subtitleTracks = listOf(
                com.editerya.domain.SubtitleTrackInfo(0, 2, "hdmv_pgs_subtitle", "eng", "PGS")
            )
        )
        val bitmapMp4Args = mutableListOf<String>()
        FfmpegMath.appendTrimDurationAndMetadataArgs(
            args = bitmapMp4Args,
            media = bitmapOnlyMp4,
            outputExtension = "mp4",
            preserveSubtitles = true,
            endT = "00:10:12",
            clipDur = 12.0
        )
        assertFalse("Empty preservedSubs for MP4 must never emit -bsf:s", bitmapMp4Args.contains("-bsf:s"))

        val noSubArgs = FfmpegMath.buildFfmpegSteps(
            media = movTextMp4.copy(subtitleTracks = emptyList()),
            config = openEndCfg,
            inputTokenProvider = { "\$IN" },
            outputPath = "out.mp4",
            passLogPrefix = "/tmp/p"
        ).single().args
        assertTrue(noSubArgs.contains("-sn"))
        assertFalse("Subtitle-less media must never emit -bsf:s", noSubArgs.contains("-bsf:s"))
    }
}
