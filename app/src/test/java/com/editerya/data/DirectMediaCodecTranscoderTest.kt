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
}

