package com.editerya.domain

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure, read-only compatibility bridge between [ProcessingMode.CUSTOM_COMMAND] and the existing
 * MediaCodec Hardware Turbo pipeline (`Media3TurboEngine` / `DirectMediaCodecTranscoder`).
 *
 * Evaluates a parsed [CustomCommandPlan] against a strict allowlist of operations that MediaCodec
 * Turbo can execute faithfully without altering any encoding engine:
 * - Returns an equivalent [ModeConfigState] when the custom FFmpeg command has no MediaCodec
 *   blockers (enabling the "Acelem Var · MediaCodec" switch button on `ProcessingScreen`).
 * - Returns `null` whenever the command uses FFmpeg-only codecs, containers, filters, stream copy,
 *   audio stripping, non-30fps frame-rate changes, custom resolution/cropping, multi-input graphs,
 *   subtitle preservation, `ffprobe`, or custom x264/x265 tuning flags.
 */
object CustomCommandTurboCompatibility {

    private const val INPUT_SENTINEL = "__TURBO_COMPAT_IN__"

    private val ALLOWED_ZERO_ARG_FLAGS = setOf(
        "-y", "-n",
        "-hide_banner", "-nostdin", "-stats", "-nostats",
        "-sn", "-dn",
        "-noaccurate_seek", "-accurate_seek"
    )

    private val ALLOWED_H264_CODECS = setOf(
        "libx264", "h264", "avc", "h264_mediacodec"
    )

    private val ALLOWED_H265_CODECS = setOf(
        "libx265", "hevc", "h265", "hevc_mediacodec"
    )

    private val ALLOWED_AAC_CODECS = setOf(
        "aac", "aac_mediacodec"
    )

    private val ALLOWED_8BIT_PIX_FMTS = setOf(
        "yuv420p", "nv12", "yuvj420p"
    )

    private val ALLOWED_10BIT_PIX_FMTS = setOf(
        "yuv420p10le", "yuv420p10be", "p010le"
    )

    private val ALLOWED_8BIT_PROFILES = setOf(
        "main", "high", "baseline", "constrained_baseline"
    )

    private val ALLOWED_PRESETS = setOf(
        "ultrafast", "superfast", "veryfast", "faster", "fast",
        "medium", "slow", "slower", "veryslow", "placebo"
    )

    private val ALLOWED_PRIMARY_VIDEO_MAPS = setOf(
        "0:v:0", "0:v", "0:v:0?", "0:v?"
    )

    private val ALLOWED_PRIMARY_AUDIO_MAPS = setOf(
        "0:a:0", "0:a:0?", "0:a", "0:a?"
    )

    private val ALLOWED_FPS_MODES = setOf(
        "vfr", "passthrough", "auto", "cfr", "0", "2", "-1"
    )

    private val ALLOWED_AVOID_NEG_TS = setOf(
        "make_zero", "auto", "disabled", "make_non_negative"
    )

    private val ALLOWED_VIDEO_TAGS = setOf(
        "hvc1", "hev1", "avc1"
    )

    private val ALLOWED_MOVFLAGS_TOKENS = setOf(
        "faststart", "use_metadata_tags"
    )

    private val ALLOWED_X265_KEYS = setOf(
        "log-level", "pools", "frame-threads", "wpp",
        "open-gop", "repeat-headers", "pass", "stats", "fps",
        "colorprim", "transfer", "colormatrix", "range",
        "hdr10", "hdr10-opt", "master-display", "max-cll", "atc-sei",
        "profile", "level-idc", "high-tier"
    )

    private val ALLOWED_X264_KEYS = setOf(
        "pass", "stats", "log-level", "threads", "open-gop", "repeat-headers"
    )

    private val ALLOWED_SCALE_OPTIONS = setOf(
        "flags", "in_color_matrix", "out_color_matrix", "in_range", "out_range"
    )

    private val ALLOWED_SETPARAMS_KEYS = setOf(
        "color_primaries", "color_trc", "colorspace", "range"
    )

    private data class ParsedStepInfo(
        val codec: VideoCodecOption,
        val bitDepth: BitDepthOption,
        val resolution: ResolutionOption,
        val fps: FpsOption,
        val preset: PresetOption,
        val videoBitrateKbps: Int?,
        val sawCrf: Boolean,
        val audioCopy: Boolean,
        val audioBitrateKbps: Int?,
        val startSec: Double?,
        val endSec: Double?
    )

    /**
     * Resolves a [ProcessingMode.CUSTOM_COMMAND] config into an equivalent native [ModeConfigState]
     * for MediaCodec Hardware Turbo, or returns `null` if any FFmpeg-specific blocker is detected.
     */
    fun resolveTurboConfig(
        media: MediaInfo,
        config: ModeConfigState
    ): ModeConfigState? {
        if (config.mode != ProcessingMode.CUSTOM_COMMAND) return null
        if (!media.hasVideo) return null
        if (config.customCommandInput.isBlank()) return null

        val plan = CustomFfmpegParser.buildPlan(
            rawCommand = config.customCommandInput,
            media = media,
            workDirPath = "",
            defaultOutputFileName = "output.mp4",
            inputTokenProvider = { INPUT_SENTINEL },
            isPreview = true
        )

        if (plan.steps.isEmpty() || plan.hasProbeStep || plan.consumedIntermediateFiles.isNotEmpty()) {
            return null
        }
        if (plan.steps.any { it.isInfoQuery || it.stdoutCaptureFileName != null }) {
            return null
        }

        val isTwoPass = when (plan.steps.size) {
            1 -> {
                val single = plan.steps[0]
                if (single.isNullOutputOnly || single.outputFileNames.size != 1 || single.passNumber != null) {
                    return null
                }
                false
            }
            2 -> {
                val pass1 = plan.steps[0]
                val pass2 = plan.steps[1]
                if (!pass1.isNullOutputOnly || pass1.passNumber != 1) return null
                if (pass2.isNullOutputOnly || pass2.passNumber != 2 || pass2.outputFileNames.size != 1) return null
                true
            }
            else -> return null
        }

        val finalStep = plan.steps.last()
        val outName = finalStep.outputFileNames.singleOrNull() ?: return null
        if (outName.contains('%')) return null
        val outExt = outName.substringAfterLast('.', "").lowercase(Locale.US)
        if (outExt != "mp4" && outExt != "m4v") return null

        val pass1Info = if (isTwoPass) {
            parseStep(plan.steps[0].args, media = media, isPass1 = true, isTwoPass = true) ?: return null
        } else {
            null
        }
        val finalInfo = parseStep(finalStep.args, media = media, isPass1 = false, isTwoPass = isTwoPass)
            ?: return null

        if (pass1Info != null) {
            if (pass1Info.codec != finalInfo.codec ||
                pass1Info.bitDepth != finalInfo.bitDepth ||
                pass1Info.resolution != finalInfo.resolution ||
                pass1Info.fps != finalInfo.fps
            ) {
                return null
            }
        }

        val hasTrim = (finalInfo.startSec != null && finalInfo.startSec > 0.0) || finalInfo.endSec != null

        // Target-size / explicit video bitrate mode
        if (finalInfo.videoBitrateKbps != null) {
            // Media3TurboEngine does not combine clipping with target-size CBR bitrate mode.
            if (hasTrim) return null
            val dur = media.durationSec?.takeIf { it.isFinite() && it > 0.5 } ?: return null
            val effAudioKbps = when {
                !media.hasAudio -> 0
                finalInfo.audioCopy -> {
                    // Target-size mode only passes through AAC natively when source bitrate fits.
                    if (!media.audioCodec.equals("aac", ignoreCase = true)) return null
                    (media.audioBitrateKbps ?: 128).coerceIn(32, 768)
                }
                else -> (finalInfo.audioBitrateKbps ?: 128).coerceIn(32, 768)
            }
            val targetMb = estimateTargetMbForBitrate(
                videoBitrateKbps = finalInfo.videoBitrateKbps,
                audioBitrateKbps = effAudioKbps,
                durationSec = dur
            )
            return ModeConfigState(
                mode = ProcessingMode.CUSTOM_SIZE,
                targetMbInput = formatTargetMbInput(targetMb),
                codec = finalInfo.codec,
                bitDepth = finalInfo.bitDepth,
                fps = finalInfo.fps,
                resolution = finalInfo.resolution,
                preset = finalInfo.preset,
                audioBitrateInput = effAudioKbps.coerceIn(32, 768).toString()
            )
        }

        // Trimmed OR scaled / 30fps CRF transcode -> TRIM_VIDEO (Media3TurboEngine applies
        // resolution scaling and 30 FPS drop only in Target-Size and Trim CRF modes).
        if (hasTrim || finalInfo.resolution != ResolutionOption.ORIGINAL || finalInfo.fps != FpsOption.ORIGINAL) {
            val trimSubMode = if (finalInfo.audioCopy) {
                TrimSubMode.CRF_AUDIO_COPY
            } else {
                TrimSubMode.CRF_AUDIO_AAC
            }
            val effAudioKbps = if (!media.hasAudio) {
                192
            } else {
                (finalInfo.audioBitrateKbps ?: 192).coerceIn(32, 768)
            }
            return ModeConfigState(
                mode = ProcessingMode.TRIM_VIDEO,
                codec = finalInfo.codec,
                bitDepth = finalInfo.bitDepth,
                fps = finalInfo.fps,
                resolution = finalInfo.resolution,
                preset = finalInfo.preset,
                audioBitrateInput = effAudioKbps.toString(),
                startTimeInput = finalInfo.startSec?.takeIf { it > 0.0 }?.let { FfmpegMath.formatRawSeconds(it) }.orEmpty(),
                endTimeInput = finalInfo.endSec?.let { FfmpegMath.formatRawSeconds(it) }.orEmpty(),
                trimCutStrategy = TrimCutStrategy.PRECISE_REENCODE,
                trimSubMode = trimSubMode,
                trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES
            )
        }

        // Full-length original-resolution CRF transcode
        return if (finalInfo.audioCopy) {
            ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = finalInfo.codec,
                bitDepth = finalInfo.bitDepth,
                fps = FpsOption.ORIGINAL,
                resolution = ResolutionOption.ORIGINAL,
                preset = finalInfo.preset
            )
        } else {
            val effAudioKbps = if (!media.hasAudio) {
                256
            } else {
                (finalInfo.audioBitrateKbps ?: 256).coerceIn(32, 768)
            }
            ModeConfigState(
                mode = ProcessingMode.VIDEO_AND_AUDIO_CRF,
                codec = finalInfo.codec,
                bitDepth = finalInfo.bitDepth,
                fps = FpsOption.ORIGINAL,
                resolution = ResolutionOption.ORIGINAL,
                preset = finalInfo.preset,
                audioBitrateInput = effAudioKbps.toString()
            )
        }
    }

    private fun parseStep(
        args: List<String>,
        media: MediaInfo,
        isPass1: Boolean,
        isTwoPass: Boolean
    ): ParsedStepInfo? {
        if (args.isEmpty()) return null

        var inputCount = 0
        var seenInput = false
        var sawVideoMap = false
        var sawAudioMap = false

        var videoCodec: VideoCodecOption? = null
        var bitDepth: BitDepthOption? = null
        var sawMain10Profile = false
        var preset = PresetOption.FAST
        var resolution = ResolutionOption.ORIGINAL
        var sawExplicitResolution = false
        var fps: FpsOption? = null
        var videoBitrateKbps: Int? = null
        var sawCrf = false
        var audioCopy = false
        var audioBitrateKbps: Int? = null
        var requestedAudioChannels: Int? = null
        var startSec: Double? = null
        var endSec: Double? = null
        var durationSec: Double? = null

        var i = 0
        while (i < args.size) {
            val tok = args[i]
            // Final positional output token
            if (i == args.lastIndex && !tok.startsWith("-")) {
                if (isPass1 && tok != "/dev/null") return null
                break
            }
            if (!tok.startsWith("-") || tok.length <= 1) return null

            val flag = tok.lowercase(Locale.US)

            if (flag in ALLOWED_ZERO_ARG_FLAGS) {
                i += 1
                continue
            }
            if (flag == "-an") {
                if (!isPass1 && media.hasAudio) return null
                i += 1
                continue
            }
            if (flag == "-vn") return null

            // Every remaining allowed flag takes exactly 1 argument before the final output token
            if (i + 1 >= args.size) return null
            val value = args[i + 1]
            val valueLower = value.lowercase(Locale.US)

            when (flag) {
                "-i" -> {
                    if (value != INPUT_SENTINEL) return null
                    inputCount++
                    if (inputCount > 1) return null
                    seenInput = true
                }

                "-c:v", "-vcodec", "-codec:v", "-c:v:0" -> {
                    videoCodec = when (valueLower) {
                        in ALLOWED_H264_CODECS -> VideoCodecOption.H264
                        in ALLOWED_H265_CODECS -> VideoCodecOption.H265
                        else -> return null
                    }
                }

                "-c:a", "-acodec", "-codec:a", "-c:a:0" -> {
                    when (valueLower) {
                        "copy" -> audioCopy = true
                        in ALLOWED_AAC_CODECS -> audioCopy = false
                        else -> return null
                    }
                }

                "-pix_fmt", "-pix_fmt:v", "-pix_fmt:v:0" -> {
                    bitDepth = when (valueLower) {
                        in ALLOWED_8BIT_PIX_FMTS -> BitDepthOption.BIT_8
                        in ALLOWED_10BIT_PIX_FMTS -> BitDepthOption.BIT_10
                        else -> return null
                    }
                }

                "-profile:v", "-profile" -> {
                    when (valueLower) {
                        in ALLOWED_8BIT_PROFILES -> Unit
                        "main10" -> sawMain10Profile = true
                        else -> return null
                    }
                }

                "-preset" -> {
                    if (valueLower !in ALLOWED_PRESETS) return null
                    preset = when (valueLower) {
                        "veryslow", "slower", "placebo" -> PresetOption.VERYSLOW
                        "slow", "medium" -> PresetOption.SLOW
                        else -> PresetOption.FAST
                    }
                }

                "-crf" -> {
                    val crfVal = value.replace(',', '.').toDoubleOrNull() ?: return null
                    // CRF 0 is mathematically lossless x264/x265 which hardware MediaCodec cannot run.
                    if (!crfVal.isFinite() || crfVal <= 0.0 || crfVal > 51.0) return null
                    sawCrf = true
                }

                "-b:v", "-vb", "-b:v:0" -> {
                    val kbps = parseBitrateToKbps(value) ?: return null
                    if (kbps < 32) return null
                    videoBitrateKbps = kbps
                }

                "-b:a", "-ab", "-b:a:0" -> {
                    val kbps = parseBitrateToKbps(value) ?: return null
                    if (kbps !in 32..768) return null
                    audioBitrateKbps = kbps
                }

                "-ac" -> {
                    val ch = value.toIntOrNull() ?: return null
                    if (ch <= 0) return null
                    requestedAudioChannels = ch
                }

                "-r", "-r:v" -> {
                    val parsedFps = matchFpsValue(value, media.fps) ?: return null
                    if (fps != null && fps != parsedFps) return null
                    fps = parsedFps
                }

                "-s", "-s:v" -> {
                    val dims = valueLower.split('x')
                    if (dims.size != 2) return null
                    val matched = matchScaleDimensions(dims[0], dims[1], media) ?: return null
                    if (sawExplicitResolution && resolution != matched) return null
                    resolution = matched
                    sawExplicitResolution = true
                }

                "-vf", "-filter:v", "-vf:0", "-filter:v:0" -> {
                    val vfResult = parseCompatibleVideoFilterChain(value, media) ?: return null
                    vfResult.first?.let { vfRes ->
                        if (sawExplicitResolution && resolution != vfRes) return null
                        resolution = vfRes
                        sawExplicitResolution = true
                    }
                    vfResult.second?.let { vfFps ->
                        if (fps != null && fps != vfFps) return null
                        fps = vfFps
                    }
                }

                "-af", "-filter:a", "-af:0", "-filter:a:0" -> {
                    if (valueLower.trim() != "aresample=async=1:first_pts=0") return null
                }

                "-ss" -> {
                    val sec = FfmpegMath.parseTimestampToSeconds(value) ?: return null
                    if (!sec.isFinite() || sec < 0.0) return null
                    startSec = sec
                }

                "-to" -> {
                    val sec = FfmpegMath.parseTimestampToSeconds(value) ?: return null
                    if (!sec.isFinite() || sec <= 0.0) return null
                    endSec = sec
                }

                "-t" -> {
                    val sec = FfmpegMath.parseTimestampToSeconds(value) ?: return null
                    if (!sec.isFinite() || sec <= 0.0) return null
                    durationSec = sec
                }

                "-map" -> {
                    when (valueLower) {
                        in ALLOWED_PRIMARY_VIDEO_MAPS -> sawVideoMap = true
                        in ALLOWED_PRIMARY_AUDIO_MAPS -> sawAudioMap = true
                        else -> return null
                    }
                }

                "-f" -> {
                    if (!seenInput) return null
                    if (isPass1) {
                        if (valueLower != "null") return null
                    } else {
                        if (valueLower != "mp4") return null
                    }
                }

                "-pass", "-pass:v" -> {
                    if (!isTwoPass) return null
                    val expected = if (isPass1) "1" else "2"
                    if (value != expected) return null
                }

                "-passlogfile" -> {
                    if (!isTwoPass) return null
                }

                "-x265-params" -> {
                    if (!areCodecParamsAllowed(value, ALLOWED_X265_KEYS)) return null
                }

                "-x264-params", "-x264opts" -> {
                    if (!areCodecParamsAllowed(value, ALLOWED_X264_KEYS)) return null
                }

                "-threads", "-filter_threads", "-max_muxing_queue_size" -> {
                    if (value.isBlank()) return null
                }

                "-fps_mode", "-vsync" -> {
                    if (valueLower !in ALLOWED_FPS_MODES) return null
                }

                "-avoid_negative_ts" -> {
                    if (valueLower !in ALLOWED_AVOID_NEG_TS) return null
                }

                "-movflags" -> {
                    val flags = valueLower.split('+', '-', ',').filter { it.isNotBlank() }
                    if (flags.isEmpty() || flags.any { it !in ALLOWED_MOVFLAGS_TOKENS }) return null
                }

                "-tag:v", "-vtag" -> {
                    if (valueLower !in ALLOWED_VIDEO_TAGS) return null
                }

                "-bsf:a" -> {
                    if (valueLower != "aac_adtstoasc") return null
                }

                "-color_primaries", "-color_trc", "-colorspace", "-color_range",
                "-loglevel", "-v" -> Unit

                "-map_chapters", "-map_metadata:s" -> {
                    if (value != "-1") return null
                }

                "-metadata:s:a:0" -> {
                    val key = valueLower.substringBefore('=', "")
                    if (key != "language" && key != "title") return null
                }

                else -> return null
            }

            i += 2
        }

        if (inputCount != 1) return null

        val resolvedCodec = videoCodec ?: VideoCodecOption.H264
        val resolvedBitDepth = when {
            bitDepth != null -> bitDepth
            sawMain10Profile -> BitDepthOption.BIT_10
            else -> BitDepthOption.BIT_8
        }

        // 10-bit H.264 is unsupported by Android hardware MediaCodec encoders.
        if (resolvedBitDepth == BitDepthOption.BIT_10 && resolvedCodec != VideoCodecOption.H265) {
            return null
        }
        if (sawMain10Profile && resolvedCodec != VideoCodecOption.H265) {
            return null
        }

        // Reject constrained CRF (-crf combined with -b:v)
        if (sawCrf && videoBitrateKbps != null) return null

        // Explicit `-map 0:v:0` without audio map drops audio on the final output
        if (!isPass1 && media.hasAudio && sawVideoMap && !sawAudioMap) return null

        // Validate optional `-ac` against source channel count or Editerya's safe AAC downmix
        if (!isPass1 && requestedAudioChannels != null && media.hasAudio) {
            val safeAacCh = FfmpegMath.resolveSafeAacTargetChannels(
                sourceChannels = media.audioChannels,
                targetBitrateKbps = audioBitrateKbps ?: 128
            )
            val matchesSource = media.audioChannels != null && requestedAudioChannels == media.audioChannels
            val matchesSafeAac = safeAacCh != null && requestedAudioChannels == safeAacCh
            if (!matchesSource && !matchesSafeAac) return null
        }

        val resolvedEndSec: Double? = when {
            endSec != null && durationSec != null -> {
                val start = startSec ?: 0.0
                val fromDuration = start + durationSec
                if (abs(endSec - fromDuration) <= 0.35) endSec else minOf(endSec, fromDuration)
            }
            endSec != null -> endSec
            durationSec != null -> (startSec ?: 0.0) + durationSec
            else -> null
        }
        if (resolvedEndSec != null && resolvedEndSec <= (startSec ?: 0.0) + 0.05) {
            return null
        }

        return ParsedStepInfo(
            codec = resolvedCodec,
            bitDepth = resolvedBitDepth,
            resolution = resolution,
            fps = fps ?: FpsOption.ORIGINAL,
            preset = preset,
            videoBitrateKbps = videoBitrateKbps,
            sawCrf = sawCrf,
            audioCopy = audioCopy,
            audioBitrateKbps = audioBitrateKbps,
            startSec = startSec,
            endSec = resolvedEndSec
        )
    }

    /**
     * Parses a `-vf` chain and returns `(resolutionOption, fpsOption)` if EVERY filter in the chain
     * is faithfully representable by MediaCodec Turbo, or `null` if any FFmpeg-specific filter exists.
     */
    private fun parseCompatibleVideoFilterChain(
        rawFilter: String,
        media: MediaInfo
    ): Pair<ResolutionOption?, FpsOption?>? {
        val cleaned = rawFilter.trim()
        if (cleaned.isEmpty()) return null to null
        // Reject complex graph syntax (`;` or labelled pads `[in]` / `[out]`)
        if (containsUnquotedChar(cleaned, ';') || cleaned.contains('[')) return null

        val filters = splitTopLevel(cleaned, ',')
        if (filters.isEmpty()) return null

        var resolvedRes: ResolutionOption? = null
        var resolvedFps: FpsOption? = null

        for (rawItem in filters) {
            val item = rawItem.trim()
            if (item.isEmpty()) continue
            val name = item.substringBefore('=').trim().lowercase(Locale.US)
            val body = if (item.contains('=')) item.substringAfter('=').trim() else ""

            when (name) {
                "scale" -> {
                    val matchedRes = parseScaleFilterBody(body, media) ?: return null
                    if (resolvedRes != null && resolvedRes != matchedRes) return null
                    resolvedRes = matchedRes
                }

                "fps" -> {
                    val fpsToken = body.substringBefore(':').substringAfter("fps=", body.substringBefore(':')).trim()
                    val matchedFps = matchFpsValue(fpsToken, media.fps) ?: return null
                    if (resolvedFps != null && resolvedFps != matchedFps) return null
                    resolvedFps = matchedFps
                }

                "setsar" -> {
                    val norm = body.trim().lowercase(Locale.US).removePrefix("sar=").removePrefix("r=")
                    if (norm != "1" && norm != "1:1" && norm != "1/1") return null
                }

                "setparams" -> {
                    if (!areSetparamsAllowed(body)) return null
                }

                else -> return null
            }
        }

        return resolvedRes to resolvedFps
    }

    private fun parseScaleFilterBody(body: String, media: MediaInfo): ResolutionOption? {
        if (body.isBlank()) return null
        val parts = splitTopLevel(body, ':')
        var wExpr: String? = null
        var hExpr: String? = null

        for (part in parts) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.contains('=')) {
                val key = trimmed.substringBefore('=').trim().lowercase(Locale.US)
                val valStr = trimmed.substringAfter('=').trim()
                when (key) {
                    "w", "width" -> wExpr = valStr
                    "h", "height" -> hExpr = valStr
                    in ALLOWED_SCALE_OPTIONS -> Unit
                    else -> return null
                }
            } else {
                when {
                    wExpr == null -> wExpr = trimmed
                    hExpr == null -> hExpr = trimmed
                    else -> return null
                }
            }
        }

        val w = wExpr?.trim()?.lowercase(Locale.US) ?: return null
        val h = hExpr?.trim()?.lowercase(Locale.US) ?: return null
        return matchScaleDimensions(w, h, media)
    }

    private fun matchScaleDimensions(
        wRaw: String,
        hRaw: String,
        media: MediaInfo
    ): ResolutionOption? {
        val w = wRaw.trim().lowercase(Locale.US)
        val h = hRaw.trim().lowercase(Locale.US)

        // Even-dimension guard or explicit identity no-op
        if ((w == "trunc(iw/2)*2" && h == "trunc(ih/2)*2") || (w == "iw" && h == "ih")) {
            return ResolutionOption.ORIGINAL
        }

        val isAutoW = w == "-2" || w == "-1"
        val isAutoH = h == "-2" || h == "-1"
        if (isAutoW && isAutoH) return null

        val wNum = if (isAutoW) null else w.toIntOrNull() ?: return null
        val hNum = if (isAutoH) null else h.toIntOrNull() ?: return null
        if (wNum != null && wNum <= 0) return null
        if (hNum != null && hNum <= 0) return null

        val srcW = media.width
        val srcH = media.height
        if (srcW != null && srcH != null && srcW > 0 && srcH > 0) {
            val (dispW, dispH) = FfmpegMath.resolveDisplayDimensions(srcW, srcH, media.sampleAspectRatio)
            // Never allow upscaling (Media3TurboEngine only downscales)
            if (wNum != null && wNum > dispW + 2) return null
            if (hNum != null && hNum > dispH + 2) return null

            // Check if requested scale matches original display dimensions
            val matchesOriginal = when {
                wNum != null && hNum != null -> abs(wNum - dispW) <= 2 && abs(hNum - dispH) <= 2
                wNum != null && isAutoH -> abs(wNum - dispW) <= 2
                hNum != null && isAutoW -> abs(hNum - dispH) <= 2
                else -> false
            }
            if (matchesOriginal) return ResolutionOption.ORIGINAL

            for (res in ResolutionOption.entries) {
                if (res == ResolutionOption.ORIGINAL) continue
                val (effW, effH) = FfmpegMath.resolveEffectiveOutputDimensions(
                    width = srcW,
                    height = srcH,
                    resolution = res,
                    sampleAspectRatio = media.sampleAspectRatio
                )
                val matches = when {
                    wNum != null && hNum != null -> abs(wNum - effW) <= 2 && abs(hNum - effH) <= 2
                    wNum != null && isAutoH -> abs(wNum - effW) <= 2
                    hNum != null && isAutoW -> abs(hNum - effH) <= 2
                    else -> false
                }
                if (matches) return res
            }
            return null
        }

        // Source dimensions unknown: match standard targetShort / maxLong presets only
        for (res in ResolutionOption.entries) {
            val shortSide = res.targetShort ?: continue
            val longSide = res.maxLong ?: continue
            if (isAutoW && hNum == shortSide) return res
            if (isAutoH && wNum == longSide) return res
        }
        return null
    }

    private fun matchFpsValue(raw: String, sourceFps: Double?): FpsOption? {
        val parsed = FfmpegMath.parseFrameRateValue(raw.replace(',', '.'), maxFps = 240.0) ?: return null
        if (abs(parsed - 30.0) < 0.05) return FpsOption.FPS_30
        if (sourceFps != null && sourceFps > 0.0 && abs(parsed - sourceFps) < 0.05) {
            return FpsOption.ORIGINAL
        }
        return null
    }

    private fun areSetparamsAllowed(body: String): Boolean {
        if (body.isBlank()) return false
        for (part in splitTopLevel(body, ':')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            val key = trimmed.substringBefore('=', "").trim().lowercase(Locale.US)
            if (key !in ALLOWED_SETPARAMS_KEYS) return false
        }
        return true
    }

    private fun areCodecParamsAllowed(rawParams: String, allowedKeys: Set<String>): Boolean {
        if (rawParams.isBlank()) return true
        for (part in rawParams.split(':')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            val key = trimmed.substringBefore('=').trim().lowercase(Locale.US)
            if (key !in allowedKeys) return false
        }
        return true
    }

    private fun parseBitrateToKbps(raw: String): Int? {
        val cleaned = raw.trim().replace(',', '.').lowercase(Locale.US)
        if (cleaned.isEmpty()) return null
        return when {
            cleaned.endsWith("k") -> {
                val n = cleaned.dropLast(1).toDoubleOrNull() ?: return null
                if (!n.isFinite() || n < 0.0) null else n.roundToInt()
            }
            cleaned.endsWith("m") -> {
                val n = cleaned.dropLast(1).toDoubleOrNull() ?: return null
                if (!n.isFinite() || n < 0.0) null else (n * 1000.0).roundToInt()
            }
            else -> {
                val n = cleaned.toDoubleOrNull() ?: return null
                if (!n.isFinite() || n < 0.0) null else (n / 1000.0).roundToInt()
            }
        }
    }

    private fun estimateTargetMbForBitrate(
        videoBitrateKbps: Int,
        audioBitrateKbps: Int,
        durationSec: Double
    ): Double {
        val totalKb = (videoBitrateKbps + audioBitrateKbps).toDouble() * durationSec
        val mbStandard = totalKb / (8000.0 * 0.96)
        val estimated = when {
            mbStandard <= 1.0 -> totalKb / (8000.0 * 0.91)
            mbStandard <= 2.0 -> totalKb / (8000.0 * 0.935)
            else -> mbStandard
        }
        return estimated.coerceAtLeast(0.25)
    }

    private fun formatTargetMbInput(mb: Double): String {
        val rounded = (mb * 100.0).roundToInt() / 100.0
        val whole = rounded.toLong()
        return if (abs(rounded - whole.toDouble()) < 0.015) {
            whole.coerceAtLeast(1L).toString()
        } else {
            String.format(Locale.US, "%.2f", rounded).trimEnd('0').trimEnd('.')
        }
    }

    private fun containsUnquotedChar(text: String, target: Char): Boolean {
        var inSingle = false
        var inDouble = false
        for (ch in text) {
            when {
                ch == '\'' && !inDouble -> inSingle = !inSingle
                ch == '"' && !inSingle -> inDouble = !inDouble
                ch == target && !inSingle && !inDouble -> return true
            }
        }
        return false
    }

    private fun splitTopLevel(text: String, delimiter: Char): List<String> {
        val result = mutableListOf<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var parenDepth = 0
        for (ch in text) {
            when {
                ch == '\'' && !inDouble -> {
                    inSingle = !inSingle
                    cur.append(ch)
                }
                ch == '"' && !inSingle -> {
                    inDouble = !inDouble
                    cur.append(ch)
                }
                ch == '(' && !inSingle && !inDouble -> {
                    parenDepth++
                    cur.append(ch)
                }
                ch == ')' && !inSingle && !inDouble && parenDepth > 0 -> {
                    parenDepth--
                    cur.append(ch)
                }
                ch == delimiter && !inSingle && !inDouble && parenDepth == 0 -> {
                    result.add(cur.toString())
                    cur.clear()
                }
                else -> cur.append(ch)
            }
        }
        result.add(cur.toString())
        return result
    }
}
