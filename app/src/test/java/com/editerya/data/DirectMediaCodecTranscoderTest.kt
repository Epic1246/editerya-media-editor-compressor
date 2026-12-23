package com.editerya.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToLong

class DirectMediaCodecTranscoderTest {

    private fun countKeptFramesOverDuration(
        sourceFps: Double,
        durationSec: Double,
        targetFps: Double = 30.0
    ): Int {
        val dropper = TargetFpsFrameDropper(targetFps = targetFps)
        val totalFrames = (sourceFps * durationSec).roundToLong().toInt()
        val frameIntervalUs = 1_000_000.0 / sourceFps
        var kept = 0
        for (i in 0 until totalFrames) {
            val ptsUs = (i * frameIntervalUs).roundToLong()
            if (dropper.shouldKeepFrame(ptsUs)) {
                kept++
            }
        }
        return kept
    }

    @Test
    fun frameDropperHitsExact30FpsAcrossCommonCadences() {
        // 10-second clips across 60, 59.94, 50 PAL, 48, and 120 FPS should all yield ~300 frames (~30 FPS)
        assertEquals(300, countKeptFramesOverDuration(sourceFps = 60.0, durationSec = 10.0))
        assertEquals(300, countKeptFramesOverDuration(sourceFps = 59.94, durationSec = 10.0))
        assertEquals(300, countKeptFramesOverDuration(sourceFps = 50.0, durationSec = 10.0))
        assertEquals(300, countKeptFramesOverDuration(sourceFps = 48.0, durationSec = 10.0))
        assertEquals(300, countKeptFramesOverDuration(sourceFps = 120.0, durationSec = 10.0))

        // Streams at or below 30 FPS should keep 100% of frames
        assertEquals(300, countKeptFramesOverDuration(sourceFps = 30.0, durationSec = 10.0))
        assertEquals(240, countKeptFramesOverDuration(sourceFps = 24.0, durationSec = 10.0))
    }

    @Test
    fun frameDropperReanchorsCleanlyAfterLongVfrPause() {
        val dropper = TargetFpsFrameDropper(targetFps = 30.0)
        assertTrue(dropper.shouldKeepFrame(0L))
        assertFalse(dropper.shouldKeepFrame(16_667L))
        // After a 500ms VFR screen-recording pause, the resumed frame is kept and accumulator re-anchors
        assertTrue(dropper.shouldKeepFrame(500_000L))
        assertFalse(dropper.shouldKeepFrame(516_667L))
        assertTrue(dropper.shouldKeepFrame(533_333L))
    }

    @Test
    fun hdrMetadataDetectionDistinguishesHdrFrom10BitSdr() {
        // Standard 8-bit BT.709 SDR
        assertFalse(
            DirectTranscodeMath.isHdrColorMetadata(
                colorTransfer = 3, // COLOR_TRANSFER_SDR_VIDEO
                colorStandard = 1, // COLOR_STANDARD_BT709
                profile = 8,       // AVCProfileHigh
                mime = "video/avc"
            )
        )
        // 10-bit SDR HEVC (Main10 profile = 2 with SDR transfer & BT.709) must NOT be misclassified as HDR
        assertFalse(
            DirectTranscodeMath.isHdrColorMetadata(
                colorTransfer = 3,
                colorStandard = 1,
                profile = 2, // HEVCProfileMain10
                mime = "video/hevc"
            )
        )
        // HDR10 (PQ / ST2084 = 6)
        assertTrue(
            DirectTranscodeMath.isHdrColorMetadata(
                colorTransfer = 6,
                colorStandard = 1,
                profile = null,
                mime = "video/hevc"
            )
        )
        // HLG (transfer = 7)
        assertTrue(
            DirectTranscodeMath.isHdrColorMetadata(
                colorTransfer = 7,
                colorStandard = null,
                profile = null,
                mime = "video/hevc"
            )
        )
        // BT.2020 color standard = 6 with untagged transfer defaults to HDR
        assertTrue(
            DirectTranscodeMath.isHdrColorMetadata(
                colorTransfer = null,
                colorStandard = 6,
                profile = null,
                mime = "video/hevc"
            )
        )
        // Wide-Gamut BT.2020 SDR (explicit COLOR_TRANSFER_SDR_VIDEO = 3) must NOT be misclassified as PQ HDR
        assertFalse(
            DirectTranscodeMath.isHdrColorMetadata(
                colorTransfer = 3,
                colorStandard = 6,
                profile = 2, // HEVCProfileMain10
                mime = "video/hevc"
            )
        )
        // Explicit HDR10 / HDR10+ profiles even when container omits color transfer tags
        assertTrue(
            DirectTranscodeMath.isHdrColorMetadata(
                colorTransfer = null,
                colorStandard = null,
                profile = 0x1000, // HEVCProfileMain10HDR10
                mime = "video/hevc"
            )
        )
        assertTrue(
            DirectTranscodeMath.isHdrColorMetadata(
                colorTransfer = null,
                colorStandard = null,
                profile = 0x2000, // AV1ProfileMain10HDR10Plus
                mime = "video/av01"
            )
        )
    }

    @Test
    fun untrimmedAvBaselinePreservesSyncAndGuardsCorruptOffsets() {
        // Normal aligned file
        assertEquals(0L, DirectTranscodeMath.resolveUntrimmedAvBaselineUs(0L, 0L))
        // 80ms initial video B-frame / edit-list delay with audio at 0ms -> baseline stays 0ms
        assertEquals(0L, DirectTranscodeMath.resolveUntrimmedAvBaselineUs(80_000L, 0L))
        // Lossless-cut clip starting at 12.5s -> strips leading offset while preserving exact 40ms A/V delta
        assertEquals(12_500_000L, DirectTranscodeMath.resolveUntrimmedAvBaselineUs(12_540_000L, 12_500_000L))
        // Missing or negative PTS -> fallback to independent per-track normalization
        assertNull(DirectTranscodeMath.resolveUntrimmedAvBaselineUs(null, 0L))
        assertNull(DirectTranscodeMath.resolveUntrimmedAvBaselineUs(0L, -1L))
        // Corrupt container with >2s divergence -> fallback to independent normalization
        assertNull(DirectTranscodeMath.resolveUntrimmedAvBaselineUs(0L, 5_000_000_000L))
    }

    @Test
    fun monotonicPtsSanitizerPreventsDuplicatesAndBackwardJumps() {
        // First frame clamps negative values cleanly to 0
        assertEquals(0L, DirectTranscodeMath.sanitizeMonotonicPtsUs(-5_000L, Long.MIN_VALUE, 16_667L))
        assertEquals(33_333L, DirectTranscodeMath.sanitizeMonotonicPtsUs(33_333L, 0L, 16_667L))
        // Duplicate timestamp advances by minStepUs
        assertEquals(50_000L, DirectTranscodeMath.sanitizeMonotonicPtsUs(33_333L, 33_333L, 16_667L))
        // Backward jump from lossless-cut edit-list advances monotonically
        assertEquals(51_000L, DirectTranscodeMath.sanitizeMonotonicPtsUs(12_000L, 50_000L, 1_000L))
    }

    @Test
    fun shaderColorModeRoutesTenBitHdrHlgWideGamutAndSdrCorrectly() {
        assertEquals(
            DirectShaderColorMode.PASSTHROUGH_8BIT,
            DirectMediaCodecTranscoder.resolveShaderColorMode(
                wants10BitHevc = false,
                inputIsHdr = false,
                sourceIsHlg = false,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = false
            )
        )
        assertEquals(
            DirectShaderColorMode.PASSTHROUGH_10BIT_HDR,
            DirectMediaCodecTranscoder.resolveShaderColorMode(
                wants10BitHevc = true,
                inputIsHdr = true,
                sourceIsHlg = false,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true
            )
        )
        assertEquals(
            DirectShaderColorMode.HDR_PQ_TO_SDR_BT709,
            DirectMediaCodecTranscoder.resolveShaderColorMode(
                wants10BitHevc = false,
                inputIsHdr = true,
                sourceIsHlg = false,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true
            )
        )
        assertEquals(
            DirectShaderColorMode.HDR_HLG_TO_SDR_BT709,
            DirectMediaCodecTranscoder.resolveShaderColorMode(
                wants10BitHevc = false,
                inputIsHdr = true,
                sourceIsHlg = true,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true
            )
        )
        assertEquals(
            DirectShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709,
            DirectMediaCodecTranscoder.resolveShaderColorMode(
                wants10BitHevc = false,
                inputIsHdr = false,
                sourceIsHlg = false,
                sourceIsWideGamutSdr = true,
                sourceIs10Bit = true
            )
        )
        assertEquals(
            DirectShaderColorMode.TENBIT_SDR_DITHER,
            DirectMediaCodecTranscoder.resolveShaderColorMode(
                wants10BitHevc = false,
                inputIsHdr = false,
                sourceIsHlg = false,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true
            )
        )
    }

    @Test
    fun alignDimensionEnforcesHardwareEncoderStrideAlignment() {
        assertEquals(1920, DirectTranscodeMath.alignDimension(1920, 16))
        assertEquals(1072, DirectTranscodeMath.alignDimension(1080, 16))
        assertEquals(1080, DirectTranscodeMath.alignDimension(1080, 2))
        assertEquals(720, DirectTranscodeMath.alignDimension(720, 16))
        assertEquals(1280, DirectTranscodeMath.alignDimension(1283, 8))
        assertEquals(16, DirectTranscodeMath.alignDimension(7, 2))
    }

    @Test
    fun ignDitherDisabledForTargetSizeAndBelow8Mbps() {
        // Target-size encodes ALWAYS disable IGN spatial dithering regardless of bitrate
        assertEquals(0.0f, DirectTranscodeMath.resolveIgnDitherStrength(isTargetSizeMode = true, videoBitrateBps = 1_500_000))
        assertEquals(0.0f, DirectTranscodeMath.resolveIgnDitherStrength(isTargetSizeMode = true, videoBitrateBps = 4_000_000))
        assertEquals(0.0f, DirectTranscodeMath.resolveIgnDitherStrength(isTargetSizeMode = true, videoBitrateBps = 8_000_000))
        assertEquals(0.0f, DirectTranscodeMath.resolveIgnDitherStrength(isTargetSizeMode = true, videoBitrateBps = 16_000_000))

        // Non-target-size (CRF) encodes disable IGN dithering below 8 Mbps and enable it at >= 8 Mbps
        assertEquals(0.0f, DirectTranscodeMath.resolveIgnDitherStrength(isTargetSizeMode = false, videoBitrateBps = 2_500_000))
        assertEquals(0.0f, DirectTranscodeMath.resolveIgnDitherStrength(isTargetSizeMode = false, videoBitrateBps = 7_999_999))
        assertEquals(1.0f, DirectTranscodeMath.resolveIgnDitherStrength(isTargetSizeMode = false, videoBitrateBps = 8_000_000))
        assertEquals(1.0f, DirectTranscodeMath.resolveIgnDitherStrength(isTargetSizeMode = false, videoBitrateBps = 14_000_000))
    }

    @Test
    fun pass1AnalysisDimensionsCapLongSideAt640AndAlignTo16() {
        val (w4k, h4k) = DirectTranscodeMath.computePass1AnalysisDimensions(3840, 2160)
        assertEquals(640, w4k)
        assertEquals(352, h4k)
        assertEquals(0, w4k % 16)
        assertEquals(0, h4k % 16)

        val (wPort, hPort) = DirectTranscodeMath.computePass1AnalysisDimensions(1080, 1920)
        assertEquals(352, wPort)
        assertEquals(640, hPort)

        // Small sources never upscale
        val (wSmall, hSmall) = DirectTranscodeMath.computePass1AnalysisDimensions(480, 360)
        assertTrue(wSmall <= 480 && hSmall <= 360)
        assertEquals(0, wSmall % 16)
        assertEquals(0, hSmall % 16)
    }

    @Test
    fun hardwareTwoPassRateControllerAllocatesComplexityAndPreventsHotVbrOvershoot() {
        // 24s video -> 10 MB target, 384 KB audio; easy first half (1.0), complex second half (2.5)
        val complexity = DoubleArray(24) { sec -> if (sec < 12) 1.0 else 2.5 }
        val controller = HardwareTwoPassRateController(
            strictTargetBytes = 10_000_000L,
            measuredAudioBytes = 384_000L,
            effectiveDurationSec = 24.0,
            bucketComplexity = complexity,
            sceneCutSeconds = setOf(9, 16)
        )

        // Second half weights must exceed first half weights (qcomp = 0.60 complexity allocation)
        val firstHalfAvgW = (0 until 12).map { controller.weights[it] }.average()
        val secondHalfAvgW = (12 until 24).map { controller.weights[it] }.average()
        assertTrue(
            "Complex second half weight ($secondHalfAvgW) must exceed easy first half ($firstHalfAvgW)",
            secondHalfAvgW > firstHalfAvgW * 1.35
        )

        // Simulate a hot Qualcomm hardware VBR encoder that emits +30% more bytes than requested
        val fps = 30
        val totalFrames = 24 * fps
        var currentBps = controller.initialBitrateBps()
        var firstHalfBytes = 0L
        var secondHalfBytes = 0L
        for (f in 0 until totalFrames) {
            val ptsUs = (f * 1_000_000L) / fps
            val hotFrameBytes = ((currentBps * 1.30) / (8.0 * fps)).toInt().coerceAtLeast(100)
            if (f < totalFrames / 2) firstHalfBytes += hotFrameBytes else secondHalfBytes += hotFrameBytes
            controller.onEncodedFrame(ptsUs, hotFrameBytes)?.let { updated ->
                currentBps = updated
            }
        }
        val totalProjectedFileBytes = controller.totalEncodedVideoBytes + controller.measuredAudioBytes + controller.muxOverheadBytes
        assertTrue(
            "Closed-loop controller must hold +30% hot VBR strictly under 10 MB (got $totalProjectedFileBytes bytes)",
            totalProjectedFileBytes <= 10_000_000L
        )
        assertTrue(
            "Closed-loop controller must use budget efficiently (>82% of 10 MB, got $totalProjectedFileBytes bytes)",
            totalProjectedFileBytes >= 8_200_000L
        )
        assertTrue(
            "Complex second half ($secondHalfBytes B) must receive more bits than easy first half ($firstHalfBytes B)",
            secondHalfBytes > firstHalfBytes
        )

        // Scene-cut IDR trigger fires on detected seconds and enforces >=2.5s cooldown
        assertTrue(controller.shouldRequestSceneCutSyncFrame(9_033_000L))
        assertFalse(controller.shouldRequestSceneCutSyncFrame(9_066_000L))
        assertTrue(controller.shouldRequestSceneCutSyncFrame(16_000_000L))
    }

    @Test
    fun hardwareTwoPassRateControllerAvoidsIdrDoubleBrakingAndAlignsExactSceneCuts() {
        val complexity = DoubleArray(24) { sec -> if (sec < 12) 1.0 else 2.5 }
        val controller = HardwareTwoPassRateController(
            strictTargetBytes = 10_000_000L,
            measuredAudioBytes = 384_000L,
            effectiveDurationSec = 24.0,
            bucketComplexity = complexity,
            sceneCutPtsUs = longArrayOf(9_833_000L, 16_466_000L)
        )

        // Exact-frame scene-cut alignment must NOT fire at start of second (9.033s); must fire at 9.833s
        assertFalse(controller.shouldRequestSceneCutSyncFrame(9_033_000L))
        assertTrue(controller.shouldRequestSceneCutSyncFrame(9_833_000L))
        assertFalse(controller.shouldRequestSceneCutSyncFrame(9_866_000L))
        assertTrue(controller.shouldRequestSceneCutSyncFrame(16_466_000L))

        // Simulate realistic 5s GOP IDR spikes (4.5x normal frame size) on +25% hot VBR
        val fps = 30
        val totalFrames = 24 * fps
        var currentBps = controller.initialBitrateBps()
        var updates = 0
        for (f in 0 until totalFrames) {
            val ptsUs = (f * 1_000_000L) / fps
            val isKey = (f % (5 * fps) == 0)
            val baseFrame = (currentBps * 1.25) / (8.0 * fps)
            val frameBytes = (baseFrame * if (isKey) 4.5 else 0.95).toInt().coerceAtLeast(100)
            controller.onEncodedFrame(ptsUs, frameBytes, isKeyFrame = isKey)?.let { updated ->
                currentBps = updated
                updates++
            }
        }
        val totalProjected = controller.totalEncodedVideoBytes + controller.measuredAudioBytes + controller.muxOverheadBytes
        assertTrue("Must stay strictly <= 10 MB under IDR spikes (got $totalProjected)", totalProjected <= 10_000_000L)
        assertTrue("Must retain high budget utilization (>= 85%, got $totalProjected)", totalProjected >= 8_500_000L)
        assertTrue("2.0s window + 8% delta must avoid HAL thrashing (updates=$updates)", updates in 1..10)
    }

    @Test
    fun singlePassClosedLoopAbrHitsTargetMbSmoothlyWithoutPass1Scan() {
        val controller = HardwareTwoPassRateController(
            strictTargetBytes = 10_000_000L,
            measuredAudioBytes = 384_000L,
            effectiveDurationSec = 24.0,
            bucketComplexity = null
        )
        val fps = 30
        val totalFrames = 24 * fps
        var currentBps = controller.initialBitrateBps()
        var updates = 0
        for (f in 0 until totalFrames) {
            val ptsUs = (f * 1_000_000L) / fps
            val isKey = (f % (5 * fps) == 0)
            val baseFrame = (currentBps * 1.25) / (8.0 * fps)
            val frameBytes = (baseFrame * if (isKey) 4.5 else 0.95).toInt().coerceAtLeast(100)
            controller.onEncodedFrame(ptsUs, frameBytes, isKeyFrame = isKey)?.let { updated ->
                currentBps = updated
                updates++
            }
        }
        val totalProjected = controller.totalEncodedVideoBytes + controller.measuredAudioBytes + controller.muxOverheadBytes
        assertTrue("Single-pass ABR must stay <= 10 MB (got $totalProjected)", totalProjected <= 10_000_000L)
        assertTrue("Single-pass ABR must retain >= 85% budget utilization (got $totalProjected)", totalProjected >= 8_500_000L)
        assertTrue("Single-pass ABR must emit <= 8 smooth updates (got $updates)", updates in 1..8)
    }

    @Test
    fun singlePassClosedLoopAbrPreventsLowBppOpeningIdrStarvationCollapse() {
        val controller = HardwareTwoPassRateController(
            strictTargetBytes = 10_000_000L,
            measuredAudioBytes = 384_000L,
            effectiveDurationSec = 24.0,
            bucketComplexity = null
        )
        val fps = 30
        val totalFrames = 24 * fps
        var currentBps = controller.initialBitrateBps()
        var minRequestedBps = currentBps
        var updates = 0
        for (f in 0 until totalFrames) {
            val ptsUs = (f * 1_000_000L) / fps
            val isKey = (f % (5 * fps) == 0)
            // Simulate heavy 4K 8x opening/periodic IDR spikes on +35% hot VBR
            val baseFrame = (currentBps * 1.35) / (8.0 * fps)
            val frameBytes = (baseFrame * if (isKey) 8.0 else 0.95).toInt().coerceAtLeast(100)
            controller.onEncodedFrame(ptsUs, frameBytes, isKeyFrame = isKey)?.let { updated ->
                currentBps = updated
                minRequestedBps = minOf(minRequestedBps, updated)
                updates++
            }
        }
        val totalProjected = controller.totalEncodedVideoBytes + controller.measuredAudioBytes + controller.muxOverheadBytes
        assertTrue("Low-BPP 4K ABR must stay <= 10 MB (got $totalProjected)", totalProjected <= 10_000_000L)
        assertTrue("Low-BPP 4K ABR must keep >= 85% budget usage (got $totalProjected)", totalProjected >= 8_500_000L)
        assertTrue(
            "Low-BPP 4K ABR must never starve below 50% avg bitrate (min=$minRequestedBps, avg=${controller.avgTargetVideoBps})",
            minRequestedBps >= (controller.avgTargetVideoBps * 0.49).toInt()
        )
        assertTrue("Low-BPP 4K ABR must emit <= 8 smooth updates (got $updates)", updates in 1..8)
    }

    @Test
    fun studioShadersStartAtByteZeroAndIncludeMedia3YuvHeader() {
        val shaders = DirectMediaCodecTranscoder.studioShaderSourcesForTest()
        assertEquals(4, shaders.size)
        for ((idx, shader) in shaders.withIndex()) {
            assertTrue(
                "Studio shader #$idx must start at byte 0 with '#version 300 es' (got: ${shader.take(32).replace("\n", "\\n")})",
                shader.startsWith("#version 300 es\n")
            )
            assertTrue(
                "Studio shader #$idx must include mapStudioColorToBt709Sdr",
                shader.contains("mapStudioColorToBt709Sdr(")
            )
            assertTrue(
                "Studio shader #$idx must guard pqEotfScalar against pow(0.0, ...) NaN",
                shader.contains("if (e <= 1e-6) return 0.0;")
            )
        }
        // Primary YUV shader matches Media3 / Khronos EXT_YUV_target (Adreno & Mali)
        assertTrue(shaders[0].contains("#extension GL_OES_EGL_image_external : require"))
        assertTrue(shaders[0].contains("#extension GL_EXT_YUV_target : require"))
        assertTrue(shaders[0].contains("uniform __samplerExternal2DY2YEXT sTexture;"))
        // Secondary YUV shader supports strict ESSL 3.00 without GL_OES_EGL_image_external
        assertFalse(shaders[1].contains("GL_OES_EGL_image_external"))
        assertTrue(shaders[1].contains("#extension GL_EXT_YUV_target : require"))
        // Tertiary YUV shader supports ANGLE / Samsung Xclipse
        assertTrue(shaders[2].contains("#extension GL_OES_EGL_image_external_essl3 : enable"))
        assertTrue(shaders[2].contains("#extension GL_EXT_YUV_target : require"))
        // Last-resort OES fallback
        assertTrue(shaders[3].contains("uniform samplerExternalOES sTexture;"))
    }

    @Test
    fun tenBitPassthroughShadersUseYuvSamplerWithoutEotfRoundTripAndDistinctModeId() {
        // Every DirectShaderColorMode must carry a distinct glModeInt (PASSTHROUGH_10BIT_HDR must never collide with PASSTHROUGH_8BIT)
        val allModes = DirectShaderColorMode.values()
        assertEquals(allModes.size, allModes.map { it.glModeInt }.toSet().size)
        assertTrue(
            DirectShaderColorMode.PASSTHROUGH_10BIT_HDR.glModeInt != DirectShaderColorMode.PASSTHROUGH_8BIT.glModeInt
        )

        val tenBitShaders = DirectMediaCodecTranscoder.tenBitPassthroughShaderSourcesForTest()
        assertEquals(3, tenBitShaders.size)
        for ((idx, shader) in tenBitShaders.withIndex()) {
            assertTrue(
                "10-bit passthrough shader #$idx must start at byte 0 with '#version 300 es'",
                shader.startsWith("#version 300 es\n")
            )
            assertTrue(
                "10-bit passthrough shader #$idx must require GL_EXT_YUV_target",
                shader.contains("#extension GL_EXT_YUV_target : require")
            )
            assertTrue(
                "10-bit passthrough shader #$idx must use __samplerExternal2DY2YEXT",
                shader.contains("uniform __samplerExternal2DY2YEXT sTexture;")
            )
            assertTrue(
                "10-bit passthrough shader #$idx must apply uYuvToRgbMatrix * (srcYuv - uYuvOffset)",
                shader.contains("uYuvToRgbMatrix * (srcYuv - uYuvOffset)")
            )
            assertFalse(
                "10-bit passthrough shader #$idx must NOT invoke HDR->SDR tone-mapping",
                shader.contains("mapStudioColorToBt709Sdr") || shader.contains("pqEotf") || shader.contains("hlgEotf")
            )
        }
        assertTrue(tenBitShaders[0].contains("#extension GL_OES_EGL_image_external : require"))
        assertFalse(tenBitShaders[1].contains("GL_OES_EGL_image_external"))
        assertTrue(tenBitShaders[2].contains("#extension GL_OES_EGL_image_external_essl3 : enable"))
    }

    @Test
    fun resolvePipelineCascadePrioritizesZeroRgbPureYuvFor10BitHevcAnd10BitTo8Bit() {
        // 1. Same-size 10-bit HEVC (HDR10 PQ/HLG OR non-HDR 10-bit El Camino):
        //    Direct Surface-to-Surface FIRST (zero OpenGL, zero RGB!), then Pure P010, then explicit-dataspace GPU.
        assertEquals(
            listOf(
                DirectVideoPipelineKind.DIRECT_SURFACE_TO_SURFACE,
                DirectVideoPipelineKind.PURE_P010_TO_P010,
                DirectVideoPipelineKind.GPU_SURFACE_WITH_DATASPACE
            ),
            DirectMediaCodecTranscoder.resolvePipelineCascade(
                wants10BitHevc = true,
                inputIsHdr = true,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true,
                isSameCodedSize = true,
                supportsP010Io = true,
                canUse10BitSurface = true,
                canUseNv12Packing = true
            )
        )
        assertEquals(
            listOf(
                DirectVideoPipelineKind.DIRECT_SURFACE_TO_SURFACE,
                DirectVideoPipelineKind.GPU_SURFACE_WITH_DATASPACE
            ),
            DirectMediaCodecTranscoder.resolvePipelineCascade(
                wants10BitHevc = true,
                inputIsHdr = false,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true,
                isSameCodedSize = true,
                supportsP010Io = false,
                canUse10BitSurface = false,
                canUseNv12Packing = true
            )
        )

        // 2. Resized 10-bit HEVC (4K -> 1080p): Pure P010 FIRST (zero RGB!), then explicit-dataspace RGBA1010102.
        assertEquals(
            listOf(
                DirectVideoPipelineKind.PURE_P010_TO_P010,
                DirectVideoPipelineKind.GPU_SURFACE_WITH_DATASPACE
            ),
            DirectMediaCodecTranscoder.resolvePipelineCascade(
                wants10BitHevc = true,
                inputIsHdr = true,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true,
                isSameCodedSize = false,
                supportsP010Io = true,
                canUse10BitSurface = true,
                canUseNv12Packing = true
            )
        )

        // 3. Non-HDR 10-bit BT.709 SDR (like El Camino) -> 8-bit H.264/H.265:
        //    Pure-YUV Native C/NEON P010 -> YUV420 with calibrated 10-Bit Perceptual Vibrancy LUT FIRST
        //    (zero OpenGL, zero PBO, zero OEM BT.601 CSC), then zero-copy Surface mode == 4 fallback.
        assertEquals(
            listOf(
                DirectVideoPipelineKind.PURE_YUV_TO_SDR8,
                DirectVideoPipelineKind.GPU_SURFACE_WITH_DATASPACE
            ),
            DirectMediaCodecTranscoder.resolvePipelineCascade(
                wants10BitHevc = false,
                inputIsHdr = false,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true,
                isSameCodedSize = true,
                supportsP010Io = false,
                canUse10BitSurface = false,
                canUseNv12Packing = true
            )
        )

        // 4. 10-bit HDR PQ / HLG / Wide-Gamut BT.2020 SDR -> 8-bit H.264/H.265:
        //    Fast zero-copy ES 3.0 Studio ITU-R BT.2390-9 Surface FIRST (no 52 MB 4K FBO/PBO stall),
        //    with offscreen NV12 packing as secondary fallback when <= 1080p.
        assertEquals(
            listOf(
                DirectVideoPipelineKind.GPU_SURFACE_WITH_DATASPACE,
                DirectVideoPipelineKind.GPU_STUDIO_TO_NV12_FLEXIBLE
            ),
            DirectMediaCodecTranscoder.resolvePipelineCascade(
                wants10BitHevc = false,
                inputIsHdr = true,
                sourceIsWideGamutSdr = false,
                sourceIs10Bit = true,
                isSameCodedSize = true,
                supportsP010Io = false,
                canUse10BitSurface = false,
                canUseNv12Packing = true
            )
        )
        assertEquals(
            listOf(
                DirectVideoPipelineKind.GPU_SURFACE_WITH_DATASPACE,
                DirectVideoPipelineKind.GPU_STUDIO_TO_NV12_FLEXIBLE
            ),
            DirectMediaCodecTranscoder.resolvePipelineCascade(
                wants10BitHevc = false,
                inputIsHdr = false,
                sourceIsWideGamutSdr = true,
                sourceIs10Bit = true,
                isSameCodedSize = false,
                supportsP010Io = false,
                canUse10BitSurface = false,
                canUseNv12Packing = true
            )
        )
    }

    @Test
    fun surfacePipelinesAlwaysConfigureColorFormatSurfaceNeverAbgr2101010() {
        val colorFormatSurface = 0x7F000789
        val colorFormatAbgr2101010 = 0x7F00AAA2
        val colorFormatYuvP010 = 0x36
        val colorFormatYuv420Flexible = 0x7F420888

        assertEquals(
            colorFormatSurface,
            DirectMediaCodecTranscoder.resolveEncoderInputColorFormat(DirectVideoPipelineKind.DIRECT_SURFACE_TO_SURFACE)
        )
        assertEquals(
            colorFormatSurface,
            DirectMediaCodecTranscoder.resolveEncoderInputColorFormat(DirectVideoPipelineKind.GPU_SURFACE_WITH_DATASPACE)
        )
        assertTrue(
            "GPU_SURFACE_WITH_DATASPACE must NEVER pass COLOR_Format32bitABGR2101010 to MediaCodec.configure before createInputSurface()",
            DirectMediaCodecTranscoder.resolveEncoderInputColorFormat(DirectVideoPipelineKind.GPU_SURFACE_WITH_DATASPACE) != colorFormatAbgr2101010
        )
        assertEquals(
            colorFormatYuvP010,
            DirectMediaCodecTranscoder.resolveEncoderInputColorFormat(DirectVideoPipelineKind.PURE_P010_TO_P010)
        )
        assertEquals(
            colorFormatYuv420Flexible,
            DirectMediaCodecTranscoder.resolveEncoderInputColorFormat(DirectVideoPipelineKind.PURE_YUV_TO_SDR8)
        )
        assertEquals(
            colorFormatYuv420Flexible,
            DirectMediaCodecTranscoder.resolveEncoderInputColorFormat(DirectVideoPipelineKind.GPU_STUDIO_TO_NV12_FLEXIBLE)
        )
    }

    @Test
    fun native10BitVibrancyLutsPreserveNeutralEndpointsAndBoostMidtoneChromaWithoutClipping() {
        // Luma endpoints remain strictly in Limited BT.709 [16..235]
        assertEquals(16, NativeTurboYuv.mapVibrancyLuma10To8(0))
        assertEquals(16, NativeTurboYuv.mapVibrancyLuma10To8(64))
        assertEquals(235, NativeTurboYuv.mapVibrancyLuma10To8(940))
        assertEquals(235, NativeTurboYuv.mapVibrancyLuma10To8(1023))

        // Shadows deepen slightly while mid-gray stays balanced (no crushed blacks, no blown highlights)
        val shadowRaw = Math.round(16.0 + 219.0 * 0.15).toInt() // 49
        val shadowVib = NativeTurboYuv.mapVibrancyLuma10To8(64 + Math.round(876.0 * 0.15).toInt())
        assertTrue("Shadow ($shadowVib) should stay rich and slightly deeper than linear ($shadowRaw)", shadowVib in 42..shadowRaw)
        val midVib = NativeTurboYuv.mapVibrancyLuma10To8(64 + 438)
        assertTrue("Midtone ($midVib) must remain near neutral 125", midVib in 123..128)

        // Chroma neutral 512 MUST map to exact 128 (zero color cast on grays/whites/blacks)
        assertEquals(128, NativeTurboYuv.mapVibrancyChroma10To8(512))

        // Midtone chroma (+20 in 8-bit units = 512 + 80) gets clean ~1.22x vibrancy lift
        val boostedPos = NativeTurboYuv.mapVibrancyChroma10To8(512 + 80)
        val boostedNeg = NativeTurboYuv.mapVibrancyChroma10To8(512 - 80)
        assertEquals(152, boostedPos)
        assertEquals(104, boostedNeg)

        // Extreme chroma (960 / 64) smoothly compresses via soft-knee inside [16..240] without hard clipping
        val hiPos = NativeTurboYuv.mapVibrancyChroma10To8(960)
        val hiNeg = NativeTurboYuv.mapVibrancyChroma10To8(64)
        assertTrue("High chroma ($hiPos) must stay cleanly below 240 via soft knee", hiPos in 225..238)
        assertTrue("Low chroma ($hiNeg) must stay cleanly above 16 via soft knee", hiNeg in 18..31)
    }

    @Test
    fun turboIpcCodecRoundTripsDiagnosticTraceCleanly() {
        val sampleTrace = "[Turbo] Direct:PURE_P010_TO_P010 | Enc=c2.qti.hevc.encoder | In=3840x1600 -> Out=1920x800(10bit=true)"
        val encoded = com.editerya.service.TurboIpcCodec.encodeResult(
            Media3TurboResult(
                success = true,
                elapsedSec = 4.2,
                outputHasAudio = true,
                outputIs10Bit = true,
                diagnosticTrace = sampleTrace
            )
        )
        val decoded = com.editerya.service.TurboIpcCodec.decodeResult(encoded)
        assertTrue(decoded.success)
        assertEquals(true, decoded.outputIs10Bit)
        assertEquals(sampleTrace, decoded.diagnosticTrace)
    }

    @Test
    fun nativeTurboYuvResolvesExactNdkLimitedAndFullDataSpaces() {
        // Exact NDK android/data_space.h values — Limited range MUST be preserved (never forced Full!)
        assertEquals(
            281083904,
            NativeTurboYuv.resolveDataSpace(
                colorStandard = 1, // COLOR_STANDARD_BT709
                colorTransfer = 3, // COLOR_TRANSFER_SDR_VIDEO
                colorRange = 2     // COLOR_RANGE_LIMITED
            )
        )
        assertEquals(
            298188800,
            NativeTurboYuv.resolveDataSpace(
                colorStandard = 6, // COLOR_STANDARD_BT2020
                colorTransfer = 6, // COLOR_TRANSFER_ST2084
                colorRange = 2     // COLOR_RANGE_LIMITED
            )
        )
        assertEquals(
            163971072,
            NativeTurboYuv.resolveDataSpace(
                colorStandard = 6, // COLOR_STANDARD_BT2020
                colorTransfer = 6, // COLOR_TRANSFER_ST2084
                colorRange = 1     // COLOR_RANGE_FULL
            )
        )
        assertEquals(
            302383104,
            NativeTurboYuv.resolveDataSpace(
                colorStandard = 6, // COLOR_STANDARD_BT2020
                colorTransfer = 7, // COLOR_TRANSFER_HLG
                colorRange = 2     // COLOR_RANGE_LIMITED
            )
        )
        assertEquals(
            281411584,
            NativeTurboYuv.resolveDataSpace(
                colorStandard = 6, // COLOR_STANDARD_BT2020
                colorTransfer = 3, // COLOR_TRANSFER_SDR_VIDEO (Wide-Gamut BT.2020 SDR)
                colorRange = 2     // COLOR_RANGE_LIMITED
            )
        )
    }

    @Test
    fun offscreenNv12PackerUsesExactBt709LimitedRangeMatrix() {
        val nv12Shader = OffscreenStudioNv12Renderer.FRAGMENT_SHADER_RGB_TO_NV12_ES3
        assertTrue(nv12Shader.startsWith("#version 300 es\n"))
        assertTrue(nv12Shader.contains("vec3(0.21263901, 0.71516868, 0.07219232)"))
        assertTrue(nv12Shader.contains("16.0 / 255.0"))
        assertTrue(nv12Shader.contains("219.0 / 255.0"))
        assertTrue(nv12Shader.contains("224.0 / 255.0"))
        assertTrue(nv12Shader.contains("235.0 / 255.0"))
        assertTrue(nv12Shader.contains("240.0 / 255.0"))

        val studioShaders = listOf(
            OffscreenStudioNv12Renderer.FRAGMENT_SHADER_STUDIO_YUV_MEDIA3,
            OffscreenStudioNv12Renderer.FRAGMENT_SHADER_STUDIO_YUV,
            OffscreenStudioNv12Renderer.FRAGMENT_SHADER_STUDIO_YUV_ALT,
            OffscreenStudioNv12Renderer.FRAGMENT_SHADER_STUDIO_OES_ES3
        )
        for ((idx, shader) in studioShaders.withIndex()) {
            assertTrue("Offscreen studio shader #$idx must start with #version 300 es", shader.startsWith("#version 300 es\n"))
            assertTrue("Offscreen studio shader #$idx must invoke mapStudioColorToBt709Sdr", shader.contains("mapStudioColorToBt709Sdr("))
        }
    }
}

