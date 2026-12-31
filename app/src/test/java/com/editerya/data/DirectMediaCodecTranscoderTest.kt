package com.editerya.data

import android.media.MediaCodecInfo
import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import kotlin.math.roundToLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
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
        // BT.2020 color standard = 6
        assertTrue(
            DirectTranscodeMath.isHdrColorMetadata(
                colorTransfer = null,
                colorStandard = 6,
                profile = null,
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
    fun encoderFormatAlwaysUsesColorFormatSurfaceAndCompletesPartialBt709Metadata() {
        // 1) Partial BT.709 10-bit SDR source (only KEY_COLOR_STANDARD=BT709, missing transfer & range)
        val partialBt709Source = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080).apply {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        }
        val enc10BitSdrFormat = DirectMediaCodecTranscoder.buildVideoEncoderFormat(
            videoMime = MediaFormat.MIMETYPE_VIDEO_HEVC,
            width = 1280,
            height = 720,
            bitrateBps = 3_000_000,
            vbrFallbackBitrateBps = 2_850_000,
            fps = 30,
            useCbr = true,
            withCbr = true,
            profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
            level = null,
            wants10BitHevc = true,
            inputIsHdr = false,
            sourceFormat = partialBt709Source
        )
        assertEquals(
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            enc10BitSdrFormat.getInteger(MediaFormat.KEY_COLOR_FORMAT)
        )
        assertEquals(
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
            enc10BitSdrFormat.getInteger(MediaFormat.KEY_PROFILE)
        )
        assertEquals(MediaFormat.COLOR_STANDARD_BT709, enc10BitSdrFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD))
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, enc10BitSdrFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER))
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED, enc10BitSdrFormat.getInteger(MediaFormat.KEY_COLOR_RANGE))

        // 2) Partial BT.709 with explicit full range preserves full range while completing SDR transfer
        val bt709FullRangeSource = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080).apply {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
        }
        val fullRangeTarget = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080)
        DirectMediaCodecTranscoder.copyColorMetadata(bt709FullRangeSource, fullRangeTarget, includeHdrStaticInfo = false)
        assertEquals(MediaFormat.COLOR_STANDARD_BT709, fullRangeTarget.getInteger(MediaFormat.KEY_COLOR_STANDARD))
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, fullRangeTarget.getInteger(MediaFormat.KEY_COLOR_TRANSFER))
        assertEquals(MediaFormat.COLOR_RANGE_FULL, fullRangeTarget.getInteger(MediaFormat.KEY_COLOR_RANGE))

        // 3) HDR10 10-bit HEVC keeps COLOR_FormatSurface, Main10HDR10 profile, BT.2020/ST2084, and HDR static info
        val hdrStaticBytes = byteArrayOf(0, 1, 2, 3, 4)
        val hdr10Source = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160).apply {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(hdrStaticBytes))
        }
        val enc10BitHdrFormat = DirectMediaCodecTranscoder.buildVideoEncoderFormat(
            videoMime = MediaFormat.MIMETYPE_VIDEO_HEVC,
            width = 1920,
            height = 1080,
            bitrateBps = 8_000_000,
            vbrFallbackBitrateBps = 7_600_000,
            fps = 30,
            useCbr = false,
            withCbr = false,
            profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
            level = null,
            wants10BitHevc = true,
            inputIsHdr = true,
            sourceFormat = hdr10Source
        )
        assertEquals(
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            enc10BitHdrFormat.getInteger(MediaFormat.KEY_COLOR_FORMAT)
        )
        assertEquals(
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
            enc10BitHdrFormat.getInteger(MediaFormat.KEY_PROFILE)
        )
        assertEquals(MediaFormat.COLOR_STANDARD_BT2020, enc10BitHdrFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD))
        assertEquals(MediaFormat.COLOR_TRANSFER_ST2084, enc10BitHdrFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER))
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED, enc10BitHdrFormat.getInteger(MediaFormat.KEY_COLOR_RANGE))
        assertTrue(enc10BitHdrFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO))

        // 4) Untagged source does not fabricate color keys
        val untaggedSource = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
        val untaggedTarget = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
        DirectMediaCodecTranscoder.copyColorMetadata(untaggedSource, untaggedTarget, includeHdrStaticInfo = false)
        assertFalse(untaggedTarget.containsKey(MediaFormat.KEY_COLOR_STANDARD))
        assertFalse(untaggedTarget.containsKey(MediaFormat.KEY_COLOR_TRANSFER))
        assertFalse(untaggedTarget.containsKey(MediaFormat.KEY_COLOR_RANGE))
    }

    @Test
    fun abgr2101010ColorFormatAndAospExtendedStandardUnwrappingAndMuxerBackfillWork() {
        // 1) ABGR2101010 flag sets 0x7F00AAA2 when enabled, COLOR_FormatSurface when disabled
        val src4k = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160).apply {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, 0x10007) // AOSP extended: PrimariesUnspecified + MatrixBT709_5
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        val unwrapped0x10007 = DirectTranscodeMath.unwrapAndroidColorStandard(0x10007)
        assertEquals(DirectTranscodeMath.PRIMARIES_UNSPECIFIED, unwrapped0x10007.primaries)
        assertEquals(DirectTranscodeMath.MATRIX_BT709, unwrapped0x10007.matrix)

        // 0x1000D = 0x10000 + PrimariesBT2020(6) + MatrixBT709_5(1) * 7
        val unwrapped0x1000D = DirectTranscodeMath.unwrapAndroidColorStandard(0x1000D)
        assertEquals(DirectTranscodeMath.PRIMARIES_BT2020, unwrapped0x1000D.primaries)
        assertEquals(DirectTranscodeMath.MATRIX_BT709, unwrapped0x1000D.matrix)
        assertTrue(DirectTranscodeMath.isHdrColorMetadata(null, 0x1000D, null, "video/hevc"))

        // 2) 4K 10-bit partial-tag BT.709 (0x10007 or FFprobe hint) resolves to AOSP BT.2020 + SDR + LIMITED
        val resolved4k = DirectTranscodeMath.resolveEffectiveColorMetadata(
            sourceFormat = src4k,
            hintPrimaries = "unknown",
            hintTransfer = "unknown",
            hintSpace = "bt709",
            hintRange = "tv",
            sourceIsHighBitDepth = true,
            wants10BitHevc = true
        )
        assertEquals(MediaFormat.COLOR_STANDARD_BT2020, resolved4k.colorStandard)
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, resolved4k.colorTransfer)
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED, resolved4k.colorRange)

        val encAbgr = DirectMediaCodecTranscoder.buildVideoEncoderFormat(
            videoMime = MediaFormat.MIMETYPE_VIDEO_HEVC,
            width = 1920,
            height = 1080,
            bitrateBps = 8_000_000,
            vbrFallbackBitrateBps = 7_600_000,
            fps = 30,
            useCbr = false,
            withCbr = false,
            profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
            level = null,
            wants10BitHevc = true,
            inputIsHdr = false,
            sourceFormat = src4k,
            useAbgr2101010ColorFormat = true,
            resolvedColor = resolved4k
        )
        assertEquals(
            DirectMediaCodecTranscoder.COLOR_FORMAT_32BIT_ABGR2101010,
            encAbgr.getInteger(MediaFormat.KEY_COLOR_FORMAT)
        )
        assertEquals(MediaFormat.COLOR_STANDARD_BT2020, encAbgr.getInteger(MediaFormat.KEY_COLOR_STANDARD))
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, encAbgr.getInteger(MediaFormat.KEY_COLOR_TRANSFER))
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED, encAbgr.getInteger(MediaFormat.KEY_COLOR_RANGE))

        // 3) 1080p 10-bit with 0x10007 resolves cleanly to BT.709 + SDR + LIMITED (NOT BT.2020)
        val src1080 = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080).apply {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, 0x10007)
        }
        val resolved1080 = DirectTranscodeMath.resolveEffectiveColorMetadata(
            sourceFormat = src1080,
            hintSpace = "bt709",
            sourceIsHighBitDepth = true,
            wants10BitHevc = true
        )
        assertEquals(MediaFormat.COLOR_STANDARD_BT709, resolved1080.colorStandard)
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, resolved1080.colorTransfer)
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED, resolved1080.colorRange)

        // 4) 4K 10-bit when container omits colr completely still uses FFprobe hintSpace=bt709 -> BT.2020
        val src4kNoColr = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160)
        val resolved4kHintOnly = DirectTranscodeMath.resolveEffectiveColorMetadata(
            sourceFormat = src4kNoColr,
            hintPrimaries = "unknown",
            hintTransfer = "unknown",
            hintSpace = "bt709",
            hintRange = "tv",
            sourceIsHighBitDepth = true,
            wants10BitHevc = true
        )
        assertEquals(MediaFormat.COLOR_STANDARD_BT2020, resolved4kHintOnly.colorStandard)
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, resolved4kHintOnly.colorTransfer)
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED, resolved4kHintOnly.colorRange)

        // 5) MediaMuxer color backfill fills missing keys & HDR static info without clobbering encoder-provided keys
        val hdrSrc = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160).apply {
            setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4)))
        }
        val muxerOut = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080).apply {
            // Simulate OEM encoder keeping range=FULL while dropping standard & transfer & HDR static info
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
        }
        DirectMediaCodecTranscoder.backfillMuxerColorMetadata(
            muxerFormat = muxerOut,
            resolvedColor = ResolvedDirectColor(
                colorStandard = MediaFormat.COLOR_STANDARD_BT2020,
                colorTransfer = MediaFormat.COLOR_TRANSFER_ST2084,
                colorRange = MediaFormat.COLOR_RANGE_LIMITED
            ),
            sourceFormat = hdrSrc,
            includeHdrStaticInfo = true
        )
        assertEquals(MediaFormat.COLOR_STANDARD_BT2020, muxerOut.getInteger(MediaFormat.KEY_COLOR_STANDARD))
        assertEquals(MediaFormat.COLOR_TRANSFER_ST2084, muxerOut.getInteger(MediaFormat.KEY_COLOR_TRANSFER))
        assertEquals(MediaFormat.COLOR_RANGE_FULL, muxerOut.getInteger(MediaFormat.KEY_COLOR_RANGE))
        assertTrue(muxerOut.containsKey(MediaFormat.KEY_HDR_STATIC_INFO))
    }

    @Test
    fun tenBitEncoderAttemptsPairProfileWithHighestSupportedLevelFirst() {
        val lvl51 = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
        val lvl52 = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52

        // 1) 10-bit SDR / HLG: primary HEVCProfileMain10 tries explicit level 5.1 FIRST with ABGR2101010,
        //    followed by level=null fallback and COLOR_FormatSurface fallback.
        val sdrAttempts = DirectMediaCodecTranscoder.buildTenBitEncoderAttempts(
            primaryProfile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
            useCbr = false,
            allow10BitSurface = true,
            inputIsHdr = false,
            highestHevc10Level = lvl51,
            highestHevc10HdrLevel = -1
        )
        assertTrue(sdrAttempts.size >= 4)
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, sdrAttempts[0].profile)
        assertEquals(lvl51, sdrAttempts[0].level)
        assertTrue(sdrAttempts[0].use10BitEgl)
        assertTrue(sdrAttempts[0].useAbgr2101010)
        assertEquals(null, sdrAttempts[1].level)
        assertTrue(sdrAttempts[1].useAbgr2101010)
        assertEquals(lvl51, sdrAttempts[2].level)
        assertFalse(sdrAttempts[2].useAbgr2101010)

        // 2) HDR10 PQ: primary HEVCProfileMain10HDR10 pairs with highestHevc10HdrLevel (5.2),
        //    then level=null, then Main10 with highestHevc10Level (5.1).
        val hdrAttempts = DirectMediaCodecTranscoder.buildTenBitEncoderAttempts(
            primaryProfile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
            useCbr = false,
            allow10BitSurface = true,
            inputIsHdr = true,
            highestHevc10Level = lvl51,
            highestHevc10HdrLevel = lvl52
        )
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10, hdrAttempts[0].profile)
        assertEquals(lvl52, hdrAttempts[0].level)
        assertTrue(hdrAttempts[0].useAbgr2101010)
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10, hdrAttempts[1].profile)
        assertEquals(null, hdrAttempts[1].level)
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, hdrAttempts[2].profile)
        assertEquals(lvl51, hdrAttempts[2].level)

        // 3) buildVideoEncoderFormat writes both KEY_PROFILE and KEY_LEVEL when level is provided
        val src4k = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160)
        val encFmt = DirectMediaCodecTranscoder.buildVideoEncoderFormat(
            videoMime = MediaFormat.MIMETYPE_VIDEO_HEVC,
            width = 3840,
            height = 2160,
            bitrateBps = 18_000_000,
            vbrFallbackBitrateBps = 17_000_000,
            fps = 30,
            useCbr = false,
            withCbr = false,
            profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
            level = lvl52,
            wants10BitHevc = true,
            inputIsHdr = true,
            sourceFormat = src4k,
            useAbgr2101010ColorFormat = true
        )
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10, encFmt.getInteger(MediaFormat.KEY_PROFILE))
        assertEquals(lvl52, encFmt.getInteger(MediaFormat.KEY_LEVEL))
        assertEquals(DirectMediaCodecTranscoder.COLOR_FORMAT_32BIT_ABGR2101010, encFmt.getInteger(MediaFormat.KEY_COLOR_FORMAT))
    }

    @Test
    fun resolveShaderColorModeCoversEightBitH264AndHevc8WhileKeepingTenBitHevcPassthrough() {
        // 1) Normal 8-bit SDR (H.264 & hevc8) -> PASSTHROUGH
        assertEquals(
            ShaderColorMode.PASSTHROUGH,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = false,
                sourceColorStandard = MediaFormat.COLOR_STANDARD_BT709,
                sourceColorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
                sourceCodedWidth = 1920,
                sourceCodedHeight = 1080,
                sourceIsHighBitDepth = false
            )
        )
        // <4K 10-bit BT.709 partial-tag SDR -> PASSTHROUGH
        assertEquals(
            ShaderColorMode.PASSTHROUGH,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = false,
                sourceColorStandard = 0x10007,
                sourceColorTransfer = null,
                hintSpace = "bt709",
                sourceCodedWidth = 1920,
                sourceCodedHeight = 1080,
                sourceIsHighBitDepth = true
            )
        )
        // Display-P3 SDR stays PASSTHROUGH (must NOT apply BT.2020 matrix to P3 primaries)
        assertEquals(
            ShaderColorMode.PASSTHROUGH,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = false,
                sourceColorStandard = DirectTranscodeMath.COLOR_STANDARD_DISPLAY_P3,
                sourceColorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
                hintPrimaries = "smpte432",
                sourceCodedWidth = 3840,
                sourceCodedHeight = 2160,
                sourceIsHighBitDepth = false
            )
        )

        // 2) CRITICAL PROTECTION: HDR 10-bit H.265 (PQ & HLG, wants10BitHevc = true) -> PASSTHROUGH
        assertEquals(
            ShaderColorMode.PASSTHROUGH,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = true,
                sourceColorStandard = MediaFormat.COLOR_STANDARD_BT2020,
                sourceColorTransfer = MediaFormat.COLOR_TRANSFER_ST2084,
                hintPrimaries = "bt2020",
                hintTransfer = "smpte2084",
                hintSpace = "bt2020nc",
                sourceCodedWidth = 3840,
                sourceCodedHeight = 2160,
                sourceIsHighBitDepth = true
            )
        )
        assertEquals(
            ShaderColorMode.PASSTHROUGH,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = true,
                sourceColorStandard = MediaFormat.COLOR_STANDARD_BT2020,
                sourceColorTransfer = MediaFormat.COLOR_TRANSFER_HLG,
                hintTransfer = "arib-std-b67",
                sourceCodedWidth = 3840,
                sourceCodedHeight = 2160,
                sourceIsHighBitDepth = true
            )
        )

        // 3) CRITICAL PROTECTION: Non-HDR 10-bit H.265 (4K bt709/unknown/unknown, wants10BitHevc = true) -> PASSTHROUGH
        assertEquals(
            ShaderColorMode.PASSTHROUGH,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = true,
                sourceColorStandard = 0x10007,
                sourceColorTransfer = null,
                hintPrimaries = "unknown",
                hintTransfer = "unknown",
                hintSpace = "bt709",
                sourceCodedWidth = 3840,
                sourceCodedHeight = 2160,
                sourceIsHighBitDepth = true
            )
        )

        // 4) Dolby Vision stays PASSTHROUGH even on 8-bit targets
        assertEquals(
            ShaderColorMode.PASSTHROUGH,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = false,
                sourceColorStandard = MediaFormat.COLOR_STANDARD_BT2020,
                sourceColorTransfer = MediaFormat.COLOR_TRANSFER_ST2084,
                sourceCodedWidth = 3840,
                sourceCodedHeight = 2160,
                sourceIsHighBitDepth = true,
                isDolbyVision = true
            )
        )

        // 5) 8-bit H.264 & 8-bit H.265 (hevc8) (both wants10BitHevc = false) + HDR10 PQ (MP4 & MKV/VP9 hint)
        val pqMp4Format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160).apply {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
        }
        assertEquals(
            ShaderColorMode.HDR_PQ_TO_SDR_BT2390,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = false,
                sourceFormat = pqMp4Format,
                sourceIsHighBitDepth = true
            )
        )
        // MKV/VP9 where MediaExtractor omits KEY_COLOR_TRANSFER but FFprobe probed smpte2084
        val vp9MkvFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_VP9, 3840, 2160)
        assertEquals(
            ShaderColorMode.HDR_PQ_TO_SDR_BT2390,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = false,
                sourceFormat = vp9MkvFormat,
                hintPrimaries = "bt2020",
                hintTransfer = "smpte2084",
                hintSpace = "bt2020nc",
                sourceIsHighBitDepth = true
            )
        )

        // 6) 8-bit H.264 / hevc8 + HLG (container tag & FFprobe hint)
        assertEquals(
            ShaderColorMode.HDR_HLG_TO_SDR_BT2390,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = false,
                sourceColorStandard = MediaFormat.COLOR_STANDARD_BT2020,
                sourceColorTransfer = MediaFormat.COLOR_TRANSFER_HLG,
                sourceCodedWidth = 3840,
                sourceCodedHeight = 2160,
                sourceIsHighBitDepth = true
            )
        )
        assertEquals(
            ShaderColorMode.HDR_HLG_TO_SDR_BT2390,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = false,
                sourceFormat = vp9MkvFormat,
                hintTransfer = "arib-std-b67",
                sourceIsHighBitDepth = true
            )
        )

        // 7) 8-bit H.264 & hevc8 + 4K 10-bit wide-gamut SDR (bt709/unknown/unknown, 0x10007 or containerless)
        val fourKPartialTag = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160).apply {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, 0x10007)
        }
        assertEquals(
            ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = false,
                sourceFormat = fourKPartialTag,
                hintPrimaries = "unknown",
                hintTransfer = "unknown",
                hintSpace = "bt709",
                sourceIsHighBitDepth = true
            )
        )
        val fourKContainerless = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160)
        assertEquals(
            ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = false,
                sourceFormat = fourKContainerless,
                hintPrimaries = "unknown",
                hintTransfer = "unknown",
                hintSpace = "bt709",
                sourceIsHighBitDepth = true
            )
        )
        // Explicit BT.2020 non-HDR SDR -> WIDE_GAMUT_BT2020_SDR_TO_BT709
        assertEquals(
            ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709,
            DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = false,
                sourceColorStandard = 0x1000D, // PrimariesBT2020 + MatrixBT709
                sourceColorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
                sourceCodedWidth = 1920,
                sourceCodedHeight = 1080,
                sourceIsHighBitDepth = true
            )
        )
    }

    @Test
    fun peakNitsParserBt2390SplineAndColorMathAreMonotonicAndNanFree() {
        // 1) Peak luminance resolution priority: MaxCLL -> CTA-861.3 -> MasterDisplay -> 1000 nit default
        assertEquals(4000f, DirectTranscodeMath.resolveHdrPeakNits(hintMaxCll = "4000,800"), 0.01f)
        assertEquals(
            2000f,
            DirectTranscodeMath.resolveHdrPeakNits(
                hintMaxCll = "0,0",
                hintMasterDisplay = "G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(20000000,50)"
            ),
            0.01f
        )
        val ctaBuf = ByteBuffer.allocate(25).apply {
            put(0, 0.toByte()) // Type 1 static metadata
            // max_display_mastering_luminance = 1500 (0x05DC LE)
            put(17, 0xDC.toByte())
            put(18, 0x05.toByte())
            // MaxCLL = 0 (unset -> must fall back to max mastering luminance 1500)
            put(21, 0)
            put(22, 0)
        }
        assertEquals(1500f, DirectTranscodeMath.resolveHdrPeakNits(hdrStaticInfo = ctaBuf), 0.01f)
        // Bogus / missing values fall back safely to 1000 nits
        assertEquals(1000f, DirectTranscodeMath.resolveHdrPeakNits(hintMaxCll = "50,10"), 0.01f)
        assertEquals(1000f, DirectTranscodeMath.resolveHdrPeakNits(), 0.01f)

        // 2) BT.2390 uniform constants remain strictly finite and well-conditioned across [250, 10000] nits
        for (peak in listOf(250f, 1000f, 4000f, 10000f)) {
            val p = DirectTranscodeMath.computeBt2390Params(peak)
            assertTrue(p.eMax in 0.5f..1.0f)
            assertTrue(p.maxLum in 0.1f..0.99f)
            assertTrue(p.ks in 0.0f..0.98f)
            assertTrue(p.invOneMinusKs.isFinite() && p.invOneMinusKs > 0f)
        }

        // 3) PQ BT.2390 reference math: black=0, D65 gray monotonic & neutral, 1000-nit peak -> ~1.0, zero NaN
        val params1000 = DirectTranscodeMath.computeBt2390Params(1000f)
        val pqBlack = DirectTranscodeMath.applyPqBt2390ToSdrBt709(0.0, 0.0, 0.0, params1000)
        assertEquals(0.0, pqBlack.first, 1e-6)
        assertEquals(0.0, pqBlack.second, 1e-6)
        assertEquals(0.0, pqBlack.third, 1e-6)

        val pqPeak1000 = DirectTranscodeMath.linearToPqScalar(1000.0 / 10_000.0)
        val pqWhite = DirectTranscodeMath.applyPqBt2390ToSdrBt709(pqPeak1000, pqPeak1000, pqPeak1000, params1000)
        assertEquals(1.0, pqWhite.first, 0.01)
        assertEquals(pqWhite.first, pqWhite.second, 1e-4)
        assertEquals(pqWhite.first, pqWhite.third, 1e-4)

        var prevLuma = -1.0
        for (step in 0..10) {
            val v = step / 10.0
            val (r, g, b) = DirectTranscodeMath.applyPqBt2390ToSdrBt709(v, v, v, params1000)
            assertTrue(r.isFinite() && g.isFinite() && b.isFinite())
            assertEquals(r, g, 1e-4)
            assertEquals(r, b, 1e-4)
            assertTrue("PQ BT.2390 ramp must be monotonic (prev=$prevLuma, cur=$r)", r >= prevLuma - 1e-6)
            prevLuma = r
        }

        // 5-nit HDR shadow must encode via inverse display gamma 1/2.2 (~0.186) rather than crushed camera BT.709 OETF (~0.108)
        val pq5Nit = DirectTranscodeMath.linearToPqScalar(5.0 / 10_000.0)
        val pqShadow = DirectTranscodeMath.applyPqBt2390ToSdrBt709(pq5Nit, pq5Nit, pq5Nit, params1000)
        assertEquals(0.186, pqShadow.first, 0.005)
        assertEquals(pqShadow.first, pqShadow.second, 1e-4)
        assertEquals(pqShadow.first, pqShadow.third, 1e-4)

        // Saturated out-of-BT.709-gamut BT.2020 pure red at peak PQ must never produce NaN or out-of-range
        val pqExtremeRed = DirectTranscodeMath.applyPqBt2390ToSdrBt709(1.0, 0.0, 0.0, params1000)
        assertTrue(pqExtremeRed.first in 0.0..1.0 && pqExtremeRed.second in 0.0..1.0 && pqExtremeRed.third in 0.0..1.0)
        assertTrue(pqExtremeRed.first > pqExtremeRed.second && pqExtremeRed.first > pqExtremeRed.third)

        // 4) HLG BT.2390 reference math: black=0, shadow encoded via 1/2.2 inverse display gamma (not crushed), 75% HLG diffuse white bright, peak=1.0
        val hlgBlack = DirectTranscodeMath.applyHlgBt2390ToSdrBt709(0.0, 0.0, 0.0)
        assertEquals(0.0, hlgBlack.first, 1e-6)
        val hlgShadow = DirectTranscodeMath.applyHlgBt2390ToSdrBt709(0.20, 0.20, 0.20)
        assertTrue("HLG shadow must use 1/2.2 inverse display gamma without crushing (got ${hlgShadow.first})", hlgShadow.first in 0.18..0.28)
        val hlgDiffuse75 = DirectTranscodeMath.applyHlgBt2390ToSdrBt709(0.75, 0.75, 0.75)
        assertTrue("HLG 75% diffuse white should map to bright SDR (got ${hlgDiffuse75.first})", hlgDiffuse75.first in 0.78..0.95)
        assertEquals(hlgDiffuse75.first, hlgDiffuse75.second, 1e-4)
        val hlgPeak = DirectTranscodeMath.applyHlgBt2390ToSdrBt709(1.0, 1.0, 1.0)
        assertEquals(1.0, hlgPeak.first, 0.01)

        // 5) Wide-gamut BT.2020 SDR -> BT.709: neutral grays are bit-exact identity; BT.2020 red boosts vividness
        val wgGray = DirectTranscodeMath.applyWideGamutBt2020SdrToBt709(0.5, 0.5, 0.5)
        assertEquals(0.5, wgGray.first, 1e-4)
        assertEquals(0.5, wgGray.second, 1e-4)
        assertEquals(0.5, wgGray.third, 1e-4)
        val wgRed = DirectTranscodeMath.applyWideGamutBt2020SdrToBt709(0.75, 0.25, 0.25)
        assertTrue("BT.2020 red must become more vivid in BT.709 (got R=${wgRed.first}, G=${wgRed.second})", wgRed.first > 0.75 && wgRed.second < 0.25)
        val wgExtreme = DirectTranscodeMath.applyWideGamutBt2020SdrToBt709(1.0, 0.0, 0.0)
        assertTrue(wgExtreme.first in 0.0..1.0 && wgExtreme.second in 0.0..1.0 && wgExtreme.third in 0.0..1.0)
    }

    @Test
    fun eightBitGlslOutputsTagBt709StripHdrStaticInfoAndPreserveDecoderYuvMatrix() {
        val hdrStatic = ByteBuffer.wrap(ByteArray(25) { it.toByte() })
        val hdrSource = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160).apply {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, hdrStatic)
        }

        // Both 8-bit H.264 and 8-bit H.265 (hevc8) with forceSdrBt709Output=true must write BT.709 SDR Limited and drop HDR static info
        for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)) {
            val encFmt = DirectMediaCodecTranscoder.buildVideoEncoderFormat(
                videoMime = mime,
                width = 1920,
                height = 1080,
                bitrateBps = 6_000_000,
                vbrFallbackBitrateBps = 5_700_000,
                fps = 30,
                useCbr = false,
                withCbr = false,
                profile = null,
                level = null,
                wants10BitHevc = false,
                inputIsHdr = true,
                sourceFormat = hdrSource,
                resolvedColor = DirectTranscodeMath.OUTPUT_SDR_BT709_COLOR,
                forceSdrBt709Output = true
            )
            assertEquals(MediaFormat.COLOR_STANDARD_BT709, encFmt.getInteger(MediaFormat.KEY_COLOR_STANDARD))
            assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, encFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER))
            assertEquals(MediaFormat.COLOR_RANGE_LIMITED, encFmt.getInteger(MediaFormat.KEY_COLOR_RANGE))
            assertFalse("8-bit SDR encoder format ($mime) must never carry KEY_HDR_STATIC_INFO", encFmt.containsKey(MediaFormat.KEY_HDR_STATIC_INFO))
        }

        // MediaMuxer SDR BT.709 sanitizer overwrites stale HDR tags and removes KEY_HDR_STATIC_INFO & hdr10-plus-info
        val dirtyMuxerFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080).apply {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(byteArrayOf(0, 1, 2, 3)))
            setByteBuffer("hdr10-plus-info", ByteBuffer.wrap(byteArrayOf(4, 5, 6)))
        }
        DirectMediaCodecTranscoder.applySdrBt709MuxerColorMetadata(dirtyMuxerFmt)
        assertEquals(MediaFormat.COLOR_STANDARD_BT709, dirtyMuxerFmt.getInteger(MediaFormat.KEY_COLOR_STANDARD))
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, dirtyMuxerFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER))
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED, dirtyMuxerFmt.getInteger(MediaFormat.KEY_COLOR_RANGE))
        assertFalse(dirtyMuxerFmt.containsKey(MediaFormat.KEY_HDR_STATIC_INFO))
        assertFalse(dirtyMuxerFmt.containsKey("hdr10-plus-info"))

        // Decoder input color separation:
        // - 4K bt709/unknown/unknown keeps BT.709 YUV matrix for samplerExternalOES (NOT BT.2020 YUV!)
        val decColor4kWideSdr = DirectTranscodeMath.resolveDecoderInputColor(
            shaderMode = ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709,
            sourceColorStandard = null,
            sourceColorRange = null,
            resolvedColor = ResolvedDirectColor(MediaFormat.COLOR_STANDARD_BT709, MediaFormat.COLOR_TRANSFER_SDR_VIDEO, MediaFormat.COLOR_RANGE_LIMITED),
            hintSpace = "bt709",
            hintRange = "tv"
        )
        assertEquals(MediaFormat.COLOR_STANDARD_BT709, decColor4kWideSdr.colorStandard)
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, decColor4kWideSdr.colorTransfer)

        // - MKV/VP9 PQ HDR lacking container colr fills BT.2020 + ST2084 + LIMITED for samplerExternalOES
        val decColorMkvPq = DirectTranscodeMath.resolveDecoderInputColor(
            shaderMode = ShaderColorMode.HDR_PQ_TO_SDR_BT2390,
            sourceColorStandard = null,
            sourceColorRange = null,
            resolvedColor = ResolvedDirectColor(MediaFormat.COLOR_STANDARD_BT2020, MediaFormat.COLOR_TRANSFER_ST2084, MediaFormat.COLOR_RANGE_LIMITED),
            hintSpace = "bt2020nc",
            hintRange = "tv"
        )
        assertEquals(MediaFormat.COLOR_STANDARD_BT2020, decColorMkvPq.colorStandard)
        assertEquals(MediaFormat.COLOR_TRANSFER_ST2084, decColorMkvPq.colorTransfer)
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED, decColorMkvPq.colorRange)

        // Shader contract & GPU log line checks
        val passthroughSrc = DirectMediaCodecTranscoder.fragmentShaderSourceForMode(ShaderColorMode.PASSTHROUGH)
        assertFalse(passthroughSrc.contains("BT2020_TO_BT709"))
        for (mode in listOf(
            ShaderColorMode.HDR_PQ_TO_SDR_BT2390,
            ShaderColorMode.HDR_HLG_TO_SDR_BT2390,
            ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709
        )) {
            val src = DirectMediaCodecTranscoder.fragmentShaderSourceForMode(mode)
            assertTrue(src.contains("#version 300 es"))
            assertTrue(src.contains("#extension GL_OES_EGL_image_external_essl3 : require"))
            assertTrue(src.contains("precision highp float;"))
            assertTrue(src.contains("BT2020_TO_BT709"))
            assertFalse("Shaders must be branch-free per job (no uMode switch)", src.contains("uMode"))
        }
        for (hdrMode in listOf(ShaderColorMode.HDR_PQ_TO_SDR_BT2390, ShaderColorMode.HDR_HLG_TO_SDR_BT2390)) {
            val hdrSrc = DirectMediaCodecTranscoder.fragmentShaderSourceForMode(hdrMode)
            assertTrue("HDR->SDR shader ($hdrMode) must use inverse display gamma (1/2.2)", hdrSrc.contains("1.0 / 2.2") && hdrSrc.contains("bt1886InvEotf"))
            assertFalse("HDR->SDR shader ($hdrMode) must not apply camera bt709Oetf to display-referred linear light", hdrSrc.contains("bt709Oetf"))
        }
        val wideGamutSrc = DirectMediaCodecTranscoder.fragmentShaderSourceForMode(ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709)
        assertTrue("Wide-gamut SDR shader must keep symmetric bt709Eotf + bt709Oetf untouched", wideGamutSrc.contains("bt709Eotf") && wideGamutSrc.contains("bt709Oetf"))
        assertFalse("Wide-gamut SDR shader must not use bt1886InvEotf", wideGamutSrc.contains("bt1886InvEotf"))
        assertTrue(
            DirectTranscodeMath.formatGpuColorModeLogLine(ShaderColorMode.HDR_PQ_TO_SDR_BT2390, 1000f, MediaFormat.MIMETYPE_VIDEO_AVC, false)
                .contains("[Turbo GPU] GLSL BT.2390 (PQ→SDR")
        )
        assertTrue(
            DirectTranscodeMath.formatGpuColorModeLogLine(ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709, null, MediaFormat.MIMETYPE_VIDEO_HEVC, false)
                .contains("[Turbo GPU] GLSL BT.2020→BT.709 (hevc8)")
        )
    }
}


