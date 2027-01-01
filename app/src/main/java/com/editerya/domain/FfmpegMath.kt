package com.editerya.domain

import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Pure Kotlin port of all mathematical formulas, keyframe heuristics, aspect-ratio scale filters,
 * filename conventions, and FFmpeg argument builders from ~/bin/termux-file-editor.
 */
object FfmpegMath {

    /**
     * Exact 2-Pass ABR video bitrate calculation:
     * - Standard targets (> 2 MB): `total_kb = targetMb * 8000 * 0.96` (unchanged).
     * - Tiny targets (1 MB / 2 MB): MP4 `moov` atom + mux overhead (~40-60 KB) is nearly fixed
     *   rather than proportional, so `<= 1 MB` uses `0.91` and `<= 2 MB` uses `0.935` so 1 MB
     *   never creeps past 1000 KB (e.g. 1008 KB).
     * v = floor((total_kb / dur) - audioBitrateKbps), minimum 80 kbps.
     */
    fun calculateTwoPassVideoBitrateKbps(
        targetMb: Double,
        durationSec: Double,
        audioBitrateKbps: Int
    ): Int {
        val safeDur = if (durationSec <= 0.0) 1.0 else durationSec
        val safetyFactor = when {
            targetMb <= 1.0 + 1e-6 -> 0.91
            targetMb <= 2.0 + 1e-6 -> 0.935
            else -> 0.96
        }
        val totalKb = targetMb * 8000.0 * safetyFactor
        val v = floor((totalKb / safeDur) - audioBitrateKbps).toInt()
        return v.coerceAtLeast(80)
    }

    /**
     * Stress classification for Target-Size encoding when a low bit budget collides with high
     * resolution/FPS or extreme bitrate starvation (where x264/x265 & hardware VPU hit QP ceilings
     * and can overshoot target MB). Normal encodes ALWAYS produce tier 0 (0.0 extra margin drop).
     */
    data class TargetSizeStressAssessment(
        val tier: Int,
        val ffmpegExtraMarginDrop: Double,
        val turboExtraMarginDrop: Double
    )

    data class AdaptiveTwoPassPlan(
        val videoBitrateKbps: Int,
        val audioBitrateKbps: Int,
        val stress: TargetSizeStressAssessment
    )

    const val LOW_BITRATE_RECOMMEND_THRESHOLD_KBPS = 700
    const val EXTREME_FPS_DROP_THRESHOLD_KBPS = 500
    private const val BPP_DROP_ABOVE_1080P = 0.036
    private const val BPP_DROP_TO_720P = 0.022
    private const val BPP_DROP_TO_480P = 0.015
    private const val BPP_EXTREME_FPS_DROP = 0.014

    fun isBitrateWarningLow(videoBitrateKbps: Int): Boolean = videoBitrateKbps <= 120

    /**
     * Quick bitrate-only heuristic used when source dimensions are unknown.
     * Strictly triggers below [LOW_BITRATE_RECOMMEND_THRESHOLD_KBPS] (`700 kbps`).
     */
    fun shouldRecommend30Fps720p(
        videoBitrateKbps: Int,
        codec: VideoCodecOption,
        durationSec: Double
    ): Boolean {
        return videoBitrateKbps < LOW_BITRATE_RECOMMEND_THRESHOLD_KBPS
    }

    /**
     * Returns `true` whenever smart resolution or FPS adaptation is recommended for the given
     * bitrate, codec, and source resolution/FPS (including proactive 4K/1440p -> 1080p drops
     * while preserving >30 FPS unless bitrate is severely starved).
     */
    fun shouldRecommend30Fps720p(
        videoBitrateKbps: Int,
        codec: VideoCodecOption,
        durationSec: Double,
        width: Int?,
        height: Int?,
        resolution: ResolutionOption,
        fpsOption: FpsOption,
        sourceFps: Double?,
        sampleAspectRatio: Double? = null
    ): Boolean {
        val (recFps, recRes) = recommendTargetSizeFpsAndResolutionForBitrate(
            width = width,
            height = height,
            sampleAspectRatio = sampleAspectRatio,
            sourceFps = sourceFps,
            videoBitrateKbps = videoBitrateKbps,
            codec = codec,
            fpsTouched = false,
            resolutionTouched = false,
            currentFps = FpsOption.ORIGINAL,
            currentResolution = ResolutionOption.ORIGINAL
        )
        return recFps != FpsOption.ORIGINAL || recRes != ResolutionOption.ORIGINAL
    }

    /**
     * Proactively recommends the sharpest resolution (`1080p` / `720p` / `480p`) for Target-Size
     * modes based on effective BPP (with H.265 `1.35x` efficiency weighting):
     * - Drops `> 1080p` sources (4K / 1440p) down to `1080p` more readily whenever original
     *   resolution BPP drops below `0.036` (e.g. 4K30 H.264 `< ~9 Mbps`, 4K60 `< ~18 Mbps`).
     * - Drops to `720p` below `0.022` BPP and `480p` below `0.015` BPP.
     * - Preserves high frame rates (`> 30 FPS`) via resolution scaling first, recommending `30 FPS`
     *   only as a last resort under extreme bitrate starvation (`< 500 kbps` or `< 0.014` BPP even
     *   after downscaling).
     * Strictly preserves any axis the user manually touched.
     */
    fun recommendTargetSizeFpsAndResolution(
        media: MediaInfo?,
        targetMb: Double?,
        durationSec: Double?,
        audioBitrateKbps: Int,
        codec: VideoCodecOption,
        fpsTouched: Boolean,
        resolutionTouched: Boolean,
        currentFps: FpsOption,
        currentResolution: ResolutionOption
    ): Pair<FpsOption, ResolutionOption> {
        val dur = durationSec?.takeIf { it.isFinite() && it > 0.0 }
        if (targetMb == null || targetMb <= 0.0 || dur == null) {
            val fallbackFps = if (fpsTouched) currentFps else FpsOption.ORIGINAL
            val fallbackRes = if (resolutionTouched) currentResolution else ResolutionOption.ORIGINAL
            return fallbackFps to fallbackRes
        }

        val baseVkbps = calculateTwoPassVideoBitrateKbps(targetMb, dur, audioBitrateKbps)
        return recommendTargetSizeFpsAndResolutionForBitrate(
            width = media?.width,
            height = media?.height,
            sampleAspectRatio = media?.sampleAspectRatio,
            sourceFps = media?.fps,
            videoBitrateKbps = baseVkbps,
            codec = codec,
            fpsTouched = fpsTouched,
            resolutionTouched = resolutionTouched,
            currentFps = currentFps,
            currentResolution = currentResolution
        )
    }

    /**
     * Physical hardware H.264 16x16 macroblock quality floor model:
     * - Mobile single-pass hardware H.264 encoders (1 ref, 0 B-frames, 5s GOP) hit QP 49-51
     *   macroblock collapse after the first GOP (>5.5s) when net usable hardware bits per 16x16
     *   macroblock (after fixed slice/NAL/motion-vector header overhead) drop below the
     *   resolution- and duration-calibrated floor (~2.75 bits/MB at 480p, ~2.55 at 720p,
     *   ~2.40 at 1080p, ~2.71 at 2K/1440p, ~3.60 at 4K/2160p, scaled by multi-GOP duration
     *   pressure for long clips and target-MB hardware margin notch).
     * - Frame-rate load scales sub-linearly as `(fps / 30)^0.70` to reflect 60 FPS temporal
     *   redundancy without firing false alarms on healthy 480p–4K encodes.
     */
    private fun resolveHardwareH264EffectiveMargin(targetMb: Double?): Double = when {
        targetMb == null || !targetMb.isFinite() || targetMb <= 0.0 -> 0.86
        targetMb <= 10.0 + 1e-6 -> 0.835
        targetMb <= 25.0 + 1e-6 -> 0.845
        else -> 0.86
    }

    private fun resolveHardwareH264DurationPressure(durationSec: Double?): Double {
        if (durationSec == null || !durationSec.isFinite() || durationSec <= 0.0) return 1.0
        if (durationSec <= 5.5) return 0.0
        if (durationSec < 20.0) {
            return 0.90 + 0.10 * ((durationSec - 5.5) / (20.0 - 5.5))
        }
        if (durationSec <= 60.0) return 1.0
        val log2Ratio = kotlin.math.ln(durationSec / 60.0) / kotlin.math.ln(2.0)
        return (1.0 + 0.07 * log2Ratio).coerceAtMost(1.18)
    }

    fun computeHardwareH264BitsPerMacroblock(
        width: Int,
        height: Int,
        fps: Double,
        videoBitrateKbps: Int,
        hwMarginFactor: Double = 0.86
    ): Double {
        val mbW = (width.coerceAtLeast(16) + 15) / 16
        val mbH = (height.coerceAtLeast(16) + 15) / 16
        val mbsPerFrame = mbW.toDouble() * mbH.toDouble()
        val safeFps = fps.coerceIn(15.0, 120.0)
        val effFps = 30.0 * Math.pow(safeFps / 30.0, 0.70)
        val hwBps = videoBitrateKbps.coerceAtLeast(1).toDouble() * 1000.0 * hwMarginFactor
        // Fixed per-second bitstream/slice/NAL/motion-vector baseline overhead that cannot be
        // compressed away at very low bitrates on long videos (~28.5 kbps @ 30fps, ~38.8 kbps @ 60fps).
        val fixedOverheadBps = 12_000.0 + 550.0 * effFps
        val usableBps = (hwBps - fixedOverheadBps).coerceAtLeast(0.0)
        return usableBps / (mbsPerFrame * effFps).coerceAtLeast(1.0)
    }

    fun shouldWarnHardwareH264LowBpp(
        width: Int?,
        height: Int?,
        resolution: ResolutionOption,
        fpsOption: FpsOption,
        sourceFps: Double?,
        videoBitrateKbps: Int?,
        codec: VideoCodecOption,
        sampleAspectRatio: Double? = null,
        durationSec: Double? = null,
        targetMb: Double? = null
    ): Boolean {
        if (codec != VideoCodecOption.H264 || width == null || height == null || videoBitrateKbps == null || videoBitrateKbps <= 0) {
            return false
        }
        // Clips <= 5.5s stay within a single 5s GOP and never suffer post-5s IDR collapse
        if (durationSec != null && durationSec.isFinite() && durationSec <= 5.5) return false

        val (outW, outH) = resolveEffectiveOutputDimensions(width, height, resolution, sampleAspectRatio)
        val rawFps = (sourceFps ?: 30.0).coerceIn(15.0, 120.0)
        val effFps = if (fpsOption == FpsOption.FPS_30) minOf(rawFps, 30.0) else rawFps
        val mbW = (outW.coerceAtLeast(16) + 15) / 16
        val mbH = (outH.coerceAtLeast(16) + 15) / 16
        val mbsPerFrame = mbW.toDouble() * mbH.toDouble()
        val baseThreshold = if (mbsPerFrame >= 8_160.0) {
            // 1080p (2.40) -> 2K/1440p (~2.71) -> 4K/2160p (3.60)
            val resFactor = ((mbsPerFrame - 8_160.0) / (32_400.0 - 8_160.0)).coerceIn(0.0, 1.0)
            2.40 + 1.20 * resFactor
        } else {
            // Below 1080p: higher relative edge density & per-MB header floor (720p ~2.55, 480p ~2.75)
            val smallFactor = ((8_160.0 - mbsPerFrame) / (8_160.0 - 1_620.0)).coerceIn(0.0, 1.0)
            2.40 + 0.35 * smallFactor
        }
        val collapseThreshold = baseThreshold * resolveHardwareH264DurationPressure(durationSec)
        val hwMargin = resolveHardwareH264EffectiveMargin(targetMb)
        val bitsPerMb = computeHardwareH264BitsPerMacroblock(outW, outH, effFps, videoBitrateKbps, hwMargin)
        return bitsPerMb < collapseThreshold
    }

    /**
     * Simulates descending lower resolutions (`2K -> 1080p -> 720p -> 480p`) under the active
     * bitrate, FPS, duration, and target MB to return the highest lower resolution that genuinely
     * clears hardware H.264 QP 49-51 overflow. Returns `null` when even 480p still overflows
     * (or when the current resolution is already <= 480p), leaving H.265 as the safe hardware path.
     */
    fun resolveHardwareH264SafeStepDown(
        width: Int?,
        height: Int?,
        resolution: ResolutionOption,
        fpsOption: FpsOption = FpsOption.ORIGINAL,
        sourceFps: Double? = null,
        videoBitrateKbps: Int? = null,
        sampleAspectRatio: Double? = null,
        durationSec: Double? = null,
        targetMb: Double? = null
    ): ResolutionOption? {
        if (width == null || height == null) return null
        val (curW, curH) = resolveEffectiveOutputDimensions(width, height, resolution, sampleAspectRatio)
        val curPixels = curW.toLong() * curH.toLong()
        val curShort = minOf(curW, curH)
        val candidates = listOf(
            ResolutionOption.P1440,
            ResolutionOption.P1080,
            ResolutionOption.P720,
            ResolutionOption.P480
        )
        if (videoBitrateKbps == null || videoBitrateKbps <= 0) {
            return candidates.firstOrNull { cand ->
                val (candW, candH) = resolveEffectiveOutputDimensions(width, height, cand, sampleAspectRatio)
                candW.toLong() * candH.toLong() < curPixels && minOf(candW, candH) < curShort
            }
        }
        for (cand in candidates) {
            val (candW, candH) = resolveEffectiveOutputDimensions(width, height, cand, sampleAspectRatio)
            if (candW.toLong() * candH.toLong() >= curPixels || minOf(candW, candH) >= curShort) {
                continue
            }
            val stillWarns = shouldWarnHardwareH264LowBpp(
                width = width,
                height = height,
                resolution = cand,
                fpsOption = fpsOption,
                sourceFps = sourceFps,
                videoBitrateKbps = videoBitrateKbps,
                codec = VideoCodecOption.H264,
                sampleAspectRatio = sampleAspectRatio,
                durationSec = durationSec,
                targetMb = targetMb
            )
            if (!stillWarns) return cand
        }
        return null
    }

    fun formatEffectiveResolutionBadge(
        width: Int?,
        height: Int?,
        resolution: ResolutionOption,
        sampleAspectRatio: Double? = null
    ): String {
        if (width == null || height == null) return "HD"
        val (outW, outH) = resolveEffectiveOutputDimensions(width, height, resolution, sampleAspectRatio)
        val shortSide = minOf(outW, outH)
        val longSide = maxOf(outW, outH)
        return when {
            shortSide >= 2000 || longSide >= 3800 -> "4K"
            shortSide >= 1300 || longSide >= 2500 -> "2K"
            shortSide >= 960 || longSide >= 1900 -> "1080p"
            shortSide >= 640 || longSide >= 1260 -> "720p"
            else -> "${shortSide}p"
        }
    }

    internal fun recommendTargetSizeFpsAndResolutionForBitrate(
        width: Int?,
        height: Int?,
        sampleAspectRatio: Double?,
        sourceFps: Double?,
        videoBitrateKbps: Int,
        codec: VideoCodecOption,
        fpsTouched: Boolean,
        resolutionTouched: Boolean,
        currentFps: FpsOption,
        currentResolution: ResolutionOption
    ): Pair<FpsOption, ResolutionOption> {
        val hasDims = width != null && height != null
        val (dispW, dispH) = if (hasDims) {
            resolveDisplayDimensions(width, height, sampleAspectRatio)
        } else {
            1920 to 1080
        }
        val srcShort = minOf(dispW, dispH)
        val rawSrcFps = (sourceFps ?: 30.0).coerceIn(15.0, 120.0)
        val isHighFpsSource = rawSrcFps > 30.5

        fun effectiveBppFor(res: ResolutionOption, fps: FpsOption): Double {
            val (w, h) = resolveEffectiveOutputDimensions(width, height, res, sampleAspectRatio)
            val effFps = if (fps == FpsOption.FPS_30) minOf(rawSrcFps, 30.0) else rawSrcFps
            val rawBpp = (videoBitrateKbps.coerceAtLeast(32) * 1000.0) /
                (w.toDouble() * h.toDouble() * effFps).coerceAtLeast(1.0)
            return if (codec == VideoCodecOption.H265) rawBpp * 1.35 else rawBpp
        }

        fun pickResolutionForFps(evalFps: FpsOption): ResolutionOption = when {
            hasDims && srcShort > 1080 -> {
                if (effectiveBppFor(ResolutionOption.ORIGINAL, evalFps) >= BPP_DROP_ABOVE_1080P) {
                    ResolutionOption.ORIGINAL
                } else if (effectiveBppFor(ResolutionOption.P1080, evalFps) >= BPP_DROP_TO_720P) {
                    ResolutionOption.P1080
                } else if (effectiveBppFor(ResolutionOption.P720, evalFps) >= BPP_DROP_TO_480P) {
                    ResolutionOption.P720
                } else {
                    ResolutionOption.P480
                }
            }
            !hasDims || srcShort > 720 -> {
                if (effectiveBppFor(ResolutionOption.ORIGINAL, evalFps) >= BPP_DROP_TO_720P) {
                    ResolutionOption.ORIGINAL
                } else if (effectiveBppFor(ResolutionOption.P720, evalFps) >= BPP_DROP_TO_480P) {
                    ResolutionOption.P720
                } else {
                    ResolutionOption.P480
                }
            }
            srcShort > 480 -> {
                if (effectiveBppFor(ResolutionOption.ORIGINAL, evalFps) >= BPP_DROP_TO_480P) {
                    ResolutionOption.ORIGINAL
                } else {
                    ResolutionOption.P480
                }
            }
            else -> ResolutionOption.ORIGINAL
        }

        val initialEvalFps = if (fpsTouched) currentFps else FpsOption.ORIGINAL
        val resAtOriginalFps = if (resolutionTouched) currentResolution else pickResolutionForFps(initialEvalFps)

        val newFps = when {
            fpsTouched -> currentFps
            !isHighFpsSource -> FpsOption.ORIGINAL
            videoBitrateKbps < EXTREME_FPS_DROP_THRESHOLD_KBPS ||
                effectiveBppFor(resAtOriginalFps, FpsOption.ORIGINAL) < BPP_EXTREME_FPS_DROP -> FpsOption.FPS_30
            else -> FpsOption.ORIGINAL
        }

        val newResolution = if (resolutionTouched) {
            currentResolution
        } else if (newFps != initialEvalFps) {
            pickResolutionForFps(newFps)
        } else {
            resAtOriginalFps
        }
        return newFps to newResolution
    }

    /**
     * Formats a concise human-readable label for a smart `(FpsOption, ResolutionOption)` recommendation
     * (e.g., `"1080p"`, `"720p"`, `"480p"`, `"30 FPS · 720p"`, or `null` if both are `ORIGINAL`).
     */
    fun formatRecommendedTargetLabel(
        recommendedFps: FpsOption,
        recommendedRes: ResolutionOption
    ): String? {
        val parts = mutableListOf<String>()
        if (recommendedFps == FpsOption.FPS_30) parts.add("30 FPS")
        when (recommendedRes) {
            ResolutionOption.P2160 -> parts.add("4K")
            ResolutionOption.P1440 -> parts.add("1440p")
            ResolutionOption.P1080 -> parts.add("1080p")
            ResolutionOption.P720 -> parts.add("720p")
            ResolutionOption.P480 -> parts.add("480p")
            ResolutionOption.ORIGINAL -> Unit
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /**
     * Returns `true` when the user's currently selected `(selectedFps, selectedRes)` is at least
     * as compact as the recommended `(recommendedFps, recommendedRes)` target.
     */
    fun isTargetRecommendationSatisfied(
        selectedFps: FpsOption,
        selectedRes: ResolutionOption,
        recommendedFps: FpsOption,
        recommendedRes: ResolutionOption
    ): Boolean {
        fun resRank(res: ResolutionOption): Int = when (res) {
            ResolutionOption.ORIGINAL -> 6
            ResolutionOption.P2160 -> 5
            ResolutionOption.P1440 -> 4
            ResolutionOption.P1080 -> 3
            ResolutionOption.P720 -> 2
            ResolutionOption.P480 -> 1
        }
        val fpsOk = recommendedFps != FpsOption.FPS_30 || selectedFps == FpsOption.FPS_30
        val resOk = resRank(selectedRes) <= resRank(recommendedRes)
        return fpsOk && resOk
    }

    data class AspectRatioDescriptor(
        val ratioTag: String,
        val categoryTr: String,
        val categoryEn: String,
        val isAnamorphic: Boolean,
        val displayWidth: Int,
        val displayHeight: Int
    )

    private fun roundToEven(value: Double): Int =
        ((value / 2.0).roundToInt() * 2).coerceAtLeast(2)

    private fun isMeaningfulAnamorphicSar(sar: Double?): Boolean =
        sar != null && sar.isFinite() && sar in 0.1..10.0 && kotlin.math.abs(sar - 1.0) > 0.02

    /**
     * Parses FFprobe `sample_aspect_ratio` strings such as `"4:3"`, `"64:45"`, `"1:1"`, `"1.333"`.
     * Returns `null` for unknown/invalid values (`"0:1"`, `"N/A"`, blank).
     */
    fun parseSampleAspectRatio(raw: String?): Double? {
        val cleaned = raw?.trim().orEmpty()
        if (cleaned.isEmpty() || cleaned.equals("N/A", ignoreCase = true) || cleaned == "0:1" || cleaned == "0/1") {
            return null
        }
        val sep = when {
            cleaned.contains(':') -> ':'
            cleaned.contains('/') -> '/'
            else -> null
        }
        val parsed = if (sep != null) {
            val parts = cleaned.split(sep)
            if (parts.size != 2) return null
            val num = parts[0].toDoubleOrNull() ?: return null
            val den = parts[1].toDoubleOrNull() ?: return null
            if (num <= 0.0 || den <= 0.0) return null
            num / den
        } else {
            cleaned.toDoubleOrNull() ?: return null
        }
        return parsed.takeIf { it.isFinite() && it in 0.1..10.0 }
    }

    /**
     * Resolves display-corrected dimensions `(dispW, dispH)` accounting for non-square anamorphic
     * pixels (`SAR != 1:1`, >2% deviation). Standard square-pixel videos return raw `(width, height)`.
     */
    fun resolveDisplayDimensions(
        width: Int,
        height: Int,
        sampleAspectRatio: Double? = null
    ): Pair<Int, Int> {
        if (!isMeaningfulAnamorphicSar(sampleAspectRatio)) return width to height
        val dispW = roundToEven(width.toDouble() * sampleAspectRatio!!)
        val dispH = roundToEven(height.toDouble())
        return dispW to dispH
    }

    /**
     * Classifies standard and unusual video aspect ratios (including tall phone/scroll portrait,
     * social formats, square, 4:3/3:2/16:10, CinemaScope 21:9, Ultra Panavision 2.76:1, 32:9,
     * arbitrary custom ribbons, and anamorphic non-square SAR).
     */
    fun describeAspectRatio(
        width: Int?,
        height: Int?,
        sampleAspectRatio: Double? = null
    ): AspectRatioDescriptor? {
        if (width == null || height == null || width <= 0 || height <= 0) return null
        val anamorphic = isMeaningfulAnamorphicSar(sampleAspectRatio)
        val (dispW, dispH) = resolveDisplayDimensions(width, height, sampleAspectRatio)
        val ratio = dispW.toDouble() / dispH.toDouble()

        data class KnownRatio(val value: Double, val tag: String, val tr: String, val en: String)
        val catalog = listOf(
            // Portrait (tallest -> square)
            KnownRatio(9.0 / 21.0, "9:21", "Sinema Dikey", "Cinema Vertical"),
            KnownRatio(9.0 / 20.0, "9:20", "Uzun Telefon", "Tall Phone"),
            KnownRatio(9.0 / 19.5, "9:19.5", "Telefon Dikey", "Phone Portrait"),
            KnownRatio(9.0 / 18.0, "9:18", "Uzun Dikey", "Tall Portrait"),
            KnownRatio(9.0 / 16.0, "9:16", "Dikey 9:16", "Vertical 9:16"),
            KnownRatio(2.0 / 3.0, "2:3", "Portre 2:3", "Portrait 2:3"),
            KnownRatio(3.0 / 4.0, "3:4", "Dikey 3:4", "Portrait 3:4"),
            KnownRatio(4.0 / 5.0, "4:5", "Sosyal Dikey", "Social Portrait"),
            // Square & Landscape
            KnownRatio(1.0, "1:1", "Kare", "Square"),
            KnownRatio(5.0 / 4.0, "5:4", "Klasik 5:4", "Classic 5:4"),
            KnownRatio(4.0 / 3.0, "4:3", "Klasik 4:3", "Classic 4:3"),
            KnownRatio(3.0 / 2.0, "3:2", "Fotoğraf 3:2", "Photo 3:2"),
            KnownRatio(16.0 / 10.0, "16:10", "Geniş 16:10", "Wide 16:10"),
            KnownRatio(16.0 / 9.0, "16:9", "Standart HD", "Standard 16:9"),
            KnownRatio(1.85, "1.85:1", "Sinema Flat", "Cinema Flat"),
            KnownRatio(2.0, "18:9", "Univisium 2:1", "Univisium 2:1"),
            KnownRatio(19.5 / 9.0, "19.5:9", "Telefon Yatay", "Phone Landscape"),
            KnownRatio(20.0 / 9.0, "20:9", "Geniş Telefon", "Wide Phone"),
            KnownRatio(2.37, "21:9", "SinemaScope", "CinemaScope"),
            KnownRatio(2.76, "2.76:1", "Ultra Panavision", "Ultra Panavision"),
            KnownRatio(32.0 / 9.0, "32:9", "Süper Geniş", "Super Ultrawide")
        )

        var best: KnownRatio? = null
        var bestRelErr = Double.MAX_VALUE
        for (entry in catalog) {
            val relErr = kotlin.math.abs(ratio - entry.value) / entry.value
            if (relErr < bestRelErr) {
                bestRelErr = relErr
                best = entry
            }
        }

        // Tight 2.2% match for closely spaced phone/cinema ratios; 3.5% for CinemaScope (2.33..2.40)
        val matchThreshold = if (best?.tag == "21:9") 0.035 else 0.022
        return if (best != null && bestRelErr <= matchThreshold) {
            AspectRatioDescriptor(
                ratioTag = best.tag,
                categoryTr = best.tr,
                categoryEn = best.en,
                isAnamorphic = anamorphic,
                displayWidth = dispW,
                displayHeight = dispH
            )
        } else if (ratio >= 1.0) {
            val fmt = String.format(Locale.US, "%.2f", ratio).trimEnd('0').trimEnd('.')
            AspectRatioDescriptor(
                ratioTag = "$fmt:1",
                categoryTr = if (ratio > 16.0 / 9.0) "Özel Geniş" else "Özel Yatay",
                categoryEn = if (ratio > 16.0 / 9.0) "Custom Wide" else "Custom Landscape",
                isAnamorphic = anamorphic,
                displayWidth = dispW,
                displayHeight = dispH
            )
        } else {
            val inv = 1.0 / ratio
            val fmt = String.format(Locale.US, "%.2f", inv).trimEnd('0').trimEnd('.')
            AspectRatioDescriptor(
                ratioTag = "1:$fmt",
                categoryTr = if (inv > 16.0 / 9.0) "Ultra Uzun Dikey" else "Özel Dikey",
                categoryEn = if (inv > 16.0 / 9.0) "Ultra-Tall Portrait" else "Custom Portrait",
                isAnamorphic = anamorphic,
                displayWidth = dispW,
                displayHeight = dispH
            )
        }
    }

    /**
     * Resolves effective post-scale output dimensions matching [buildScaleFilter]'s 4-way
     * symmetric bounding-box + anamorphic SAR no-upscale rules so bitrate stress checks and UI
     * previews reflect the exact encoded pixel count for every aspect ratio.
     */
    fun resolveEffectiveOutputDimensions(
        width: Int?,
        height: Int?,
        resolution: ResolutionOption,
        sampleAspectRatio: Double? = null
    ): Pair<Int, Int> {
        val target = resolution.targetShort
        val lMax = resolution.maxLong
        if (width == null || height == null || width <= 0 || height <= 0) {
            return if (target != null) {
                ((target * 16) / 9) to target
            } else {
                1920 to 1080
            }
        }
        val (dispW, dispH) = resolveDisplayDimensions(width, height, sampleAspectRatio)
        if (target == null || lMax == null) return dispW to dispH
        return when {
            // 1) Tall / Ultra-tall Portrait (taller than 9:16, e.g. 9:19.5, 9:20, 9:21, 1:3): cap long vertical edge
            dispH.toLong() * 9L > dispW.toLong() * 16L -> {
                if (dispH <= lMax && dispW <= target) dispW to dispH
                else {
                    val outW = roundToEven(dispW.toDouble() * lMax / dispH)
                    outW to lMax
                }
            }
            // 2) Standard / Social Portrait (9:16, 2:3, 3:4, 4:5): cap short horizontal edge
            dispH > dispW -> {
                if (dispW <= target) dispW to dispH
                else {
                    val outH = roundToEven(dispH.toDouble() * target / dispW)
                    target to outH
                }
            }
            // 3) Wide / CinemaScope / Ultrawide / Super-Ultrawide (wider than 16:9, e.g. 18:9, 20:9, 21:9, 32:9): cap long horizontal edge
            dispW.toLong() * 9L > dispH.toLong() * 16L -> {
                if (dispW <= lMax && dispH <= target) dispW to dispH
                else {
                    val outH = roundToEven(dispH.toDouble() * lMax / dispW)
                    lMax to outH
                }
            }
            // 4) Standard / Classic / Square (16:9, 16:10, 3:2, 4:3, 5:4, 1:1): cap vertical edge
            else -> {
                if (dispH <= target) dispW to dispH
                else {
                    val outW = roundToEven(dispW.toDouble() * target / dispH)
                    outW to target
                }
            }
        }
    }

    /**
     * 6-Tier fine-grained anti-overshoot stress classifier for Target-Size encoding:
     * - Normal/safe encodes (Tier 0) stay 100% at baseline `0.96` (~19.2 MB payload + mux ≈ ~19.4 MB on 20 MB).
     * - Mild/moderate pressure (Tiers 1–2) trim only 0.8%–1.8% on 2-Pass FFmpeg (~18.9–19.3 MB instead of ~17 MB),
     *   because 2-Pass libx264/libx265 already measured exact frame complexity in Pass 1 and tracks ABR within ~1%.
     * - Heavy through Critical QP-51 starvation (Tiers 3–6) ramp smoothly up to `-0.085` (and audio-share trim on
     *   Tiers 5–6) so extreme 4K60 / audio-choked encodes still stay strictly below target MB without 20.3 MB accidents.
     * - Hardware 1-pass MediaCodec (`turboExtraMarginDrop`) keeps its proven 1-pass safety curve (`0.000..0.105`).
     * - Runs once in pure Kotlin arithmetic before encoding starts (0 ms runtime impact).
     */
    fun assessTargetSizeBitrateStress(
        baseVideoBitrateKbps: Int,
        codec: VideoCodecOption,
        durationSec: Double,
        outputWidth: Int,
        outputHeight: Int,
        outputFps: Double
    ): TargetSizeStressAssessment {
        val safeW = outputWidth.coerceAtLeast(16)
        val safeH = outputHeight.coerceAtLeast(16)
        val safeFps = outputFps.coerceIn(15.0, 120.0)
        val effShort = minOf(safeW, safeH)
        val isHighResolution = effShort > 720
        val isUltraHighResolution = effShort >= 1440
        val isHighFps = safeFps > 32.0
        val stressThreshold = if (codec == VideoCodecOption.H265) 750 else 1050
        val lowBitratePressure = (durationSec >= 60.0 && baseVideoBitrateKbps < stressThreshold) ||
            baseVideoBitrateKbps < 650

        val pixelsPerSec = safeW.toDouble() * safeH.toDouble() * safeFps
        val rawBpp = (baseVideoBitrateKbps * 1000.0) / pixelsPerSec.coerceAtLeast(1.0)
        val effectiveBpp = if (codec == VideoCodecOption.H265) rawBpp * 1.35 else rawBpp

        return when {
            // Tier 6: Critical QP-51 floor / audio-choked extreme starvation (e.g. 4K60 @ 540k, 5 min -> 5 MB)
            baseVideoBitrateKbps < 180 ||
                effectiveBpp < 0.0028 ||
                (baseVideoBitrateKbps < 350 && isUltraHighResolution) ->
                TargetSizeStressAssessment(
                    tier = 6,
                    ffmpegExtraMarginDrop = 0.085,
                    turboExtraMarginDrop = 0.105
                )

            // Tier 5: Extreme starvation (e.g. 4K30 @ 500k, 4 min 1080p60 -> 20 MB)
            baseVideoBitrateKbps < 250 ||
                effectiveBpp < 0.0045 ||
                (baseVideoBitrateKbps < 480 && isUltraHighResolution) ->
                TargetSizeStressAssessment(
                    tier = 5,
                    ffmpegExtraMarginDrop = 0.062,
                    turboExtraMarginDrop = 0.090
                )

            // Tier 4: Severe QP saturation (e.g. 3 min 1080p60 -> 20 MB, 1440p @ <650k)
            baseVideoBitrateKbps < 340 ||
                effectiveBpp < 0.0065 ||
                (baseVideoBitrateKbps < 650 && isUltraHighResolution) ->
                TargetSizeStressAssessment(
                    tier = 4,
                    ffmpegExtraMarginDrop = 0.044,
                    turboExtraMarginDrop = 0.075
                )

            // Tier 3: Heavy pressure (e.g. 120s 1080p30 -> 10 MB @ 512k, 1440p/4K under pressure)
            baseVideoBitrateKbps < 460 ||
                effectiveBpp < 0.0085 ||
                (lowBitratePressure && isUltraHighResolution) ->
                TargetSizeStressAssessment(
                    tier = 3,
                    ffmpegExtraMarginDrop = 0.028,
                    turboExtraMarginDrop = 0.060
                )

            // Tier 2: Moderate pressure (e.g. 120s 1080p60 -> 20 MB @ 1152k -> ~19.1 MB on 2-pass)
            effectiveBpp < 0.0110 ||
                (lowBitratePressure && isHighResolution && isHighFps) ->
                TargetSizeStressAssessment(
                    tier = 2,
                    ffmpegExtraMarginDrop = 0.018,
                    turboExtraMarginDrop = 0.045
                )

            // Tier 1: Mild pressure (e.g. 90s 1080p30 -> 10 MB, 180s 1080p30 -> 20 MB -> ~19.3 MB on 2-pass)
            effectiveBpp < 0.0145 ||
                (lowBitratePressure && (isHighResolution || isHighFps)) ->
                TargetSizeStressAssessment(
                    tier = 1,
                    ffmpegExtraMarginDrop = 0.008,
                    turboExtraMarginDrop = 0.028
                )

            // Tier 0: Healthy / Safe BPP -> full 0.96 baseline (~19.4 MB on 20 MB target)
            else ->
                TargetSizeStressAssessment(
                    tier = 0,
                    ffmpegExtraMarginDrop = 0.0,
                    turboExtraMarginDrop = 0.0
                )
        }
    }

    /**
     * Context-aware 2-Pass ABR bitrate planner using the 6-tier adaptive stress ladder:
     * - Normal/safe scenarios (Tier 0): returns the EXACT baseline bitrate (`0.96` → ~19.2 MB payload).
     * - Mild/moderate pressure (Tiers 1–2): trims only 0.8%–1.8% so safe 20 MB encodes finish right around ~19 MB.
     * - Heavy–Critical QP starvation (Tiers 3–6): steps up protection up to `-8.5%`, and in extreme
     *   audio-choked starvation (Tiers 5–6 where video falls below 120 kbps) trims audio share so total
     *   output stays strictly below target MB.
     */
    fun calculateAdaptiveTwoPassPlan(
        targetMb: Double,
        durationSec: Double,
        audioBitrateKbps: Int,
        codec: VideoCodecOption,
        width: Int?,
        height: Int?,
        resolution: ResolutionOption,
        fpsOption: FpsOption,
        sourceFps: Double?,
        sampleAspectRatio: Double? = null
    ): AdaptiveTwoPassPlan {
        val safeDur = if (durationSec <= 0.0) 1.0 else durationSec
        val baseSafety = when {
            targetMb <= 1.0 + 1e-6 -> 0.91
            targetMb <= 2.0 + 1e-6 -> 0.935
            else -> 0.96
        }
        val baseVkbps = calculateTwoPassVideoBitrateKbps(targetMb, safeDur, audioBitrateKbps)
        val (outW, outH) = resolveEffectiveOutputDimensions(width, height, resolution, sampleAspectRatio)
        val rawSrcFps = (sourceFps ?: 30.0).coerceIn(15.0, 120.0)
        val effFps = if (fpsOption == FpsOption.FPS_30) minOf(rawSrcFps, 30.0) else rawSrcFps

        val stress = assessTargetSizeBitrateStress(
            baseVideoBitrateKbps = baseVkbps,
            codec = codec,
            durationSec = safeDur,
            outputWidth = outW,
            outputHeight = outH,
            outputFps = effFps
        )
        if (stress.tier == 0) {
            return AdaptiveTwoPassPlan(
                videoBitrateKbps = baseVkbps,
                audioBitrateKbps = audioBitrateKbps,
                stress = stress
            )
        }

        val adjustedSafety = (baseSafety - stress.ffmpegExtraMarginDrop).coerceAtLeast(0.78)
        val totalKb = targetMb * 8000.0 * adjustedSafety
        val totalBudgetKbps = totalKb / safeDur
        val effectiveAudioKbps = if (
            stress.tier >= 5 &&
            audioBitrateKbps > 32 &&
            (totalBudgetKbps - audioBitrateKbps) < 120.0
        ) {
            val maxAudioShare = floor(totalBudgetKbps * 0.30).toInt().coerceIn(32, audioBitrateKbps)
            minOf(audioBitrateKbps, maxAudioShare)
        } else {
            audioBitrateKbps
        }
        val rawV = floor(totalBudgetKbps - effectiveAudioKbps).toInt()
        val floorKbps = if (stress.tier >= 3) 48 else 80
        return AdaptiveTwoPassPlan(
            videoBitrateKbps = rawV.coerceAtLeast(floorKbps),
            audioBitrateKbps = effectiveAudioKbps,
            stress = stress
        )
    }

    fun calculateAdaptiveTwoPassVideoBitrateKbps(
        targetMb: Double,
        durationSec: Double,
        audioBitrateKbps: Int,
        codec: VideoCodecOption,
        width: Int?,
        height: Int?,
        resolution: ResolutionOption,
        fpsOption: FpsOption,
        sourceFps: Double?,
        sampleAspectRatio: Double? = null
    ): Pair<Int, TargetSizeStressAssessment> {
        val plan = calculateAdaptiveTwoPassPlan(
            targetMb = targetMb,
            durationSec = durationSec,
            audioBitrateKbps = audioBitrateKbps,
            codec = codec,
            width = width,
            height = height,
            resolution = resolution,
            fpsOption = fpsOption,
            sourceFps = sourceFps,
            sampleAspectRatio = sampleAspectRatio
        )
        return plan.videoBitrateKbps to plan.stress
    }

    /**
     * 4-way symmetric aspect-ratio & anamorphic SAR protection + odd-pixel guard (EVEN_VF):
     * 1) Tall / Ultra-tall Portrait (`dispH * 9 > dispW * 16`, e.g. 9:19.5, 9:20, 9:21, 1:3):
     *    caps long vertical edge → `scale=-2:<L_MAX>`
     * 2) Standard / Social Portrait (`dispH > dispW`, e.g. 9:16, 2:3, 3:4, 4:5):
     *    caps short horizontal edge → `scale=<target>:-2`
     * 3) Wide / CinemaScope / Super-Ultrawide (`dispW * 9 > dispH * 16`, e.g. 18:9, 20:9, 21:9, 32:9):
     *    caps long horizontal edge → `scale=<L_MAX>:-2`
     * 4) Standard / Classic / Square (`dispW >= dispH`, e.g. 16:9, 16:10, 3:2, 4:3, 5:4, 1:1):
     *    caps vertical edge → `scale=-2:<target>`
     * 5) Anamorphic non-square pixels (`SAR != 1:1`, e.g. HDV 1440x1080 SAR 4:3, PAL/NTSC DVD):
     *    normalizes to exact square-pixel display geometry `scale=<outW>:<outH>,setsar=1` when scaling.
     * 6) Original resolution / no downscale with odd dimensions: `scale=trunc(iw/2)*2:trunc(ih/2)*2`
     */
    private fun mapSwscaleColorMatrix(space: String?): String? = when (space?.trim()?.lowercase(Locale.US)) {
        "bt709" -> "bt709"
        "bt470bg", "smpte170m" -> "bt601"
        "bt2020nc", "bt2020c" -> "bt2020"
        else -> null
    }

    private fun mapSwscaleColorRange(range: String?): String? = when (range?.trim()?.lowercase(Locale.US)) {
        "tv", "limited", "mpeg" -> "tv"
        "pc", "full", "jpeg" -> "pc"
        else -> null
    }

    private fun buildScaleColorSuffix(colorSpace: String?, colorRange: String?): String {
        val parts = mutableListOf<String>()
        mapSwscaleColorMatrix(colorSpace)?.let { m ->
            parts.add("in_color_matrix=$m")
            parts.add("out_color_matrix=$m")
        }
        mapSwscaleColorRange(colorRange)?.let { r ->
            parts.add("in_range=$r")
            parts.add("out_range=$r")
        }
        return if (parts.isEmpty()) "" else ":${parts.joinToString(":")}"
    }

    fun buildScaleFilter(
        width: Int?,
        height: Int?,
        resolution: ResolutionOption,
        needsEvenScale: Boolean,
        sampleAspectRatio: Double? = null,
        colorSpace: String? = null,
        colorRange: String? = null
    ): String? {
        val colorSuffix = buildScaleColorSuffix(colorSpace, colorRange)
        val target = resolution.targetShort
        val lMax = resolution.maxLong
        val evenFallback = if (needsEvenScale) "scale=trunc(iw/2)*2:trunc(ih/2)*2$colorSuffix" else null
        if (target == null || lMax == null) {
            return evenFallback
        }
        if (width == null || height == null || width <= 0 || height <= 0) {
            return "scale=-2:$target$colorSuffix"
        }
        val anamorphic = isMeaningfulAnamorphicSar(sampleAspectRatio)
        val (dispW, dispH) = resolveDisplayDimensions(width, height, sampleAspectRatio)
        val (outW, outH) = resolveEffectiveOutputDimensions(width, height, resolution, sampleAspectRatio)
        val needsDownscale = when {
            dispH.toLong() * 9L > dispW.toLong() * 16L -> dispH > lMax || dispW > target
            dispH > dispW -> dispW > target
            dispW.toLong() * 9L > dispH.toLong() * 16L -> dispW > lMax || dispH > target
            else -> dispH > target
        }
        if (!needsDownscale) {
            return evenFallback
        }
        if (anamorphic) {
            return "scale=$outW:$outH$colorSuffix,setsar=1"
        }
        return when {
            dispH.toLong() * 9L > dispW.toLong() * 16L -> "scale=-2:$lMax$colorSuffix"
            dispH > dispW -> "scale=$target:-2$colorSuffix"
            dispW.toLong() * 9L > dispH.toLong() * 16L -> "scale=$lMax:-2$colorSuffix"
            else -> "scale=-2:$target$colorSuffix"
        }
    }

    /**
     * Normalizes audio bitrate input (strips k/K, clamps positive numbers to 32..maxKbps,
     * falls back to default when blank or non-numeric).
     */
    fun normalizeAudioBitrate(raw: String, defaultKbps: Int, maxKbps: Int = 768): Int {
        val cleaned = raw.trim().replace("k", "", ignoreCase = true)
        val parsed = cleaned.toIntOrNull()
        return if (parsed != null && parsed > 0) {
            parsed.coerceIn(32, maxKbps)
        } else {
            defaultKbps.coerceIn(32, maxKbps)
        }
    }

    fun parseAudioBitrateInput(raw: String): Int? =
        raw.trim().replace("k", "", ignoreCase = true).toIntOrNull()?.takeIf { it > 0 }

    /**
     * Resolves a safe target channel count when encoding AAC via FFmpeg's native `aac` encoder:
     * - Multichannel (> 2ch, e.g. 5.1/7.1) at compact bitrates (<= 192k, e.g. 64k/96k/128k/192k) is
     *   downmixed to stereo (`-ac 2`). FFmpeg's `AAC_CUTOFF_FROM_BITRATE` computes lowpass bandwidth
     *   per channel (`bit_rate / channels`), so 6ch at 96k drops to 16 kbps/ch (~3.2 kHz muffled
     *   telephone band), whereas stereo 96k gets 48 kbps/ch (~15 kHz crisp audio — matching MediaCodec).
     * - 7.1+ (> 6ch) at high bitrates (> 192k) is capped to 5.1 (`-ac 6`) for Android player/AAC
     *   compatibility and healthy per-channel bitrate.
     * - Returns `null` for mono/stereo/unknown or when 5.1 surround should be preserved (>= 256k).
     */
    fun resolveSafeAacTargetChannels(
        sourceChannels: Int?,
        targetBitrateKbps: Int
    ): Int? {
        val ch = sourceChannels ?: return null
        if (ch <= 2) return null
        return when {
            targetBitrateKbps <= 192 -> 2
            ch > 6 -> 6
            else -> null
        }
    }

    private fun appendAacEncodeArgs(
        args: MutableList<String>,
        bitrateKbps: Int,
        sourceChannels: Int?
    ) {
        args.addAll(listOf("-c:a", "aac", "-b:a", "${bitrateKbps}k"))
        resolveSafeAacTargetChannels(sourceChannels, bitrateKbps)?.let { safeCh ->
            args.addAll(listOf("-ac", safeCh.toString()))
        }
    }

    /**
     * Parses an FFprobe rational or decimal frame-rate string (e.g. `"30000/1001"`, `"60/1"`, `"1000/1"`).
     * When [maxFps] is `null`, preserves arbitrarily high VFR container rates (`1000/1`, `90000/1`)
     * so `r_frame_rate` mismatches against `avg_frame_rate` are detected cleanly.
     */
    fun parseFrameRateValue(raw: String?, maxFps: Double? = 240.0): Double? {
        val cleaned = raw?.trim().orEmpty()
        if (cleaned.isEmpty() || cleaned == "0/0") return null
        val parsed = if (cleaned.contains('/')) {
            val parts = cleaned.split('/')
            if (parts.size != 2) return null
            val num = parts[0].toDoubleOrNull() ?: return null
            val den = parts[1].toDoubleOrNull() ?: return null
            if (den <= 0.0) return null
            num / den
        } else {
            cleaned.toDoubleOrNull() ?: return null
        }
        if (!parsed.isFinite() || parsed < 1.0) return null
        if (maxFps != null && parsed > maxFps) return null
        return parsed
    }

    /**
     * Resolves `(avgPlaybackFps, rawRFrameRate)` from FFprobe stream metadata:
     * - Preserves `avg_frame_rate` (`1..240 fps`) as the true average playback FPS.
     * - Captures raw `r_frame_rate` without a 240-fps cap so `1000/1` WebM/MKV and `90000/1`
     *   VFR containers are caught as VFR mismatches.
     * - On MKV/WebM (or when `avg_frame_rate` is `0/0`), falls back to `frameCount / durationSec`
     *   when present so Matroska `DefaultDuration` headers that report `avg == r` on VFR clips
     *   still resolve the real average FPS.
     */
    fun resolveVideoFrameRates(
        avgFrameRateRaw: String?,
        rFrameRateRaw: String?,
        frameCount: Long? = null,
        durationSec: Double? = null,
        containerExt: String = ""
    ): Pair<Double?, Double?> {
        val avgFromHeader = parseFrameRateValue(avgFrameRateRaw, maxFps = 240.0)
        val rFromHeader = parseFrameRateValue(rFrameRateRaw, maxFps = null)
        val rCapped = rFromHeader?.takeIf { it <= 240.0 }

        val avgFromCount = if (
            frameCount != null && frameCount >= 10L &&
            durationSec != null && durationSec.isFinite() && durationSec > 0.5
        ) {
            (frameCount.toDouble() / durationSec).takeIf { it.isFinite() && it in 1.0..240.0 }
        } else {
            null
        }

        val isMatroska = containerExt.lowercase(Locale.US) in setOf("mkv", "webm")
        val headerMatchesR = avgFromHeader != null && rFromHeader != null &&
            kotlin.math.abs(avgFromHeader - rFromHeader) / avgFromHeader < 0.01

        val resolvedAvg = when {
            avgFromHeader != null && !(isMatroska && headerMatchesR && avgFromCount != null &&
                kotlin.math.abs(avgFromCount - rFromHeader) / avgFromCount > 0.03) -> avgFromHeader
            avgFromCount != null -> avgFromCount
            avgFromHeader != null -> avgFromHeader
            else -> rCapped
        }
        return resolvedAvg to rFromHeader
    }

    /**
     * Formats an average VFR FPS cleanly for `-x265-params ...:fps=<val>` using US locale
     * (`42`, `29.97`, `40.375`), avoiding locale-dependent commas.
     */
    fun formatX265Fps(fps: Double): String {
        val formatted = String.format(Locale.US, "%.3f", fps)
        return if (formatted.contains('.')) {
            formatted.trimEnd('0').trimEnd('.')
        } else {
            formatted
        }
    }

    /**
     * Estimates average audio bitrate (in bits/sec) from compact `ffprobe -show_packets` output
     * (`packet=pts_time,dts_time,duration_time,size`) for containers like WebM/MKV Opus that omit
     * stream-level `bit_rate` and `BPS` tags. Prefers exact packet `duration_time` sums (exact for
     * 20ms Opus frames) and falls back to PTS/DTS span across packets.
     */
    fun estimateAudioBitrateBpsFromPackets(ffprobeOutput: String): Long? {
        if (ffprobeOutput.isBlank()) return null
        var totalBytesAll = 0L
        var totalDurationSec = 0.0
        var durPacketCount = 0

        var firstTimeSec: Double? = null
        var lastTimeSec: Double? = null
        var lastPacketSize = 0L
        var timedPacketCount = 0
        var totalBytesTimed = 0L

        for (line in ffprobeOutput.lineSequence()) {
            if (line.isBlank()) continue
            var sizeBytes: Long? = null
            var durSec: Double? = null
            var ptsSec: Double? = null
            var dtsSec: Double? = null
            for (token in line.split('|')) {
                when {
                    token.startsWith("size=") ->
                        sizeBytes = token.removePrefix("size=").trim().toLongOrNull()?.takeIf { it > 0L }
                    token.startsWith("duration_time=") ->
                        durSec = token.removePrefix("duration_time=").trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
                    token.startsWith("pts_time=") ->
                        ptsSec = token.removePrefix("pts_time=").trim().toDoubleOrNull()?.takeIf { it.isFinite() }
                    token.startsWith("dts_time=") ->
                        dtsSec = token.removePrefix("dts_time=").trim().toDoubleOrNull()?.takeIf { it.isFinite() }
                }
            }
            val sz = sizeBytes ?: continue
            if (durSec != null) {
                totalBytesAll += sz
                totalDurationSec += durSec
                durPacketCount++
            }
            val t = ptsSec ?: dtsSec
            if (t != null) {
                if (firstTimeSec == null) firstTimeSec = t
                if (lastTimeSec == null || t >= lastTimeSec) {
                    lastTimeSec = t
                    lastPacketSize = sz
                }
                totalBytesTimed += sz
                timedPacketCount++
            }
        }

        val bpsFromDur = if (durPacketCount >= 5 && totalDurationSec >= 0.15 && totalBytesAll > 0L) {
            kotlin.math.round((totalBytesAll * 8.0) / totalDurationSec).toLong()
        } else null

        val bpsFromSpan = if (timedPacketCount >= 5 && firstTimeSec != null && lastTimeSec != null) {
            val span = lastTimeSec - firstTimeSec
            val effectiveBytes = (totalBytesTimed - lastPacketSize).coerceAtLeast(0L)
            if (span >= 0.15 && effectiveBytes > 0L) {
                kotlin.math.round((effectiveBytes * 8.0) / span).toLong()
            } else null
        } else null

        return (bpsFromDur ?: bpsFromSpan)?.takeIf { it in 8_000L..20_000_000L }
    }

    private val STANDARD_AAC_QUICK_KBPS = listOf(64, 96, 128, 192, 256, 320, 384, 512, 640, 768)
    private val STANDARD_MP3_QUICK_KBPS = listOf(64, 96, 128, 192, 256, 320)
    private const val AUDIO_SOURCE_TOLERANCE_KBPS = 12

    /**
     * Converts a lossy source audio bitrate into the perceptually equivalent target AAC/MP3 bitrate
     * when transcoding from a significantly more efficient modern codec (such as Opus or Vorbis).
     * For example, 91 kbps Opus carries perceptual quality roughly equivalent to ~128–132 kbps AAC-LC,
     * so transcoding it to 91 kbps AAC would degrade quality unnecessarily.
     */
    fun effectiveSourceEquivalentAudioKbps(
        sourceKbps: Int,
        sourceCodec: String?,
        targetIsMp3: Boolean = false
    ): Int {
        val normalizedCodec = sourceCodec?.trim()?.lowercase(Locale.US).orEmpty()
        val factor = when {
            normalizedCodec == "opus" -> if (targetIsMp3) 1.55 else 1.45
            normalizedCodec == "vorbis" -> if (targetIsMp3) 1.25 else 1.15
            normalizedCodec.contains("he-aac") || normalizedCodec.contains("he_aac") || normalizedCodec == "aac_he" ->
                if (targetIsMp3) 1.45 else 1.35
            else -> 1.0
        }
        return kotlin.math.round(sourceKbps * factor).toInt().coerceAtLeast(sourceKbps)
    }

    /**
     * Returns clean standard quick audio bitrate preset chips (64, 96, 128, 192, 256, ...) capped to
     * the source audio's perceptual equivalent quality for lossy tracks (accounting for higher-efficiency
     * codecs like Opus -> AAC so 91k Opus offers [64, 96, 128] instead of odd 91k). Users can still type
     * any custom value in the custom bitrate input field.
     */
    fun resolveAudioBitrateQuickOptions(
        sourceKbps: Int?,
        isLosslessSource: Boolean,
        maxKbps: Int = 768,
        sourceCodec: String? = null
    ): List<Int> {
        val isMp3 = maxKbps <= 320
        val base = (if (isMp3) STANDARD_MP3_QUICK_KBPS else STANDARD_AAC_QUICK_KBPS)
            .filter { it <= maxKbps }
        if (isLosslessSource || sourceKbps == null || sourceKbps <= 0) {
            return base
        }
        val equivalentKbps = effectiveSourceEquivalentAudioKbps(sourceKbps, sourceCodec, targetIsMp3 = isMp3)
        val effectiveCeiling = minOf(maxKbps, equivalentKbps + AUDIO_SOURCE_TOLERANCE_KBPS)
        val filtered = base.filter { it <= effectiveCeiling }.toMutableList()
        if (filtered.isEmpty()) {
            return listOf(base.firstOrNull() ?: 64)
        }
        // For high-efficiency codecs like Opus (e.g. 64k Opus -> ~93k AAC eq.), include the next standard
        // step above if equivalentKbps sits noticeably above the highest included chip.
        val normalizedCodec = sourceCodec?.trim()?.lowercase(Locale.US).orEmpty()
        if ((normalizedCodec == "opus" || normalizedCodec == "vorbis") && equivalentKbps > filtered.last() + AUDIO_SOURCE_TOLERANCE_KBPS) {
            val nextStep = base.firstOrNull { it > filtered.last() }
            if (nextStep != null) {
                filtered.add(nextStep)
            }
        }
        return filtered
    }

    /**
     * Picks a clean default audio bitrate that respects the source track's perceptual quality
     * (e.g. 91k Opus -> 128k AAC in 2-Pass; 128k AAC -> 128k AAC; 96k AAC -> 96k AAC; low non-standard
     * lossy sources like 48k/80k/112k keep their real source bitrate rather than upscaling or
     * unnecessarily dropping quality) while honoring the mode's base default (`128k` for `>= 10 MB`
     * 2-Pass, `96k` for `5..<10 MB`, `64k` for `< 5 MB`, `192k` for Trim, `256k` for CRF).
     */
    fun resolveDefaultAudioBitrate(
        baseDefaultKbps: Int,
        sourceKbps: Int?,
        isLosslessSource: Boolean,
        maxKbps: Int = 768,
        sourceCodec: String? = null
    ): Int {
        val safeBase = baseDefaultKbps.coerceIn(32, maxKbps)
        if (isLosslessSource || sourceKbps == null || sourceKbps <= 0) {
            return safeBase
        }
        val isMp3 = maxKbps <= 320
        val equivalentKbps = effectiveSourceEquivalentAudioKbps(sourceKbps, sourceCodec, targetIsMp3 = isMp3)
        val options = resolveAudioBitrateQuickOptions(
            sourceKbps = sourceKbps,
            isLosslessSource = false,
            maxKbps = maxKbps,
            sourceCodec = sourceCodec
        )
        val highestOption = options.lastOrNull() ?: safeBase
        val sourceCap = when {
            // Very low source (< 64k, e.g. 48k voice): keep real source bitrate instead of upscaling to 64k
            equivalentKbps < (options.firstOrNull() ?: 64) -> equivalentKbps
            // Non-standard source strictly between quick chips and below mode default (e.g. 80k / 112k AAC):
            // preserve true source bitrate instead of needlessly cutting down to the lower chip
            highestOption < safeBase && highestOption + AUDIO_SOURCE_TOLERANCE_KBPS < equivalentKbps -> equivalentKbps
            else -> highestOption
        }
        return minOf(safeBase, sourceCap).coerceIn(32, maxKbps)
    }

    /**
     * True when the user enters a custom bitrate meaningfully higher than the source track's
     * perceptual equivalent bitrate (accounting for Opus/Vorbis -> AAC efficiency differences).
     */
    fun isAudioBitrateAboveSource(
        requestedKbps: Int?,
        sourceKbps: Int?,
        isLosslessSource: Boolean,
        sourceCodec: String? = null,
        targetIsMp3: Boolean = false
    ): Boolean {
        if (isLosslessSource || requestedKbps == null || sourceKbps == null || sourceKbps <= 0) {
            return false
        }
        val equivalentKbps = effectiveSourceEquivalentAudioKbps(sourceKbps, sourceCodec, targetIsMp3)
        return requestedKbps > equivalentKbps + AUDIO_SOURCE_TOLERANCE_KBPS
    }

    /**
     * Formats video frame rate compactly for hero metadata chips (e.g. 60.0 -> "60fps",
     * 29.97 -> "29.97fps", 23.976 -> "23.98fps").
     */
    fun formatFpsCompact(fps: Double?): String? {
        if (fps == null || !fps.isFinite() || fps <= 0.0 || fps > 480.0) return null
        val rounded = kotlin.math.round(fps)
        return if (kotlin.math.abs(fps - rounded) < 0.015) {
            "${rounded.toInt()}fps"
        } else {
            val formatted = String.format(Locale.US, "%.2f", fps).trimEnd('0').trimEnd('.')
            "${formatted}fps"
        }
    }

    fun defaultAudioBitrateForTwoPass(targetMb: Double): Int = when {
        targetMb < 5.0 - 1e-6 -> 64
        targetMb < 10.0 - 1e-6 -> 96
        else -> 128
    }

    /**
     * Single source of truth for Target-Size audio bitrate across UI preview, FFmpeg 2-Pass,
     * and MediaCodec Turbo: honors explicit user input, or falls back to source-capped mode default.
     */
    fun resolveEffectiveTargetSizeAudioBitrateKbps(
        media: MediaInfo?,
        config: ModeConfigState,
        targetMb: Double
    ): Int {
        if (media?.hasAudio == false) return 0
        val baseDefault = defaultAudioBitrateForTwoPass(targetMb)
        val sourceDefault = resolveDefaultAudioBitrate(
            baseDefaultKbps = baseDefault,
            sourceKbps = media?.audioBitrateKbps,
            isLosslessSource = media?.isLosslessAudio == true,
            maxKbps = 768,
            sourceCodec = media?.audioCodec
        )
        return normalizeAudioBitrate(config.audioBitrateInput, sourceDefault)
    }

    /**
     * Parses target MB string accepting both comma and dot decimal separators.
     */
    fun parsePositiveDouble(raw: String): Double? {
        val normalized = raw.trim().replace(',', '.')
        val value = normalized.toDoubleOrNull() ?: return null
        return if (value > 0.0 && value.isFinite()) value else null
    }

    /**
     * Formats target MB cleanly for output filename (e.g. 20.0 -> "20", 8.5 -> "8.5").
     */
    fun formatMbTag(mb: Double): String {
        val asLong = mb.toLong()
        return if (mb == asLong.toDouble()) asLong.toString()
        else String.format(Locale.US, "%.2f", mb).trimEnd('0').trimEnd('.')
    }

    /**
     * Parses timestamp in "SS", "SS.ms", "MM:SS", "HH:MM:SS" formats.
     */
    fun parseTimestampToSeconds(raw: String): Double? {
        val cleaned = raw.trim().replace(" ", "").replace(',', '.')
        if (cleaned.isEmpty()) return null
        val parts = cleaned.split(":")
        return when (parts.size) {
            1 -> parts[0].toDoubleOrNull()?.takeIf { it >= 0.0 }
            2 -> {
                val m = parts[0].toDoubleOrNull() ?: return null
                val s = parts[1].toDoubleOrNull() ?: return null
                if (m < 0 || s < 0) null else m * 60.0 + s
            }
            3 -> {
                val h = parts[0].toDoubleOrNull() ?: return null
                val m = parts[1].toDoubleOrNull() ?: return null
                val s = parts[2].toDoubleOrNull() ?: return null
                if (h < 0 || m < 0 || s < 0) null else h * 3600.0 + m * 60.0 + s
            }
            else -> null
        }
    }

    /**
     * Exact formatting matching script's awk fmt(x): MM:SS.d or H:MM:SS.d
     */
    fun formatKeyframeTime(
        seconds: Double?,
        strings: AppStrings = AppLanguageController.currentStrings()
    ): String {
        if (seconds == null || seconds < 0.0) return strings.noneLabel
        val t10 = (seconds * 10.0 + 0.5).toLong()
        val h = t10 / 36000
        val m = (t10 % 36000) / 600
        val s10 = t10 % 600
        val s = s10 / 10
        val dec = s10 % 10
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d.%d", h, m, s, dec)
        } else {
            String.format(Locale.US, "%02d:%02d.%d", m, s, dec)
        }
    }

    /**
     * Formats raw seconds to FFmpeg timestamp string (%.3f).
     */
    fun formatRawSeconds(seconds: Double): String =
        String.format(Locale.US, "%.3f", seconds)

    /**
     * Tolerance (seconds) for checking whether a user-entered or 0.1s-rounded trim end timestamp
     * genuinely exceeds the video duration. Avoids false "OUT OF RANGE" errors when a duration
     * like `8700.68s` displays rounded at 0.1s precision as `2:25:00.7` (`8700.7s`).
     */
    const val TRIM_END_DURATION_TOLERANCE_SEC = 0.15

    fun isTrimEndBeyondDuration(endSec: Double?, durationSec: Double?): Boolean {
        if (endSec == null || durationSec == null ||
            !endSec.isFinite() || !durationSec.isFinite() || durationSec <= 0.0
        ) {
            return false
        }
        return endSec > durationSec + TRIM_END_DURATION_TOLERANCE_SEC
    }

    /**
     * Formats slider position cleanly as MM:SS.d or H:MM:SS.d for the trim input fields.
     * When [maxDurationSec] is provided, clamps and floors at 0.1s precision whenever standard
     * rounding would exceed [maxDurationSec] (e.g. `8700.68s` -> `2:25:00.6` instead of `2:25:00.7`).
     */
    fun formatSliderTimestamp(seconds: Double, maxDurationSec: Double? = null): String {
        val validMax = maxDurationSec?.takeIf { it.isFinite() && it > 0.0 }
        val safe = if (validMax != null) seconds.coerceIn(0.0, validMax) else seconds.coerceAtLeast(0.0)
        val roundedT10 = (safe * 10.0 + 0.5).toLong()
        val t10 = if (validMax != null && roundedT10 / 10.0 > validMax + 1e-9) {
            kotlin.math.floor(validMax * 10.0 + 1e-9).toLong().coerceAtLeast(0L)
        } else {
            roundedT10
        }
        val h = t10 / 36000
        val m = (t10 % 36000) / 600
        val s10 = t10 % 600
        val s = s10 / 10
        val dec = s10 % 10
        return if (h > 0) {
            if (dec == 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            else String.format(Locale.US, "%d:%02d:%02d.%d", h, m, s, dec)
        } else {
            if (dec == 0L) String.format(Locale.US, "%02d:%02d", m, s)
            else String.format(Locale.US, "%02d:%02d.%d", m, s, dec)
        }
    }

    /**
     * Exact port of show_kf_at() awk parser:
     * Reads compact ffprobe packet lines with flags=K, prefers pts_time else dts_time.
     * Start locks to [computeSafeNoAccurateSeekSec] (adaptive buffer with 5ms floor preventing jump to prior GOP).
     * End locks to raw next_kf PTS.
     */
    fun parseKeyframePackets(
        ffprobeOutput: String,
        targetSec: Double,
        isStart: Boolean
    ): KeyframePointResult {
        var prevKf: Double? = null
        var nextKf: Double? = null
        val allKeyframes = mutableListOf<Double>()
        var afterTargetCount = 0
        var lastFmt = ""

        for (line in ffprobeOutput.lineSequence()) {
            if (!line.contains("flags=K")) continue
            var pts = ""
            var dts = ""
            for (token in line.split('|')) {
                when {
                    token.startsWith("pts_time=") -> pts = token.removePrefix("pts_time=").trim()
                    token.startsWith("dts_time=") -> dts = token.removePrefix("dts_time=").trim()
                }
            }
            val rawTime = if (pts.isNotEmpty() && pts != "N/A") pts else dts
            val value = rawTime.toDoubleOrNull() ?: continue

            if (value <= targetSec + 0.05) {
                prevKf = value
            }
            if (nextKf == null && value >= targetSec - 0.05) {
                nextKf = value
            }
            if (value > targetSec + 0.05) {
                afterTargetCount++
            }
            val fmt = formatKeyframeTime(value)
            if (fmt != lastFmt) {
                allKeyframes.add(value)
                lastFmt = fmt
            }
            // Never break before capturing at least 2 keyframes past targetSec so sparse 10s-30s+
            // GOP videos always expose the next keyframe option for user trimming decisions.
            if (value > targetSec + 20.0 && afterTargetCount >= 2) break
        }

        val nearbySet = linkedMapOf<String, Double>()
        fun addKf(kf: Double?) {
            if (kf == null) return
            val fmt = formatKeyframeTime(kf)
            if (!nearbySet.containsKey(fmt)) {
                nearbySet[fmt] = kf
            }
        }

        // Include standard ±18s neighborhood first
        for (kf in allKeyframes) {
            if (kf >= targetSec - 18.0 && kf <= targetSec + 18.0) {
                addKf(kf)
            }
        }

        // Always guarantee immediate previous & next keyframe choices even when GOP distance > 18s
        addKf(prevKf)
        addKf(nextKf)
        val strictlyBefore = allKeyframes.filter { it < (prevKf ?: targetSec) - 0.05 }
        addKf(strictlyBefore.lastOrNull())
        val strictlyAfter = allKeyframes.filter { it > targetSec + 0.05 }
        addKf(strictlyAfter.firstOrNull())
        if (strictlyAfter.size >= 2) {
            addKf(strictlyAfter[1])
        }

        val nearby = nearbySet.values.sorted()

        val recommendedRaw = if (isStart) {
            prevKf?.let { computeSafeNoAccurateSeekSec(it, nearby, endBoundSec = null) }
        } else {
            nextKf
        }
        val recommendedDisplay = if (isStart) {
            prevKf?.let { formatKeyframeTime(it) }
        } else {
            nextKf?.let { formatKeyframeTime(it) }
        }

        return KeyframePointResult(
            targetSec = targetSec,
            prevKf = prevKf,
            nextKf = nextKf,
            recommendedRawSec = recommendedRaw,
            recommendedDisplay = recommendedDisplay,
            nearbyKeyframes = nearby
        )
    }

    /**
     * Computes a safe `-noaccurate_seek -ss` probe timestamp inside `[startKfSec, nextKfAfter)`
     * so FFmpeg's `avformat_seek_file(..., AVSEEK_FLAG_BACKWARD)` ALWAYS lands on [startKfSec]
     * and NEVER jumps back to the previous keyframe on MKV/MP4 files with B-frame reorder delay
     * (125–250ms PTS-DTS delta + negative audio priming `format.start_time`).
     *
     * Because `-noaccurate_seek` always snaps backward to the nearest keyframe `<= ss`, any value
     * safely past `startKfSec + reorderMargin` and strictly before `nextKfAfter` starts cleanly
     * on `startKfSec` with zero audio/video frames dropped.
     */
    fun computeSafeNoAccurateSeekSec(
        startKfSec: Double,
        nearbyKeyframes: List<Double> = emptyList(),
        endBoundSec: Double? = null
    ): Double {
        if (startKfSec <= 0.001) return 0.0
        val nextKfAfter = nearbyKeyframes.firstOrNull { it > startKfSec + 0.05 }
        val rawOffset = when {
            nextKfAfter != null -> minOf(0.45, (nextKfAfter - startKfSec) * 0.48)
            endBoundSec != null && endBoundSec > startKfSec + 0.05 ->
                minOf(0.35, (endBoundSec - startKfSec) * 0.25)
            else -> 0.35
        }
        val safeOffset = rawOffset.coerceAtLeast(0.005)
        val bounded = if (endBoundSec != null && endBoundSec > startKfSec + 0.02) {
            minOf(startKfSec + safeOffset, endBoundSec - 0.01)
        } else {
            startKfSec + safeOffset
        }
        return bounded.coerceAtLeast(startKfSec + 0.005)
    }

    /**
     * Picks up to [maxCount] keyframes symmetrically centered around [targetSec] so dense 1s-GOP
     * gallery videos always display both earlier keyframes (e.g. 12, 13, 14) and later keyframes
     * (e.g. 16, 17, 18) instead of truncating only the first 12.
     */
    fun selectCenteredKeyframes(
        keyframes: List<Double>,
        targetSec: Double,
        maxCount: Int = 12
    ): List<Double> {
        if (keyframes.size <= maxCount) return keyframes
        val beforeOrAt = keyframes.filter { it <= targetSec + 0.05 }
        val after = keyframes.filter { it > targetSec + 0.05 }
        val half = maxCount / 2

        var takeBefore = minOf(beforeOrAt.size, half)
        var takeAfter = minOf(after.size, maxCount - takeBefore)
        val remaining = maxCount - (takeBefore + takeAfter)
        if (remaining > 0) {
            if (beforeOrAt.size > takeBefore) {
                takeBefore = minOf(beforeOrAt.size, takeBefore + remaining)
            } else if (after.size > takeAfter) {
                takeAfter = minOf(after.size, takeAfter + remaining)
            }
        }

        val pickedBefore = beforeOrAt.takeLast(takeBefore)
        val pickedAfter = after.take(takeAfter)
        return (pickedBefore + pickedAfter).sorted()
    }

    /**
     * Exact extension mapping for Mode 9 (Orijinal lossless audio extraction).
     */
    fun resolveOriginalAudioExtension(audioCodec: String?): String {
        val c = audioCodec?.lowercase(Locale.US) ?: return "mka"
        return when {
            c == "aac" -> "m4a"
            c == "opus" -> "opus"
            c == "mp3" -> "mp3"
            c == "vorbis" -> "ogg"
            c == "flac" -> "flac"
            c == "ac3" -> "ac3"
            c == "eac3" -> "eac3"
            c == "alac" -> "m4a"
            c.startsWith("pcm_") -> "wav"
            else -> "mka"
        }
    }

    fun resolveMimeType(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "ts", "m2ts", "mts" -> "video/mp2t"
            "flv" -> "video/x-flv"
            "3gp" -> "video/3gpp"
            "ogv" -> "video/ogg"
            "mpg", "mpeg" -> "video/mpeg"
            "wmv" -> "video/x-ms-wmv"
            "m3u8" -> "application/vnd.apple.mpegurl"
            "m4a", "m4b" -> "audio/mp4"
            "aac" -> "audio/aac"
            "mp3" -> "audio/mpeg"
            "opus" -> "audio/opus"
            "ogg" -> "audio/ogg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "aif", "aiff" -> "audio/aiff"
            "ac3" -> "audio/ac3"
            "eac3" -> "audio/eac3"
            "dts" -> "audio/vnd.dts"
            "wma" -> "audio/x-ms-wma"
            "amr" -> "audio/amr"
            "mka" -> "audio/x-matroska"
            "srt" -> "application/x-subrip"
            "ass", "ssa" -> "text/x-ssa"
            "vtt" -> "text/vtt"
            "gif" -> "image/gif"
            "png" -> "image/png"
            "apng" -> "image/apng"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "tif", "tiff" -> "image/tiff"
            "avif" -> "image/avif"
            "txt", "log", "lrc" -> "text/plain"
            "json" -> "application/json"
            "csv" -> "text/csv"
            "xml" -> "application/xml"
            else -> "application/octet-stream"
        }
    }

    fun isVideoFileName(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in setOf("mp4", "m4v", "mkv", "webm", "mov", "avi", "ts", "m2ts", "mts", "flv", "3gp", "ogv", "mpg", "mpeg", "wmv")
    }

    fun formatSizeBytes(bytes: Long): String {
        if (bytes <= 0L) return "?"
        val mb = bytes / 1048576.0
        return when {
            mb >= 1024.0 -> String.format(Locale.US, "%.2f GB", mb / 1024.0)
            mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
            else -> String.format(Locale.US, "%d KB", (bytes / 1024L).coerceAtLeast(1L))
        }
    }

    fun formatDurationShort(
        durationSec: Double?,
        strings: AppStrings = AppLanguageController.currentStrings()
    ): String {
        if (durationSec == null || durationSec <= 0.0) return "?"
        return String.format(Locale.US, "%.1f %s", durationSec, strings.secondsUnitShort)
    }

    fun formatElapsedTime(
        elapsedSec: Double,
        strings: AppStrings = AppLanguageController.currentStrings()
    ): String {
        val safe = elapsedSec.coerceAtLeast(0.0)
        return if (safe < 60.0) {
            String.format(Locale.US, "%.1f %s", safe, strings.secondsUnitShort)
        } else {
            val totalSec = safe.toLong()
            val h = totalSec / 3600
            val m = (totalSec % 3600) / 60
            val s = totalSec % 60
            if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            else String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    /**
     * Live telemetry status line formatted with aesthetic MB display (e.g. `15.6mb`):
     * TR: Süre: 24.6 / 61.4 sn | 1.34x | 15.6mb
     * EN: Time: 24.6 / 61.4 s | 1.34x | 15.6mb
     */
    fun formatTelemetryLine(
        currentSec: Double,
        totalDurationSec: Double?,
        percent: Int?,
        speed: String,
        sizeKb: Long,
        includePercent: Boolean = false,
        strings: AppStrings = AppLanguageController.currentStrings()
    ): String {
        val curStr = String.format(Locale.US, "%.1f", currentSec.coerceAtLeast(0.0))
        val sizePart = if (sizeKb > 0L) {
            val mb = (sizeKb / 1024.0).coerceAtLeast(0.1)
            " | ${String.format(Locale.US, "%.1fmb", mb)}"
        } else {
            ""
        }
        val speedPart = speed.ifBlank { "..." }
        val unit = strings.secondsUnitShort
        return if (totalDurationSec != null && totalDurationSec > 0.0) {
            val durStr = String.format(Locale.US, "%.1f", totalDurationSec)
            val pctPart = if (includePercent && percent != null) " (${strings.formatPercent(percent)})" else ""
            "${strings.telemetryPrefix}: $curStr / $durStr $unit$pctPart | $speedPart$sizePart"
        } else {
            "${strings.telemetryPrefix}: $curStr $unit | $speedPart$sizePart"
        }
    }

    /**
     * Computes effective FFmpeg start/end strings and exact clip duration for Mode 5 (Trim).
     * Explicit user-selected keyframes (`selectedStartKfSec` / `selectedEndKfSec`) ALWAYS take
     * final authority; lossless start keyframes use [computeSafeNoAccurateSeekSec] so FFmpeg's
     * `-noaccurate_seek` lands cleanly on the exact chosen keyframe even on MKV/HEVC B-frame
     * files (never jumping backward to the previous keyframe), while `clipDur` reflects the exact
     * keyframe-to-keyframe duration.
     */
    fun resolveTrimRange(
        config: ModeConfigState,
        mediaDurationSec: Double?
    ): Triple<String?, String?, Double?> {
        val startRaw = config.startTimeInput.trim().replace(" ", "").replace(',', '.')
        val endRaw = config.endTimeInput.trim().replace(" ", "").replace(',', '.')

        val useKeyframes = config.trimCutStrategy == TrimCutStrategy.LOSSLESS_KEYFRAME &&
            config.trimTimeChoice == TrimTimeChoice.SNAP_KEYFRAMES

        val resolvedEndKfSec: Double? = when {
            !useKeyframes -> null
            config.selectedEndKfSec != null -> config.selectedEndKfSec
            endRaw.isEmpty() -> null
            config.trimScan.endScan?.nextKf != null -> config.trimScan.endScan.nextKf
            config.trimScan.endScan?.recommendedRawSec != null -> config.trimScan.endScan.recommendedRawSec
            else -> null
        }

        val resolvedStartKfSec: Double? = when {
            !useKeyframes -> null
            config.selectedStartKfSec != null -> config.selectedStartKfSec
            startRaw.isEmpty() -> null
            config.trimScan.startScan?.prevKf != null -> config.trimScan.startScan.prevKf
            else -> null
        }

        val validDuration = mediaDurationSec?.takeIf { it.isFinite() && it > 0.0 }
        val rawEndSec = resolvedEndKfSec ?: endRaw.takeIf { it.isNotEmpty() }?.let { parseTimestampToSeconds(it) }
        val clampedEndSec = if (rawEndSec != null && validDuration != null && rawEndSec > validDuration) {
            validDuration
        } else {
            rawEndSec
        }

        val effectiveEnd = when {
            resolvedEndKfSec != null -> formatRawSeconds(clampedEndSec ?: resolvedEndKfSec)
            endRaw.isEmpty() -> null
            clampedEndSec != null && rawEndSec != null && clampedEndSec < rawEndSec -> formatRawSeconds(clampedEndSec)
            else -> endRaw
        }
        val endBoundSec = clampedEndSec ?: mediaDurationSec

        val effectiveStart = when {
            resolvedStartKfSec != null -> {
                val seekSec = computeSafeNoAccurateSeekSec(
                    startKfSec = resolvedStartKfSec,
                    nearbyKeyframes = config.trimScan.startScan?.nearbyKeyframes.orEmpty(),
                    endBoundSec = endBoundSec
                )
                formatRawSeconds(seekSec)
            }
            startRaw.isEmpty() -> null
            useKeyframes && config.trimScan.startScan?.recommendedRawSec != null ->
                formatRawSeconds(config.trimScan.startScan.recommendedRawSec)
            else -> startRaw
        }

        val ss = resolvedStartKfSec
            ?: if (effectiveStart == null) 0.0 else parseTimestampToSeconds(effectiveStart)
        val ee = clampedEndSec ?: mediaDurationSec
        val clipDur = if (ss != null && ee != null && ee > ss) ee - ss else null
        return Triple(effectiveStart, effectiveEnd, clipDur)
    }

    /**
     * Exact UI/preview timestamps WITHOUT FFmpeg's `-noaccurate_seek` probe offset so that
     * selected keyframe chips, time text boxes, slider handles, summary bar, and frame preview
     * thumbnails always agree 1:1.
     */
    fun resolveTrimPreviewSeconds(
        config: ModeConfigState,
        mediaDurationSec: Double?
    ): Triple<Double?, Double?, Double?> {
        val startRaw = config.startTimeInput.trim().replace(" ", "").replace(',', '.')
        val endRaw = config.endTimeInput.trim().replace(" ", "").replace(',', '.')

        val useKeyframes = config.trimCutStrategy == TrimCutStrategy.LOSSLESS_KEYFRAME &&
            config.trimTimeChoice == TrimTimeChoice.SNAP_KEYFRAMES

        val startSec = when {
            useKeyframes && config.selectedStartKfSec != null -> config.selectedStartKfSec
            startRaw.isEmpty() -> null
            useKeyframes && config.trimScan.startScan?.prevKf != null -> config.trimScan.startScan.prevKf
            else -> parseTimestampToSeconds(startRaw)
        }
        val endSec = when {
            useKeyframes && config.selectedEndKfSec != null -> config.selectedEndKfSec
            endRaw.isEmpty() -> null
            useKeyframes && config.trimScan.endScan?.nextKf != null -> config.trimScan.endScan.nextKf
            else -> parseTimestampToSeconds(endRaw)
        }

        val ss = startSec ?: 0.0
        val ee = when {
            endSec == null -> mediaDurationSec
            mediaDurationSec != null && mediaDurationSec.isFinite() && mediaDurationSec > 0.0 &&
                !isTrimEndBeyondDuration(endSec, mediaDurationSec) -> endSec.coerceAtMost(mediaDurationSec)
            else -> endSec
        }
        val clipDur = if (ee != null && ee > ss) ee - ss else null
        return Triple(startSec, endSec, clipDur)
    }

    /**
     * Safe lossless keyframe bracket around a requested [ProcessingMode.TRIM_VIDEO] range so Turbo
     * recovery steps (Remux, Audio-Only AAC, Video-Only, Video+Audio) process only the short clip
     * instead of the entire movie while keeping millimetric A/V sync.
     */
    data class TrimPreCutBracket(
        val origStartSec: Double,
        val origEndSec: Double?,
        val safeStartKfSec: Double,
        val safeEndKfSec: Double?,
        val expectedSpanSec: Double?,
        val nextKfAfterStartSec: Double? = null,
        val priorStartCandidates: List<Double> = emptyList()
    )

    /**
     * True when [config] is a strict sub-range trim that materially benefits from an automatic
     * lossless keyframe pre-cut before running FFmpeg Turbo preparation.
     */
    fun shouldPreCutTrimForTurboPrep(
        config: ModeConfigState,
        mediaDurationSec: Double?
    ): Boolean {
        if (config.mode != ProcessingMode.TRIM_VIDEO) return false
        val (startSec, endSec, _) = resolveTrimPreviewSeconds(config, mediaDurationSec)
        val origStart = startSec?.coerceAtLeast(0.0) ?: 0.0
        val origEnd = endSec?.let { endVal ->
            if (mediaDurationSec != null && mediaDurationSec > 0.0) endVal.coerceAtMost(mediaDurationSec) else endVal
        }
        if (origEnd != null && origEnd <= origStart + 0.05) return false
        val trimsFront = origStart > 0.5
        val trimsTail = origEnd != null && mediaDurationSec != null && (mediaDurationSec - origEnd) > 2.0
        return trimsFront || trimsTail
    }

    /**
     * Resolves safe bracketing keyframes (`safeStartKfSec <= origStartSec` and
     * `safeEndKfSec >= origEndSec + 0.15` when trimming the tail) from FFprobe keyframe scans.
     * Rejects non-zero broadcast clock offsets (e.g. raw MPEG-TS PCR) so callers safely fall back.
     */
    fun resolveTrimPreCutBracket(
        origStartSec: Double,
        origEndSec: Double?,
        mediaDurationSec: Double?,
        startScan: KeyframePointResult?,
        endScan: KeyframePointResult?
    ): TrimPreCutBracket? {
        val safeOrigStart = origStartSec.coerceAtLeast(0.0)
        val safeOrigEnd = origEndSec?.let { endVal ->
            if (mediaDurationSec != null && mediaDurationSec > 0.0) endVal.coerceAtMost(mediaDurationSec) else endVal
        }
        if (safeOrigEnd != null && safeOrigEnd <= safeOrigStart + 0.05) return null

        val safeEndKf: Double? = when {
            safeOrigEnd == null -> null
            mediaDurationSec != null && safeOrigEnd >= mediaDurationSec - 0.5 -> null
            else -> {
                // Pick the first keyframe safely at or after (origEnd + 0.15s) so B-frames around
                // origEnd are guaranteed present for Media3's frame-accurate clipping.
                val comfortableAfter = endScan?.nearbyKeyframes?.firstOrNull { it >= safeOrigEnd + 0.15 }
                val fallbackAfter = endScan?.nextKf?.takeIf { it >= safeOrigEnd }
                val candidate = comfortableAfter ?: fallbackAfter
                when {
                    candidate == null || !candidate.isFinite() -> null
                    candidate <= safeOrigStart + 0.05 -> null
                    mediaDurationSec != null && candidate >= mediaDurationSec - 0.1 -> null
                    else -> candidate
                }
            }
        }

        val safeStartKf: Double = if (safeOrigStart <= 0.05) {
            0.0
        } else {
            val strictBefore = startScan?.nearbyKeyframes?.lastOrNull { it <= safeOrigStart + 0.001 }
            val candidate = strictBefore ?: startScan?.prevKf?.takeIf { it <= safeOrigStart + 0.001 }
            when {
                candidate != null && candidate.isFinite() && candidate >= 0.0 && candidate <= safeOrigStart + 0.5 ->
                    candidate
                // If user starts within the first 2 minutes and no earlier keyframe was reported,
                // starting at 0.0 still safely trims the tail when safeEndKf is bounded.
                candidate == null && safeOrigStart <= 120.0 && safeEndKf != null ->
                    0.0
                else ->
                    return null
            }
        }

        if (safeEndKf != null && safeEndKf <= safeStartKf + 0.1) return null

        // Only worth pre-cutting if the bracket actually skips a meaningful chunk of the source
        val effectiveEnd = safeEndKf ?: mediaDurationSec
        val expectedSpan = effectiveEnd?.let { (it - safeStartKf).coerceAtLeast(0.1) }
        if (safeStartKf <= 0.25 && safeEndKf == null) {
            return null
        }

        val startNearby = startScan?.nearbyKeyframes.orEmpty()
        val nextKfAfterStart = startNearby.firstOrNull { it > safeStartKf + 0.05 }
        val priorCandidates = startNearby
            .filter { it < safeStartKf - 0.05 && it >= 0.0 }
            .sortedDescending()
            .take(3)

        return TrimPreCutBracket(
            origStartSec = safeOrigStart,
            origEndSec = safeOrigEnd,
            safeStartKfSec = safeStartKf,
            safeEndKfSec = safeEndKf,
            expectedSpanSec = expectedSpan,
            nextKfAfterStartSec = nextKfAfterStart,
            priorStartCandidates = priorCandidates
        )
    }

    /**
     * Builds zero-reencode lossless keyframe slice FFmpeg arguments (`-noaccurate_seek -c copy`)
     * into either `.mkv` (universal lossless intermediate accepting DTS/TrueHD/Vorbis/PCM/Hi10P)
     * or `.mp4` (direct Remux pre-cut), using [computeSafeNoAccurateSeekSec] so Matroska B-frame
     * files land cleanly on [TrimPreCutBracket.safeStartKfSec] instead of jumping one GOP earlier.
     */
    fun buildTrimPreCutArgs(
        inputPath: String,
        outputPath: String,
        bracket: TrimPreCutBracket,
        hasAudio: Boolean,
        isHevcVideo: Boolean = false
    ): List<String> {
        val args = mutableListOf("-y")
        if (bracket.safeStartKfSec > 0.001) {
            val safeSeekSec = computeSafeNoAccurateSeekSec(
                startKfSec = bracket.safeStartKfSec,
                nearbyKeyframes = listOfNotNull(bracket.nextKfAfterStartSec),
                endBoundSec = bracket.safeEndKfSec
            )
            args.addAll(
                listOf(
                    "-noaccurate_seek",
                    "-ss", formatRawSeconds(safeSeekSec)
                )
            )
        }
        if (bracket.safeEndKfSec != null) {
            args.addAll(listOf("-to", formatRawSeconds(bracket.safeEndKfSec)))
        }
        args.addAll(listOf("-i", inputPath, "-map", "0:V:0"))
        if (hasAudio) {
            args.addAll(listOf("-map", "0:a:0?"))
        }
        args.addAll(
            listOf(
                "-c", "copy",
                "-sn", "-dn",
                "-map_chapters", "-1",
                "-map_metadata:s", "-1",
                "-avoid_negative_ts", "make_zero",
                "-max_muxing_queue_size", "1024"
            )
        )
        if (outputPath.endsWith(".mp4", ignoreCase = true)) {
            if (isHevcVideo) {
                args.addAll(listOf("-tag:v", "hvc1"))
            }
            args.addAll(listOf("-movflags", "+faststart"))
        }
        args.add(outputPath)
        return args
    }

    /**
     * Computes the exact millimetric relative trim range inside a pre-cut prepared clip:
     *
     * `adjustedStart = (origStartSec - actualStartKfSec) + firstVideoPtsSec`
     * `adjustedEnd   = (origEndSec   - actualStartKfSec) + firstVideoPtsSec`
     *
     * Including `firstVideoPtsSec` accounts for any leading audio packet / B-frame reorder shift
     * after `-avoid_negative_ts make_zero`, keeping video frames and transcoded AAC samples
     * aligned to 0.000 ms.
     *
     * If an exotic Open-GOP container still jumped back to an earlier keyframe in
     * [TrimPreCutBracket.priorStartCandidates], automatically matches its span against
     * [preparedDurationSec] instead of discarding the pre-cut and encoding the entire movie.
     * Returns `null` only if the probed duration is truly inconsistent with every known keyframe.
     */
    fun computeAdjustedTrimConfigAfterPreCut(
        originalTargetConfig: ModeConfigState,
        bracket: TrimPreCutBracket,
        preparedDurationSec: Double?,
        preparedFirstVideoPtsSec: Double = 0.0
    ): ModeConfigState? {
        val requestedDur = bracket.origEndSec?.let { it - bracket.origStartSec }
        var effectiveStartKfSec = bracket.safeStartKfSec

        if (preparedDurationSec != null) {
            if (!preparedDurationSec.isFinite() || preparedDurationSec <= 0.05) return null
            if (requestedDur != null && preparedDurationSec < requestedDur - 0.35) return null
            if (bracket.safeEndKfSec != null &&
                bracket.expectedSpanSec != null &&
                kotlin.math.abs(preparedDurationSec - bracket.expectedSpanSec) > 3.5
            ) {
                // Check if FFmpeg cleanly landed on an earlier known keyframe (e.g. exotic Open-GOP)
                val matchedPrior = bracket.priorStartCandidates.firstOrNull { priorKf ->
                    val priorSpan = bracket.safeEndKfSec - priorKf
                    kotlin.math.abs(preparedDurationSec - priorSpan) <= 2.5
                }
                if (matchedPrior != null) {
                    effectiveStartKfSec = matchedPrior
                } else {
                    return null
                }
            }
        }

        val safeV0 = preparedFirstVideoPtsSec
            .takeIf { it.isFinite() && it >= -0.5 && it <= 5.0 }
            ?.coerceAtLeast(0.0)
            ?: 0.0

        val adjustedStart = ((bracket.origStartSec - effectiveStartKfSec) + safeV0)
            .coerceAtLeast(0.0)
        val adjustedEnd = bracket.origEndSec?.let { endOrig ->
            val rawEnd = (endOrig - effectiveStartKfSec) + safeV0
            if (preparedDurationSec != null) rawEnd.coerceAtMost(preparedDurationSec) else rawEnd
        }

        if (adjustedEnd != null && adjustedEnd <= adjustedStart + 0.05) return null
        if (preparedDurationSec != null && adjustedStart >= preparedDurationSec - 0.05) return null

        return originalTargetConfig.copy(
            startTimeInput = formatRawSeconds(adjustedStart),
            endTimeInput = adjustedEnd?.let { formatRawSeconds(it) } ?: "",
            trimCutStrategy = TrimCutStrategy.PRECISE_REENCODE,
            trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES,
            selectedStartKfSec = null,
            selectedEndKfSec = null,
            trimScan = TrimScanState()
        )
    }

    /**
     * Merges automatically scanned start ([computeSafeNoAccurateSeekSec] over `prevKf`) and end (`nextKf`) keyframes into a
     * lossless trim configuration when the user did not manually pick keyframes, preserving any
     * manual selection and guarding against invalid reversed ranges.
     */
    fun applyAutoScannedKeyframes(
        config: ModeConfigState,
        mediaDurationSec: Double?,
        startScan: KeyframePointResult?,
        endScan: KeyframePointResult?
    ): ModeConfigState {
        if (config.mode != ProcessingMode.TRIM_VIDEO ||
            config.trimCutStrategy != TrimCutStrategy.LOSSLESS_KEYFRAME ||
            config.trimTimeChoice != TrimTimeChoice.SNAP_KEYFRAMES
        ) {
            return config
        }
        val mergedStartScan = config.trimScan.startScan ?: startScan
        val mergedEndScan = config.trimScan.endScan ?: endScan
        if (mergedStartScan == config.trimScan.startScan && mergedEndScan == config.trimScan.endScan) {
            return config
        }
        val candidate = config.copy(
            trimScan = config.trimScan.copy(
                startScan = mergedStartScan,
                endScan = mergedEndScan
            )
        )
        val (effStart, effEnd, clipDur) = resolveTrimRange(candidate, mediaDurationSec)
        val startSec = effStart?.let { parseTimestampToSeconds(it) }
        val endSec = effEnd?.let { parseTimestampToSeconds(it) }
        if (startSec != null && endSec != null && (clipDur == null || clipDur <= 0.05)) {
            return config
        }
        return candidate
    }

    fun isHevcCodec(videoCodec: String?): Boolean {
        val c = videoCodec?.lowercase(Locale.US)?.trim().orEmpty()
        return c == "hevc" || c == "h265" || c == "h.265" || c == "hvc1" || c == "hev1"
    }

    /**
     * Resolves the safest 100% lossless container extension for [TrimSubMode.FULL_LOSSLESS]:
     * - Keeps `.mkv` when the source is Matroska/WebM and carries non-MP4-native audio
     *   (DTS, TrueHD, AC-3, E-AC-3, FLAC, Opus, Vorbis, PCM, ALAC, etc.) or non-MP4 video,
     *   OR when [preserveSubtitles] is enabled and the source carries ASS/SSA or bitmap
     *   (PGS/VobSub) subtitles that would lose styling or fail in MP4 `mov_text`.
     * - Uses `.mp4` (with `-tag:v hvc1` for HEVC) for MP4/MOV sources or MKV files whose tracks
     *   are already universally MP4-native (H.264/HEVC/AV1 + AAC/MP3 or silent).
     */
    fun isMp4NativeVideoCodec(codec: String?): Boolean {
        val v = codec?.lowercase(Locale.US).orEmpty()
        return v.isBlank() || v in setOf("h264", "avc", "avc1", "hevc", "h265", "hvc1", "hev1", "av1", "av01", "mpeg4")
    }

    fun isMp4NativeAudioCodec(codec: String?): Boolean {
        val a = codec?.lowercase(Locale.US).orEmpty()
        return a.isBlank() || a in setOf("aac", "mp3")
    }

    private fun isMovTextCodec(codec: String): Boolean {
        val c = codec.lowercase(Locale.US)
        return c == "mov_text" || c == "tx3g"
    }

    /**
     * Returns true when preserving embedded subtitles should target `.mkv` (`-map 0:s? -c:s copy`)
     * instead of transcoding into ISO-BMFF `mov_text`.
     *
     * Prevents `libavcodec/movtextenc` out-of-memory (`-12`) crashes when MKV movies carry many
     * subtitle tracks (e.g. 20–30 tracks), preserves ASS/SSA styling + attached fonts, and keeps
     * bitmap subtitles (PGS/VobSub) that MP4 cannot carry. When an ISO-BMFF source (`.mp4`, `.mov`,
     * `.m4v`) already carries exclusively `mov_text`/`tx3g` tracks (no ASS or bitmap tracks),
     * returns `false` even for `> 2` tracks because MP4 preserves them with `-c:s copy` (no
     * `movtextenc` OOM risk and full MP4 compatibility without Matroska rejecting `mov_text`).
     */
    fun shouldPreferMkvForSubtitles(
        media: MediaInfo,
        preserveSubtitles: Boolean
    ): Boolean {
        if (!preserveSubtitles || !media.hasSubtitles) return false
        val srcExt = media.extension.lowercase(Locale.US).trimStart('.')
        val srcIsIsoBmff = srcExt in setOf("mp4", "mov", "m4v")
        val allAlreadyMovText = media.subtitleTracks.all { isMovTextCodec(it.codec) }
        if (srcIsIsoBmff && allAlreadyMovText && !media.hasAssSubtitles && !media.hasBitmapSubtitles) {
            return false
        }
        return media.hasAssSubtitles ||
            media.hasBitmapSubtitles ||
            media.subtitleTracks.size > 2 ||
            srcExt in setOf("mkv", "webm", "mka")
    }

    /**
     * Resolves the safest output container extension (`"mkv"` vs `"mp4"`) across trim and CRF modes:
     * - Chooses `"mkv"` when preserving Matroska/ASS/bitmap/multi-track (>2) subtitles so FFmpeg
     *   performs zero-transcode `-map 0:s? -c:s copy` instead of OOM-prone `mov_text` encoding.
     * - Chooses `"mkv"` when copying non-MP4-native audio (e.g. MKV `eac3`/`ac3`/`dts`/`truehd`/
     *   `opus`/`flac`/`vorbis`/`pcm_*`, which breaks Android HW `MediaPlayer` with
     *   `track 1: codec frame size is not set` if force-wrapped into `.mp4`), while keeping
     *   already-valid `.mp4`/`.mov`/`.m4v` sources in `.mp4`.
     * - Chooses `"mkv"` when copying non-MP4-native video from Matroska/WebM.
     */
    fun resolveSafeVideoOutputExtension(
        media: MediaInfo,
        audioIsCopied: Boolean,
        preserveSubtitles: Boolean,
        videoIsCopied: Boolean = false
    ): String {
        if (shouldPreferMkvForSubtitles(media, preserveSubtitles)) {
            return "mkv"
        }
        val srcExt = media.extension.lowercase(Locale.US)
        val srcIsMatroskaFamily = srcExt in setOf("mkv", "webm", "mka")
        val srcIsIsoBmff = srcExt in setOf("mp4", "mov", "m4v")
        if (audioIsCopied && media.hasAudio && !srcIsIsoBmff && !isMp4NativeAudioCodec(media.audioCodec)) {
            return "mkv"
        }
        if (videoIsCopied && srcIsMatroskaFamily && !isMp4NativeVideoCodec(media.videoCodec)) {
            return "mkv"
        }
        return "mp4"
    }

    /**
     * Resolves the safest 100% lossless container extension for [TrimSubMode.FULL_LOSSLESS]:
     * - Keeps `.mkv` when the source is Matroska/WebM and carries non-MP4-native audio
     *   (DTS, TrueHD, AC-3, E-AC-3, FLAC, Opus, Vorbis, PCM, ALAC, etc.) or non-MP4 video,
     *   OR when [preserveSubtitles] is enabled on MKV/ASS/bitmap/multi-track subtitle sources.
     * - Uses `.mp4` (with `-tag:v hvc1` for HEVC) for MP4/MOV sources or MKV files whose tracks
     *   are already universally MP4-native (H.264/HEVC/AV1 + AAC/MP3 or silent).
     */
    fun resolveFullLosslessTrimExtension(
        media: MediaInfo,
        preserveSubtitles: Boolean = false
    ): String = resolveSafeVideoOutputExtension(
        media = media,
        audioIsCopied = true,
        preserveSubtitles = preserveSubtitles,
        videoIsCopied = true
    )

    /**
     * Returns the exact ordered list of subtitle tracks mapped to output subtitle streams
     * `0..size-1` by [appendSubtitlePreservationArgs] for [outputExtension].
     */
    fun resolvePreservedSubtitleTracks(
        media: MediaInfo,
        outputExtension: String,
        preserveSubtitles: Boolean
    ): List<SubtitleTrackInfo> {
        if (!preserveSubtitles || !media.hasSubtitles) return emptyList()
        return when (outputExtension.lowercase(Locale.US).trimStart('.')) {
            "mkv", "mka" -> media.subtitleTracks.sortedBy { it.subtitleStreamIndex }
            "mp4", "mov", "m4v", "webm" -> media.subtitleTracks.filter { it.isTextBased }
            else -> emptyList()
        }
    }

    /**
     * Safely maps or drops embedded subtitle tracks according to the target container so FFmpeg
     * NEVER fails on incompatible subtitle codecs (e.g. PGS/VobSub into MP4, or `mov_text`/`tx3g`
     * into Matroska):
     * - OFF or no subtitles: `-sn -dn` (identical to baseline, 0 overhead).
     * - `.mkv` / `.mka`: `-map 0:s?` with `-c:s copy` for Matroska-compatible codecs, `-c:s srt`
     *   when all preserved tracks are `mov_text`/`tx3g`, or `-c:s copy` + per-stream `-c:s:<idx> srt`
     *   overrides for `mov_text`/`tx3g` tracks in mixed sources (+ `-map 0:t? -c:t copy` for ASS fonts).
     * - `.mp4` / `.mov` / `.m4v`: maps ONLY text tracks (`-map 0:s:<idx>`) with `-c:s copy` when
     *   already `mov_text`/`tx3g`, or `-c:s mov_text` otherwise.
     * - `.webm`: maps ONLY text tracks with `-c:s webvtt`.
     * - Other containers (`ts`, `avi`, `flv`, `3gp`): `-sn -dn`.
     */
    fun appendSubtitlePreservationArgs(
        args: MutableList<String>,
        media: MediaInfo,
        outputExtension: String,
        preserveSubtitles: Boolean
    ) {
        if (!preserveSubtitles || !media.hasSubtitles) {
            args.addAll(listOf("-sn", "-dn"))
            return
        }
        args.add("-dn")
        val ext = outputExtension.lowercase(Locale.US).trimStart('.')
        when (ext) {
            "mkv", "mka" -> {
                val preservedTracks = resolvePreservedSubtitleTracks(media, ext, preserveSubtitles = true)
                val allMovText = preservedTracks.isNotEmpty() && preservedTracks.all { isMovTextCodec(it.codec) }
                val hasMovText = preservedTracks.any { isMovTextCodec(it.codec) }
                args.addAll(listOf("-map", "0:s?"))
                when {
                    allMovText -> {
                        args.addAll(listOf("-c:s", "srt"))
                    }
                    hasMovText -> {
                        args.addAll(listOf("-c:s", "copy"))
                        preservedTracks.forEachIndexed { outIdx, track ->
                            if (isMovTextCodec(track.codec)) {
                                args.addAll(listOf("-c:s:$outIdx", "srt"))
                            }
                        }
                    }
                    else -> {
                        args.addAll(listOf("-c:s", "copy"))
                    }
                }
                if (media.hasAssSubtitles) {
                    args.addAll(listOf("-map", "0:t?", "-c:t", "copy"))
                }
            }
            "mp4", "mov", "m4v" -> {
                val textTracks = resolvePreservedSubtitleTracks(media, ext, preserveSubtitles = true)
                if (textTracks.isEmpty()) {
                    args.add("-sn")
                } else {
                    for (t in textTracks) {
                        args.addAll(listOf("-map", "0:s:${t.subtitleStreamIndex}"))
                    }
                    val allAlreadyMovText = textTracks.all { isMovTextCodec(it.codec) }
                    args.addAll(listOf("-c:s", if (allAlreadyMovText) "copy" else "mov_text"))
                }
            }
            "webm" -> {
                val textTracks = resolvePreservedSubtitleTracks(media, ext, preserveSubtitles = true)
                if (textTracks.isEmpty()) {
                    args.add("-sn")
                } else {
                    for (t in textTracks) {
                        args.addAll(listOf("-map", "0:s:${t.subtitleStreamIndex}"))
                    }
                    args.addAll(listOf("-c:s", "webvtt"))
                }
            }
            else -> {
                args.add("-sn")
            }
        }
    }

    private fun sanitizeStreamTagValue(raw: String?, ignoreUnd: Boolean = false): String? {
        val cleaned = raw?.replace('\r', ' ')?.replace('\n', ' ')?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        if (ignoreUnd && cleaned.equals("und", ignoreCase = true)) return null
        return cleaned
    }

    /**
     * Prevents trimmed clips from inheriting bogus full-movie durations (e.g. `02:23:38` on a
     * 12-second clip) across all four [TrimSubMode] paths:
     * 1. Enforces an output-side `-t <clipDur>` ceiling whenever an explicit end bound exists so
     *    no sparse subtitle or trailing audio packet can ever extend past the trimmed window.
     * 2. Drops movie chapters (`-map_chapters -1`).
     * 3. Strips stale per-stream `mkvmerge` / MakeMKV statistics tags (`DURATION*`, `BPS*`,
     *    `NUMBER_OF_FRAMES*`, `NUMBER_OF_BYTES*`, `_STATISTICS_*`) via `-map_metadata:s -1`, then
     *    restores primary audio `language`/`title`, every preserved subtitle track's `language` &
     *    `title` at its exact output stream index, and MKV ASS font attachment metadata so players
     *    keep multi-subtitle labels and embedded fonts without failing header writes.
     * 4. When at least one subtitle stream is preserved, attaches FFmpeg's built-in `setts`
     *    subtitle bitstream filter (`-bsf:s`) so pre-start negative-PTS packets (e.g. 2-byte
     *    `mov_text` filler packets) clamp cleanly to `0` under `-avoid_negative_ts make_zero`
     *    and trailing subtitle packet `DURATION` values are truncated to `clipDur` without
     *    re-encoding subtitles.
     */
    fun appendTrimDurationAndMetadataArgs(
        args: MutableList<String>,
        media: MediaInfo,
        outputExtension: String,
        preserveSubtitles: Boolean,
        endT: String?,
        clipDur: Double?
    ) {
        val boundedClipDur = if (endT != null && clipDur != null && clipDur.isFinite() && clipDur > 0.0) {
            clipDur
        } else {
            null
        }
        if (boundedClipDur != null) {
            args.addAll(listOf("-t", formatRawSeconds(boundedClipDur)))
        }
        args.addAll(listOf("-map_chapters", "-1", "-map_metadata:s", "-1"))

        val ext = outputExtension.lowercase(Locale.US).trimStart('.')
        val mapsAssAttachments = preserveSubtitles &&
            media.hasSubtitles &&
            (ext == "mkv" || ext == "mka") &&
            media.hasAssSubtitles
        if (mapsAssAttachments && media.attachmentStreamCount > 0) {
            for (attIdx in 0 until media.attachmentStreamCount) {
                args.addAll(listOf("-map_metadata:s:t:$attIdx", "0:s:t:$attIdx"))
            }
        }

        if (media.hasAudio) {
            sanitizeStreamTagValue(media.audioLanguage, ignoreUnd = true)?.let { lang ->
                args.addAll(listOf("-metadata:s:a:0", "language=$lang"))
            }
            sanitizeStreamTagValue(media.audioTitle)?.let { title ->
                args.addAll(listOf("-metadata:s:a:0", "title=$title"))
            }
        }

        val preservedSubs = resolvePreservedSubtitleTracks(media, ext, preserveSubtitles)
        if (preservedSubs.isNotEmpty()) {
            val subtitleSettsExpr = if (boundedClipDur != null) {
                "setts=ts=max(0\\,PTS):duration=min(max(1\\,DURATION+min(0\\,PTS))\\,max(1\\,${formatRawSeconds(boundedClipDur)}/TB-max(0\\,PTS)))"
            } else {
                "setts=ts=max(0\\,PTS):duration=max(1\\,DURATION+min(0\\,PTS))"
            }
            args.addAll(listOf("-bsf:s", subtitleSettsExpr))
        }
        preservedSubs.forEachIndexed { outIdx, track ->
            sanitizeStreamTagValue(track.language, ignoreUnd = true)?.let { lang ->
                args.addAll(listOf("-metadata:s:s:$outIdx", "language=$lang"))
            }
            sanitizeStreamTagValue(track.title)?.let { title ->
                args.addAll(listOf("-metadata:s:s:$outIdx", "title=$title"))
            }
        }
    }

    /**
     * Converts FFprobe rational or decimal mastering-display values into the canonical x265
     * `master-display` parameter (`G(gx,gy)B(bx,by)R(rx,ry)WP(wpx,wpy)L(maxL,minL)`), or `null`
     * when any coordinate/luminance component is missing or invalid.
     */
    fun parseMasteringDisplayToX265(
        greenXRaw: String?,
        greenYRaw: String?,
        blueXRaw: String?,
        blueYRaw: String?,
        redXRaw: String?,
        redYRaw: String?,
        whiteXRaw: String?,
        whiteYRaw: String?,
        maxLumRaw: String?,
        minLumRaw: String?
    ): String? {
        fun parseRationalOrDouble(raw: String?): Double? {
            val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val slash = s.indexOf('/')
            val value = if (slash > 0 && slash < s.lastIndex) {
                val num = s.substring(0, slash).trim().toDoubleOrNull() ?: return null
                val den = s.substring(slash + 1).trim().toDoubleOrNull() ?: return null
                if (den == 0.0) return null
                num / den
            } else {
                s.toDoubleOrNull() ?: return null
            }
            return value.takeIf { it.isFinite() && it >= 0.0 }
        }
        fun scaleChroma(raw: String?): Long? {
            val v = parseRationalOrDouble(raw) ?: return null
            val scaled = kotlin.math.round(v * 50_000.0).toLong()
            return scaled.takeIf { it in 1L..50_000L }
        }
        fun scaleLuminance(raw: String?, allowZero: Boolean): Long? {
            val v = parseRationalOrDouble(raw) ?: return null
            val scaled = kotlin.math.round(v * 10_000.0).toLong()
            return if (allowZero) scaled.takeIf { it >= 0L } else scaled.takeIf { it > 0L }
        }

        val gx = scaleChroma(greenXRaw) ?: return null
        val gy = scaleChroma(greenYRaw) ?: return null
        val bx = scaleChroma(blueXRaw) ?: return null
        val by = scaleChroma(blueYRaw) ?: return null
        val rx = scaleChroma(redXRaw) ?: return null
        val ry = scaleChroma(redYRaw) ?: return null
        val wpx = scaleChroma(whiteXRaw) ?: return null
        val wpy = scaleChroma(whiteYRaw) ?: return null
        val maxL = scaleLuminance(maxLumRaw, allowZero = false) ?: return null
        val minL = scaleLuminance(minLumRaw, allowZero = true) ?: return null
        if (maxL < minL) return null
        return "G($gx,$gy)B($bx,$by)R($rx,$ry)WP($wpx,$wpy)L($maxL,$minL)"
    }

    private val VALID_COLOR_PRIMARIES = setOf(
        "bt709", "bt470m", "bt470bg", "smpte170m", "smpte240m",
        "film", "bt2020", "smpte428", "smpte431", "smpte432"
    )
    private val VALID_COLOR_TRANSFERS = setOf(
        "bt709", "bt470m", "bt470bg", "smpte170m", "smpte240m", "linear",
        "log100", "log316", "iec61966-2-4", "bt1361e", "iec61966-2-1",
        "bt2020-10", "bt2020-12", "smpte2084", "smpte428", "arib-std-b67"
    )
    private val VALID_COLOR_SPACES = setOf(
        "gbr", "bt709", "fcc", "bt470bg", "smpte170m", "smpte240m", "ycgco",
        "bt2020nc", "bt2020c", "smpte2085", "chroma-derived-nc", "chroma-derived-c", "ictcp"
    )

    private data class ColorAndHdrPlan(
        val tonemapFilter: String? = null,
        val setparamsFilter: String? = null,
        val ffmpegColorArgs: List<String> = emptyList(),
        val x265ColorParams: List<String> = emptyList(),
        val resolvedColorSpace: String? = null,
        val resolvedColorRange: String? = null
    )

    private fun buildSetparamsFilter(
        prim: String?,
        trc: String?,
        space: String?,
        range: String?
    ): String? {
        val opts = mutableListOf<String>()
        if (prim != null) opts.add("color_primaries=$prim")
        if (trc != null) opts.add("color_trc=$trc")
        if (space != null) opts.add("colorspace=$space")
        if (range != null) opts.add("range=$range")
        return if (opts.isEmpty()) null else "setparams=${opts.joinToString(":")}"
    }

    private fun normalizeColorPrimary(raw: String?): String? {
        val v = raw?.trim()?.lowercase(Locale.US) ?: return null
        return v.takeIf { it in VALID_COLOR_PRIMARIES }
    }

    private fun normalizeColorTransfer(raw: String?): String? {
        val v = raw?.trim()?.lowercase(Locale.US) ?: return null
        return v.takeIf { it in VALID_COLOR_TRANSFERS }
    }

    private fun normalizeColorSpace(raw: String?): String? {
        val v = raw?.trim()?.lowercase(Locale.US) ?: return null
        return v.takeIf { it in VALID_COLOR_SPACES }
    }

    private fun normalizeColorRange(raw: String?): Pair<String, String>? {
        return when (raw?.trim()?.lowercase(Locale.US)) {
            "tv", "limited", "mpeg" -> "tv" to "limited"
            "pc", "full", "jpeg" -> "pc" to "full"
            else -> null
        }
    }

    internal const val LIBPLACEBO_HDR_TO_SDR_TONEMAP_FILTER =
        "libplacebo=tonemapping=bt.2390:peak_detect=true:contrast_recovery=0.3:gamut_mode=perceptual:" +
            "colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=tv:format=yuv420p," +
            "sidedata=mode=delete:type=MASTERING_DISPLAY_METADATA," +
            "sidedata=mode=delete:type=CONTENT_LIGHT_LEVEL"

    internal const val LIBPLACEBO_WIDE_GAMUT_SDR_TO_BT709_FILTER =
        "libplacebo=gamut_mode=perceptual:colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=tv:format=yuv420p"

    private val WIDE_GAMUT_SDR_PRIMARIES = setOf("bt2020", "smpte432", "smpte431")
    private val WIDE_GAMUT_SDR_MATRICES = setOf("bt2020nc", "bt2020c")

    internal data class WideGamutSdrInput(
        val inPrim: String,
        val inTrc: String,
        val inMatrix: String,
        val inRange: String
    )

    /**
     * Resolves explicit source colorimetry for non-HDR wide-gamut SDR sources that lose color/contrast
     * when encoded straight down to 8-bit BT.709 without gamut compression:
     * - Case A (AOSP 4K wide-gamut default): 4K+ 10-bit/12-bit source with `space == "bt709"` and
     *   unspecified primaries/transfer → `bt2020 / bt709 / bt709 / <range>`.
     * - Case B (Explicit wide-gamut SDR): non-HDR-transfer source tagged with BT.2020 / P3 primaries
     *   (`bt2020`, `smpte432`, `smpte431`) or BT.2020 matrix (`bt2020nc`, `bt2020c`).
     * Returns `null` for explicit HDR (PQ/HLG) and normal SDR (`bt709`, `smpte170m`, `bt470bg`, <4K, 8-bit).
     */
    internal fun resolveWideGamutSdrInput(media: MediaInfo): WideGamutSdrInput? {
        if (media.hasExplicitHdrTransfer) return null
        val prim = normalizeColorPrimary(media.colorPrimaries)
        val trc = normalizeColorTransfer(media.colorTransfer)
        val space = normalizeColorSpace(media.colorSpace)
        val inRange = normalizeColorRange(media.colorRange)?.first ?: "tv"
        val isSourceHighBitDepth = media.bitDepthIn == "10bit" || media.bitDepthIn == "12bit"

        if (isSourceHighBitDepth &&
            media.isUhd4kOrLarger &&
            prim == null &&
            trc == null &&
            space == "bt709"
        ) {
            return WideGamutSdrInput(
                inPrim = "bt2020",
                inTrc = "bt709",
                inMatrix = "bt709",
                inRange = inRange
            )
        }

        if (prim in WIDE_GAMUT_SDR_PRIMARIES || space in WIDE_GAMUT_SDR_MATRICES) {
            return WideGamutSdrInput(
                inPrim = prim ?: "bt2020",
                inTrc = trc ?: "bt709",
                inMatrix = space ?: "bt2020nc",
                inRange = inRange
            )
        }

        return null
    }

    internal fun hasWideGamutSdrSource(media: MediaInfo): Boolean =
        resolveWideGamutSdrInput(media) != null

    /**
     * Returns `true` when [config] runs a video re-encode filtergraph (so HDR->SDR tone-mapping
     * can actually execute) rather than video stream-copy or audio-only extraction.
     */
    internal fun modeReencodesVideo(config: ModeConfigState): Boolean = when (config.mode) {
        ProcessingMode.DISCORD_20MB,
        ProcessingMode.WHATSAPP_100MB,
        ProcessingMode.GMAIL_25MB,
        ProcessingMode.CUSTOM_SIZE,
        ProcessingMode.VIDEO_ONLY_CRF,
        ProcessingMode.VIDEO_AND_AUDIO_CRF -> true
        ProcessingMode.TRIM_VIDEO ->
            config.trimSubMode == TrimSubMode.CRF_AUDIO_COPY ||
                config.trimSubMode == TrimSubMode.CRF_AUDIO_AAC
        ProcessingMode.EMBED_SUBTITLES ->
            config.subtitleEmbedMode == SubtitleEmbedMode.HARDSUB
        ProcessingMode.REMUX_FORMAT,
        ProcessingMode.AUDIO_ONLY_AAC,
        ProcessingMode.EXTRACT_AUDIO,
        ProcessingMode.CUSTOM_COMMAND -> false
    }

    /**
     * Resolves colorimetry preservation (zero encoding-speed overhead), HDR->SDR tone-mapping,
     * and wide-gamut SDR->BT.709 gamut compression:
     * - Explicit HDR (`smpte2084` / `arib-std-b67`) encoded down to 8-bit (`BIT_8`):
     *   - When [useLibplaceboTonemap] is true: uses Vulkan GPU `libplacebo` BT.2390 tone-mapping
     *     with perceptual gamut compression and strips ONLY HDR10 static side data
     *     (`MASTERING_DISPLAY_METADATA`, `CONTENT_LIGHT_LEVEL`) so portrait `DISPLAYMATRIX` stays intact.
     *   - Else when [enableHdrToSdrTonemap] is true (`zscale` + `tonemap` available): inserts Hable
     *     HDR->SDR BT.709 tone-mapping after any downscale so 8-bit outputs never look washed out in HW/HW+.
     * - Non-HDR wide-gamut SDR ([resolveWideGamutSdrInput]) encoded down to 8-bit (`BIT_8`):
     *   - When [useLibplaceboTonemap] is true: tags source gamut via `setparams` and maps perceptually
     *     to BT.709 8-bit via Vulkan GPU `libplacebo`.
     *   - Else when [enableHdrToSdrTonemap] is true (`zscale` available): maps gamut to BT.709 8-bit via CPU `zscale`.
     * - 10-bit HEVC (`BIT_10`) or normal SDR encodes: preserves exact valid source VUI colorimetry
     *   (`-color_primaries`, `-color_trc`, `-colorspace`, `-color_range`, x265 VUI & HDR10 SEI,
     *   and metadata-only `setparams` so FFmpeg 9.0.2 never overwrites encoder `color_primaries`/
     *   `color_trc` from untagged AVFrames and always emits the MP4 `colr` (`nclx`) box).
     * - For 4K 10-bit/12-bit sources carrying only `color_space=bt709` with unspecified primaries
     *   and transfer targeting 10-bit output, preserves Android AOSP's `PrimariesBT2020` wide gamut
     *   (`HAL_DATASPACE_STANDARD_BT2020`) while keeping BT.709 matrix and transfer so 4K and
     *   downscaled outputs match the original playback gamut bit-for-bit.
     */
    private fun buildColorAndHdrPlan(
        media: MediaInfo,
        targetBitDepth: BitDepthOption,
        enableHdrToSdrTonemap: Boolean,
        useLibplaceboTonemap: Boolean = false
    ): ColorAndHdrPlan {
        val prim = normalizeColorPrimary(media.colorPrimaries)
        val trc = normalizeColorTransfer(media.colorTransfer)
        val space = normalizeColorSpace(media.colorSpace)
        val rangePair = normalizeColorRange(media.colorRange)

        // HDR -> 8-bit SDR tone-mapping (only when source carries an explicit HDR transfer curve)
        if (media.hasExplicitHdrTransfer && targetBitDepth == BitDepthOption.BIT_8) {
            if (!useLibplaceboTonemap && !enableHdrToSdrTonemap) {
                return ColorAndHdrPlan()
            }
            val tonemapVf = if (useLibplaceboTonemap) {
                LIBPLACEBO_HDR_TO_SDR_TONEMAP_FILTER
            } else {
                val inTrc = trc ?: "smpte2084"
                val inPrim = prim ?: "bt2020"
                val inMatrix = space ?: "bt2020nc"
                val inRange = rangePair?.first ?: "tv"
                "zscale=tin=$inTrc:min=$inMatrix:pin=$inPrim:rin=$inRange:t=linear:npl=100," +
                    "format=gbrpf32le," +
                    "tonemap=tonemap=hable:desat=0," +
                    "zscale=p=bt709:t=bt709:m=bt709:r=tv," +
                    "format=yuv420p"
            }
            return ColorAndHdrPlan(
                tonemapFilter = tonemapVf,
                setparamsFilter = null,
                ffmpegColorArgs = listOf(
                    "-color_primaries", "bt709",
                    "-color_trc", "bt709",
                    "-colorspace", "bt709",
                    "-color_range", "tv"
                ),
                x265ColorParams = listOf(
                    "colorprim=bt709",
                    "transfer=bt709",
                    "colormatrix=bt709",
                    "range=limited"
                ),
                resolvedColorSpace = "bt709",
                resolvedColorRange = "tv"
            )
        }

        // Wide-gamut SDR (non-HDR transfer) -> 8-bit BT.709 gamut compression
        if (targetBitDepth == BitDepthOption.BIT_8 && !media.hasExplicitHdrTransfer) {
            val wideGamut = resolveWideGamutSdrInput(media)
            if (wideGamut != null && (useLibplaceboTonemap || enableHdrToSdrTonemap)) {
                val gamutVf = if (useLibplaceboTonemap) {
                    "setparams=color_primaries=${wideGamut.inPrim}:" +
                        "color_trc=${wideGamut.inTrc}:" +
                        "colorspace=${wideGamut.inMatrix}:" +
                        "range=${wideGamut.inRange}," +
                        LIBPLACEBO_WIDE_GAMUT_SDR_TO_BT709_FILTER
                } else {
                    "zscale=pin=${wideGamut.inPrim}:" +
                        "tin=${wideGamut.inTrc}:" +
                        "min=${wideGamut.inMatrix}:" +
                        "rin=${wideGamut.inRange}:" +
                        "p=bt709:t=bt709:m=bt709:r=tv,format=yuv420p"
                }
                return ColorAndHdrPlan(
                    tonemapFilter = gamutVf,
                    setparamsFilter = null,
                    ffmpegColorArgs = listOf(
                        "-color_primaries", "bt709",
                        "-color_trc", "bt709",
                        "-colorspace", "bt709",
                        "-color_range", "tv"
                    ),
                    x265ColorParams = listOf(
                        "colorprim=bt709",
                        "transfer=bt709",
                        "colormatrix=bt709",
                        "range=limited"
                    ),
                    resolvedColorSpace = "bt709",
                    resolvedColorRange = "tv"
                )
            }
        }

        // Do not stamp wide-gamut HDR tags onto an un-tonemapped 8-bit output
        if (media.isHdrVideo && targetBitDepth == BitDepthOption.BIT_8) {
            return ColorAndHdrPlan()
        }

        var resolvedPrim = prim
        var resolvedTrc = trc
        var resolvedSpace = space
        var resolvedRange = rangePair

        val isSourceHighBitDepth = media.bitDepthIn == "10bit" || media.bitDepthIn == "12bit"
        if (!media.isHdrVideo) {
            if (resolvedPrim == null &&
                resolvedTrc == null &&
                resolvedSpace == "bt709" &&
                media.isUhd4kOrLarger &&
                isSourceHighBitDepth &&
                targetBitDepth == BitDepthOption.BIT_10
            ) {
                // Match AOSP ColorUtils::setDefaultCodecColorAspectsIfNeeded() 4K wide-gamut
                // default (PrimariesBT2020 -> HAL_DATASPACE_STANDARD_BT2020) while keeping the
                // source's BT.709 YUV matrix, SDR transfer, and limited range.
                resolvedPrim = "bt2020"
                resolvedTrc = "bt709"
                if (resolvedRange == null) resolvedRange = "tv" to "limited"
            } else {
                val inferredSdr = when (resolvedSpace) {
                    "bt709" -> "bt709"
                    "smpte170m" -> "smpte170m"
                    "bt470bg" -> "bt470bg"
                    else -> when {
                        resolvedPrim == "bt709" || resolvedTrc == "bt709" -> "bt709"
                        resolvedPrim == "smpte170m" || resolvedTrc == "smpte170m" -> "smpte170m"
                        resolvedPrim == "bt470bg" || resolvedTrc == "bt470bg" -> "bt470bg"
                        else -> null
                    }
                }
                if (inferredSdr != null) {
                    if (resolvedPrim == null) resolvedPrim = inferredSdr
                    if (resolvedTrc == null) resolvedTrc = inferredSdr
                    if (resolvedSpace == null) resolvedSpace = inferredSdr
                    if (resolvedRange == null) resolvedRange = "tv" to "limited"
                }
            }
        } else if (targetBitDepth == BitDepthOption.BIT_10 &&
            (resolvedTrc == "smpte2084" || resolvedTrc == "arib-std-b67")
        ) {
            // Complete missing HDR10/HLG BT.2020 tags so movenc always writes a complete MP4 colr box
            if (resolvedPrim == null) resolvedPrim = "bt2020"
            if (resolvedSpace == null) resolvedSpace = "bt2020nc"
            if (resolvedRange == null) resolvedRange = "tv" to "limited"
        }

        val ffArgs = mutableListOf<String>()
        val x265Params = mutableListOf<String>()
        if (resolvedPrim != null) {
            ffArgs.addAll(listOf("-color_primaries", resolvedPrim))
            x265Params.add("colorprim=$resolvedPrim")
        }
        if (resolvedTrc != null) {
            ffArgs.addAll(listOf("-color_trc", resolvedTrc))
            x265Params.add("transfer=$resolvedTrc")
        }
        if (resolvedSpace != null) {
            ffArgs.addAll(listOf("-colorspace", resolvedSpace))
            x265Params.add("colormatrix=$resolvedSpace")
        }
        if (resolvedRange != null) {
            ffArgs.addAll(listOf("-color_range", resolvedRange.first))
            x265Params.add("range=${resolvedRange.second}")
        }
        if (targetBitDepth == BitDepthOption.BIT_10) {
            if (resolvedTrc == "smpte2084") {
                x265Params.add("hdr10=1")
                x265Params.add("hdr10-opt=1")
                media.hdrMasterDisplay?.takeIf { it.isNotBlank() }?.let {
                    x265Params.add("master-display=$it")
                }
                media.hdrMaxCll?.takeIf { it.isNotBlank() }?.let {
                    x265Params.add("max-cll=$it")
                }
            } else if (resolvedTrc == "arib-std-b67") {
                x265Params.add("atc-sei=18")
            }
        }
        return ColorAndHdrPlan(
            tonemapFilter = null,
            setparamsFilter = buildSetparamsFilter(
                prim = resolvedPrim,
                trc = resolvedTrc,
                space = resolvedSpace,
                range = resolvedRange?.first
            ),
            ffmpegColorArgs = ffArgs,
            x265ColorParams = x265Params,
            resolvedColorSpace = resolvedSpace,
            resolvedColorRange = resolvedRange?.first
        )
    }

    private fun joinVideoFilters(vararg filters: String?): String? {
        val parts = filters.mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(",")
    }

    /**
     * Non-blocking container/codec compatibility hint for [ProcessingMode.REMUX_FORMAT].
     */
    fun checkRemuxCompatibilityHint(
        media: MediaInfo,
        target: RemuxOutputFormat,
        strings: AppStrings
    ): String? {
        val v = media.videoCodec?.lowercase(Locale.US).orEmpty()
        val a = media.audioCodec?.lowercase(Locale.US).orEmpty()
        return when (target) {
            RemuxOutputFormat.WEBM -> {
                val vOk = v.isBlank() || v in setOf("vp8", "vp9", "av1", "av01")
                val aOk = a.isBlank() || a in setOf("opus", "vorbis")
                if (!vOk || !aOk) strings.remuxCompatWebmNote else null
            }
            RemuxOutputFormat.FLV -> {
                val vOk = v.isBlank() || v in setOf("h264", "avc", "avc1", "flv1", "vp6", "vp6f")
                val aOk = a.isBlank() || a in setOf("aac", "mp3")
                if (!vOk || !aOk) strings.remuxCompatFlvNote else null
            }
            RemuxOutputFormat.THREE_GP -> {
                val vOk = v.isBlank() || v in setOf("h264", "avc", "avc1", "mpeg4", "h263")
                val aOk = a.isBlank() || a in setOf("aac", "amr_nb", "amr_wb")
                if (!vOk || !aOk) strings.remuxCompat3gpNote else null
            }
            RemuxOutputFormat.MP4,
            RemuxOutputFormat.MOV,
            RemuxOutputFormat.M4V -> {
                if (a.isNotBlank() && a !in setOf("aac", "mp3", "ac3", "eac3", "alac", "opus", "flac")) {
                    strings.remuxCompatIsoAudioNote(a.uppercase(Locale.US), target.label)
                } else {
                    null
                }
            }
            else -> null
        }
    }

    /**
     * Computes the exact output filename following every naming rule of the script.
     */
    fun computeOutputFileName(
        media: MediaInfo,
        config: ModeConfigState,
        strings: AppStrings = AppLanguageController.currentStrings()
    ): String {
        val base = media.baseName.ifBlank { "video" }
        val codecTag = config.codec.tag
        val bitTag = config.bitDepth.tag
        val crfVal = config.codec.crf
        val clipTag = strings.fileTagClip
        val silentTag = strings.fileTagSilent
        val origTag = strings.fileTagOriginal
        val audioTag = strings.fileTagAudio

        return when (config.mode) {
            ProcessingMode.DISCORD_20MB -> "${base}_${codecTag}${bitTag}_20MB.mp4"
            ProcessingMode.WHATSAPP_100MB -> "${base}_${codecTag}${bitTag}_100MB.mp4"
            ProcessingMode.GMAIL_25MB -> "${base}_${codecTag}${bitTag}_25MB.mp4"
            ProcessingMode.CUSTOM_SIZE -> {
                val mb = parsePositiveDouble(config.targetMbInput) ?: 10.0
                "${base}_${codecTag}${bitTag}_${formatMbTag(mb)}MB.mp4"
            }
            ProcessingMode.TRIM_VIDEO -> {
                when (config.trimSubMode) {
                    TrimSubMode.FULL_LOSSLESS -> "${base}_${clipTag}.${resolveFullLosslessTrimExtension(media, config.preserveSubtitles)}"
                    TrimSubMode.VIDEO_LOSSLESS_AUDIO_AAC -> {
                        val ext = resolveSafeVideoOutputExtension(
                            media = media,
                            audioIsCopied = false,
                            preserveSubtitles = config.preserveSubtitles,
                            videoIsCopied = true
                        )
                        if (!media.hasAudio) "${base}_${clipTag}_${silentTag}.$ext"
                        else {
                            val ab = normalizeAudioBitrate(config.audioBitrateInput, 192)
                            "${base}_${clipTag}_AAC_${ab}k.$ext"
                        }
                    }
                    TrimSubMode.CRF_AUDIO_COPY -> {
                        val ext = resolveSafeVideoOutputExtension(
                            media = media,
                            audioIsCopied = true,
                            preserveSubtitles = config.preserveSubtitles
                        )
                        "${base}_${clipTag}_${codecTag}${bitTag}_CRF${crfVal}.$ext"
                    }
                    TrimSubMode.CRF_AUDIO_AAC -> {
                        val ext = resolveSafeVideoOutputExtension(
                            media = media,
                            audioIsCopied = false,
                            preserveSubtitles = config.preserveSubtitles
                        )
                        if (!media.hasAudio) "${base}_${clipTag}_${codecTag}${bitTag}_CRF${crfVal}_${silentTag}.$ext"
                        else {
                            val ab = normalizeAudioBitrate(config.audioBitrateInput, 192)
                            "${base}_${clipTag}_${codecTag}${bitTag}_CRF${crfVal}_AAC_${ab}k.$ext"
                        }
                    }
                }
            }
            ProcessingMode.REMUX_FORMAT -> "${base}_Remux.${config.remuxFormat.extension}"
            ProcessingMode.AUDIO_ONLY_AAC -> {
                val ab = normalizeAudioBitrate(config.audioBitrateInput, 256)
                val ext = resolveSafeVideoOutputExtension(
                    media = media,
                    audioIsCopied = false,
                    preserveSubtitles = config.preserveSubtitles,
                    videoIsCopied = true
                )
                "${base}_AAC_${ab}k.$ext"
            }
            ProcessingMode.VIDEO_ONLY_CRF -> {
                val ext = resolveSafeVideoOutputExtension(
                    media = media,
                    audioIsCopied = true,
                    preserveSubtitles = config.preserveSubtitles
                )
                "${base}_${codecTag}${bitTag}_CRF${crfVal}.$ext"
            }
            ProcessingMode.VIDEO_AND_AUDIO_CRF -> {
                val ext = resolveSafeVideoOutputExtension(
                    media = media,
                    audioIsCopied = false,
                    preserveSubtitles = config.preserveSubtitles
                )
                if (!media.hasAudio) "${base}_${codecTag}${bitTag}_CRF${crfVal}_${silentTag}.$ext"
                else {
                    val ab = normalizeAudioBitrate(config.audioBitrateInput, 256)
                    "${base}_${codecTag}${bitTag}_CRF${crfVal}_AAC_${ab}k.$ext"
                }
            }
            ProcessingMode.EXTRACT_AUDIO -> {
                when (config.audioExtractFormat) {
                    AudioExtractFormat.ORIGINAL -> {
                        val ext = resolveOriginalAudioExtension(media.audioCodec)
                        "${base}_${origTag}.$ext"
                    }
                    AudioExtractFormat.FLAC -> {
                        if (media.audioCodec.equals("flac", ignoreCase = true)) {
                            "${base}_${audioTag}.flac"
                        } else if (media.is24BitCapableAudioSource) {
                            "${base}_${audioTag}_24bit.flac"
                        } else {
                            "${base}_${audioTag}.flac"
                        }
                    }
                    AudioExtractFormat.AAC -> {
                        if (media.audioCodec.equals("aac", ignoreCase = true)) {
                            "${base}_${audioTag}.m4a"
                        } else {
                            val ab = normalizeAudioBitrate(config.audioBitrateInput, 256)
                            "${base}_${audioTag}_${ab}k.m4a"
                        }
                    }
                    AudioExtractFormat.MP3 -> {
                        if (media.audioCodec.equals("mp3", ignoreCase = true)) {
                            "${base}_${audioTag}.mp3"
                        } else {
                            val ab = normalizeAudioBitrate(config.audioBitrateInput, 256, maxKbps = 320)
                            "${base}_${audioTag}_${ab}k.mp3"
                        }
                    }
                }
            }
            ProcessingMode.EMBED_SUBTITLES -> {
                when (config.subtitleEmbedMode) {
                    SubtitleEmbedMode.SOFTSUB -> "${base}_Softsub.${config.subtitleSoftsubContainer.extension}"
                    SubtitleEmbedMode.HARDSUB -> {
                        val ext = resolveSafeVideoOutputExtension(
                            media = media,
                            audioIsCopied = true,
                            preserveSubtitles = false
                        )
                        "${base}_Hardsub_${codecTag}${bitTag}_CRF${crfVal}.$ext"
                    }
                }
            }
            ProcessingMode.CUSTOM_COMMAND -> strings.customCommandOutputPlaceholder
        }
    }

    /**
     * Builds exact FFmpeg argument list(s) for modes 1–10.
     * `inputPlaceholder` can be either a preview string ("$IN") or a real SAF parameter / path.
     */
    fun buildFfmpegSteps(
        media: MediaInfo,
        config: ModeConfigState,
        inputTokenProvider: () -> String,
        outputPath: String,
        passLogPrefix: String,
        strings: AppStrings = AppLanguageController.currentStrings(),
        cpuTopology: CpuTopology = CpuTopology.current(),
        subtitleFilePath: String? = null,
        subtitleFontsDirPath: String? = null,
        liveAllowedCpuCount: Int? = null,
        enableHdrToSdrTonemap: Boolean = false,
        useLibplaceboTonemap: Boolean = false
    ): List<FfmpegStepSpec> {
        val codec = config.codec
        val pixFmt = config.bitDepth.pixFmt
        val preset = config.preset.value
        val threadProfile = cpuTopology.computeEncoderThreadProfile(liveAllowedCpuCount)
        val x265BaseParams = threadProfile.buildX265BaseParams()
        val videoEncoderThreads = if (codec == VideoCodecOption.H264) {
            threadProfile.x264EncoderThreads.toString()
        } else {
            "0"
        }
        val outExt = outputPath.substringAfterLast('.', "mp4").lowercase(Locale.US)
        val isIsoBmffOutput = outExt in setOf("mp4", "mov", "m4v")
        val colorPlan = buildColorAndHdrPlan(
            media = media,
            targetBitDepth = config.bitDepth,
            enableHdrToSdrTonemap = enableHdrToSdrTonemap,
            useLibplaceboTonemap = useLibplaceboTonemap
        )
        val scaleColorSpace = if (colorPlan.tonemapFilter == null) colorPlan.resolvedColorSpace else null
        val scaleColorRange = if (colorPlan.tonemapFilter == null) colorPlan.resolvedColorRange else null

        // Closed-GOP (`open-gop=0`) + inline VPS/SPS/PPS (`repeat-headers=1`) has 0% speed impact
        // and prevents Android MediaCodec / MX Player HW decoders from rejecting re-encoded HEVC.
        fun composeX265Params(vararg extraParams: String): String {
            val parts = mutableListOf(x265BaseParams, "open-gop=0", "repeat-headers=1")
            parts.addAll(colorPlan.x265ColorParams)
            for (extra in extraParams) {
                if (extra.isNotBlank()) parts.add(extra)
            }
            return parts.joinToString(":")
        }

        fun addH265CodecArgs(
            args: MutableList<String>,
            emitIsoTag: Boolean,
            vararg extraX265Params: String
        ) {
            if (codec == VideoCodecOption.H265) {
                args.addAll(
                    listOf(
                        "-profile:v",
                        if (config.bitDepth == BitDepthOption.BIT_10) "main10" else "main"
                    )
                )
                if (emitIsoTag) {
                    args.addAll(listOf("-tag:v", "hvc1"))
                }
                args.addAll(listOf("-x265-params", composeX265Params(*extraX265Params)))
            }
        }

        fun addColorArgs(args: MutableList<String>) {
            if (colorPlan.ffmpegColorArgs.isNotEmpty()) {
                args.addAll(colorPlan.ffmpegColorArgs)
            }
        }

        return when (config.mode) {
            ProcessingMode.DISCORD_20MB,
            ProcessingMode.WHATSAPP_100MB,
            ProcessingMode.GMAIL_25MB,
            ProcessingMode.CUSTOM_SIZE -> {
                val targetMb = when (config.mode) {
                    ProcessingMode.DISCORD_20MB -> 20.0
                    ProcessingMode.WHATSAPP_100MB -> 100.0
                    ProcessingMode.GMAIL_25MB -> 25.0
                    else -> parsePositiveDouble(config.targetMbInput) ?: 10.0
                }
                val dur = media.durationSec ?: parsePositiveDouble(config.manualDurationInput) ?: 1.0
                val reqAbps = resolveEffectiveTargetSizeAudioBitrateKbps(media, config, targetMb)
                val plan = calculateAdaptiveTwoPassPlan(
                    targetMb = targetMb,
                    durationSec = dur,
                    audioBitrateKbps = reqAbps,
                    codec = codec,
                    width = media.width,
                    height = media.height,
                    resolution = config.resolution,
                    fpsOption = config.fps,
                    sourceFps = media.fps,
                    sampleAspectRatio = media.sampleAspectRatio
                )
                val vkbps = plan.videoBitrateKbps
                val abps = plan.audioBitrateKbps
                val scaleVf = buildScaleFilter(
                    width = media.width,
                    height = media.height,
                    resolution = config.resolution,
                    needsEvenScale = media.needsEvenScale,
                    sampleAspectRatio = media.sampleAspectRatio,
                    colorSpace = scaleColorSpace,
                    colorRange = scaleColorRange
                )
                val vf = joinVideoFilters(scaleVf, colorPlan.tonemapFilter, colorPlan.setparamsFilter)
                val fpsVal = config.fps.ffmpegValue
                // libx265 lacks VFR ratecontrol and divides target ABR bitrate by FFmpeg's `r_frame_rate`
                // (often 60/120/1000 fps on Android camera/screen-recording VFR, starving outputs by 1.5x-4x).
                // Passing the real average playback FPS restores exact target bitrate while preserving VFR PTS.
                val x265VfrFpsParam = if (
                    codec == VideoCodecOption.H265 &&
                    fpsVal == null &&
                    media.hasVfrRateMismatch
                ) {
                    "fps=${formatX265Fps(media.fps!!)}"
                } else {
                    ""
                }

                val pass1 = mutableListOf("-y", "-i", inputTokenProvider(), "-map", "0:V:0")
                if (fpsVal != null) {
                    pass1.addAll(listOf("-r", fpsVal))
                } else {
                    // Match Pass 1 (-f null) and Pass 2 (.mp4) on the exact same VSYNC_VFR policy so
                    // frame counts and mbtree/cutree stats indices never desync on VFR inputs.
                    pass1.addAll(listOf("-fps_mode", "vfr"))
                }
                vf?.let { pass1.addAll(listOf("-filter_threads", "0", "-vf", it)) }
                pass1.addAll(
                    listOf(
                        "-sn", "-dn",
                        "-c:v", codec.encoder,
                        "-threads", videoEncoderThreads,
                        "-preset", preset,
                        "-b:v", "${vkbps}k",
                        "-pix_fmt", pixFmt
                    )
                )
                addColorArgs(pass1)
                if (codec == VideoCodecOption.H265) {
                    addH265CodecArgs(
                        args = pass1,
                        emitIsoTag = false,
                        "pass=1",
                        "stats=$passLogPrefix.log",
                        x265VfrFpsParam
                    )
                } else {
                    pass1.addAll(listOf("-pass", "1", "-passlogfile", passLogPrefix))
                }
                pass1.addAll(listOf("-an", "-f", "null", "/dev/null"))

                val pass2 = mutableListOf("-y", "-i", inputTokenProvider(), "-map", "0:V:0")
                if (abps > 0) {
                    pass2.addAll(listOf("-map", "0:a:0?"))
                }
                if (fpsVal != null) {
                    pass2.addAll(listOf("-r", fpsVal))
                } else {
                    pass2.addAll(listOf("-fps_mode", "vfr"))
                }
                vf?.let { pass2.addAll(listOf("-filter_threads", "0", "-vf", it)) }
                pass2.addAll(
                    listOf(
                        "-sn", "-dn",
                        "-c:v", codec.encoder,
                        "-threads", videoEncoderThreads,
                        "-preset", preset,
                        "-b:v", "${vkbps}k",
                        "-pix_fmt", pixFmt
                    )
                )
                addColorArgs(pass2)
                if (codec == VideoCodecOption.H265) {
                    addH265CodecArgs(
                        args = pass2,
                        emitIsoTag = isIsoBmffOutput,
                        "pass=2",
                        "stats=$passLogPrefix.log",
                        x265VfrFpsParam
                    )
                } else {
                    pass2.addAll(listOf("-pass", "2", "-passlogfile", passLogPrefix))
                }
                if (abps == 0) {
                    pass2.add("-an")
                } else {
                    appendAacEncodeArgs(pass2, abps, media.audioChannels)
                }
                if (isIsoBmffOutput) {
                    pass2.addAll(listOf("-movflags", "+faststart"))
                }
                pass2.add(outputPath)

                listOf(
                    FfmpegStepSpec(strings.stepPass1, pass1, dur),
                    FfmpegStepSpec(strings.stepPass2, pass2, dur)
                )
            }

            ProcessingMode.TRIM_VIDEO -> {
                val (startT, endT, clipDur) = resolveTrimRange(config, media.durationSec)
                val args = mutableListOf("-y")
                val sourceIsHevc = isHevcCodec(media.videoCodec)
                val srcExt = media.extension.lowercase(Locale.US)
                val needsAacAdtsBsf = isIsoBmffOutput &&
                    media.audioCodec.equals("aac", ignoreCase = true) &&
                    srcExt in setOf("ts", "m2ts", "mts", "flv", "aac")
                when (config.trimSubMode) {
                    TrimSubMode.FULL_LOSSLESS -> {
                        if (startT != null) args.addAll(listOf("-noaccurate_seek", "-ss", startT))
                        if (endT != null) args.addAll(listOf("-to", endT))
                        args.addAll(listOf("-i", inputTokenProvider(), "-map", "0:V:0"))
                        if (media.hasAudio) {
                            args.addAll(listOf("-map", "0:a:0?"))
                        }
                        args.addAll(listOf("-c:v", "copy"))
                        if (media.hasAudio) args.addAll(listOf("-c:a", "copy")) else args.add("-an")
                        appendSubtitlePreservationArgs(args, media, outExt, config.preserveSubtitles)
                        appendTrimDurationAndMetadataArgs(args, media, outExt, config.preserveSubtitles, endT, clipDur)
                        if (isIsoBmffOutput && sourceIsHevc) {
                            args.addAll(listOf("-tag:v", "hvc1"))
                        }
                        if (needsAacAdtsBsf) {
                            args.addAll(listOf("-bsf:a", "aac_adtstoasc"))
                        }
                        args.addAll(
                            listOf(
                                "-avoid_negative_ts", "make_zero",
                                "-max_muxing_queue_size", "1024"
                            )
                        )
                        if (isIsoBmffOutput) {
                            args.addAll(listOf("-movflags", "+faststart"))
                        }
                        args.add(outputPath)
                        listOf(FfmpegStepSpec(strings.stepTrimLossless, args, clipDur))
                    }
                    TrimSubMode.VIDEO_LOSSLESS_AUDIO_AAC -> {
                        if (startT != null) args.addAll(listOf("-noaccurate_seek", "-ss", startT))
                        if (endT != null) args.addAll(listOf("-to", endT))
                        args.addAll(listOf("-i", inputTokenProvider(), "-map", "0:V:0"))
                        if (media.hasAudio) {
                            args.addAll(listOf("-map", "0:a:0?"))
                        }
                        args.addAll(listOf("-c:v", "copy"))
                        appendSubtitlePreservationArgs(args, media, outExt, config.preserveSubtitles)
                        appendTrimDurationAndMetadataArgs(args, media, outExt, config.preserveSubtitles, endT, clipDur)
                        if (isIsoBmffOutput && sourceIsHevc) {
                            args.addAll(listOf("-tag:v", "hvc1"))
                        }
                        val targetAb: Int? = if (!media.hasAudio) {
                            args.add("-an")
                            null
                        } else {
                            val ab = normalizeAudioBitrate(config.audioBitrateInput, 192)
                            appendAacEncodeArgs(args, ab, media.audioChannels)
                            ab
                        }
                        args.addAll(
                            listOf(
                                "-avoid_negative_ts", "make_zero",
                                "-max_muxing_queue_size", "1024"
                            )
                        )
                        if (isIsoBmffOutput) {
                            args.addAll(listOf("-movflags", "+faststart"))
                        }
                        args.add(outputPath)
                        listOf(FfmpegStepSpec(strings.stepTrimVideoLosslessAudioAac(targetAb), args, clipDur))
                    }
                    TrimSubMode.CRF_AUDIO_COPY -> {
                        if (startT != null) args.addAll(listOf("-ss", startT))
                        if (endT != null) args.addAll(listOf("-to", endT))
                        val scaleVf = buildScaleFilter(
                            width = media.width,
                            height = media.height,
                            resolution = config.resolution,
                            needsEvenScale = media.needsEvenScale,
                            sampleAspectRatio = media.sampleAspectRatio,
                            colorSpace = scaleColorSpace,
                            colorRange = scaleColorRange
                        )
                        val vf = joinVideoFilters(scaleVf, colorPlan.tonemapFilter, colorPlan.setparamsFilter)
                        args.addAll(listOf("-i", inputTokenProvider(), "-map", "0:V:0"))
                        if (media.hasAudio) {
                            args.addAll(listOf("-map", "0:a:0?"))
                        }
                        config.fps.ffmpegValue?.let { args.addAll(listOf("-r", it)) }
                        vf?.let { args.addAll(listOf("-filter_threads", "0", "-vf", it)) }
                        appendSubtitlePreservationArgs(args, media, outExt, config.preserveSubtitles)
                        appendTrimDurationAndMetadataArgs(args, media, outExt, config.preserveSubtitles, endT, clipDur)
                        args.addAll(
                            listOf(
                                "-c:v", codec.encoder,
                                "-threads", videoEncoderThreads,
                                "-preset", preset,
                                "-crf", codec.crf.toString(),
                                "-pix_fmt", pixFmt
                            )
                        )
                        addColorArgs(args)
                        addH265CodecArgs(args, emitIsoTag = isIsoBmffOutput)
                        if (!media.hasAudio) {
                            args.add("-an")
                        } else {
                            args.addAll(listOf("-c:a", "copy"))
                            if (needsAacAdtsBsf) {
                                args.addAll(listOf("-bsf:a", "aac_adtstoasc"))
                            }
                        }
                        args.addAll(
                            listOf(
                                "-avoid_negative_ts", "make_zero",
                                "-max_muxing_queue_size", "1024"
                            )
                        )
                        if (isIsoBmffOutput) {
                            args.addAll(listOf("-movflags", "+faststart"))
                        }
                        args.add(outputPath)
                        listOf(
                            FfmpegStepSpec(
                                strings.stepTrimCrfAudioCopy(codec.tag, config.bitDepth.tag, codec.crf, preset),
                                args,
                                clipDur
                            )
                        )
                    }
                    TrimSubMode.CRF_AUDIO_AAC -> {
                        if (startT != null) args.addAll(listOf("-ss", startT))
                        if (endT != null) args.addAll(listOf("-to", endT))
                        val scaleVf = buildScaleFilter(
                            width = media.width,
                            height = media.height,
                            resolution = config.resolution,
                            needsEvenScale = media.needsEvenScale,
                            sampleAspectRatio = media.sampleAspectRatio,
                            colorSpace = scaleColorSpace,
                            colorRange = scaleColorRange
                        )
                        val vf = joinVideoFilters(scaleVf, colorPlan.tonemapFilter, colorPlan.setparamsFilter)
                        args.addAll(listOf("-i", inputTokenProvider(), "-map", "0:V:0"))
                        if (media.hasAudio) {
                            args.addAll(listOf("-map", "0:a:0?"))
                        }
                        config.fps.ffmpegValue?.let { args.addAll(listOf("-r", it)) }
                        vf?.let { args.addAll(listOf("-filter_threads", "0", "-vf", it)) }
                        appendSubtitlePreservationArgs(args, media, outExt, config.preserveSubtitles)
                        appendTrimDurationAndMetadataArgs(args, media, outExt, config.preserveSubtitles, endT, clipDur)
                        args.addAll(
                            listOf(
                                "-c:v", codec.encoder,
                                "-threads", videoEncoderThreads,
                                "-preset", preset,
                                "-crf", codec.crf.toString(),
                                "-pix_fmt", pixFmt
                            )
                        )
                        addColorArgs(args)
                        addH265CodecArgs(args, emitIsoTag = isIsoBmffOutput)
                        val targetAb: Int? = if (!media.hasAudio) {
                            args.add("-an")
                            null
                        } else {
                            val ab = normalizeAudioBitrate(config.audioBitrateInput, 192)
                            appendAacEncodeArgs(args, ab, media.audioChannels)
                            args.addAll(listOf("-af", "aresample=async=1:first_pts=0"))
                            ab
                        }
                        args.addAll(
                            listOf(
                                "-avoid_negative_ts", "make_zero",
                                "-max_muxing_queue_size", "1024"
                            )
                        )
                        if (isIsoBmffOutput) {
                            args.addAll(listOf("-movflags", "+faststart"))
                        }
                        args.add(outputPath)
                        listOf(
                            FfmpegStepSpec(
                                strings.stepTrimCrfAudioAac(codec.tag, config.bitDepth.tag, codec.crf, preset, targetAb),
                                args,
                                clipDur
                            )
                        )
                    }
                }
            }

            ProcessingMode.REMUX_FORMAT -> {
                val targetFmt = config.remuxFormat
                val args = mutableListOf("-y", "-i", inputTokenProvider(), "-map", "0:V:0")
                if (media.hasAudio) {
                    args.addAll(listOf("-map", "0:a:0?"))
                }
                args.addAll(listOf("-c:v", "copy"))
                if (media.hasAudio) args.addAll(listOf("-c:a", "copy")) else args.add("-an")
                appendSubtitlePreservationArgs(args, media, targetFmt.extension, config.preserveSubtitles)
                if (targetFmt.isIsoBmff && isHevcCodec(media.videoCodec)) {
                    args.addAll(listOf("-tag:v", "hvc1"))
                }
                val srcExt = media.extension.lowercase(Locale.US)
                if (targetFmt.isIsoBmff &&
                    media.audioCodec.equals("aac", ignoreCase = true) &&
                    srcExt in setOf("ts", "m2ts", "mts", "flv", "aac")
                ) {
                    args.addAll(listOf("-bsf:a", "aac_adtstoasc"))
                }
                args.addAll(
                    listOf(
                        "-avoid_negative_ts", "make_zero",
                        "-max_muxing_queue_size", "1024"
                    )
                )
                if (targetFmt.isIsoBmff) {
                    args.addAll(listOf("-movflags", "+faststart"))
                }
                args.add(outputPath)
                listOf(FfmpegStepSpec(strings.stepRemuxFormat(targetFmt.label), args, media.durationSec))
            }

            ProcessingMode.AUDIO_ONLY_AAC -> {
                val ab = normalizeAudioBitrate(config.audioBitrateInput, 256)
                val args = mutableListOf("-y", "-i", inputTokenProvider(), "-map", "0:V:0")
                if (media.hasAudio) {
                    args.addAll(listOf("-map", "0:a:0?"))
                }
                args.addAll(listOf("-c:v", "copy"))
                appendSubtitlePreservationArgs(args, media, outExt, config.preserveSubtitles)
                if (isIsoBmffOutput && isHevcCodec(media.videoCodec)) {
                    args.addAll(listOf("-tag:v", "hvc1"))
                }
                appendAacEncodeArgs(args, ab, media.audioChannels)
                args.addAll(
                    listOf(
                        "-avoid_negative_ts", "make_zero",
                        "-max_muxing_queue_size", "1024"
                    )
                )
                if (isIsoBmffOutput) {
                    args.addAll(listOf("-movflags", "+faststart"))
                }
                args.add(outputPath)
                listOf(FfmpegStepSpec(strings.stepAudioOnly(ab), args, media.durationSec))
            }

            ProcessingMode.VIDEO_ONLY_CRF -> {
                val scaleVf = buildScaleFilter(
                    width = media.width,
                    height = media.height,
                    resolution = ResolutionOption.ORIGINAL,
                    needsEvenScale = media.needsEvenScale,
                    colorSpace = scaleColorSpace,
                    colorRange = scaleColorRange
                )
                val vf = joinVideoFilters(scaleVf, colorPlan.tonemapFilter, colorPlan.setparamsFilter)
                val args = mutableListOf("-y", "-i", inputTokenProvider())
                args.addAll(listOf("-map", "0:v:0"))
                if (media.hasAudio) {
                    args.addAll(listOf("-map", "0:a:0?"))
                }
                vf?.let { args.addAll(listOf("-filter_threads", "0", "-vf", it)) }
                appendSubtitlePreservationArgs(args, media, outExt, config.preserveSubtitles)
                args.addAll(
                    listOf(
                        // Keep exact original video frame PTS so -c:a copy never drifts on VFR clips
                        "-fps_mode", "passthrough",
                        "-c:v", codec.encoder,
                        "-threads", videoEncoderThreads,
                        "-preset", preset,
                        "-crf", codec.crf.toString(),
                        "-pix_fmt", pixFmt
                    )
                )
                addColorArgs(args)
                addH265CodecArgs(args, emitIsoTag = isIsoBmffOutput)
                if (!media.hasAudio) {
                    args.add("-an")
                } else {
                    args.addAll(listOf("-c:a", "copy"))
                    val ext = media.extension.lowercase(Locale.US)
                    if (isIsoBmffOutput &&
                        media.audioCodec.equals("aac", ignoreCase = true) &&
                        ext in setOf("ts", "m2ts", "mts", "flv", "aac")
                    ) {
                        args.addAll(listOf("-bsf:a", "aac_adtstoasc"))
                    }
                }
                args.addAll(
                    listOf(
                        "-avoid_negative_ts", "make_zero",
                        "-max_muxing_queue_size", "1024"
                    )
                )
                if (isIsoBmffOutput) {
                    args.addAll(listOf("-movflags", "+faststart"))
                }
                args.add(outputPath)
                listOf(
                    FfmpegStepSpec(
                        strings.stepVideoOnly(codec.tag, config.bitDepth.tag, codec.crf, preset),
                        args,
                        media.durationSec
                    )
                )
            }

            ProcessingMode.VIDEO_AND_AUDIO_CRF -> {
                val scaleVf = buildScaleFilter(
                    width = media.width,
                    height = media.height,
                    resolution = ResolutionOption.ORIGINAL,
                    needsEvenScale = media.needsEvenScale,
                    colorSpace = scaleColorSpace,
                    colorRange = scaleColorRange
                )
                val vf = joinVideoFilters(scaleVf, colorPlan.tonemapFilter, colorPlan.setparamsFilter)
                val args = mutableListOf("-y", "-i", inputTokenProvider())
                args.addAll(listOf("-map", "0:v:0"))
                if (media.hasAudio) {
                    args.addAll(listOf("-map", "0:a:0?"))
                }
                vf?.let { args.addAll(listOf("-filter_threads", "0", "-vf", it)) }
                appendSubtitlePreservationArgs(args, media, outExt, config.preserveSubtitles)
                args.addAll(
                    listOf(
                        "-fps_mode", "passthrough",
                        "-c:v", codec.encoder,
                        "-threads", videoEncoderThreads,
                        "-preset", preset,
                        "-crf", codec.crf.toString(),
                        "-pix_fmt", pixFmt
                    )
                )
                addColorArgs(args)
                addH265CodecArgs(args, emitIsoTag = isIsoBmffOutput)
                val targetAb: Int? = if (!media.hasAudio) {
                    args.add("-an")
                    null
                } else {
                    val ab = normalizeAudioBitrate(config.audioBitrateInput, 256)
                    appendAacEncodeArgs(args, ab, media.audioChannels)
                    args.addAll(listOf("-af", "aresample=async=1:first_pts=0"))
                    ab
                }
                args.addAll(
                    listOf(
                        "-avoid_negative_ts", "make_zero",
                        "-max_muxing_queue_size", "1024"
                    )
                )
                if (isIsoBmffOutput) {
                    args.addAll(listOf("-movflags", "+faststart"))
                }
                args.add(outputPath)
                val stepLabel = if (targetAb != null) {
                    "${codec.tag}${config.bitDepth.tag} CRF ${codec.crf} + AAC ${targetAb}k"
                } else {
                    "${codec.tag}${config.bitDepth.tag} CRF ${codec.crf} · ${strings.bannerSilentAudio}"
                }
                listOf(
                    FfmpegStepSpec(
                        stepLabel,
                        args,
                        media.durationSec
                    )
                )
            }

            ProcessingMode.EXTRACT_AUDIO -> {
                val args = mutableListOf("-y", "-i", inputTokenProvider(), "-vn", "-sn", "-dn")
                val label = when (config.audioExtractFormat) {
                    AudioExtractFormat.ORIGINAL -> {
                        val ext = resolveOriginalAudioExtension(media.audioCodec)
                        args.addAll(listOf("-c:a", "copy", outputPath))
                        strings.stepExtractOriginal(media.audioCodec ?: "?", ext)
                    }
                    AudioExtractFormat.FLAC -> {
                        if (media.audioCodec.equals("flac", ignoreCase = true)) {
                            args.addAll(listOf("-c:a", "copy", outputPath))
                            strings.stepExtractFlacCopy
                        } else if (media.is24BitCapableAudioSource) {
                            args.addAll(listOf("-c:a", "flac", "-sample_fmt", "s32", "-compression_level", "5", outputPath))
                            strings.stepExtractFlac24Transcode
                        } else {
                            args.addAll(listOf("-c:a", "flac", "-sample_fmt", "s16", "-compression_level", "5", outputPath))
                            strings.stepExtractFlac16Transcode
                        }
                    }
                    AudioExtractFormat.AAC -> {
                        if (media.audioCodec.equals("aac", ignoreCase = true)) {
                            args.addAll(listOf("-c:a", "copy", outputPath))
                            strings.stepExtractAacCopy
                        } else {
                            val ab = normalizeAudioBitrate(config.audioBitrateInput, 256)
                            appendAacEncodeArgs(args, ab, media.audioChannels)
                            args.add(outputPath)
                            strings.stepExtractAacTranscode(ab)
                        }
                    }
                    AudioExtractFormat.MP3 -> {
                        if (media.audioCodec.equals("mp3", ignoreCase = true)) {
                            args.addAll(listOf("-c:a", "copy", outputPath))
                            strings.stepExtractMp3Copy
                        } else {
                            val ab = normalizeAudioBitrate(config.audioBitrateInput, 256, maxKbps = 320)
                            args.addAll(listOf("-c:a", "libmp3lame", "-b:a", "${ab}k", outputPath))
                            strings.stepExtractMp3Transcode(ab)
                        }
                    }
                }
                listOf(FfmpegStepSpec(label, args, media.durationSec))
            }

            ProcessingMode.EMBED_SUBTITLES -> {
                when (config.subtitleEmbedMode) {
                    SubtitleEmbedMode.SOFTSUB -> {
                        val subPath = subtitleFilePath ?: "subtitles.srt"
                        val container = config.subtitleSoftsubContainer
                        val isMp4 = container == SubtitleSoftsubContainer.MP4
                        val args = mutableListOf(
                            "-y",
                            "-i", inputTokenProvider(),
                            "-i", subPath,
                            "-map", "0:V:0"
                        )
                        if (media.hasAudio) {
                            args.addAll(listOf("-map", "0:a:0?"))
                        }
                        args.addAll(listOf("-map", "1:0", "-dn", "-c:v", "copy"))
                        if (media.hasAudio) {
                            args.addAll(listOf("-c:a", "copy"))
                        } else {
                            args.add("-an")
                        }
                        args.addAll(
                            listOf(
                                "-c:s", if (isMp4) "mov_text" else "srt",
                                "-disposition:s:0", "default"
                            )
                        )
                        if (isMp4 && isHevcCodec(media.videoCodec)) {
                            args.addAll(listOf("-tag:v", "hvc1"))
                        }
                        val srcExt = media.extension.lowercase(Locale.US)
                        if (isMp4 &&
                            media.audioCodec.equals("aac", ignoreCase = true) &&
                            srcExt in setOf("ts", "m2ts", "mts", "flv", "aac")
                        ) {
                            args.addAll(listOf("-bsf:a", "aac_adtstoasc"))
                        }
                        args.addAll(
                            listOf(
                                "-avoid_negative_ts", "make_zero",
                                "-max_muxing_queue_size", "1024"
                            )
                        )
                        if (isMp4) {
                            args.addAll(listOf("-movflags", "+faststart"))
                        }
                        args.add(outputPath)
                        listOf(
                            FfmpegStepSpec(
                                strings.stepSubSoftsub(container.extension),
                                args,
                                media.durationSec
                            )
                        )
                    }
                    SubtitleEmbedMode.HARDSUB -> {
                        val assPath = subtitleFilePath ?: "subtitles.ass"
                        val escapedAss = SubtitleParser.escapeForFfmpegFilterPath(assPath)
                        val assFilter = if (!subtitleFontsDirPath.isNullOrBlank()) {
                            val escapedFonts = SubtitleParser.escapeForFfmpegFilterPath(subtitleFontsDirPath)
                            "ass='$escapedAss':fontsdir='$escapedFonts'"
                        } else {
                            "ass='$escapedAss'"
                        }
                        val evenScale = buildScaleFilter(
                            width = media.width,
                            height = media.height,
                            resolution = ResolutionOption.ORIGINAL,
                            needsEvenScale = media.needsEvenScale,
                            colorSpace = scaleColorSpace,
                            colorRange = scaleColorRange
                        )
                        val fullVf = joinVideoFilters(evenScale, colorPlan.tonemapFilter, colorPlan.setparamsFilter, assFilter) ?: assFilter
                        val args = mutableListOf("-y", "-i", inputTokenProvider(), "-map", "0:V:0")
                        if (media.hasAudio) {
                            args.addAll(listOf("-map", "0:a:0?"))
                        }
                        args.addAll(
                            listOf(
                                "-filter_threads", "0",
                                "-vf", fullVf,
                                "-sn", "-dn",
                                "-fps_mode", "passthrough",
                                "-c:v", codec.encoder,
                                "-threads", videoEncoderThreads,
                                "-preset", preset,
                                "-crf", codec.crf.toString(),
                                "-pix_fmt", pixFmt
                            )
                        )
                        addColorArgs(args)
                        addH265CodecArgs(args, emitIsoTag = isIsoBmffOutput)
                        if (!media.hasAudio) {
                            args.add("-an")
                        } else {
                            args.addAll(listOf("-c:a", "copy"))
                            val ext = media.extension.lowercase(Locale.US)
                            if (isIsoBmffOutput &&
                                media.audioCodec.equals("aac", ignoreCase = true) &&
                                ext in setOf("ts", "m2ts", "mts", "flv", "aac")
                            ) {
                                args.addAll(listOf("-bsf:a", "aac_adtstoasc"))
                            }
                        }
                        args.addAll(
                            listOf(
                                "-avoid_negative_ts", "make_zero",
                                "-max_muxing_queue_size", "1024"
                            )
                        )
                        if (isIsoBmffOutput) {
                            args.addAll(listOf("-movflags", "+faststart"))
                        }
                        args.add(outputPath)
                        listOf(
                            FfmpegStepSpec(
                                strings.stepSubHardsub(codec.tag, config.bitDepth.tag, codec.crf),
                                args,
                                media.durationSec
                            )
                        )
                    }
                }
            }

            ProcessingMode.CUSTOM_COMMAND -> emptyList()
        }
    }

    /**
     * Splits a user-pasted Option 10 command on `&&` (outside quotes) into individual commands,
     * tokenizing shell quotes cleanly.
     */
    fun parseCustomCommandChain(rawCommand: String): List<List<String>> {
        val segments = mutableListOf<String>()
        val current = StringBuilder()
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < rawCommand.length) {
            val ch = rawCommand[i]
            when {
                ch == '\'' && !inDouble -> {
                    inSingle = !inSingle
                    current.append(ch)
                }
                ch == '"' && !inSingle -> {
                    inDouble = !inDouble
                    current.append(ch)
                }
                ch == '&' && !inSingle && !inDouble && i + 1 < rawCommand.length && rawCommand[i + 1] == '&' -> {
                    segments.add(current.toString().trim())
                    current.clear()
                    i++
                }
                else -> current.append(ch)
            }
            i++
        }
        val tail = current.toString().trim()
        if (tail.isNotEmpty()) segments.add(tail)

        return segments.mapNotNull { segment ->
            val tokens = tokenizeShellArgs(segment).toMutableList()
            if (tokens.isEmpty()) return@mapNotNull null
            if (tokens.first().equals("ffmpeg", ignoreCase = true)) {
                tokens.removeAt(0)
            }
            tokens.takeIf { it.isNotEmpty() }
        }
    }

    fun tokenizeShellArgs(command: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var inSingle = false
        var inDouble = false
        var hasContent = false
        var i = 0
        while (i < command.length) {
            val ch = command[i]
            when {
                ch == '\\' && !inSingle && i + 1 < command.length -> {
                    current.append(command[i + 1])
                    hasContent = true
                    i++
                }
                ch == '\'' && !inDouble -> {
                    inSingle = !inSingle
                    hasContent = true
                }
                ch == '"' && !inSingle -> {
                    inDouble = !inDouble
                    hasContent = true
                }
                ch.isWhitespace() && !inSingle && !inDouble -> {
                    if (hasContent) {
                        result.add(current.toString())
                        current.clear()
                        hasContent = false
                    }
                }
                else -> {
                    current.append(ch)
                    hasContent = true
                }
            }
            i++
        }
        if (hasContent) result.add(current.toString())
        return result
    }

    /**
     * Resolves placeholders ($IN, $FILENAME, input.<ext>) and relative paths in a custom command.
     */
    fun resolveCustomCommandArgs(
        tokens: List<String>,
        media: MediaInfo,
        workDirPath: String,
        inputTokenProvider: () -> String
    ): List<String> {
        val inputAlias = if (media.extension.isNotBlank()) "input.${media.extension}" else "input"
        val resolved = mutableListOf<String>()
        var idx = 0
        while (idx < tokens.size) {
            val tok = tokens[idx]
            val prev = tokens.getOrNull(idx - 1)
            val replaced = when {
                tok == "\$IN" || tok == "\${IN}" || tok == media.fileName || tok == inputAlias -> {
                    inputTokenProvider()
                }
                tok.startsWith("-x265-params") -> tok
                prev == "-x265-params" && tok.contains("stats=") && !tok.contains("stats=/") -> {
                    tok.replace("stats=", "stats=$workDirPath/")
                }
                prev == "-passlogfile" && !tok.startsWith("/") -> {
                    "$workDirPath/$tok"
                }
                // Last argument or non-flag relative filename (not /dev/null and not a flag value for non-file flags)
                idx == tokens.lastIndex && !tok.startsWith("-") && !tok.startsWith("/") && tok != "-" -> {
                    "$workDirPath/$tok"
                }
                else -> tok
            }
            resolved.add(replaced)
            idx++
        }
        return resolved
    }

    fun formatCommandPreview(steps: List<FfmpegStepSpec>): String {
        return steps.joinToString("\n&& ") { step ->
            "ffmpeg " + step.args.joinToString(" ") { arg ->
                if (arg.contains(' ')) "\"$arg\"" else arg
            }
        }
    }

    fun calculatePercent(currentSec: Double, totalDurationSec: Double?): Int? {
        if (totalDurationSec == null || totalDurationSec <= 0.0) return null
        val pct = ((currentSec / totalDurationSec) * 100.0).roundToInt()
        return pct.coerceIn(0, 100)
    }

    /**
     * Formats the exact executed FFmpeg / FFprobe command for display at the top of the
     * processing screen terminal: replaces opaque `saf:<fd>` / lazy input tokens with the
     * readable source filename and trims internal temp workDir path prefixes for clarity.
     */
    fun formatCommandForTerminal(
        toolBinary: String,
        args: List<String>,
        mediaFileName: String,
        workDirPath: String? = null,
        inputPlaceholder: String? = null
    ): String {
        val safeInputName = mediaFileName.trim().ifBlank { "input.mp4" }
        val normalizedWorkDir = workDirPath?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        return "$toolBinary " + args.joinToString(" ") { rawArg ->
            var cleaned = when {
                inputPlaceholder != null && rawArg == inputPlaceholder -> safeInputName
                rawArg.startsWith("saf:") -> safeInputName
                else -> rawArg
            }
            if (normalizedWorkDir != null) {
                cleaned = cleaned.replace("$normalizedWorkDir/", "")
            }
            if (cleaned.any { it.isWhitespace() } || cleaned.contains(';') || cleaned.contains('&')) {
                "\"$cleaned\""
            } else {
                cleaned
            }
        }
    }

    /**
     * Formats an argv list into a readable shell command string while replacing opaque Android
     * `saf:<fd>.<ext>` tokens with `input.<ext>` so an AI assistant immediately understands it.
     */
    fun formatCommandForErrorReport(
        toolBinary: String,
        args: List<String>,
        mediaExtension: String = "mp4"
    ): String {
        val safeAlias = if (mediaExtension.isNotBlank()) "input.$mediaExtension" else "input.mp4"
        return "$toolBinary " + args.joinToString(" ") { rawArg ->
            val sanitized = if (rawArg.startsWith("saf:")) safeAlias else rawArg
            if (sanitized.any { it.isWhitespace() } || sanitized.contains(';') || sanitized.contains('&')) {
                "\"$sanitized\""
            } else {
                sanitized
            }
        }
    }

    /**
     * Builds a complete, raw, copy-paste-ready diagnostic report containing environment details,
     * source media metadata, exact executed command, exit code, and raw FFmpeg/FFprobe/Media3 output
     * for straightforward debugging and command troubleshooting.
     */
    fun buildAiRawErrorReport(
        modeTitle: String,
        errorMessage: String,
        engineLabel: String = "Android FFmpegKit GPL (ffmpeg + ffprobe; libx264, libx265, aac, libmp3lame)",
        mediaFileName: String? = null,
        mediaSummary: String? = null,
        executedCommand: String? = null,
        returnCode: Int? = null,
        rawOutput: String? = null,
        logs: List<String> = emptyList()
    ): String {
        val sb = StringBuilder()
        sb.appendLine("=== FFmpeg Android Raw Error Report ===")
        sb.appendLine("Mode: $modeTitle")
        sb.appendLine("Engine: $engineLabel")
        if (!mediaFileName.isNullOrBlank()) {
            val detail = mediaSummary?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            sb.appendLine("Input: $mediaFileName$detail")
        }
        if (returnCode != null) {
            sb.appendLine("Exit Code: $returnCode")
        }
        sb.appendLine("Error: $errorMessage")
        if (!executedCommand.isNullOrBlank()) {
            sb.appendLine()
            sb.appendLine("Command:")
            sb.appendLine(executedCommand.trim())
        }
        val cleanedRaw = rawOutput?.trim().orEmpty()
        val fallbackLogs = logs.filter { it.isNotBlank() }.joinToString("\n").trim()
        val rawBody = when {
            cleanedRaw.isNotEmpty() -> cleanedRaw
            fallbackLogs.isNotEmpty() -> fallbackLogs
            else -> errorMessage
        }
        sb.appendLine()
        sb.appendLine("--- Raw Output / Log ---")
        sb.append(rawBody)
        return sb.toString().trim()
    }
}
