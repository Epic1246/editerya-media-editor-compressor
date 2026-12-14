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
        if (colorStandard == COLOR_STANDARD_BT2020) {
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

    private fun readIntOrNull(format: MediaFormat, key: String): Int? =
        if (format.containsKey(key)) runCatching { format.getInteger(key) }.getOrNull() else null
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
    PASSTHROUGH_10BIT_HDR(0),
    HDR_PQ_TO_SDR_BT709(1),
    HDR_HLG_TO_SDR_BT709(2),
    WIDE_GAMUT_BT2020_SDR_TO_BT709(3),
    TENBIT_SDR_DITHER(4)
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
    val vbrFallbackBitrateBps: Int = videoBitrateBps,
    val sourceIsHdr: Boolean = false,
    val sourceIs10Bit: Boolean = false,
    val sourceIsWideGamutSdr: Boolean = false,
    val sourceIsHlg: Boolean = false,
    val sourceColorRangeFull: Boolean = false,
    val hdrPeakNits: Double = HdrSdrColorScience.DEFAULT_HDR_PEAK_NITS,
    val preEncodedAudioFile: File? = null,
    val preEncodedSharedBaselineUs: Long? = null,
    val iFrameIntervalSec: Int = 2
)

/**
 * Direct native Android MediaExtractor -> MediaCodec HW Decoder -> OpenGL ES 2.0/3.0 Surface ->
 * MediaCodec HW Encoder -> MediaMuxer hardware transcoder.
 *
 * Mirrors the exact minimal MediaFormat architecture used by standalone Android MediaCodec
 * compressors while supporting:
 * - True 10-bit HEVC Main10 / Main10HDR10 encoding via EGL ES 3.0 RGBA1010102 + COLOR_Format32bitABGR2101010
 * - Studio ITU-R BT.2390-9 OpenGL ES 3.0 HDR->SDR + BT.2020->BT.709 tone-mapping & triangular dithering
 * - Audio-First AAC pre-transcoding & verification (failing fast at 0% if source audio is unreadable)
 * - Strict monotonic PTS sanitization for FFmpeg lossless-cut clips
 * - Verified trimmed audio sync (`SEEK_TO_PREVIOUS_SYNC` + written audio sample verification)
 */
internal object DirectMediaCodecTranscoder {

    private const val TIMEOUT_US = 10_000L
    private const val EGL_RECORDABLE_ANDROID = 0x3142
    private const val EGL_OPENGL_ES3_BIT = 0x0040
    private const val EGL_GL_COLORSPACE_KHR = 0x309D
    private const val EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340
    private const val EGL_GL_COLORSPACE_BT2020_HLG_EXT = 0x3540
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
        cancelFlag: AtomicBoolean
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
            // - 10-bit HEVC on HDR requires Android 13+ RGBA1010102 surface (else hand off to Media3 HDR).
            // - 8-bit SDR from 10-bit HDR (PQ/HLG) or wide-gamut BT.2020 SDR runs directly through our
            //   own Studio ITU-R BT.2390-9 OpenGL ES 3.0 shader (bypassing both OEM decoder tone-map
            //   no-ops AND Media3's dim sdrMax=500 / green-channel-.y shader bugs!).
            val inColorTransfer = if (inVideoFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                runCatching { inVideoFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()
            } else null
            val inColorRange = if (inVideoFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                runCatching { inVideoFormat.getInteger(MediaFormat.KEY_COLOR_RANGE) }.getOrNull()
            } else null
            val inputIsHdr = DirectTranscodeMath.isMediaFormatHdr(inVideoFormat) || request.sourceIsHdr
            val inputIsHlg = inColorTransfer == MediaFormat.COLOR_TRANSFER_HLG || request.sourceIsHlg
            val inputRangeFull = inColorRange == MediaFormat.COLOR_RANGE_FULL || request.sourceColorRangeFull
            val wants10BitHevc = request.wants10BitHevc &&
                request.videoMime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
            val canUse10BitSurface = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                request.supportsAbgr2101010

            if (wants10BitHevc && inputIsHdr && !canUse10BitSurface) {
                return Media3TurboResult(
                    success = false,
                    isUnsupportedFormat = false,
                    errorCodeName = ERROR_HDR_NEEDS_OPENGL,
                    errorDetail = "10-bit HDR source requires 10-bit surface / Media3 OpenGL HDR pipeline",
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
            val encW = makeEven(rawEncW.coerceAtLeast(16))
            val encH = makeEven(rawEncH.coerceAtLeast(16))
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

            // 3. Configure hardware video encoder (10-bit HEVC Main10/HDR10 or explicit BT.709 8-bit SDR)
            val (encoder, used10BitSurface) = createAndConfigureVideoEncoder(
                videoMime = request.videoMime,
                preferredCodecName = if (wants10BitHevc) (request.hdrEncoderName ?: request.preferredEncoderName) else request.preferredEncoderName,
                width = encW,
                height = encH,
                bitrateBps = request.videoBitrateBps,
                fps = safeFps,
                useCbr = request.useCbr,
                wants10BitHevc = wants10BitHevc,
                allow10BitSurface = canUse10BitSurface,
                sourceFormat = inVideoFormat,
                inputIsHdr = inputIsHdr,
                sourceIs10Bit = request.sourceIs10Bit,
                sourceIsWideGamutSdr = request.sourceIsWideGamutSdr,
                highestAvcHighLevel = request.highestAvcHighLevel,
                highestHevcMainLevel = request.highestHevcMainLevel,
                vbrFallbackBitrateBps = request.vbrFallbackBitrateBps,
                iFrameIntervalSec = request.iFrameIntervalSec
            )
            videoEncoder = encoder

            val needsEs3Context = used10BitSurface || shaderColorMode != DirectShaderColorMode.PASSTHROUGH_8BIT
            val encoderSurface = encoder.createInputSurface()
            val inSurf = CodecInputSurface(
                surface = encoderSurface,
                use10BitEgl = used10BitSurface,
                useEs3Context = needsEs3Context,
                colorTransfer = if (used10BitSurface) inColorTransfer else null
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
            // On tight low-bitrate target-size encodes (<2.5 Mbps), suppressing 1-LSB spatial dither
            // prevents wasting hardware encoder bits on high-frequency random noise; CRF / high-bitrate
            // encodes keep full IGN anti-banding dithering.
            val ditherStrength = if (request.videoBitrateBps >= 2_500_000) 1.0f else 0.0f
            val outSurf = CodecOutputSurface(
                width = encW,
                height = encH,
                sourceCodedWidth = srcCodedW,
                sourceCodedHeight = srcCodedH,
                use10BitEgl = used10BitSurface,
                shaderColorMode = shaderColorMode,
                isFullColorRange = inputRangeFull,
                hdrPeakNits = request.hdrPeakNits.toFloat(),
                ditherStrength = ditherStrength
            )
            outputSurface = outSurf

            // Clear KEY_ROTATION on decoder input format so SurfaceTexture does NOT auto-rotate
            // decoded frames into the raw coded encW x encH surface before MediaMuxer applies
            // setOrientationHint(rotation) (which otherwise causes double-rotation on portrait clips).
            if (rotation != 0) {
                runCatching { inVideoFormat.setInteger(MediaFormat.KEY_ROTATION, 0) }
            }

            val decoder = MediaCodec.createDecoderByType(inVideoMime)
            videoDecoder = decoder
            decoder.configure(inVideoFormat, outSurf.surface, null, 0)
            decoder.start()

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
                                muxVideoTrack = outMuxer.addTrack(encoder.outputFormat)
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
                                    val safePts = DirectTranscodeMath.sanitizeMonotonicPtsUs(
                                        candidatePtsUs = encBufferInfo.presentationTimeUs,
                                        lastPtsUs = lastMuxedVideoPtsUs,
                                        minStepUs = 1_000L
                                    )
                                    encBufferInfo.presentationTimeUs = safePts
                                    outMuxer.writeSampleData(muxVideoTrack, encodedData, encBufferInfo)
                                    lastMuxedVideoPtsUs = safePts
                                    pumpAudioUpTo(safePts)

                                    val nowMs = SystemClock.elapsedRealtime()
                                    if (nowMs - lastProgressPostMs >= 220L) {
                                        lastProgressPostMs = nowMs
                                        val pct = ((safePts.toDouble() / effectiveDurUs.toDouble()) * 100.0)
                                            .roundToInt()
                                            .coerceIn(0, 99)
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
                // Feed compressed video packets to hardware decoder
                if (!inputDone) {
                    val inBufIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inBufIdx >= 0) {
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
                    }
                }

                // Drain hardware decoder -> GPU Surface -> hardware encoder
                if (!decoderDone) {
                    val decStatus = decoder.dequeueOutputBuffer(decBufferInfo, TIMEOUT_US)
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
                        // Sync exact bitstream color transfer (PQ vs HLG) and range (Limited vs Full)
                        // detected by the hardware decoder into our Studio ES 3.0 GPU tone-mapping shader.
                        val decFmt = decoder.outputFormat
                        val decTransfer = if (decFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                            runCatching { decFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()
                        } else null
                        val decRange = if (decFmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                            runCatching { decFmt.getInteger(MediaFormat.KEY_COLOR_RANGE) }.getOrNull()
                        } else null
                        outSurf.updateRuntimeColorParams(
                            colorTransfer = decTransfer,
                            colorRange = decRange
                        )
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
        highestAvcHighLevel: Int = -1,
        highestHevcMainLevel: Int = -1,
        vbrFallbackBitrateBps: Int = bitrateBps,
        iFrameIntervalSec: Int = 2
    ): Pair<MediaCodec, Boolean> {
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

        fun buildFormat(
            bitrateMode: Int?,
            profile: Int?,
            level: Int?,
            use10BitSurface: Boolean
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
                    copyColorMetadata(this, includeHdrStaticInfo = true)
                } else if (inputIsHdr || sourceIsWideGamutSdr) {
                    // Studio OpenGL ES 3.0 BT.2390 HDR->SDR / BT.2020->BT.709 outputs exact BT.709 SDR!
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                } else {
                    copyColorMetadata(this, includeHdrStaticInfo = false)
                    // Ensure 10-bit SDR -> 8-bit SDR and HD SDR outputs always carry explicit
                    // BT.709 SDR tags so players never fall back to dull BT.601 color decoding.
                    if (sourceIs10Bit || width >= 1280 || height >= 720) {
                        if (!containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                        }
                        if (!containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                        }
                        if (!containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                        }
                    }
                }
                if (bitrateMode != null) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
                }
            }

        fun openCodec(): MediaCodec = if (!preferredCodecName.isNullOrBlank()) {
            runCatching { MediaCodec.createByCodecName(preferredCodecName) }
                .getOrElse { MediaCodec.createEncoderByType(videoMime) }
        } else {
            MediaCodec.createEncoderByType(videoMime)
        }

        if (wants10BitHevc) {
            val inTransfer = if (sourceFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                runCatching { sourceFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()
            } else null
            val primaryProfile = if (inTransfer == MediaFormat.COLOR_TRANSFER_ST2084) {
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
            } else {
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            }
            val attempts = buildList<Triple<Int?, Int, Boolean>> {
                if (allow10BitSurface) {
                    if (useCbr) add(Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, primaryProfile, true))
                    add(Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, primaryProfile, true))
                    add(Triple(null, primaryProfile, true))
                    if (primaryProfile != MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) {
                        add(Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, true))
                        add(Triple(null, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, true))
                    }
                }
                // For 10-bit SDR sources (or devices accepting Main10 with standard Surface), try Main10
                if (!inputIsHdr) {
                    if (useCbr) add(Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, false))
                    add(Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, false))
                    add(Triple(null, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, false))
                }
            }
            var lastErr: Throwable? = null
            for ((bm, prof, surf10) in attempts) {
                val codec = openCodec()
                try {
                    codec.configure(buildFormat(bm, prof, null, surf10), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    return codec to surf10
                } catch (t: Throwable) {
                    lastErr = t
                    runCatching { codec.release() }
                }
            }
            throw lastErr ?: IllegalStateException("10-bit HEVC hardware encoder configuration failed")
        }

        // For 8-bit H.264, explicitly request AVCProfileHigh (CABAC + 8x8 DCT) so hardware
        // encoders never silently fall back to Baseline (CAVLC 4x4, noticeably blockier).
        // For 8-bit H.265, explicitly request HEVCProfileMain when level is known.
        val preferredProfileLevel: Pair<Int, Int>? = when {
            videoMime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) && highestAvcHighLevel > 0 ->
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh to highestAvcHighLevel
            videoMime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) && highestHevcMainLevel > 0 ->
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain to highestHevcMainLevel
            else -> null
        }

        val sdrAttempts = buildList<Triple<Int?, Int?, Int?>> {
            if (useCbr) {
                if (preferredProfileLevel != null) {
                    add(Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, preferredProfileLevel.first, preferredProfileLevel.second))
                }
                add(Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, null, null))
            }
            if (preferredProfileLevel != null) {
                add(Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel.first, preferredProfileLevel.second))
                add(Triple(null, preferredProfileLevel.first, preferredProfileLevel.second))
            }
            add(Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, null, null))
            add(Triple(null, null, null))
        }

        var lastSdrErr: Throwable? = null
        for ((bm, prof, lvl) in sdrAttempts) {
            val codec = openCodec()
            try {
                codec.configure(
                    buildFormat(bitrateMode = bm, profile = prof, level = lvl, use10BitSurface = false),
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE
                )
                return codec to false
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
     * Supports both 8-bit ES 2.0 surfaces and 10-bit ES 3.0 RGBA1010102 (+ BT.2020 PQ/HLG) surfaces.
     */
    private class CodecInputSurface(
        private val surface: Surface,
        private val use10BitEgl: Boolean = false,
        private val useEs3Context: Boolean = use10BitEgl,
        private val colorTransfer: Int? = null
    ) {
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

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
                    eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg2, surface, intArrayOf(EGL14.EGL_NONE), 0)
                    require(eglSurface != EGL14.EGL_NO_SURFACE) { "Unable to create EGL window surface" }
                } else {
                    require(eglContext != EGL14.EGL_NO_CONTEXT) { "Unable to create EGL context" }
                    val surfaceAttribs = buildWindowSurfaceAttribs(eglDisplay, use10BitEgl, colorTransfer)
                    eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, surface, surfaceAttribs, 0)
                    if (eglSurface == EGL14.EGL_NO_SURFACE && surfaceAttribs.size > 1) {
                        eglSurface = EGL14.eglCreateWindowSurface(
                            eglDisplay,
                            config,
                            surface,
                            intArrayOf(EGL14.EGL_NONE),
                            0
                        )
                    }
                    require(eglSurface != EGL14.EGL_NO_SURFACE) { "Unable to create EGL window surface" }
                }
            } catch (t: Throwable) {
                runCatching { release() }
                throw t
            }
        }

        private fun buildWindowSurfaceAttribs(
            display: EGLDisplay,
            wants10Bit: Boolean,
            transfer: Int?
        ): IntArray {
            if (!wants10Bit || transfer == null) return intArrayOf(EGL14.EGL_NONE)
            val extensions = runCatching { EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS) }.getOrNull().orEmpty()
            return when {
                transfer == MediaFormat.COLOR_TRANSFER_ST2084 &&
                    extensions.contains("EGL_EXT_gl_colorspace_bt2020_pq") ->
                    intArrayOf(EGL_GL_COLORSPACE_KHR, EGL_GL_COLORSPACE_BT2020_PQ_EXT, EGL14.EGL_NONE)
                transfer == MediaFormat.COLOR_TRANSFER_HLG &&
                    extensions.contains("EGL_EXT_gl_colorspace_bt2020_hlg") ->
                    intArrayOf(EGL_GL_COLORSPACE_KHR, EGL_GL_COLORSPACE_BT2020_HLG_EXT, EGL14.EGL_NONE)
                else -> intArrayOf(EGL14.EGL_NONE)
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
                val tenBitRecordable = intArrayOf(
                    EGL14.EGL_RED_SIZE, 10,
                    EGL14.EGL_GREEN_SIZE, 10,
                    EGL14.EGL_BLUE_SIZE, 10,
                    EGL14.EGL_ALPHA_SIZE, 2,
                    EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
                )
                if (EGL14.eglChooseConfig(display, tenBitRecordable, 0, configs, 0, configs.size, numConfigs, 0) &&
                    numConfigs[0] > 0 && configs[0] != null
                ) {
                    return configs[0]!! to 3
                }
                val tenBitPlain = intArrayOf(
                    EGL14.EGL_RED_SIZE, 10,
                    EGL14.EGL_GREEN_SIZE, 10,
                    EGL14.EGL_BLUE_SIZE, 10,
                    EGL14.EGL_ALPHA_SIZE, 2,
                    EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                    EGL14.EGL_NONE
                )
                require(
                    EGL14.eglChooseConfig(display, tenBitPlain, 0, configs, 0, configs.size, numConfigs, 0) &&
                        numConfigs[0] > 0 && configs[0] != null
                ) { "Unable to choose 10-bit RGBA1010102 EGLConfig" }
                return configs[0]!! to 3
            }
            if (wantsEs3) {
                val es3Recordable = intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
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
     * thread and Studio ITU-R BT.2390-9 HDR->SDR / BT.2020->BT.709 tone-mapping + IGN dithering.
     */
    private class CodecOutputSurface(
        width: Int,
        height: Int,
        private val sourceCodedWidth: Int = width,
        private val sourceCodedHeight: Int = height,
        use10BitEgl: Boolean = false,
        shaderColorMode: DirectShaderColorMode = DirectShaderColorMode.PASSTHROUGH_8BIT,
        isFullColorRange: Boolean = false,
        private val hdrPeakNits: Float = HdrSdrColorScience.DEFAULT_HDR_PEAK_NITS.toFloat(),
        private val ditherStrength: Float = 1.0f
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

        @Volatile
        private var activeColorModeInt: Int = shaderColorMode.glModeInt

        @Volatile
        private var activeFullRange: Boolean = isFullColorRange

        private var usesYuvSampler: Boolean = false
        private var program: Int = 0
        private var textureId: Int = 0
        private val mvpMatrixHandle: Int
        private val stMatrixHandle: Int
        private val positionHandle: Int
        private val textureHandle: Int
        private val texSamplerHandle: Int
        private val yuvMatrixHandle: Int
        private val yuvOffsetHandle: Int
        private val colorModeHandle: Int
        private val peakNitsHandle: Int
        private val downscaleStepHandle: Int
        private val ditherStrengthHandle: Int

        private val surfaceTexture: SurfaceTexture
        val surface: Surface

        init {
            var createdTexId = 0
            var createdProgram = 0
            var createdSt: SurfaceTexture? = null
            var createdSurface: Surface? = null
            try {
                val wantsStudioHdrShader = shaderColorMode == DirectShaderColorMode.HDR_PQ_TO_SDR_BT709 ||
                    shaderColorMode == DirectShaderColorMode.HDR_HLG_TO_SDR_BT709 ||
                    shaderColorMode == DirectShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709

                createdProgram = when {
                    wantsStudioHdrShader -> {
                        val glExts = runCatching { GLES20.glGetString(GLES20.GL_EXTENSIONS) }.getOrNull().orEmpty()
                        val hasYuvTarget = glExts.contains("GL_EXT_YUV_target")
                        if (hasYuvTarget) {
                            runCatching {
                                createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_STUDIO_HDR_YUV_ES3).also {
                                    usesYuvSampler = true
                                }
                            }.getOrElse {
                                usesYuvSampler = false
                                createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_STUDIO_HDR_OES_ES3)
                            }
                        } else {
                            usesYuvSampler = false
                            createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_STUDIO_HDR_OES_ES3)
                        }
                    }
                    shaderColorMode == DirectShaderColorMode.TENBIT_SDR_DITHER -> {
                        runCatching { createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_SDR_DITHER_ES3) }
                            .getOrElse { createProgram(VERTEX_SHADER, FRAGMENT_SHADER) }
                    }
                    use10BitEgl -> {
                        runCatching { createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_ES3) }
                            .getOrElse { createProgram(VERTEX_SHADER, FRAGMENT_SHADER) }
                    }
                    else -> createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
                }
                program = createdProgram
                positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
                textureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
                mvpMatrixHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")
                stMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")
                texSamplerHandle = GLES20.glGetUniformLocation(program, "sTexture")
                yuvMatrixHandle = GLES20.glGetUniformLocation(program, "uYuvToRgbMatrix")
                yuvOffsetHandle = GLES20.glGetUniformLocation(program, "uYuvOffset")
                colorModeHandle = GLES20.glGetUniformLocation(program, "uColorMode")
                peakNitsHandle = GLES20.glGetUniformLocation(program, "uPeakNits")
                downscaleStepHandle = GLES20.glGetUniformLocation(program, "uDownscaleStep")
                ditherStrengthHandle = GLES20.glGetUniformLocation(program, "uDitherStrength")

                val textures = IntArray(1)
                GLES20.glGenTextures(1, textures, 0)
                createdTexId = textures[0]
                textureId = createdTexId
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
                GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
                GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

                createdSt = SurfaceTexture(textureId).apply {
                    setDefaultBufferSize(width, height)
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

        fun updateRuntimeColorParams(colorTransfer: Int?, colorRange: Int?) {
            if (activeColorModeInt == DirectShaderColorMode.HDR_PQ_TO_SDR_BT709.glModeInt ||
                activeColorModeInt == DirectShaderColorMode.HDR_HLG_TO_SDR_BT709.glModeInt
            ) {
                if (colorTransfer == MediaFormat.COLOR_TRANSFER_HLG) {
                    activeColorModeInt = DirectShaderColorMode.HDR_HLG_TO_SDR_BT709.glModeInt
                } else if (colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084) {
                    activeColorModeInt = DirectShaderColorMode.HDR_PQ_TO_SDR_BT709.glModeInt
                }
            }
            if (colorRange == MediaFormat.COLOR_RANGE_FULL) {
                activeFullRange = true
            } else if (colorRange == MediaFormat.COLOR_RANGE_LIMITED) {
                activeFullRange = false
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
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            if (texSamplerHandle >= 0) {
                GLES20.glUniform1i(texSamplerHandle, 0)
            }

            if (usesYuvSampler && yuvMatrixHandle >= 0) {
                val matrix = if (activeFullRange) {
                    BT2020_FULL_RANGE_YUV_TO_RGB
                } else {
                    BT2020_LIMITED_RANGE_YUV_TO_RGB
                }
                GLES20.glUniformMatrix3fv(yuvMatrixHandle, 1, false, matrix, 0)
                if (yuvOffsetHandle >= 0) {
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
            if (downscaleStepHandle >= 0) {
                // Enable 4-tap bilinear box supersampling (16 source pixels/fragment) whenever
                // downscaling > 1.35x (e.g. 4K->1080p/720p, 1080p->720p) to eliminate external-OES
                // aliasing shimmer that otherwise starves hardware encoders into macroblocking.
                val needsDownscaleFilter =
                    sourceCodedWidth > (outWidth * 1.35f) || sourceCodedHeight > (outHeight * 1.35f)
                if (needsDownscaleFilter && outWidth > 0 && outHeight > 0) {
                    GLES20.glUniform2f(
                        downscaleStepHandle,
                        0.25f / outWidth.toFloat(),
                        0.25f / outHeight.toFloat()
                    )
                } else {
                    GLES20.glUniform2f(downscaleStepHandle, 0f, 0f)
                }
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
            // ITU-R BT.2020 YUV -> RGB column-major matrices (matching Media3 DefaultShaderProgram)
            private val BT2020_FULL_RANGE_YUV_TO_RGB = floatArrayOf(
                1.0000f, 1.0000f, 1.0000f,
                0.0000f, -0.1646f, 1.8814f,
                1.4746f, -0.5714f, 0.0000f
            )
            private val BT2020_LIMITED_RANGE_YUV_TO_RGB = floatArrayOf(
                1.1689f, 1.1689f, 1.1689f,
                0.0000f, -0.1881f, 2.1502f,
                1.6853f, -0.6530f, 0.0000f
            )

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
                uniform vec2 uDownscaleStep;
                void main() {
                    if (uDownscaleStep.x > 0.0) {
                        vec4 s = texture2D(sTexture, vTextureCoord + vec2(-uDownscaleStep.x, -uDownscaleStep.y))
                               + texture2D(sTexture, vTextureCoord + vec2( uDownscaleStep.x, -uDownscaleStep.y))
                               + texture2D(sTexture, vTextureCoord + vec2(-uDownscaleStep.x,  uDownscaleStep.y))
                               + texture2D(sTexture, vTextureCoord + vec2( uDownscaleStep.x,  uDownscaleStep.y));
                        gl_FragColor = s * 0.25;
                    } else {
                        gl_FragColor = texture2D(sTexture, vTextureCoord);
                    }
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
                uniform vec2 uDownscaleStep;
                out vec4 fragColor;
                void main() {
                    if (uDownscaleStep.x > 0.0) {
                        vec4 s = texture(sTexture, vTextureCoord + vec2(-uDownscaleStep.x, -uDownscaleStep.y))
                               + texture(sTexture, vTextureCoord + vec2( uDownscaleStep.x, -uDownscaleStep.y))
                               + texture(sTexture, vTextureCoord + vec2(-uDownscaleStep.x,  uDownscaleStep.y))
                               + texture(sTexture, vTextureCoord + vec2( uDownscaleStep.x,  uDownscaleStep.y));
                        fragColor = s * 0.25;
                    } else {
                        fragColor = texture(sTexture, vTextureCoord);
                    }
                }
            """.trimIndent()

            private val FRAGMENT_SHADER_SDR_DITHER_ES3 = """
                #version 300 es
                #extension GL_OES_EGL_image_external_essl3 : require
                precision highp float;
                in vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                uniform vec2 uDownscaleStep;
                uniform float uDitherStrength;
                out vec4 fragColor;
                float ign(vec2 p) {
                    vec3 magic = vec3(0.06711056, 0.00583715, 52.9829189);
                    return fract(magic.z * fract(dot(p, magic.xy)));
                }
                void main() {
                    vec4 c;
                    if (uDownscaleStep.x > 0.0) {
                        c = (texture(sTexture, vTextureCoord + vec2(-uDownscaleStep.x, -uDownscaleStep.y))
                           + texture(sTexture, vTextureCoord + vec2( uDownscaleStep.x, -uDownscaleStep.y))
                           + texture(sTexture, vTextureCoord + vec2(-uDownscaleStep.x,  uDownscaleStep.y))
                           + texture(sTexture, vTextureCoord + vec2( uDownscaleStep.x,  uDownscaleStep.y))) * 0.25;
                    } else {
                        c = texture(sTexture, vTextureCoord);
                    }
                    if (uDitherStrength > 0.01) {
                        float n1 = ign(gl_FragCoord.xy);
                        float n2 = ign(gl_FragCoord.xy + vec2(5.588238, 11.176476));
                        float d = ((n1 + n2 - 1.0) / 255.0) * uDitherStrength;
                        fragColor = vec4(clamp(c.rgb + vec3(d), 0.0, 1.0), 1.0);
                    } else {
                        fragColor = vec4(clamp(c.rgb, 0.0, 1.0), 1.0);
                    }
                }
            """.trimIndent()

            /**
             * Shared Studio ITU-R BT.2390-9 + Soft BT.2020->BT.709 Gamut Compression +
             * Stevens/Hunt Perceptual Contrast & Saturation + Exact BT.709 OETF + Bitrate-Adaptive IGN Dither
             * GLSL body (identical math to [HdrSdrColorScience]).
             */
            private const val STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS = """
                const mat3 BT2020_TO_BT709 = mat3(
                    1.6604910, -0.1245505, -0.0181508,
                   -0.5876411,  1.1328999, -0.1005789,
                   -0.0728499, -0.0083494,  1.1187297
                );
                const vec3 LUMA_2020 = vec3(0.26270021, 0.67799807, 0.05930172);
                const vec3 LUMA_709  = vec3(0.21263901, 0.71516868, 0.07219232);
                const float SDR_WHITE_NITS = 203.0;

                float pqOetfScalar(float nits) {
                    const float m1 = 2610.0 / 16384.0;
                    const float m2 = (2523.0 / 4096.0) * 128.0;
                    const float c1 = 3424.0 / 4096.0;
                    const float c2 = (2413.0 / 4096.0) * 32.0;
                    const float c3 = (2392.0 / 4096.0) * 32.0;
                    float y = clamp(nits / 10000.0, 0.0, 1.0);
                    float ym1 = pow(max(y, 0.0), m1);
                    return pow(max((c1 + c2 * ym1) / (1.0 + c3 * ym1), 0.0), m2);
                }

                float pqEotfScalar(float e) {
                    const float m1 = 2610.0 / 16384.0;
                    const float m2 = (2523.0 / 4096.0) * 128.0;
                    const float c1 = 3424.0 / 4096.0;
                    const float c2 = (2413.0 / 4096.0) * 32.0;
                    const float c3 = (2392.0 / 4096.0) * 32.0;
                    float ep = pow(clamp(e, 0.0, 1.0), 1.0 / m2);
                    float num = max(ep - c1, 0.0);
                    float den = max(c2 - c3 * ep, 1e-6);
                    return 10000.0 * pow(num / den, 1.0 / m1);
                }

                vec3 pqEotfRgbNits(vec3 pq) {
                    return vec3(pqEotfScalar(pq.r), pqEotfScalar(pq.g), pqEotfScalar(pq.b));
                }

                float hlgInvOetfScalar(float e) {
                    const float a = 0.17883277;
                    const float b = 0.28466892;
                    const float c = 0.55991073;
                    float v = clamp(e, 0.0, 1.0);
                    return (v <= 0.5) ? (v * v / 3.0) : ((exp((v - c) / a) + b) / 12.0);
                }

                vec3 hlgEotfRgbNits(vec3 hlg) {
                    vec3 s = vec3(hlgInvOetfScalar(hlg.r), hlgInvOetfScalar(hlg.g), hlgInvOetfScalar(hlg.b));
                    float ys = dot(s, LUMA_2020);
                    float gain = 1000.0 * pow(max(ys, 1e-6), 0.2);
                    return s * gain;
                }

                float bt709EotfScalar(float e) {
                    float v = clamp(e, 0.0, 1.0);
                    return (v < 0.081) ? (v / 4.5) : pow((v + 0.099) / 1.099, 1.0 / 0.45);
                }

                float bt709OetfScalar(float l) {
                    float v = clamp(l, 0.0, 1.0);
                    return (v < 0.018) ? (4.5 * v) : (1.099 * pow(v, 0.45) - 0.099);
                }

                vec3 bt709OetfRgb(vec3 lin) {
                    return vec3(bt709OetfScalar(lin.r), bt709OetfScalar(lin.g), bt709OetfScalar(lin.b));
                }

                float bt2390Normalized(float valNits, float peakNits) {
                    if (valNits <= 1e-5) return 0.0;
                    float safePeak = max(peakNits, SDR_WHITE_NITS + 50.0);
                    float maxLum = pqOetfScalar(safePeak);
                    float maxOut = pqOetfScalar(SDR_WHITE_NITS);
                    float e1 = min(1.0, pqOetfScalar(valNits) / max(maxLum, 1e-6));
                    float maxL = maxOut / max(maxLum, 1e-6);
                    float ks = 1.5 * maxL - 0.5;
                    float e2 = e1;
                    if (e1 >= ks) {
                        float t = (e1 - ks) / max(1.0 - ks, 1e-6);
                        float t2 = t * t;
                        float t3 = t2 * t;
                        e2 = (2.0 * t3 - 3.0 * t2 + 1.0) * ks
                           + (t3 - 2.0 * t2 + t) * (1.0 - ks)
                           + (-2.0 * t3 + 3.0 * t2) * maxL;
                    }
                    return clamp(pqEotfScalar(e2 * maxLum) / SDR_WHITE_NITS, 0.0, 1.0);
                }

                float ign(vec2 p) {
                    vec3 magic = vec3(0.06711056, 0.00583715, 52.9829189);
                    return fract(magic.z * fract(dot(p, magic.xy)));
                }

                vec3 applyTriangularDither(vec3 c, float strength) {
                    if (strength <= 0.01) return clamp(c, 0.0, 1.0);
                    float n1 = ign(gl_FragCoord.xy);
                    float n2 = ign(gl_FragCoord.xy + vec2(5.588238, 11.176476));
                    float d = ((n1 + n2 - 1.0) / 255.0) * strength;
                    return clamp(c + vec3(d), 0.0, 1.0);
                }

                vec3 mapStudioColorToBt709Sdr(vec3 elecRgb2020, int mode, float peakNits, float ditherStrength) {
                    if (mode == 3) {
                        // Wide-gamut BT.2020 SDR (BT.709 transfer) -> BT.709 SDR
                        vec3 lin2020 = vec3(bt709EotfScalar(elecRgb2020.r), bt709EotfScalar(elecRgb2020.g), bt709EotfScalar(elecRgb2020.b));
                        vec3 c7 = BT2020_TO_BT709 * lin2020;
                        float y7 = max(0.0, dot(c7, LUMA_709));
                        float lo = min(c7.r, min(c7.g, c7.b));
                        if (lo < 0.0 && y7 > 1e-5) {
                            float tLuma = y7 / max(y7 - lo, 1e-5);
                            float t = 0.55 * tLuma + 0.45;
                            c7 = max(vec3(0.0), vec3(y7) + (c7 - vec3(y7)) * t);
                        } else {
                            c7 = max(vec3(0.0), c7);
                        }
                        float hi = max(c7.r, max(c7.g, c7.b));
                        if (hi > 1.0) {
                            c7 /= hi;
                        }
                        return applyTriangularDither(bt709OetfRgb(c7), ditherStrength);
                    }

                    // HDR PQ (mode == 1) or HLG (mode == 2) -> Studio BT.2390-9 SDR
                    vec3 rgbNits = (mode == 2) ? hlgEotfRgbNits(elecRgb2020) : pqEotfRgbNits(elecRgb2020);
                    float m2020 = max(rgbNits.r, max(rgbNits.g, rgbNits.b));
                    if (m2020 <= 1e-5) {
                        return vec3(0.0);
                    }
                    float y2020 = dot(rgbNits, LUMA_2020);
                    float metric = 0.50 * y2020 + 0.50 * m2020;
                    float metricOut = bt2390Normalized(metric, peakNits);
                    vec3 tm = rgbNits * (metricOut / max(metric, 1e-5));

                    vec3 c7 = BT2020_TO_BT709 * tm;
                    float y7 = max(0.0, dot(c7, LUMA_709));

                    // Step 1: Soft negative-channel gamut mapping preserving vivid chroma
                    float lo = min(c7.r, min(c7.g, c7.b));
                    if (lo < 0.0 && y7 > 1e-5) {
                        float tLuma = y7 / max(y7 - lo, 1e-5);
                        float t = 0.55 * tLuma + 0.45;
                        c7 = max(vec3(0.0), vec3(y7) + (c7 - vec3(y7)) * t);
                    } else {
                        c7 = max(vec3(0.0), c7);
                    }

                    // Step 2: Hue-preserving highlight rolloff (crimson stays red, never salmon/pink)
                    float hi = max(c7.r, max(c7.g, c7.b));
                    if (hi > 1.0) {
                        float desatT = clamp((hi - 1.5) * 0.25, 0.0, 0.35);
                        vec3 sc = c7 / hi;
                        float ySc = min(1.0, dot(sc, LUMA_709));
                        c7 = mix(sc, vec3(1.0), desatT * ySc);
                    }

                    // Step 3: Stevens/Hunt perceptual contrast & saturation compensation
                    float y7c = clamp(dot(c7, LUMA_709), 0.0, 1.0);
                    if (y7c > 1e-5) {
                        float yPow = pow(y7c, 1.06);
                        float yBoost = clamp((yPow * 1.08) / (1.0 + 0.08 * yPow), 0.0, 1.0);
                        c7 *= (yBoost / y7c);
                        c7 = max(vec3(0.0), vec3(yBoost) + (c7 - vec3(yBoost)) * 1.12);
                        float hi2 = max(c7.r, max(c7.g, c7.b));
                        if (hi2 > 1.0) {
                            c7 /= hi2;
                        }
                    }

                    return applyTriangularDither(bt709OetfRgb(c7), ditherStrength);
                }
            """

            private val FRAGMENT_SHADER_STUDIO_HDR_YUV_ES3 = """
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
                uniform vec2 uDownscaleStep;
                uniform float uDitherStrength;
                out vec4 fragColor;
                $STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS
                void main() {
                    vec3 srcYuv;
                    if (uDownscaleStep.x > 0.0) {
                        srcYuv = (texture(sTexture, vTextureCoord + vec2(-uDownscaleStep.x, -uDownscaleStep.y)).xyz
                                + texture(sTexture, vTextureCoord + vec2( uDownscaleStep.x, -uDownscaleStep.y)).xyz
                                + texture(sTexture, vTextureCoord + vec2(-uDownscaleStep.x,  uDownscaleStep.y)).xyz
                                + texture(sTexture, vTextureCoord + vec2( uDownscaleStep.x,  uDownscaleStep.y)).xyz) * 0.25;
                    } else {
                        srcYuv = texture(sTexture, vTextureCoord).xyz;
                    }
                    vec3 elecRgb2020 = clamp(uYuvToRgbMatrix * (srcYuv - uYuvOffset), 0.0, 1.0);
                    vec3 sdr709 = mapStudioColorToBt709Sdr(elecRgb2020, uColorMode, uPeakNits, uDitherStrength);
                    fragColor = vec4(sdr709, 1.0);
                }
            """.trimIndent()

            private val FRAGMENT_SHADER_STUDIO_HDR_OES_ES3 = """
                #version 300 es
                #extension GL_OES_EGL_image_external_essl3 : require
                precision highp float;
                in vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                uniform int uColorMode;
                uniform float uPeakNits;
                uniform vec2 uDownscaleStep;
                uniform float uDitherStrength;
                out vec4 fragColor;
                $STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS
                void main() {
                    vec3 elecRgb2020;
                    if (uDownscaleStep.x > 0.0) {
                        vec3 s = texture(sTexture, vTextureCoord + vec2(-uDownscaleStep.x, -uDownscaleStep.y)).rgb
                               + texture(sTexture, vTextureCoord + vec2( uDownscaleStep.x, -uDownscaleStep.y)).rgb
                               + texture(sTexture, vTextureCoord + vec2(-uDownscaleStep.x,  uDownscaleStep.y)).rgb
                               + texture(sTexture, vTextureCoord + vec2( uDownscaleStep.x,  uDownscaleStep.y)).rgb;
                        elecRgb2020 = clamp(s * 0.25, 0.0, 1.0);
                    } else {
                        elecRgb2020 = clamp(texture(sTexture, vTextureCoord).rgb, 0.0, 1.0);
                    }
                    vec3 sdr709 = mapStudioColorToBt709Sdr(elecRgb2020, uColorMode, uPeakNits, uDitherStrength);
                    fragColor = vec4(sdr709, 1.0);
                }
            """.trimIndent()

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
                val fs = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
                val program = GLES20.glCreateProgram()
                GLES20.glAttachShader(program, vs)
                GLES20.glAttachShader(program, fs)
                GLES20.glLinkProgram(program)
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
}
