package com.editerya.data

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.metrics.LogSessionId
import android.net.Uri
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Effect
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.GlEffect
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Codec
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultCodec
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.EncoderSelector
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.google.common.collect.ImmutableList
import com.editerya.domain.BitDepthOption
import com.editerya.domain.FfmpegMath
import com.editerya.domain.FpsOption
import com.editerya.domain.HdrSdrColorScience
import com.editerya.domain.MediaInfo
import com.editerya.domain.ModeConfigState
import com.editerya.domain.ProcessingMode
import com.editerya.domain.ResolutionOption
import com.editerya.domain.SubtitleEmbedMode
import com.editerya.domain.TrimSubMode
import com.editerya.domain.VideoCodecOption
import com.editerya.service.CpuPerformanceBooster
import com.editerya.service.NativeCpuAffinity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

data class Media3TurboResult(
    val success: Boolean,
    val cancelled: Boolean = false,
    val isUnsupportedFormat: Boolean = false,
    val errorCodeName: String? = null,
    val errorDetail: String? = null,
    val elapsedSec: Double = 0.0,
    val outputHasAudio: Boolean? = null,
    val outputIs10Bit: Boolean? = null,
    val diagnosticTrace: String? = null
)

data class TurboBitratePlan(
    val videoBitrateBps: Int,
    val audioBitrateBps: Int,
    val effectiveDurationSec: Double,
    val useCbr: Boolean,
    val forceAudioReencode: Boolean,
    val sourceIsAac: Boolean,
    val isTargetSizeMode: Boolean,
    val resolvedDisplayDims: Pair<Int, Int>? = null,
    val stressTier: Int = 0,
    val hwRateControlMargin: Double = 0.91
)

internal data class HardwareVideoEncoderCaps(
    val codecName: String?,
    val minBitrateBps: Int,
    val maxBitrateBps: Int,
    val supportsCbr: Boolean,
    val supportsVbr: Boolean,
    val supportsAvcHighLevel52: Boolean,
    val supportsHevc10Bit: Boolean,
    val videoCapabilities: MediaCodecInfo.VideoCapabilities?,
    val hdrCodecName: String? = null,
    val supportsHdrEditing: Boolean = false,
    val supportsAbgr2101010: Boolean = false,
    val highestHevc10Level: Int = -1,
    val isMediaTekEncoder: Boolean = false,
    val highestAvcHighLevel: Int = -1,
    val highestHevcMainLevel: Int = -1,
    val maxComplexity: Int? = null
) {
    fun maxFpsForSize(width: Int, height: Int): Double? {
        val vc = videoCapabilities ?: return null
        return runCatching {
            when {
                vc.isSizeSupported(width, height) -> vc.getSupportedFrameRatesFor(width, height).upper
                vc.isSizeSupported(height, width) -> vc.getSupportedFrameRatesFor(height, width).upper
                else -> null
            }
        }.getOrNull()
    }

    fun areSizeAndRateSupported(width: Int, height: Int, fps: Double): Boolean {
        val vc = videoCapabilities ?: return true
        return runCatching {
            vc.areSizeAndRateSupported(width, height, fps) ||
                vc.areSizeAndRateSupported(height, width, fps)
        }.getOrDefault(true)
    }
}

internal data class HardwareH264QualityPlan(
    val preferredMaxBFrames: Int,
    val fallbackMaxBFrames: Int,
    val complexity: Int?,
    val qpIMin: Int?,
    val qpIMax: Int?,
    val qpPMin: Int?,
    val qpPMax: Int?,
    val qpBMin: Int?,
    val qpBMax: Int?,
    val initialQpI: Int?,
    val initialQpP: Int?,
    val initialQpB: Int?
)

internal data class HardwareAudioEncoderCaps(
    val minBitrateBps: Int,
    val maxBitrateBps: Int,
    val maxChannelCount: Int,
    val minSampleRateHz: Int,
    val maxSampleRateHz: Int
) {
    fun clampBitrateForChannels(requestedBps: Int, channelCount: Int): Int {
        val safeChannels = channelCount.coerceIn(1, maxChannelCount.coerceAtLeast(2))
        // Android's platform FDK-AAC encoder requires >= ~24 kbps/channel on multichannel (5.1)
        // streams and reliably supports up to ~160 kbps/channel (320 kbps stereo, maxBitrateBps 5.1).
        val perChannelFloor = if (safeChannels > 2) {
            maxOf(minBitrateBps, safeChannels * 24_000)
        } else {
            minBitrateBps
        }
        val perChannelCeiling = (safeChannels * 160_000).coerceAtLeast(160_000)
        val upper = minOf(maxBitrateBps, perChannelCeiling).coerceAtLeast(perChannelFloor)
        return requestedBps.coerceIn(perChannelFloor, upper)
    }

    fun clampSampleRate(sampleRateHz: Int): Int {
        if (sampleRateHz <= 0) return 48_000
        return sampleRateHz.coerceIn(minSampleRateHz, maxSampleRateHz)
    }
}

internal data class SourceTrackProbe(
    val displayDims: Pair<Int, Int>?,
    val durationSec: Double?,
    val sourceTotalBitrateBps: Int?,
    val sourceAudioBitrateBps: Int?,
    val sourceAudioMime: String?,
    val sourceAudioChannels: Int?,
    val sourceAudioSampleRate: Int?,
    val sourceVideoFps: Double?,
    val sourceIsHdr: Boolean = false,
    val sourceIsHlg: Boolean = false,
    val sourceColorRangeFull: Boolean = false,
    val sourceColorStandard: Int? = null,
    val sourceColorTransfer: Int? = null,
    val sourceColorRange: Int? = null
)

internal class ResolvedSourceColor(
    val colorStandard: Int?,
    val colorTransfer: Int?,
    val colorRange: Int?,
    val hdrStaticInfo: ByteArray?
)

private enum class EncoderAttemptMode {
    /** Fast hardware pipeline with CBR (target size) / VBR (CRF), 2s GOP, and chip-validated operatingRate. */
    OPTIMIZED_HW,
    /**
     * Minimal raw-style MediaCodec format (no operating-rate, no forced profile/level/bitrate-mode)
     * plus universal OpenGL HDR->SDR tone-mapping fallback for strict Qualcomm/Exynos/MTK HALs,
     * FFmpeg lossless-cut clips, and HDR10/HLG/Dolby Vision phone recordings.
     */
    CLEAN_MINIMAL_HW,
    /** Safe 30 FPS fallback if a 4K60 / 2.7K60 / 1080p120 stream exceeds the chip's VPU rate ceiling. */
    SAFE_FPS_FALLBACK
}

/**
 * Native Jetpack Media3 Transformer hardware-accelerated transcoding engine.
 * - Never instantiated or loaded unless the user explicitly activates "Acelem Var" (Hardware Turbo).
 * - Uses Android MediaCodec hardware decoders/encoders + Zero-Copy GPU Surface pipeline.
 * - Strictly honors user-selected settings (audio bitrate, codec, resolution, FPS) while clamping
 *   only impossible hardware encoder ceilings so videos never crash on strict OEM C2 drivers.
 * - Recalculates strict target-size bitrate using hardware CBR (when supported), real audio bitrate
 *   accounting (preventing AAC transmux size leaks), and 2s keyframe interval.
 * - Automatically falls back across 3 hardware tiers (including OpenGL HDR->SDR tone-mapping and
 *   portrait/alignment negotiation) for maximum format & device compatibility.
 */
@OptIn(UnstableApi::class)
object Media3TurboEngine {

    private const val CODEC_PRIORITY_NON_REALTIME = 1

    private val activeCancelAction = AtomicReference<(() -> Unit)?>(null)
    private val videoCapsCache = ConcurrentHashMap<String, HardwareVideoEncoderCaps>()

    @Volatile
    private var cachedAacCaps: HardwareAudioEncoderCaps? = null

    /**
     * Pure-Kotlin MediaTek SoC / hardware encoder detector (zero Regex allocations, Android ICU4C safe).
     * MediaTek hardware CBR encoders (`c2.mtk.*` / `OMX.MTK.*`) frequently degrade visual quality or
     * fail muxing in CBR mode, so MediaTek devices cleanly use hardware VBR instead.
     */
    internal fun isMediaTekHardware(
        hardware: String,
        board: String,
        manufacturer: String,
        socModel: String,
        codecName: String?
    ): Boolean {
        val hw = hardware.lowercase(Locale.US)
        val brd = board.lowercase(Locale.US)
        val mfr = manufacturer.lowercase(Locale.US)
        val soc = socModel.lowercase(Locale.US)
        val codec = codecName?.lowercase(Locale.US).orEmpty()
        if (codec.contains("mtk") || codec.contains("mediatek")) return true
        if (hw.contains("mediatek") || brd.contains("mediatek") || mfr.contains("mediatek") ||
            soc.contains("mediatek") || soc.contains("dimensity") || soc.contains("helio")
        ) {
            return true
        }
        return containsMtChipCode(hw) || containsMtChipCode(brd) || containsMtChipCode(soc)
    }

    private fun containsMtChipCode(value: String): Boolean {
        if (value.length < 6) return false
        for (i in 0..(value.length - 6)) {
            if (value[i] == 'm' && value[i + 1] == 't' &&
                value[i + 2].isDigit() && value[i + 3].isDigit() &&
                value[i + 4].isDigit() && value[i + 5].isDigit()
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Resolves the exact frame rate entering the hardware encoder after optional 30 FPS dropping.
     * Matching `KEY_FRAME_RATE` to actual delivered frames prevents hardware CBR/VBR rate controllers
     * from halving per-frame bit allocation when 60/120 FPS sources are dropped to 30 FPS.
     */
    internal fun resolveEffectiveEncoderFrameRate(
        sourceFps: Double?,
        dropTo30Fps: Boolean
    ): Float {
        val raw = sourceFps?.takeIf { it.isFinite() && it >= 1.0 }
        val effective = if (dropTo30Fps) {
            if (raw != null && raw < 30.0) raw else 30.0
        } else {
            raw ?: 30.0
        }
        return effective.coerceIn(15.0, 120.0).toFloat()
    }

    internal fun resolvePreferredSdrProfileLevel(
        videoMime: String,
        highestAvcHighLevel: Int,
        highestHevcMainLevel: Int
    ): Pair<Int, Int>? = when {
        videoMime.equals(MimeTypes.VIDEO_H264, ignoreCase = true) && highestAvcHighLevel > 0 ->
            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh to highestAvcHighLevel
        videoMime.equals(MimeTypes.VIDEO_H265, ignoreCase = true) && highestHevcMainLevel > 0 ->
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain to highestHevcMainLevel
        else -> null
    }

    /**
     * Resolves an H.264 High / HEVC Main profile paired with a resolution- and FPS-appropriate
     * spec level capped by device capabilities (never forcing e.g. AVC Level 6.2 on 1080p/4K).
     */
    internal fun resolveSafeSdrProfileLevel(
        videoMime: String,
        width: Int,
        height: Int,
        fps: Int,
        highestAvcHighLevel: Int,
        highestHevcMainLevel: Int
    ): Pair<Int, Int>? {
        val pixels = width.toLong().coerceAtLeast(16L) * height.toLong().coerceAtLeast(16L)
        return when {
            videoMime.equals(MimeTypes.VIDEO_H264, ignoreCase = true) && highestAvcHighLevel > 0 -> {
                val desiredLevel = when {
                    pixels <= 1920L * 1080L && fps <= 31 -> MediaCodecInfo.CodecProfileLevel.AVCLevel41
                    pixels <= 1920L * 1080L -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
                    pixels <= 3840L * 2160L && fps <= 31 -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
                    else -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
                }
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh to minOf(highestAvcHighLevel, desiredLevel)
            }
            videoMime.equals(MimeTypes.VIDEO_H265, ignoreCase = true) && highestHevcMainLevel > 0 -> {
                val desiredLevel = when {
                    pixels <= 1920L * 1080L && fps <= 31 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4
                    pixels <= 1920L * 1080L -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
                    pixels <= 3840L * 2160L && fps <= 31 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5
                    else -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
                }
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain to minOf(highestHevcMainLevel, desiredLevel)
            }
            else -> null
        }
    }

    /**
     * Resolves a resolution- and FPS-appropriate HEVC Main10 / Main10HDR10 spec level capped by
     * device capabilities (never forcing an oversized Level 6.2 onto 1080p/4K streams).
     */
    internal fun resolveSafeHevc10Level(
        width: Int,
        height: Int,
        fps: Int,
        highestHevc10Level: Int
    ): Int? {
        if (highestHevc10Level <= 0) return null
        val pixels = width.toLong().coerceAtLeast(16L) * height.toLong().coerceAtLeast(16L)
        val desiredLevel = when {
            pixels <= 1920L * 1080L && fps <= 31 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4
            pixels <= 1920L * 1080L -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
            pixels <= 3840L * 2160L && fps <= 31 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5
            else -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
        }
        return minOf(highestHevc10Level, desiredLevel)
    }

    /**
     * Resolves canonical Android `MediaFormat` colorimetry (`KEY_COLOR_STANDARD`,
     * `KEY_COLOR_TRANSFER`, `KEY_COLOR_RANGE`) and 25-byte CTA-861.3 `KEY_HDR_STATIC_INFO` by
     * combining runtime `MediaExtractor`/`MediaMetadataRetriever` probe values with FFprobe
     * [MediaInfo] (including first-frame probed VUI on untagged 10-bit MKV containers).
     */
    internal fun resolveSourceColorMetadata(
        media: MediaInfo,
        probe: SourceTrackProbe
    ): ResolvedSourceColor {
        val transferStr = media.colorTransfer?.lowercase(Locale.US).orEmpty()
        val primariesStr = media.colorPrimaries?.lowercase(Locale.US).orEmpty()
        val spaceStr = media.colorSpace?.lowercase(Locale.US).orEmpty()
        val rangeStr = media.colorRange?.lowercase(Locale.US).orEmpty()

        val colorStandard = probe.sourceColorStandard ?: when {
            primariesStr.contains("bt2020") || spaceStr.contains("bt2020") ->
                MediaFormat.COLOR_STANDARD_BT2020
            primariesStr.contains("bt709") || spaceStr.contains("bt709") ->
                MediaFormat.COLOR_STANDARD_BT709
            primariesStr.contains("smpte170m") || spaceStr.contains("smpte170m") ->
                MediaFormat.COLOR_STANDARD_BT601_NTSC
            primariesStr.contains("bt470bg") || spaceStr.contains("bt470bg") ->
                MediaFormat.COLOR_STANDARD_BT601_PAL
            probe.sourceIsHdr || media.needsHdrToSdrTonemap || media.isWideGamutSdr ->
                MediaFormat.COLOR_STANDARD_BT2020
            else -> MediaFormat.COLOR_STANDARD_BT709
        }

        val colorTransfer = probe.sourceColorTransfer ?: when {
            probe.sourceIsHlg || transferStr.contains("arib-std-b67") || transferStr.contains("hlg") ->
                MediaFormat.COLOR_TRANSFER_HLG
            transferStr.contains("smpte2084") || transferStr.contains("pq") ->
                MediaFormat.COLOR_TRANSFER_ST2084
            probe.sourceIsHdr || media.needsHdrToSdrTonemap ->
                MediaFormat.COLOR_TRANSFER_ST2084
            else -> MediaFormat.COLOR_TRANSFER_SDR_VIDEO
        }

        val colorRange = probe.sourceColorRange ?: when {
            rangeStr == "pc" || rangeStr == "jpeg" || rangeStr == "full" || probe.sourceColorRangeFull ->
                MediaFormat.COLOR_RANGE_FULL
            else -> MediaFormat.COLOR_RANGE_LIMITED
        }

        val hdrStaticInfo = if (colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084) {
            HdrSdrColorScience.buildHdr10StaticInfoBytes(
                hdrMasterDisplay = media.hdrMasterDisplay,
                hdrMaxCll = media.hdrMaxCll
            )
        } else {
            null
        }

        return ResolvedSourceColor(
            colorStandard = colorStandard,
            colorTransfer = colorTransfer,
            colorRange = colorRange,
            hdrStaticInfo = hdrStaticInfo
        )
    }

    /**
     * Resolves whether hardware Target-Size encoding should request `BITRATE_MODE_CBR` or
     * `BITRATE_MODE_VBR`:
     * - MediaTek encoders (`c2.mtk.*` / `OMX.MTK.*`) always use VBR.
     * - Hardware H.264 encoders (especially Qualcomm `c2.qti.avc.encoder`) run strict live/WebRTC
     *   leaky-bucket rate control in `BITRATE_MODE_CBR` without Android 12+ VBR quality floors:
     *   after an initial 3–5 s burst on high-resolution or scene-cut clips, CBR starves IDR
     *   keyframes to QP=51 (~20 KB for 4K IDRs) and locks subsequent P-frames into a permanent
     *   QP=51 macroblock spiral. H.264 therefore uses `BITRATE_MODE_VBR` whenever supported.
     * - Non-MediaTek H.265 encoders keep CBR-first (64×64 CTU / 10-bit HEVC tracks CBR cleanly).
     */
    internal fun resolveShouldUseCbr(
        codec: VideoCodecOption,
        hwCaps: HardwareVideoEncoderCaps
    ): Boolean {
        if (!hwCaps.supportsCbr || hwCaps.isMediaTekEncoder) return false
        if (codec == VideoCodecOption.H264 && hwCaps.supportsVbr) return false
        return true
    }

    /**
     * Resolves the hardware encoder keyframe interval (`KEY_I_FRAME_INTERVAL`):
     * - H.264 Target-Size uses a 5-second GOP so periodic forced IDRs do not consume 25–30% of
     *   tight 4K/1080p budgets (reclaiming bitrate for sharper IDRs and cleaner P/B frames).
     * - H.265 and all CRF/Trim modes retain a 2-second GOP.
     */
    internal fun resolveTargetGopSeconds(
        codec: VideoCodecOption,
        isTargetSizeMode: Boolean
    ): Int = if (codec == VideoCodecOption.H264 && isTargetSizeMode) 5 else 2

    /**
     * Computes hardware H.264 quality tuning parameters (B-frames, offline complexity, and a
     * fine-grained 7-tier BPP-calibrated QP window + initial QP) across every resolution, FPS,
     * and clip duration:
     * 1. Requests `KEY_MAX_B_FRAMES = 2` (fallback `1`, then `0` on API 29+ with `AVCProfileHigh`)
     *    and maximum hardware `KEY_COMPLEXITY` (`complexityRange.upper`).
     * 2. On Target-Size H.264 encodes (API 31+ standard `KEY_VIDEO_QP_*` + runtime-checked
     *    Qualcomm `vendor.qti-ext-enc-qp-range.*` / `initial-qp.*`), selects one of **7 BPP tiers**:
     *    - Tiers 1–3 (`bpp >= 0.028`, high/normal budget): low `qpMin` (`16..24`) for maximum crispness
     *      and tight `qpMax` (`36..42`) to block any sudden quality dip.
     *    - Tiers 4–6 (`0.0085 <= bpp < 0.028`, tight 1080p/4K targets such as 24s 4K → 10 MB):
     *      progressively raises `qpMin` (`28..35`) and `initialQp` (`31..38`) so easy scenes and the
     *      opening 2 seconds never burn excess reservoir bits, redirecting budget to cap high-motion
     *      P-frames cleanly at `qpPMax = 43..44` and IDRs at `qpIMax = 39..40` without target-MB overflow.
     *    - Tier 7 (`bpp < 0.0085`, very long videos into small MB targets): keeps `qpPMax/BMax = 51`
     *      (uncapped H.264 ceiling) so long clips NEVER overshoot target MB, while still preventing
     *      `t=0..2s` blowout (`qpIMin=34, qpPMin=36`) and `QP=51` IDR mosaic collapse (`qpIMax=45`).
     * Returns `null` for non-H.264 codecs (leaving H.265 completely untouched).
     */
    internal fun computeH264QualityPlan(
        videoMime: String,
        width: Int,
        height: Int,
        fps: Int,
        videoBitrateBps: Int,
        isTargetSizeMode: Boolean,
        maxComplexity: Int?,
        isTwoPassAbrControlled: Boolean = false
    ): HardwareH264QualityPlan? {
        if (!videoMime.equals(MimeTypes.VIDEO_H264, ignoreCase = true)) return null
        if (!isTargetSizeMode) {
            return HardwareH264QualityPlan(
                preferredMaxBFrames = 2,
                fallbackMaxBFrames = 1,
                complexity = maxComplexity,
                qpIMin = null,
                qpIMax = null,
                qpPMin = null,
                qpPMax = null,
                qpBMin = null,
                qpBMax = null,
                initialQpI = null,
                initialQpP = null,
                initialQpB = null
            )
        }
        val pixelsPerSec = width.toDouble().coerceAtLeast(16.0) *
            height.toDouble().coerceAtLeast(16.0) *
            fps.toDouble().coerceIn(15.0, 120.0)
        val bpp = videoBitrateBps.toDouble().coerceAtLeast(64_000.0) / pixelsPerSec
        val basePlan = when {
            // Tier 1: Abundant BPP (e.g. short clips, 720p30 >= 2.2 Mbps, 1080p30 >= 5.0 Mbps)
            bpp >= 0.080 -> HardwareH264QualityPlan(
                preferredMaxBFrames = 2,
                fallbackMaxBFrames = 1,
                complexity = maxComplexity,
                qpIMin = 16,
                qpIMax = 32,
                qpPMin = 18,
                qpPMax = 36,
                qpBMin = 20,
                qpBMax = 38,
                initialQpI = 22,
                initialQpP = 24,
                initialQpB = 26
            )
            // Tier 2: High BPP (e.g. 720p30 1.2–2.2 Mbps, 1080p30 2.8–5.0 Mbps, 4K30 11–20 Mbps)
            bpp >= 0.045 -> HardwareH264QualityPlan(
                preferredMaxBFrames = 2,
                fallbackMaxBFrames = 1,
                complexity = maxComplexity,
                qpIMin = 19,
                qpIMax = 35,
                qpPMin = 21,
                qpPMax = 40,
                qpBMin = 23,
                qpBMax = 42,
                initialQpI = 25,
                initialQpP = 27,
                initialQpB = 29
            )
            // Tier 3: Healthy Target-Size BPP (e.g. 1080p30 1.7–2.8 Mbps, 4K30 7–11 Mbps)
            bpp >= 0.028 -> HardwareH264QualityPlan(
                preferredMaxBFrames = 2,
                fallbackMaxBFrames = 1,
                complexity = maxComplexity,
                qpIMin = 22,
                qpIMax = 37,
                qpPMin = 24,
                qpPMax = 42,
                qpBMin = 26,
                qpBMax = 44,
                initialQpI = 28,
                initialQpP = 30,
                initialQpB = 32
            )
            // Tier 4: Moderate-Tight BPP (e.g. 60s 1080p30 -> 10 MB, 4K30 4.5–7 Mbps)
            bpp >= 0.018 -> HardwareH264QualityPlan(
                preferredMaxBFrames = 2,
                fallbackMaxBFrames = 1,
                complexity = maxComplexity,
                qpIMin = 26,
                qpIMax = 42,
                qpPMin = 28,
                qpPMax = 47,
                qpBMin = 30,
                qpBMax = 49,
                initialQpI = 31,
                initialQpP = 33,
                initialQpB = 35
            )
            // Tier 5: Tight BPP (e.g. 1080p30 750k–1.1M, 1080p60 1.5–2.2M, 4K30 3.0–4.5M)
            bpp >= 0.012 -> HardwareH264QualityPlan(
                preferredMaxBFrames = 2,
                fallbackMaxBFrames = 1,
                complexity = maxComplexity,
                qpIMin = 30,
                qpIMax = 44,
                qpPMin = 32,
                qpPMax = 49,
                qpBMin = 34,
                qpBMax = 51,
                initialQpI = 34,
                initialQpP = 36,
                initialQpB = 38
            )
            // Tier 6: Ultra-Tight BPP (e.g. 24s 4K30 -> 10 MB @ ~2.5 Mbps, 2m 1080p30 -> 10 MB)
            // Keeps qpPMin=35 & initialQp=36/38/40 so opening/easy scenes never burn the VBV
            // reservoir, while allowing qpPMax=50 so closed-loop 2-Pass ABR can always brake hard
            // motion scenes without overshooting target MB.
            bpp >= 0.0085 -> HardwareH264QualityPlan(
                preferredMaxBFrames = 2,
                fallbackMaxBFrames = 1,
                complexity = maxComplexity,
                qpIMin = 33,
                qpIMax = 44,
                qpPMin = 35,
                qpPMax = 50,
                qpBMin = 37,
                qpBMax = 51,
                initialQpI = 36,
                initialQpP = 38,
                initialQpB = 40
            )
            // Tier 7: Extreme Long-Video Starvation (< 0.0085 bpp, e.g. 2–10 min 4K/1080p -> 10–20 MB)
            // Keeps qpPMax/BMax uncapped at 51 so long clips NEVER overshoot target MB, while still
            // preventing opening reservoir blowout (qpMin 34/36) and QP=51 IDR collapse (qpIMax=46).
            else -> HardwareH264QualityPlan(
                preferredMaxBFrames = 2,
                fallbackMaxBFrames = 1,
                complexity = maxComplexity,
                qpIMin = 34,
                qpIMax = 46,
                qpPMin = 36,
                qpPMax = 51,
                qpBMin = 38,
                qpBMax = 51,
                initialQpI = 38,
                initialQpP = 40,
                initialQpB = 42
            )
        }
        // When closed-loop 2-Pass ABR actively regulates bitrate per scene, relax tight-tier
        // qpMin floors by 4 steps (Tiers 4-7) so complex/key scenes can use their allocated bits
        // for crisp detail instead of being artificially capped by 1-pass blind VBR floors.
        if (!isTwoPassAbrControlled || bpp >= 0.028) return basePlan
        return basePlan.copy(
            qpIMin = basePlan.qpIMin?.let { (it - 4).coerceAtLeast(18) },
            qpPMin = basePlan.qpPMin?.let { (it - 4).coerceAtLeast(20) },
            qpBMin = basePlan.qpBMin?.let { (it - 4).coerceAtLeast(22) }
        )
    }

    /**
     * Applies [HardwareH264QualityPlan] safely to a hardware H.264 [MediaFormat], gating API 29+
     * (`KEY_MAX_B_FRAMES`), API 31+ (`KEY_VIDEO_QP_*`), and Qualcomm vendor extensions strictly by
     * OS level and runtime `supportedVendorParameters`.
     */
    internal fun applyH264QualityToMediaFormat(
        format: MediaFormat,
        plan: HardwareH264QualityPlan?,
        requestedBFrames: Int,
        includeComplexityAndQp: Boolean,
        supportedVendorParams: Set<String> = emptySet(),
        includeComplexity: Boolean = includeComplexityAndQp
    ) {
        if (plan == null) return
        if (requestedBFrames > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, requestedBFrames)
        }
        if (!includeComplexityAndQp) return
        if (includeComplexity) {
            plan.complexity?.let { comp ->
                format.setInteger(MediaFormat.KEY_COMPLEXITY, comp)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            plan.qpIMin?.let { format.setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, it) }
            plan.qpIMax?.let { format.setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, it) }
            plan.qpPMin?.let { format.setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, it) }
            plan.qpPMax?.let { format.setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, it) }
            if (requestedBFrames > 0) {
                plan.qpBMin?.let { format.setInteger(MediaFormat.KEY_VIDEO_QP_B_MIN, it) }
                plan.qpBMax?.let { format.setInteger(MediaFormat.KEY_VIDEO_QP_B_MAX, it) }
            }

            val supportsQtiQpRange = supportedVendorParams.any {
                it.startsWith("vendor.qti-ext-enc-qp-range", ignoreCase = true)
            }
            if (supportsQtiQpRange) {
                plan.qpIMin?.let { format.setInteger("vendor.qti-ext-enc-qp-range.qp-i-min", it) }
                plan.qpIMax?.let { format.setInteger("vendor.qti-ext-enc-qp-range.qp-i-max", it) }
                plan.qpPMin?.let { format.setInteger("vendor.qti-ext-enc-qp-range.qp-p-min", it) }
                plan.qpPMax?.let { format.setInteger("vendor.qti-ext-enc-qp-range.qp-p-max", it) }
                if (requestedBFrames > 0) {
                    plan.qpBMin?.let { format.setInteger("vendor.qti-ext-enc-qp-range.qp-b-min", it) }
                    plan.qpBMax?.let { format.setInteger("vendor.qti-ext-enc-qp-range.qp-b-max", it) }
                }
            }
            val supportsQtiInitQp = supportedVendorParams.any {
                it.startsWith("vendor.qti-ext-enc-initial-qp", ignoreCase = true)
            }
            if (supportsQtiInitQp && plan.initialQpI != null && plan.initialQpP != null) {
                format.setInteger("vendor.qti-ext-enc-initial-qp.qp-i-enable", 1)
                format.setInteger("vendor.qti-ext-enc-initial-qp.qp-p-enable", 1)
                format.setInteger("vendor.qti-ext-enc-initial-qp.qp-i", plan.initialQpI)
                format.setInteger("vendor.qti-ext-enc-initial-qp.qp-p", plan.initialQpP)
                if (requestedBFrames > 0 && plan.initialQpB != null) {
                    format.setInteger("vendor.qti-ext-enc-initial-qp.qp-b-enable", 1)
                    format.setInteger("vendor.qti-ext-enc-initial-qp.qp-b", plan.initialQpB)
                }
            }
        }
    }

    internal fun computeVbrFallbackBitrateBps(plan: TurboBitratePlan): Int {
        if (!plan.isTargetSizeMode || !plan.useCbr) return plan.videoBitrateBps
        val vbrFactor = if (plan.stressTier >= 3) 0.90 else 0.92
        return (plan.videoBitrateBps * vbrFactor).roundToInt().coerceAtLeast(64_000)
    }

    /**
     * Re-computes the Target-Size video bitrate using the EXACT measured byte size of the
     * Audio-First pre-transcoded `.m4a` file already on disk, eliminating audio VBR guesswork.
     */
    internal fun adjustPlanForMeasuredAudioBytes(
        plan: TurboBitratePlan,
        targetMb: Double?,
        measuredAudioBytes: Long,
        hwCaps: HardwareVideoEncoderCaps,
        config: ModeConfigState
    ): TurboBitratePlan {
        if (!plan.isTargetSizeMode || targetMb == null || targetMb <= 0.0 || measuredAudioBytes <= 0L) {
            return plan
        }
        val dur = plan.effectiveDurationSec.coerceAtLeast(0.5)
        val strictTargetBytes = targetMb * 1_000_000.0
        val muxOverheadBytes = strictTargetBytes * 0.022 + 80_000.0
        val baseAvailableVideoBytes = (strictTargetBytes - muxOverheadBytes - measuredAudioBytes.toDouble())
            .coerceAtLeast(dur * 8_000.0)
        val availableVideoBytes = if (plan.stressTier >= 6) {
            baseAvailableVideoBytes
        } else {
            baseAvailableVideoBytes.coerceAtLeast(dur * 12_500.0)
        }
        val margin = plan.hwRateControlMargin.coerceIn(0.68, 0.92)
        val rawVideoBps = ((availableVideoBytes * margin * 8.0) / dur).roundToInt()
        val codecHardCeiling = if (config.codec == VideoCodecOption.H264) 28_000_000 else 34_000_000
        val hwCeiling = minOf(hwCaps.maxBitrateBps, codecHardCeiling).coerceAtLeast(2_000_000)
        val minVideoFloorBps = if (plan.stressTier >= 6) 64_000 else 100_000
        val maxUpper = minOf(hwCeiling, (plan.videoBitrateBps * 1.15).roundToInt().coerceAtLeast(plan.videoBitrateBps))
        val clampedVideoBps = rawVideoBps.coerceIn(
            maxOf(minVideoFloorBps, hwCaps.minBitrateBps),
            maxUpper.coerceAtLeast(maxOf(minVideoFloorBps, hwCaps.minBitrateBps))
        )
        val measuredAudioBps = ((measuredAudioBytes * 8.0) / dur).roundToInt().coerceAtLeast(16_000)
        return plan.copy(
            videoBitrateBps = clampedVideoBps,
            audioBitrateBps = measuredAudioBps
        )
    }

    /**
     * Self-calibrating 1-shot overshoot helper retained for diagnostics/testing.
     */
    internal fun computeOvershootCorrectedVideoBitrateBps(
        actualFileBytes: Long,
        targetMb: Double,
        currentVideoBitrateBps: Int,
        effectiveDurationSec: Double,
        estimatedAudioBytes: Long,
        minBitrateBps: Int = 48_000
    ): Int? {
        if (targetMb <= 0.0 || actualFileBytes <= 0L || currentVideoBitrateBps <= 0) return null
        val maxAllowedBytes = (targetMb * 1_000_000.0).toLong()
        if (actualFileBytes <= maxAllowedBytes) return null

        val dur = effectiveDurationSec.coerceAtLeast(0.5)
        val strictTargetBytes = targetMb * 1_000_000.0
        val muxOverheadBytes = strictTargetBytes * 0.022 + 80_000.0
        val safeAudioBytes = estimatedAudioBytes.coerceAtLeast(0L).toDouble()
        val allowedVideoBytes = (strictTargetBytes - muxOverheadBytes - safeAudioBytes)
            .coerceAtLeast(dur * 6_000.0)
        val actualVideoBytes = (actualFileBytes.toDouble() - muxOverheadBytes - safeAudioBytes)
            .coerceAtLeast(allowedVideoBytes * 1.02)

        val calibratedRatio = ((allowedVideoBytes / actualVideoBytes) * 0.94).coerceIn(0.40, 0.94)
        val floorBps = maxOf(48_000, minBitrateBps)
        val upperBps = (currentVideoBitrateBps * 0.96).roundToInt().coerceAtLeast(floorBps)
        return (currentVideoBitrateBps * calibratedRatio).roundToInt().coerceIn(floorBps, upperBps)
    }

    fun cancelActive() {
        val action = activeCancelAction.getAndSet(null) ?: return
        runCatching { action() }
    }

    fun isTargetSizeMode(mode: ProcessingMode): Boolean =
        mode == ProcessingMode.DISCORD_20MB ||
            mode == ProcessingMode.WHATSAPP_100MB ||
            mode == ProcessingMode.GMAIL_25MB ||
            mode == ProcessingMode.CUSTOM_SIZE

    fun resolveTargetMb(config: ModeConfigState): Double? = when (config.mode) {
        ProcessingMode.DISCORD_20MB -> 20.0
        ProcessingMode.WHATSAPP_100MB -> 100.0
        ProcessingMode.GMAIL_25MB -> 25.0
        ProcessingMode.CUSTOM_SIZE -> FfmpegMath.parsePositiveDouble(config.targetMbInput) ?: 10.0
        else -> null
    }

    /**
     * Zero-IPC synchronous bitrate estimate safe to call on the Main Thread during the slide
     * transition before `transcode()` resolves exact hardware capabilities on Dispatchers.IO.
     */
    fun estimateInitialVideoBitrateBps(media: MediaInfo, config: ModeConfigState): Int {
        val videoMime = when (config.codec) {
            VideoCodecOption.H264 -> MimeTypes.VIDEO_H264
            VideoCodecOption.H265 -> MimeTypes.VIDEO_H265
        }
        val cachedVideoCaps = videoCapsCache[videoMime] ?: HardwareVideoEncoderCaps(
            codecName = null,
            minBitrateBps = 100_000,
            maxBitrateBps = 32_000_000,
            supportsCbr = true,
            supportsVbr = true,
            supportsAvcHighLevel52 = false,
            supportsHevc10Bit = false,
            videoCapabilities = null
        )
        val cachedAudio = cachedAacCaps ?: defaultAacCaps()
        val fallbackProbe = SourceTrackProbe(
            displayDims = if (media.width != null && media.height != null) media.width to media.height else null,
            durationSec = media.durationSec,
            sourceTotalBitrateBps = if (media.sizeBytes > 0L && media.durationSec != null && media.durationSec > 0.5) {
                ((media.sizeBytes * 8.0) / media.durationSec).roundToInt()
            } else null,
            sourceAudioBitrateBps = media.audioBitrateKbps?.times(1000),
            sourceAudioMime = null,
            sourceAudioChannels = media.audioChannels ?: 2,
            sourceAudioSampleRate = 48_000,
            sourceVideoFps = media.fps
        )
        return computeTurboBitratePlan(media, config, fallbackProbe, cachedVideoCaps, cachedAudio).videoBitrateBps
    }

    /**
     * Dedicated Turbo bitrate recalculation ensuring target-size outputs stay strictly under the
     * requested MB limit (e.g. < 10 MB, < 20 MB, < 25 MB, < 100 MB) in a single hardware pass:
     * uses hardware CBR on non-MediaTek chips (accurate single-pass rate control with ~96% usable
     * budget) and clean hardware VBR on MediaTek / non-CBR chips.
     */
    internal fun computeTurboBitratePlan(
        media: MediaInfo,
        config: ModeConfigState,
        probe: SourceTrackProbe,
        hwCaps: HardwareVideoEncoderCaps,
        aacCaps: HardwareAudioEncoderCaps
    ): TurboBitratePlan {
        val baseDuration = probe.durationSec
            ?: media.durationSec
            ?: FfmpegMath.parsePositiveDouble(config.manualDurationInput)
            ?: 1.0

        val effectiveDurationSec = if (config.mode == ProcessingMode.TRIM_VIDEO) {
            FfmpegMath.resolveTrimRange(config, baseDuration).third?.takeIf { it > 0.1 } ?: baseDuration
        } else {
            baseDuration
        }.coerceAtLeast(0.5)

        val targetMb = resolveTargetMb(config)
        val isTargetMode = targetMb != null

        val sourceIsAac = probe.sourceAudioMime.equals(MimeTypes.AUDIO_AAC, ignoreCase = true) ||
            media.audioCodec?.lowercase(Locale.US)?.contains("aac") == true
        val channels = probe.sourceAudioChannels?.coerceAtLeast(1) ?: 2

        if (isTargetMode && targetMb != null) {
            val rawReqAudioKbps = FfmpegMath.resolveEffectiveTargetSizeAudioBitrateKbps(media, config, targetMb)
            val safeReqAudioBps = if (!media.hasAudio) {
                0
            } else {
                aacCaps.clampBitrateForChannels(rawReqAudioKbps * 1000, channels)
            }

            // Copy AAC directly when source AAC is already at or near the user's requested bitrate
            // (+20 kbps tolerance absorbs native FFmpeg AAC VBR variance after "Audio Convert Only").
            val canPassThroughAac = media.hasAudio &&
                sourceIsAac &&
                probe.sourceAudioBitrateBps != null &&
                probe.sourceAudioBitrateBps in 16_000..(safeReqAudioBps + 20_000)

            val forceAudioReencode = media.hasAudio && !canPassThroughAac
            val effectiveAudioBps = when {
                !media.hasAudio -> 0
                canPassThroughAac -> probe.sourceAudioBitrateBps!!
                else -> safeReqAudioBps
            }

            // Strict decimal MB target (10 MB = 10,000,000 bytes, 20 MB = 20,000,000 bytes) with
            // conservative MP4 mux overhead (2.2% + 80 KB) and single-pass anti-overshoot budget.
            val strictTargetBytes = targetMb * 1_000_000.0
            val muxOverheadBytes = strictTargetBytes * 0.022 + 80_000.0

            // Evaluate 10-tier bitrate stress against actual encoded resolution & FPS.
            val (outW, outH) = if (probe.displayDims != null) {
                resolveTargetDimensionsForDisplay(probe.displayDims.first, probe.displayDims.second, config)
            } else {
                resolveTargetDimensions(media, config)
            }
            val rawSrcFps = (probe.sourceVideoFps ?: media.fps ?: 30.0).coerceIn(15.0, 120.0)
            val effFps = if (config.fps == FpsOption.FPS_30) minOf(rawSrcFps, 30.0) else rawSrcFps
            val baseEstimatedKbps = FfmpegMath.calculateTwoPassVideoBitrateKbps(
                targetMb = targetMb,
                durationSec = effectiveDurationSec,
                audioBitrateKbps = (effectiveAudioBps / 1000).coerceAtLeast(0)
            )
            val stress = FfmpegMath.assessTargetSizeBitrateStress(
                baseVideoBitrateKbps = baseEstimatedKbps,
                codec = config.codec,
                durationSec = effectiveDurationSec,
                outputWidth = outW,
                outputHeight = outH,
                outputFps = effFps
            )

            // In extreme starvation (Tiers 8–10) where audio alone chokes video below 120 kbps,
            // trim audio share so video + audio physically fits under target MB.
            val totalBudgetBps = ((strictTargetBytes - muxOverheadBytes) * 8.0 / effectiveDurationSec)
                .coerceAtLeast(0.0)
            val finalAudioBps = if (
                stress.tier >= 8 &&
                media.hasAudio &&
                effectiveAudioBps > 32_000 &&
                (totalBudgetBps - effectiveAudioBps) < 120_000.0
            ) {
                val maxAudioShareBps = (totalBudgetBps * 0.30).toInt().coerceIn(32_000, effectiveAudioBps)
                aacCaps.clampBitrateForChannels(minOf(effectiveAudioBps, maxAudioShareBps), channels)
            } else {
                effectiveAudioBps
            }
            val finalForceAudioReencode = forceAudioReencode || (media.hasAudio && finalAudioBps < effectiveAudioBps)

            // Pass-through AAC header bitrate can under-report actual VBR AAC payload by ~4–6%.
            val audioVbrCushion = if (canPassThroughAac && !finalForceAudioReencode) 1.06 else 1.0
            val audioBytes = ((finalAudioBps * audioVbrCushion) / 8.0) * effectiveDurationSec
            val baseAvailableVideoBytes = (strictTargetBytes - muxOverheadBytes - audioBytes)
                .coerceAtLeast(effectiveDurationSec * 8_000.0)
            val availableVideoBytes = if (stress.tier >= 6) {
                baseAvailableVideoBytes
            } else {
                baseAvailableVideoBytes.coerceAtLeast(effectiveDurationSec * 12_500.0)
            }

            // Hardware rate-control selection:
            // - H.264 uses single-pass hardware VBR (when supported) with B-frames, max complexity,
            //   5s GOP, and the 7-tier BPP-calibrated QP ladder so quality stays uniform without
            //   post-5s macroblock bursts. Non-MediaTek H.264 VBR uses `0.855` base margin with
            //   `0.75x` stress drop (preventing the +284 KB 10 MB overshoot observed at `0.885`
            //   when QP ceilings protect high-motion scenes), while MediaTek VBR keeps `0.855` +
            //   full stress drop.
            // - Non-MediaTek H.265 keeps CBR-first (`0.900` base margin) with in-place VBR fallback.
            val useCbr = resolveShouldUseCbr(config.codec, hwCaps)
            val isNonMtkH264Vbr = !useCbr && !hwCaps.isMediaTekEncoder && config.codec == VideoCodecOption.H264
            val baseMargin = if (useCbr) 0.900 else 0.840
            val smallTargetNotch = when {
                targetMb <= 1.0 + 1e-6 -> 0.055
                targetMb <= 2.0 + 1e-6 -> 0.040
                targetMb <= 5.0 + 1e-6 -> 0.030
                targetMb <= 10.0 + 1e-6 -> 0.025
                targetMb <= 25.0 + 1e-6 -> 0.015
                else -> 0.0
            }
            val effectiveStressDrop = when {
                useCbr -> (stress.turboExtraMarginDrop * 0.5).coerceAtMost(0.06)
                isNonMtkH264Vbr -> (stress.turboExtraMarginDrop * 0.75).coerceAtMost(0.085)
                else -> stress.turboExtraMarginDrop
            }
            val hwRateControlMargin = (baseMargin - smallTargetNotch - effectiveStressDrop)
                .coerceAtLeast(if (useCbr) 0.78 else 0.68)
            val rawVideoBps = ((availableVideoBytes * hwRateControlMargin * 8.0) / effectiveDurationSec).roundToInt()

            // Protect Qualcomm/Exynos/MTK encoders (e.g. AVC Level 5.1) from extreme bitrates on short clips
            val codecHardCeiling = if (config.codec == VideoCodecOption.H264) 28_000_000 else 34_000_000
            val hwCeiling = minOf(hwCaps.maxBitrateBps, codecHardCeiling).coerceAtLeast(2_000_000)
            val shortClipCap = probe.sourceTotalBitrateBps
                ?.takeIf { it > 400_000 }
                ?.let { maxOf((it * 1.15).roundToInt(), 16_000_000) }
                ?: hwCeiling

            val minVideoFloorBps = if (stress.tier >= 6) 64_000 else 100_000
            val finalVideoBps = rawVideoBps.coerceIn(
                maxOf(minVideoFloorBps, hwCaps.minBitrateBps),
                minOf(hwCeiling, shortClipCap)
            )

            return TurboBitratePlan(
                videoBitrateBps = finalVideoBps,
                audioBitrateBps = finalAudioBps,
                effectiveDurationSec = effectiveDurationSec,
                useCbr = useCbr,
                forceAudioReencode = finalForceAudioReencode,
                sourceIsAac = sourceIsAac,
                isTargetSizeMode = true,
                resolvedDisplayDims = probe.displayDims,
                stressTier = stress.tier,
                hwRateControlMargin = hwRateControlMargin
            )
        }

        // CRF / Exact Trim modes: crisp hardware VBR bitrate scaled to resolution, FPS, and codec
        val (outW, outH) = if (probe.displayDims != null) {
            resolveTargetDimensionsForDisplay(probe.displayDims.first, probe.displayDims.second, config)
        } else {
            resolveTargetDimensions(media, config)
        }
        val pixels = (outW.toLong() * outH.toLong()).coerceAtLeast(640L * 360L)
        val reference1080pPixels = 1920L * 1080L
        val pixelScale = (pixels.toDouble() / reference1080pPixels.toDouble()).coerceIn(0.22, 4.0)

        val effectiveFps = when {
            config.fps == FpsOption.FPS_30 -> 30.0
            probe.sourceVideoFps != null && probe.sourceVideoFps > 1.0 -> probe.sourceVideoFps.coerceIn(15.0, 120.0)
            media.fps != null && media.fps > 1.0 -> media.fps.coerceIn(15.0, 120.0)
            else -> 30.0
        }
        val fpsScale = (effectiveFps / 30.0).coerceIn(0.85, 1.75)
        val base1080p30Bps = if (config.codec == VideoCodecOption.H265) 6_000_000.0 else 8_500_000.0
        val estimated = (base1080p30Bps * pixelScale * fpsScale).roundToInt()
        val codecHardCeiling = if (config.codec == VideoCodecOption.H264) 26_000_000 else 32_000_000
        val hwCeiling = minOf(hwCaps.maxBitrateBps, codecHardCeiling).coerceAtLeast(2_000_000)

        val wantsAudioCopy = config.mode == ProcessingMode.VIDEO_ONLY_CRF ||
            config.mode == ProcessingMode.EMBED_SUBTITLES ||
            (config.mode == ProcessingMode.TRIM_VIDEO && config.trimSubMode == TrimSubMode.CRF_AUDIO_COPY)
        val defaultAb = if (config.mode == ProcessingMode.TRIM_VIDEO) 192 else 256
        val rawReqAudioBps = if (!media.hasAudio) 0 else FfmpegMath.normalizeAudioBitrate(config.audioBitrateInput, defaultAb) * 1000
        val safeReqAudioBps = if (!media.hasAudio) 0 else aacCaps.clampBitrateForChannels(rawReqAudioBps, channels)

        // If user explicitly asked for AAC re-encode (CRF + AAC) and source AAC differs noticeably,
        // honor their target audio bitrate; if it already matches closely, pass-through at 0 CPU cost.
        val sourceMatchesRequestedAac = sourceIsAac &&
            probe.sourceAudioBitrateBps != null &&
            abs(probe.sourceAudioBitrateBps - safeReqAudioBps) <= 16_000
        val forceAudioReencode = media.hasAudio && !wantsAudioCopy && !sourceMatchesRequestedAac

        return TurboBitratePlan(
            videoBitrateBps = estimated.coerceIn(maxOf(1_200_000, hwCaps.minBitrateBps), hwCeiling),
            audioBitrateBps = safeReqAudioBps,
            effectiveDurationSec = effectiveDurationSec,
            useCbr = false,
            forceAudioReencode = forceAudioReencode,
            sourceIsAac = sourceIsAac,
            isTargetSizeMode = false,
            resolvedDisplayDims = probe.displayDims
        )
    }

    /**
     * Resolves exact even output dimensions matching the app's 4-way symmetric + anamorphic SAR
     * aspect-ratio protection.
     */
    fun resolveTargetDimensions(
        media: MediaInfo,
        config: ModeConfigState,
        displayDimsOverride: Pair<Int, Int>? = null
    ): Pair<Int, Int> {
        val (srcW, srcH) = if (displayDimsOverride != null) {
            displayDimsOverride.first.coerceAtLeast(2) to displayDimsOverride.second.coerceAtLeast(2)
        } else {
            val rawW = (media.width ?: 1920).coerceAtLeast(2)
            val rawH = (media.height ?: 1080).coerceAtLeast(2)
            FfmpegMath.resolveDisplayDimensions(rawW, rawH, media.sampleAspectRatio)
        }
        return resolveTargetDimensionsForDisplay(srcW, srcH, config)
    }

    private fun resolveTargetDimensionsForDisplay(
        dispW: Int,
        dispH: Int,
        config: ModeConfigState
    ): Pair<Int, Int> {
        val supportsScaling = isTargetSizeMode(config.mode) ||
            (config.mode == ProcessingMode.TRIM_VIDEO &&
                (config.trimSubMode == TrimSubMode.CRF_AUDIO_COPY || config.trimSubMode == TrimSubMode.CRF_AUDIO_AAC))

        if (!supportsScaling || config.resolution == ResolutionOption.ORIGINAL) {
            return makeEven(dispW) to makeEven(dispH)
        }

        val targetShort = config.resolution.targetShort ?: return makeEven(dispW) to makeEven(dispH)
        val maxLong = config.resolution.maxLong ?: return makeEven(dispW) to makeEven(dispH)

        return when {
            // 1) Tall / Ultra-tall Portrait (taller than 9:16, e.g. 9:19.5, 9:20, 9:21, 1:3)
            dispH.toLong() * 9L > dispW.toLong() * 16L -> {
                if (dispH <= maxLong && dispW <= targetShort) return makeEven(dispW) to makeEven(dispH)
                val outH = makeEven(maxLong)
                val outW = makeEven((dispW.toDouble() * outH.toDouble() / dispH.toDouble()).roundToInt())
                outW to outH
            }
            // 2) Standard / Social Portrait (9:16, 2:3, 3:4, 4:5)
            dispH > dispW -> {
                if (dispW <= targetShort) return makeEven(dispW) to makeEven(dispH)
                val outW = makeEven(targetShort)
                val outH = makeEven((dispH.toDouble() * outW.toDouble() / dispW.toDouble()).roundToInt())
                outW to outH
            }
            // 3) Wide / CinemaScope / Super-Ultrawide (wider than 16:9, e.g. 18:9, 20:9, 21:9, 32:9)
            dispW.toLong() * 9L > dispH.toLong() * 16L -> {
                if (dispW <= maxLong && dispH <= targetShort) return makeEven(dispW) to makeEven(dispH)
                val outW = makeEven(maxLong)
                val outH = makeEven((dispH.toDouble() * outW.toDouble() / dispW.toDouble()).roundToInt())
                outW to outH
            }
            // 4) Standard / Classic / Square (16:9, 16:10, 3:2, 4:3, 5:4, 1:1)
            else -> {
                if (dispH <= targetShort) return makeEven(dispW) to makeEven(dispH)
                val outH = makeEven(targetShort)
                val outW = makeEven((dispW.toDouble() * outH.toDouble() / dispH.toDouble()).roundToInt())
                outW to outH
            }
        }
    }

    fun buildTurboOutputFileName(baseFileName: String): String {
        val dotIdx = baseFileName.lastIndexOf('.')
        val stem = if (dotIdx > 0) baseFileName.substring(0, dotIdx) else baseFileName
        return "${stem}_Turbo.mp4"
    }

    /**
     * Runs hardware-accelerated Media3 transcoding with automatic 3-tier hardware compatibility
     * recovery so lossless-cut clips, HDR/HLG phone videos, portrait clips, and 4K60/1080p120
     * streams succeed reliably across Qualcomm, MediaTek, and Exynos chips.
     */
    suspend fun transcode(
        context: Context,
        media: MediaInfo,
        config: ModeConfigState,
        outputFile: File,
        inputUriOverride: Uri? = null,
        onPlanResolved: (TurboBitratePlan) -> Unit = {},
        onProgress: (percent: Int, elapsedSec: Double, effectiveDurationSec: Double) -> Unit
    ): Media3TurboResult {
        val sourceUri = inputUriOverride ?: media.uri
        val videoMime = when (config.codec) {
            VideoCodecOption.H264 -> MimeTypes.VIDEO_H264
            VideoCodecOption.H265 -> MimeTypes.VIDEO_H265
        }
        val hwCaps = queryHardwareVideoEncoderCaps(videoMime)
        val aacCaps = queryAacEncoderCaps()
        val probe = probeSourceTracks(context, sourceUri, media)
        val plan = computeTurboBitratePlan(media, config, probe, hwCaps, aacCaps)
        onPlanResolved(plan)
        // Brief calm settle so the UI displays the exact calculated bitrate/specs cleanly
        // before the hardware decoder/encoder allocates DMA-BUF surfaces.
        delay(120L)

        val wants10BitHevc = config.codec == VideoCodecOption.H265 &&
            config.bitDepth == BitDepthOption.BIT_10
        if (wants10BitHevc && !hwCaps.supportsHevc10Bit) {
            return Media3TurboResult(
                success = false,
                cancelled = false,
                isUnsupportedFormat = false,
                errorCodeName = "ERROR_CODE_10BIT_NOT_PRESERVED",
                errorDetail = "Device hardware HEVC encoder does not support 10-bit Main10 encoding",
                elapsedSec = 0.0,
                outputIs10Bit = false
            )
        }

        /**
         * Pure-Android zero-JNI 10-bit HEVC verification via MediaExtractor so the isolated `:turbo`
         * process never has to load 40 MB of FFmpegKit/FFprobeKit JNI while 4K 10-bit EGL/DMA-BUF
         * buffers are still settling. Returns `null` only if the container lacks profile/color tags.
         */
        fun probeTenBitViaExtractor(file: File): Boolean? {
            if (!file.exists() || file.length() == 0L) return null
            val extractor = MediaExtractor()
            return try {
                extractor.setDataSource(file.absolutePath)
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (!mime.startsWith("video/")) continue
                    val profile = if (fmt.containsKey(MediaFormat.KEY_PROFILE)) {
                        runCatching { fmt.getInteger(MediaFormat.KEY_PROFILE) }.getOrNull()
                    } else null
                    if (mime.equals(MimeTypes.VIDEO_H265, ignoreCase = true) && profile != null) {
                        val isMain10 = profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                            profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                                profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
                        return isMain10
                    }
                    if (DirectTranscodeMath.isMediaFormatHdr(fmt)) {
                        return true
                    }
                }
                null
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { extractor.release() }
            }
        }

        suspend fun verifyTenBitSatisfied(attempt: Media3TurboResult): Media3TurboResult {
            if (!attempt.success || !wants10BitHevc) return attempt
            if (attempt.outputIs10Bit == true) {
                return attempt
            }
            val extractor10Bit = probeTenBitViaExtractor(outputFile)
            if (extractor10Bit != null) {
                return if (extractor10Bit) {
                    attempt.copy(outputIs10Bit = true)
                } else {
                    Media3TurboResult(
                        success = false,
                        cancelled = false,
                        isUnsupportedFormat = false,
                        errorCodeName = "ERROR_CODE_10BIT_NOT_PRESERVED",
                        errorDetail = "Hardware encoder silently output 8-bit instead of 10-bit HEVC",
                        elapsedSec = attempt.elapsedSec,
                        outputIs10Bit = false
                    )
                }
            }
            val probed = runCatching { FfmpegEngine.probeEncodedOutput(outputFile) }.getOrNull()
            val actually10Bit = probed?.is10Bit ?: false
            return if (actually10Bit) {
                attempt.copy(
                    outputIs10Bit = true,
                    outputHasAudio = probed?.hasReadableAudioSamples ?: attempt.outputHasAudio
                )
            } else {
                Media3TurboResult(
                    success = false,
                    cancelled = false,
                    isUnsupportedFormat = false,
                    errorCodeName = "ERROR_CODE_10BIT_NOT_PRESERVED",
                    errorDetail = "Hardware encoder silently output ${probed?.pixFmt ?: "8-bit"} instead of 10-bit HEVC",
                    elapsedSec = attempt.elapsedSec,
                    outputIs10Bit = false
                )
            }
        }

        val hasHardsubOverlay = config.mode == ProcessingMode.EMBED_SUBTITLES &&
            config.subtitleEmbedMode == SubtitleEmbedMode.HARDSUB &&
            config.subtitleCues.isNotEmpty()

        val sourceIsHdr = probe.sourceIsHdr || media.needsHdrToSdrTonemap
        val sourceIsWideGamutSdr = media.isWideGamutSdr && !sourceIsHdr
        val sourceIs10Bit = media.bitDepthIn != "8bit"
        val sourceIsHlg = probe.sourceIsHlg ||
            media.colorTransfer?.lowercase(Locale.US)?.contains("arib-std-b67") == true ||
            media.colorTransfer?.lowercase(Locale.US)?.contains("hlg") == true
        val sourceColorRangeFull = probe.sourceColorRangeFull ||
            media.colorRange?.lowercase(Locale.US)?.let { it == "pc" || it == "jpeg" || it == "full" } == true
        val hdrPeakNits = HdrSdrColorScience.resolveHdrPeakNits(media)

        var clipStartUs: Long? = null
        var clipEndUs: Long? = null
        if (config.mode == ProcessingMode.TRIM_VIDEO) {
            val (startStr, endStr, _) = FfmpegMath.resolveTrimRange(config, probe.durationSec ?: media.durationSec)
            clipStartUs = startStr?.let { FfmpegMath.parseTimestampToSeconds(it) }
                ?.coerceAtLeast(0.0)
                ?.let { (it * 1_000_000.0).toLong() }
            clipEndUs = endStr?.let { FfmpegMath.parseTimestampToSeconds(it) }
                ?.coerceAtLeast(0.0)
                ?.let { (it * 1_000_000.0).toLong() }
        }

        // Audio-First architecture:
        // 1. Whenever audio needs re-encoding (Discord/Gmail/WhatsApp AAC downscale, Opus/AC3/MP3->AAC,
        //    etc.), pre-transcode audio FIRST at 0% using DirectMediaCodecTranscoder before starting
        //    video encoding. This fails fast at 0% (<1s) on broken/unsupported audio AND completely
        //    bypasses Media3 1.11.1's AudioSampleExporter EOS NullPointerException
        //    (ERROR_CODE_FAILED_RUNTIME_CHECK) that previously crashed at 99-100%.
        // 2. When passing through existing AAC, run a ~15ms upfront sample readability check at 0%.
        var preEncodedAudioFile: File? = null
        var preEncodedSharedBaselineUs: Long? = null

        suspend fun runAudioFirstPreTranscode(targetPlan: TurboBitratePlan): Media3TurboResult? {
            if (preEncodedAudioFile != null) return null
            val audioCancelFlag = AtomicBoolean(false)
            activeCancelAction.set { audioCancelFlag.set(true) }
            val tempAudio = File(
                outputFile.parentFile ?: context.cacheDir,
                "audio_first_${System.nanoTime()}.m4a"
            )
            val audioStartMs = SystemClock.elapsedRealtime()
            val audioRes = withContext(Dispatchers.IO) {
                val cancelHook = coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) audioCancelFlag.set(true)
                }
                try {
                    DirectMediaCodecTranscoder.preTranscodeAudioToAac(
                        context = context,
                        sourceUri = sourceUri,
                        outAudioFile = tempAudio,
                        targetBitrateBps = targetPlan.audioBitrateBps,
                        clipStartUs = clipStartUs,
                        clipEndUs = clipEndUs,
                        cancelFlag = audioCancelFlag
                    )
                } finally {
                    cancelHook?.dispose()
                    activeCancelAction.set(null)
                }
            }
            val audioElapsed = (SystemClock.elapsedRealtime() - audioStartMs) / 1000.0
            if (audioCancelFlag.get()) {
                runCatching { tempAudio.delete() }
                return Media3TurboResult(
                    success = false,
                    cancelled = true,
                    elapsedSec = audioElapsed
                )
            }
            if (!audioRes.success || audioRes.audioFile == null) {
                runCatching { tempAudio.delete() }
                return Media3TurboResult(
                    success = false,
                    cancelled = false,
                    isUnsupportedFormat = true,
                    errorCodeName = if (audioRes.isContainerOpenError) {
                        "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED"
                    } else {
                        "ERROR_CODE_AUDIO_PROCESSING_FAILED"
                    },
                    errorDetail = "Audio-First check failed: ${audioRes.errorDetail ?: "Unsupported audio track"}",
                    elapsedSec = audioElapsed
                )
            }
            preEncodedAudioFile = audioRes.audioFile
            preEncodedSharedBaselineUs = audioRes.sharedBaselineUs
            return null
        }

        val targetMb = resolveTargetMb(config)
        var activePlan = plan

        try {
            if (shouldPreTranscodeAudioFirst(media.hasAudio, activePlan.forceAudioReencode, activePlan.sourceIsAac)) {
                val audioFailure = runAudioFirstPreTranscode(activePlan)
                if (audioFailure != null) {
                    return audioFailure
                }
                val measuredAudioBytes = preEncodedAudioFile?.length() ?: 0L
                if (activePlan.isTargetSizeMode && targetMb != null && measuredAudioBytes > 0L) {
                    activePlan = adjustPlanForMeasuredAudioBytes(
                        plan = activePlan,
                        targetMb = targetMb,
                        measuredAudioBytes = measuredAudioBytes,
                        hwCaps = hwCaps,
                        config = config
                    )
                    onPlanResolved(activePlan)
                }
            } else if (media.hasAudio && activePlan.sourceIsAac) {
                val extractCancelFlag = AtomicBoolean(false)
                activeCancelAction.set { extractCancelFlag.set(true) }
                val tempAudioCopy = File(
                    outputFile.parentFile ?: context.cacheDir,
                    "audio_first_${System.nanoTime()}.m4a"
                )
                val extractRes = withContext(Dispatchers.IO) {
                    val cancelHook = coroutineContext[Job]?.invokeOnCompletion { cause ->
                        if (cause != null) extractCancelFlag.set(true)
                    }
                    try {
                        DirectMediaCodecTranscoder.extractAudioCopyToM4a(
                            context = context,
                            sourceUri = sourceUri,
                            outAudioFile = tempAudioCopy,
                            clipStartUs = clipStartUs,
                            clipEndUs = clipEndUs,
                            cancelFlag = extractCancelFlag
                        )
                    } finally {
                        cancelHook?.dispose()
                        activeCancelAction.set(null)
                    }
                }
                if (extractCancelFlag.get()) {
                    runCatching { tempAudioCopy.delete() }
                    return Media3TurboResult(
                        success = false,
                        cancelled = true,
                        elapsedSec = 0.0
                    )
                }
                if (extractRes.success && extractRes.audioFile != null) {
                    preEncodedAudioFile = extractRes.audioFile
                    preEncodedSharedBaselineUs = extractRes.sharedBaselineUs
                    val measuredAudioBytes = extractRes.audioFile.length()
                    if (activePlan.isTargetSizeMode && targetMb != null && measuredAudioBytes > 0L) {
                        activePlan = adjustPlanForMeasuredAudioBytes(
                            plan = activePlan,
                            targetMb = targetMb,
                            measuredAudioBytes = measuredAudioBytes,
                            hwCaps = hwCaps,
                            config = config
                        )
                        onPlanResolved(activePlan)
                    }
                } else {
                    runCatching { tempAudioCopy.delete() }
                    val audioErr = withContext(Dispatchers.IO) {
                        DirectMediaCodecTranscoder.verifyAudioTrackReadable(
                            context = context,
                            sourceUri = sourceUri,
                            clipStartUs = clipStartUs
                        )
                    }
                    if (audioErr != null) {
                        return Media3TurboResult(
                            success = false,
                            cancelled = false,
                            isUnsupportedFormat = true,
                            errorCodeName = "ERROR_CODE_AUDIO_PROCESSING_FAILED",
                            errorDetail = "Audio-First check failed: $audioErr",
                            elapsedSec = 0.0
                        )
                    }
                }
            }

            // Route:
            // 1. ALL non-Hardsub 10-bit HEVC (HDR10 PQ, HLG, BT.2020 SDR, and 10-bit BT.709 SDR) ->
            //    DirectMediaCodecTranscoder Tier 1 (Direct Surface-to-Surface pure YUV for same-size,
            //    Pure P010->P010 on API 33+ for resize, explicit ADataSpace RGBA1010102 fallback),
            //    with Media3 as Tier 2.
            // 2. ALL non-Hardsub 10-bit / HDR / Wide-Gamut BT.2020 SDR -> 8-bit outputs ->
            //    DirectMediaCodecTranscoder Tier 1 (Pure-YUV NEON P010->NV12/I420 for non-HDR 10-bit,
            //    Offscreen ES 3.0 Studio BT.2390-9 -> Exact BT.709 Limited NV12 -> COLOR_FormatYUV420Flexible
            //    for HDR/Wide-Gamut, completely bypassing opaque hardware encoder RGB->YUV BT.601 CSC!).
            // 3. 8-bit H.264 Target-Size (without Hardsub) -> DirectMediaCodecTranscoder closed-loop ABR.
            val supportsDirect10Bit = wants10BitHevc && hwCaps.supportsHevc10Bit
            val preferDirectColor = shouldPreferDirectColorPipeline(
                wants10BitHevc = wants10BitHevc,
                sourceIsHdr = sourceIsHdr,
                sourceIsWideGamutSdr = sourceIsWideGamutSdr,
                sourceIs10Bit = sourceIs10Bit,
                hasHardsubOverlay = hasHardsubOverlay,
                isH264TargetSize = activePlan.isTargetSizeMode && config.codec == VideoCodecOption.H264,
                supportsDirect10BitSurface = supportsDirect10Bit
            )

            // Tier 1
            val rawAttempt1 = if (preferDirectColor) {
                executeDirectAttempt(
                    context = context,
                    media = media,
                    sourceUri = sourceUri,
                    probe = probe,
                    hwCaps = hwCaps,
                    plan = activePlan,
                    config = config,
                    videoMime = videoMime,
                    outputFile = outputFile,
                    useCbr = activePlan.useCbr && hwCaps.supportsCbr && !hwCaps.isMediaTekEncoder,
                    dropTo30Fps = false,
                    sourceIsHlg = sourceIsHlg,
                    sourceColorRangeFull = sourceColorRangeFull,
                    hdrPeakNits = hdrPeakNits,
                    preEncodedAudioFile = preEncodedAudioFile,
                    preEncodedSharedBaselineUs = preEncodedSharedBaselineUs,
                    onProgress = onProgress
                )
            } else {
                executeSingleAttempt(
                    context = context,
                    media = media,
                    sourceUri = sourceUri,
                    probe = probe,
                    hwCaps = hwCaps,
                    aacCaps = aacCaps,
                    plan = activePlan,
                    config = config,
                    outputFile = outputFile,
                    attemptMode = EncoderAttemptMode.OPTIMIZED_HW,
                    preEncodedAudioFile = preEncodedAudioFile,
                    onProgress = onProgress
                )
            }
            val attempt1 = verifyTenBitSatisfied(rawAttempt1)
            if (attempt1.success || attempt1.cancelled) {
                return attempt1
            }
            if (attempt1.errorCodeName != "ERROR_CODE_10BIT_NOT_PRESERVED" && !isRecoverableAttemptError(attempt1)) {
                return attempt1
            }
            val tier1FailTrace = attempt1.diagnosticTrace
                ?: "Tier1(${if (preferDirectColor) "Direct" else "Media3"}):${attempt1.errorCodeName ?: "ERR"}(${attempt1.errorDetail?.take(120).orEmpty()})"

            // Wait for Qualcomm/OEM C2 HAL (e.g. vendor.qti.media.c2) to finish asynchronously
            // releasing Attempt 1's 4K VPU session + EGL surface before launching fallback tier.
            onProgress(-1, 0.0, activePlan.effectiveDurationSec)
            runCatching { if (outputFile.exists()) outputFile.delete() }
            delay(450L)

            // If Tier 1 attempted AAC pass-through/transmux and failed, pre-transcode clean AAC
            // upfront before fallback tiers so edit-list/transmux quirks never fail video encoding
            // and Media3 never enters AudioSampleExporter.
            var fallbackPlan = if (media.hasAudio && activePlan.sourceIsAac && !activePlan.forceAudioReencode) {
                activePlan.copy(forceAudioReencode = true)
            } else {
                activePlan
            }
            if (media.hasAudio && fallbackPlan.forceAudioReencode && preEncodedAudioFile == null) {
                val fallbackAudioErr = runAudioFirstPreTranscode(fallbackPlan)
                if (fallbackAudioErr != null) {
                    return fallbackAudioErr
                }
                val measuredFallbackAudioBytes = preEncodedAudioFile?.length() ?: 0L
                if (fallbackPlan.isTargetSizeMode && targetMb != null && measuredFallbackAudioBytes > 0L) {
                    fallbackPlan = adjustPlanForMeasuredAudioBytes(
                        plan = fallbackPlan,
                        targetMb = targetMb,
                        measuredAudioBytes = measuredFallbackAudioBytes,
                        hwCaps = hwCaps,
                        config = config
                    )
                    onPlanResolved(fallbackPlan)
                }
            }

            // Tier 2: Alternate hardware engine (Media3 with HDR contrast restore if Tier 1 was Direct,
            // or DirectMediaCodecTranscoder if Tier 1 was Media3; skipped for Hardsub so subtitles stay intact).
            val attempt2 = when {
                preferDirectColor -> {
                    val rawAttempt2 = executeSingleAttempt(
                        context = context,
                        media = media,
                        sourceUri = sourceUri,
                        probe = probe,
                        hwCaps = hwCaps,
                        aacCaps = aacCaps,
                        plan = fallbackPlan,
                        config = config,
                        outputFile = outputFile,
                        attemptMode = EncoderAttemptMode.OPTIMIZED_HW,
                        preEncodedAudioFile = preEncodedAudioFile,
                        onProgress = onProgress
                    )
                    val verified2 = verifyTenBitSatisfied(rawAttempt2)
                    if (verified2.success || verified2.cancelled) {
                        return verified2.copy(
                            diagnosticTrace = "[Turbo] Tier2:Media3(OPTIMIZED_HW,10bit=${verified2.outputIs10Bit}) | Tier1Failed=[$tier1FailTrace]"
                        )
                    }
                    verified2
                }
                !hasHardsubOverlay -> {
                    val rawAttempt2 = executeDirectAttempt(
                        context = context,
                        media = media,
                        sourceUri = sourceUri,
                        probe = probe,
                        hwCaps = hwCaps,
                        plan = fallbackPlan,
                        config = config,
                        videoMime = videoMime,
                        outputFile = outputFile,
                        useCbr = fallbackPlan.useCbr && hwCaps.supportsCbr && !hwCaps.isMediaTekEncoder,
                        dropTo30Fps = false,
                        sourceIsHlg = sourceIsHlg,
                        sourceColorRangeFull = sourceColorRangeFull,
                        hdrPeakNits = hdrPeakNits,
                        preEncodedAudioFile = preEncodedAudioFile,
                        preEncodedSharedBaselineUs = preEncodedSharedBaselineUs,
                        onProgress = onProgress
                    )
                    val verified2 = verifyTenBitSatisfied(rawAttempt2)
                    if (verified2.success || verified2.cancelled) {
                        return verified2.copy(
                            diagnosticTrace = "${verified2.diagnosticTrace ?: "[Turbo] Tier2:Direct"} | Tier1Failed=[$tier1FailTrace]"
                        )
                    }
                    verified2
                }
                else -> attempt1
            }

            val needsOpenGlHdrPipeline = hasHardsubOverlay || attempt2.errorCodeName == DirectMediaCodecTranscoder.ERROR_HDR_NEEDS_OPENGL

            // Tier 3: Direct MediaCodec 30 FPS VBR fallback (if 4K60 exceeded the VPU rate ceiling)
            // followed by Media3 minimal/safe-FPS hardware fallback.
            val (outW, outH) = if (probe.displayDims != null) {
                resolveTargetDimensionsForDisplay(probe.displayDims.first, probe.displayDims.second, config)
            } else {
                resolveTargetDimensions(media, config)
            }
            val outPixels = outW.toLong() * outH.toLong()
            val srcFps = probe.sourceVideoFps ?: media.fps ?: 30.0
            val canTryFpsFallback = srcFps > 31.0 &&
                config.fps != FpsOption.FPS_30 &&
                (outPixels > 1920L * 1080L || srcFps > 61.0 || !hwCaps.areSizeAndRateSupported(outW, outH, srcFps))

            if (!hasHardsubOverlay) {
                onProgress(-1, 0.0, fallbackPlan.effectiveDurationSec)
                runCatching { if (outputFile.exists()) outputFile.delete() }
                delay(if (needsOpenGlHdrPipeline) 200L else 450L)
            }

            if (canTryFpsFallback && !needsOpenGlHdrPipeline && !hasHardsubOverlay) {
                val rawAttempt3Direct30 = executeDirectAttempt(
                    context = context,
                    media = media,
                    sourceUri = sourceUri,
                    probe = probe,
                    hwCaps = hwCaps,
                    plan = fallbackPlan,
                    config = config,
                    videoMime = videoMime,
                    outputFile = outputFile,
                    useCbr = false,
                    dropTo30Fps = true,
                    sourceIsHlg = sourceIsHlg,
                    sourceColorRangeFull = sourceColorRangeFull,
                    hdrPeakNits = hdrPeakNits,
                    preEncodedAudioFile = preEncodedAudioFile,
                    preEncodedSharedBaselineUs = preEncodedSharedBaselineUs,
                    onProgress = onProgress
                )
                val attempt3Direct30 = verifyTenBitSatisfied(rawAttempt3Direct30)
                if (attempt3Direct30.success || attempt3Direct30.cancelled) {
                    return attempt3Direct30.copy(
                        diagnosticTrace = "${attempt3Direct30.diagnosticTrace ?: "[Turbo] Tier3:Direct30"} | Tier1Failed=[$tier1FailTrace]"
                    )
                }
                onProgress(-1, 0.0, fallbackPlan.effectiveDurationSec)
                runCatching { if (outputFile.exists()) outputFile.delete() }
                delay(400L)
            }

            val tier3Mode = if (canTryFpsFallback) EncoderAttemptMode.SAFE_FPS_FALLBACK else EncoderAttemptMode.CLEAN_MINIMAL_HW
            val rawAttemptMedia3OpenGl = executeSingleAttempt(
                context = context,
                media = media,
                sourceUri = sourceUri,
                probe = probe,
                hwCaps = hwCaps,
                aacCaps = aacCaps,
                plan = fallbackPlan,
                config = config,
                outputFile = outputFile,
                attemptMode = tier3Mode,
                preEncodedAudioFile = preEncodedAudioFile,
                onProgress = onProgress
            )
            val attemptMedia3OpenGl = verifyTenBitSatisfied(rawAttemptMedia3OpenGl)
            if (attemptMedia3OpenGl.success || attemptMedia3OpenGl.cancelled) {
                return attemptMedia3OpenGl.copy(
                    diagnosticTrace = "[Turbo] Tier3:Media3(${tier3Mode.name},10bit=${attemptMedia3OpenGl.outputIs10Bit}) | Tier1Failed=[$tier1FailTrace]"
                )
            }
            if (wants10BitHevc && (attempt1.errorCodeName == "ERROR_CODE_10BIT_NOT_PRESERVED" ||
                    attempt2.errorCodeName == "ERROR_CODE_10BIT_NOT_PRESERVED" ||
                    attemptMedia3OpenGl.errorCodeName == "ERROR_CODE_10BIT_NOT_PRESERVED")
            ) {
                runCatching { if (outputFile.exists()) outputFile.delete() }
                return Media3TurboResult(
                    success = false,
                    cancelled = false,
                    isUnsupportedFormat = false,
                    errorCodeName = "ERROR_CODE_10BIT_NOT_PRESERVED",
                    errorDetail = attemptMedia3OpenGl.errorDetail ?: attempt1.errorDetail,
                    elapsedSec = attemptMedia3OpenGl.elapsedSec,
                    outputIs10Bit = false,
                    diagnosticTrace = "[Turbo] 10BIT_BLOCKED | Tier1=[$tier1FailTrace] | Tier2=${attempt2.errorCodeName}:${attempt2.errorDetail?.take(120)}"
                )
            }
            return attempt1.copy(
                diagnosticTrace = "[Turbo] ALL_TIERS_FAILED | Tier1=[$tier1FailTrace] | Tier2=${attempt2.errorCodeName}:${attempt2.errorDetail?.take(100)} | Tier3=${attemptMedia3OpenGl.errorCodeName}:${attemptMedia3OpenGl.errorDetail?.take(100)}"
            )
        } finally {
            runCatching { preEncodedAudioFile?.delete() }
        }
    }

    internal fun shouldPreferDirectColorPipeline(
        wants10BitHevc: Boolean,
        sourceIsHdr: Boolean,
        sourceIsWideGamutSdr: Boolean,
        sourceIs10Bit: Boolean,
        hasHardsubOverlay: Boolean,
        isH264TargetSize: Boolean = false,
        supportsDirect10BitSurface: Boolean = false
    ): Boolean = !hasHardsubOverlay && (
        (wants10BitHevc && supportsDirect10BitSurface) ||
            (!wants10BitHevc && (sourceIsHdr || sourceIsWideGamutSdr || sourceIs10Bit || isH264TargetSize))
        )

    internal fun shouldPreTranscodeAudioFirst(
        hasAudio: Boolean,
        forceAudioReencode: Boolean,
        sourceIsAac: Boolean
    ): Boolean = hasAudio && (forceAudioReencode || !sourceIsAac)

    /**
     * Media3 `setAudioMimeType(AUDIO_AAC)` forces `AudioSampleExporter` instead of lossless AAC
     * transmux, which crashes at 99-100% EOS in Media3 1.11.1 (`ERROR_CODE_FAILED_RUNTIME_CHECK`)
     * and causes a full second hardware encode pass on Tier 2. Never set it when audio was already
     * pre-transcoded by Audio-First OR when passing through compatible AAC (e.g. after Audio Convert).
     */
    internal fun shouldConfigureMedia3AudioMimeType(
        usePreEncodedAudio: Boolean,
        hasAudio: Boolean,
        forceAudioReencode: Boolean,
        sourceIsAac: Boolean
    ): Boolean = !usePreEncodedAudio && hasAudio && (forceAudioReencode || !sourceIsAac)

    internal fun formatExportExceptionDetail(ex: Throwable): String {
        val base = ex.message?.trim().orEmpty()
        var root: Throwable? = ex.cause
        var depth = 0
        while (root?.cause != null && root.cause !== root && depth < 6) {
            root = root.cause
            depth++
        }
        val rootInfo = root?.let { r ->
            val cls = r.javaClass.simpleName
            val msg = r.message?.trim().orEmpty()
            if (msg.isNotEmpty() && !base.contains(msg, ignoreCase = true)) {
                "$cls: $msg"
            } else if (!base.contains(cls, ignoreCase = true)) {
                cls
            } else {
                ""
            }
        }.orEmpty()
        return when {
            base.isNotEmpty() && rootInfo.isNotEmpty() -> "$base ($rootInfo)"
            base.isNotEmpty() -> base
            rootInfo.isNotEmpty() -> rootInfo
            else -> ex.javaClass.simpleName
        }
    }

    private suspend fun executeDirectAttempt(
        context: Context,
        media: MediaInfo,
        sourceUri: Uri,
        probe: SourceTrackProbe,
        hwCaps: HardwareVideoEncoderCaps,
        plan: TurboBitratePlan,
        config: ModeConfigState,
        videoMime: String,
        outputFile: File,
        useCbr: Boolean,
        dropTo30Fps: Boolean,
        sourceIsHlg: Boolean = false,
        sourceColorRangeFull: Boolean = false,
        hdrPeakNits: Double = HdrSdrColorScience.DEFAULT_HDR_PEAK_NITS,
        preEncodedAudioFile: File? = null,
        preEncodedSharedBaselineUs: Long? = null,
        onProgress: (percent: Int, elapsedSec: Double, effectiveDurationSec: Double) -> Unit
    ): Media3TurboResult = withContext(Dispatchers.IO) {
        val cancelFlag = AtomicBoolean(false)
        activeCancelAction.set { cancelFlag.set(true) }
        val cancelHook = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) cancelFlag.set(true)
        }
        try {
            val displayDims = probe.displayDims
            val (outW, outH) = if (displayDims != null) {
                resolveTargetDimensionsForDisplay(displayDims.first, displayDims.second, config)
            } else {
                resolveTargetDimensions(media, config)
            }
            val supportsScalingAndFps = isTargetSizeMode(config.mode) ||
                (config.mode == ProcessingMode.TRIM_VIDEO &&
                    (config.trimSubMode == TrimSubMode.CRF_AUDIO_COPY || config.trimSubMode == TrimSubMode.CRF_AUDIO_AAC))
            val srcFps = probe.sourceVideoFps ?: media.fps ?: 30.0
            val wants30Drop = dropTo30Fps ||
                (supportsScalingAndFps && config.fps == FpsOption.FPS_30 && srcFps > 30.5)
            val targetFps = resolveEffectiveEncoderFrameRate(srcFps, wants30Drop).roundToInt().coerceIn(15, 120)

            var clipStartUs: Long? = null
            var clipEndUs: Long? = null
            if (config.mode == ProcessingMode.TRIM_VIDEO) {
                val (startStr, endStr, _) = FfmpegMath.resolveTrimRange(config, probe.durationSec ?: media.durationSec)
                clipStartUs = startStr?.let { FfmpegMath.parseTimestampToSeconds(it) }
                    ?.coerceAtLeast(0.0)
                    ?.let { (it * 1_000_000.0).toLong() }
                clipEndUs = endStr?.let { FfmpegMath.parseTimestampToSeconds(it) }
                    ?.coerceAtLeast(0.0)
                    ?.let { (it * 1_000_000.0).toLong() }
            }

            // If VBR fallback is used in target-size mode, apply the safety margin so
            // hardware VBR stays strictly below the user's MB limit (e.g. <20 MB).
            val effectiveVideoBps = if (plan.isTargetSizeMode && plan.useCbr && !useCbr) {
                computeVbrFallbackBitrateBps(plan)
            } else {
                plan.videoBitrateBps
            }

            val wants10BitHevc = config.codec == VideoCodecOption.H265 &&
                config.bitDepth == BitDepthOption.BIT_10 &&
                hwCaps.supportsHevc10Bit
            val wantsSdrToneMap = !wants10BitHevc
            val sourceIsHdr = probe.sourceIsHdr || media.needsHdrToSdrTonemap
            val sourceIs10Bit = media.bitDepthIn != "8bit"
            val resolvedSourceColor = resolveSourceColorMetadata(media, probe)
            val targetSizeBytes = resolveTargetMb(config)?.let { (it * 1_000_000.0).toLong() }
            val codecHardCeiling = if (config.codec == VideoCodecOption.H264) 28_000_000 else 34_000_000
            val maxEncBps = minOf(hwCaps.maxBitrateBps, codecHardCeiling).coerceAtLeast(2_000_000)

            val request = DirectTranscodeRequest(
                sourceUri = sourceUri,
                outputFile = outputFile,
                tempDir = outputFile.parentFile ?: context.cacheDir,
                videoMime = videoMime,
                preferredEncoderName = hwCaps.codecName,
                targetDisplayWidth = outW,
                targetDisplayHeight = outH,
                videoBitrateBps = effectiveVideoBps,
                targetFps = targetFps,
                useCbr = useCbr,
                dropTo30Fps = wants30Drop,
                hasAudio = media.hasAudio,
                forceAudioReencode = plan.forceAudioReencode,
                audioBitrateBps = plan.audioBitrateBps,
                clipStartUs = clipStartUs,
                clipEndUs = clipEndUs,
                effectiveDurationSec = plan.effectiveDurationSec,
                requestSdrToneMap = wantsSdrToneMap,
                wants10BitHevc = wants10BitHevc,
                supportsAbgr2101010 = hwCaps.supportsAbgr2101010,
                hdrEncoderName = hwCaps.hdrCodecName,
                highestAvcHighLevel = hwCaps.highestAvcHighLevel,
                highestHevcMainLevel = hwCaps.highestHevcMainLevel,
                highestHevc10Level = hwCaps.highestHevc10Level,
                vbrFallbackBitrateBps = computeVbrFallbackBitrateBps(plan),
                sourceIsHdr = sourceIsHdr,
                sourceIs10Bit = sourceIs10Bit,
                sourceIsWideGamutSdr = media.isWideGamutSdr,
                sourceIsHlg = sourceIsHlg,
                sourceColorRangeFull = sourceColorRangeFull,
                sourceColorStandard = resolvedSourceColor.colorStandard,
                sourceColorTransfer = resolvedSourceColor.colorTransfer,
                sourceColorRange = resolvedSourceColor.colorRange,
                sourceHdrStaticInfo = resolvedSourceColor.hdrStaticInfo,
                hdrPeakNits = hdrPeakNits,
                preEncodedAudioFile = preEncodedAudioFile,
                preEncodedSharedBaselineUs = preEncodedSharedBaselineUs,
                iFrameIntervalSec = resolveTargetGopSeconds(config.codec, plan.isTargetSizeMode),
                widthAlignment = hwCaps.videoCapabilities?.widthAlignment ?: 2,
                heightAlignment = hwCaps.videoCapabilities?.heightAlignment ?: 2,
                isTargetSizeMode = plan.isTargetSizeMode,
                maxComplexity = hwCaps.maxComplexity,
                targetSizeBytes = targetSizeBytes,
                minEncoderBitrateBps = hwCaps.minBitrateBps,
                maxEncoderBitrateBps = maxEncBps,
                enableTwoPassH264Abr = plan.isTargetSizeMode &&
                    config.codec == VideoCodecOption.H264 &&
                    !wants10BitHevc
            )

            DirectMediaCodecTranscoder.transcode(
                context = context,
                request = request,
                cancelFlag = cancelFlag,
                onProgress = onProgress
            )
        } finally {
            cancelHook?.dispose()
            activeCancelAction.set(null)
        }
    }

    internal fun resolveCompositionHdrMode(
        wants10BitHevc: Boolean,
        sourceIsHdr: Boolean = true
    ): Int {
        return if (wants10BitHevc || !sourceIsHdr) {
            Composition.HDR_MODE_KEEP_HDR
        } else {
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        }
    }

    internal fun isRecoverableAttemptError(result: Media3TurboResult): Boolean {
        return result.errorCodeName in setOf(
            "ERROR_CODE_ENCODER_INIT_FAILED",
            "ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED",
            "ERROR_CODE_ENCODING_FAILED",
            "ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED",
            "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED",
            "ERROR_CODE_DECODER_INIT_FAILED",
            "ERROR_CODE_DECODING_FAILED",
            "ERROR_CODE_AUDIO_PROCESSING_FAILED",
            "ERROR_CODE_MUXING_FAILED",
            "ERROR_CODE_MUXING_TIMEOUT",
            "ERROR_CODE_FAILED_RUNTIME_CHECK",
            "ERROR_CODE_UNSPECIFIED",
            "DIRECT_MEDIACODEC_ERROR",
            "DIRECT_EMPTY_OUTPUT"
        )
    }

    private suspend fun executeSingleAttempt(
        context: Context,
        media: MediaInfo,
        sourceUri: Uri,
        probe: SourceTrackProbe,
        hwCaps: HardwareVideoEncoderCaps,
        aacCaps: HardwareAudioEncoderCaps,
        plan: TurboBitratePlan,
        config: ModeConfigState,
        outputFile: File,
        attemptMode: EncoderAttemptMode,
        preEncodedAudioFile: File? = null,
        onProgress: (percent: Int, elapsedSec: Double, effectiveDurationSec: Double) -> Unit
    ): Media3TurboResult = suspendCancellableCoroutine { cont ->
        val finished = AtomicBoolean(false)
        val cancelledFlag = AtomicBoolean(false)
        val startUptimeMs = SystemClock.elapsedRealtime()
        val videoOnlyTempFile: File? = if (preEncodedAudioFile != null) {
            File(outputFile.parentFile ?: context.cacheDir, "video_only_${System.nanoTime()}.mp4")
        } else {
            null
        }
        val activeOutputFile = videoOnlyTempFile ?: outputFile
        // Keep neutral Linux priority (nice 0) so OEM/Honor PowerHAL never restricts this Looper's cpuset.
        val turboThread = HandlerThread("FFmpegMedia3Turbo", Process.THREAD_PRIORITY_DEFAULT).apply {
            start()
        }
        val turboLooper = turboThread.looper
        val turboHandler = Handler(turboLooper)

        fun completeOnce(result: Media3TurboResult) {
            if (finished.compareAndSet(false, true)) {
                activeCancelAction.set(null)
                runCatching { videoOnlyTempFile?.delete() }
                runCatching { turboThread.quitSafely() }
                if (cont.isActive) {
                    cont.resume(result)
                }
            }
        }

        val startRunnable = Runnable {
            if (finished.get() || cancelledFlag.get()) {
                completeOnce(Media3TurboResult(success = false, cancelled = true))
                return@Runnable
            }
            if (NativeCpuAffinity.isLoaded) {
                runCatching {
                    NativeCpuAffinity.normalizeThreadForCompute(0, CpuPerformanceBooster.resolveTotalPhysicalCpus())
                }
            }

            try {
                // 1. Build MediaItem (with ClippingConfiguration if trimming)
                val mediaItemBuilder = MediaItem.Builder().setUri(sourceUri)
                if (config.mode == ProcessingMode.TRIM_VIDEO) {
                    val (startStr, endStr, _) = FfmpegMath.resolveTrimRange(config, probe.durationSec ?: media.durationSec)
                    val startMs = startStr?.let { FfmpegMath.parseTimestampToSeconds(it) }
                        ?.coerceAtLeast(0.0)
                        ?.let { (it * 1000.0).toLong() }
                        ?: 0L
                    val endMs = endStr?.let { FfmpegMath.parseTimestampToSeconds(it) }
                        ?.coerceAtLeast(0.0)
                        ?.let { (it * 1000.0).toLong() }

                    val clipBuilder = MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(startMs)
                    if (endMs != null && endMs > startMs) {
                        clipBuilder.setEndPositionMs(endMs)
                    }
                    mediaItemBuilder.setClippingConfiguration(clipBuilder.build())
                }
                val mediaItem = mediaItemBuilder.build()

                val wants10BitHevc = config.codec == VideoCodecOption.H265 &&
                    config.bitDepth == BitDepthOption.BIT_10 &&
                    hwCaps.supportsHevc10Bit
                val sourceIsHdr = probe.sourceIsHdr || media.needsHdrToSdrTonemap

                // 2. Build zero-copy OpenGL video effects only when strictly needed
                val videoEffects = mutableListOf<Effect>()
                val supportsScalingAndFps = isTargetSizeMode(config.mode) ||
                    (config.mode == ProcessingMode.TRIM_VIDEO &&
                        (config.trimSubMode == TrimSubMode.CRF_AUDIO_COPY || config.trimSubMode == TrimSubMode.CRF_AUDIO_AAC))

                val srcFps = probe.sourceVideoFps ?: media.fps
                val needsFpsDrop = attemptMode == EncoderAttemptMode.SAFE_FPS_FALLBACK ||
                    (supportsScalingAndFps &&
                        config.fps == FpsOption.FPS_30 &&
                        (srcFps == null || srcFps > 30.5))
                if (needsFpsDrop) {
                    videoEffects.add(FrameDropEffect.createDefaultFrameDropEffect(30f))
                }

                val displayDims = probe.displayDims
                val wantsResize = supportsScalingAndFps && config.resolution != ResolutionOption.ORIGINAL
                if (wantsResize && config.resolution.targetShort != null) {
                    val targetShort = config.resolution.targetShort
                    if (displayDims != null) {
                        val (dispW, dispH) = displayDims
                        val isUltrawide = dispW.toLong() * 9L > dispH.toLong() * 16L
                        val isTallPortrait = dispH.toLong() * 9L > dispW.toLong() * 16L
                        val srcShort = minOf(dispW, dispH)
                        val srcLong = maxOf(dispW, dispH)
                        val maxLong = config.resolution.maxLong ?: (targetShort * 16 / 9)

                        if ((isUltrawide || isTallPortrait) && srcLong > maxLong) {
                            val (outW, outH) = resolveTargetDimensionsForDisplay(dispW, dispH, config)
                            videoEffects.add(
                                Presentation.createForWidthAndHeight(
                                    outW,
                                    outH,
                                    Presentation.LAYOUT_SCALE_TO_FIT
                                )
                            )
                        } else if (srcShort > targetShort) {
                            videoEffects.add(Presentation.createForShortSide(targetShort))
                        }
                    } else {
                        videoEffects.add(Presentation.createForShortSide(targetShort))
                    }
                } else if (media.needsEvenScale && displayDims != null) {
                    videoEffects.add(
                        Presentation.createForWidthAndHeight(
                            makeEven(displayDims.first),
                            makeEven(displayDims.second),
                            Presentation.LAYOUT_SCALE_TO_FIT
                        )
                    )
                }

                // When Media3 itself must tone-map HDR -> 8-bit SDR (e.g. Hardsub overlay jobs or
                // fallback tier), restore ITU-R BT.2408 203-nit contrast, deep BT.709 blacks, and
                // vivid saturation BEFORE OverlayEffect so subtitles remain crisp white.
                if (sourceIsHdr && !wants10BitHevc) {
                    videoEffects.add(Media3HdrSdrRestoreGlEffect())
                }

                // Burn edited Hardsub cues via zero-garbage GPU OverlayEffect when in EMBED_SUBTITLES Hardsub mode
                if (config.mode == ProcessingMode.EMBED_SUBTITLES &&
                    config.subtitleEmbedMode == SubtitleEmbedMode.HARDSUB &&
                    config.subtitleCues.isNotEmpty()
                ) {
                    val subtitleOverlay = SubtitleBitmapOverlay(
                        context = context,
                        cues = config.subtitleCues,
                        fontOption = config.subtitleFont,
                        fontSizeOption = config.subtitleFontSize
                    )
                    videoEffects.add(OverlayEffect(listOf(subtitleOverlay)))
                }

                // When Audio-First pre-transcoded our clean AAC track, run Media3 strictly video-only
                // (never invoking Media3 1.11.1's AudioSampleExporter or ForceAudioEncodeProcessor)
                // and merge audio losslessly in ~50-150ms upon completion.
                val usePreEncodedAudio = preEncodedAudioFile != null && media.hasAudio
                val includeAudioInMedia3 = media.hasAudio && !usePreEncodedAudio
                val audioProcessors: List<AudioProcessor> = if (
                    includeAudioInMedia3 &&
                    plan.sourceIsAac &&
                    plan.forceAudioReencode
                ) {
                    listOf(ForceAudioEncodeProcessor())
                } else {
                    emptyList()
                }

                val effects = if (audioProcessors.isEmpty() && videoEffects.isEmpty()) {
                    Effects.EMPTY
                } else {
                    Effects(audioProcessors, videoEffects)
                }

                val editedMediaItem = EditedMediaItem.Builder(mediaItem)
                    .setRemoveAudio(!includeAudioInMedia3)
                    .setEffects(effects)
                    .build()

                // 3. Configure Composition with explicit Media3 1.9+ track-typed sequence
                //    (withVideoFrom when audio is removed/Audio-First so Media3 never fails early
                //    trying to allocate a removed audio track) and KEEP_HDR on standard SDR sources.
                val hdrMode = resolveCompositionHdrMode(
                    wants10BitHevc = wants10BitHevc,
                    sourceIsHdr = sourceIsHdr
                )
                val sequence = if (includeAudioInMedia3) {
                    EditedMediaItemSequence.withAudioAndVideoFrom(listOf(editedMediaItem))
                } else {
                    EditedMediaItemSequence.withVideoFrom(listOf(editedMediaItem))
                }
                val composition = Composition.Builder(listOf(sequence))
                    .setHdrMode(hdrMode)
                    .build()

                // 4. Configure MediaCodec Hardware Video + Audio EncoderFactory per attempt tier
                val videoMime = when (config.codec) {
                    VideoCodecOption.H264 -> MimeTypes.VIDEO_H264
                    VideoCodecOption.H265 -> MimeTypes.VIDEO_H265
                }
                val targetFrameRate = resolveEffectiveEncoderFrameRate(srcFps, needsFpsDrop)
                val canUseCbr = plan.useCbr && hwCaps.supportsCbr && !hwCaps.isMediaTekEncoder
                val vbrFallbackBps = computeVbrFallbackBitrateBps(plan)
                val targetGopSec = resolveTargetGopSeconds(config.codec, plan.isTargetSizeMode)
                val (encProfileW, encProfileH) = if (displayDims != null) {
                    resolveTargetDimensionsForDisplay(displayDims.first, displayDims.second, config)
                } else {
                    resolveTargetDimensions(media, config)
                }
                val safeAvcHighProfileLevel = if (!wants10BitHevc && config.codec == VideoCodecOption.H264) {
                    resolveSafeSdrProfileLevel(
                        videoMime = videoMime,
                        width = encProfileW,
                        height = encProfileH,
                        fps = targetFrameRate.roundToInt().coerceIn(15, 120),
                        highestAvcHighLevel = hwCaps.highestAvcHighLevel,
                        highestHevcMainLevel = hwCaps.highestHevcMainLevel
                    )
                } else null
                val resolvedSourceColor = resolveSourceColorMetadata(media, probe)
                val safeHevc10Level = if (wants10BitHevc) {
                    resolveSafeHevc10Level(
                        width = encProfileW,
                        height = encProfileH,
                        fps = targetFrameRate.roundToInt().coerceIn(15, 120),
                        highestHevc10Level = hwCaps.highestHevc10Level
                    )
                } else null
                val hdrPreferredEncoderSelector: EncoderSelector? =
                    if (wants10BitHevc && !hwCaps.hdrCodecName.isNullOrBlank()) {
                        val preferredName = hwCaps.hdrCodecName
                        EncoderSelector { mime ->
                            val defaults = EncoderSelector.DEFAULT.selectEncoderInfos(mime)
                            val matching = defaults.filter { it.name.equals(preferredName, ignoreCase = true) }
                            if (matching.isEmpty()) {
                                defaults
                            } else {
                                ImmutableList.copyOf(matching + defaults.filterNot { it.name.equals(preferredName, ignoreCase = true) })
                            }
                        }
                    } else null

                val encoderFactory: Codec.EncoderFactory = when (attemptMode) {
                    EncoderAttemptMode.OPTIMIZED_HW -> {
                        if (wants10BitHevc) {
                            fun build10BitFactory(useCbrMode: Boolean, bitrateBps: Int): DefaultEncoderFactory {
                                val settingsBuilder = VideoEncoderSettings.Builder()
                                    .setBitrate(bitrateBps)
                                    .setiFrameIntervalSeconds(targetGopSec.toFloat())
                                if (useCbrMode) {
                                    settingsBuilder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                                } else if (hwCaps.supportsVbr) {
                                    settingsBuilder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                                }
                                if (!sourceIsHdr && safeHevc10Level != null && safeHevc10Level > 0) {
                                    settingsBuilder.setEncodingProfileLevel(
                                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                                        safeHevc10Level
                                    )
                                }
                                // enableFallback=true is mandatory in Media3 DefaultEncoderFactory so
                                // filterEncodersByHdrEditingSupport() and filterEncodersByResolution()
                                // actually execute instead of picking filteredEncoderInfos[0] blindly.
                                return DefaultEncoderFactory.Builder(context)
                                    .apply {
                                        if (hdrPreferredEncoderSelector != null) {
                                            setVideoEncoderSelector(hdrPreferredEncoderSelector)
                                        }
                                    }
                                    .setRequestedVideoEncoderSettings(settingsBuilder.build())
                                    .setEnableFallback(true)
                                    .build()
                            }
                            val primary10BitFactory = build10BitFactory(canUseCbr, plan.videoBitrateBps)
                            val vbr10BitFallback = if (canUseCbr && hwCaps.supportsVbr) {
                                build10BitFactory(useCbrMode = false, bitrateBps = vbrFallbackBps)
                            } else null
                            TurboEncoderFactory(
                                primaryDelegate = primary10BitFactory,
                                vbrFallbackDelegate = vbr10BitFallback,
                                cleanFallbackDelegate = null,
                                targetFrameRate = targetFrameRate,
                                targetVideoBitrateBps = plan.videoBitrateBps,
                                vbrFallbackBitrateBps = vbrFallbackBps,
                                targetAudioBitrateBps = plan.audioBitrateBps.takeIf { it > 0 },
                                aacCaps = aacCaps,
                                preserveColorInfo = true
                            )
                        } else {
                            // Never pass high KEY_OPERATING_RATE (240/480 fps) or oversized
                            // highestAvcHighLevel (e.g. Level 6.2) to Qualcomm/MTK/Exynos VPUs:
                            // request resolution/FPS-safe AVCProfileHigh (CABAC + 8x8 DCT) for H.264
                            // VBR with setEnableFallback(true), and clean CBR-first for non-MTK H.265.
                            fun build8BitFactory(
                                useCbrMode: Boolean,
                                bitrateBps: Int
                            ): DefaultEncoderFactory {
                                val settingsBuilder = VideoEncoderSettings.Builder()
                                    .setBitrate(bitrateBps)
                                    .setiFrameIntervalSeconds(targetGopSec.toFloat())
                                if (useCbrMode) {
                                    settingsBuilder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                                } else if (hwCaps.supportsVbr) {
                                    settingsBuilder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                                }
                                if (!useCbrMode && safeAvcHighProfileLevel != null) {
                                    settingsBuilder.setEncodingProfileLevel(
                                        safeAvcHighProfileLevel.first,
                                        safeAvcHighProfileLevel.second
                                    )
                                }
                                return DefaultEncoderFactory.Builder(context)
                                    .setRequestedVideoEncoderSettings(settingsBuilder.build())
                                    .setEnableFallback(!useCbrMode)
                                    .build()
                            }

                            val primary8BitFactory = build8BitFactory(
                                useCbrMode = canUseCbr,
                                bitrateBps = plan.videoBitrateBps
                            )
                            val vbr8BitFallback = if (canUseCbr && hwCaps.supportsVbr) {
                                build8BitFactory(useCbrMode = false, bitrateBps = vbrFallbackBps)
                            } else null
                            val cleanFallback = if (hwCaps.codecName != null) {
                                CleanHardwareEncoderFactory(
                                    context = context,
                                    delegate = vbr8BitFallback ?: primary8BitFactory,
                                    preferredCodecName = hwCaps.codecName,
                                    videoCapabilities = hwCaps.videoCapabilities,
                                    aacCaps = aacCaps,
                                    targetVideoMime = videoMime,
                                    targetVideoBitrateBps = plan.videoBitrateBps,
                                    vbrFallbackBitrateBps = vbrFallbackBps,
                                    targetAudioBitrateBps = plan.audioBitrateBps.takeIf { it > 0 },
                                    targetFrameRate = targetFrameRate,
                                    useCbrIfSupported = canUseCbr,
                                    highestAvcHighLevel = hwCaps.highestAvcHighLevel,
                                    highestHevcMainLevel = hwCaps.highestHevcMainLevel,
                                    wants10BitHevc = false,
                                    iFrameIntervalSec = targetGopSec,
                                    maxComplexity = hwCaps.maxComplexity,
                                    isTargetSizeMode = plan.isTargetSizeMode
                                )
                            } else null

                            // For 8-bit SDR H.264 Target-Size, prefer CleanHardwareEncoderFactory first
                            // so MediaFormat receives B-frames (KEY_MAX_B_FRAMES), KEY_COMPLEXITY, and
                            // API 31+ BPP-aware QP bounds (which Media3 DefaultEncoderFactory omits),
                            // falling back transparently to DefaultEncoderFactory if rejected.
                            val preferCleanH264Primary = cleanFallback != null &&
                                config.codec == VideoCodecOption.H264 &&
                                plan.isTargetSizeMode
                            TurboEncoderFactory(
                                primaryDelegate = if (preferCleanH264Primary) cleanFallback!! else primary8BitFactory,
                                vbrFallbackDelegate = if (preferCleanH264Primary) primary8BitFactory else vbr8BitFallback,
                                cleanFallbackDelegate = if (preferCleanH264Primary) null else cleanFallback,
                                targetFrameRate = targetFrameRate,
                                targetVideoBitrateBps = plan.videoBitrateBps,
                                vbrFallbackBitrateBps = vbrFallbackBps,
                                targetAudioBitrateBps = plan.audioBitrateBps.takeIf { it > 0 },
                                aacCaps = aacCaps
                            )
                        }
                    }

                    EncoderAttemptMode.CLEAN_MINIMAL_HW,
                    EncoderAttemptMode.SAFE_FPS_FALLBACK -> {
                        val fallbackAdjustedBps = computeVbrFallbackBitrateBps(plan)
                        val cappedBitrate = if (attemptMode == EncoderAttemptMode.SAFE_FPS_FALLBACK) {
                            fallbackAdjustedBps.coerceAtMost(22_000_000)
                        } else {
                            fallbackAdjustedBps.coerceAtMost(24_000_000)
                        }
                        val fallbackVideoSettings = VideoEncoderSettings.Builder()
                            .setBitrate(cappedBitrate)
                            .setiFrameIntervalSeconds(targetGopSec.toFloat())
                            .apply {
                                if (hwCaps.supportsVbr) {
                                    setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                                }
                                if (wants10BitHevc && !sourceIsHdr && safeHevc10Level != null && safeHevc10Level > 0) {
                                    setEncodingProfileLevel(
                                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                                        safeHevc10Level
                                    )
                                }
                            }
                            .build()
                        val audioAndFallbackDelegate = DefaultEncoderFactory.Builder(context)
                            .apply {
                                if (hdrPreferredEncoderSelector != null) {
                                    setVideoEncoderSelector(hdrPreferredEncoderSelector)
                                }
                            }
                            .setRequestedVideoEncoderSettings(fallbackVideoSettings)
                            .setEnableFallback(true)
                            .build()

                        if (wants10BitHevc) {
                            TurboEncoderFactory(
                                primaryDelegate = audioAndFallbackDelegate,
                                vbrFallbackDelegate = null,
                                cleanFallbackDelegate = null,
                                targetFrameRate = targetFrameRate,
                                targetVideoBitrateBps = cappedBitrate,
                                vbrFallbackBitrateBps = cappedBitrate,
                                targetAudioBitrateBps = plan.audioBitrateBps.takeIf { it > 0 },
                                aacCaps = aacCaps,
                                preserveColorInfo = true
                            )
                        } else {
                            val cleanTier3 = CleanHardwareEncoderFactory(
                                context = context,
                                delegate = audioAndFallbackDelegate,
                                preferredCodecName = hwCaps.codecName,
                                videoCapabilities = hwCaps.videoCapabilities,
                                aacCaps = aacCaps,
                                targetVideoMime = videoMime,
                                targetVideoBitrateBps = cappedBitrate,
                                vbrFallbackBitrateBps = cappedBitrate,
                                targetAudioBitrateBps = plan.audioBitrateBps.takeIf { it > 0 },
                                targetFrameRate = targetFrameRate,
                                useCbrIfSupported = false,
                                highestAvcHighLevel = hwCaps.highestAvcHighLevel,
                                highestHevcMainLevel = hwCaps.highestHevcMainLevel,
                                wants10BitHevc = false,
                                iFrameIntervalSec = targetGopSec,
                                maxComplexity = hwCaps.maxComplexity,
                                isTargetSizeMode = plan.isTargetSizeMode
                            )
                            TurboEncoderFactory(
                                primaryDelegate = audioAndFallbackDelegate,
                                vbrFallbackDelegate = null,
                                cleanFallbackDelegate = cleanTier3,
                                targetFrameRate = targetFrameRate,
                                targetVideoBitrateBps = cappedBitrate,
                                vbrFallbackBitrateBps = cappedBitrate,
                                targetAudioBitrateBps = plan.audioBitrateBps.takeIf { it > 0 },
                                aacCaps = aacCaps
                            )
                        }
                    }
                }

                val progressHolder = ProgressHolder()
                var progressPoller: Runnable? = null

                fun stopPolling() {
                    progressPoller?.let { turboHandler.removeCallbacks(it) }
                    progressPoller = null
                }

                val transformerBuilder = Transformer.Builder(context)
                    .setLooper(turboLooper)
                    .setVideoMimeType(videoMime)
                    .setEncoderFactory(encoderFactory)
                    .setMaxDelayBetweenMuxerSamplesMs(30_000L)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            stopPolling()
                            val out10Bit = exportResult.colorInfo?.lumaBitdepth == 10
                            if (usePreEncodedAudio && preEncodedAudioFile != null && videoOnlyTempFile != null) {
                                val muxOk = DirectMediaCodecTranscoder.muxVideoAndAudioFiles(
                                    videoOnlyFile = videoOnlyTempFile,
                                    audioFile = preEncodedAudioFile,
                                    outputFile = outputFile,
                                    cancelFlag = cancelledFlag,
                                    fallbackColorStandard = if (wants10BitHevc) {
                                        resolvedSourceColor.colorStandard
                                    } else {
                                        MediaFormat.COLOR_STANDARD_BT709
                                    },
                                    fallbackColorTransfer = if (wants10BitHevc) {
                                        resolvedSourceColor.colorTransfer
                                    } else {
                                        MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                                    },
                                    fallbackColorRange = if (wants10BitHevc) {
                                        resolvedSourceColor.colorRange
                                    } else {
                                        MediaFormat.COLOR_RANGE_LIMITED
                                    },
                                    fallbackHdrStaticInfo = if (wants10BitHevc) {
                                        resolvedSourceColor.hdrStaticInfo
                                    } else {
                                        null
                                    }
                                )
                                val elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                                if (cancelledFlag.get()) {
                                    completeOnce(
                                        Media3TurboResult(
                                            success = false,
                                            cancelled = true,
                                            elapsedSec = elapsedSec
                                        )
                                    )
                                    return
                                }
                                if (!muxOk) {
                                    completeOnce(
                                        Media3TurboResult(
                                            success = false,
                                            cancelled = false,
                                            isUnsupportedFormat = true,
                                            errorCodeName = "ERROR_CODE_MUXING_FAILED",
                                            errorDetail = "Failed to mux video-only Media3 output with Audio-First AAC track",
                                            elapsedSec = elapsedSec
                                        )
                                    )
                                    return
                                }
                                onProgress(100, elapsedSec, plan.effectiveDurationSec)
                                completeOnce(
                                    Media3TurboResult(
                                        success = true,
                                        elapsedSec = elapsedSec,
                                        outputHasAudio = true,
                                        outputIs10Bit = if (out10Bit) true else null
                                    )
                                )
                                return
                            }
                            val elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                            val hasOutAudio = !media.hasAudio ||
                                (!exportResult.audioMimeType.isNullOrBlank() && exportResult.channelCount > 0)
                            onProgress(100, elapsedSec, plan.effectiveDurationSec)
                            completeOnce(
                                Media3TurboResult(
                                    success = true,
                                    elapsedSec = elapsedSec,
                                    outputHasAudio = hasOutAudio,
                                    outputIs10Bit = if (out10Bit) true else null
                                )
                            )
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            stopPolling()
                            val elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                            if (cancelledFlag.get()) {
                                completeOnce(
                                    Media3TurboResult(
                                        success = false,
                                        cancelled = true,
                                        elapsedSec = elapsedSec
                                    )
                                )
                            } else {
                                completeOnce(
                                    Media3TurboResult(
                                        success = false,
                                        cancelled = false,
                                        isUnsupportedFormat = isUnsupportedFormatException(exportException),
                                        errorCodeName = exportException.errorCodeName,
                                        errorDetail = formatExportExceptionDetail(exportException),
                                        elapsedSec = elapsedSec
                                    )
                                )
                            }
                        }
                    })

                // Keep AAC stream pass-through whenever source is already compatible AAC and re-encode
                // isn't required (including Target-Size pass-through after "Audio Convert Only") so Media3
                // uses lossless transmux instead of AudioSampleExporter (which crashes at 99% EOS and
                // causes a full second hardware encode pass).
                if (shouldConfigureMedia3AudioMimeType(
                        usePreEncodedAudio = usePreEncodedAudio,
                        hasAudio = media.hasAudio,
                        forceAudioReencode = plan.forceAudioReencode,
                        sourceIsAac = plan.sourceIsAac
                    )
                ) {
                    transformerBuilder.setAudioMimeType(MimeTypes.AUDIO_AAC)
                }

                val transformer = transformerBuilder.build()

                val cancelOnTurboLooper: () -> Unit = {
                    if (cancelledFlag.compareAndSet(false, true)) {
                        stopPolling()
                        runCatching { transformer.cancel() }
                        val elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                        completeOnce(
                            Media3TurboResult(
                                success = false,
                                cancelled = true,
                                elapsedSec = elapsedSec
                            )
                        )
                    }
                }
                val cancelBlock: () -> Unit = {
                    if (Looper.myLooper() == turboLooper) {
                        cancelOnTurboLooper()
                    } else if (!turboHandler.post { cancelOnTurboLooper() }) {
                        cancelledFlag.set(true)
                        completeOnce(
                            Media3TurboResult(
                                success = false,
                                cancelled = true,
                                elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                            )
                        )
                    }
                }
                activeCancelAction.set(cancelBlock)

                // Poll progress calmly (~4 Hz -> smoothly interpolated at 120Hz in Draw phase without CPU churn)
                progressPoller = object : Runnable {
                    override fun run() {
                        if (finished.get() || cancelledFlag.get()) return
                        val elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                        val state = runCatching { transformer.getProgress(progressHolder) }
                            .getOrDefault(Transformer.PROGRESS_STATE_UNAVAILABLE)
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            onProgress(progressHolder.progress.coerceIn(0, 99), elapsedSec, plan.effectiveDurationSec)
                        } else {
                            onProgress(-1, elapsedSec, plan.effectiveDurationSec)
                        }
                        if (!finished.get() && !cancelledFlag.get()) {
                            turboHandler.postDelayed(this, 250L)
                        }
                    }
                }

                transformer.start(composition, activeOutputFile.absolutePath)
                turboHandler.postDelayed(progressPoller!!, 120L)
            } catch (t: Throwable) {
                val elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                val isUnsupported = t is ExportException && isUnsupportedFormatException(t) ||
                    t.javaClass.simpleName.contains("Unsupported", ignoreCase = true) ||
                    t.message?.contains("unsupported", ignoreCase = true) == true ||
                    t.message?.contains("UnrecognizedInputFormat", ignoreCase = true) == true
                completeOnce(
                    Media3TurboResult(
                        success = false,
                        cancelled = cancelledFlag.get(),
                        isUnsupportedFormat = isUnsupported,
                        errorCodeName = (t as? ExportException)?.errorCodeName,
                        errorDetail = formatExportExceptionDetail(t),
                        elapsedSec = elapsedSec
                    )
                )
            }
        }

        // Allow early cancellation even before startRunnable initializes Transformer
        activeCancelAction.set {
            cancelledFlag.set(true)
            completeOnce(
                Media3TurboResult(
                    success = false,
                    cancelled = true,
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            )
        }

        cont.invokeOnCancellation {
            cancelActive()
        }

        if (!turboHandler.post(startRunnable)) {
            completeOnce(
                Media3TurboResult(
                    success = false,
                    cancelled = cancelledFlag.get(),
                    errorCodeName = "TURBO_LOOPER_START_FAILED",
                    errorDetail = "Failed to schedule Media3 Transformer on worker Looper",
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            )
        }
    }

    /**
     * Probes real post-rotation display dimensions, exact duration, source total bitrate,
     * HDR transfer/color metadata, and source audio track MIME/bitrate/channels/sample-rate.
     */
    private fun probeSourceTracks(
        context: Context,
        uri: Uri,
        fallbackMedia: MediaInfo
    ): SourceTrackProbe {
        var displayDims: Pair<Int, Int>? = if (fallbackMedia.width != null && fallbackMedia.height != null) {
            fallbackMedia.width to fallbackMedia.height
        } else null
        var durationSec: Double? = fallbackMedia.durationSec
        var totalBitrateBps: Int? = null
        var audioBitrateBps: Int? = fallbackMedia.audioBitrateKbps?.times(1000)
        var audioMime: String? = null
        var audioChannels: Int? = fallbackMedia.audioChannels
        var audioSampleRate: Int? = null
        var videoFps: Double? = fallbackMedia.fps
        var sourceIsHdr: Boolean = fallbackMedia.needsHdrToSdrTonemap
        var sourceIsHlg: Boolean = fallbackMedia.colorTransfer?.lowercase(Locale.US)?.let {
            it.contains("arib-std-b67") || it.contains("hlg")
        } == true
        var sourceColorRangeFull: Boolean = fallbackMedia.colorRange?.lowercase(Locale.US)?.let {
            it == "pc" || it == "jpeg" || it == "full"
        } == true
        var sourceColorStandard: Int? = null
        var sourceColorTransfer: Int? = null
        var sourceColorRange: Int? = null

        val retriever = MediaMetadataRetriever()
        try {
            if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
                retriever.setDataSource(uri.path)
            } else {
                val openedDirect = runCatching {
                    retriever.setDataSource(context, uri)
                    true
                }.getOrDefault(false)
                if (!openedDirect) {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        retriever.setDataSource(pfd.fileDescriptor)
                    }
                }
            }
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (w != null && h != null && w > 0 && h > 0) {
                displayDims = if (rot == 90 || rot == 270) (h to w) else (w to h)
            }
            val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            if (durMs != null && durMs > 0L) {
                durationSec = durMs / 1000.0
            }
            val br = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull()
            if (br != null && br > 0) {
                totalBitrateBps = br
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val mmrTransfer = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull()
                val mmrStandard = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_STANDARD)?.toIntOrNull()
                val mmrRange = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_RANGE)?.toIntOrNull()
                if (mmrStandard != null && mmrStandard > 0) {
                    sourceColorStandard = mmrStandard
                }
                if (mmrTransfer != null && mmrTransfer > 0) {
                    sourceColorTransfer = mmrTransfer
                }
                if (mmrRange == MediaFormat.COLOR_RANGE_FULL || mmrRange == MediaFormat.COLOR_RANGE_LIMITED) {
                    sourceColorRange = mmrRange
                }
                if (mmrTransfer == MediaFormat.COLOR_TRANSFER_ST2084) {
                    sourceIsHdr = true
                } else if (mmrTransfer == MediaFormat.COLOR_TRANSFER_HLG) {
                    sourceIsHdr = true
                    sourceIsHlg = true
                } else if (mmrStandard == MediaFormat.COLOR_STANDARD_BT2020 &&
                    mmrTransfer != MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                ) {
                    sourceIsHdr = true
                }
                if (mmrRange == MediaFormat.COLOR_RANGE_FULL) {
                    sourceColorRangeFull = true
                } else if (mmrRange == MediaFormat.COLOR_RANGE_LIMITED) {
                    sourceColorRangeFull = false
                }
            }
        } catch (_: Throwable) {
            // Fall back to MediaInfo fields
        } finally {
            runCatching { retriever.release() }
        }

        if (totalBitrateBps == null && fallbackMedia.sizeBytes > 0L && durationSec != null && durationSec > 0.5) {
            totalBitrateBps = ((fallbackMedia.sizeBytes * 8.0) / durationSec).roundToInt()
        }

        val extractor = MediaExtractor()
        try {
            if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
                extractor.setDataSource(uri.path!!)
            } else {
                val openedDirect = runCatching {
                    extractor.setDataSource(context, uri, null)
                    true
                }.getOrDefault(false)
                if (!openedDirect) {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        extractor.setDataSource(pfd.fileDescriptor)
                    }
                }
            }
            for (i in 0 until extractor.trackCount) {
                val trackFormat = extractor.getTrackFormat(i)
                val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/") && audioMime == null) {
                    audioMime = mime
                    if (trackFormat.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        val abr = runCatching { trackFormat.getInteger(MediaFormat.KEY_BIT_RATE) }.getOrNull()
                        if (abr != null && abr > 0) audioBitrateBps = abr
                    }
                    if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        val ch = runCatching { trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrNull()
                        if (ch != null && ch > 0) audioChannels = ch
                    }
                    if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        val sr = runCatching { trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrNull()
                        if (sr != null && sr > 0) audioSampleRate = sr
                    }
                } else if (mime.startsWith("video/")) {
                    if (DirectTranscodeMath.isMediaFormatHdr(trackFormat)) {
                        sourceIsHdr = true
                    }
                    if (trackFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                        val cs = runCatching { trackFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD) }.getOrNull()
                        if (cs != null && cs > 0) {
                            sourceColorStandard = cs
                        }
                    }
                    if (trackFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        val ct = runCatching { trackFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()
                        if (ct != null && ct > 0) {
                            sourceColorTransfer = ct
                        }
                        if (ct == MediaFormat.COLOR_TRANSFER_HLG) {
                            sourceIsHlg = true
                        }
                    }
                    if (trackFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                        val cr = runCatching { trackFormat.getInteger(MediaFormat.KEY_COLOR_RANGE) }.getOrNull()
                        if (cr == MediaFormat.COLOR_RANGE_FULL) {
                            sourceColorRangeFull = true
                            sourceColorRange = cr
                        } else if (cr == MediaFormat.COLOR_RANGE_LIMITED) {
                            sourceColorRangeFull = false
                            sourceColorRange = cr
                        }
                    }
                    if (videoFps == null && trackFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        val fps = runCatching { trackFormat.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }
                            .getOrElse { runCatching { trackFormat.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }.getOrNull() }
                        if (fps != null && fps in 1.0..240.0) {
                            videoFps = fps
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Optional refinement only
        } finally {
            runCatching { extractor.release() }
        }

        return SourceTrackProbe(
            displayDims = displayDims,
            durationSec = durationSec,
            sourceTotalBitrateBps = totalBitrateBps,
            sourceAudioBitrateBps = audioBitrateBps,
            sourceAudioMime = audioMime,
            sourceAudioChannels = audioChannels,
            sourceAudioSampleRate = audioSampleRate,
            sourceVideoFps = videoFps,
            sourceIsHdr = sourceIsHdr,
            sourceIsHlg = sourceIsHlg,
            sourceColorRangeFull = sourceColorRangeFull,
            sourceColorStandard = sourceColorStandard,
            sourceColorTransfer = sourceColorTransfer,
            sourceColorRange = sourceColorRange
        )
    }

    /**
     * Queries and caches the device's real hardware video encoder capabilities for [mimeType],
     * including Android 13+ `FEATURE_HdrEditing`, `COLOR_Format32bitABGR2101010`, and highest
     * `HEVCProfileMain10` encoding level.
     */
    private fun queryHardwareVideoEncoderCaps(mimeType: String): HardwareVideoEncoderCaps {
        videoCapsCache[mimeType]?.let { return it }
        val resolved = runCatching {
            val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val hwEncoders = codecList.codecInfos.filter { info ->
                if (!info.isEncoder) return@filter false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isSoftwareOnly) return@filter false
                if (info.name.startsWith("OMX.google.", ignoreCase = true) ||
                    info.name.startsWith("c2.android.", ignoreCase = true)
                ) return@filter false
                info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
            }
            val preferredHwEncoders = hwEncoders.filterNot { info ->
                val lower = info.name.lowercase(Locale.US)
                val isAlias = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isAlias
                isAlias || lower.endsWith(".cq") || lower.contains("low_latency")
            }
            val fallbackEncoder = if (hwEncoders.isEmpty()) {
                codecList.codecInfos.firstOrNull { info ->
                    info.isEncoder && info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
                }
            } else null
            val primaryEncoder = preferredHwEncoders.firstOrNull() ?: hwEncoders.firstOrNull() ?: fallbackEncoder

            if (primaryEncoder == null) {
                return@runCatching HardwareVideoEncoderCaps(null, 100_000, 32_000_000, false, false, false, false, null)
            }

            // Rank hardware 10-bit HEVC encoders strictly so a non-HDR/alias entry appearing early
            // in MediaCodecList never shadows the true HDR-capable ABGR2101010 encoder.
            var hdrCodecName: String? = null
            var bestHdrRank = -1
            var supportsHdrEdit = false
            var supportsAbgr10 = false
            var highestHevc10Level = -1
            var anyHevc10 = false

            if (mimeType == MimeTypes.VIDEO_H265) {
                for (enc in (hwEncoders.ifEmpty { listOf(primaryEncoder) })) {
                    val encCaps = runCatching { enc.getCapabilitiesForType(mimeType) }.getOrNull() ?: continue
                    val main10Levels = encCaps.profileLevels.orEmpty().filter {
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                            it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                                it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
                    }
                    if (main10Levels.isNotEmpty()) {
                        anyHevc10 = true
                        val maxLvl = encCaps.profileLevels.orEmpty()
                            .filter { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
                            .maxOfOrNull { it.level } ?: -1
                        if (maxLvl > highestHevc10Level) {
                            highestHevc10Level = maxLvl
                        }
                        val hasAbgr = encCaps.colorFormats?.contains(0x7F00AAA2) == true
                        val hasHdrFeat = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            encCaps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing)
                        if (hasAbgr) supportsAbgr10 = true
                        if (hasHdrFeat && hasAbgr) supportsHdrEdit = true

                        val capabilityScore = when {
                            hasHdrFeat && hasAbgr -> 4
                            hasAbgr -> 3
                            hasHdrFeat -> 2
                            else -> 1
                        }
                        val isAlias = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && enc.isAlias
                        val lowerName = enc.name.lowercase(Locale.US)
                        val isPreferredEntry = !isAlias &&
                            !lowerName.endsWith(".cq") &&
                            !lowerName.contains("low_latency")
                        val rank = capabilityScore * 2 + if (isPreferredEntry) 1 else 0
                        if (rank > bestHdrRank) {
                            bestHdrRank = rank
                            hdrCodecName = enc.name
                        }
                    }
                }
            }

            val caps = primaryEncoder.getCapabilitiesForType(mimeType)
            val videoCaps = caps?.videoCapabilities
            val encoderCaps = caps?.encoderCapabilities
            val minBr = videoCaps?.bitrateRange?.lower ?: 100_000
            val maxBr = videoCaps?.bitrateRange?.upper ?: 32_000_000
            val supportsCbr = encoderCaps?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true
            val supportsVbr = encoderCaps?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true
            val supports52 = mimeType == MimeTypes.VIDEO_H264 &&
                (caps?.profileLevels?.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh &&
                        it.level >= MediaCodecInfo.CodecProfileLevel.AVCLevel52
                } == true)
            val highestAvcHighLevel = if (mimeType == MimeTypes.VIDEO_H264) {
                caps?.profileLevels.orEmpty()
                    .filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
                    .maxOfOrNull { it.level } ?: -1
            } else -1
            val highestHevcMainLevel = if (mimeType == MimeTypes.VIDEO_H265) {
                caps?.profileLevels.orEmpty()
                    .filter { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain }
                    .maxOfOrNull { it.level } ?: -1
            } else -1
            val maxComplexity = runCatching {
                encoderCaps?.complexityRange?.let { range ->
                    if (range.upper > range.lower) range.upper else null
                }
            }.getOrNull()
            val isMediaTek = isMediaTekHardware(
                hardware = Build.HARDWARE.orEmpty(),
                board = Build.BOARD.orEmpty(),
                manufacturer = Build.MANUFACTURER.orEmpty(),
                socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.orEmpty() else "",
                codecName = primaryEncoder.name
            )

            HardwareVideoEncoderCaps(
                codecName = primaryEncoder.name,
                minBitrateBps = minBr.coerceAtLeast(64_000),
                maxBitrateBps = maxBr.coerceAtLeast(2_000_000),
                supportsCbr = supportsCbr,
                supportsVbr = supportsVbr,
                supportsAvcHighLevel52 = supports52,
                supportsHevc10Bit = anyHevc10,
                videoCapabilities = videoCaps,
                hdrCodecName = hdrCodecName ?: primaryEncoder.name,
                supportsHdrEditing = supportsHdrEdit,
                supportsAbgr2101010 = supportsAbgr10,
                highestHevc10Level = highestHevc10Level,
                isMediaTekEncoder = isMediaTek,
                highestAvcHighLevel = highestAvcHighLevel,
                highestHevcMainLevel = highestHevcMainLevel,
                maxComplexity = maxComplexity
            )
        }.getOrElse {
            HardwareVideoEncoderCaps(null, 100_000, 32_000_000, false, false, false, false, null)
        }
        videoCapsCache[mimeType] = resolved
        return resolved
    }

    private fun defaultAacCaps() = HardwareAudioEncoderCaps(
        minBitrateBps = 32_000,
        maxBitrateBps = 510_000,
        maxChannelCount = 6,
        minSampleRateHz = 8_000,
        maxSampleRateHz = 48_000
    )

    private fun queryAacEncoderCaps(): HardwareAudioEncoderCaps {
        cachedAacCaps?.let { return it }
        val resolved = runCatching {
            val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val aacEncoder = codecList.codecInfos.firstOrNull { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(MimeTypes.AUDIO_AAC, ignoreCase = true) }
            } ?: return@runCatching defaultAacCaps()

            val audioCaps = aacEncoder.getCapabilitiesForType(MimeTypes.AUDIO_AAC)?.audioCapabilities
                ?: return@runCatching defaultAacCaps()
            val minBr = audioCaps.bitrateRange.lower.coerceAtLeast(16_000)
            val maxBr = audioCaps.bitrateRange.upper.coerceAtLeast(128_000)
            val maxCh = audioCaps.maxInputChannelCount.coerceIn(1, 8)
            val srRanges = audioCaps.supportedSampleRateRanges
            val minSr = srRanges?.minOfOrNull { it.lower }?.coerceAtLeast(8_000) ?: 8_000
            val maxSr = srRanges?.maxOfOrNull { it.upper }?.coerceAtLeast(44_100) ?: 48_000

            HardwareAudioEncoderCaps(
                minBitrateBps = minBr,
                maxBitrateBps = maxBr,
                maxChannelCount = maxCh,
                minSampleRateHz = minSr,
                maxSampleRateHz = maxSr
            )
        }.getOrElse { defaultAacCaps() }
        cachedAacCaps = resolved
        return resolved
    }

    private fun isUnsupportedFormatException(ex: ExportException): Boolean {
        return when (ex.errorCode) {
            ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            ExportException.ERROR_CODE_DECODER_INIT_FAILED,
            ExportException.ERROR_CODE_DECODING_FAILED,
            ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED,
            ExportException.ERROR_CODE_ENCODER_INIT_FAILED,
            ExportException.ERROR_CODE_ENCODING_FAILED,
            ExportException.ERROR_CODE_MUXING_FAILED,
            ExportException.ERROR_CODE_MUXING_TIMEOUT,
            ExportException.ERROR_CODE_AUDIO_PROCESSING_FAILED,
            ExportException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED,
            ExportException.ERROR_CODE_FAILED_RUNTIME_CHECK,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            ExportException.ERROR_CODE_UNSPECIFIED -> true
            else -> {
                val msg = buildString {
                    append(ex.errorCodeName)
                    append(' ')
                    append(ex.message.orEmpty())
                    append(' ')
                    append(ex.cause?.javaClass?.simpleName.orEmpty())
                    append(' ')
                    append(ex.cause?.message.orEmpty())
                }
                msg.contains("Unsupported", ignoreCase = true) ||
                    msg.contains("Unrecognized", ignoreCase = true) ||
                    msg.contains("Extractor", ignoreCase = true) ||
                    msg.contains("Codec", ignoreCase = true) ||
                    msg.contains("Format", ignoreCase = true) ||
                    msg.contains("Parser", ignoreCase = true)
            }
        }
    }

    private fun makeEven(value: Int): Int {
        val safe = value.coerceAtLeast(2)
        return if (safe % 2 == 0) safe else safe - 1
    }

    private fun alignDimension(value: Int, alignment: Int, minVal: Int, maxVal: Int): Int {
        val safeAlign = alignment.coerceAtLeast(2)
        val clamped = value.coerceIn(minVal.coerceAtLeast(safeAlign), maxVal.coerceAtLeast(safeAlign))
        val aligned = (clamped / safeAlign) * safeAlign
        return aligned.coerceAtLeast(safeAlign)
    }

    private fun applySafeAudioFormat(
        format: Format,
        targetAudioBitrateBps: Int?,
        aacCaps: HardwareAudioEncoderCaps
    ): Format {
        val builder = format.buildUpon()
        val channels = if (format.channelCount > 0) format.channelCount else 2
        if (targetAudioBitrateBps != null && targetAudioBitrateBps > 0) {
            val safeBr = aacCaps.clampBitrateForChannels(targetAudioBitrateBps, channels)
            builder.setAverageBitrate(safeBr).setPeakBitrate(safeBr)
        }
        if (format.sampleRate > 0) {
            val safeSr = aacCaps.clampSampleRate(format.sampleRate)
            if (safeSr != format.sampleRate) {
                builder.setSampleRate(safeSr)
            }
        }
        return builder.build()
    }

    /**
     * Wraps Media3's [DefaultEncoderFactory] so:
     * 1. `format.frameRate` ALWAYS matches the true post-`FrameDropEffect` output FPS (preventing
     *    hardware CBR/VBR rate controllers from halving bits-per-frame on 60/120 -> 30 FPS or VFR clips).
     * 2. `format.averageBitrate` matches the planned video bitrate.
     * 3. Audio encoding strictly honors the user-selected AAC bitrate clamped to device ceilings.
     * 4. Any CBR init failure falls back in-place to VBR (and optionally [CleanHardwareEncoderFactory])
     *    inside Tier 1 without dropping Media3's scaling or AVC High Profile quality.
     */
    private class TurboEncoderFactory(
        private val primaryDelegate: Codec.EncoderFactory,
        private val vbrFallbackDelegate: Codec.EncoderFactory?,
        private val cleanFallbackDelegate: Codec.EncoderFactory?,
        private val targetFrameRate: Float,
        private val targetVideoBitrateBps: Int,
        private val vbrFallbackBitrateBps: Int,
        private val targetAudioBitrateBps: Int?,
        private val aacCaps: HardwareAudioEncoderCaps,
        private val preserveColorInfo: Boolean = false
    ) : Codec.EncoderFactory {

        private fun prepareVideoFormat(format: Format, bitrateBps: Int): Format {
            val builder = format.buildUpon()
            if (targetFrameRate > 1f) {
                builder.setFrameRate(targetFrameRate)
            }
            if (bitrateBps > 0) {
                builder.setAverageBitrate(bitrateBps)
            }
            // Clear non-HDR ColorInfo ONLY on 8-bit SDR encodes so strict OEM encoders do not
            // reject format negotiation; ALWAYS keep ColorInfo intact for 10-bit HEVC encodes.
            if (!preserveColorInfo && (format.colorInfo == null || !ColorInfo.isTransferHdr(format.colorInfo))) {
                builder.setColorInfo(null)
            }
            return builder.build()
        }

        override fun createForAudioEncoding(format: Format, logSessionId: LogSessionId?): Codec {
            val adjusted = applySafeAudioFormat(format, targetAudioBitrateBps, aacCaps)
            return primaryDelegate.createForAudioEncoding(adjusted, logSessionId)
        }

        override fun createForVideoEncoding(format: Format, logSessionId: LogSessionId?): Codec {
            val primaryFormat = prepareVideoFormat(format, targetVideoBitrateBps)
            return try {
                primaryDelegate.createForVideoEncoding(primaryFormat, logSessionId)
            } catch (primaryErr: Exception) {
                if (vbrFallbackDelegate != null) {
                    val vbrFormat = prepareVideoFormat(format, vbrFallbackBitrateBps)
                    try {
                        return vbrFallbackDelegate.createForVideoEncoding(vbrFormat, logSessionId)
                    } catch (vbrErr: Exception) {
                        if (cleanFallbackDelegate != null) {
                            return cleanFallbackDelegate.createForVideoEncoding(vbrFormat, logSessionId)
                        }
                        throw vbrErr
                    }
                }
                if (cleanFallbackDelegate != null) {
                    return cleanFallbackDelegate.createForVideoEncoding(primaryFormat, logSessionId)
                }
                throw primaryErr
            }
        }

        override fun audioNeedsEncoding(): Boolean = primaryDelegate.audioNeedsEncoding()

        override fun videoNeedsEncoding(): Boolean = primaryDelegate.videoNeedsEncoding()
    }

    /**
     * OEM-safe hardware MediaCodec encoder factory used as an in-place / Tier 3 fallback when
     * strict Qualcomm/Exynos/MTK C2 drivers reject Media3's `operating-rate` or extra keys.
     * Explicitly requests `AVCProfileHigh` (CABAC + 8x8 DCT) for H.264, `HEVCProfileMain` for
     * 8-bit HEVC, exact post-effect `KEY_FRAME_RATE`, and non-realtime `KEY_PRIORITY = 1`
     * (falling back to profile-less only if `MediaCodec.configure()` rejects the profile).
     */
    private class CleanHardwareEncoderFactory(
        private val context: Context,
        private val delegate: Codec.EncoderFactory,
        private val preferredCodecName: String?,
        private val videoCapabilities: MediaCodecInfo.VideoCapabilities?,
        private val aacCaps: HardwareAudioEncoderCaps,
        private val targetVideoMime: String,
        private val targetVideoBitrateBps: Int,
        private val vbrFallbackBitrateBps: Int,
        private val targetAudioBitrateBps: Int?,
        private val targetFrameRate: Float,
        private val useCbrIfSupported: Boolean,
        private val highestAvcHighLevel: Int = -1,
        private val highestHevcMainLevel: Int = -1,
        private val wants10BitHevc: Boolean = false,
        private val iFrameIntervalSec: Int = 2,
        private val maxComplexity: Int? = null,
        private val isTargetSizeMode: Boolean = false
    ) : Codec.EncoderFactory {

        override fun createForAudioEncoding(format: Format, logSessionId: LogSessionId?): Codec {
            val adjusted = applySafeAudioFormat(format, targetAudioBitrateBps, aacCaps)
            return delegate.createForAudioEncoding(adjusted, logSessionId)
        }

        override fun createForVideoEncoding(format: Format, logSessionId: LogSessionId?): Codec {
            // Never strip 10-bit or HDR metadata down to bare 8-bit COLOR_FormatSurface
            if (wants10BitHevc || ColorInfo.isTransferHdr(format.colorInfo)) {
                return delegate.createForVideoEncoding(format, logSessionId)
            }
            val mime = format.sampleMimeType ?: targetVideoMime
            val codecName = preferredCodecName ?: return delegate.createForVideoEncoding(format, logSessionId)
            val vc = videoCapabilities
            val width = if (vc != null) {
                alignDimension(
                    value = format.width.coerceAtLeast(16),
                    alignment = vc.widthAlignment,
                    minVal = vc.supportedWidths.lower,
                    maxVal = vc.supportedWidths.upper
                )
            } else {
                makeEven(format.width.coerceAtLeast(16))
            }
            val height = if (vc != null) {
                alignDimension(
                    value = format.height.coerceAtLeast(16),
                    alignment = vc.heightAlignment,
                    minVal = vc.supportedHeights.lower,
                    maxVal = vc.supportedHeights.upper
                )
            } else {
                makeEven(format.height.coerceAtLeast(16))
            }

            // Always prefer explicit post-FrameDropEffect targetFrameRate over stale input format.frameRate.
            val rawFps = when {
                targetFrameRate > 1f -> targetFrameRate.toDouble()
                format.frameRate > 1f -> format.frameRate.toDouble()
                else -> 30.0
            }
            val safeFps = rawFps.roundToInt().coerceIn(15, 120)

            val configFormat = format.buildUpon()
                .setSampleMimeType(mime)
                .setWidth(width)
                .setHeight(height)
                .setFrameRate(safeFps.toFloat())
                .setAverageBitrate(targetVideoBitrateBps)
                .build()

            // If this hardware encoder rejects portrait dimensions or this size directly, let Media3's
            // DefaultEncoderFactory handle rotation/size fallback cleanly without crashing.
            val sizeSupported = vc == null || runCatching { vc.isSizeSupported(width, height) }.getOrDefault(false)
            if (!sizeSupported) {
                return delegate.createForVideoEncoding(configFormat, logSessionId)
            }

            val preferredProfileLevel = resolveSafeSdrProfileLevel(
                videoMime = mime,
                width = width,
                height = height,
                fps = safeFps,
                highestAvcHighLevel = highestAvcHighLevel,
                highestHevcMainLevel = highestHevcMainLevel
            )
            val h264QualityPlan = computeH264QualityPlan(
                videoMime = mime,
                width = width,
                height = height,
                fps = safeFps,
                videoBitrateBps = if (useCbrIfSupported) targetVideoBitrateBps else vbrFallbackBitrateBps,
                isTargetSizeMode = isTargetSizeMode,
                maxComplexity = maxComplexity
            )

            fun buildMediaFormat(
                bitrateMode: Int?,
                profileLevel: Pair<Int, Int>?,
                bFrames: Int,
                includeQualityExtras: Boolean
            ): MediaFormat {
                val bps = if (bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) {
                    targetVideoBitrateBps
                } else {
                    vbrFallbackBitrateBps
                }
                return MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameIntervalSec.coerceIn(1, 10))
                    setInteger(MediaFormat.KEY_PRIORITY, CODEC_PRIORITY_NON_REALTIME)
                    // Stamp explicit SDR BT.709 colorimetry so players never misinterpret 8-bit outputs
                    // (especially post-tonemap HDR->SDR or 10-bit SDR->8-bit outputs) as BT.601.
                    val ci = format.colorInfo
                    val colorStandard = when (ci?.colorSpace) {
                        C.COLOR_SPACE_BT601 -> MediaFormat.COLOR_STANDARD_BT601_NTSC
                        else -> MediaFormat.COLOR_STANDARD_BT709
                    }
                    val colorRange = when (ci?.colorRange) {
                        C.COLOR_RANGE_FULL -> MediaFormat.COLOR_RANGE_FULL
                        C.COLOR_RANGE_LIMITED -> MediaFormat.COLOR_RANGE_LIMITED
                        else -> MediaFormat.COLOR_RANGE_LIMITED
                    }
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, colorStandard)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, colorRange)
                    if (profileLevel != null) {
                        setInteger(MediaFormat.KEY_PROFILE, profileLevel.first)
                        setInteger(MediaFormat.KEY_LEVEL, profileLevel.second)
                    }
                    if (bitrateMode != null) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
                    }
                    if (h264QualityPlan != null) {
                        applyH264QualityToMediaFormat(
                            format = this,
                            plan = h264QualityPlan,
                            requestedBFrames = if (profileLevel != null) bFrames else 0,
                            includeComplexityAndQp = includeQualityExtras
                        )
                    }
                }
            }

            data class CleanAttempt(
                val bitrateMode: Int?,
                val profileLevel: Pair<Int, Int>?,
                val bFrames: Int,
                val includeQualityExtras: Boolean
            )

            val attempts = buildList {
                if (useCbrIfSupported) {
                    if (preferredProfileLevel != null) add(CleanAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, preferredProfileLevel, 0, false))
                    add(CleanAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, null, 0, false))
                }
                if (preferredProfileLevel != null) {
                    if (h264QualityPlan != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        add(CleanAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel, h264QualityPlan.preferredMaxBFrames, true))
                        add(CleanAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel, h264QualityPlan.fallbackMaxBFrames, true))
                    }
                    if (h264QualityPlan != null) {
                        add(CleanAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel, 0, true))
                    }
                    add(CleanAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, preferredProfileLevel, 0, false))
                }
                add(CleanAttempt(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, null, 0, false))
                if (preferredProfileLevel != null) add(CleanAttempt(null, preferredProfileLevel, 0, false))
                add(CleanAttempt(null, null, 0, false))
            }
            for (attempt in attempts) {
                val isCbr = attempt.bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                val attemptFormat = if (isCbr) {
                    configFormat
                } else {
                    configFormat.buildUpon().setAverageBitrate(vbrFallbackBitrateBps).build()
                }
                val created = runCatching {
                    DefaultCodec(
                        context,
                        attemptFormat,
                        buildMediaFormat(
                            bitrateMode = attempt.bitrateMode,
                            profileLevel = attempt.profileLevel,
                            bFrames = attempt.bFrames,
                            includeQualityExtras = attempt.includeQualityExtras
                        ),
                        codecName,
                        /* isDecoder= */ false,
                        /* outputSurface= */ null
                    )
                }.getOrNull()
                if (created != null) return created
            }
            return delegate.createForVideoEncoding(configFormat, logSessionId)
        }

        override fun audioNeedsEncoding(): Boolean = delegate.audioNeedsEncoding()

        override fun videoNeedsEncoding(): Boolean = true
    }

    /**
     * Zero-cost unity AudioProcessor that ensures Media3 re-encodes AAC audio at our exact
     * target bitrate instead of silently transmuxing a higher-bitrate source AAC track.
     */
    private class ForceAudioEncodeProcessor : BaseAudioProcessor() {
        override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            return inputAudioFormat
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val remaining = inputBuffer.remaining()
            if (remaining <= 0) return
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
        }
    }

    /**
     * Lightweight OpenGL ES 2.0/3.0 post-tonemap restoration effect attached ONLY when Media3
     * Transformer itself tone-maps HDR -> 8-bit SDR (Hardsub overlay jobs or DirectMediaCodec fallback).
     *
     * CRITICAL: Media3 `DefaultVideoFrameProcessor` runs custom `GlEffect`s in
     * `WORKING_COLOR_SPACE_LINEAR` (optical linear BT.709 RGB) and applies the output OETF
     * (`gamma22Oetf`) in `FinalShaderProgramWrapper` AFTER all effects. Therefore this shader MUST
     * operate purely in linear optical light — never applying `pow(src.rgb, 2.2)` on already-linear
     * pixels and never applying an OETF before `FinalShaderProgramWrapper`.
     *
     * Compensates for Media3's internal `sdrMaxLuminance = 500.0` dimming and green-channel
     * saturation loss with a smooth linear exposure lift, hue-preserving linear saturation restore,
     * and soft highlight rolloff before subtitle overlay compositing.
     */
    private class Media3HdrSdrRestoreGlEffect : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): BaseGlShaderProgram {
            return Media3HdrSdrRestoreShaderProgram(useHdr)
        }
    }

    internal fun media3HdrSdrRestoreFragmentShaderForTest(): String =
        Media3HdrSdrRestoreShaderProgram.FRAGMENT_SHADER

    private class Media3HdrSdrRestoreShaderProgram(
        useHdr: Boolean
    ) : BaseGlShaderProgram(
        /* useHighPrecisionColorComponents = */ useHdr,
        /* texturePoolCapacity = */ 1
    ) {
        private val glProgram: GlProgram = try {
            GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
                )
            }
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(inputWidth, inputHeight)

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, /* texUnitIndex = */ 0)
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e, presentationTimeUs)
            }
        }

        override fun release() {
            super.release()
            try {
                glProgram.delete()
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            }
        }

        companion object {
            private const val VERTEX_SHADER = """
                attribute vec4 aFramePosition;
                varying vec2 vTexSamplingCoord;
                void main() {
                    gl_Position = aFramePosition;
                    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
                }
            """

            internal const val FRAGMENT_SHADER = """
                precision highp float;
                uniform sampler2D uTexSampler;
                varying vec2 vTexSamplingCoord;

                void main() {
                    vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
                    // Media3 passes optical linear BT.709 RGB in WORKING_COLOR_SPACE_LINEAR.
                    vec3 lin = max(src.rgb, vec3(0.0));
                    float y = dot(lin, vec3(0.2126, 0.7152, 0.0722));
                    if (y > 1e-6) {
                        float yc = pow(clamp(y, 0.0, 1.0), 1.05);
                        float yOut = (2.15 * yc) / (1.0 + 1.15 * yc);
                        vec3 scaled = lin * (yOut / y);
                        float y2 = dot(scaled, vec3(0.2126, 0.7152, 0.0722));
                        vec3 sat = vec3(y2) + (scaled - vec3(y2)) * 1.12;
                        float peak = max(sat.r, max(sat.g, sat.b));
                        if (peak > 1.0) {
                            float t = clamp((peak - 0.90) / (peak - 0.90 + 0.15), 0.0, 1.0);
                            sat = mix(sat, vec3(y2), t * 0.25);
                            float p2 = max(sat.r, max(sat.g, sat.b));
                            if (p2 > 1.0) sat /= p2;
                        }
                        lin = clamp(sat, 0.0, 1.0);
                    }
                    // Output linear optical BT.709 RGB; FinalShaderProgramWrapper applies OETF once.
                    gl_FragColor = vec4(lin, src.a);
                }
            """
        }
    }
}
