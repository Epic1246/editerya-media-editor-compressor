package com.editerya.data

import android.content.Context
import android.graphics.ImageFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.editerya.domain.HdrSdrColorScience
import com.editerya.domain.MediaInfo
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Fast (~100-250ms) keyframe PQ peak-luminance pre-scanner for HDR10 -> SDR tone-mapping.
 *
 * Many HDR10 files either omit `MaxCLL` or declare static `4000 nit` mastering metadata while
 * actual video content peaks at `350-650 nits`, causing naive tone-mappers to crush midtones.
 * Sampling 8-12 evenly spaced sync keyframes via hardware `MediaCodec` (raw PQ Y-plane, never
 * tone-mapped) and measuring the 99.5th-percentile PQ luminance gives `HdrSdrColorScience` an
 * accurate per-video `effectivePeakNits` clamped to `[300..4000]`.
 *
 * Always falls back silently to [HdrSdrColorScience.resolveHdrPeakNits] if pre-scan is unneeded,
 * unsupported on the source codec/container, or exceeds the 1.2s wall-clock budget.
 */
object HdrKeyframePeakAnalyzer {

    private const val HISTOGRAM_BINS = 1024
    private const val MIN_REQUIRED_SAMPLES = 1_000L
    private const val DEFAULT_SAMPLE_COUNT = 10
    private const val WALL_CLOCK_BUDGET_MS = 1_200L
    private const val DECODE_TIMEOUT_US = 8_000L
    private const val IMAGE_FORMAT_YCBCR_P010 = 0x36 // ImageFormat.YCBCR_P010 (API 31+)
    private val MASTER_DISPLAY_LUM_REGEX = Regex("L\\((\\d+),(\\d+)\\)")

    /**
     * Returns `true` when a fast keyframe PQ peak pre-scan adds real value:
     * - Source requires HDR->SDR tone-mapping (`needsHdrToSdrTonemap`),
     * - Source is PQ (not HLG, which is scene-referred at BT.2100 1000 nits),
     * - Duration is >= 1.0s, AND
     * - Static `hdrMaxCll` is missing/out-of-range (`!in 300..4000`) OR contradicts
     *   `hdrMasterDisplay` peak luminance by > 2.5x.
     */
    fun shouldRunPeakPreScan(media: MediaInfo): Boolean {
        if (!media.needsHdrToSdrTonemap) return false
        val tr = media.colorTransfer?.lowercase(Locale.US).orEmpty()
        if (tr.contains("arib-std-b67") || tr.contains("hlg")) return false
        val dur = media.durationSec?.takeIf { it.isFinite() && it >= 1.0 } ?: return false
        if (dur < 1.0) return false

        val maxCll = media.hdrMaxCll
            ?.trim()
            ?.substringBefore(',')
            ?.trim()
            ?.toIntOrNull()
        if (maxCll == null || maxCll !in 300..4000) return true

        val masterMaxNits = parseMasterDisplayMaxNits(media.hdrMasterDisplay)
        if (masterMaxNits != null && masterMaxNits >= 250.0) {
            val ratio = max(maxCll.toDouble() / masterMaxNits, masterMaxNits / maxCll.toDouble())
            if (ratio > 2.5) return true
        }
        return false
    }

    internal fun parseMasterDisplayMaxNits(rawMasterDisplay: String?): Double? {
        val raw = rawMasterDisplay?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val match = MASTER_DISPLAY_LUM_REGEX.find(raw) ?: return null
        val maxScaled = match.groupValues.getOrNull(1)?.toLongOrNull() ?: return null
        if (maxScaled <= 0L) return null
        return maxScaled / 10_000.0
    }

    /**
     * Distributes [sampleCount] (clamped to `8..12`) seek points evenly across `[5%..95%]` of
     * [durationSec] so black intros and end credits do not skew peak luminance.
     */
    fun computeSampleTimestampsUs(durationSec: Double, sampleCount: Int = DEFAULT_SAMPLE_COUNT): LongArray {
        val safeDur = durationSec.coerceAtLeast(0.5)
        val n = sampleCount.coerceIn(8, 12)
        val startUs = safeDur * 0.05 * 1_000_000.0
        val endUs = safeDur * 0.95 * 1_000_000.0
        val spanUs = (endUs - startUs).coerceAtLeast(0.0)
        return LongArray(n) { idx ->
            val frac = if (n <= 1) 0.5 else idx.toDouble() / (n - 1).toDouble()
            (startUs + spanUs * frac).toLong().coerceAtLeast(0L)
        }
    }

    /**
     * Computes the calibrated PQ peak luminance in nits at [percentile] (default `0.995` = 99.5th)
     * from a 1024-bin 10-bit PQ luma histogram, clamped safely to `[300.0..4000.0]`.
     */
    fun computePercentilePeakNitsFromHistogram(
        histogram: IntArray,
        totalSamples: Long,
        percentile: Double = 0.995,
        isFullRange: Boolean = false
    ): Double? {
        if (histogram.size < HISTOGRAM_BINS || totalSamples < MIN_REQUIRED_SAMPLES) return null
        val targetCount = ceil(totalSamples.toDouble() * percentile.coerceIn(0.5, 0.9999)).toLong()
            .coerceIn(1L, totalSamples)
        var cumulative = 0L
        var selectedBin = HISTOGRAM_BINS - 1
        for (bin in 0 until HISTOGRAM_BINS) {
            cumulative += histogram[bin].coerceAtLeast(0)
            if (cumulative >= targetCount) {
                selectedBin = bin
                break
            }
        }
        val normalizedPq = if (isFullRange) {
            selectedBin / 1023.0
        } else {
            ((selectedBin - 64.0) / 876.0).coerceIn(0.0, 1.0)
        }
        val rawNits = HdrSdrColorScience.pqEotfToNits(normalizedPq)
        if (!rawNits.isFinite() || rawNits <= 1.0) return null
        return rawNits.coerceIn(300.0, 4000.0)
    }

    /**
     * Resolves the effective HDR peak luminance for [media], running the fast keyframe PQ pre-scan
     * when [shouldRunPeakPreScan] is true and silently falling back to static metadata otherwise.
     */
    fun resolveEffectivePeakNits(
        context: Context,
        sourceUri: Uri,
        media: MediaInfo,
        cancelFlag: AtomicBoolean? = null
    ): Double {
        val fallbackNits = HdrSdrColorScience.resolveHdrPeakNits(media)
        if (!shouldRunPeakPreScan(media)) return fallbackNits
        if (cancelFlag?.get() == true) return fallbackNits
        val scanned = runCatching {
            scanKeyframePeakNits(context, sourceUri, media, cancelFlag)
        }.getOrNull()
        return scanned?.takeIf { it.isFinite() && it in 300.0..4000.0 } ?: fallbackNits
    }

    private fun scanKeyframePeakNits(
        context: Context,
        sourceUri: Uri,
        media: MediaInfo,
        cancelFlag: AtomicBoolean?
    ): Double? {
        val durationSec = media.durationSec?.takeIf { it.isFinite() && it >= 1.0 } ?: return null
        val deadlineMs = SystemClock.elapsedRealtime() + WALL_CLOCK_BUDGET_MS
        var pfd: ParcelFileDescriptor? = null
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null

        try {
            val ext = MediaExtractor()
            extractor = ext
            if (sourceUri.scheme.equals("file", ignoreCase = true) && !sourceUri.path.isNullOrBlank()) {
                ext.setDataSource(sourceUri.path!!)
            } else {
                val opened = runCatching { context.contentResolver.openFileDescriptor(sourceUri, "r") }.getOrNull()
                if (opened != null) {
                    pfd = opened
                    ext.setDataSource(opened.fileDescriptor)
                } else {
                    ext.setDataSource(context, sourceUri, null)
                }
            }

            var videoIdx = -1
            for (i in 0 until ext.trackCount) {
                val fmt = ext.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoIdx = i
                    break
                }
            }
            if (videoIdx < 0) return null

            val inFmt = ext.getTrackFormat(videoIdx)
            val mime = inFmt.getString(MediaFormat.KEY_MIME) ?: return null
            // Request raw flexible YUV output (no HDR->SDR tone-map!) so Y plane remains in PQ domain.
            inFmt.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            var isFullRange = media.colorRange?.lowercase(Locale.US)?.let {
                it == "pc" || it == "jpeg" || it == "full"
            } ?: false
            if (inFmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                val cr = runCatching { inFmt.getInteger(MediaFormat.KEY_COLOR_RANGE) }.getOrNull()
                if (cr == MediaFormat.COLOR_RANGE_FULL) isFullRange = true
                else if (cr == MediaFormat.COLOR_RANGE_LIMITED) isFullRange = false
            }

            ext.selectTrack(videoIdx)
            val dec = MediaCodec.createDecoderByType(mime)
            decoder = dec
            dec.configure(inFmt, null, null, 0)
            dec.start()

            val sampleTimestamps = computeSampleTimestampsUs(durationSec, DEFAULT_SAMPLE_COUNT)
            val histogram = IntArray(HISTOGRAM_BINS)
            var totalSamples = 0L
            val info = MediaCodec.BufferInfo()
            var lastSampledSyncPts = Long.MIN_VALUE

            for (targetTsUs in sampleTimestamps) {
                if (cancelFlag?.get() == true || SystemClock.elapsedRealtime() >= deadlineMs) break
                ext.seekTo(targetTsUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val syncPts = ext.sampleTime
                if (syncPts < 0L || syncPts == lastSampledSyncPts) continue
                lastSampledSyncPts = syncPts

                runCatching { dec.flush() }
                var frameDecoded = false
                var fedPackets = 0
                val frameDeadlineMs = min(deadlineMs, SystemClock.elapsedRealtime() + 200L)

                while (!frameDecoded &&
                    cancelFlag?.get() != true &&
                    SystemClock.elapsedRealtime() < frameDeadlineMs &&
                    fedPackets < 12
                ) {
                    val inIdx = dec.dequeueInputBuffer(DECODE_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sz = ext.readSampleData(inBuf, 0)
                            val pts = ext.sampleTime
                            if (sz < 0) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                fedPackets = 12
                            } else {
                                val flags = if ((ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                                } else 0
                                dec.queueInputBuffer(inIdx, 0, sz, pts.coerceAtLeast(0L), flags)
                                ext.advance()
                                fedPackets++
                            }
                        }
                    }

                    val outIdx = dec.dequeueOutputBuffer(info, DECODE_TIMEOUT_US)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val outFmt = dec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                            val tr = runCatching { outFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()
                            // If the decoder silently tone-mapped PQ -> SDR for byte-buffer output,
                            // abort pre-scan so SDR white (235/255) is never misread as 10,000-nit PQ.
                            if (tr == MediaFormat.COLOR_TRANSFER_SDR_VIDEO) {
                                return null
                            }
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                            val cr = runCatching { outFmt.getInteger(MediaFormat.KEY_COLOR_RANGE) }.getOrNull()
                            if (cr == MediaFormat.COLOR_RANGE_FULL) isFullRange = true
                            else if (cr == MediaFormat.COLOR_RANGE_LIMITED) isFullRange = false
                        }
                    } else if (outIdx >= 0) {
                        if (info.size > 0) {
                            val img = runCatching { dec.getOutputImage(outIdx) }.getOrNull()
                            if (img != null) {
                                try {
                                    totalSamples += accumulateImageLumaHistogram(img, histogram)
                                } finally {
                                    runCatching { img.close() }
                                }
                                frameDecoded = true
                            }
                        }
                        dec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }

            return computePercentilePeakNitsFromHistogram(
                histogram = histogram,
                totalSamples = totalSamples,
                percentile = 0.995,
                isFullRange = isFullRange
            )
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor?.release() }
            runCatching { pfd?.close() }
        }
    }

    private fun accumulateImageLumaHistogram(image: android.media.Image, histogram: IntArray): Long {
        val planes = image.planes
        if (planes.isEmpty()) return 0L
        val yPlane = planes[0]
        val buf = yPlane.buffer ?: return 0L
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride.coerceAtLeast(1)
        val w = image.width.coerceAtLeast(1)
        val h = image.height.coerceAtLeast(1)
        val stepX = max(4, w / 120)
        val stepY = max(4, h / 68)
        val isP010 = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && image.format == IMAGE_FORMAT_YCBCR_P010) ||
            (pixelStride >= 2 && image.format != ImageFormat.YUV_420_888)
        // On Android 12+ (API 31+), byte-buffer decoders that downgrade 10-bit PQ to 8-bit YUV_420_888
        // frequently tone-map to SDR; ignore non-P010 frames so peakNits is never poisoned to 4000 nits.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !isP010) {
            return 0L
        }
        val limit = buf.limit()
        var samples = 0L

        var y = 0
        while (y < h) {
            val rowOff = y * rowStride
            var x = 0
            while (x < w) {
                val off = rowOff + x * pixelStride
                if (isP010) {
                    if (off + 1 < limit) {
                        val lo = buf.get(off).toInt() and 0xFF
                        val hi = buf.get(off + 1).toInt() and 0xFF
                        val raw16 = (hi shl 8) or lo
                        // P010 stores 10-bit luma in the MSB [15:6]
                        val bin10 = (raw16 ushr 6) and 0x3FF
                        histogram[bin10]++
                        samples++
                    }
                } else {
                    if (off < limit) {
                        val y8 = buf.get(off).toInt() and 0xFF
                        val bin10 = (y8 shl 2) or (y8 ushr 6)
                        histogram[bin10]++
                        samples++
                    }
                }
                x += stepX
            }
            y += stepY
        }
        return samples
    }
}
