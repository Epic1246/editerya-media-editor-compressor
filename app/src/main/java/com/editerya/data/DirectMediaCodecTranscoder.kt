package com.editerya.data

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import com.editerya.domain.HdrSdrColorScience
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-Kotlin timing, frame-rate cadence, and HDR metadata helpers for [DirectMediaCodecTranscoder].
 */
internal object DirectTranscodeMath {
    private const val COLOR_TRANSFER_SDR_VIDEO = 3
    private const val COLOR_TRANSFER_ST2084 = 6
    private const val COLOR_TRANSFER_HLG = 7
    private const val COLOR_STANDARD_BT2020 = 6

    private const val HEVC_PROFILE_MAIN10_HDR10 = 0x1000
    private const val HEVC_PROFILE_MAIN10_HDR10_PLUS = 0x2000
    private const val VP9_PROFILE_2_HDR = 0x1000
    private const val VP9_PROFILE_3_HDR = 0x2000
    private const val VP9_PROFILE_2_HDR10_PLUS = 0x4000
    private const val VP9_PROFILE_3_HDR10_PLUS = 0x8000
    private const val AV1_PROFILE_MAIN10_HDR10 = 0x1000
    private const val AV1_PROFILE_MAIN10_HDR10_PLUS = 0x2000

    private const val MAX_SHARED_AV_OFFSET_US = 2_000_000L

    fun isHdrColorMetadata(
        colorTransfer: Int?,
        colorStandard: Int?,
        profile: Int?,
        mime: String?
    ): Boolean {
        if (colorTransfer == COLOR_TRANSFER_ST2084 || colorTransfer == COLOR_TRANSFER_HLG) {
            return true
        }
        if (colorStandard == COLOR_STANDARD_BT2020 && colorTransfer != COLOR_TRANSFER_SDR_VIDEO) {
            return true
        }
        if (profile != null && !mime.isNullOrBlank()) {
            when {
                mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) -> {
                    if (profile == HEVC_PROFILE_MAIN10_HDR10 || profile == HEVC_PROFILE_MAIN10_HDR10_PLUS) {
                        return true
                    }
                }
                mime.equals(MediaFormat.MIMETYPE_VIDEO_VP9, ignoreCase = true) -> {
                    if (profile == VP9_PROFILE_2_HDR ||
                        profile == VP9_PROFILE_3_HDR ||
                        profile == VP9_PROFILE_2_HDR10_PLUS ||
                        profile == VP9_PROFILE_3_HDR10_PLUS
                    ) {
                        return true
                    }
                }
                mime.equals("video/av01", ignoreCase = true) -> {
                    if (profile == AV1_PROFILE_MAIN10_HDR10 || profile == AV1_PROFILE_MAIN10_HDR10_PLUS) {
                        return true
                    }
                }
            }
        }
        return false
    }

    fun isMediaFormatHdr(format: MediaFormat): Boolean {
        val transfer = readIntOrNull(format, MediaFormat.KEY_COLOR_TRANSFER)
        val standard = readIntOrNull(format, MediaFormat.KEY_COLOR_STANDARD)
        val profile = readIntOrNull(format, MediaFormat.KEY_PROFILE)
        val mime = runCatching { format.getString(MediaFormat.KEY_MIME) }.getOrNull()
        return isHdrColorMetadata(transfer, standard, profile, mime)
    }

    fun isExplicitHdrTransfer(format: MediaFormat): Boolean {
        val transfer = readIntOrNull(format, MediaFormat.KEY_COLOR_TRANSFER)
        return transfer == COLOR_TRANSFER_ST2084 || transfer == COLOR_TRANSFER_HLG
    }

    /**
     * Resolves a shared starting PTS baseline for untrimmed clips so an initial video B-frame
     * or edit-list offset (e.g. video at 80ms, audio at 0ms) never shifts video ahead of audio.
     * Returns `null` if tracks diverge by >2s (malformed container timestamps) so each track
     * safely normalizes independently.
     */
    fun resolveUntrimmedAvBaselineUs(
        firstVideoPtsUs: Long?,
        firstAudioPtsUs: Long?
    ): Long? {
        if (firstVideoPtsUs == null || firstVideoPtsUs < 0L) return null
        if (firstAudioPtsUs == null || firstAudioPtsUs < 0L) return null
        if (abs(firstVideoPtsUs - firstAudioPtsUs) > MAX_SHARED_AV_OFFSET_US) return null
        return minOf(firstVideoPtsUs, firstAudioPtsUs).coerceAtLeast(0L)
    }

    fun sanitizeMonotonicPtsUs(
        candidatePtsUs: Long,
        lastPtsUs: Long,
        minStepUs: Long
    ): Long {
        val safeCandidate = candidatePtsUs.coerceAtLeast(0L)
        return if (lastPtsUs != Long.MIN_VALUE && safeCandidate <= lastPtsUs) {
            lastPtsUs + minStepUs.coerceAtLeast(1L)
        } else {
            safeCandidate
        }
    }

    /**
     * Aligns an encoded dimension downward to the hardware encoder's required stride multiple
     * (minimum 2 for YUV 4:2:0) so hardware encoders never produce horizontal stride skew.
     */
    fun alignDimension(value: Int, alignment: Int): Int {
        val safeAlign = alignment.coerceIn(2, 64).let { if (it % 2 == 0) it else it + 1 }
        val safeVal = value.coerceAtLeast(maxOf(16, safeAlign))
        val aligned = (safeVal / safeAlign) * safeAlign
        return aligned.coerceAtLeast(maxOf(16, safeAlign))
    }

    const val IGN_DITHER_MIN_BITRATE_BPS = 8_000_000

    /**
     * Suppresses 1-LSB spatial IGN dithering on all Target-Size encodes and on any encode below
     * [IGN_DITHER_MIN_BITRATE_BPS] (`8 Mbps`) so 1-pass hardware encoders never spend bits coding
     * random high-frequency dither noise as shimmering macroblocks. High-bitrate CRF encodes
     * (`>= 8 Mbps`) retain full anti-banding dithering.
     */
    fun resolveIgnDitherStrength(isTargetSizeMode: Boolean, videoBitrateBps: Int): Float =
        if (!isTargetSizeMode && videoBitrateBps >= IGN_DITHER_MIN_BITRATE_BPS) 1.0f else 0.0f

    /**
     * Computes a compact 16-aligned proxy resolution (`<= 640px` long side, never upscaling)
     * for ultra-fast hardware Pass 1 complexity profiling (~36x fewer pixels than 4K).
     */
    fun computePass1AnalysisDimensions(encW: Int, encH: Int): Pair<Int, Int> {
        val safeW = encW.coerceAtLeast(64)
        val safeH = encH.coerceAtLeast(64)
        val longSide = maxOf(safeW, safeH)
        val scale = if (longSide > 640) 640.0 / longSide.toDouble() else 1.0
        val rawW = (safeW * scale).roundToInt().coerceAtLeast(64)
        val rawH = (safeH * scale).roundToInt().coerceAtLeast(64)
        val alignedW = ((rawW / 16) * 16).coerceIn(64, alignDimension(safeW, 2))
        val alignedH = ((rawH / 16) * 16).coerceIn(64, alignDimension(safeH, 2))
        return alignedW to alignedH
    }

    private fun readIntOrNull(format: MediaFormat, key: String): Int? =
        if (format.containsKey(key)) runCatching { format.getInteger(key) }.getOrNull() else null
}

/**
 * Per-second complexity & scene-cut summary gathered by the fast hardware Pass 1 proxy scan.
 */
internal data class Pass1ComplexityProfile(
    val bucketComplexity: DoubleArray,
    val sceneCutSeconds: Set<Int> = emptySet(),
    val sceneCutPtsUs: LongArray = LongArray(0),
    val analyzedFrames: Int = 0
)

/**
 * Pure-Kotlin 2-Pass ABR bitrate allocator + real-time closed-loop hardware budget controller.
 *
 * Combines:
 * 1. x264/x265-style `qcomp = 0.60` complexity-weighted per-second bitrate allocation (from
 *    Pass 1's proxy fixed-QP scan, or uniform weights when Pass 1 is skipped).
 * 2. Exact byte-level budget tracking against `(strictTargetBytes - muxOverhead - audioBytes)`.
 * 3. Live hardware encoder gain calibration (`emaGain = actualBytes / requestedBytes`) so VBR
 *    encoders that run +20..35% hot (e.g. Qualcomm `c2.qti.avc.encoder`) are automatically pulled
 *    into exact compliance via `MediaCodec.PARAMETER_KEY_VIDEO_BITRATE`, eliminating both tiny
 *    and large target-MB overshoots while giving complex second-half scenes full bitrate.
 */
internal class HardwareTwoPassRateController(
    val strictTargetBytes: Long,
    val measuredAudioBytes: Long,
    val effectiveDurationSec: Double,
    bucketComplexity: DoubleArray?,
    val sceneCutSeconds: Set<Int> = emptySet(),
    val sceneCutPtsUs: LongArray = LongArray(0),
    private val minBitrateBps: Int = 64_000,
    private val maxBitrateBps: Int = 28_000_000
) {
    val totalBuckets: Int = kotlin.math.ceil(effectiveDurationSec.coerceAtLeast(0.5)).toInt().coerceAtLeast(1)
    val muxOverheadBytes: Long = maxOf((strictTargetBytes * 0.018).toLong() + 64_000L, 96_000L)
    val maxAllowedVideoBytes: Long = (strictTargetBytes - muxOverheadBytes - measuredAudioBytes.coerceAtLeast(0L))
        .coerceAtLeast((effectiveDurationSec.coerceAtLeast(0.5) * 8_000.0).toLong())
    val targetVideoBytes: Long = (maxAllowedVideoBytes * 0.962).toLong()
        .coerceAtLeast((effectiveDurationSec.coerceAtLeast(0.5) * 7_500.0).toLong())
    val avgTargetVideoBps: Double = (targetVideoBytes.toDouble() * 8.0) / effectiveDurationSec.coerceAtLeast(0.5)

    val weights: DoubleArray
    private val remainingWeightFrom: DoubleArray
    private val plannedCumBytesAtStart: DoubleArray

    var totalEncodedVideoBytes: Long = 0L
        private set
    private var windowEncodedBytes: Long = 0L
    private var windowNonKeyBytes: Long = 0L
    private var windowKeyFrameCount: Int = 0
    private var lastUpdatePtsUs: Long = 0L
    private var hasInitializedPts: Boolean = false
    private var emaGain: Double = 1.05
    var lastRequestedBps: Int
        private set
    private var lastSceneCutSyncPtsUs: Long = -5_000_000L
    private var nextSceneCutIdx: Int = 0

    init {
        val raw = DoubleArray(totalBuckets) { idx ->
            if (bucketComplexity != null && bucketComplexity.isNotEmpty()) {
                val srcIdx = ((idx.toDouble() / totalBuckets.toDouble()) * bucketComplexity.size)
                    .toInt()
                    .coerceIn(0, bucketComplexity.lastIndex)
                bucketComplexity[srcIdx].takeIf { it.isFinite() && it > 0.0 } ?: 1.0
            } else {
                1.0
            }
        }
        // Smooth 1-second complexity buckets with a gentle [0.20, 0.60, 0.20] kernel
        val smoothed = DoubleArray(totalBuckets) { i ->
            val prev = raw[(i - 1).coerceAtLeast(0)]
            val cur = raw[i]
            val next = raw[(i + 1).coerceAtMost(totalBuckets - 1)]
            0.20 * prev + 0.60 * cur + 0.20 * next
        }
        val meanRaw = smoothed.average().takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val compressed = DoubleArray(totalBuckets) { i ->
            val ratio = (smoothed[i] / meanRaw).coerceIn(0.15, 6.0)
            Math.pow(ratio, 0.60).coerceIn(0.65, 1.50)
        }
        val meanW = compressed.average().takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        weights = DoubleArray(totalBuckets) { i -> compressed[i] / meanW }

        remainingWeightFrom = DoubleArray(totalBuckets)
        var remAcc = 0.0
        for (i in totalBuckets - 1 downTo 0) {
            remAcc += weights[i]
            remainingWeightFrom[i] = remAcc
        }
        val totalWeight = remAcc.coerceAtLeast(1e-6)
        plannedCumBytesAtStart = DoubleArray(totalBuckets + 1)
        var cumW = 0.0
        for (i in 0 until totalBuckets) {
            plannedCumBytesAtStart[i] = targetVideoBytes.toDouble() * (cumW / totalWeight)
            cumW += weights[i]
        }
        plannedCumBytesAtStart[totalBuckets] = targetVideoBytes.toDouble()

        // Start near full target rate (0.94x) so opening scenes stay sharp while leaving headroom
        // for hardware VBR calibration over the 2-second closed-loop control windows.
        val openingBps = (avgTargetVideoBps * weights[0] * 0.94).roundToInt()
        lastRequestedBps = openingBps.coerceIn(
            minBitrateBps.coerceAtLeast(48_000),
            maxBitrateBps.coerceAtLeast(minBitrateBps.coerceAtLeast(48_000))
        )
    }

    fun initialBitrateBps(): Int = lastRequestedBps

    fun shouldRequestSceneCutSyncFrame(ptsUs: Long): Boolean {
        if (ptsUs < 1_500_000L) return false
        if (sceneCutPtsUs.isNotEmpty()) {
            while (nextSceneCutIdx < sceneCutPtsUs.size && sceneCutPtsUs[nextSceneCutIdx] < ptsUs - 120_000L) {
                nextSceneCutIdx++
            }
            if (nextSceneCutIdx < sceneCutPtsUs.size) {
                val targetPts = sceneCutPtsUs[nextSceneCutIdx]
                if (ptsUs >= targetPts - 40_000L && ptsUs <= targetPts + 120_000L) {
                    nextSceneCutIdx++
                    if (ptsUs - lastSceneCutSyncPtsUs >= 2_500_000L) {
                        lastSceneCutSyncPtsUs = ptsUs
                        return true
                    }
                }
            }
            return false
        }
        if (sceneCutSeconds.isEmpty()) return false
        val sec = (ptsUs / 1_000_000L).toInt()
        val fracUs = ptsUs % 1_000_000L
        if (sec in sceneCutSeconds && fracUs < 120_000L && ptsUs - lastSceneCutSyncPtsUs >= 2_500_000L) {
            lastSceneCutSyncPtsUs = ptsUs
            return true
        }
        return false
    }

    private fun plannedCumBytesAt(ptsUs: Long): Double {
        val secDouble = (ptsUs.coerceAtLeast(0L) / 1_000_000.0).coerceIn(0.0, totalBuckets.toDouble())
        val s = secDouble.toInt().coerceIn(0, totalBuckets - 1)
        val frac = (secDouble - s.toDouble()).coerceIn(0.0, 1.0)
        return plannedCumBytesAtStart[s] + (plannedCumBytesAtStart[s + 1] - plannedCumBytesAtStart[s]) * frac
    }

    /**
     * Records an encoded video frame and returns a new `PARAMETER_KEY_VIDEO_BITRATE` value
     * whenever the closed-loop controller determines an update (>= 7% delta over a >= 1.0 s
     * window) is needed. Separates IDR keyframe spikes from `emaGain` to prevent post-IDR
     * double-braking and avoid Codec2 HAL VBV resets.
     */
    fun onEncodedFrame(ptsUs: Long, frameBytes: Int, isKeyFrame: Boolean = false): Int? {
        if (frameBytes <= 0) return null
        val safePts = ptsUs.coerceAtLeast(0L)
        totalEncodedVideoBytes += frameBytes.toLong()
        windowEncodedBytes += frameBytes.toLong()
        if (isKeyFrame) {
            windowKeyFrameCount++
        } else {
            windowNonKeyBytes += frameBytes.toLong()
        }
        if (!hasInitializedPts) {
            hasInitializedPts = true
            lastUpdatePtsUs = safePts
            return null
        }
        val windowUs = safePts - lastUpdatePtsUs
        if (windowUs < 2_000_000L) return null

        val windowSec = (windowUs / 1_000_000.0).coerceAtLeast(0.25)
        val expectedWindowBytes = ((lastRequestedBps.toDouble() * windowSec) / 8.0).coerceAtLeast(1_024.0)
        if (windowKeyFrameCount == 0 && windowNonKeyBytes > 0L) {
            val instantGain = (windowNonKeyBytes.toDouble() / expectedWindowBytes).coerceIn(0.65, 1.80)
            emaGain = (0.72 * emaGain + 0.28 * instantGain).coerceIn(0.75, 1.65)
        } else if (windowNonKeyBytes > 0L) {
            // Exclude periodic IDR keyframe spikes from inflating emaGain (especially large 4K opening IDRs)
            val instantGain = ((windowNonKeyBytes.toDouble() * 1.05) / expectedWindowBytes).coerceIn(0.70, 1.50)
            emaGain = (0.84 * emaGain + 0.16 * instantGain).coerceIn(0.75, 1.65)
        }

        lastUpdatePtsUs = safePts
        windowEncodedBytes = 0L
        windowNonKeyBytes = 0L
        windowKeyFrameCount = 0

        val secDouble = (safePts / 1_000_000.0).coerceIn(0.0, effectiveDurationSec.coerceAtLeast(0.5))
        val s = secDouble.toInt().coerceIn(0, totalBuckets - 1)
        val frac = (secDouble - s.toDouble()).coerceIn(0.0, 0.999)
        val remainingBucketWeight = (remainingWeightFrom[s] - frac * weights[s]).coerceAtLeast(0.25)

        val remainingBytes = (targetVideoBytes - totalEncodedVideoBytes).toDouble()
        // Never starve hardware VBR below 50% of planned average bitrate (prevents 4K / low-BPP QP=51 collapse)
        val lowerClamp = maxOf(minBitrateBps, (avgTargetVideoBps * 0.50).roundToInt()).coerceAtLeast(48_000)
        val upperClamp = minOf(maxBitrateBps, (avgTargetVideoBps * 1.45).roundToInt()).coerceAtLeast(lowerClamp)

        if (remainingBytes <= 0.0) {
            val emergency = minBitrateBps.coerceAtLeast(48_000)
            if (emergency != lastRequestedBps) {
                lastRequestedBps = emergency
                return emergency
            }
            return null
        }

        val idealActualBps = ((remainingBytes * 8.0) / remainingBucketWeight) * weights[s]
        val cumPlanned = plannedCumBytesAt(safePts)
        val aheadBytes = totalEncodedVideoBytes.toDouble() - cumPlanned
        val aheadDenom = maxOf(cumPlanned, targetVideoBytes.toDouble() * 0.14).coerceAtLeast(32_000.0)
        val aheadRatio = aheadBytes / aheadDenom

        // Progressive anti-overshoot brake: damped during opening GOP (<4.5s) so a natural large
        // opening IDR never triggers a panic bitrate crash right before the 2nd IDR at t=5s.
        val progressFrac = (secDouble / effectiveDurationSec.coerceAtLeast(0.5)).coerceIn(0.0, 1.0)
        val openingDamp = if (secDouble < 4.5) 0.50 else 1.0
        val endGain = if (progressFrac > 0.75) 1.25 else 1.0
        val brakeFactor = when {
            aheadRatio > 0.05 -> {
                val maxDrop = if (secDouble < 4.5) 0.20 else 0.40
                (1.0 - ((aheadRatio - 0.03) * 1.25 * endGain * openingDamp).coerceAtMost(maxDrop))
                    .coerceAtLeast(1.0 - maxDrop)
            }
            aheadRatio < -0.05 -> (1.0 + ((-aheadRatio - 0.05) * 0.65).coerceAtMost(0.20))
            else -> 1.0
        }

        // Hard ceiling guard if projected finish would breach maxAllowedVideoBytes
        val hardCapBps = ((maxAllowedVideoBytes - totalEncodedVideoBytes).coerceAtLeast(0L).toDouble() * 8.0 /
            remainingBucketWeight * weights[s] / emaGain).coerceAtLeast(minBitrateBps.toDouble())

        var compensatedBps = ((idealActualBps * brakeFactor) / emaGain)
            .coerceAtMost(hardCapBps)
            .roundToInt()
            .coerceIn(lowerClamp, upperClamp)

        // Smooth step clamp (+/-22% per 2s window) so hardware VBR rate controllers never suffer
        // jarring quality drops or VBV resets unless hardCapBps requires steeper braking.
        val maxStepUp = (lastRequestedBps * 1.22).roundToInt()
        val maxStepDown = (lastRequestedBps * 0.78).roundToInt()
        if (compensatedBps > maxStepUp) {
            compensatedBps = maxStepUp
        } else if (compensatedBps < maxStepDown && compensatedBps > hardCapBps * 1.05) {
            compensatedBps = maxStepDown
        }
        compensatedBps = compensatedBps.coerceIn(lowerClamp, upperClamp)

        val relDelta = abs(compensatedBps - lastRequestedBps).toDouble() / lastRequestedBps.coerceAtLeast(1).toDouble()
        if (relDelta >= 0.08) {
            lastRequestedBps = compensatedBps
            return compensatedBps
        }
        return null
    }
}

/**
 * Fractional-accumulator frame dropper that hits exact target FPS across 60, 59.94, 50 PAL,
 * 48, 120 FPS, and VFR screen recordings without halving 50 FPS down to 25 FPS.
 */
internal class TargetFpsFrameDropper(
    targetFps: Double = 30.0,
    private val toleranceUs: Double = 2_000.0
) {
    private val stepUs: Double = 1_000_000.0 / targetFps.coerceAtLeast(1.0)
    private var hasKeptFrame = false
    private var nextTargetPtsUs = 0.0

    fun shouldKeepFrame(normalizedPtsUs: Long): Boolean {
        val pts = normalizedPtsUs.toDouble()
        if (!hasKeptFrame) {
            hasKeptFrame = true
            nextTargetPtsUs = pts + stepUs
            return true
        }
        if (pts < nextTargetPtsUs - toleranceUs) {
            return false
        }
        nextTargetPtsUs += stepUs
        // Re-anchor cleanly only after genuine VFR pauses (gap > 1 target frame) so regular
        // fractional cadences like 50 FPS PAL and 48 FPS preserve exact sub-frame phase.
        if (nextTargetPtsUs <= pts) {
            nextTargetPtsUs = pts + stepUs
        }
        return true
    }
}

data class AudioPreTranscodeResult(
    val success: Boolean,
    val audioFile: File? = null,
    val sharedBaselineUs: Long? = null,
    val errorDetail: String? = null,
    val isContainerOpenError: Boolean = false
)

internal enum class DirectShaderColorMode(val glModeInt: Int) {
    PASSTHROUGH_8BIT(0),
    HDR_PQ_TO_SDR_BT709(1),
    HDR_HLG_TO_SDR_BT709(2),
    WIDE_GAMUT_BT2020_SDR_TO_BT709(3),
    TENBIT_SDR_DITHER(4),
    PASSTHROUGH_10BIT_HDR(5)
}

data class DirectTranscodeRequest(
    val sourceUri: Uri,
    val outputFile: File,
    val tempDir: File,
    val videoMime: String,
    val preferredEncoderName: String?,
    val targetDisplayWidth: Int,
    val targetDisplayHeight: Int,
    val videoBitrateBps: Int,
    val targetFps: Int,
    val useCbr: Boolean,
    val dropTo30Fps: Boolean,
    val hasAudio: Boolean,
    val forceAudioReencode: Boolean,
    val audioBitrateBps: Int,
    val clipStartUs: Long?,
    val clipEndUs: Long?,
    val effectiveDurationSec: Double,
    val requestSdrToneMap: Boolean,
    val wants10BitHevc: Boolean = false,
    val supportsAbgr2101010: Boolean = false,
    val hdrEncoderName: String? = null,
    val highestAvcHighLevel: Int = -1,
    val highestHevcMainLevel: Int = -1,
    val highestHevc10Level: Int = -1,
    val vbrFallbackBitrateBps: Int = videoBitrateBps,
    val sourceIsHdr: Boolean = false,
    val sourceIs10Bit: Boolean = false,
    val sourceIsWideGamutSdr: Boolean = false,
    val sourceIsHlg: Boolean = false,
    val sourceColorRangeFull: Boolean = false,
    val sourceColorStandard: Int? = null,
    val sourceColorTransfer: Int? = null,
    val sourceColorRange: Int? = null,
    val sourceHdrStaticInfo: ByteArray? = null,
    val hdrPeakNits: Double = HdrSdrColorScience.DEFAULT_HDR_PEAK_NITS,
    val preEncodedAudioFile: File? = null,
    val preEncodedSharedBaselineUs: Long? = null,
    val iFrameIntervalSec: Int = 2,
    val widthAlignment: Int = 2,
    val heightAlignment: Int = 2,
    val isTargetSizeMode: Boolean = false,
    val maxComplexity: Int? = null,
    val targetSizeBytes: Long? = null,
    val minEncoderBitrateBps: Int = 64_000,
    val maxEncoderBitrateBps: Int = 28_000_000,
    val enableTwoPassH264Abr: Boolean = false
)

/**
 * Direct native Android MediaExtractor -> MediaCodec HW Decoder -> OpenGL ES 2.0/3.0 Surface ->
 * MediaCodec HW Encoder -> MediaMuxer hardware transcoder.
 *
 * Mirrors the exact minimal MediaFormat architecture used by standalone Android MediaCodec
 * compressors while supporting:
 * - True 10-bit HEVC Main10 / Main10HDR10 encoding via `GL_EXT_YUV_target` (`__samplerExternal2DY2YEXT`)
 *   + EGL ES 3.0 RGBA1010102 (`EGL_NONE` encoder surface attribs) + `COLOR_Format32bitABGR2101010`
 * - Studio ITU-R BT.2390-9 OpenGL ES 3.0 HDR->SDR + BT.2020->BT.709 tone-mapping & triangular dithering
 * - Audio-First AAC pre-transcoding & verification (failing fast at 0% if source audio is unreadable)
 * - Strict monotonic PTS sanitization for FFmpeg lossless-cut clips
 * - Verified trimmed audio sync (`SEEK_TO_PREVIOUS_SYNC` + written audio sample verification)
 */
internal object DirectMediaCodecTranscoder {

    private const val TIMEOUT_US = 10_000L
    private const val EGL_RECORDABLE_ANDROID = 0x3142
    private const val EGL_OPENGL_ES3_BIT = 0x0040
    private const val COLOR_FORMAT_32BIT_ABGR2101010 = 0x7F00AAA2
    const val ERROR_HDR_NEEDS_OPENGL = "DIRECT_HDR_NEEDS_OPENGL"

    /**
     * Resolves the OpenGL shader color pipeline for a [DirectTranscodeRequest] + container [MediaFormat].
     * Pure helper so unit tests verify exact HDR/HLG/Wide-Gamut/10-bit SDR routing cleanly.
     */
    internal fun resolveShaderColorMode(
        wants10BitHevc: Boolean,
        inputIsHdr: Boolean,
        sourceIsHlg: Boolean,
        sourceIsWideGamutSdr: Boolean,
        sourceIs10Bit: Boolean
    ): DirectShaderColorMode = when {
        wants10BitHevc -> DirectShaderColorMode.PASSTHROUGH_10BIT_HDR
        inputIsHdr -> if (sourceIsHlg) {
            DirectShaderColorMode.HDR_HLG_TO_SDR_BT709
        } else {
            DirectShaderColorMode.HDR_PQ_TO_SDR_BT709
        }
        sourceIsWideGamutSdr -> DirectShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709
        sourceIs10Bit -> DirectShaderColorMode.TENBIT_SDR_DITHER
        else -> DirectShaderColorMode.PASSTHROUGH_8BIT
    }

    /**
     * Fast (~15ms) upfront audio sanity check executed BEFORE video encoding when passing through
     * an existing AAC track: verifies MediaExtractor can find the audio track and read at least
     * one valid audio packet/CSD so broken audio fails immediately at 0% rather than 100%.
     * Returns `null` when healthy (or if the container itself cannot be opened, deferring container
     * parsing to the remux-aware pipeline), or a diagnostic error string when audio is unreadable.
     */
    fun verifyAudioTrackReadable(
        context: Context,
        sourceUri: Uri,
        clipStartUs: Long?
    ): String? {
        var extractor: MediaExtractor? = null
        var pfd: ParcelFileDescriptor? = null
        return try {
            val opened = runCatching { openExtractor(context, sourceUri) }.getOrNull() ?: return null
            val (ext, fd) = opened
            extractor = ext
            pfd = fd
            // If container has no video track either, let the video/container layer report it
            if (findTrackIndex(ext, "video/") < 0) return null
            val audioIdx = findTrackIndex(ext, "audio/")
            if (audioIdx < 0) return "No audio track found by MediaExtractor"
            val fmt = ext.getTrackFormat(audioIdx)
            val mime = fmt.getString(MediaFormat.KEY_MIME)
            if (mime.isNullOrBlank() || !mime.startsWith("audio/")) {
                return "Invalid audio MIME type: $mime"
            }
            ext.selectTrack(audioIdx)
            if (clipStartUs != null && clipStartUs > 0L) {
                ext.seekTo(clipStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            val probeBuf = ByteBuffer.allocateDirect(64 * 1024)
            val sampleSize = ext.readSampleData(probeBuf, 0)
            if (sampleSize <= 0) {
                "Source audio track yielded zero readable samples ($mime)"
            } else {
                null
            }
        } catch (t: Throwable) {
            "${t.javaClass.simpleName}: ${t.message.orEmpty()}"
        } finally {
            runCatching { extractor?.release() }
            runCatching { pfd?.close() }
        }
    }

    /**
     * Audio-First upfront AAC transcode executed BEFORE video encoding starts:
     * peeks the video track's initial PTS (for exact untrimmed A/V sync) and transcodes audio into
     * a clean standalone M4A file. Any audio incompatibility fails immediately at 0% (<1s).
     */
    fun preTranscodeAudioToAac(
        context: Context,
        sourceUri: Uri,
        outAudioFile: File,
        targetBitrateBps: Int,
        clipStartUs: Long?,
        clipEndUs: Long?,
        cancelFlag: AtomicBoolean
    ): AudioPreTranscodeResult {
        var initialVideoPtsUs: Long? = null
        if ((clipStartUs ?: 0L) <= 0L) {
            var vExt: MediaExtractor? = null
            var vPfd: ParcelFileDescriptor? = null
            try {
                val (ext, fd) = openExtractor(context, sourceUri)
                vExt = ext
                vPfd = fd
                val vIdx = findTrackIndex(ext, "video/")
                if (vIdx >= 0) {
                    ext.selectTrack(vIdx)
                    initialVideoPtsUs = ext.sampleTime.takeIf { it >= 0L }
                }
            } catch (_: Throwable) {
                // Best-effort initial video PTS peek
            } finally {
                runCatching { vExt?.release() }
                runCatching { vPfd?.close() }
            }
        }
        return transcodeAudioToAacFile(
            context = context,
            sourceUri = sourceUri,
            outAudioFile = outAudioFile,
            targetBitrateBps = targetBitrateBps.coerceIn(32_000, 768_000),
            clipStartUs = clipStartUs,
            clipEndUs = clipEndUs,
            untrimmedVideoFirstPtsUs = initialVideoPtsUs,
            cancelFlag = cancelFlag
        )
    }

    /**
     * Fast (~40-150ms) zero-reencode native MediaMuxer merge combining a freshly encoded
     * video-only MP4 with a pre-encoded Audio-First M4A track while preserving exact orientation.
     */
    /**
     * Extracts an already-compatible MP4 AAC audio track losslessly (~20-50 ms, zero re-encoding)
     * into a clean standalone `.m4a` file with strict monotonic PTS sanitization.
     * Isolating audio upfront lets Media3 Transformer run strictly video-only (preventing
     * Media3 1.11.1 EOS muxer/AudioSampleExporter crashes at 99-100% that otherwise trigger a
     * full second hardware video encode) AND exposes the exact byte size of the audio track
     * before video bitrate planning begins.
     */
    fun extractAudioCopyToM4a(
        context: Context,
        sourceUri: Uri,
        outAudioFile: File,
        clipStartUs: Long?,
        clipEndUs: Long?,
        cancelFlag: AtomicBoolean
    ): AudioPreTranscodeResult {
        var aExt: MediaExtractor? = null
        var aPfd: ParcelFileDescriptor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        return try {
            val (ext, pfd) = openExtractor(context, sourceUri)
            aExt = ext
            aPfd = pfd
            val aIdx = findTrackIndex(ext, "audio/")
            if (aIdx < 0) {
                return AudioPreTranscodeResult(
                    success = false,
                    errorDetail = "No audio track found for lossless AAC extract"
                )
            }
            val aFmt = ext.getTrackFormat(aIdx)
            val mime = aFmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (!mime.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true)) {
                return AudioPreTranscodeResult(
                    success = false,
                    errorDetail = "Audio track is not AAC ($mime)"
                )
            }

            // Probe first video PTS for exact untrimmed A/V sync baseline
            var firstVideoPtsUs: Long? = null
            val vIdx = findTrackIndex(ext, "video/")
            if (vIdx >= 0 && (clipStartUs == null || clipStartUs <= 0L)) {
                ext.selectTrack(vIdx)
                firstVideoPtsUs = ext.sampleTime.takeIf { it >= 0L }
                ext.unselectTrack(vIdx)
            }

            ext.selectTrack(aIdx)
            val safeStartUs = clipStartUs?.coerceAtLeast(0L) ?: 0L
            val baselineUs: Long
            if (safeStartUs > 0L) {
                ext.seekTo(safeStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                baselineUs = safeStartUs
            } else {
                val firstAudioPtsUs = ext.sampleTime.takeIf { it >= 0L }
                baselineUs = DirectTranscodeMath.resolveUntrimmedAvBaselineUs(
                    firstVideoPtsUs = firstVideoPtsUs,
                    firstAudioPtsUs = firstAudioPtsUs
                ) ?: 0L
            }

            if (outAudioFile.exists()) runCatching { outAudioFile.delete() }
            val outMux = MediaMuxer(outAudioFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = outMux
            val muxTrack = outMux.addTrack(aFmt)
            outMux.start()
            muxerStarted = true

            val buf = ByteBuffer.allocateDirect(256 * 1024)
            val info = MediaCodec.BufferInfo()
            var lastPtsUs = Long.MIN_VALUE
            var writtenSamples = 0

            while (!cancelFlag.get()) {
                val samplePts = ext.sampleTime
                if (samplePts < 0L) break
                if (clipEndUs != null && samplePts > clipEndUs) break
                buf.clear()
                val sz = ext.readSampleData(buf, 0)
                if (sz < 0) break
                if (safeStartUs > 0L && samplePts < safeStartUs) {
                    ext.advance()
                    continue
                }
                val normalizedPts = (samplePts - baselineUs).coerceAtLeast(0L)
                val safePts = DirectTranscodeMath.sanitizeMonotonicPtsUs(
                    candidatePtsUs = normalizedPts,
                    lastPtsUs = lastPtsUs,
                    minStepUs = 1_000L
                )
                info.offset = 0
                info.size = sz
                info.presentationTimeUs = safePts
                info.flags = mapExtractorFlagsToCodecFlags(ext.sampleFlags)
                outMux.writeSampleData(muxTrack, buf, info)
                lastPtsUs = safePts
                writtenSamples++
                ext.advance()
            }

            if (cancelFlag.get()) {
                runCatching { outAudioFile.delete() }
                return AudioPreTranscodeResult(success = false, errorDetail = "Cancelled")
            }
            if (writtenSamples == 0) {
                return AudioPreTranscodeResult(
                    success = false,
                    errorDetail = "No readable AAC samples in audio track"
                )
            }
            muxerStarted = false
            outMux.stop()
            if (!outAudioFile.exists() || outAudioFile.length() == 0L) {
                return AudioPreTranscodeResult(
                    success = false,
                    errorDetail = "Lossless AAC extract wrote empty file"
                )
            }
            AudioPreTranscodeResult(
                success = true,
                audioFile = outAudioFile,
                sharedBaselineUs = if (safeStartUs <= 0L) baselineUs else null
            )
        } catch (t: Throwable) {
            runCatching { outAudioFile.delete() }
            AudioPreTranscodeResult(
                success = false,
                errorDetail = "${t.javaClass.simpleName}: ${t.message.orEmpty()}"
            )
        } finally {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { aExt?.release() }
            runCatching { aPfd?.close() }
        }
    }

    fun muxVideoAndAudioFiles(
        videoOnlyFile: File,
        audioFile: File,
        outputFile: File,
        cancelFlag: AtomicBoolean,
        fallbackColorStandard: Int? = null,
        fallbackColorTransfer: Int? = null,
        fallbackColorRange: Int? = null,
        fallbackHdrStaticInfo: ByteArray? = null
    ): Boolean {
        var vExt: MediaExtractor? = null
        var aExt: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        return try {
            if (!videoOnlyFile.exists() || videoOnlyFile.length() == 0L) return false
            if (!audioFile.exists() || audioFile.length() == 0L) return false
            if (outputFile.exists()) runCatching { outputFile.delete() }

            val videoExtractor = MediaExtractor().apply { setDataSource(videoOnlyFile.absolutePath) }
            vExt = videoExtractor
            val vIdx = findTrackIndex(videoExtractor, "video/")
            if (vIdx < 0) return false
            val vFmt = videoExtractor.getTrackFormat(vIdx)
            if (fallbackColorStandard != null && !vFmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                runCatching { vFmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, fallbackColorStandard) }
            }
            if (fallbackColorTransfer != null && !vFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                runCatching { vFmt.setInteger(MediaFormat.KEY_COLOR_TRANSFER, fallbackColorTransfer) }
            }
            if (fallbackColorRange != null && !vFmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                runCatching { vFmt.setInteger(MediaFormat.KEY_COLOR_RANGE, fallbackColorRange) }
            }
            if (fallbackHdrStaticInfo != null && fallbackHdrStaticInfo.size >= 25 &&
                !vFmt.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
            ) {
                runCatching {
                    vFmt.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(fallbackHdrStaticInfo.copyOf()))
                }
            }
            val rotation = if (vFmt.containsKey(MediaFormat.KEY_ROTATION)) {
                runCatching { vFmt.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
            } else 0
            videoExtractor.selectTrack(vIdx)

            val audioExtractor = MediaExtractor().apply { setDataSource(audioFile.absolutePath) }
            aExt = audioExtractor
            val aIdx = findTrackIndex(audioExtractor, "audio/")
            if (aIdx < 0) return false
            val aFmt = audioExtractor.getTrackFormat(aIdx)
            audioExtractor.selectTrack(aIdx)

            val outMux = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = outMux
            if (rotation != 0) {
                runCatching { outMux.setOrientationHint(((rotation % 360) + 360) % 360) }
            }
            val muxVTrack = outMux.addTrack(vFmt)
            val muxATrack = outMux.addTrack(aFmt)
            outMux.start()
            muxerStarted = true

            val buf = ByteBuffer.allocateDirect(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var vDone = false
            var aDone = false
            var lastVPts = Long.MIN_VALUE
            var lastAPts = Long.MIN_VALUE
            var writtenVideo = 0
            var writtenAudio = 0

            while ((!vDone || !aDone) && !cancelFlag.get()) {
                val nextV = if (!vDone) videoExtractor.sampleTime else Long.MAX_VALUE
                val nextA = if (!aDone) audioExtractor.sampleTime else Long.MAX_VALUE
                if (!vDone && nextV < 0L) {
                    vDone = true
                    continue
                }
                if (!aDone && nextA < 0L) {
                    aDone = true
                    continue
                }
                val writeVideo = !vDone && (aDone || nextV <= nextA)
                val ext = if (writeVideo) videoExtractor else audioExtractor
                buf.clear()
                val sz = ext.readSampleData(buf, 0)
                if (sz < 0) {
                    if (writeVideo) vDone = true else aDone = true
                    continue
                }
                val rawPts = ext.sampleTime.coerceAtLeast(0L)
                val safePts = DirectTranscodeMath.sanitizeMonotonicPtsUs(
                    candidatePtsUs = rawPts,
                    lastPtsUs = if (writeVideo) lastVPts else lastAPts,
                    minStepUs = 1_000L
                )
                info.offset = 0
                info.size = sz
                info.presentationTimeUs = safePts
                info.flags = mapExtractorFlagsToCodecFlags(ext.sampleFlags)
                outMux.writeSampleData(if (writeVideo) muxVTrack else muxATrack, buf, info)
                if (writeVideo) {
                    lastVPts = safePts
                    writtenVideo++
                } else {
                    lastAPts = safePts
                    writtenAudio++
                }
                ext.advance()
            }

            if (cancelFlag.get() || writtenVideo == 0 || writtenAudio == 0) {
                return false
            }
            muxerStarted = false
            outMux.stop()
            outputFile.exists() && outputFile.length() > 0L
        } catch (_: Throwable) {
            false
        } finally {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { vExt?.release() }
            runCatching { aExt?.release() }
        }
    }

    fun transcode(
        context: Context,
        request: DirectTranscodeRequest,
        cancelFlag: AtomicBoolean,
        onProgress: (percent: Int, elapsedSec: Double, effectiveDurationSec: Double) -> Unit
    ): Media3TurboResult {
        val startUptimeMs = SystemClock.elapsedRealtime()
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) }
        var videoPfd: ParcelFileDescriptor? = null
        var audioPfd: ParcelFileDescriptor? = null
        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var videoDecoder: MediaCodec? = null
        var videoEncoder: MediaCodec? = null
        var inputSurface: CodecInputSurface? = null
        var outputSurface: CodecOutputSurface? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var tempAudioFile: File? = null

        try {
            if (cancelFlag.get()) {
                return Media3TurboResult(success = false, cancelled = true)
            }

            // 1. Open video extractor cleanly (supports file://, Photo Picker, and SAF URIs)
            val (vExt, vPfd) = openExtractor(context, request.sourceUri)
            videoExtractor = vExt
            videoPfd = vPfd

            val videoTrackIdx = findTrackIndex(vExt, "video/")
            if (videoTrackIdx < 0) {
                return Media3TurboResult(
                    success = false,
                    isUnsupportedFormat = true,
                    errorCodeName = "DIRECT_NO_VIDEO_TRACK",
                    errorDetail = "No video track found in source media",
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            }

            val inVideoFormat = vExt.getTrackFormat(videoTrackIdx)
            val inVideoMime = inVideoFormat.getString(MediaFormat.KEY_MIME)
                ?: return Media3TurboResult(
                    success = false,
                    isUnsupportedFormat = true,
                    errorCodeName = "DIRECT_UNKNOWN_VIDEO_MIME",
                    errorDetail = "Missing video MIME type",
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )

            // Resolve color pipeline:
            // - 10-bit HEVC uses true 10-bit RGBA1010102 + GL_EXT_YUV_target (__samplerExternal2DY2YEXT)
            //   passthrough with exact source YUV->RGB matrix (BT.2020/BT.709/BT.601), EGL_NONE encoder
            //   surface attribs (never overriding Limited range to Full!), and complete colr/HDR10 tags.
            // - 8-bit SDR from 10-bit HDR (PQ/HLG) or wide-gamut BT.2020 SDR runs directly through our
            //   own Studio ITU-R BT.2390-9 OpenGL ES 3.0 shader (bypassing both OEM decoder tone-map
            //   no-ops AND Media3's dim sdrMax=500 / green-channel-.y shader bugs!).
            val inColorStandard = if (inVideoFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                runCatching { inVideoFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD) }.getOrNull()
            } else null
            val inColorTransfer = if (inVideoFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                runCatching { inVideoFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()
            } else null
            val inColorRange = if (inVideoFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                runCatching { inVideoFormat.getInteger(MediaFormat.KEY_COLOR_RANGE) }.getOrNull()
            } else null
            val inHdrStaticInfoBytes = if (inVideoFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) {
                runCatching {
                    inVideoFormat.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.let { buf ->
                        val dup = buf.duplicate()
                        dup.rewind()
                        ByteArray(dup.remaining()).also { dup.get(it) }
                    }
                }.getOrNull()?.takeIf { it.size >= 25 }
            } else null

            val inputIsHdr = DirectTranscodeMath.isMediaFormatHdr(inVideoFormat) || request.sourceIsHdr
            val inputIsHlg = inColorTransfer == MediaFormat.COLOR_TRANSFER_HLG ||
                request.sourceColorTransfer == MediaFormat.COLOR_TRANSFER_HLG ||
                request.sourceIsHlg
            val inputRangeFull = when {
                inColorRange == MediaFormat.COLOR_RANGE_FULL -> true
                inColorRange == MediaFormat.COLOR_RANGE_LIMITED -> false
                request.sourceColorRange == MediaFormat.COLOR_RANGE_FULL -> true
                request.sourceColorRange == MediaFormat.COLOR_RANGE_LIMITED -> false
                else -> request.sourceColorRangeFull
            }
            val effectiveColorStandard = inColorStandard
                ?: request.sourceColorStandard
                ?: when {
                    inputIsHdr || request.sourceIsWideGamutSdr -> MediaFormat.COLOR_STANDARD_BT2020
                    else -> MediaFormat.COLOR_STANDARD_BT709
                }
            val effectiveColorTransfer = inColorTransfer
                ?: request.sourceColorTransfer
                ?: when {
                    inputIsHlg -> MediaFormat.COLOR_TRANSFER_HLG
                    inputIsHdr -> MediaFormat.COLOR_TRANSFER_ST2084
                    else -> MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                }
            val effectiveColorRange = inColorRange
                ?: request.sourceColorRange
                ?: if (inputRangeFull) MediaFormat.COLOR_RANGE_FULL else MediaFormat.COLOR_RANGE_LIMITED
            val effectiveHdrStaticInfo = inHdrStaticInfoBytes ?: request.sourceHdrStaticInfo

            val wants10BitHevc = request.wants10BitHevc &&
                request.videoMime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
            val canUse10BitSurface = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                request.supportsAbgr2101010

            if (wants10BitHevc && inputIsHdr && !canUse10BitSurface) {
                return Media3TurboResult(
                    success = false,
                    isUnsupportedFormat = false,
                    errorCodeName = ERROR_HDR_NEEDS_OPENGL,
                    errorDetail = "10-bit HDR source requires Android 12+ RGBA1010102 surface",
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            }

            val shaderColorMode = resolveShaderColorMode(
                wants10BitHevc = wants10BitHevc,
                inputIsHdr = inputIsHdr,
                sourceIsHlg = inputIsHlg,
                sourceIsWideGamutSdr = request.sourceIsWideGamutSdr,
                sourceIs10Bit = request.sourceIs10Bit
            )

            val rotation = resolveVideoRotation(context, request.sourceUri, inVideoFormat)
            val isRotated = rotation == 90 || rotation == 270
            val rawEncW = if (isRotated) request.targetDisplayHeight else request.targetDisplayWidth
            val rawEncH = if (isRotated) request.targetDisplayWidth else request.targetDisplayHeight
            val encW = DirectTranscodeMath.alignDimension(rawEncW, request.widthAlignment)
            val encH = DirectTranscodeMath.alignDimension(rawEncH, request.heightAlignment)
            val safeFps = request.targetFps.coerceIn(15, 120)

            // Select video track early so we can peek its initial PTS for untrimmed A/V sync baseline
            vExt.selectTrack(videoTrackIdx)
            val clipStartUs = request.clipStartUs ?: 0L
            val clipEndUs = request.clipEndUs
            if (clipStartUs > 0L) {
                vExt.seekTo(clipStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            val initialVideoPtsUs = if (clipStartUs <= 0L) vExt.sampleTime.takeIf { it >= 0L } else null

            // 2. Prepare audio source track FIRST (reusing Audio-First pre-encoded M4A if already
            //    prepared upfront, or transcoding to AAC before a single video frame is decoded)
            var audioTrackIndexInExtractor = -1
            var audioMuxFormat: MediaFormat? = null
            var audioPtsOffsetUs = 0L
            var audioUsesOriginalTimeline = false
            var sharedAvBaselineUs: Long? = null

            if (request.hasAudio) {
                val preAudio = request.preEncodedAudioFile
                if (preAudio != null && preAudio.exists() && preAudio.length() > 0L) {
                    val aExt = MediaExtractor()
                    try {
                        aExt.setDataSource(preAudio.absolutePath)
                        val idx = findTrackIndex(aExt, "audio/")
                        if (idx >= 0) {
                            audioExtractor = aExt
                            audioTrackIndexInExtractor = idx
                            audioMuxFormat = aExt.getTrackFormat(idx)
                            aExt.selectTrack(idx)
                            audioPtsOffsetUs = 0L
                            audioUsesOriginalTimeline = false
                            sharedAvBaselineUs = request.preEncodedSharedBaselineUs
                        } else {
                            runCatching { aExt.release() }
                        }
                    } catch (t: Throwable) {
                        runCatching { aExt.release() }
                        throw t
                    }
                } else {
                    val srcAudioTrackIdx = findTrackIndex(vExt, "audio/")
                    if (srcAudioTrackIdx >= 0) {
                        val srcAudioFmt = vExt.getTrackFormat(srcAudioTrackIdx)
                        val srcAudioMime = srcAudioFmt.getString(MediaFormat.KEY_MIME).orEmpty()
                        val isMp4SafeAudio = srcAudioMime.equals("audio/mp4a-latm", ignoreCase = true) ||
                            srcAudioMime.equals("audio/mpeg", ignoreCase = true)
                        val mustTranscodeAudio = request.forceAudioReencode || !isMp4SafeAudio

                        if (mustTranscodeAudio) {
                            val tmpAudio = File(request.tempDir, "direct_audio_${System.nanoTime()}.m4a")
                            tempAudioFile = tmpAudio
                            val audioRes = transcodeAudioToAacFile(
                                context = context,
                                sourceUri = request.sourceUri,
                                outAudioFile = tmpAudio,
                                targetBitrateBps = request.audioBitrateBps.coerceIn(32_000, 768_000),
                                clipStartUs = request.clipStartUs,
                                clipEndUs = request.clipEndUs,
                                untrimmedVideoFirstPtsUs = initialVideoPtsUs,
                                cancelFlag = cancelFlag
                            )
                            if (cancelFlag.get()) {
                                return Media3TurboResult(
                                    success = false,
                                    cancelled = true,
                                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                                )
                            }
                            if (audioRes.success && tmpAudio.exists() && tmpAudio.length() > 0L) {
                                val aExt = MediaExtractor()
                                try {
                                    aExt.setDataSource(tmpAudio.absolutePath)
                                    val idx = findTrackIndex(aExt, "audio/")
                                    if (idx >= 0) {
                                        audioExtractor = aExt
                                        audioTrackIndexInExtractor = idx
                                        audioMuxFormat = aExt.getTrackFormat(idx)
                                        aExt.selectTrack(idx)
                                        audioPtsOffsetUs = 0L
                                        audioUsesOriginalTimeline = false
                                        sharedAvBaselineUs = audioRes.sharedBaselineUs
                                    } else {
                                        runCatching { aExt.release() }
                                    }
                                } catch (t: Throwable) {
                                    runCatching { aExt.release() }
                                    throw t
                                }
                            }
                            // Never silently drop audio or bypass target-size audio bitrate compression
                            // when audio re-encoding was explicitly required; fail immediately at 0%!
                            if (audioExtractor == null) {
                                return Media3TurboResult(
                                    success = false,
                                    isUnsupportedFormat = true,
                                    errorCodeName = "ERROR_CODE_AUDIO_PROCESSING_FAILED",
                                    errorDetail = audioRes.errorDetail ?: "Direct audio transcode failed ($srcAudioMime)",
                                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                                )
                            }
                        } else if (isMp4SafeAudio) {
                            // Pass-through original MP4-safe audio track when re-encode wasn't needed
                            val (aExt, aPfd) = openExtractor(context, request.sourceUri)
                            audioExtractor = aExt
                            audioPfd = aPfd
                            val idx = findTrackIndex(aExt, "audio/")
                            if (idx >= 0) {
                                audioTrackIndexInExtractor = idx
                                audioMuxFormat = aExt.getTrackFormat(idx)
                                aExt.selectTrack(idx)
                                audioUsesOriginalTimeline = true
                                if (clipStartUs > 0L) {
                                    aExt.seekTo(clipStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                                    audioPtsOffsetUs = clipStartUs
                                } else {
                                    val initialAudioPtsUs = aExt.sampleTime.takeIf { it >= 0L }
                                    sharedAvBaselineUs = DirectTranscodeMath.resolveUntrimmedAvBaselineUs(
                                        firstVideoPtsUs = initialVideoPtsUs,
                                        firstAudioPtsUs = initialAudioPtsUs
                                    )
                                    audioPtsOffsetUs = sharedAvBaselineUs ?: 0L
                                }
                            }
                        }
                    }
                }
            }

            if (cancelFlag.get()) {
                return Media3TurboResult(
                    success = false,
                    cancelled = true,
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            }

            // 2.5. Fast hardware 2-Pass ABR complexity profiling + closed-loop budget controller
            //      for H.264 Target-Size encodes (eliminates front-loaded VBV starvation,
            //      second-half quality collapse, and hardware VBR target-MB overshoots).
            val enableTwoPassH264 = request.enableTwoPassH264Abr &&
                request.isTargetSizeMode &&
                request.targetSizeBytes != null &&
                request.videoMime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) &&
                !wants10BitHevc
            var ranPass1 = false
            val twoPassController: HardwareTwoPassRateController? = if (enableTwoPassH264) {
                val measuredAudioBytes = when {
                    !request.hasAudio -> 0L
                    request.preEncodedAudioFile != null &&
                        request.preEncodedAudioFile.exists() &&
                        request.preEncodedAudioFile.length() > 0L -> request.preEncodedAudioFile.length()
                    tempAudioFile != null &&
                        tempAudioFile.exists() &&
                        tempAudioFile.length() > 0L -> tempAudioFile.length()
                    else -> ((request.audioBitrateBps.coerceAtLeast(32_000).toDouble() *
                        request.effectiveDurationSec) / 8.0).toLong()
                }
                // Fast single-pass closed-loop hardware ABR: skip full-video Pass 1 re-decoding
                // (which decoded every 4K/1080p frame twice and halved MediaCodec throughput) and let
                // native hardware VBR + our smooth 2-second closed-loop controller govern target MB.
                HardwareTwoPassRateController(
                    strictTargetBytes = request.targetSizeBytes,
                    measuredAudioBytes = measuredAudioBytes,
                    effectiveDurationSec = request.effectiveDurationSec,
                    bucketComplexity = null,
                    sceneCutSeconds = emptySet(),
                    sceneCutPtsUs = LongArray(0),
                    minBitrateBps = request.minEncoderBitrateBps,
                    maxBitrateBps = request.maxEncoderBitrateBps
                )
            } else null

            val pass2InitialBitrateBps = twoPassController?.initialBitrateBps() ?: request.videoBitrateBps
            val pass2VbrFallbackBitrateBps = twoPassController?.initialBitrateBps() ?: request.vbrFallbackBitrateBps
            val pass2QualityPlanBitrateBps = twoPassController?.avgTargetVideoBps?.roundToInt()

            // 3. Configure hardware video encoder (10-bit HEVC Main10/HDR10 or explicit BT.709 8-bit SDR)
            val (encoder, used10BitSurface, usedBFrames) = createAndConfigureVideoEncoder(
                videoMime = request.videoMime,
                preferredCodecName = if (wants10BitHevc) (request.hdrEncoderName ?: request.preferredEncoderName) else request.preferredEncoderName,
                width = encW,
                height = encH,
                bitrateBps = pass2InitialBitrateBps,
                fps = safeFps,
                useCbr = request.useCbr,
                wants10BitHevc = wants10BitHevc,
                allow10BitSurface = canUse10BitSurface,
                sourceFormat = inVideoFormat,
                inputIsHdr = inputIsHdr,
                sourceIs10Bit = request.sourceIs10Bit,
                sourceIsWideGamutSdr = request.sourceIsWideGamutSdr,
                resolvedColorStandard = effectiveColorStandard,
                resolvedColorTransfer = effectiveColorTransfer,
                resolvedColorRange = effectiveColorRange,
                resolvedHdrStaticInfo = effectiveHdrStaticInfo,
                highestAvcHighLevel = request.highestAvcHighLevel,
                highestHevcMainLevel = request.highestHevcMainLevel,
                highestHevc10Level = request.highestHevc10Level,
                vbrFallbackBitrateBps = pass2VbrFallbackBitrateBps,
                iFrameIntervalSec = request.iFrameIntervalSec,
                isTargetSizeMode = request.isTargetSizeMode,
                maxComplexity = request.maxComplexity,
                qualityPlanBitrateBps = pass2QualityPlanBitrateBps,
                isTwoPassAbrControlled = (twoPassController != null)
            )
            videoEncoder = encoder

            val needsEs3Context = used10BitSurface || shaderColorMode != DirectShaderColorMode.PASSTHROUGH_8BIT
            val encoderSurface = encoder.createInputSurface()
            // Encoder input surfaces MUST always use EGL_NONE window attributes (never
            // EGL_GL_COLORSPACE_BT2020_PQ_EXT / HLG_EXT, which Media3 GlUtil documents overrides
            // MediaFormat COLOR_RANGE_LIMITED to FULL range and corrupts HDR contrast/blacks).
            val inSurf = CodecInputSurface(
                surface = encoderSurface,
                use10BitEgl = used10BitSurface,
                useEs3Context = needsEs3Context
            )
            inputSurface = inSurf
            inSurf.makeCurrent()
            encoder.start()

            // 4. Configure hardware video decoder targeting our OpenGL ES external texture surface
            val srcCodedW = if (inVideoFormat.containsKey(MediaFormat.KEY_WIDTH)) {
                runCatching { inVideoFormat.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(encW)
            } else encW
            val srcCodedH = if (inVideoFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
                runCatching { inVideoFormat.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(encH)
            } else encH
            // Suppress 1-LSB spatial IGN dither on all Target-Size encodes and below 8 Mbps so
            // 1-pass hardware encoders never waste bitrate coding random dither noise as shimmering
            // macroblocks; high-bitrate CRF encodes (>= 8 Mbps) retain full anti-banding dithering.
            val ditherStrength = DirectTranscodeMath.resolveIgnDitherStrength(
                isTargetSizeMode = request.isTargetSizeMode,
                videoBitrateBps = request.videoBitrateBps
            )
            val outSurf = CodecOutputSurface(
                width = encW,
                height = encH,
                sourceCodedWidth = srcCodedW,
                sourceCodedHeight = srcCodedH,
                use10BitEgl = used10BitSurface,
                shaderColorMode = shaderColorMode,
                initialColorStandard = effectiveColorStandard,
                isFullColorRange = inputRangeFull,
                hdrPeakNits = request.hdrPeakNits.toFloat(),
                ditherStrength = ditherStrength,
                eglGlVersion = inSurf.activeGlVersion
            )
            outputSurface = outSurf

            // For 10-bit HDR passthrough, GL_EXT_YUV_target (__samplerExternal2DY2YEXT) is
            // mandatory: sampling P010 BT.2020 HDR via samplerExternalOES corrupts colors through
            // implicit driver BT.601/709 or 8-bit SDR conversion.
            if (wants10BitHevc && inputIsHdr && !outSurf.isUsingYuvSampler) {
                return Media3TurboResult(
                    success = false,
                    isUnsupportedFormat = false,
                    errorCodeName = ERROR_HDR_NEEDS_OPENGL,
                    errorDetail = "10-bit HDR passthrough requires GL_EXT_YUV_target YUV sampling",
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            }

            // Clear KEY_ROTATION on decoder input format so SurfaceTexture does NOT auto-rotate
            // decoded frames into the raw coded encW x encH surface before MediaMuxer applies
            // setOrientationHint(rotation) (which otherwise causes double-rotation on portrait clips).
            if (rotation != 0) {
                runCatching { inVideoFormat.setInteger(MediaFormat.KEY_ROTATION, 0) }
            }

            // If GPU lacks GL_EXT_YUV_target on HDR -> 8-bit SDR, NEVER run PQ/HLG EOTF on top of
            // driver-converted samplerExternalOES RGB (causes double tone-mapping / crushed colors).
            // Instead request API 31+ hardware decoder SDR tone-mapping and verify acceptance.
            val needsDecoderSdrToneMap = !wants10BitHevc && inputIsHdr && !outSurf.isUsingYuvSampler
            val isDolbyVision = inVideoMime.equals("video/dolby-vision", ignoreCase = true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when {
                    needsDecoderSdrToneMap -> {
                        runCatching {
                            inVideoFormat.setInteger(
                                MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                                MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                            )
                        }
                    }
                    isDolbyVision && wants10BitHevc -> {
                        runCatching {
                            inVideoFormat.setInteger(
                                MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                                MediaFormat.COLOR_TRANSFER_HLG
                            )
                        }
                    }
                    isDolbyVision && !wants10BitHevc -> {
                        runCatching {
                            inVideoFormat.setInteger(
                                MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                                MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                            )
                        }
                    }
                }
            } else if (needsDecoderSdrToneMap) {
                return Media3TurboResult(
                    success = false,
                    isUnsupportedFormat = false,
                    errorCodeName = ERROR_HDR_NEEDS_OPENGL,
                    errorDetail = "HDR->SDR requires GL_EXT_YUV_target or API 31+ decoder tone-mapping",
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            }

            val decoder = if (isDolbyVision) {
                runCatching { MediaCodec.createDecoderByType(inVideoMime) }
                    .getOrElse {
                        // Fall back cleanly to HEVC Main 10 base layer for Dolby Vision Profile 8.1/8.4/7
                        inVideoFormat.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC)
                        MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                    }
            } else {
                MediaCodec.createDecoderByType(inVideoMime)
            }
            videoDecoder = decoder
            decoder.configure(inVideoFormat, outSurf.surface, null, 0)

            var decoderAcceptedSdrToneMap = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (needsDecoderSdrToneMap || (isDolbyVision && !wants10BitHevc))
            ) {
                decoderAcceptedSdrToneMap = runCatching {
                    val decInFmt = decoder.inputFormat
                    decInFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER_REQUEST) &&
                        decInFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST) == MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                }.getOrDefault(false)
                if (decoderAcceptedSdrToneMap) {
                    outSurf.switchToPassthroughSdr()
                } else if (needsDecoderSdrToneMap) {
                    return Media3TurboResult(
                        success = false,
                        isUnsupportedFormat = false,
                        errorCodeName = ERROR_HDR_NEEDS_OPENGL,
                        errorDetail = "Decoder rejected KEY_COLOR_TRANSFER_REQUEST SDR tone-mapping",
                        elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                    )
                }
            }
            decoder.start()

            var runtimeDecStandard: Int? = null
            var runtimeDecTransfer: Int? = null
            var runtimeDecRange: Int? = null

            // 5. Initialize MediaMuxer with orientation hint
            if (request.outputFile.exists()) {
                runCatching { request.outputFile.delete() }
            }
            val outMuxer = MediaMuxer(request.outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = outMuxer
            if (rotation != 0) {
                runCatching { outMuxer.setOrientationHint(rotation) }
            }

            // 6. Main zero-copy GPU Surface transcode loop with strict monotonic PTS sanitization
            val decBufferInfo = MediaCodec.BufferInfo()
            val encBufferInfo = MediaCodec.BufferInfo()
            val audioBuffer = ByteBuffer.allocateDirect(256 * 1024)
            val audioBufferInfo = MediaCodec.BufferInfo()

            var muxVideoTrack = -1
            var muxAudioTrack = -1
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var audioDone = (audioExtractor == null || audioMuxFormat == null)
            var writtenAudioSamples = 0

            var firstKeptRawPtsUs = if (clipStartUs <= 0L && sharedAvBaselineUs != null) {
                sharedAvBaselineUs
            } else {
                Long.MIN_VALUE
            }
            var lastEncodedPtsUs = Long.MIN_VALUE
            var lastMuxedVideoPtsUs = Long.MIN_VALUE
            var lastMuxedAudioPtsUs = Long.MIN_VALUE
            val frameDropper = if (request.dropTo30Fps) TargetFpsFrameDropper(targetFps = 30.0) else null
            val minFrameStepUs = (1_000_000L / safeFps.coerceAtLeast(15)).coerceAtLeast(4_000L)
            val effectiveDurUs = (request.effectiveDurationSec * 1_000_000.0).toLong().coerceAtLeast(500_000L)
            var lastProgressPostMs = 0L

            fun pumpAudioUpTo(targetPtsUs: Long) {
                val aExt = audioExtractor ?: return
                if (audioDone || !muxerStarted || muxAudioTrack < 0) return
                while (!audioDone && !cancelFlag.get()) {
                    val samplePts = aExt.sampleTime
                    if (samplePts < 0L) {
                        audioDone = true
                        break
                    }
                    if (clipEndUs != null && audioUsesOriginalTimeline && samplePts > clipEndUs) {
                        audioDone = true
                        break
                    }
                    val normalizedAudioPts = (samplePts - audioPtsOffsetUs).coerceAtLeast(0L)
                    if (targetPtsUs != Long.MAX_VALUE && normalizedAudioPts > targetPtsUs + 250_000L) {
                        break
                    }
                    audioBuffer.clear()
                    val sampleSize = aExt.readSampleData(audioBuffer, 0)
                    if (sampleSize < 0) {
                        audioDone = true
                        break
                    }
                    if (audioPtsOffsetUs > 0L && samplePts < audioPtsOffsetUs) {
                        aExt.advance()
                        continue
                    }
                    val safeAudioPts = DirectTranscodeMath.sanitizeMonotonicPtsUs(
                        candidatePtsUs = normalizedAudioPts,
                        lastPtsUs = lastMuxedAudioPtsUs,
                        minStepUs = 1_000L
                    )
                    audioBufferInfo.offset = 0
                    audioBufferInfo.size = sampleSize
                    audioBufferInfo.presentationTimeUs = safeAudioPts
                    audioBufferInfo.flags = mapExtractorFlagsToCodecFlags(aExt.sampleFlags)
                    outMuxer.writeSampleData(muxAudioTrack, audioBuffer, audioBufferInfo)
                    writtenAudioSamples++
                    lastMuxedAudioPtsUs = safeAudioPts
                    aExt.advance()
                }
            }

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    encoder.signalEndOfInputStream()
                }
                val eosDeadlineMs = if (endOfStream) SystemClock.elapsedRealtime() + 5_000L else 0L
                while (!cancelFlag.get()) {
                    val encStatus = encoder.dequeueOutputBuffer(encBufferInfo, if (endOfStream) TIMEOUT_US else 0L)
                    when {
                        encStatus == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                            if (SystemClock.elapsedRealtime() >= eosDeadlineMs) {
                                encoderDone = true
                                break
                            }
                        }
                        encStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                val muxVideoFormat = encoder.outputFormat
                                if (wants10BitHevc) {
                                    // Guarantee MP4 colr + mdcv/clli atoms are ALWAYS written on 10-bit
                                    // HEVC outputs even when hardware encoders omit color keys from
                                    // encoder.outputFormat (preventing players from rendering BT.2020
                                    // PQ/HLG as washed-out BT.709 SDR!).
                                    val finalStd = runtimeDecStandard ?: effectiveColorStandard
                                    val finalTrc = runtimeDecTransfer ?: effectiveColorTransfer
                                    val finalRng = runtimeDecRange ?: effectiveColorRange
                                    if (!muxVideoFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                                        runCatching { muxVideoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, finalStd) }
                                    }
                                    if (!muxVideoFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                                        runCatching { muxVideoFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, finalTrc) }
                                    }
                                    if (!muxVideoFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                                        runCatching { muxVideoFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, finalRng) }
                                    }
                                    if (finalTrc == MediaFormat.COLOR_TRANSFER_ST2084 &&
                                        effectiveHdrStaticInfo != null &&
                                        effectiveHdrStaticInfo.size >= 25 &&
                                        !muxVideoFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
                                    ) {
                                        runCatching {
                                            muxVideoFormat.setByteBuffer(
                                                MediaFormat.KEY_HDR_STATIC_INFO,
                                                ByteBuffer.wrap(effectiveHdrStaticInfo.copyOf())
                                            )
                                        }
                                    }
                                } else {
                                    val forceBt709 = inputIsHdr || request.sourceIsWideGamutSdr || request.sourceIs10Bit
                                    if (forceBt709) {
                                        // Studio ES 3.0 shader always outputs exact BT.709 Limited SDR
                                        // regardless of resolution (even 480p/360p downscales).
                                        runCatching { muxVideoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709) }
                                        runCatching { muxVideoFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO) }
                                        runCatching { muxVideoFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED) }
                                    } else {
                                        val srcStd = if (inVideoFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                                            runCatching { inVideoFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD) }.getOrNull()
                                        } else null
                                        val isExplicitBt601 = srcStd == MediaFormat.COLOR_STANDARD_BT601_NTSC ||
                                            srcStd == MediaFormat.COLOR_STANDARD_BT601_PAL
                                        if (!isExplicitBt601 && !muxVideoFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                                            runCatching { muxVideoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709) }
                                        }
                                        if (!muxVideoFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                                            runCatching { muxVideoFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO) }
                                        }
                                        if (!muxVideoFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                                            runCatching { muxVideoFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED) }
                                        }
                                    }
                                }
                                muxVideoTrack = outMuxer.addTrack(muxVideoFormat)
                                if (audioMuxFormat != null && audioTrackIndexInExtractor >= 0) {
                                    muxAudioTrack = outMuxer.addTrack(audioMuxFormat)
                                }
                                outMuxer.start()
                                muxerStarted = true
                            }
                        }
                        encStatus >= 0 -> {
                            val encodedData = encoder.getOutputBuffer(encStatus)
                            if (encodedData != null) {
                                if ((encBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                    encBufferInfo.size = 0
                                }
                                if (encBufferInfo.size > 0 && muxerStarted) {
                                    encodedData.position(encBufferInfo.offset)
                                    encodedData.limit(encBufferInfo.offset + encBufferInfo.size)
                                    // When B-frames are active on API 29+, MediaCodec emits samples in decode
                                    // order with non-monotonic display PTS; Android 10+ MediaMuxer writes ctts
                                    // natively from those exact timestamps (clamping monotonically would break B-frames).
                                    val safePts = if (usedBFrames) {
                                        encBufferInfo.presentationTimeUs.coerceAtLeast(0L)
                                    } else {
                                        DirectTranscodeMath.sanitizeMonotonicPtsUs(
                                            candidatePtsUs = encBufferInfo.presentationTimeUs,
                                            lastPtsUs = lastMuxedVideoPtsUs,
                                            minStepUs = 1_000L
                                        )
                                    }
                                    encBufferInfo.presentationTimeUs = safePts
                                    outMuxer.writeSampleData(muxVideoTrack, encodedData, encBufferInfo)
                                    lastMuxedVideoPtsUs = if (usedBFrames) {
                                        maxOf(lastMuxedVideoPtsUs, safePts)
                                    } else {
                                        safePts
                                    }

                                    // Feed closed-loop 2-Pass ABR rate controller to enforce exact target
                                    // size while allocating complexity-weighted bitrate across the whole video.
                                    val isEncodedKeyFrame = (encBufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    twoPassController?.onEncodedFrame(safePts, encBufferInfo.size, isEncodedKeyFrame)?.let { updatedBps ->
                                        runCatching {
                                            encoder.setParameters(Bundle().apply {
                                                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, updatedBps)
                                            })
                                        }
                                    }

                                    pumpAudioUpTo(lastMuxedVideoPtsUs)

                                    val nowMs = SystemClock.elapsedRealtime()
                                    if (nowMs - lastProgressPostMs >= 220L) {
                                        lastProgressPostMs = nowMs
                                        val rawFrac = (lastMuxedVideoPtsUs.toDouble() / effectiveDurUs.toDouble())
                                            .coerceIn(0.0, 1.0)
                                        val pct = if (ranPass1) {
                                            (18.0 + rawFrac * 81.0).roundToInt().coerceIn(18, 99)
                                        } else {
                                            (rawFrac * 100.0).roundToInt().coerceIn(0, 99)
                                        }
                                        onProgress(pct, (nowMs - startUptimeMs) / 1000.0, request.effectiveDurationSec)
                                    }
                                }
                            }
                            encoder.releaseOutputBuffer(encStatus, false)
                            if ((encBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                encoderDone = true
                                break
                            }
                        }
                    }
                }
            }

            while (!encoderDone && !cancelFlag.get()) {
                // Keep hardware decoder input queue saturated without 10ms polling stalls
                var fedPackets = 0
                while (!inputDone && fedPackets < 4 && !cancelFlag.get()) {
                    val inBufIdx = decoder.dequeueInputBuffer(0L)
                    if (inBufIdx < 0) break
                    val inBuf = decoder.getInputBuffer(inBufIdx)
                    if (inBuf != null) {
                        val sampleSize = vExt.readSampleData(inBuf, 0)
                        val samplePts = vExt.sampleTime
                        if (sampleSize < 0 || (clipEndUs != null && samplePts > clipEndUs + 500_000L)) {
                            decoder.queueInputBuffer(
                                inBufIdx,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val flags = mapExtractorFlagsToCodecFlags(vExt.sampleFlags)
                            decoder.queueInputBuffer(inBufIdx, 0, sampleSize, samplePts.coerceAtLeast(0L), flags)
                            vExt.advance()
                        }
                    }
                    fedPackets++
                }

                // Drain hardware decoder -> GPU Surface -> hardware encoder (short 2ms poll avoids pipeline idle)
                if (!decoderDone) {
                    val decStatus = decoder.dequeueOutputBuffer(decBufferInfo, 2_000L)
                    if (decStatus >= 0) {
                        val isEos = (decBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val rawPtsUs = decBufferInfo.presentationTimeUs
                        val inClipWindow = decBufferInfo.size > 0 &&
                            (clipStartUs <= 0L || rawPtsUs >= clipStartUs) &&
                            (clipEndUs == null || rawPtsUs <= clipEndUs)

                        var shouldRender = inClipWindow
                        var outPtsUs = 0L

                        if (shouldRender) {
                            if (firstKeptRawPtsUs == Long.MIN_VALUE) {
                                firstKeptRawPtsUs = if (clipStartUs > 0L) minOf(rawPtsUs, clipStartUs) else rawPtsUs
                            }
                            val normalized = (rawPtsUs - firstKeptRawPtsUs).coerceAtLeast(0L)
                            if (frameDropper != null && !frameDropper.shouldKeepFrame(normalized)) {
                                shouldRender = false
                            } else {
                                outPtsUs = DirectTranscodeMath.sanitizeMonotonicPtsUs(
                                    candidatePtsUs = normalized,
                                    lastPtsUs = lastEncodedPtsUs,
                                    minStepUs = minFrameStepUs
                                )
                            }
                        }

                        decoder.releaseOutputBuffer(decStatus, shouldRender)
                        if (shouldRender) {
                            outSurf.awaitNewImage()
                            outSurf.drawImage(encW, encH)
                            if (twoPassController?.shouldRequestSceneCutSyncFrame(outPtsUs) == true) {
                                runCatching {
                                    encoder.setParameters(Bundle().apply {
                                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                                    })
                                }
                            }
                            inSurf.setPresentationTime(outPtsUs * 1_000L)
                            inSurf.swapBuffers()
                            lastEncodedPtsUs = outPtsUs
                        }

                        if (isEos) {
                            decoderDone = true
                            drainEncoder(endOfStream = true)
                        } else {
                            drainEncoder(endOfStream = false)
                        }
                    } else if (decStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // Sync exact bitstream color transfer (PQ vs HLG vs SDR), standard (BT.2020
                        // vs BT.709 vs BT.601), and range (Limited vs Full) detected by the hardware
                        // decoder into both our ES 3.0 GPU shader and 10-bit mux fallback tags.
                        val decFmt = decoder.outputFormat
                        val decTransfer = if (decFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                            runCatching { decFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()
                        } else null
                        val decStandard = if (decFmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                            runCatching { decFmt.getInteger(MediaFormat.KEY_COLOR_STANDARD) }.getOrNull()
                        } else null
                        val decRange = if (decFmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                            runCatching { decFmt.getInteger(MediaFormat.KEY_COLOR_RANGE) }.getOrNull()
                        } else null
                        if (decStandard != null && decStandard > 0) runtimeDecStandard = decStandard
                        if (decTransfer != null && decTransfer > 0) runtimeDecTransfer = decTransfer
                        if (decRange != null && decRange > 0) runtimeDecRange = decRange
                        if (!decoderAcceptedSdrToneMap) {
                            outSurf.updateRuntimeColorParams(
                                colorTransfer = decTransfer,
                                colorStandard = decStandard,
                                colorRange = decRange
                            )
                        }
                        drainEncoder(endOfStream = false)
                    } else if (decStatus == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        drainEncoder(endOfStream = false)
                    }
                } else {
                    drainEncoder(endOfStream = false)
                }
            }

            if (cancelFlag.get()) {
                return Media3TurboResult(
                    success = false,
                    cancelled = true,
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            }

            // Drain any remaining audio samples cleanly before finalizing MP4 moov atom
            pumpAudioUpTo(Long.MAX_VALUE)

            if (!muxerStarted) {
                return Media3TurboResult(
                    success = false,
                    isUnsupportedFormat = true,
                    errorCodeName = "DIRECT_EMPTY_OUTPUT",
                    errorDetail = "Hardware encoder produced no output frames",
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            }

            // Explicitly stop MediaMuxer inside try so moov flush errors surface cleanly instead of
            // returning success on a truncated file in finally.
            muxerStarted = false
            outMuxer.stop()

            if (!request.outputFile.exists() || request.outputFile.length() == 0L) {
                return Media3TurboResult(
                    success = false,
                    isUnsupportedFormat = true,
                    errorCodeName = "DIRECT_EMPTY_OUTPUT",
                    errorDetail = "Hardware muxer wrote empty output file",
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            }

            val elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
            onProgress(100, elapsedSec, request.effectiveDurationSec)
            return Media3TurboResult(
                success = true,
                elapsedSec = elapsedSec,
                outputHasAudio = !request.hasAudio || (muxAudioTrack >= 0 && writtenAudioSamples > 0),
                outputIs10Bit = wants10BitHevc
            )
        } catch (t: Throwable) {
            val elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
            if (cancelFlag.get()) {
                return Media3TurboResult(success = false, cancelled = true, elapsedSec = elapsedSec)
            }
            return Media3TurboResult(
                success = false,
                cancelled = false,
                isUnsupportedFormat = true,
                errorCodeName = "DIRECT_MEDIACODEC_ERROR",
                errorDetail = "${t.javaClass.simpleName}: ${t.message.orEmpty()}",
                elapsedSec = elapsedSec
            )
        } finally {
            runCatching { videoDecoder?.stop() }
            runCatching { videoDecoder?.release() }
            runCatching { videoEncoder?.stop() }
            runCatching { videoEncoder?.release() }
            runCatching { outputSurface?.release() }
            runCatching { inputSurface?.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { videoExtractor?.release() }
            runCatching { audioExtractor?.release() }
            runCatching { videoPfd?.close() }
            runCatching { audioPfd?.close() }
            runCatching { tempAudioFile?.delete() }
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) }
        }
    }

    /**
     * Ultra-fast hardware Pass 1 complexity & scene-cut profiler.
     *
     * Decodes via hardware MediaCodec, GPU-downscales to a tiny `<= 640px` 16-aligned proxy surface
     * (~36x fewer pixels than 4K), and runs a fixed-QP (or VBR fallback) hardware H.264 scan to
     * measure per-second scene complexity and hard scene cuts without writing a single byte to disk.
     * Any non-cancellation error returns `null` so Pass 2 cleanly proceeds with uniform closed-loop ABR.
     */
    private fun runHardwarePass1ComplexityScan(
        context: Context,
        sourceUri: Uri,
        encW: Int,
        encH: Int,
        sourceFps: Int,
        clipStartUs: Long,
        clipEndUs: Long?,
        effectiveDurationSec: Double,
        startUptimeMs: Long,
        cancelFlag: AtomicBoolean,
        onProgress: (percent: Int, elapsedSec: Double, effectiveDurationSec: Double) -> Unit
    ): Pass1ComplexityProfile? {
        var vPfd: ParcelFileDescriptor? = null
        var vExt: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var inSurf: CodecInputSurface? = null
        var outSurf: CodecOutputSurface? = null

        return try {
            val (ext, pfd) = openExtractor(context, sourceUri)
            vExt = ext
            vPfd = pfd
            val vIdx = findTrackIndex(ext, "video/")
            if (vIdx < 0) return null
            val inFmt = ext.getTrackFormat(vIdx)
            val inMime = inFmt.getString(MediaFormat.KEY_MIME) ?: return null

            val (proxyW, proxyH) = DirectTranscodeMath.computePass1AnalysisDimensions(encW, encH)
            val scanFps = sourceFps.coerceIn(15, 30)
            val srcCodedW = if (inFmt.containsKey(MediaFormat.KEY_WIDTH)) {
                runCatching { inFmt.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(proxyW)
            } else proxyW
            val srcCodedH = if (inFmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                runCatching { inFmt.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(proxyH)
            } else proxyH

            fun buildProxyEncFormat(withFixedQp: Boolean): MediaFormat =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, proxyW, proxyH).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, scanFps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    setInteger(MediaFormat.KEY_PRIORITY, 1)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    if (withFixedQp && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        // Constant-QP proxy reveals true spatial/motion complexity per second
                        setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, 30)
                        setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 30)
                        setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, 32)
                        setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 32)
                    }
                }

            val enc = runCatching {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    try {
                        configure(buildProxyEncFormat(withFixedQp = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    } catch (_: Throwable) {
                        reset()
                        configure(buildProxyEncFormat(withFixedQp = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    }
                }
            }.getOrNull() ?: return null
            encoder = enc

            val encSurface = enc.createInputSurface()
            val cIn = CodecInputSurface(
                surface = encSurface,
                use10BitEgl = false,
                useEs3Context = false
            )
            inSurf = cIn
            cIn.makeCurrent()
            enc.start()

            val cOut = CodecOutputSurface(
                width = proxyW,
                height = proxyH,
                sourceCodedWidth = srcCodedW,
                sourceCodedHeight = srcCodedH,
                use10BitEgl = false,
                shaderColorMode = DirectShaderColorMode.PASSTHROUGH_8BIT,
                isFullColorRange = false,
                hdrPeakNits = 1000f,
                ditherStrength = 0f,
                eglGlVersion = cIn.activeGlVersion
            )
            outSurf = cOut

            if (inFmt.containsKey(MediaFormat.KEY_ROTATION)) {
                runCatching { inFmt.setInteger(MediaFormat.KEY_ROTATION, 0) }
            }
            val dec = MediaCodec.createDecoderByType(inMime)
            decoder = dec
            dec.configure(inFmt, cOut.surface, null, 0)
            dec.start()

            ext.selectTrack(vIdx)
            if (clipStartUs > 0L) {
                ext.seekTo(clipStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            val totalBuckets = kotlin.math.ceil(effectiveDurationSec.coerceAtLeast(1.0)).toInt().coerceAtLeast(1)
            val bucketPBytes = DoubleArray(totalBuckets)
            val bucketPFrames = IntArray(totalBuckets)
            val bucketAllBytes = DoubleArray(totalBuckets)
            val bucketAllFrames = IntArray(totalBuckets)
            val frameRecords = ArrayList<Pair<Long, Int>>(totalBuckets * scanFps)

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val dropper = if (sourceFps > 30) TargetFpsFrameDropper(targetFps = 30.0) else null
            val minStepUs = (1_000_000L / scanFps.coerceAtLeast(15)).coerceAtLeast(8_000L)
            val effectiveDurUs = (effectiveDurationSec * 1_000_000.0).toLong().coerceAtLeast(500_000L)

            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var firstKeptRawPtsUs = Long.MIN_VALUE
            var lastEncodedPtsUs = Long.MIN_VALUE
            var lastProgressMs = 0L
            var analyzedFrames = 0

            fun drainProxyEncoder(eos: Boolean) {
                if (eos) enc.signalEndOfInputStream()
                val eosDeadline = if (eos) SystemClock.elapsedRealtime() + 3_000L else 0L
                while (!cancelFlag.get()) {
                    val status = enc.dequeueOutputBuffer(encInfo, if (eos) TIMEOUT_US else 0L)
                    when {
                        status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!eos) break
                            if (SystemClock.elapsedRealtime() >= eosDeadline) {
                                encoderDone = true
                                break
                            }
                        }
                        status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                        status >= 0 -> {
                            val isConfig = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (!isConfig && encInfo.size > 0) {
                                val ptsUs = encInfo.presentationTimeUs.coerceAtLeast(0L)
                                val secIdx = (ptsUs / 1_000_000L).toInt().coerceIn(0, totalBuckets - 1)
                                bucketAllBytes[secIdx] += encInfo.size.toDouble()
                                bucketAllFrames[secIdx]++
                                analyzedFrames++
                                val isKey = (encInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                if (!isKey) {
                                    // Exclude periodic 2s Pass 1 I-frames so even seconds are never inflated
                                    bucketPBytes[secIdx] += encInfo.size.toDouble()
                                    bucketPFrames[secIdx]++
                                    frameRecords.add(ptsUs to encInfo.size)
                                }
                                val nowMs = SystemClock.elapsedRealtime()
                                if (nowMs - lastProgressMs >= 250L) {
                                    lastProgressMs = nowMs
                                    val frac = (ptsUs.toDouble() / effectiveDurUs.toDouble()).coerceIn(0.0, 1.0)
                                    val pct = (frac * 18.0).roundToInt().coerceIn(0, 18)
                                    onProgress(pct, (nowMs - startUptimeMs) / 1000.0, effectiveDurationSec)
                                }
                            }
                            enc.releaseOutputBuffer(status, false)
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                encoderDone = true
                                break
                            }
                        }
                    }
                }
            }

            while (!encoderDone && !cancelFlag.get()) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sz = ext.readSampleData(inBuf, 0)
                            val pts = ext.sampleTime
                            if (sz < 0 || (clipEndUs != null && pts > clipEndUs + 500_000L)) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                dec.queueInputBuffer(inIdx, 0, sz, pts.coerceAtLeast(0L), mapExtractorFlagsToCodecFlags(ext.sampleFlags))
                                ext.advance()
                            }
                        }
                    }
                }
                if (!decoderDone) {
                    val decStatus = dec.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                    if (decStatus >= 0) {
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val rawPtsUs = decInfo.presentationTimeUs
                        val inWindow = decInfo.size > 0 &&
                            (clipStartUs <= 0L || rawPtsUs >= clipStartUs) &&
                            (clipEndUs == null || rawPtsUs <= clipEndUs)
                        var render = inWindow
                        var outPts = 0L
                        if (render) {
                            if (firstKeptRawPtsUs == Long.MIN_VALUE) {
                                firstKeptRawPtsUs = if (clipStartUs > 0L) minOf(rawPtsUs, clipStartUs) else rawPtsUs
                            }
                            val norm = (rawPtsUs - firstKeptRawPtsUs).coerceAtLeast(0L)
                            if (dropper != null && !dropper.shouldKeepFrame(norm)) {
                                render = false
                            } else {
                                outPts = DirectTranscodeMath.sanitizeMonotonicPtsUs(norm, lastEncodedPtsUs, minStepUs)
                            }
                        }
                        dec.releaseOutputBuffer(decStatus, render)
                        if (render) {
                            cOut.awaitNewImage()
                            cOut.drawImage(proxyW, proxyH)
                            cIn.setPresentationTime(outPts * 1_000L)
                            cIn.swapBuffers()
                            lastEncodedPtsUs = outPts
                        }
                        if (isEos) {
                            decoderDone = true
                            drainProxyEncoder(eos = true)
                        } else {
                            drainProxyEncoder(eos = false)
                        }
                    } else {
                        drainProxyEncoder(eos = false)
                    }
                } else {
                    drainProxyEncoder(eos = false)
                }
            }

            if (cancelFlag.get() || analyzedFrames < 10) return null

            // Normalize per-second P-frame bytes by frame count (unbiased by 2s Pass 1 IDRs)
            val avgPFramesPerSec = bucketPFrames.filter { it > 0 }.average().takeIf { it.isFinite() && it > 0.0 } ?: scanFps.toDouble()
            val normalizedComplexity = DoubleArray(totalBuckets) { i ->
                when {
                    bucketPFrames[i] > 0 -> (bucketPBytes[i] / bucketPFrames[i].toDouble()) * avgPFramesPerSec
                    bucketAllFrames[i] > 0 -> (bucketAllBytes[i] / bucketAllFrames[i].toDouble()) * avgPFramesPerSec
                    else -> 0.0
                }
            }
            val positiveMean = normalizedComplexity.filter { it > 0.0 }.average().takeIf { it.isFinite() && it > 0.0 } ?: 1.0
            for (i in normalizedComplexity.indices) {
                if (normalizedComplexity[i] <= 0.0) normalizedComplexity[i] = positiveMean
            }

            // Detect hard mid-GOP scene cuts with exact frame PTS (where P-frame > 2.6x median)
            val sceneCuts = LinkedHashSet<Int>()
            val sceneCutPtsList = ArrayList<Long>()
            if (frameRecords.size >= 16) {
                val sortedSizes = frameRecords.map { it.second }.sorted()
                val medianP = sortedSizes[sortedSizes.size / 2].coerceAtLeast(512)
                val spikeThreshold = (medianP * 2.6).toInt()
                var lastCutPtsUs = -5_000_000L
                for ((ptsUs, sz) in frameRecords) {
                    if (ptsUs >= 2_000_000L && sz >= spikeThreshold && ptsUs - lastCutPtsUs >= 2_500_000L) {
                        sceneCutPtsList.add(ptsUs)
                        sceneCuts.add((ptsUs / 1_000_000L).toInt())
                        lastCutPtsUs = ptsUs
                    }
                }
            }

            Pass1ComplexityProfile(
                bucketComplexity = normalizedComplexity,
                sceneCutSeconds = sceneCuts,
                sceneCutPtsUs = sceneCutPtsList.toLongArray(),
                analyzedFrames = analyzedFrames
            )
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { outSurf?.release() }
            runCatching { inSurf?.release() }
            runCatching { vExt?.release() }
            runCatching { vPfd?.close() }
        }
    }

    private fun createAndConfigureVideoEncoder(
        videoMime: String,
        preferredCodecName: String?,
        width: Int,
        height: Int,
        bitrateBps: Int,
        fps: Int,
        useCbr: Boolean,
        wants10BitHevc: Boolean,
        allow10BitSurface: Boolean,
        sourceFormat: MediaFormat,
        inputIsHdr: Boolean,
        sourceIs10Bit: Boolean = false,
        sourceIsWideGamutSdr: Boolean = false,
        resolvedColorStandard: Int? = null,
        resolvedColorTransfer: Int? = null,
        resolvedColorRange: Int? = null,
        resolvedHdrStaticInfo: ByteArray? = null,
        highestAvcHighLevel: Int = -1,
        highestHevcMainLevel: Int = -1,
        highestHevc10Level: Int = -1,
        vbrFallbackBitrateBps: Int = bitrateBps,
        iFrameIntervalSec: Int = 2,
        isTargetSizeMode: Boolean = false,
        maxComplexity: Int? = null,
        qualityPlanBitrateBps: Int? = null,
        isTwoPassAbrControlled: Boolean = false
    ): Triple<MediaCodec, Boolean, Boolean> {
        fun copyColorMetadata(target: MediaFormat, includeHdrStaticInfo: Boolean) {
            for (intKey in listOf(
                MediaFormat.KEY_COLOR_STANDARD,
                MediaFormat.KEY_COLOR_TRANSFER,
                MediaFormat.KEY_COLOR_RANGE
            )) {
                if (sourceFormat.containsKey(intKey)) {
                    runCatching { target.setInteger(intKey, sourceFormat.getInteger(intKey)) }
                }
            }
            if (includeHdrStaticInfo && sourceFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) {
                runCatching {
                    sourceFormat.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.let { srcBuf ->
                        val dup = srcBuf.duplicate()
                        dup.rewind()
                        target.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, dup)
                    }
                }
            }
        }

        val h264QualityPlan = Media3TurboEngine.computeH264QualityPlan(
            videoMime = videoMime,
            width = width,
            height = height,
            fps = fps,
            videoBitrateBps = qualityPlanBitrateBps ?: (if (useCbr) bitrateBps else vbrFallbackBitrateBps),
            isTargetSizeMode = isTargetSizeMode,
            maxComplexity = maxComplexity,
            isTwoPassAbrControlled = isTwoPassAbrControlled
        )

        fun buildFormat(
            bitrateMode: Int?,
            profile: Int?,
            level: Int?,
            use10BitSurface: Boolean,
            bFrames: Int = 0,
            includeQualityExtras: Boolean = false,
            supportedVendorParams: Set<String> = emptySet()
        ): MediaFormat =
            MediaFormat.createVideoFormat(videoMime, width, height).apply {
                val isCbrMode = bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    if (use10BitSurface) COLOR_FORMAT_32BIT_ABGR2101010
                    else MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(
                    MediaFormat.KEY_BIT_RATE,
                    if (isCbrMode || !useCbr) bitrateBps else vbrFallbackBitrateBps
                )
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameIntervalSec.coerceIn(1, 10))
                // Non-realtime (1) keeps offline transcoding quality instead of low-latency realtime RC.
                setInteger(MediaFormat.KEY_PRIORITY, 1)
                if (profile != null) {
                    setInteger(MediaFormat.KEY_PROFILE, profile)
                    if (level != null && level > 0) {
                        setInteger(MediaFormat.KEY_LEVEL, level)
                    }
                }
                if (wants10BitHevc) {
                    // Always stamp complete, explicit colorimetry so the hardware RGB->P010 CSC
                    // uses the exact matrix (BT.2020 vs BT.709 vs BT.601) and range (Limited vs Full)
                    // even when the source container omitted colr tags.
                    val targetStd = resolvedColorStandard
                        ?: if (inputIsHdr || sourceIsWideGamutSdr) MediaFormat.COLOR_STANDARD_BT2020
                        else MediaFormat.COLOR_STANDARD_BT709
                    val targetTrc = resolvedColorTransfer
                        ?: if (inputIsHdr) MediaFormat.COLOR_TRANSFER_ST2084
                        else MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                    val targetRng = resolvedColorRange ?: MediaFormat.COLOR_RANGE_LIMITED
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, targetStd)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, targetTrc)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, targetRng)
                    if (targetTrc == MediaFormat.COLOR_TRANSFER_ST2084) {
                        if (resolvedHdrStaticInfo != null && resolvedHdrStaticInfo.size >= 25) {
                            runCatching {
                                setByteBuffer(
                                    MediaFormat.KEY_HDR_STATIC_INFO,
                                    ByteBuffer.wrap(resolvedHdrStaticInfo.copyOf())
                                )
                            }
                        } else {
                            copyColorMetadata(this, includeHdrStaticInfo = true)
                        }
                    }
                } else if (inputIsHdr || sourceIsWideGamutSdr || sourceIs10Bit) {
                    // Studio OpenGL ES 3.0 BT.2390 HDR->SDR / BT.2020->BT.709 / 10-bit->8-bit
                    // ALWAYS outputs exact BT.709 Limited SDR regardless of target resolution
                    // (including 720p/480p/360p downscales) so players never apply BT.601 matrices.
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                } else {
                    copyColorMetadata(this, includeHdrStaticInfo = false)
                    val srcStd = if (sourceFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                        runCatching { sourceFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD) }.getOrNull()
                    } else null
                    val isExplicitBt601 = srcStd == MediaFormat.COLOR_STANDARD_BT601_NTSC ||
                        srcStd == MediaFormat.COLOR_STANDARD_BT601_PAL
                    if (!isExplicitBt601 && !containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    }
                    if (!containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    }
                    if (!containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    }
                }
                if (bitrateMode != null) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
                }
                if (!wants10BitHevc && h264QualityPlan != null) {
                    Media3TurboEngine.applyH264QualityToMediaFormat(
                        format = this,
                        plan = h264QualityPlan,
                        requestedBFrames = if (profile != null) bFrames else 0,
                        includeComplexityAndQp = includeQualityExtras,
                        supportedVendorParams = supportedVendorParams,
                        includeComplexity = includeQualityExtras && !isTwoPassAbrControlled
                    )
                }
            }

        fun openCodec(): MediaCodec = if (!preferredCodecName.isNullOrBlank()) {
            runCatching { MediaCodec.createByCodecName(preferredCodecName) }
                .getOrElse { MediaCodec.createEncoderByType(videoMime) }
        } else {
            MediaCodec.createEncoderByType(videoMime)
        }

        if (wants10BitHevc) {
            val effectiveTransfer = resolvedColorTransfer ?: if (sourceFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                runCatching { sourceFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()
            } else null
            val primaryProfile = if (effectiveTransfer == MediaFormat.COLOR_TRANSFER_ST2084) {
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
            } else {
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            }
            val safeHevc10Level = Media3TurboEngine.resolveSafeHevc10Level(
                width = width,
                height = height,
                fps = fps,
                highestHevc10Level = highestHevc10Level
            )
            data class TenBitAttempt(
                val bitrateMode: Int?,
                val profile: Int,
                val level: Int?,
                val surf10: Boolean
            )
            val attempts = buildList {
                if (allow10BitSurface) {
                    if (useCbr) add(TenBitAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, primaryProfile, safeHevc10Level, true))
                    if (useCbr) add(TenBitAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, primaryProfile, null, true))
                    add(TenBitAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, primaryProfile, safeHevc10Level, true))
                    add(TenBitAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, primaryProfile, null, true))
                    add(TenBitAttempt(null, primaryProfile, null, true))
                    if (primaryProfile != MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) {
                        add(TenBitAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, null, true))
                        add(TenBitAttempt(null, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, null, true))
                    }
                }
                // For 10-bit SDR sources (or devices accepting Main10 with standard Surface), try Main10
                if (!inputIsHdr) {
                    if (useCbr) add(TenBitAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, safeHevc10Level, false))
                    add(TenBitAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, null, false))
                    add(TenBitAttempt(null, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, null, false))
                }
            }
            var lastErr: Throwable? = null
            for (attempt in attempts) {
                val codec = openCodec()
                try {
                    codec.configure(
                        buildFormat(attempt.bitrateMode, attempt.profile, attempt.level, attempt.surf10),
                        null,
                        null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE
                    )
                    return Triple(codec, attempt.surf10, false)
                } catch (t: Throwable) {
                    lastErr = t
                    runCatching { codec.release() }
                }
            }
            throw lastErr ?: IllegalStateException("10-bit HEVC hardware encoder configuration failed")
        }

        // For 8-bit H.264, explicitly request AVCProfileHigh (CABAC + 8x8 DCT) paired with a
        // resolution/FPS-appropriate spec level (never forcing e.g. Level 6.2 on 1080p/4K).
        val preferredProfileLevel: Pair<Int, Int>? = Media3TurboEngine.resolveSafeSdrProfileLevel(
            videoMime = videoMime,
            width = width,
            height = height,
            fps = fps,
            highestAvcHighLevel = highestAvcHighLevel,
            highestHevcMainLevel = highestHevcMainLevel
        )

        data class SdrAttempt(
            val bitrateMode: Int?,
            val profile: Int?,
            val level: Int?,
            val bFrames: Int,
            val includeQualityExtras: Boolean,
            val includeVendorExtras: Boolean = false
        )

        val sdrAttempts = buildList {
            if (useCbr) {
                if (preferredProfileLevel != null) {
                    add(SdrAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, preferredProfileLevel.first, preferredProfileLevel.second, 0, false))
                }
                add(SdrAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, null, null, 0, false))
            }
            if (preferredProfileLevel != null) {
                if (isTwoPassAbrControlled) {
                    // Closed-loop ABR fast path: keep bFrames=0 (avoids Codec2/MediaMuxer B-frame
                    // fallback to Media3) and omit KEY_COMPLEXITY for full VPU speed, while keeping
                    // unified BPP-calibrated QP guards (initialQp + qpMin + tight qpIMax) active.
                    if (h264QualityPlan != null) {
                        add(SdrAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel.first, preferredProfileLevel.second, 0, true, true))
                        add(SdrAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel.first, preferredProfileLevel.second, 0, true, false))
                    }
                    add(SdrAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel.first, preferredProfileLevel.second, 0, false))
                    add(SdrAttempt(null, preferredProfileLevel.first, preferredProfileLevel.second, 0, false))
                } else {
                    if (h264QualityPlan != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        add(SdrAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel.first, preferredProfileLevel.second, h264QualityPlan.preferredMaxBFrames, true, true))
                        add(SdrAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel.first, preferredProfileLevel.second, h264QualityPlan.preferredMaxBFrames, true, false))
                        add(SdrAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel.first, preferredProfileLevel.second, h264QualityPlan.fallbackMaxBFrames, true, false))
                    }
                    if (h264QualityPlan != null) {
                        add(SdrAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel.first, preferredProfileLevel.second, 0, true, true))
                        add(SdrAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel.first, preferredProfileLevel.second, 0, true, false))
                    }
                    add(SdrAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel.first, preferredProfileLevel.second, 0, false))
                    add(SdrAttempt(null, preferredProfileLevel.first, preferredProfileLevel.second, 0, false))
                }
            }
            add(SdrAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, null, null, 0, false))
            add(SdrAttempt(null, null, null, 0, false))
        }

        var lastSdrErr: Throwable? = null
        for (attempt in sdrAttempts) {
            val codec = openCodec()
            try {
                val vendorParams: Set<String> = if (
                    attempt.includeVendorExtras &&
                    attempt.includeQualityExtras &&
                    h264QualityPlan != null &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    runCatching { codec.name.startsWith("c2.qti.", ignoreCase = true) }.getOrDefault(false)
                ) {
                    runCatching { codec.supportedVendorParameters.toSet() }.getOrDefault(emptySet())
                } else {
                    emptySet()
                }
                codec.configure(
                    buildFormat(
                        bitrateMode = attempt.bitrateMode,
                        profile = attempt.profile,
                        level = attempt.level,
                        use10BitSurface = false,
                        bFrames = attempt.bFrames,
                        includeQualityExtras = attempt.includeQualityExtras,
                        supportedVendorParams = vendorParams
                    ),
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE
                )
                val usedBFrames = attempt.bFrames > 0 &&
                    attempt.profile != null &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                return Triple(codec, false, usedBFrames)
            } catch (t: Throwable) {
                lastSdrErr = t
                runCatching { codec.release() }
            }
        }
        throw lastSdrErr ?: IllegalStateException("8-bit hardware video encoder configuration failed")
    }

    /**
     * Fast isolated audio-only transcode (MediaExtractor -> HW/SW Audio Decoder -> AAC Encoder -> M4A)
     * so target-size audio bitrate is honored accurately with zero video/audio codec deadlocks.
     */
    private fun transcodeAudioToAacFile(
        context: Context,
        sourceUri: Uri,
        outAudioFile: File,
        targetBitrateBps: Int,
        clipStartUs: Long?,
        clipEndUs: Long?,
        untrimmedVideoFirstPtsUs: Long?,
        cancelFlag: AtomicBoolean
    ): AudioPreTranscodeResult {
        var pfd: ParcelFileDescriptor? = null
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        return try {
            val (ext, fd) = try {
                openExtractor(context, sourceUri)
            } catch (openErr: Throwable) {
                return AudioPreTranscodeResult(
                    success = false,
                    errorDetail = "${openErr.javaClass.simpleName}: ${openErr.message.orEmpty()}",
                    isContainerOpenError = true
                )
            }
            extractor = ext
            pfd = fd
            val audioIdx = findTrackIndex(ext, "audio/")
            if (audioIdx < 0) {
                return AudioPreTranscodeResult(success = false, errorDetail = "No audio track found in source")
            }

            val inFmt = ext.getTrackFormat(audioIdx)
            val inMime = inFmt.getString(MediaFormat.KEY_MIME)
                ?: return AudioPreTranscodeResult(success = false, errorDetail = "Missing audio MIME type")
            var encSampleRate = if (inFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 48_000)
            } else 48_000
            val rawChannels = if (inFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 2
            if (rawChannels > 6) {
                return AudioPreTranscodeResult(
                    success = false,
                    errorDetail = "Surround ${rawChannels}-channel audio requires FFmpeg downmix ($inMime)"
                )
            }
            var encChannels = rawChannels.coerceIn(1, 6)

            ext.selectTrack(audioIdx)
            val startUs = clipStartUs ?: 0L
            val sharedBaselineUs = if (startUs > 0L) {
                ext.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                null
            } else {
                val initialAudioPtsUs = ext.sampleTime.takeIf { it >= 0L }
                DirectTranscodeMath.resolveUntrimmedAvBaselineUs(
                    firstVideoPtsUs = untrimmedVideoFirstPtsUs,
                    firstAudioPtsUs = initialAudioPtsUs
                )
            }

            val dec = MediaCodec.createDecoderByType(inMime)
            decoder = dec
            dec.configure(inFmt, null, null, 0)
            dec.start()

            val outMux = MediaMuxer(outAudioFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = outMux

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var muxTrack = -1
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var firstPtsUs = if (startUs <= 0L && sharedBaselineUs != null) sharedBaselineUs else Long.MIN_VALUE
            var lastMuxPtsUs = Long.MIN_VALUE

            // Lazily configure the AAC encoder after the decoder reports its real PCM sample rate
            // and channel count (fixes HE-AAC SBR/PS streams that decode at 2x container rate).
            fun ensureEncoderStarted(sr: Int, ch: Int): MediaCodec {
                encoder?.let { return it }
                require(ch <= 6) { "Surround ${ch}-channel decoded PCM requires FFmpeg downmix ($inMime)" }
                encSampleRate = sr.coerceIn(8_000, 48_000)
                encChannels = ch.coerceIn(1, 6)
                val safeFloorBps = if (encChannels > 2) encChannels * 24_000 else 32_000
                val safeCeilBps = (encChannels * 160_000).coerceAtLeast(160_000)
                val safeAudioBps = targetBitrateBps.coerceIn(safeFloorBps, safeCeilBps)
                val outFmt = MediaFormat.createAudioFormat("audio/mp4a-latm", encSampleRate, encChannels).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, safeAudioBps)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 256 * 1024)
                }
                val enc = MediaCodec.createEncoderByType("audio/mp4a-latm")
                encoder = enc
                enc.configure(outFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                enc.start()
                return enc
            }

            fun drainAudioEncoder(enc: MediaCodec, endOfStream: Boolean) {
                val eosDeadlineMs = if (endOfStream) SystemClock.elapsedRealtime() + 5_000L else 0L
                while (!cancelFlag.get()) {
                    val encOutIdx = enc.dequeueOutputBuffer(encInfo, if (endOfStream) TIMEOUT_US else 0L)
                    when {
                        encOutIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                            if (SystemClock.elapsedRealtime() >= eosDeadlineMs) {
                                encoderDone = true
                                break
                            }
                        }
                        encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                muxTrack = outMux.addTrack(enc.outputFormat)
                                outMux.start()
                                muxerStarted = true
                            }
                        }
                        encOutIdx >= 0 -> {
                            val outBuf = enc.getOutputBuffer(encOutIdx)
                            if (outBuf != null && muxerStarted && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encInfo.size > 0) {
                                outBuf.position(encInfo.offset)
                                outBuf.limit(encInfo.offset + encInfo.size)
                                val safePts = DirectTranscodeMath.sanitizeMonotonicPtsUs(
                                    candidatePtsUs = encInfo.presentationTimeUs,
                                    lastPtsUs = lastMuxPtsUs,
                                    minStepUs = 1_000L
                                )
                                encInfo.presentationTimeUs = safePts
                                outMux.writeSampleData(muxTrack, outBuf, encInfo)
                                lastMuxPtsUs = safePts
                            }
                            enc.releaseOutputBuffer(encOutIdx, false)
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                encoderDone = true
                                break
                            }
                        }
                    }
                }
            }

            while (!encoderDone && !cancelFlag.get()) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = dec.getInputBuffer(inIdx)
                        if (buf != null) {
                            val size = ext.readSampleData(buf, 0)
                            val pts = ext.sampleTime
                            if (size < 0 || (clipEndUs != null && pts > clipEndUs + 200_000L)) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                dec.queueInputBuffer(inIdx, 0, size, pts.coerceAtLeast(0L), mapExtractorFlagsToCodecFlags(ext.sampleFlags))
                                ext.advance()
                            }
                        }
                    }
                }

                if (!decoderDone) {
                    val decIdx = dec.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                    if (decIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val decFmt = dec.outputFormat
                        val actualSr = if (decFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            runCatching { decFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(encSampleRate)
                        } else encSampleRate
                        val actualCh = if (decFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            runCatching { decFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(encChannels)
                        } else encChannels
                        if (encoder == null) {
                            ensureEncoderStarted(actualSr, actualCh)
                        }
                    } else if (decIdx >= 0) {
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val pcmBuf = dec.getOutputBuffer(decIdx)
                        val inRange = decInfo.size > 0 &&
                            (startUs <= 0L || decInfo.presentationTimeUs >= startUs) &&
                            (clipEndUs == null || decInfo.presentationTimeUs <= clipEndUs)

                        if (pcmBuf != null && inRange) {
                            val enc = ensureEncoderStarted(encSampleRate, encChannels)
                            if (firstPtsUs == Long.MIN_VALUE) {
                                firstPtsUs = if (startUs > 0L) minOf(decInfo.presentationTimeUs, startUs) else decInfo.presentationTimeUs
                            }
                            pcmBuf.position(decInfo.offset)
                            pcmBuf.limit(decInfo.offset + decInfo.size)
                            val normPts = (decInfo.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                            val bytesPerSec = (encSampleRate.toLong() * encChannels.toLong() * 2L).coerceAtLeast(16_000L)
                            var chunkOffsetBytes = 0L
                            var remaining = pcmBuf.remaining()
                            while (remaining > 0 && !cancelFlag.get()) {
                                val encInIdx = enc.dequeueInputBuffer(TIMEOUT_US)
                                if (encInIdx >= 0) {
                                    val encInBuf = enc.getInputBuffer(encInIdx)
                                    if (encInBuf != null) {
                                        encInBuf.clear()
                                        val toCopy = minOf(remaining, encInBuf.remaining())
                                        val savedLimit = pcmBuf.limit()
                                        pcmBuf.limit(pcmBuf.position() + toCopy)
                                        encInBuf.put(pcmBuf)
                                        pcmBuf.limit(savedLimit)
                                        val chunkPtsUs = normPts + (chunkOffsetBytes * 1_000_000L) / bytesPerSec
                                        enc.queueInputBuffer(encInIdx, 0, toCopy, chunkPtsUs, 0)
                                        chunkOffsetBytes += toCopy
                                        remaining -= toCopy
                                    }
                                } else {
                                    // Drain encoder to avoid input starvation
                                    drainAudioEncoder(enc, endOfStream = false)
                                }
                            }
                        }
                        dec.releaseOutputBuffer(decIdx, false)
                        if (isEos) {
                            decoderDone = true
                            val enc = encoder
                            if (enc == null) {
                                encoderDone = true
                            } else {
                                var eosQueued = false
                                val eosQueueDeadlineMs = SystemClock.elapsedRealtime() + 5_000L
                                while (!eosQueued && !cancelFlag.get()) {
                                    val encInIdx = enc.dequeueInputBuffer(TIMEOUT_US)
                                    if (encInIdx >= 0) {
                                        enc.queueInputBuffer(encInIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                        eosQueued = true
                                    } else {
                                        // Drain encoder output while waiting for an input slot so EOS never deadlocks
                                        drainAudioEncoder(enc, endOfStream = false)
                                        if (SystemClock.elapsedRealtime() >= eosQueueDeadlineMs) {
                                            encoderDone = true
                                            break
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Drain AAC encoder output
                encoder?.let { drainAudioEncoder(it, endOfStream = decoderDone) }
            }
            if (cancelFlag.get()) {
                return AudioPreTranscodeResult(success = false, errorDetail = "Cancelled")
            }
            if (!muxerStarted) {
                return AudioPreTranscodeResult(
                    success = false,
                    errorDetail = "Audio encoder produced zero AAC samples ($inMime)"
                )
            }
            muxerStarted = false
            outMux.stop()
            val ok = outAudioFile.exists() && outAudioFile.length() > 0L
            AudioPreTranscodeResult(
                success = ok,
                audioFile = if (ok) outAudioFile else null,
                sharedBaselineUs = sharedBaselineUs,
                errorDetail = if (ok) null else "Audio muxer wrote empty M4A ($inMime)"
            )
        } catch (t: Throwable) {
            AudioPreTranscodeResult(
                success = false,
                errorDetail = "${t.javaClass.simpleName}: ${t.message.orEmpty()}"
            )
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { extractor?.release() }
            runCatching { pfd?.close() }
        }
    }

    private fun openExtractor(context: Context, uri: Uri): Pair<MediaExtractor, ParcelFileDescriptor?> {
        val extractor = MediaExtractor()
        try {
            if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
                extractor.setDataSource(uri.path!!)
                return extractor to null
            }
            val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            if (pfd != null) {
                try {
                    extractor.setDataSource(pfd.fileDescriptor)
                    return extractor to pfd
                } catch (_: Throwable) {
                    runCatching { pfd.close() }
                }
            }
            extractor.setDataSource(context, uri, null)
            return extractor to null
        } catch (t: Throwable) {
            runCatching { extractor.release() }
            throw t
        }
    }

    private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }

    private fun resolveVideoRotation(context: Context, uri: Uri, format: MediaFormat): Int {
        if (format.containsKey(MediaFormat.KEY_ROTATION)) {
            val r = runCatching { format.getInteger(MediaFormat.KEY_ROTATION) }.getOrNull()
            if (r != null) return ((r % 360) + 360) % 360
        }
        val retriever = MediaMetadataRetriever()
        return try {
            if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
                retriever.setDataSource(uri.path)
            } else {
                val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                if (pfd != null) {
                    pfd.use { retriever.setDataSource(it.fileDescriptor) }
                } else {
                    retriever.setDataSource(context, uri)
                }
            }
            val r = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            ((r % 360) + 360) % 360
        } catch (_: Throwable) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun mapExtractorFlagsToCodecFlags(sampleFlags: Int): Int {
        var flags = 0
        if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
            flags = flags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        }
        return flags
    }

    private fun makeEven(value: Int): Int {
        val safe = value.coerceAtLeast(2)
        return if (safe % 2 == 0) safe else safe - 1
    }

    /**
     * EGL14 window surface wrapping MediaCodec's input Surface for zero-copy GPU frame delivery.
     * Supports both 8-bit ES 2.0/3.0 surfaces and 10-bit ES 3.0 RGBA1010102 surfaces.
     *
     * Always passes `EGL_NONE` window surface attributes to `eglCreateWindowSurface`: per Media3
     * `GlUtil.java`, setting `EGL_GL_COLORSPACE_BT2020_PQ_EXT` / `HLG_EXT` on a MediaCodec encoder
     * input surface overrides `COLOR_RANGE_LIMITED` to FULL range and washes out blacks/contrast.
     */
    private class CodecInputSurface(
        private val surface: Surface,
        private val use10BitEgl: Boolean = false,
        private val useEs3Context: Boolean = use10BitEgl
    ) {
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var activeGlVersion: Int = 2
            private set

        init {
            try {
                eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                require(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Unable to get EGL14 display" }
                val version = IntArray(2)
                require(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "Unable to initialize EGL14" }

                val (config, glVersion) = chooseEglConfig(eglDisplay, use10BitEgl, useEs3Context)
                val contextAttribs = intArrayOf(
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, glVersion,
                    EGL14.EGL_NONE
                )
                eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
                if (eglContext == EGL14.EGL_NO_CONTEXT && !use10BitEgl && glVersion == 3) {
                    val (cfg2, _) = chooseEglConfig(eglDisplay, wants10Bit = false, wantsEs3 = false)
                    eglContext = EGL14.eglCreateContext(
                        eglDisplay,
                        cfg2,
                        EGL14.EGL_NO_CONTEXT,
                        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                        0
                    )
                    require(eglContext != EGL14.EGL_NO_CONTEXT) { "Unable to create EGL context" }
                    activeGlVersion = 2
                    eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg2, surface, intArrayOf(EGL14.EGL_NONE), 0)
                    require(eglSurface != EGL14.EGL_NO_SURFACE) { "Unable to create EGL window surface" }
                } else {
                    require(eglContext != EGL14.EGL_NO_CONTEXT) { "Unable to create EGL context" }
                    activeGlVersion = glVersion
                    eglSurface = EGL14.eglCreateWindowSurface(
                        eglDisplay,
                        config,
                        surface,
                        intArrayOf(EGL14.EGL_NONE),
                        0
                    )
                    require(eglSurface != EGL14.EGL_NO_SURFACE) { "Unable to create EGL window surface" }
                }
            } catch (t: Throwable) {
                runCatching { release() }
                throw t
            }
        }

        private fun chooseEglConfig(
            display: EGLDisplay,
            wants10Bit: Boolean,
            wantsEs3: Boolean
        ): Pair<EGLConfig, Int> {
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (wants10Bit) {
                val tenBitCandidates = listOf(
                    intArrayOf(
                        EGL14.EGL_RED_SIZE, 10,
                        EGL14.EGL_GREEN_SIZE, 10,
                        EGL14.EGL_BLUE_SIZE, 10,
                        EGL14.EGL_ALPHA_SIZE, 2,
                        EGL14.EGL_DEPTH_SIZE, 0,
                        EGL14.EGL_STENCIL_SIZE, 0,
                        EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                    ),
                    intArrayOf(
                        EGL14.EGL_RED_SIZE, 10,
                        EGL14.EGL_GREEN_SIZE, 10,
                        EGL14.EGL_BLUE_SIZE, 10,
                        EGL14.EGL_ALPHA_SIZE, 2,
                        EGL14.EGL_DEPTH_SIZE, 0,
                        EGL14.EGL_STENCIL_SIZE, 0,
                        EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                        EGL14.EGL_NONE
                    ),
                    intArrayOf(
                        EGL14.EGL_RED_SIZE, 10,
                        EGL14.EGL_GREEN_SIZE, 10,
                        EGL14.EGL_BLUE_SIZE, 10,
                        EGL14.EGL_ALPHA_SIZE, 2,
                        EGL14.EGL_DEPTH_SIZE, 0,
                        EGL14.EGL_STENCIL_SIZE, 0,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                    ),
                    intArrayOf(
                        EGL14.EGL_RED_SIZE, 10,
                        EGL14.EGL_GREEN_SIZE, 10,
                        EGL14.EGL_BLUE_SIZE, 10,
                        EGL14.EGL_ALPHA_SIZE, 2,
                        EGL14.EGL_DEPTH_SIZE, 0,
                        EGL14.EGL_STENCIL_SIZE, 0,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_NONE
                    )
                )
                for (attribs in tenBitCandidates) {
                    if (EGL14.eglChooseConfig(display, attribs, 0, configs, 0, configs.size, numConfigs, 0) &&
                        numConfigs[0] > 0 && configs[0] != null
                    ) {
                        return configs[0]!! to 3
                    }
                }
                throw IllegalArgumentException("Unable to choose 10-bit RGBA1010102 EGLConfig")
            }
            if (wantsEs3) {
                val es3Recordable = intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 0,
                    EGL14.EGL_STENCIL_SIZE, 0,
                    EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
                )
                if (EGL14.eglChooseConfig(display, es3Recordable, 0, configs, 0, configs.size, numConfigs, 0) &&
                    numConfigs[0] > 0 && configs[0] != null
                ) {
                    return configs[0]!! to 3
                }
                val es3Plain = intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 0,
                    EGL14.EGL_STENCIL_SIZE, 0,
                    EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                    EGL14.EGL_NONE
                )
                if (EGL14.eglChooseConfig(display, es3Plain, 0, configs, 0, configs.size, numConfigs, 0) &&
                    numConfigs[0] > 0 && configs[0] != null
                ) {
                    return configs[0]!! to 3
                }
            }
            val recordableAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 0,
                EGL14.EGL_STENCIL_SIZE, 0,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            if (EGL14.eglChooseConfig(display, recordableAttribs, 0, configs, 0, configs.size, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null
            ) {
                return configs[0]!! to 2
            }
            val fallbackAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 0,
                EGL14.EGL_STENCIL_SIZE, 0,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            )
            require(
                EGL14.eglChooseConfig(display, fallbackAttribs, 0, configs, 0, configs.size, numConfigs, 0) &&
                    numConfigs[0] > 0 && configs[0] != null
            ) { "Unable to choose EGLConfig" }
            return configs[0]!! to 2
        }

        fun makeCurrent() {
            require(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                "eglMakeCurrent failed"
            }
        }

        fun setPresentationTime(nsecs: Long) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nsecs)
        }

        fun swapBuffers(): Boolean = EGL14.eglSwapBuffers(eglDisplay, eglSurface)

        fun release() {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
            }
            surface.release()
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    /**
     * External OES SurfaceTexture receiver + OpenGL ES 2.0/3.0 quad renderer with dedicated Looper
     * thread. Handles BOTH:
     * - 10-bit HEVC passthrough (`PASSTHROUGH_10BIT_HDR`) via `__samplerExternal2DY2YEXT`
     *   (`GL_EXT_YUV_target`) + exact BT.2020/BT.709/BT.601 YUV->RGB matrix directly into
     *   `RGBA1010102` (zero EOTF/OETF round-trip, never invoking broken `samplerExternalOES` on HDR).
     * - 8-bit SDR Studio ITU-R BT.2390-9 HDR->SDR / BT.2020->BT.709 tone-mapping + IGN dithering.
     */
    private class CodecOutputSurface(
        width: Int,
        height: Int,
        private val sourceCodedWidth: Int = width,
        private val sourceCodedHeight: Int = height,
        use10BitEgl: Boolean = false,
        shaderColorMode: DirectShaderColorMode = DirectShaderColorMode.PASSTHROUGH_8BIT,
        initialColorStandard: Int = MediaFormat.COLOR_STANDARD_BT709,
        isFullColorRange: Boolean = false,
        private val hdrPeakNits: Float = HdrSdrColorScience.DEFAULT_HDR_PEAK_NITS.toFloat(),
        private val ditherStrength: Float = 1.0f,
        private val eglGlVersion: Int = 3
    ) : SurfaceTexture.OnFrameAvailableListener {
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private val frameSyncObject = Object()
        private var frameAvailable = false
        private val callbackThread = HandlerThread(
            "DirectMC-SurfaceTex",
            Process.THREAD_PRIORITY_URGENT_DISPLAY
        ).apply { start() }
        private val callbackHandler = Handler(callbackThread.looper)

        private val triangleVerticesData = floatArrayOf(
            // X, Y, Z, U, V
            -1.0f, -1.0f, 0f, 0f, 0f,
            1.0f, -1.0f, 0f, 1f, 0f,
            -1.0f, 1.0f, 0f, 0f, 1f,
            1.0f, 1.0f, 0f, 1f, 1f
        )
        private val triangleVertices: FloatBuffer = ByteBuffer
            .allocateDirect(triangleVerticesData.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(triangleVerticesData)
                position(0)
            }

        private val mvpMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
        private val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

        private val isTenBitPassthrough: Boolean =
            shaderColorMode == DirectShaderColorMode.PASSTHROUGH_10BIT_HDR

        @Volatile
        private var activeColorStandard: Int = initialColorStandard

        @Volatile
        private var activeColorModeInt: Int = shaderColorMode.glModeInt

        @Volatile
        private var activeFullRange: Boolean = isFullColorRange

        private var usesYuvSampler: Boolean = false
        val isUsingYuvSampler: Boolean get() = usesYuvSampler

        private var program: Int = 0
        private var textureId: Int = 0
        private var mvpMatrixHandle: Int = -1
        private var stMatrixHandle: Int = -1
        private var positionHandle: Int = -1
        private var textureHandle: Int = -1
        private var texSamplerHandle: Int = -1
        private var yuvMatrixHandle: Int = -1
        private var yuvOffsetHandle: Int = -1
        private var colorModeHandle: Int = -1
        private var peakNitsHandle: Int = -1
        private var ditherStrengthHandle: Int = -1

        private val surfaceTexture: SurfaceTexture
        val surface: Surface

        init {
            var createdTexId = 0
            var createdProgram = 0
            var createdSt: SurfaceTexture? = null
            var createdSurface: Surface? = null
            try {
                val wantsStudioColorShader = shaderColorMode == DirectShaderColorMode.HDR_PQ_TO_SDR_BT709 ||
                    shaderColorMode == DirectShaderColorMode.HDR_HLG_TO_SDR_BT709 ||
                    shaderColorMode == DirectShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709 ||
                    shaderColorMode == DirectShaderColorMode.TENBIT_SDR_DITHER
                val isHdrToneMapMode = shaderColorMode == DirectShaderColorMode.HDR_PQ_TO_SDR_BT709 ||
                    shaderColorMode == DirectShaderColorMode.HDR_HLG_TO_SDR_BT709
                val glExts = if (eglGlVersion >= 3) {
                    runCatching { GLES20.glGetString(GLES20.GL_EXTENSIONS) }.getOrNull().orEmpty()
                } else ""
                val hasYuvTarget = eglGlVersion >= 3 && glExts.contains("GL_EXT_YUV_target")

                createdProgram = when {
                    isTenBitPassthrough -> {
                        if (hasYuvTarget) {
                            runCatching {
                                createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_10BIT_YUV_PASSTHROUGH_MEDIA3).also {
                                    usesYuvSampler = true
                                }
                            }.recoverCatching {
                                createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_10BIT_YUV_PASSTHROUGH).also {
                                    usesYuvSampler = true
                                }
                            }.recoverCatching {
                                createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_10BIT_YUV_PASSTHROUGH_ALT).also {
                                    usesYuvSampler = true
                                }
                            }.getOrElse {
                                usesYuvSampler = false
                                runCatching { createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_ES3) }
                                    .getOrElse { createProgram(VERTEX_SHADER, FRAGMENT_SHADER) }
                            }
                        } else {
                            usesYuvSampler = false
                            if (eglGlVersion >= 3) {
                                runCatching { createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_ES3) }
                                    .getOrElse { createProgram(VERTEX_SHADER, FRAGMENT_SHADER) }
                            } else {
                                createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
                            }
                        }
                    }
                    wantsStudioColorShader -> {
                        if (hasYuvTarget) {
                            runCatching {
                                createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_STUDIO_HDR_YUV_ES3_MEDIA3).also {
                                    usesYuvSampler = true
                                }
                            }.recoverCatching {
                                createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_STUDIO_HDR_YUV_ES3).also {
                                    usesYuvSampler = true
                                }
                            }.recoverCatching {
                                createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_STUDIO_HDR_YUV_ES3_ALT).also {
                                    usesYuvSampler = true
                                }
                            }.getOrElse {
                                usesYuvSampler = false
                                compileNonYuvStudioFallback(isHdrToneMapMode)
                            }
                        } else {
                            usesYuvSampler = false
                            compileNonYuvStudioFallback(isHdrToneMapMode)
                        }
                    }
                    use10BitEgl && eglGlVersion >= 3 -> {
                        runCatching { createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_ES3) }
                            .getOrElse { createProgram(VERTEX_SHADER, FRAGMENT_SHADER) }
                    }
                    else -> createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
                }
                bindProgramHandles(createdProgram)

                val textures = IntArray(1)
                GLES20.glGenTextures(1, textures, 0)
                createdTexId = textures[0]
                textureId = createdTexId
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
                GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
                GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

                // Match the hardware decoder's native coded dimensions (never downscaled encW x encH)
                // so DMA-BUF stride / crop rectangles stay intact on Qualcomm Adreno & ARM Mali.
                val bufferW = sourceCodedWidth.coerceAtLeast(16)
                val bufferH = sourceCodedHeight.coerceAtLeast(16)
                createdSt = SurfaceTexture(textureId).apply {
                    setDefaultBufferSize(bufferW, bufferH)
                    setOnFrameAvailableListener(this@CodecOutputSurface, callbackHandler)
                }
                surfaceTexture = createdSt
                createdSurface = Surface(surfaceTexture)
                surface = createdSurface
            } catch (t: Throwable) {
                runCatching { createdSurface?.release() }
                runCatching { createdSt?.setOnFrameAvailableListener(null) }
                runCatching { createdSt?.release() }
                if (createdProgram != 0) runCatching { GLES20.glDeleteProgram(createdProgram) }
                if (createdTexId != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(createdTexId), 0) }
                runCatching { callbackThread.quitSafely() }
                throw t
            }
        }

        /**
         * When `GL_EXT_YUV_target` is unavailable:
         * - For HDR PQ/HLG tone-mapping, NEVER run PQ/HLG EOTF on top of driver-converted
         *   `samplerExternalOES` RGB (causes double tone-mapping / crushed colors). Compile clean
         *   passthrough so the caller routes HDR through API 31+ `KEY_COLOR_TRANSFER_REQUEST` or
         *   defers to Media3 OpenGL.
         * - For non-HDR 10-bit SDR / wide-gamut BT.2020 SDR on ES 3.0+, use the OES studio shader
         *   or clean ES 2.0 passthrough if context fell back to ES 2.0.
         */
        private fun compileNonYuvStudioFallback(isHdrToneMapMode: Boolean): Int {
            if (isHdrToneMapMode || eglGlVersion < 3) {
                return if (eglGlVersion >= 3) {
                    runCatching { createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_ES3) }
                        .getOrElse { createProgram(VERTEX_SHADER, FRAGMENT_SHADER) }
                } else {
                    createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
                }
            }
            return runCatching { createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_STUDIO_HDR_OES_ES3) }
                .getOrElse { createProgram(VERTEX_SHADER, FRAGMENT_SHADER) }
        }

        private fun bindProgramHandles(prog: Int) {
            program = prog
            positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            textureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
            mvpMatrixHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")
            stMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")
            texSamplerHandle = GLES20.glGetUniformLocation(program, "sTexture")
            yuvMatrixHandle = GLES20.glGetUniformLocation(program, "uYuvToRgbMatrix")
            yuvOffsetHandle = GLES20.glGetUniformLocation(program, "uYuvOffset")
            colorModeHandle = GLES20.glGetUniformLocation(program, "uColorMode")
            peakNitsHandle = GLES20.glGetUniformLocation(program, "uPeakNits")
            ditherStrengthHandle = GLES20.glGetUniformLocation(program, "uDitherStrength")
        }

        /**
         * Switches to neutral BT.709 Limited SDR passthrough once the hardware decoder confirms
         * `KEY_COLOR_TRANSFER_REQUEST = COLOR_TRANSFER_SDR_VIDEO` (e.g. Dolby Vision -> SDR or
         * no-`GL_EXT_YUV_target` HDR -> SDR), avoiding double tone-mapping.
         */
        fun switchToPassthroughSdr() {
            activeColorModeInt = DirectShaderColorMode.PASSTHROUGH_8BIT.glModeInt
            activeColorStandard = MediaFormat.COLOR_STANDARD_BT709
            activeFullRange = false
        }

        fun updateRuntimeColorParams(
            colorTransfer: Int?,
            colorStandard: Int? = null,
            colorRange: Int? = null
        ) {
            if (colorStandard == MediaFormat.COLOR_STANDARD_BT2020 ||
                colorStandard == MediaFormat.COLOR_STANDARD_BT709 ||
                colorStandard == MediaFormat.COLOR_STANDARD_BT601_NTSC ||
                colorStandard == MediaFormat.COLOR_STANDARD_BT601_PAL
            ) {
                activeColorStandard = colorStandard
            }
            if (colorRange == MediaFormat.COLOR_RANGE_FULL) {
                activeFullRange = true
            } else if (colorRange == MediaFormat.COLOR_RANGE_LIMITED) {
                activeFullRange = false
            }

            // 10-bit HEVC passthrough only updates matrix standard & range; never mutates mode.
            if (isTenBitPassthrough) return

            // Upgrade or safely correct 8-bit studio shader mode when hardware decoder SPS/VUI
            // reports the real bitstream transfer & primaries.
            if (activeColorModeInt != DirectShaderColorMode.PASSTHROUGH_8BIT.glModeInt) {
                when {
                    colorTransfer == MediaFormat.COLOR_TRANSFER_HLG -> {
                        activeColorModeInt = DirectShaderColorMode.HDR_HLG_TO_SDR_BT709.glModeInt
                    }
                    colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 -> {
                        activeColorModeInt = DirectShaderColorMode.HDR_PQ_TO_SDR_BT709.glModeInt
                    }
                    colorStandard == MediaFormat.COLOR_STANDARD_BT2020 &&
                        colorTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> {
                        activeColorModeInt = DirectShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709.glModeInt
                    }
                    colorTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO &&
                        colorStandard != null &&
                        colorStandard != MediaFormat.COLOR_STANDARD_BT2020 -> {
                        activeColorModeInt = DirectShaderColorMode.TENBIT_SDR_DITHER.glModeInt
                    }
                    colorStandard == MediaFormat.COLOR_STANDARD_BT2020 &&
                        activeColorModeInt == DirectShaderColorMode.TENBIT_SDR_DITHER.glModeInt -> {
                        activeColorModeInt = DirectShaderColorMode.HDR_PQ_TO_SDR_BT709.glModeInt
                    }
                }
            }
        }

        override fun onFrameAvailable(st: SurfaceTexture?) {
            synchronized(frameSyncObject) {
                frameAvailable = true
                frameSyncObject.notifyAll()
            }
        }

        fun awaitNewImage(timeoutMs: Long = 2_500L) {
            synchronized(frameSyncObject) {
                val deadline = SystemClock.elapsedRealtime() + timeoutMs
                while (!frameAvailable) {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) {
                        throw RuntimeException("SurfaceTexture frame wait timed out")
                    }
                    frameSyncObject.wait(remaining)
                }
                frameAvailable = false
            }
            surfaceTexture.updateTexImage()
        }

        fun drawImage(outWidth: Int, outHeight: Int) {
            surfaceTexture.getTransformMatrix(stMatrix)
            GLES20.glViewport(0, 0, outWidth, outHeight)
            GLES20.glDisable(GLES20.GL_DITHER)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            if (texSamplerHandle >= 0) {
                GLES20.glUniform1i(texSamplerHandle, 0)
            }

            if (usesYuvSampler && yuvMatrixHandle >= 0) {
                val useBt2020 = if (isTenBitPassthrough) {
                    activeColorStandard == MediaFormat.COLOR_STANDARD_BT2020
                } else {
                    activeColorModeInt == DirectShaderColorMode.HDR_PQ_TO_SDR_BT709.glModeInt ||
                        activeColorModeInt == DirectShaderColorMode.HDR_HLG_TO_SDR_BT709.glModeInt ||
                        activeColorModeInt == DirectShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709.glModeInt
                }
                val useBt601 = !useBt2020 && (
                    activeColorStandard == MediaFormat.COLOR_STANDARD_BT601_NTSC ||
                        activeColorStandard == MediaFormat.COLOR_STANDARD_BT601_PAL
                    )
                val matrix = when {
                    useBt2020 && activeFullRange -> HdrSdrColorScience.BT2020_FULL_RANGE_YUV_TO_RGB
                    useBt2020 -> HdrSdrColorScience.BT2020_LIMITED_RANGE_YUV_TO_RGB
                    useBt601 && activeFullRange -> HdrSdrColorScience.BT601_FULL_RANGE_YUV_TO_RGB
                    useBt601 -> HdrSdrColorScience.BT601_LIMITED_RANGE_YUV_TO_RGB
                    activeFullRange -> HdrSdrColorScience.BT709_FULL_RANGE_YUV_TO_RGB
                    else -> HdrSdrColorScience.BT709_LIMITED_RANGE_YUV_TO_RGB
                }
                GLES20.glUniformMatrix3fv(yuvMatrixHandle, 1, false, matrix, 0)
                if (yuvOffsetHandle >= 0) {
                    // Exact Media3 / ITU-R BT.2020 & BT.709 10-bit/8-bit offsets (64/1024 = 0.0625, 512/1024 = 0.5)
                    val yOff = if (activeFullRange) 0.0f else 0.0625f
                    GLES20.glUniform3f(yuvOffsetHandle, yOff, 0.5f, 0.5f)
                }
            }
            if (colorModeHandle >= 0) {
                GLES20.glUniform1i(colorModeHandle, activeColorModeInt)
            }
            if (peakNitsHandle >= 0) {
                GLES20.glUniform1f(peakNitsHandle, hdrPeakNits.coerceIn(300f, 4000f))
            }
            if (ditherStrengthHandle >= 0) {
                GLES20.glUniform1f(ditherStrengthHandle, ditherStrength)
            }

            triangleVertices.position(0)
            GLES20.glVertexAttribPointer(positionHandle, 3, GLES20.GL_FLOAT, false, 20, triangleVertices)
            GLES20.glEnableVertexAttribArray(positionHandle)

            triangleVertices.position(3)
            GLES20.glVertexAttribPointer(textureHandle, 2, GLES20.GL_FLOAT, false, 20, triangleVertices)
            GLES20.glEnableVertexAttribArray(textureHandle)

            GLES20.glUniformMatrix4fv(mvpMatrixHandle, 1, false, mvpMatrix, 0)
            GLES20.glUniformMatrix4fv(stMatrixHandle, 1, false, stMatrix, 0)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        fun release() {
            runCatching { surface.release() }
            runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
            runCatching { surfaceTexture.release() }
            runCatching { GLES20.glDeleteProgram(program) }
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(textureId), 0) }
            runCatching { callbackThread.quitSafely() }
        }

        companion object {
            private const val VERTEX_SHADER = """
                uniform mat4 uMVPMatrix;
                uniform mat4 uSTMatrix;
                attribute vec4 aPosition;
                attribute vec4 aTextureCoord;
                varying vec2 vTextureCoord;
                void main() {
                    gl_Position = uMVPMatrix * aPosition;
                    vTextureCoord = (uSTMatrix * aTextureCoord).xy;
                }
            """

            private const val FRAGMENT_SHADER = """
                #extension GL_OES_EGL_image_external : require
                precision highp float;
                varying vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, vTextureCoord);
                }
            """

            private val VERTEX_SHADER_ES3 = """
                #version 300 es
                uniform mat4 uMVPMatrix;
                uniform mat4 uSTMatrix;
                in vec4 aPosition;
                in vec4 aTextureCoord;
                out vec2 vTextureCoord;
                void main() {
                    gl_Position = uMVPMatrix * aPosition;
                    vTextureCoord = (uSTMatrix * aTextureCoord).xy;
                }
            """.trimIndent()

            private val FRAGMENT_SHADER_ES3 = """
                #version 300 es
                #extension GL_OES_EGL_image_external_essl3 : require
                precision highp float;
                in vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                out vec4 fragColor;
                void main() {
                    fragColor = texture(sTexture, vTextureCoord);
                }
            """.trimIndent()

            // Pure 10-bit YUV->RGB passthrough shaders (zero EOTF/OETF round-trip) for 10-bit HEVC
            // HDR10 PQ / HLG / BT.2020 / BT.709 into RGBA1010102 encoder surfaces.
            internal val FRAGMENT_SHADER_10BIT_YUV_PASSTHROUGH_MEDIA3 = """
                #version 300 es
                #extension GL_OES_EGL_image_external : require
                #extension GL_EXT_YUV_target : require
                precision highp float;
                in vec2 vTextureCoord;
                uniform __samplerExternal2DY2YEXT sTexture;
                uniform mat3 uYuvToRgbMatrix;
                uniform vec3 uYuvOffset;
                out vec4 fragColor;
                void main() {
                    vec3 srcYuv = texture(sTexture, vTextureCoord).xyz;
                    vec3 elecRgb = clamp(uYuvToRgbMatrix * (srcYuv - uYuvOffset), 0.0, 1.0);
                    fragColor = vec4(elecRgb, 1.0);
                }
            """.trimIndent().trimStart()

            internal val FRAGMENT_SHADER_10BIT_YUV_PASSTHROUGH = """
                #version 300 es
                #extension GL_EXT_YUV_target : require
                precision highp float;
                in vec2 vTextureCoord;
                uniform __samplerExternal2DY2YEXT sTexture;
                uniform mat3 uYuvToRgbMatrix;
                uniform vec3 uYuvOffset;
                out vec4 fragColor;
                void main() {
                    vec3 srcYuv = texture(sTexture, vTextureCoord).xyz;
                    vec3 elecRgb = clamp(uYuvToRgbMatrix * (srcYuv - uYuvOffset), 0.0, 1.0);
                    fragColor = vec4(elecRgb, 1.0);
                }
            """.trimIndent().trimStart()

            internal val FRAGMENT_SHADER_10BIT_YUV_PASSTHROUGH_ALT = """
                #version 300 es
                #extension GL_OES_EGL_image_external_essl3 : enable
                #extension GL_EXT_YUV_target : require
                precision highp float;
                in vec2 vTextureCoord;
                uniform __samplerExternal2DY2YEXT sTexture;
                uniform mat3 uYuvToRgbMatrix;
                uniform vec3 uYuvOffset;
                out vec4 fragColor;
                void main() {
                    vec3 srcYuv = texture(sTexture, vTextureCoord).xyz;
                    vec3 elecRgb = clamp(uYuvToRgbMatrix * (srcYuv - uYuvOffset), 0.0, 1.0);
                    fragColor = vec4(elecRgb, 1.0);
                }
            """.trimIndent().trimStart()

            private const val STUDIO_YUV_MAIN_BODY = """
                void main() {
                    vec3 srcYuv = texture(sTexture, vTextureCoord).xyz;
                    vec3 elecRgb = clamp(uYuvToRgbMatrix * (srcYuv - uYuvOffset), 0.0, 1.0);
                    vec3 sdr709 = mapStudioColorToBt709Sdr(elecRgb, uColorMode, uPeakNits, uDitherStrength);
                    fragColor = vec4(sdr709, 1.0);
                }
            """

            // Exact Media3 / Khronos EXT_YUV_target primary variant (required by Qualcomm Adreno & Mali drivers)
            internal val FRAGMENT_SHADER_STUDIO_HDR_YUV_ES3_MEDIA3 = HdrSdrColorScience.buildStudioFragmentShader(
                header = """
                    #version 300 es
                    #extension GL_OES_EGL_image_external : require
                    #extension GL_EXT_YUV_target : require
                    precision highp float;
                    in vec2 vTextureCoord;
                    uniform __samplerExternal2DY2YEXT sTexture;
                    uniform mat3 uYuvToRgbMatrix;
                    uniform vec3 uYuvOffset;
                    uniform int uColorMode;
                    uniform float uPeakNits;
                    uniform float uDitherStrength;
                    out vec4 fragColor;
                """,
                mainBody = STUDIO_YUV_MAIN_BODY
            )

            // Strict ESSL 3.00 variant without GL_OES_EGL_image_external
            internal val FRAGMENT_SHADER_STUDIO_HDR_YUV_ES3 = HdrSdrColorScience.buildStudioFragmentShader(
                header = """
                    #version 300 es
                    #extension GL_EXT_YUV_target : require
                    precision highp float;
                    in vec2 vTextureCoord;
                    uniform __samplerExternal2DY2YEXT sTexture;
                    uniform mat3 uYuvToRgbMatrix;
                    uniform vec3 uYuvOffset;
                    uniform int uColorMode;
                    uniform float uPeakNits;
                    uniform float uDitherStrength;
                    out vec4 fragColor;
                """,
                mainBody = STUDIO_YUV_MAIN_BODY
            )

            // ANGLE / Samsung Xclipse ESSL 3.00 variant
            internal val FRAGMENT_SHADER_STUDIO_HDR_YUV_ES3_ALT = HdrSdrColorScience.buildStudioFragmentShader(
                header = """
                    #version 300 es
                    #extension GL_OES_EGL_image_external_essl3 : enable
                    #extension GL_EXT_YUV_target : require
                    precision highp float;
                    in vec2 vTextureCoord;
                    uniform __samplerExternal2DY2YEXT sTexture;
                    uniform mat3 uYuvToRgbMatrix;
                    uniform vec3 uYuvOffset;
                    uniform int uColorMode;
                    uniform float uPeakNits;
                    uniform float uDitherStrength;
                    out vec4 fragColor;
                """,
                mainBody = STUDIO_YUV_MAIN_BODY
            )

            internal val FRAGMENT_SHADER_STUDIO_HDR_OES_ES3 = HdrSdrColorScience.buildStudioFragmentShader(
                header = """
                    #version 300 es
                    #extension GL_OES_EGL_image_external_essl3 : require
                    precision highp float;
                    in vec2 vTextureCoord;
                    uniform samplerExternalOES sTexture;
                    uniform int uColorMode;
                    uniform float uPeakNits;
                    uniform float uDitherStrength;
                    out vec4 fragColor;
                """,
                mainBody = """
                    void main() {
                        vec3 elecRgb = clamp(texture(sTexture, vTextureCoord).rgb, 0.0, 1.0);
                        vec3 sdr709 = mapStudioColorToBt709Sdr(elecRgb, uColorMode, uPeakNits, uDitherStrength);
                        fragColor = vec4(sdr709, 1.0);
                    }
                """
            )

            private fun loadShader(shaderType: Int, source: String): Int {
                val shader = GLES20.glCreateShader(shaderType)
                GLES20.glShaderSource(shader, source)
                GLES20.glCompileShader(shader)
                val compiled = IntArray(1)
                GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
                if (compiled[0] == 0) {
                    val log = GLES20.glGetShaderInfoLog(shader)
                    GLES20.glDeleteShader(shader)
                    throw RuntimeException("Failed to compile GLSL shader: $log")
                }
                return shader
            }

            private fun createProgram(vertexSource: String, fragmentSource: String): Int {
                val vs = loadShader(GLES20.GL_VERTEX_SHADER, vertexSource)
                val fs = try {
                    loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
                } catch (t: Throwable) {
                    GLES20.glDeleteShader(vs)
                    throw t
                }
                val program = GLES20.glCreateProgram()
                GLES20.glAttachShader(program, vs)
                GLES20.glAttachShader(program, fs)
                GLES20.glLinkProgram(program)
                GLES20.glDeleteShader(vs)
                GLES20.glDeleteShader(fs)
                val linkStatus = IntArray(1)
                GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
                if (linkStatus[0] != GLES20.GL_TRUE) {
                    val log = GLES20.glGetProgramInfoLog(program)
                    GLES20.glDeleteProgram(program)
                    throw RuntimeException("Failed to link GLSL program: $log")
                }
                return program
            }
        }
    }

    internal fun tenBitPassthroughShaderSourcesForTest(): List<String> = listOf(
        CodecOutputSurface.FRAGMENT_SHADER_10BIT_YUV_PASSTHROUGH_MEDIA3,
        CodecOutputSurface.FRAGMENT_SHADER_10BIT_YUV_PASSTHROUGH,
        CodecOutputSurface.FRAGMENT_SHADER_10BIT_YUV_PASSTHROUGH_ALT
    )

    internal fun studioShaderSourcesForTest(): List<String> = listOf(
        CodecOutputSurface.FRAGMENT_SHADER_STUDIO_HDR_YUV_ES3_MEDIA3,
        CodecOutputSurface.FRAGMENT_SHADER_STUDIO_HDR_YUV_ES3,
        CodecOutputSurface.FRAGMENT_SHADER_STUDIO_HDR_YUV_ES3_ALT,
        CodecOutputSurface.FRAGMENT_SHADER_STUDIO_HDR_OES_ES3
    )
}
