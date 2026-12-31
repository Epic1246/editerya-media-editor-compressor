package com.editerya.data

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.metrics.LogSessionId
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.ColorInfo
import androidx.media3.common.Effect
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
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
import androidx.media3.transformer.TransformationRequest
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.google.common.collect.ImmutableList
import com.editerya.domain.BitDepthOption
import com.editerya.domain.FfmpegMath
import com.editerya.domain.FpsOption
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
    val outputIs10Bit: Boolean? = null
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
    val stressTier: Int = 0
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
    val highestHevc10HdrLevel: Int = -1,
    val supportsPqHdrEditing: Boolean = supportsHdrEditing,
    val supportsHlgHdrEditing: Boolean = supportsHdrEditing,
    val isMediaTekEncoder: Boolean = false,
    val highestAvcHighLevel: Int = -1,
    val highestHevcMainLevel: Int = -1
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

    /**
     * Matches Media3 1.11.1 `EncoderUtil.isHdrEditingSupported()` per transfer curve (`ST2084` PQ
     * requires `HEVCProfileMain10HDR10` + `FEATURE_HdrEditing`; `HLG` requires `HEVCProfileMain10`
     * + `FEATURE_HdrEditing`/`FEATURE_HlgEditing`).
     */
    fun supportsMedia3HdrEditingForTransfer(colorTransfer: Int?): Boolean = when (colorTransfer) {
        DirectTranscodeMath.COLOR_TRANSFER_ST2084 -> supportsPqHdrEditing
        DirectTranscodeMath.COLOR_TRANSFER_HLG -> supportsHlgHdrEditing
        else -> supportsHdrEditing
    }
}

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
    val sourceHasExplicitHdrTransfer: Boolean = false,
    val sourceColorTransfer: Int? = null,
    val sourceColorStandard: Int? = null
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

    private const val LOG_TAG = "EditeryaTurbo"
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

    internal fun computeVbrFallbackBitrateBps(plan: TurboBitratePlan): Int {
        if (!plan.isTargetSizeMode || !plan.useCbr) return plan.videoBitrateBps
        val vbrFactor = if (plan.stressTier >= 2) 0.93 else 0.95
        return (plan.videoBitrateBps * vbrFactor).roundToInt().coerceAtLeast(64_000)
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
     * requested MB limit (e.g. < 20 MB, < 25 MB, < 100 MB) without wasting unnecessary margin,
     * strictly honoring the user's chosen audio bitrate while staying inside hardware encoder ceilings.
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
            val defAb = FfmpegMath.defaultAudioBitrateForTwoPass(targetMb)
            val rawReqAudioKbps = if (!media.hasAudio) 0 else FfmpegMath.normalizeAudioBitrate(config.audioBitrateInput, defAb)
            val safeReqAudioBps = if (!media.hasAudio) {
                0
            } else {
                aacCaps.clampBitrateForChannels(rawReqAudioKbps * 1000, channels)
            }

            // Copy AAC directly ONLY when source AAC is already at or below the user's requested bitrate
            // (zero CPU cost, zero extra MB surprise). Otherwise encode at the user's exact bitrate.
            val canPassThroughAac = media.hasAudio &&
                sourceIsAac &&
                probe.sourceAudioBitrateBps != null &&
                probe.sourceAudioBitrateBps in 16_000..(safeReqAudioBps + 12_000)

            val forceAudioReencode = media.hasAudio && !canPassThroughAac
            val effectiveAudioBps = when {
                !media.hasAudio -> 0
                canPassThroughAac -> probe.sourceAudioBitrateBps!!
                else -> safeReqAudioBps
            }

            // Strict decimal MB target (20 MB = 20,000,000 bytes = 19.07 MiB) satisfies Discord, Gmail,
            // WhatsApp, and Android file managers without ever crossing the MB threshold, while using
            // realistic MP4 mux overhead (1.2% + 48 KB) and tight CBR/VBR rate-control margins so
            // hardware encodes do not needlessly sacrifice 10–20% of their visual bitrate budget.
            val strictTargetBytes = targetMb * 1_000_000.0
            val muxOverheadBytes = strictTargetBytes * 0.012 + 48_000.0

            // Evaluate bitrate stress against actual encoded resolution & FPS so ONLY high-res
            // ignored-warning or extreme low-bitrate encodes receive 1–3 extra margin notches.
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

            // In extreme starvation (Tiers 5–6) where audio alone chokes video below 120 kbps,
            // take initiative to trim audio share so video + audio physically fits under target MB.
            val totalBudgetBps = ((strictTargetBytes - muxOverheadBytes) * 8.0 / effectiveDurationSec)
                .coerceAtLeast(0.0)
            val finalAudioBps = if (
                stress.tier >= 5 &&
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

            val audioBytes = (finalAudioBps / 8.0) * effectiveDurationSec
            val baseAvailableVideoBytes = (strictTargetBytes - muxOverheadBytes - audioBytes)
                .coerceAtLeast(effectiveDurationSec * 8_000.0)
            val availableVideoBytes = if (stress.tier >= 3) {
                baseAvailableVideoBytes
            } else {
                baseAvailableVideoBytes.coerceAtLeast(effectiveDurationSec * 12_500.0)
            }

            // Hardware 1-pass CBR tracks target bitrate tightly (~1–2%); VBR needs a slightly wider
            // cushion on complex scenes and is also forced on MediaTek where hardware CBR is unreliable.
            // Tiny 1–2 MB targets and starved high-res scenarios keep targeted headroom without
            // over-slashing bitrate on already tight low-BPP videos.
            val useCbr = hwCaps.supportsCbr && !hwCaps.isMediaTekEncoder
            val baseMargin = if (useCbr) 0.980 else 0.925
            val smallTargetNotch = when {
                targetMb <= 1.0 + 1e-6 -> 0.030
                targetMb <= 2.0 + 1e-6 -> 0.015
                else -> 0.0
            }
            val effectiveStressDrop = if (useCbr) {
                stress.turboExtraMarginDrop * 0.55
            } else {
                stress.turboExtraMarginDrop * 0.75
            }
            val hwRateControlMargin = (baseMargin - smallTargetNotch - effectiveStressDrop)
                .coerceAtLeast(0.78)
            val rawVideoBps = ((availableVideoBytes * hwRateControlMargin * 8.0) / effectiveDurationSec).roundToInt()

            // Protect Qualcomm/Exynos/MTK encoders (e.g. AVC Level 5.1) from extreme bitrates on short clips
            val codecHardCeiling = if (config.codec == VideoCodecOption.H264) 28_000_000 else 34_000_000
            val hwCeiling = minOf(hwCaps.maxBitrateBps, codecHardCeiling).coerceAtLeast(2_000_000)
            val shortClipCap = probe.sourceTotalBitrateBps
                ?.takeIf { it > 400_000 }
                ?.let { maxOf((it * 1.15).roundToInt(), 16_000_000) }
                ?: hwCeiling

            val minVideoFloorBps = if (stress.tier >= 3) 64_000 else 100_000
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
                stressTier = stress.tier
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
     * Pure-Kotlin zero-JNI parser for HEVC 10-bit vs 8-bit bit depth / profile directly from
     * `MediaFormat` `"csd-0"` bytes:
     * 1. ISO/IEC 14496-15 `HEVCDecoderConfigurationRecord` (`hvcC`, emitted by Android
     *    `MPEG4Extractor` on MP4 files without setting `KEY_PROFILE`).
     * 2. Annex-B HEVC parameter sets (`00 00 01` / `00 00 00 01`, emitted by
     *    `MediaCodec.outputFormat` at `INFO_OUTPUT_FORMAT_CHANGED` on Frame 0).
     */
    internal fun parseHevcCsdIsTenBit(bytes: ByteArray): Boolean? {
        if (bytes.isEmpty()) return null
        // 1) ISO/IEC 14496-15 hvcC: configurationVersion == 1, header length >= 22 bytes
        if (bytes.size >= 22 && bytes[0] == 1.toByte()) {
            val generalProfileIdc = bytes[1].toInt() and 0x1F
            val bitDepthLuma = 8 + (bytes[17].toInt() and 0x07)
            if (bitDepthLuma >= 10 || generalProfileIdc == 2) {
                return true
            }
            if (bitDepthLuma == 8 && (generalProfileIdc == 1 || generalProfileIdc == 3)) {
                return false
            }
            return null
        }

        // 2) Annex-B HEVC NAL units: locate SPS (nal_unit_type == 33) and inspect profile_tier_level
        var i = 0
        while (i + 3 < bytes.size) {
            val startCodeLen = when {
                bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 1.toByte() -> 3
                i + 4 < bytes.size &&
                    bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() &&
                    bytes[i + 2] == 0.toByte() && bytes[i + 3] == 1.toByte() -> 4
                else -> 0
            }
            if (startCodeLen == 0) {
                i++
                continue
            }
            val nalStart = i + startCodeLen
            if (nalStart + 3 >= bytes.size) break
            val nalUnitType = ((bytes[nalStart].toInt() and 0xFF) ushr 1) and 0x3F
            if (nalUnitType == 33) {
                // Skip 2-byte HEVC NAL header and unescape first 2 RBSP bytes (handling 00 00 03)
                val rbsp = IntArray(2)
                var rbspCount = 0
                var pos = nalStart + 2
                var zeroRun = 0
                while (pos < bytes.size && rbspCount < 2) {
                    val b = bytes[pos].toInt() and 0xFF
                    if (zeroRun >= 2 && b == 0x03) {
                        zeroRun = 0
                        pos++
                        continue
                    }
                    rbsp[rbspCount++] = b
                    zeroRun = if (b == 0) zeroRun + 1 else 0
                    pos++
                }
                if (rbspCount == 2) {
                    val generalProfileIdc = rbsp[1] and 0x1F
                    return when (generalProfileIdc) {
                        2 -> true // HEVC Main 10
                        1, 3 -> false // HEVC Main / Main Still Picture (8-bit)
                        else -> null
                    }
                }
            }
            i = nalStart + 1
        }
        return null
    }

    internal fun evaluateExtractorTenBitFormat(fmt: MediaFormat): Boolean? {
        val mime = runCatching { fmt.getString(MediaFormat.KEY_MIME) }.getOrNull() ?: return null
        if (!mime.startsWith("video/")) return null
        val profile = if (fmt.containsKey(MediaFormat.KEY_PROFILE)) {
            runCatching { fmt.getInteger(MediaFormat.KEY_PROFILE) }.getOrNull()
        } else null
        if (mime.equals(MimeTypes.VIDEO_H265, ignoreCase = true) && profile != null) {
            return profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
        }
        if (mime.equals(MimeTypes.VIDEO_H265, ignoreCase = true) && fmt.containsKey("csd-0")) {
            val csdBytes = runCatching {
                fmt.getByteBuffer("csd-0")?.let { buf ->
                    val dup = buf.duplicate()
                    dup.rewind()
                    ByteArray(dup.remaining()).also { dup.get(it) }
                }
            }.getOrNull()
            if (csdBytes != null) {
                parseHevcCsdIsTenBit(csdBytes)?.let { return it }
            }
        }
        // When both KEY_PROFILE and csd-0 are missing (even if HDR color tags are present), return
        // null so verifyTenBitSatisfied falls back to FfmpegEngine.probeEncodedOutput() for
        // authoritative pix_fmt / profile verification instead of assuming 10-bit.
        return null
    }

    /**
     * Routes [DirectMediaCodecTranscoder] FIRST on Android 13+ with `COLOR_Format32bitABGR2101010`
     * whenever Media3 Transformer 1.11.1 cannot preserve 10-bit / HDR cleanly:
     * 1. 10-bit non-HDR-transfer videos (10-bit SDR / 4K BT.2020-primaries SDR / partial-tag HEVC
     *    Main 10): Media3 only activates 10-bit EGL when `ColorInfo.isTransferHdr()` is true and
     *    otherwise downgrades to 8-bit `RGBA_8888`.
     * 2. Explicit PQ/HLG HDR videos (non-Dolby-Vision) when the device fails Media3's strict
     *    `EncoderUtil.isHdrEditingSupported()` gate (`FEATURE_HdrEditing` + exact HDR profile) OR
     *    when the container lacks Android `KEY_COLOR_TRANSFER` (`!probeHasExplicitHdrTransfer`,
     *    common on VP9/MKV/WebM): Media3 would otherwise silently downgrade to 8-bit SDR all the
     *    way to 100%, fail 10-bit verification, reset to 0%, and trigger a double encode.
     * Hardsub overlays, Dolby Vision, 8-bit encodes, and pre-API-33 devices stay on Media3 FIRST.
     */
    internal fun shouldPreferDirectForTenBit(
        wants10BitHevc: Boolean,
        sourceHasExplicitHdrTransfer: Boolean,
        hasHardsubOverlay: Boolean,
        supportsAbgr2101010: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
        media3SupportsSourceHdrEditing: Boolean = true,
        probeHasExplicitHdrTransfer: Boolean = sourceHasExplicitHdrTransfer,
        isDolbyVision: Boolean = false
    ): Boolean {
        if (!wants10BitHevc || hasHardsubOverlay || !supportsAbgr2101010 || sdkInt < Build.VERSION_CODES.TIRAMISU) {
            return false
        }
        if (!sourceHasExplicitHdrTransfer) {
            return true
        }
        return !isDolbyVision && (!media3SupportsSourceHdrEditing || !probeHasExplicitHdrTransfer)
    }

    /**
     * Routes [DirectMediaCodecTranscoder] FIRST as Tier 1 for ALL 8-bit SDR targets (both 8-bit H.264
     * and 8-bit H.265 `hevc8`, i.e. `wants10BitHevc == false`) whenever the source is real PQ/HLG HDR
     * or wide-gamut BT.2020 SDR (including 4K 10-bit `bt709/unknown/unknown`), excluding Hardsub
     * overlays and Dolby Vision. Normal 8-bit SDR (`PASSTHROUGH`) and all 10-bit HEVC runs stay untouched.
     */
    internal fun shouldPreferDirectForEightBitColorMapping(
        wants10BitHevc: Boolean,
        shaderColorMode: ShaderColorMode,
        hasHardsubOverlay: Boolean,
        isDolbyVision: Boolean = false
    ): Boolean =
        !wants10BitHevc &&
            !hasHardsubOverlay &&
            !isDolbyVision &&
            shaderColorMode != ShaderColorMode.PASSTHROUGH

    /**
     * Selects Media3 Transformer's Composition HDR mode:
     * - 10-bit HEVC (`wants10BitHevc == true`): ALWAYS `HDR_MODE_KEEP_HDR`.
     * - Dolby Vision on API 31+ Tier 1 (`OPTIMIZED_HW`): `HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC`
     *   so hardware DV decoders can apply RPU metadata (falling back to OpenGL on Tier 3).
     * - All other 8-bit SDR fallback/Hardsub runs: `HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL`
     *   instead of inconsistent OEM MediaCodec decoder tone-mapping.
     */
    internal fun resolveMedia3HdrMode(
        wants10BitHevc: Boolean,
        isOptimizedAttempt: Boolean,
        isDolbyVision: Boolean = false,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Int = when {
        wants10BitHevc ->
            Composition.HDR_MODE_KEEP_HDR
        isDolbyVision && isOptimizedAttempt && sdkInt >= Build.VERSION_CODES.S ->
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
        else ->
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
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
         * Pure-Android zero-JNI 10-bit HEVC verification via MediaExtractor (`KEY_PROFILE` +
         * ISO/IEC 14496-15 `hvcC` / Annex-B HEVC SPS `"csd-0"`) so the isolated `:turbo` process
         * verifies 10-bit outputs in <2ms without loading 40 MB of FFmpegKit/FFprobeKit JNI.
         * Returns `null` only when both `KEY_PROFILE` and `"csd-0"` are absent/ambiguous so
         * `verifyTenBitSatisfied` falls back to `FfmpegEngine.probeEncodedOutput()`.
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
                    val probed = evaluateExtractorTenBitFormat(fmt)
                    if (probed != null) return probed
                    if (DirectTranscodeMath.isMediaFormatHdr(fmt)) {
                        return null
                    }
                }
                null
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { extractor.release() }
            }
        }

        suspend fun verifyTenBitSatisfied(
            attempt: Media3TurboResult,
            effectiveDurationSec: Double
        ): Media3TurboResult {
            if (!attempt.success || !wants10BitHevc) return attempt
            if (attempt.outputIs10Bit == true) {
                onProgress(100, attempt.elapsedSec, effectiveDurationSec)
                return attempt
            }
            val extractor10Bit = probeTenBitViaExtractor(outputFile)
            if (extractor10Bit != null) {
                return if (extractor10Bit) {
                    val verified = attempt.copy(outputIs10Bit = true)
                    onProgress(100, verified.elapsedSec, effectiveDurationSec)
                    verified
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
                val verified = attempt.copy(
                    outputIs10Bit = true,
                    outputHasAudio = probed?.hasReadableAudioSamples ?: attempt.outputHasAudio
                )
                onProgress(100, verified.elapsedSec, effectiveDurationSec)
                verified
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

        val sourceHasExplicitHdrTransfer = probe.sourceHasExplicitHdrTransfer || media.hasExplicitHdrTransfer
        val effectiveHdrTransfer = probe.sourceColorTransfer ?: when (media.colorTransfer?.trim()?.lowercase(Locale.US)) {
            "smpte2084" -> DirectTranscodeMath.COLOR_TRANSFER_ST2084
            "arib-std-b67" -> DirectTranscodeMath.COLOR_TRANSFER_HLG
            else -> null
        }
        val isDolbyVision = media.videoCodec?.lowercase(Locale.US) in setOf("dolbyvision", "dvhe", "dvh1") ||
            media.videoProfile?.lowercase(Locale.US)?.contains("dolby") == true
        val sourceIsHighBitDepth = media.bitDepthIn == "10bit" || media.bitDepthIn == "12bit"
        val media3SupportsSourceHdrEditing = if (sourceHasExplicitHdrTransfer) {
            hwCaps.supportsMedia3HdrEditingForTransfer(effectiveHdrTransfer)
        } else {
            true
        }
        val directShaderColorMode = DirectTranscodeMath.resolveShaderColorMode(
            wants10BitHevc = wants10BitHevc,
            sourceColorStandard = probe.sourceColorStandard,
            sourceColorTransfer = probe.sourceColorTransfer,
            hintPrimaries = media.colorPrimaries,
            hintTransfer = media.colorTransfer,
            hintSpace = media.colorSpace,
            sourceCodedWidth = probe.displayDims?.first ?: media.width ?: 0,
            sourceCodedHeight = probe.displayDims?.second ?: media.height ?: 0,
            sourceIsHighBitDepth = sourceIsHighBitDepth,
            isDolbyVision = isDolbyVision
        )
        val preferDirectFirst = shouldPreferDirectForTenBit(
            wants10BitHevc = wants10BitHevc,
            sourceHasExplicitHdrTransfer = sourceHasExplicitHdrTransfer,
            hasHardsubOverlay = hasHardsubOverlay,
            supportsAbgr2101010 = hwCaps.supportsAbgr2101010,
            media3SupportsSourceHdrEditing = media3SupportsSourceHdrEditing,
            probeHasExplicitHdrTransfer = probe.sourceHasExplicitHdrTransfer,
            isDolbyVision = isDolbyVision
        ) || shouldPreferDirectForEightBitColorMapping(
            wants10BitHevc = wants10BitHevc,
            shaderColorMode = directShaderColorMode,
            hasHardsubOverlay = hasHardsubOverlay,
            isDolbyVision = isDolbyVision
        )

        val attempt1: Media3TurboResult
        val attempt2: Media3TurboResult
        val fallbackPlan: TurboBitratePlan

        if (preferDirectFirst) {
            // Tier 1: Direct true 10-bit EGL RGBA_1010102 + COLOR_Format32bitABGR2101010 +
            // explicit Main10/Main10HDR10 profile & level + matched decoder/encoder/muxer color metadata.
            val rawDirect1 = executeDirectAttempt(
                context = context,
                media = media,
                sourceUri = sourceUri,
                probe = probe,
                hwCaps = hwCaps,
                plan = plan,
                config = config,
                videoMime = videoMime,
                outputFile = outputFile,
                useCbr = plan.useCbr && hwCaps.supportsCbr && !hwCaps.isMediaTekEncoder,
                dropTo30Fps = false,
                onProgress = onProgress
            )
            attempt1 = verifyTenBitSatisfied(rawDirect1, plan.effectiveDurationSec)
            if (attempt1.success || attempt1.cancelled) {
                return attempt1
            }

            onProgress(-1, 0.0, plan.effectiveDurationSec)
            runCatching { if (outputFile.exists()) outputFile.delete() }
            delay(450L)

            fallbackPlan = if (media.hasAudio && plan.sourceIsAac && !plan.forceAudioReencode) {
                plan.copy(forceAudioReencode = true)
            } else {
                plan
            }

            // Tier 2 fallback: Media3 Transformer optimized hardware pipeline
            val rawMedia3Fallback = executeSingleAttempt(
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
                onProgress = onProgress
            )
            attempt2 = verifyTenBitSatisfied(rawMedia3Fallback, fallbackPlan.effectiveDurationSec)
            if (attempt2.success || attempt2.cancelled) {
                return attempt2
            }
        } else {
            // Tier 1: Optimized Media3 hardware pipeline (CBR for target-size, 2s GOP, safe 4K & 10-bit negotiation)
            val rawAttempt1 = executeSingleAttempt(
                context = context,
                media = media,
                sourceUri = sourceUri,
                probe = probe,
                hwCaps = hwCaps,
                aacCaps = aacCaps,
                plan = plan,
                config = config,
                outputFile = outputFile,
                attemptMode = EncoderAttemptMode.OPTIMIZED_HW,
                onProgress = onProgress
            )
            attempt1 = verifyTenBitSatisfied(rawAttempt1, plan.effectiveDurationSec)
            if (attempt1.success || attempt1.cancelled) {
                return attempt1
            }
            if (attempt1.errorCodeName != "ERROR_CODE_10BIT_NOT_PRESERVED" && !isRecoverableAttemptError(attempt1)) {
                return attempt1
            }

            // Wait for Qualcomm/OEM C2 HAL (e.g. vendor.qti.media.c2) to finish asynchronously
            // releasing Attempt 1's 4K VPU session + EGL surface before launching fallback tier.
            onProgress(-1, 0.0, plan.effectiveDurationSec)
            runCatching { if (outputFile.exists()) outputFile.delete() }
            delay(450L)

            // If Tier 1 attempted AAC pass-through/transmux (e.g. on an FFmpeg-preconverted AAC MP4
            // matching the target bitrate) and failed, force clean audio re-encoding on fallback tiers
            // so any MP4 edit-list / muxer transmux incompatibility never falsely fails the video track!
            fallbackPlan = if (media.hasAudio && plan.sourceIsAac && !plan.forceAudioReencode) {
                plan.copy(forceAudioReencode = true)
            } else {
                plan
            }

            // Tier 2: Direct native Android MediaExtractor -> MediaCodec HW Decoder -> OpenGL ES 2.0/3.0 Surface ->
            // MediaCodec HW Encoder -> MediaMuxer. Skipped for Hardsub overlay jobs so subtitles are NEVER dropped.
            attempt2 = if (!hasHardsubOverlay) {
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
                    onProgress = onProgress
                )
                val verified2 = verifyTenBitSatisfied(rawAttempt2, fallbackPlan.effectiveDurationSec)
                if (verified2.success || verified2.cancelled) {
                    return verified2
                }
                verified2
            } else {
                attempt1
            }
        }

        val needsOpenGlHdrPipeline = hasHardsubOverlay ||
            attempt1.errorCodeName == DirectMediaCodecTranscoder.ERROR_HDR_NEEDS_OPENGL ||
            attempt2.errorCodeName == DirectMediaCodecTranscoder.ERROR_HDR_NEEDS_OPENGL

        // Tier 3: Try either Media3 OpenGL pipeline (keeping HDR/10-bit if 10-bit was selected!)
        // or Direct MediaCodec 30 FPS VBR fallback (if 4K60 exceeded the VPU rate ceiling).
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
                onProgress = onProgress
            )
            val attempt3Direct30 = verifyTenBitSatisfied(rawAttempt3Direct30, fallbackPlan.effectiveDurationSec)
            if (attempt3Direct30.success || attempt3Direct30.cancelled) {
                return attempt3Direct30
            }
            onProgress(-1, 0.0, fallbackPlan.effectiveDurationSec)
            runCatching { if (outputFile.exists()) outputFile.delete() }
            delay(400L)
        }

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
            attemptMode = if (canTryFpsFallback) EncoderAttemptMode.SAFE_FPS_FALLBACK else EncoderAttemptMode.CLEAN_MINIMAL_HW,
            onProgress = onProgress
        )
        val attemptMedia3OpenGl = verifyTenBitSatisfied(rawAttemptMedia3OpenGl, fallbackPlan.effectiveDurationSec)
        if (attemptMedia3OpenGl.success || attemptMedia3OpenGl.cancelled) {
            return attemptMedia3OpenGl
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
                outputIs10Bit = false
            )
        }
        if (preferDirectFirst && attempt1.errorCodeName == DirectMediaCodecTranscoder.ERROR_HDR_NEEDS_OPENGL) {
            return attemptMedia3OpenGl
        }
        return attempt1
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
            val sourceIsHighBitDepth = media.bitDepthIn == "10bit" || media.bitDepthIn == "12bit"
            val isDolbyVision = media.videoCodec?.lowercase(Locale.US) in setOf("dolbyvision", "dvhe", "dvh1") ||
                media.videoProfile?.lowercase(Locale.US)?.contains("dolby") == true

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
                highestHevc10HdrLevel = hwCaps.highestHevc10HdrLevel,
                vbrFallbackBitrateBps = computeVbrFallbackBitrateBps(plan),
                sourceColorPrimaries = media.colorPrimaries,
                sourceColorTransfer = media.colorTransfer,
                sourceColorSpace = media.colorSpace,
                sourceColorRange = media.colorRange,
                sourceIsHighBitDepth = sourceIsHighBitDepth,
                sourceHdrMasterDisplay = media.hdrMasterDisplay,
                sourceHdrMaxCll = media.hdrMaxCll,
                isDolbyVision = isDolbyVision,
                reportCompletionAs100 = !wants10BitHevc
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

    private fun isRecoverableAttemptError(result: Media3TurboResult): Boolean {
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
            "ERROR_CODE_UNSPECIFIED"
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
        onProgress: (percent: Int, elapsedSec: Double, effectiveDurationSec: Double) -> Unit
    ): Media3TurboResult = suspendCancellableCoroutine { cont ->
        val finished = AtomicBoolean(false)
        val cancelledFlag = AtomicBoolean(false)
        val startUptimeMs = SystemClock.elapsedRealtime()
        // Keep neutral Linux priority (nice 0) so OEM/Honor PowerHAL never restricts this Looper's cpuset.
        val turboThread = HandlerThread("FFmpegMedia3Turbo", Process.THREAD_PRIORITY_DEFAULT).apply {
            start()
        }
        val turboLooper = turboThread.looper
        val turboHandler = Handler(turboLooper)

        fun completeOnce(result: Media3TurboResult) {
            if (finished.compareAndSet(false, true)) {
                activeCancelAction.set(null)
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

                // Attach unity AudioProcessor ONLY when source is ALREADY AAC and we must re-encode it
                // to the user's exact target bitrate (or when recovering from a Tier 1 failure so any
                // FFmpeg-muxed AAC edit-list/transmux incompatibility is cleanly re-encoded).
                val audioProcessors: List<AudioProcessor> = if (
                    media.hasAudio &&
                    plan.sourceIsAac &&
                    (plan.forceAudioReencode || attemptMode != EncoderAttemptMode.OPTIMIZED_HW)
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
                    .setRemoveAudio(!media.hasAudio)
                    .setEffects(effects)
                    .build()

                // 3. Configure Composition with strict 10-bit preservation & resilient HDR->SDR handling:
                // - Whenever H.265 10-bit was chosen AND the device supports 10-bit HEVC, ALWAYS keep
                //   HDR_MODE_KEEP_HDR across every Media3 tier (never silently downgrade 10-bit to 8-bit!).
                // - When 8-bit was chosen: use deterministic OpenGL ES 3.0 GPU tone-mapping instead of
                //   inconsistent OEM MediaCodec tone-mapping (keeping MediaCodec on Tier 1 only for
                //   Dolby Vision where hardware DV RPU decoding is required).
                val wants10BitHevc = config.codec == VideoCodecOption.H265 &&
                    config.bitDepth == BitDepthOption.BIT_10 &&
                    hwCaps.supportsHevc10Bit
                val sourceIsHdr = probe.sourceIsHdr || media.isHdrVideo
                val isDolbyVision = media.videoCodec?.lowercase(Locale.US) in setOf("dolbyvision", "dvhe", "dvh1") ||
                    media.videoProfile?.lowercase(Locale.US)?.contains("dolby") == true
                val hdrMode = resolveMedia3HdrMode(
                    wants10BitHevc = wants10BitHevc,
                    isOptimizedAttempt = attemptMode == EncoderAttemptMode.OPTIMIZED_HW,
                    isDolbyVision = isDolbyVision,
                    sdkInt = Build.VERSION.SDK_INT
                )
                if (sourceIsHdr) {
                    val codecTag = when {
                        wants10BitHevc -> "hevc10"
                        config.codec == VideoCodecOption.H265 -> "hevc8"
                        else -> "h264"
                    }
                    val modeLabel = when (hdrMode) {
                        Composition.HDR_MODE_KEEP_HDR -> "Media3 KEEP_HDR"
                        Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC -> "Media3 MediaCodec (DV→SDR)"
                        else -> "Media3 OpenGL (HDR→SDR)"
                    }
                    runCatching { Log.i(LOG_TAG, "[Turbo GPU] $modeLabel ($codecTag)") }
                }
                val composition = Composition.Builder(
                    EditedMediaItemSequence.Builder(editedMediaItem).build()
                )
                    .setHdrMode(hdrMode)
                    .build()

                // 4. Configure MediaCodec Hardware Video + Audio EncoderFactory per attempt tier
                val videoMime = when (config.codec) {
                    VideoCodecOption.H264 -> MimeTypes.VIDEO_H264
                    VideoCodecOption.H265 -> MimeTypes.VIDEO_H265
                }
                val (outW, outH) = if (displayDims != null) {
                    resolveTargetDimensionsForDisplay(displayDims.first, displayDims.second, config)
                } else {
                    resolveTargetDimensions(media, config)
                }
                val outPixels = outW.toLong() * outH.toLong()
                val targetFrameRate = resolveEffectiveEncoderFrameRate(srcFps, needsFpsDrop)
                val effectiveFps = targetFrameRate.toDouble()
                val isHighResStream = outPixels > 1920L * 1080L
                val canUseCbr = plan.useCbr && hwCaps.supportsCbr && !hwCaps.isMediaTekEncoder
                val vbrFallbackBps = computeVbrFallbackBitrateBps(plan)

                val preferred10BitEncoderSelector = EncoderSelector { mime ->
                    val defaultList = EncoderSelector.DEFAULT.selectEncoderInfos(mime)
                    if (defaultList.isEmpty()) return@EncoderSelector defaultList
                    val cleanList = defaultList.filterNot { info ->
                        val lower = info.name.lowercase(Locale.US)
                        val isAlias = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isAlias
                        isAlias || lower.endsWith(".cq") || lower.contains("low_latency")
                    }.ifEmpty { defaultList }
                    val targetName = hwCaps.hdrCodecName
                    val ordered = if (!targetName.isNullOrBlank()) {
                        val preferred = cleanList.filter { it.name.equals(targetName, ignoreCase = true) }
                        if (preferred.isNotEmpty()) {
                            preferred + cleanList.filterNot { it.name.equals(targetName, ignoreCase = true) }
                        } else {
                            cleanList
                        }
                    } else {
                        cleanList
                    }
                    ImmutableList.copyOf(ordered)
                }

                val explicit10BitProfileLevel: Pair<Int, Int>? = if (wants10BitHevc) {
                    when {
                        probe.sourceHasExplicitHdrTransfer &&
                            probe.sourceColorTransfer == DirectTranscodeMath.COLOR_TRANSFER_ST2084 &&
                            hwCaps.highestHevc10HdrLevel > 0 ->
                            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 to hwCaps.highestHevc10HdrLevel
                        probe.sourceHasExplicitHdrTransfer &&
                            probe.sourceColorTransfer == DirectTranscodeMath.COLOR_TRANSFER_HLG &&
                            hwCaps.highestHevc10Level > 0 ->
                            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 to hwCaps.highestHevc10Level
                        !probe.sourceHasExplicitHdrTransfer && hwCaps.highestHevc10Level > 0 ->
                            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 to hwCaps.highestHevc10Level
                        else -> null
                    }
                } else {
                    null
                }

                val frameZeroTenBitDowngraded = AtomicBoolean(false)
                val encoderFactory: Codec.EncoderFactory = when (attemptMode) {
                    EncoderAttemptMode.OPTIMIZED_HW -> {
                        if (wants10BitHevc) {
                            // 10-bit HEVC (4K or <=1080p, HDR or 10-bit SDR):
                            // Always use Media3's DefaultEncoderFactory with our clean non-alias/non-.cq
                            // EncoderSelector, non-realtime priority (1), finite operatingRate, and explicit
                            // Main10/Main10HDR10 profile+level so C2 drivers never revert to 8-bit Main.
                            val chipMaxFps = hwCaps.maxFpsForSize(outW, outH)
                            val safeOpRate = (chipMaxFps ?: effectiveFps).roundToInt().coerceIn(30, 120)
                            fun build10BitFactory(
                                useCbrMode: Boolean,
                                bitrateBps: Int,
                                includeExplicitProfileLevel: Boolean
                            ): DefaultEncoderFactory {
                                val settingsBuilder = VideoEncoderSettings.Builder()
                                    .setBitrate(bitrateBps)
                                    .setiFrameIntervalSeconds(2f)
                                    .setEncoderPerformanceParameters(safeOpRate, CODEC_PRIORITY_NON_REALTIME)
                                if (useCbrMode) {
                                    settingsBuilder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                                } else if (hwCaps.supportsVbr) {
                                    settingsBuilder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                                }
                                if (includeExplicitProfileLevel && explicit10BitProfileLevel != null) {
                                    settingsBuilder.setEncodingProfileLevel(
                                        explicit10BitProfileLevel.first,
                                        explicit10BitProfileLevel.second
                                    )
                                }
                                return DefaultEncoderFactory.Builder(context)
                                    .setVideoEncoderSelector(preferred10BitEncoderSelector)
                                    .setRequestedVideoEncoderSettings(settingsBuilder.build())
                                    .setEnableFallback(false)
                                    .build()
                            }
                            val primary10BitFactory = build10BitFactory(
                                useCbrMode = canUseCbr,
                                bitrateBps = plan.videoBitrateBps,
                                includeExplicitProfileLevel = true
                            )
                            val vbr10BitFallback = if (canUseCbr && hwCaps.supportsVbr) {
                                build10BitFactory(
                                    useCbrMode = false,
                                    bitrateBps = vbrFallbackBps,
                                    includeExplicitProfileLevel = true
                                )
                            } else null
                            val autoLevel10BitFallback = if (explicit10BitProfileLevel != null && probe.sourceHasExplicitHdrTransfer) {
                                build10BitFactory(
                                    useCbrMode = false,
                                    bitrateBps = vbrFallbackBps,
                                    includeExplicitProfileLevel = false
                                )
                            } else null
                            TurboEncoderFactory(
                                primaryDelegate = primary10BitFactory,
                                vbrFallbackDelegate = vbr10BitFallback,
                                cleanFallbackDelegate = autoLevel10BitFallback,
                                targetFrameRate = targetFrameRate,
                                targetVideoBitrateBps = plan.videoBitrateBps,
                                vbrFallbackBitrateBps = vbrFallbackBps,
                                targetAudioBitrateBps = plan.audioBitrateBps.takeIf { it > 0 },
                                aacCaps = aacCaps,
                                guardTenBitFrameZero = true,
                                onFrameZeroTenBitDowngrade = { frameZeroTenBitDowngraded.set(true) }
                            )
                        } else {
                            // 8-bit hardware encoding across ALL resolutions (<=1080p, 1440p, 4K):
                            // Always prefer Media3's DefaultEncoderFactory FIRST with non-realtime
                            // priority (1) + finite chip-validated operatingRate so:
                            // - H.264 uses AVCProfileHigh (CABAC + 8x8 DCT) instead of dropping to Baseline
                            // - Qualcomm/MTK C2 drivers never hit operating-rate=INT_MAX crashes or
                            //   realtime (priority=0) low-latency rate-control pixelation
                            // - Exact effective targetFrameRate matches FrameDropEffect (fixes 60->30fps 50% bitrate loss)
                            // - In-place CBR -> VBR -> CleanHardware catch keeps full Media3 scaling if CBR fails.
                            val chipMaxFps = hwCaps.maxFpsForSize(outW, outH)
                            val safeOpRate = if (isHighResStream) {
                                (chipMaxFps ?: effectiveFps).roundToInt().coerceIn(30, 120)
                            } else {
                                chipMaxFps?.roundToInt()?.coerceIn(30, 480) ?: 240
                            }

                            fun build8BitFactory(useCbrMode: Boolean, bitrateBps: Int): DefaultEncoderFactory {
                                val settingsBuilder = VideoEncoderSettings.Builder()
                                    .setBitrate(bitrateBps)
                                    .setiFrameIntervalSeconds(2f)
                                    .setEncoderPerformanceParameters(safeOpRate, CODEC_PRIORITY_NON_REALTIME)
                                if (useCbrMode) {
                                    settingsBuilder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                                } else if (hwCaps.supportsVbr) {
                                    settingsBuilder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                                }
                                return DefaultEncoderFactory.Builder(context)
                                    .setRequestedVideoEncoderSettings(settingsBuilder.build())
                                    .setEnableFallback(true)
                                    .build()
                            }

                            val primary8BitFactory = build8BitFactory(canUseCbr, plan.videoBitrateBps)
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
                                    wants10BitHevc = false
                                )
                            } else null

                            TurboEncoderFactory(
                                primaryDelegate = primary8BitFactory,
                                vbrFallbackDelegate = vbr8BitFallback,
                                cleanFallbackDelegate = cleanFallback,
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
                        // Explicitly pass a finite operatingRate + non-realtime priority (1) so Media3
                        // NEVER injects KEY_OPERATING_RATE = Integer.MAX_VALUE or realtime priority (0).
                        val delegateOpRate = if (attemptMode == EncoderAttemptMode.SAFE_FPS_FALLBACK) {
                            30
                        } else {
                            (hwCaps.maxFpsForSize(outW, outH) ?: effectiveFps).roundToInt().coerceIn(30, 120)
                        }
                        val fallbackVideoSettings = VideoEncoderSettings.Builder()
                            .setBitrate(cappedBitrate)
                            .setiFrameIntervalSeconds(2f)
                            .setEncoderPerformanceParameters(delegateOpRate, CODEC_PRIORITY_NON_REALTIME)
                            .apply {
                                if (hwCaps.supportsVbr) {
                                    setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                                }
                                if (wants10BitHevc && explicit10BitProfileLevel != null) {
                                    setEncodingProfileLevel(
                                        explicit10BitProfileLevel.first,
                                        explicit10BitProfileLevel.second
                                    )
                                }
                            }
                            .build()
                        val audioAndFallbackDelegate = DefaultEncoderFactory.Builder(context)
                            .apply {
                                if (wants10BitHevc) {
                                    setVideoEncoderSelector(preferred10BitEncoderSelector)
                                }
                            }
                            .setRequestedVideoEncoderSettings(fallbackVideoSettings)
                            .setEnableFallback(!wants10BitHevc)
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
                                guardTenBitFrameZero = true,
                                onFrameZeroTenBitDowngrade = { frameZeroTenBitDowngraded.set(true) }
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
                                wants10BitHevc = false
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

                val transformerRef = AtomicReference<Transformer?>(null)
                val transformerBuilder = Transformer.Builder(context)
                    .setLooper(turboLooper)
                    .setVideoMimeType(videoMime)
                    .setEncoderFactory(encoderFactory)
                    .setMaxDelayBetweenMuxerSamplesMs(30_000L)
                    .addListener(object : Transformer.Listener {
                        override fun onFallbackApplied(
                            composition: Composition,
                            originalTransformationRequest: TransformationRequest,
                            fallbackTransformationRequest: TransformationRequest
                        ) {
                            if (!wants10BitHevc || finished.get() || cancelledFlag.get()) return
                            val hdrDowngraded = originalTransformationRequest.hdrMode == Composition.HDR_MODE_KEEP_HDR &&
                                fallbackTransformationRequest.hdrMode != Composition.HDR_MODE_KEEP_HDR
                            val mimeDowngraded = fallbackTransformationRequest.videoMimeType != null &&
                                !fallbackTransformationRequest.videoMimeType.equals(MimeTypes.VIDEO_H265, ignoreCase = true)
                            if (hdrDowngraded || mimeDowngraded) {
                                // Fail fast at Frame 0 (~20ms, 0%) if Media3 silently downgraded
                                // HDR_MODE_KEEP_HDR to 8-bit SDR instead of wasting a full 0%->100% pass.
                                stopPolling()
                                runCatching { transformerRef.get()?.cancel() }
                                val elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                                completeOnce(
                                    Media3TurboResult(
                                        success = false,
                                        cancelled = false,
                                        isUnsupportedFormat = false,
                                        errorCodeName = "ERROR_CODE_10BIT_NOT_PRESERVED",
                                        errorDetail = "Media3 silently downgraded 10-bit/HDR (hdrMode=${fallbackTransformationRequest.hdrMode}, mime=${fallbackTransformationRequest.videoMimeType})",
                                        elapsedSec = elapsedSec,
                                        outputIs10Bit = false
                                    )
                                )
                            }
                        }

                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            stopPolling()
                            val elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                            val hasOutAudio = !media.hasAudio ||
                                (!exportResult.audioMimeType.isNullOrBlank() && exportResult.channelCount > 0)
                            onProgress(if (wants10BitHevc) 99 else 100, elapsedSec, plan.effectiveDurationSec)
                            completeOnce(
                                Media3TurboResult(
                                    success = true,
                                    elapsedSec = elapsedSec,
                                    outputHasAudio = hasOutAudio,
                                    outputIs10Bit = null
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
                            } else if (frameZeroTenBitDowngraded.get()) {
                                completeOnce(
                                    Media3TurboResult(
                                        success = false,
                                        cancelled = false,
                                        isUnsupportedFormat = false,
                                        errorCodeName = "ERROR_CODE_10BIT_NOT_PRESERVED",
                                        errorDetail = "Media3 hardware encoder silently reverted to 8-bit HEVC at Frame 0",
                                        elapsedSec = elapsedSec,
                                        outputIs10Bit = false
                                    )
                                )
                            } else {
                                completeOnce(
                                    Media3TurboResult(
                                        success = false,
                                        cancelled = false,
                                        isUnsupportedFormat = isUnsupportedFormatException(exportException),
                                        errorCodeName = exportException.errorCodeName,
                                        errorDetail = exportException.message ?: exportException.cause?.message,
                                        elapsedSec = elapsedSec
                                    )
                                )
                            }
                        }
                    })

                // Keep AAC stream pass-through only when audio copy is requested OR target-size AAC is already compact
                val wantsAudioCopy = config.mode == ProcessingMode.VIDEO_ONLY_CRF ||
                    config.mode == ProcessingMode.EMBED_SUBTITLES ||
                    (config.mode == ProcessingMode.TRIM_VIDEO && config.trimSubMode == TrimSubMode.CRF_AUDIO_COPY)
                if (media.hasAudio && (plan.forceAudioReencode || !(wantsAudioCopy && plan.sourceIsAac))) {
                    transformerBuilder.setAudioMimeType(MimeTypes.AUDIO_AAC)
                }

                val transformer = transformerBuilder.build()
                transformerRef.set(transformer)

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

                transformer.start(composition, outputFile.absolutePath)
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
                        errorDetail = t.message,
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
        var sourceIsHdr: Boolean = fallbackMedia.isHdrVideo
        // Track whether Android's MediaExtractor itself reports an explicit HDR transfer (ST2084/HLG)
        // separately from FFprobe's fallbackMedia so we detect VP9/MKV/WebM HDR streams where Media3
        // would miss the transfer tag and silently encode 8-bit SDR.
        var sourceHasExplicitHdrTransfer = false
        var sourceColorTransfer: Int? = null
        var sourceColorStandard: Int? = null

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
                    if (DirectTranscodeMath.isExplicitHdrTransfer(trackFormat)) {
                        sourceHasExplicitHdrTransfer = true
                    }
                    if (sourceColorTransfer == null) {
                        val trc = DirectTranscodeMath.readIntOrNull(trackFormat, MediaFormat.KEY_COLOR_TRANSFER)
                        if (trc != null && trc > 0) {
                            sourceColorTransfer = trc
                        }
                    }
                    if (sourceColorStandard == null) {
                        val std = DirectTranscodeMath.readIntOrNull(trackFormat, MediaFormat.KEY_COLOR_STANDARD)
                        if (std != null && std > 0) {
                            sourceColorStandard = std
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
            sourceHasExplicitHdrTransfer = sourceHasExplicitHdrTransfer,
            sourceColorTransfer = sourceColorTransfer,
            sourceColorStandard = sourceColorStandard
        )
    }

    /**
     * Queries and caches the device's real hardware video encoder capabilities for [mimeType],
     * including Android 13+ `FEATURE_HdrEditing`, `COLOR_Format32bitABGR2101010`, and highest
     * `HEVCProfileMain10` / `HEVCProfileMain10HDR10` encoding levels.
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

            // On Snapdragon/Android 13+, devices may expose multiple HEVC encoder entries including
            // .cq, .low_latency, and aliases. Scan preferred hardware encoders first, upgrade
            // hdrCodecName across capability tiers (HdrEditing+ABGR > ABGR > Main10), and mirror
            // Media3 1.11.1 EncoderUtil.isHdrEditingSupported() per transfer curve (PQ vs HLG).
            var hdrEditCodecName: String? = null
            var abgrCodecName: String? = null
            var main10CodecName: String? = null
            var supportsHdrEdit = false
            var supportsPqHdrEdit = false
            var supportsHlgHdrEdit = false
            var supportsAbgr10 = false
            var maxHevc10LevelAny = -1
            var maxHevc10HdrLevelAny = -1
            val perCodecLevels = HashMap<String, Pair<Int, Int>>()
            var anyHevc10 = false

            if (mimeType == MimeTypes.VIDEO_H265) {
                val hevcCandidates = preferredHwEncoders.ifEmpty { hwEncoders }.ifEmpty { listOf(primaryEncoder) }
                for (enc in hevcCandidates) {
                    val encCaps = runCatching { enc.getCapabilitiesForType(mimeType) }.getOrNull() ?: continue
                    val profiles = encCaps.profileLevels.orEmpty()
                    val main10Profiles = profiles.filter {
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                    }
                    val main10Hdr10Profiles = profiles.filter {
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                    }
                    val allMain10Profiles = profiles.filter {
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                            it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                                it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
                    }
                    if (allMain10Profiles.isNotEmpty()) {
                        anyHevc10 = true
                        val maxMain10Lvl = main10Profiles.maxOfOrNull { it.level }
                            ?: allMain10Profiles.maxOfOrNull { it.level }
                            ?: -1
                        val maxHdr10Lvl = main10Hdr10Profiles.maxOfOrNull { it.level } ?: -1
                        perCodecLevels[enc.name] = maxMain10Lvl to maxHdr10Lvl
                        if (maxMain10Lvl > maxHevc10LevelAny) {
                            maxHevc10LevelAny = maxMain10Lvl
                        }
                        if (maxHdr10Lvl > maxHevc10HdrLevelAny) {
                            maxHevc10HdrLevelAny = maxHdr10Lvl
                        }
                        val isAlias = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && enc.isAlias
                        val hasAbgr = encCaps.colorFormats?.contains(0x7F00AAA2) == true
                        val hasHdrFeat = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            encCaps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing)
                        val hasHlgFeat = Build.VERSION.SDK_INT >= 35 &&
                            runCatching { encCaps.isFeatureSupported("hlg-editing") }.getOrDefault(false)
                        if (hasAbgr) {
                            supportsAbgr10 = true
                            if (abgrCodecName == null) abgrCodecName = enc.name
                        }
                        if (!isAlias && hasAbgr) {
                            val encSupportsPq = hasHdrFeat && main10Hdr10Profiles.isNotEmpty()
                            val encSupportsHlg = (hasHdrFeat || hasHlgFeat) && main10Profiles.isNotEmpty()
                            if (encSupportsPq) supportsPqHdrEdit = true
                            if (encSupportsHlg) supportsHlgHdrEdit = true
                            if (hasHdrFeat || encSupportsPq || encSupportsHlg) {
                                supportsHdrEdit = true
                                if (hdrEditCodecName == null) hdrEditCodecName = enc.name
                            }
                        }
                        if (main10CodecName == null) {
                            main10CodecName = enc.name
                        }
                    }
                }
            }
            val selectedHdrCodecName = hdrEditCodecName ?: abgrCodecName ?: main10CodecName ?: primaryEncoder.name
            val selectedLevels = perCodecLevels[selectedHdrCodecName]
            val highestHevc10Level = selectedLevels?.first?.takeIf { it > 0 } ?: maxHevc10LevelAny
            val highestHevc10HdrLevel = selectedLevels?.second?.takeIf { it > 0 } ?: maxHevc10HdrLevelAny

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
                hdrCodecName = selectedHdrCodecName,
                supportsHdrEditing = supportsHdrEdit,
                supportsAbgr2101010 = supportsAbgr10,
                highestHevc10Level = highestHevc10Level,
                highestHevc10HdrLevel = highestHevc10HdrLevel,
                supportsPqHdrEditing = supportsPqHdrEdit,
                supportsHlgHdrEditing = supportsHlgHdrEdit,
                isMediaTekEncoder = isMediaTek,
                highestAvcHighLevel = highestAvcHighLevel,
                highestHevcMainLevel = highestHevcMainLevel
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
    /**
     * Wraps a Media3 video [Codec] on 10-bit HEVC runs so that the very first non-null
     * `getOutputFormat()` (emitted at `INFO_OUTPUT_FORMAT_CHANGED`, Frame 0 / ~15ms) is checked
     * via [parseHevcCsdIsTenBit]. If an OEM hardware driver silently reverted to 8-bit HEVC Main,
     * aborts immediately at 0% instead of encoding a full 0%->100% pass that would later fail
     * 10-bit verification and trigger a double encode.
     */
    internal class TenBitGuardedVideoCodec(
        private val delegate: Codec,
        private val onFrameZeroDowngrade: () -> Unit
    ) : Codec by delegate {
        private var checkedFirstFormat = false

        override fun getMaxPendingFrameCount(): Int = delegate.maxPendingFrameCount

        override fun getOutputFormat(): Format? {
            val fmt = delegate.outputFormat ?: return null
            if (!checkedFirstFormat) {
                checkedFirstFormat = true
                val detected10Bit = fmt.initializationData.asSequence()
                    .mapNotNull { parseHevcCsdIsTenBit(it) }
                    .firstOrNull()
                if (detected10Bit == false) {
                    onFrameZeroDowngrade()
                    throw ExportException.createForCodec(
                        IllegalStateException("Hardware encoder silently reverted to 8-bit HEVC at Frame 0"),
                        ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED,
                        ExportException.CodecInfo(fmt.toString(), true, false, delegate.name)
                    )
                }
            }
            return fmt
        }
    }

    private class TurboEncoderFactory(
        private val primaryDelegate: Codec.EncoderFactory,
        private val vbrFallbackDelegate: Codec.EncoderFactory?,
        private val cleanFallbackDelegate: Codec.EncoderFactory?,
        private val targetFrameRate: Float,
        private val targetVideoBitrateBps: Int,
        private val vbrFallbackBitrateBps: Int,
        private val targetAudioBitrateBps: Int?,
        private val aacCaps: HardwareAudioEncoderCaps,
        private val guardTenBitFrameZero: Boolean = false,
        private val onFrameZeroTenBitDowngrade: (() -> Unit)? = null
    ) : Codec.EncoderFactory {

        private fun prepareVideoFormat(format: Format, bitrateBps: Int): Format {
            val builder = format.buildUpon()
            if (targetFrameRate > 1f) {
                builder.setFrameRate(targetFrameRate)
            }
            if (bitrateBps > 0) {
                builder.setAverageBitrate(bitrateBps)
            }
            return builder.build()
        }

        private fun wrapVideoCodec(codec: Codec): Codec = if (guardTenBitFrameZero) {
            TenBitGuardedVideoCodec(codec) { onFrameZeroTenBitDowngrade?.invoke() }
        } else {
            codec
        }

        override fun createForAudioEncoding(format: Format, logSessionId: LogSessionId?): Codec {
            val adjusted = applySafeAudioFormat(format, targetAudioBitrateBps, aacCaps)
            return primaryDelegate.createForAudioEncoding(adjusted, logSessionId)
        }

        override fun createForVideoEncoding(format: Format, logSessionId: LogSessionId?): Codec {
            val primaryFormat = prepareVideoFormat(format, targetVideoBitrateBps)
            val created = try {
                primaryDelegate.createForVideoEncoding(primaryFormat, logSessionId)
            } catch (primaryErr: Exception) {
                if (vbrFallbackDelegate != null) {
                    val vbrFormat = prepareVideoFormat(format, vbrFallbackBitrateBps)
                    try {
                        vbrFallbackDelegate.createForVideoEncoding(vbrFormat, logSessionId)
                    } catch (vbrErr: Exception) {
                        if (cleanFallbackDelegate != null) {
                            cleanFallbackDelegate.createForVideoEncoding(vbrFormat, logSessionId)
                        } else {
                            throw vbrErr
                        }
                    }
                } else if (cleanFallbackDelegate != null) {
                    cleanFallbackDelegate.createForVideoEncoding(primaryFormat, logSessionId)
                } else {
                    throw primaryErr
                }
            }
            return wrapVideoCodec(created)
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
        private val wants10BitHevc: Boolean = false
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

            val preferredProfileLevel = resolvePreferredSdrProfileLevel(
                videoMime = mime,
                highestAvcHighLevel = highestAvcHighLevel,
                highestHevcMainLevel = highestHevcMainLevel
            )

            fun buildMediaFormat(withCbr: Boolean, profileLevel: Pair<Int, Int>?): MediaFormat {
                val bps = if (withCbr) targetVideoBitrateBps else vbrFallbackBitrateBps
                return MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    setInteger(MediaFormat.KEY_PRIORITY, CODEC_PRIORITY_NON_REALTIME)
                    if (profileLevel != null) {
                        setInteger(MediaFormat.KEY_PROFILE, profileLevel.first)
                        setInteger(MediaFormat.KEY_LEVEL, profileLevel.second)
                    }
                    if (withCbr) {
                        setInteger(
                            MediaFormat.KEY_BITRATE_MODE,
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                        )
                    }
                }
            }

            val attempts = buildList<Pair<Boolean, Pair<Int, Int>?>> {
                if (useCbrIfSupported) {
                    if (preferredProfileLevel != null) add(true to preferredProfileLevel)
                    add(true to null)
                }
                if (preferredProfileLevel != null) add(false to preferredProfileLevel)
                add(false to null)
            }
            for ((withCbr, profileLevel) in attempts) {
                val attemptFormat = if (withCbr) {
                    configFormat
                } else {
                    configFormat.buildUpon().setAverageBitrate(vbrFallbackBitrateBps).build()
                }
                val created = runCatching {
                    DefaultCodec(
                        context,
                        attemptFormat,
                        buildMediaFormat(withCbr, profileLevel),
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
}
