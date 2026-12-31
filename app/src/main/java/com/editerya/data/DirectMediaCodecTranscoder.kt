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
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

internal enum class ShaderColorMode {
    PASSTHROUGH,
    HDR_PQ_TO_SDR_BT2390,
    HDR_HLG_TO_SDR_BT2390,
    WIDE_GAMUT_BT2020_SDR_TO_BT709
}

internal data class Bt2390UniformParams(
    val sourcePeakNits: Float,
    val targetPeakNits: Float,
    val eMax: Float,
    val maxLum: Float,
    val ks: Float,
    val invOneMinusKs: Float
)

internal data class UnwrappedColorStandard(
    val primaries: Int,
    val matrix: Int
)

internal data class ResolvedDirectColor(
    val colorStandard: Int?,
    val colorTransfer: Int?,
    val colorRange: Int?
) {
    val hasAny: Boolean
        get() = colorStandard != null || colorTransfer != null || colorRange != null
}

/**
 * Pure-Kotlin timing, frame-rate cadence, and HDR/color metadata helpers for [DirectMediaCodecTranscoder].
 */
internal object DirectTranscodeMath {
    internal const val COLOR_TRANSFER_LINEAR = 1
    internal const val COLOR_TRANSFER_SRGB = 2
    internal const val COLOR_TRANSFER_SDR_VIDEO = 3
    internal const val COLOR_TRANSFER_ST2084 = 6
    internal const val COLOR_TRANSFER_HLG = 7

    internal const val COLOR_STANDARD_BT709 = 1
    internal const val COLOR_STANDARD_BT601_PAL = 2
    internal const val COLOR_STANDARD_BT601_PAL_UNADJUSTED = 3
    internal const val COLOR_STANDARD_BT601_NTSC = 4
    internal const val COLOR_STANDARD_BT601_NTSC_UNADJUSTED = 5
    internal const val COLOR_STANDARD_BT2020 = 6
    internal const val COLOR_STANDARD_BT2020_CONSTANT = 7
    internal const val COLOR_STANDARD_BT470M = 8
    internal const val COLOR_STANDARD_FILM = 9
    internal const val COLOR_STANDARD_DISPLAY_P3 = 10

    internal const val COLOR_RANGE_FULL = 1
    internal const val COLOR_RANGE_LIMITED = 2

    // Exact AOSP ColorAspects::Primaries & ColorAspects::MatrixCoeffs ordinals
    // (frameworks/av/media/libstagefright/foundation/ColorUtils.cpp)
    internal const val PRIMARIES_UNSPECIFIED = 0
    internal const val PRIMARIES_BT709 = 1
    internal const val PRIMARIES_BT470M = 2
    internal const val PRIMARIES_BT601_625 = 3
    internal const val PRIMARIES_BT601_525 = 4
    internal const val PRIMARIES_FILM = 5
    internal const val PRIMARIES_BT2020 = 6
    internal const val PRIMARIES_OTHER = 0xFF
    internal const val PRIMARIES_RP431 = 0x101
    internal const val PRIMARIES_EG432 = 0x102

    internal const val MATRIX_UNSPECIFIED = 0
    internal const val MATRIX_BT709 = 1
    internal const val MATRIX_BT470M = 2
    internal const val MATRIX_BT601 = 3
    internal const val MATRIX_SMPTE240M = 4
    internal const val MATRIX_BT2020 = 5
    internal const val MATRIX_BT2020_CONSTANT = 6

    private const val EXTENDED_STANDARD_START = 0x10000
    private const val VENDOR_STANDARD_START = 0x100000
    private const val NUM_DEFINED_PRIMARIES = PRIMARIES_BT2020 + 1 // 7
    private const val NUM_DEFINED_MATRICES = MATRIX_BT2020_CONSTANT + 1 // 7

    private const val HEVC_PROFILE_MAIN10_HDR10 = 0x1000
    private const val HEVC_PROFILE_MAIN10_HDR10_PLUS = 0x2000
    private const val VP9_PROFILE_2_HDR = 0x1000
    private const val VP9_PROFILE_3_HDR = 0x2000
    private const val VP9_PROFILE_2_HDR10_PLUS = 0x4000
    private const val VP9_PROFILE_3_HDR10_PLUS = 0x8000
    private const val AV1_PROFILE_MAIN10_HDR10 = 0x1000
    private const val AV1_PROFILE_MAIN10_HDR10_PLUS = 0x2000

    private const val MAX_SHARED_AV_OFFSET_US = 2_000_000L

    /**
     * Mirrors AOSP `ColorUtils::setDefaultCodecColorAspectsIfNeeded` 4K threshold.
     */
    fun isUhd4kOrLarger(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        return width >= 3840 || height >= 3840 || width.toLong() * height.toLong() >= 3840L * 1634L
    }

    /**
     * Exact Kotlin mirror of AOSP `ColorUtils::unwrapColorAspectsFromColorStandard`.
     * Handles both standard `MediaFormat.COLOR_STANDARD_*` values (1..10) and extended packed
     * codes emitted by `MPEG4Extractor` on partial `colr nclx` boxes (e.g. `0x10007` for
     * `PrimariesUnspecified + MatrixBT709_5`).
     */
    fun unwrapAndroidColorStandard(standard: Int?): UnwrappedColorStandard {
        if (standard == null || standard <= 0) {
            return UnwrappedColorStandard(PRIMARIES_UNSPECIFIED, MATRIX_UNSPECIFIED)
        }
        return when (standard) {
            COLOR_STANDARD_BT709 -> UnwrappedColorStandard(PRIMARIES_BT709, MATRIX_BT709)
            COLOR_STANDARD_BT601_PAL -> UnwrappedColorStandard(PRIMARIES_BT601_625, MATRIX_BT601)
            COLOR_STANDARD_BT601_PAL_UNADJUSTED -> UnwrappedColorStandard(PRIMARIES_BT601_625, MATRIX_BT709)
            COLOR_STANDARD_BT601_NTSC -> UnwrappedColorStandard(PRIMARIES_BT601_525, MATRIX_BT601)
            COLOR_STANDARD_BT601_NTSC_UNADJUSTED -> UnwrappedColorStandard(PRIMARIES_BT601_525, MATRIX_SMPTE240M)
            COLOR_STANDARD_BT2020 -> UnwrappedColorStandard(PRIMARIES_BT2020, MATRIX_BT2020)
            COLOR_STANDARD_BT2020_CONSTANT -> UnwrappedColorStandard(PRIMARIES_BT2020, MATRIX_BT2020_CONSTANT)
            COLOR_STANDARD_BT470M -> UnwrappedColorStandard(PRIMARIES_BT470M, MATRIX_BT470M)
            COLOR_STANDARD_FILM -> UnwrappedColorStandard(PRIMARIES_FILM, MATRIX_BT2020)
            COLOR_STANDARD_DISPLAY_P3 -> UnwrappedColorStandard(PRIMARIES_EG432, MATRIX_BT601)
            else -> {
                if (standard >= VENDOR_STANDARD_START) {
                    val product = standard - VENDOR_STANDARD_START
                    val span = PRIMARIES_OTHER + 1 // 0x100
                    if (product in 0 until span * span) {
                        UnwrappedColorStandard(product % span, product / span)
                    } else {
                        UnwrappedColorStandard(PRIMARIES_UNSPECIFIED, MATRIX_UNSPECIFIED)
                    }
                } else if (standard >= EXTENDED_STANDARD_START &&
                    standard < EXTENDED_STANDARD_START + NUM_DEFINED_PRIMARIES * NUM_DEFINED_MATRICES
                ) {
                    val product = standard - EXTENDED_STANDARD_START
                    UnwrappedColorStandard(
                        primaries = product % NUM_DEFINED_PRIMARIES,
                        matrix = product / NUM_DEFINED_PRIMARIES
                    )
                } else {
                    UnwrappedColorStandard(PRIMARIES_UNSPECIFIED, MATRIX_UNSPECIFIED)
                }
            }
        }
    }

    private fun parseHintPrimaries(raw: String?): Int = when (raw?.trim()?.lowercase(java.util.Locale.US)) {
        "bt709" -> PRIMARIES_BT709
        "bt470m" -> PRIMARIES_BT470M
        "bt470bg" -> PRIMARIES_BT601_625
        "smpte170m", "smpte240m" -> PRIMARIES_BT601_525
        "film" -> PRIMARIES_FILM
        "bt2020" -> PRIMARIES_BT2020
        "smpte431" -> PRIMARIES_RP431
        "smpte432" -> PRIMARIES_EG432
        else -> PRIMARIES_UNSPECIFIED
    }

    private fun parseHintMatrix(raw: String?): Int = when (raw?.trim()?.lowercase(java.util.Locale.US)) {
        "bt709" -> MATRIX_BT709
        "fcc" -> MATRIX_BT470M
        "bt470bg", "smpte170m" -> MATRIX_BT601
        "smpte240m" -> MATRIX_SMPTE240M
        "bt2020nc" -> MATRIX_BT2020
        "bt2020c" -> MATRIX_BT2020_CONSTANT
        else -> MATRIX_UNSPECIFIED
    }

    private fun parseHintTransfer(raw: String?): Int? = when (raw?.trim()?.lowercase(java.util.Locale.US)) {
        "smpte2084" -> COLOR_TRANSFER_ST2084
        "arib-std-b67" -> COLOR_TRANSFER_HLG
        "linear" -> COLOR_TRANSFER_LINEAR
        "iec61966-2-1" -> COLOR_TRANSFER_SRGB
        "bt709", "smpte170m", "bt470bg", "bt470m", "smpte240m", "bt2020-10", "bt2020-12" -> COLOR_TRANSFER_SDR_VIDEO
        else -> null
    }

    private fun parseHintRange(raw: String?): Int? = when (raw?.trim()?.lowercase(java.util.Locale.US)) {
        "pc", "full", "jpeg" -> COLOR_RANGE_FULL
        "tv", "limited", "mpeg" -> COLOR_RANGE_LIMITED
        else -> null
    }

    /**
     * Resolves complete, non-partial Android `MediaFormat` color keys by combining container
     * `MediaExtractor` keys (unwrapping AOSP extended standards like `0x10007`) with FFprobe
     * source hints and matching AOSP's 4K `PrimariesBT2020` wide-gamut default when a 4K 10-bit
     * source has unspecified primaries and BT.709 matrix.
     */
    fun resolveEffectiveColorMetadata(
        sourceColorStandard: Int?,
        sourceColorTransfer: Int?,
        sourceColorRange: Int?,
        hintPrimaries: String? = null,
        hintTransfer: String? = null,
        hintSpace: String? = null,
        hintRange: String? = null,
        sourceCodedWidth: Int = 0,
        sourceCodedHeight: Int = 0,
        sourceIsHighBitDepth: Boolean = false,
        wants10BitHevc: Boolean = false
    ): ResolvedDirectColor {
        val unwrapped = unwrapAndroidColorStandard(sourceColorStandard)
        var prim = unwrapped.primaries
        var mat = unwrapped.matrix
        if (prim == PRIMARIES_UNSPECIFIED) {
            prim = parseHintPrimaries(hintPrimaries)
        }
        if (mat == MATRIX_UNSPECIFIED) {
            mat = parseHintMatrix(hintSpace)
        }
        var trc = sourceColorTransfer?.takeIf { it > 0 } ?: parseHintTransfer(hintTransfer)
        var rng = sourceColorRange?.takeIf { it > 0 } ?: parseHintRange(hintRange)

        if (prim == PRIMARIES_UNSPECIFIED && mat == MATRIX_UNSPECIFIED && trc == null && rng == null) {
            return ResolvedDirectColor(null, null, null)
        }

        val isExplicitHdrTrc = trc == COLOR_TRANSFER_ST2084 || trc == COLOR_TRANSFER_HLG
        if (wants10BitHevc &&
            sourceIsHighBitDepth &&
            !isExplicitHdrTrc &&
            isUhd4kOrLarger(sourceCodedWidth, sourceCodedHeight) &&
            prim == PRIMARIES_UNSPECIFIED &&
            mat == MATRIX_BT709
        ) {
            // Mirror AOSP ColorUtils::setDefaultCodecColorAspectsIfNeeded() +
            // getDataSpaceForColorAspects() for 4K sources with unspecified primaries:
            // Android renders the original 4K video as HAL_DATASPACE_STANDARD_BT2020 | SDR | LIMITED.
            return ResolvedDirectColor(
                colorStandard = COLOR_STANDARD_BT2020,
                colorTransfer = trc ?: COLOR_TRANSFER_SDR_VIDEO,
                colorRange = rng ?: COLOR_RANGE_LIMITED
            )
        }

        val resolvedStandard: Int? = when {
            prim == PRIMARIES_BT2020 || mat == MATRIX_BT2020 || mat == MATRIX_BT2020_CONSTANT -> {
                if (mat == MATRIX_BT2020_CONSTANT && prim == PRIMARIES_BT2020) {
                    COLOR_STANDARD_BT2020
                } else {
                    COLOR_STANDARD_BT2020
                }
            }
            isExplicitHdrTrc && wants10BitHevc -> COLOR_STANDARD_BT2020
            prim == PRIMARIES_BT709 || mat == MATRIX_BT709 -> COLOR_STANDARD_BT709
            prim == PRIMARIES_BT601_625 -> COLOR_STANDARD_BT601_PAL
            prim == PRIMARIES_BT601_525 || mat == MATRIX_BT601 -> COLOR_STANDARD_BT601_NTSC
            prim == PRIMARIES_EG432 || prim == PRIMARIES_RP431 -> COLOR_STANDARD_DISPLAY_P3
            prim == PRIMARIES_BT470M -> COLOR_STANDARD_BT470M
            prim == PRIMARIES_FILM -> COLOR_STANDARD_FILM
            sourceColorStandard != null && sourceColorStandard in 1..10 -> sourceColorStandard
            else -> null
        }

        if (resolvedStandard == COLOR_STANDARD_BT709 ||
            resolvedStandard == COLOR_STANDARD_BT601_PAL ||
            resolvedStandard == COLOR_STANDARD_BT601_NTSC
        ) {
            if (trc == null) trc = COLOR_TRANSFER_SDR_VIDEO
            if (rng == null) rng = COLOR_RANGE_LIMITED
        } else if (resolvedStandard == COLOR_STANDARD_BT2020) {
            if (rng == null) rng = COLOR_RANGE_LIMITED
        }

        return ResolvedDirectColor(
            colorStandard = resolvedStandard,
            colorTransfer = trc,
            colorRange = rng
        )
    }

    fun resolveEffectiveColorMetadata(
        sourceFormat: MediaFormat,
        hintPrimaries: String? = null,
        hintTransfer: String? = null,
        hintSpace: String? = null,
        hintRange: String? = null,
        sourceIsHighBitDepth: Boolean = false,
        wants10BitHevc: Boolean = false
    ): ResolvedDirectColor {
        val width = readIntOrNull(sourceFormat, MediaFormat.KEY_WIDTH) ?: 0
        val height = readIntOrNull(sourceFormat, MediaFormat.KEY_HEIGHT) ?: 0
        return resolveEffectiveColorMetadata(
            sourceColorStandard = readIntOrNull(sourceFormat, MediaFormat.KEY_COLOR_STANDARD),
            sourceColorTransfer = readIntOrNull(sourceFormat, MediaFormat.KEY_COLOR_TRANSFER),
            sourceColorRange = readIntOrNull(sourceFormat, MediaFormat.KEY_COLOR_RANGE),
            hintPrimaries = hintPrimaries,
            hintTransfer = hintTransfer,
            hintSpace = hintSpace,
            hintRange = hintRange,
            sourceCodedWidth = width,
            sourceCodedHeight = height,
            sourceIsHighBitDepth = sourceIsHighBitDepth,
            wants10BitHevc = wants10BitHevc
        )
    }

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
        if (colorStandard != null && colorStandard >= EXTENDED_STANDARD_START) {
            val unwrapped = unwrapAndroidColorStandard(colorStandard)
            if (unwrapped.primaries == PRIMARIES_BT2020 ||
                unwrapped.matrix == MATRIX_BT2020 ||
                unwrapped.matrix == MATRIX_BT2020_CONSTANT
            ) {
                return true
            }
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

    internal val OUTPUT_SDR_BT709_COLOR = ResolvedDirectColor(
        colorStandard = COLOR_STANDARD_BT709,
        colorTransfer = COLOR_TRANSFER_SDR_VIDEO,
        colorRange = COLOR_RANGE_LIMITED
    )

    internal const val DEFAULT_HDR_PEAK_NITS = 1_000.0f
    internal const val MIN_HDR_PEAK_NITS = 250.0f
    internal const val MAX_HDR_PEAK_NITS = 10_000.0f
    internal const val SDR_REFERENCE_WHITE_NITS = 203.0f

    internal fun isExplicitHdr10Profile(profile: Int?, mime: String?): Boolean {
        if (profile == null || mime.isNullOrBlank()) return false
        return when {
            mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) ->
                profile == HEVC_PROFILE_MAIN10_HDR10 || profile == HEVC_PROFILE_MAIN10_HDR10_PLUS
            mime.equals(MediaFormat.MIMETYPE_VIDEO_VP9, ignoreCase = true) ->
                profile == VP9_PROFILE_2_HDR ||
                    profile == VP9_PROFILE_3_HDR ||
                    profile == VP9_PROFILE_2_HDR10_PLUS ||
                    profile == VP9_PROFILE_3_HDR10_PLUS
            mime.equals("video/av01", ignoreCase = true) ->
                profile == AV1_PROFILE_MAIN10_HDR10 || profile == AV1_PROFILE_MAIN10_HDR10_PLUS
            else -> false
        }
    }

    /**
     * Pure-Kotlin decision function selecting the single per-job GLSL fragment shader program.
     * Depends strictly on `wants10BitHevc == false` (covering BOTH 8-bit H.264 and 8-bit H.265 `hevc8`)
     * so all 10-bit HEVC runs (both HDR and 4K/10-bit SDR) and Dolby Vision stay untouched on `PASSTHROUGH`.
     */
    fun resolveShaderColorMode(
        wants10BitHevc: Boolean,
        sourceColorStandard: Int?,
        sourceColorTransfer: Int?,
        hintPrimaries: String? = null,
        hintTransfer: String? = null,
        hintSpace: String? = null,
        sourceCodedWidth: Int = 0,
        sourceCodedHeight: Int = 0,
        sourceIsHighBitDepth: Boolean = false,
        sourceProfile: Int? = null,
        sourceMime: String? = null,
        isDolbyVision: Boolean = false
    ): ShaderColorMode {
        // CRITICAL: 10-bit HEVC (HDR and non-HDR 10-bit SDR) and Dolby Vision ALWAYS stay PASSTHROUGH.
        if (wants10BitHevc || isDolbyVision) {
            return ShaderColorMode.PASSTHROUGH
        }

        val unwrapped = unwrapAndroidColorStandard(sourceColorStandard)
        var prim = unwrapped.primaries
        var mat = unwrapped.matrix
        if (prim == PRIMARIES_UNSPECIFIED) {
            prim = parseHintPrimaries(hintPrimaries)
        }
        if (mat == MATRIX_UNSPECIFIED) {
            mat = parseHintMatrix(hintSpace)
        }
        val trc = sourceColorTransfer?.takeIf { it > 0 } ?: parseHintTransfer(hintTransfer)

        if (trc == COLOR_TRANSFER_ST2084) {
            return ShaderColorMode.HDR_PQ_TO_SDR_BT2390
        }
        if (trc == COLOR_TRANSFER_HLG) {
            return ShaderColorMode.HDR_HLG_TO_SDR_BT2390
        }
        if (trc == null && isExplicitHdr10Profile(sourceProfile, sourceMime)) {
            return ShaderColorMode.HDR_PQ_TO_SDR_BT2390
        }

        // Non-HDR wide-gamut BT.2020 SDR -> BT.709 SDR 3x3 gamut compression:
        // Case A: AOSP 4K wide-gamut default (4K+ 10/12-bit with unspecified primaries/transfer & BT.709 matrix)
        if (sourceIsHighBitDepth &&
            isUhd4kOrLarger(sourceCodedWidth, sourceCodedHeight) &&
            prim == PRIMARIES_UNSPECIFIED &&
            trc == null &&
            mat == MATRIX_BT709
        ) {
            return ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709
        }
        // Case B: Explicit BT.2020 primaries or BT.2020 matrix without HDR transfer
        if (prim == PRIMARIES_BT2020 || mat == MATRIX_BT2020 || mat == MATRIX_BT2020_CONSTANT) {
            return ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709
        }

        return ShaderColorMode.PASSTHROUGH
    }

    fun resolveShaderColorMode(
        wants10BitHevc: Boolean,
        sourceFormat: MediaFormat,
        hintPrimaries: String? = null,
        hintTransfer: String? = null,
        hintSpace: String? = null,
        sourceIsHighBitDepth: Boolean = false,
        isDolbyVision: Boolean = false
    ): ShaderColorMode {
        val width = readIntOrNull(sourceFormat, MediaFormat.KEY_WIDTH) ?: 0
        val height = readIntOrNull(sourceFormat, MediaFormat.KEY_HEIGHT) ?: 0
        val profile = readIntOrNull(sourceFormat, MediaFormat.KEY_PROFILE)
        val mime = runCatching { sourceFormat.getString(MediaFormat.KEY_MIME) }.getOrNull()
        return resolveShaderColorMode(
            wants10BitHevc = wants10BitHevc,
            sourceColorStandard = readIntOrNull(sourceFormat, MediaFormat.KEY_COLOR_STANDARD),
            sourceColorTransfer = readIntOrNull(sourceFormat, MediaFormat.KEY_COLOR_TRANSFER),
            hintPrimaries = hintPrimaries,
            hintTransfer = hintTransfer,
            hintSpace = hintSpace,
            sourceCodedWidth = width,
            sourceCodedHeight = height,
            sourceIsHighBitDepth = sourceIsHighBitDepth,
            sourceProfile = profile,
            sourceMime = mime,
            isDolbyVision = isDolbyVision
        )
    }

    /**
     * Resolves missing decoder input color keys so `samplerExternalOES` uses the source bitstream's
     * true Y'CbCr->R'G'B' matrix and range:
     * - HDR PQ/HLG (e.g. MKV/VP9 lacking container `colr`): BT.2020 + ST2084/HLG + Limited (or source range).
     * - 4K `bt709/unknown/unknown`: BT.709 YUV matrix (NEVER BT.2020 YUV matrix!) + SDR + Limited.
     * - Explicit BT.2020 SDR (`bt2020nc`): BT.2020 YUV matrix + SDR + Limited.
     * - PASSTHROUGH: delegates directly to existing [resolvedColor].
     */
    fun resolveDecoderInputColor(
        shaderMode: ShaderColorMode,
        sourceColorStandard: Int?,
        sourceColorRange: Int?,
        resolvedColor: ResolvedDirectColor,
        hintSpace: String? = null,
        hintRange: String? = null
    ): ResolvedDirectColor {
        if (shaderMode == ShaderColorMode.PASSTHROUGH) {
            return resolvedColor
        }
        val unwrapped = unwrapAndroidColorStandard(sourceColorStandard)
        val mat = if (unwrapped.matrix != MATRIX_UNSPECIFIED) unwrapped.matrix else parseHintMatrix(hintSpace)
        val range = sourceColorRange?.takeIf { it > 0 }
            ?: parseHintRange(hintRange)
            ?: resolvedColor.colorRange
            ?: COLOR_RANGE_LIMITED

        return when (shaderMode) {
            ShaderColorMode.HDR_PQ_TO_SDR_BT2390 -> ResolvedDirectColor(
                colorStandard = if (mat == MATRIX_BT709) COLOR_STANDARD_BT709 else COLOR_STANDARD_BT2020,
                colorTransfer = COLOR_TRANSFER_ST2084,
                colorRange = range
            )
            ShaderColorMode.HDR_HLG_TO_SDR_BT2390 -> ResolvedDirectColor(
                colorStandard = if (mat == MATRIX_BT709) COLOR_STANDARD_BT709 else COLOR_STANDARD_BT2020,
                colorTransfer = COLOR_TRANSFER_HLG,
                colorRange = range
            )
            ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709 -> ResolvedDirectColor(
                colorStandard = if (mat == MATRIX_BT709) COLOR_STANDARD_BT709 else COLOR_STANDARD_BT2020,
                colorTransfer = COLOR_TRANSFER_SDR_VIDEO,
                colorRange = range
            )
            ShaderColorMode.PASSTHROUGH -> resolvedColor
        }
    }

    fun resolveDecoderInputColor(
        shaderMode: ShaderColorMode,
        sourceFormat: MediaFormat,
        resolvedColor: ResolvedDirectColor,
        hintSpace: String? = null,
        hintRange: String? = null
    ): ResolvedDirectColor = resolveDecoderInputColor(
        shaderMode = shaderMode,
        sourceColorStandard = readIntOrNull(sourceFormat, MediaFormat.KEY_COLOR_STANDARD),
        sourceColorRange = readIntOrNull(sourceFormat, MediaFormat.KEY_COLOR_RANGE),
        resolvedColor = resolvedColor,
        hintSpace = hintSpace,
        hintRange = hintRange
    )

    internal fun parseMaxCllPeakNits(rawMaxCll: String?): Float? {
        val text = rawMaxCll?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val firstToken = text.substringBefore(',').trim()
        val nits = firstToken.toFloatOrNull() ?: return null
        return nits.takeIf { it.isFinite() && it >= MIN_HDR_PEAK_NITS && it <= MAX_HDR_PEAK_NITS }
    }

    internal fun parseMasterDisplayPeakNits(rawMasterDisplay: String?): Float? {
        val text = rawMasterDisplay?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lIdx = text.indexOf("L(", ignoreCase = true)
        if (lIdx < 0) return null
        val inner = text.substring(lIdx + 2)
        val endIdx = inner.indexOf(')')
        val payload = if (endIdx >= 0) inner.substring(0, endIdx) else inner
        val maxScaled = payload.substringBefore(',').trim().toDoubleOrNull() ?: return null
        val nits = (maxScaled / 10_000.0).toFloat()
        return nits.takeIf { it.isFinite() && it >= MIN_HDR_PEAK_NITS && it <= MAX_HDR_PEAK_NITS }
    }

    /**
     * Extracts `(maxCllNits, maxMasteringNits)` from a CTA-861.3 25-byte `KEY_HDR_STATIC_INFO` buffer.
     */
    internal fun parseHdrStaticInfoNits(hdrStaticInfo: ByteBuffer?): Pair<Float?, Float?> {
        if (hdrStaticInfo == null) return null to null
        val dup = hdrStaticInfo.duplicate()
        dup.rewind()
        if (dup.remaining() < 25) return null to null
        val bytes = ByteArray(25)
        dup.get(bytes)
        if ((bytes[0].toInt() and 0xFF) != 0) return null to null
        fun readU16Le(offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
        val maxMaster = readU16Le(17).toFloat()
            .takeIf { it >= MIN_HDR_PEAK_NITS && it <= MAX_HDR_PEAK_NITS }
        val maxCll = readU16Le(21).toFloat()
            .takeIf { it >= MIN_HDR_PEAK_NITS && it <= MAX_HDR_PEAK_NITS }
        return maxCll to maxMaster
    }

    /**
     * Resolves a safe BT.2390 source peak luminance in nits (`[250, 10000]`), preferring valid
     * `MaxCLL` -> Mastering Display `max_luminance` -> `1000.0` nit default.
     */
    fun resolveHdrPeakNits(
        hintMaxCll: String? = null,
        hintMasterDisplay: String? = null,
        hdrStaticInfo: ByteBuffer? = null
    ): Float {
        val (staticMaxCll, staticMaxMaster) = parseHdrStaticInfoNits(hdrStaticInfo)
        val resolved = parseMaxCllPeakNits(hintMaxCll)
            ?: staticMaxCll
            ?: parseMasterDisplayPeakNits(hintMasterDisplay)
            ?: staticMaxMaster
            ?: DEFAULT_HDR_PEAK_NITS
        return resolved.coerceIn(MIN_HDR_PEAK_NITS, MAX_HDR_PEAK_NITS)
    }

    internal fun linearToPqScalar(y: Double): Double {
        if (y <= 0.0) return 0.0
        val ym = y.coerceAtLeast(1e-12).pow(0.1593017578125)
        return ((0.8359375 + 18.8515625 * ym) / (1.0 + 18.6875 * ym)).pow(78.84375)
    }

    internal fun pqToLinearScalar(e: Double): Double {
        if (e <= 0.0) return 0.0
        val p = e.coerceAtLeast(1e-12).pow(1.0 / 78.84375)
        val num = (p - 0.8359375).coerceAtLeast(0.0)
        if (num <= 1e-7) return 0.0
        val den = (18.8515625 - 18.6875 * p).coerceAtLeast(1e-6)
        return (num / den).coerceAtLeast(1e-7).pow(1.0 / 0.1593017578125)
    }

    /**
     * Precomputes ITU-R BT.2390-10 EETF Hermite spline constants on CPU once per transcode job so
     * the fragment shader executes zero redundant `pow()` calls per pixel.
     */
    fun computeBt2390Params(
        sourcePeakNits: Float = DEFAULT_HDR_PEAK_NITS,
        targetPeakNits: Float = SDR_REFERENCE_WHITE_NITS
    ): Bt2390UniformParams {
        val safePeak = sourcePeakNits.coerceIn(MIN_HDR_PEAK_NITS, MAX_HDR_PEAK_NITS)
        val safeTarget = targetPeakNits.coerceIn(80.0f, safePeak - 1.0f)
        val eMax = linearToPqScalar(safePeak.toDouble() / 10_000.0).toFloat().coerceIn(0.1f, 1.0f)
        val eTarget = linearToPqScalar(safeTarget.toDouble() / 10_000.0).toFloat()
        val maxLum = (eTarget / eMax).coerceIn(0.05f, 0.99f)
        val ks = (1.5f * maxLum - 0.5f).coerceIn(0.0f, 0.98f)
        val invOneMinusKs = 1.0f / (1.0f - ks).coerceAtLeast(1e-4f)
        return Bt2390UniformParams(
            sourcePeakNits = safePeak,
            targetPeakNits = safeTarget,
            eMax = eMax,
            maxLum = maxLum,
            ks = ks,
            invOneMinusKs = invOneMinusKs
        )
    }

    private fun bt709EotfScalar(v: Double): Double {
        val safe = v.coerceIn(0.0, 1.0)
        return if (safe < 0.0812428583) {
            safe / 4.5
        } else {
            ((safe + 0.0992968268) / 1.0992968268).coerceAtLeast(0.0001).pow(1.0 / 0.45)
        }
    }

    private fun bt709OetfScalar(lin: Double): Double {
        val safe = lin.coerceIn(0.0, 1.0)
        return if (safe < 0.0180539685) {
            4.5 * safe
        } else {
            1.0992968268 * safe.coerceAtLeast(0.0180539685).pow(0.45) - 0.0992968268
        }
    }

    /**
     * Inverse display gamma (`L^(1/2.2)`) for encoding display-referred linear SDR light after
     * HDR->SDR tone-mapping so GPU shadows match original HDR / `libplacebo` without crushing
     * shadows by ~1-2 stops.
     */
    private fun bt1886InvEotfScalar(lin: Double): Double {
        val safe = lin.coerceIn(0.0, 1.0)
        return if (safe < 1e-12) 0.0 else safe.pow(1.0 / 2.2)
    }

    private fun bt2020ToBt709GamutMapped(r2020: Double, g2020: Double, b2020: Double): Triple<Double, Double, Double> {
        var r = 1.6604910 * r2020 - 0.5876411 * g2020 - 0.0728499 * b2020
        var g = -0.1245505 * r2020 + 1.1328999 * g2020 - 0.0083494 * b2020
        var b = -0.0181508 * r2020 - 0.1005789 * g2020 + 1.1187297 * b2020
        val luma = (0.2126 * r + 0.7152 * g + 0.0722 * b).coerceIn(0.0, 1.0)
        val minC = minOf(r, minOf(g, b))
        if (minC < 0.0) {
            val t = luma / (luma - minC).coerceAtLeast(1e-6)
            r = luma + (r - luma) * t
            g = luma + (g - luma) * t
            b = luma + (b - luma) * t
        }
        val maxC = maxOf(r, maxOf(g, b))
        if (maxC > 1.0) {
            val t = (1.0 - luma) / (maxC - luma).coerceAtLeast(1e-6)
            r = luma + (r - luma) * t
            g = luma + (g - luma) * t
            b = luma + (b - luma) * t
        }
        return Triple(r.coerceIn(0.0, 1.0), g.coerceIn(0.0, 1.0), b.coerceIn(0.0, 1.0))
    }

    private fun applyBt2390OnLinear2020(
        rLin: Double,
        gLin: Double,
        bLin: Double,
        params: Bt2390UniformParams
    ): Triple<Double, Double, Double> {
        val peak = maxOf(rLin, maxOf(gLin, bLin))
        val e1 = (linearToPqScalar(peak) / params.eMax.toDouble()).coerceIn(0.0, 1.0)
        val ks = params.ks.toDouble()
        val e2 = if (e1 < ks) {
            e1
        } else {
            val b = (e1 - ks) * params.invOneMinusKs.toDouble()
            val b2 = b * b
            val b3 = b2 * b
            (2.0 * b3 - 3.0 * b2 + 1.0) * ks +
                (b3 - 2.0 * b2 + b) * (1.0 - ks) +
                (-2.0 * b3 + 3.0 * b2) * params.maxLum.toDouble()
        }
        val mappedPeak = pqToLinearScalar(e2 * params.eMax.toDouble())
        val gain = if (peak > 1e-7) (mappedPeak / peak) * (10_000.0 / params.targetPeakNits.toDouble()) else 0.0
        val (r709, g709, b709) = bt2020ToBt709GamutMapped(rLin * gain, gLin * gain, bLin * gain)
        return Triple(bt1886InvEotfScalar(r709), bt1886InvEotfScalar(g709), bt1886InvEotfScalar(b709))
    }

    /** Pure-Kotlin mirror of `FRAGMENT_SHADER_ES3_HDR_PQ_BT2390` for deterministic unit testing. */
    internal fun applyPqBt2390ToSdrBt709(
        rPq: Double,
        gPq: Double,
        bPq: Double,
        params: Bt2390UniformParams = computeBt2390Params()
    ): Triple<Double, Double, Double> = applyBt2390OnLinear2020(
        rLin = pqToLinearScalar(rPq.coerceIn(0.0, 1.0)),
        gLin = pqToLinearScalar(gPq.coerceIn(0.0, 1.0)),
        bLin = pqToLinearScalar(bPq.coerceIn(0.0, 1.0)),
        params = params
    )

    /** Pure-Kotlin mirror of `FRAGMENT_SHADER_ES3_HDR_HLG_BT2390` for deterministic unit testing. */
    internal fun applyHlgBt2390ToSdrBt709(
        rHlg: Double,
        gHlg: Double,
        bHlg: Double,
        params: Bt2390UniformParams = computeBt2390Params(DEFAULT_HDR_PEAK_NITS)
    ): Triple<Double, Double, Double> {
        fun hlgInvOetf(e: Double): Double {
            val s = e.coerceIn(0.0, 1.0)
            return if (s <= 0.5) (s * s) / 3.0 else (exp((s - 0.55991073) / 0.17883277) + 0.28466892) / 12.0
        }
        val rs = hlgInvOetf(rHlg)
        val gs = hlgInvOetf(gHlg)
        val bs = hlgInvOetf(bHlg)
        val ys = 0.2627 * rs + 0.6780 * gs + 0.0593 * bs
        val ootf = if (ys > 0.0) ys.coerceAtLeast(1e-12).pow(0.2) else 0.0
        return applyBt2390OnLinear2020(rs * ootf * 0.1, gs * ootf * 0.1, bs * ootf * 0.1, params)
    }

    /** Pure-Kotlin mirror of `FRAGMENT_SHADER_ES3_WIDE_GAMUT_BT2020_TO_BT709` for deterministic unit testing. */
    internal fun applyWideGamutBt2020SdrToBt709(
        r2020: Double,
        g2020: Double,
        b2020: Double
    ): Triple<Double, Double, Double> {
        val (r709, g709, b709) = bt2020ToBt709GamutMapped(
            bt709EotfScalar(r2020),
            bt709EotfScalar(g2020),
            bt709EotfScalar(b2020)
        )
        return Triple(bt709OetfScalar(r709), bt709OetfScalar(g709), bt709OetfScalar(b709))
    }

    internal fun formatGpuColorModeLogLine(
        shaderMode: ShaderColorMode,
        sourcePeakNits: Float? = null,
        videoMime: String? = null,
        wants10BitHevc: Boolean = false
    ): String {
        val codecTag = when {
            wants10BitHevc -> "hevc10"
            videoMime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) -> "hevc8"
            videoMime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) -> "h264"
            else -> videoMime ?: "video"
        }
        return when (shaderMode) {
            ShaderColorMode.HDR_PQ_TO_SDR_BT2390 -> {
                val peak = (sourcePeakNits ?: DEFAULT_HDR_PEAK_NITS).roundToInt()
                "[Turbo GPU] GLSL BT.2390 (PQ→SDR · ${peak} nit · $codecTag)"
            }
            ShaderColorMode.HDR_HLG_TO_SDR_BT2390 ->
                "[Turbo GPU] GLSL BT.2390 (HLG→SDR · $codecTag)"
            ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709 ->
                "[Turbo GPU] GLSL BT.2020→BT.709 ($codecTag)"
            ShaderColorMode.PASSTHROUGH ->
                "[Turbo GPU] GLSL Passthrough ($codecTag)"
        }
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

    internal fun readIntOrNull(format: MediaFormat, key: String): Int? =
        if (format.containsKey(key)) runCatching { format.getInteger(key) }.getOrNull() else null

    internal fun readByteBufferOrNull(format: MediaFormat, key: String): ByteBuffer? =
        if (format.containsKey(key)) runCatching { format.getByteBuffer(key) }.getOrNull() else null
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
    val highestHevc10HdrLevel: Int = -1,
    val vbrFallbackBitrateBps: Int = videoBitrateBps,
    val sourceColorPrimaries: String? = null,
    val sourceColorTransfer: String? = null,
    val sourceColorSpace: String? = null,
    val sourceColorRange: String? = null,
    val sourceIsHighBitDepth: Boolean = false,
    val sourceHdrMasterDisplay: String? = null,
    val sourceHdrMaxCll: String? = null,
    val isDolbyVision: Boolean = false,
    val reportCompletionAs100: Boolean = true
)

/**
 * Direct native Android MediaExtractor -> MediaCodec HW Decoder -> OpenGL ES 2.0/3.0 Surface ->
 * MediaCodec HW Encoder -> MediaMuxer hardware transcoder.
 *
 * Mirrors the exact minimal MediaFormat architecture used by standalone Android MediaCodec
 * compressors while supporting:
 * - True 10-bit HEVC Main10 / Main10HDR10 encoding via EGL ES 3.0 RGBA1010102 +
 *   COLOR_Format32bitABGR2101010 (API 33+, with automatic COLOR_FormatSurface fallback)
 * - Strict monotonic PTS sanitization for FFmpeg lossless-cut clips
 * - Verified trimmed audio sync (`SEEK_TO_PREVIOUS_SYNC` + written audio sample verification)
 */
internal object DirectMediaCodecTranscoder {

    internal const val COLOR_FORMAT_32BIT_ABGR2101010 = 0x7F00AAA2
    private const val LOG_TAG = "EditeryaTurbo"
    private const val KEY_HDR10_PLUS_INFO_COMPAT = "hdr10-plus-info"
    private const val TIMEOUT_US = 10_000L
    private const val EGL_RECORDABLE_ANDROID = 0x3142
    private const val EGL_OPENGL_ES3_BIT = 0x0040
    private const val EGL_GL_COLORSPACE_KHR = 0x309D
    private const val EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340
    private const val EGL_GL_COLORSPACE_BT2020_HLG_EXT = 0x3540
    const val ERROR_HDR_NEEDS_OPENGL = "DIRECT_HDR_NEEDS_OPENGL"

    private class Es3ShaderUnavailableException(
        message: String,
        cause: Throwable? = null
    ) : RuntimeException(message, cause)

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

            // Guard HDR & 10-bit color fidelity:
            // - 10-bit HEVC (both HDR and 10-bit SDR / 4K partial-tag BT.709) ALWAYS stays PASSTHROUGH
            //   with Android 13+ RGBA1010102 surface support for HDR.
            // - 8-bit SDR (both H.264 and H.265 `hevc8`) resolves a dedicated zero-branch GLSL ES 3.0
            //   color shader for PQ/HLG HDR (BT.2390) and wide-gamut BT.2020 SDR (BT.2020->BT.709),
            //   keeping normal SDR on the existing 1-line PASSTHROUGH shader with 0% overhead.
            val wants10BitHevc = request.wants10BitHevc &&
                request.videoMime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
            val resolvedColor = DirectTranscodeMath.resolveEffectiveColorMetadata(
                sourceFormat = inVideoFormat,
                hintPrimaries = request.sourceColorPrimaries,
                hintTransfer = request.sourceColorTransfer,
                hintSpace = request.sourceColorSpace,
                hintRange = request.sourceColorRange,
                sourceIsHighBitDepth = request.sourceIsHighBitDepth,
                wants10BitHevc = wants10BitHevc
            )
            val inputIsHdr = DirectTranscodeMath.isMediaFormatHdr(inVideoFormat) ||
                resolvedColor.colorTransfer == DirectTranscodeMath.COLOR_TRANSFER_ST2084 ||
                resolvedColor.colorTransfer == DirectTranscodeMath.COLOR_TRANSFER_HLG
            val canUse10BitSurface = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                request.supportsAbgr2101010

            val shaderMode = DirectTranscodeMath.resolveShaderColorMode(
                wants10BitHevc = wants10BitHevc,
                sourceFormat = inVideoFormat,
                hintPrimaries = request.sourceColorPrimaries,
                hintTransfer = request.sourceColorTransfer,
                hintSpace = request.sourceColorSpace,
                sourceIsHighBitDepth = request.sourceIsHighBitDepth,
                isDolbyVision = request.isDolbyVision
            )
            val usesGlslColorTransform = shaderMode != ShaderColorMode.PASSTHROUGH
            val bt2390Params = when (shaderMode) {
                ShaderColorMode.HDR_PQ_TO_SDR_BT2390 -> {
                    val peakNits = DirectTranscodeMath.resolveHdrPeakNits(
                        hintMaxCll = request.sourceHdrMaxCll,
                        hintMasterDisplay = request.sourceHdrMasterDisplay,
                        hdrStaticInfo = DirectTranscodeMath.readByteBufferOrNull(
                            inVideoFormat,
                            MediaFormat.KEY_HDR_STATIC_INFO
                        )
                    )
                    DirectTranscodeMath.computeBt2390Params(peakNits)
                }
                ShaderColorMode.HDR_HLG_TO_SDR_BT2390 ->
                    DirectTranscodeMath.computeBt2390Params(DirectTranscodeMath.DEFAULT_HDR_PEAK_NITS)
                else -> null
            }

            if (wants10BitHevc) {
                if (inputIsHdr && !canUse10BitSurface) {
                    return Media3TurboResult(
                        success = false,
                        isUnsupportedFormat = false,
                        errorCodeName = ERROR_HDR_NEEDS_OPENGL,
                        errorDetail = "10-bit HDR source requires 10-bit surface / Media3 OpenGL HDR pipeline",
                        elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                    )
                }
            } else if (inputIsHdr && !usesGlslColorTransform) {
                return Media3TurboResult(
                    success = false,
                    isUnsupportedFormat = false,
                    errorCodeName = ERROR_HDR_NEEDS_OPENGL,
                    errorDetail = "HDR source requires Media3 OpenGL color pipeline",
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            }

            runCatching {
                Log.i(
                    LOG_TAG,
                    DirectTranscodeMath.formatGpuColorModeLogLine(
                        shaderMode = shaderMode,
                        sourcePeakNits = bt2390Params?.sourcePeakNits,
                        videoMime = request.videoMime,
                        wants10BitHevc = wants10BitHevc
                    )
                )
            }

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

            // 2. Prepare audio source track (re-encode to AAC first in a fast isolated pass if needed,
            //    so MediaMuxer receives the final AAC csd-0 immediately with zero codec deadlocks)
            var audioTrackIndexInExtractor = -1
            var audioMuxFormat: MediaFormat? = null
            var audioPtsOffsetUs = 0L
            var audioUsesOriginalTimeline = false
            var sharedAvBaselineUs: Long? = null

            if (request.hasAudio) {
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
                        val (audioOk, computedBaseline) = transcodeAudioToAacFile(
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
                        if (audioOk && tmpAudio.exists() && tmpAudio.length() > 0L) {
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
                                    sharedAvBaselineUs = computedBaseline
                                } else {
                                    runCatching { aExt.release() }
                                }
                            } catch (t: Throwable) {
                                runCatching { aExt.release() }
                                throw t
                            }
                        }
                        // Never silently drop audio or bypass target-size audio bitrate compression
                        // when audio re-encoding was explicitly required; hand off to Tier 3 / FFmpeg.
                        if (audioExtractor == null) {
                            return Media3TurboResult(
                                success = false,
                                isUnsupportedFormat = true,
                                errorCodeName = "DIRECT_AUDIO_TRANSCODE_FAILED",
                                errorDetail = "Direct audio transcode failed ($srcAudioMime)",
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
                                // SEEK_TO_PREVIOUS_SYNC guarantees we never jump past clipEndUs on
                                // short trims or drop the opening audio samples; pumpAudioUpTo trims
                                // any pre-roll samples cleanly before clipStartUs.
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

            if (cancelFlag.get()) {
                return Media3TurboResult(
                    success = false,
                    cancelled = true,
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            }

            // 3. Configure hardware video encoder (with full 10-bit HEVC Main10/HDR10 metadata when requested,
            //    or explicit BT.709 SDR Limited metadata whenever our 8-bit GLSL color shader runs)
            val effectiveColorTransfer = resolvedColor.colorTransfer
                ?: DirectTranscodeMath.readIntOrNull(inVideoFormat, MediaFormat.KEY_COLOR_TRANSFER)
            val encoderResolvedColor = if (usesGlslColorTransform) {
                DirectTranscodeMath.OUTPUT_SDR_BT709_COLOR
            } else {
                resolvedColor
            }
            val (encoder, encoderSurface, used10BitSurface) = createAndConfigureVideoEncoder(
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
                resolvedColor = encoderResolvedColor,
                inputIsHdr = inputIsHdr,
                forceSdrBt709Output = usesGlslColorTransform,
                highestAvcHighLevel = request.highestAvcHighLevel,
                highestHevcMainLevel = request.highestHevcMainLevel,
                highestHevc10Level = request.highestHevc10Level,
                highestHevc10HdrLevel = request.highestHevc10HdrLevel,
                vbrFallbackBitrateBps = request.vbrFallbackBitrateBps
            )
            videoEncoder = encoder

            val requireEs3 = used10BitSurface || usesGlslColorTransform
            val inSurf = try {
                CodecInputSurface(
                    surface = encoderSurface,
                    use10BitEgl = used10BitSurface,
                    requireEs3 = requireEs3,
                    colorTransfer = if (used10BitSurface) effectiveColorTransfer else null
                )
            } catch (es3Err: Es3ShaderUnavailableException) {
                return Media3TurboResult(
                    success = false,
                    isUnsupportedFormat = false,
                    errorCodeName = ERROR_HDR_NEEDS_OPENGL,
                    errorDetail = es3Err.message ?: "OpenGL ES 3.0 context unavailable for GLSL color transform",
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            }
            inputSurface = inSurf
            inSurf.makeCurrent()

            // 4. Compile single-mode OpenGL ES shader before starting encoder so legacy GPUs lacking
            //    ES 3.0 / GL_OES_EGL_image_external_essl3 hand off cleanly to Media3 at 0%.
            val outSurf = try {
                CodecOutputSurface(
                    width = encW,
                    height = encH,
                    use10BitEgl = used10BitSurface,
                    shaderMode = shaderMode,
                    bt2390Params = bt2390Params
                )
            } catch (es3Err: Es3ShaderUnavailableException) {
                return Media3TurboResult(
                    success = false,
                    isUnsupportedFormat = false,
                    errorCodeName = ERROR_HDR_NEEDS_OPENGL,
                    errorDetail = es3Err.message ?: "OpenGL ES 3.0 GLSL shader unavailable",
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
                )
            }
            outputSurface = outSurf
            encoder.start()

            // Clear KEY_ROTATION on decoder input format so SurfaceTexture does NOT auto-rotate
            // decoded frames into the raw coded encW x encH surface before MediaMuxer applies
            // setOrientationHint(rotation) (which otherwise causes double-rotation on portrait clips).
            if (rotation != 0) {
                runCatching { inVideoFormat.setInteger(MediaFormat.KEY_ROTATION, 0) }
            }

            // Fill missing color keys on decoder format (never clobbering existing container keys)
            // so SurfaceTexture's samplerExternalOES applies the exact source Y'CbCr->R'G'B' matrix
            // (BT.2020 for MKV/VP9 HDR; BT.709 for 4K bt709/unknown/unknown wide-gamut SDR).
            val decoderInputColor = DirectTranscodeMath.resolveDecoderInputColor(
                shaderMode = shaderMode,
                sourceFormat = inVideoFormat,
                resolvedColor = resolvedColor,
                hintSpace = request.sourceColorSpace,
                hintRange = request.sourceColorRange
            )
            if ((wants10BitHevc || usesGlslColorTransform || !inputIsHdr) && decoderInputColor.hasAny) {
                fillMissingColorKeys(inVideoFormat, decoderInputColor)
            }

            // CRITICAL: Never send KEY_COLOR_TRANSFER_REQUEST when our GLSL shader performs
            // HDR->SDR tone-mapping (otherwise decoder + shader would double tone-map!).
            val sentDecoderToneMapRequest = !wants10BitHevc &&
                !usesGlslColorTransform &&
                inputIsHdr &&
                request.requestSdrToneMap &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            if (sentDecoderToneMapRequest) {
                runCatching {
                    inVideoFormat.setInteger(
                        MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                        MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                    )
                }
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

            var tenBitDowngradedAtFrameZero = false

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
                                val outVideoFormat = encoder.outputFormat
                                // Fail fast at Frame 0 (~15ms, 0%) if an OEM hardware encoder silently
                                // reverted to 8-bit HEVCProfileMain instead of wasting a full 0%->100% pass.
                                if (wants10BitHevc &&
                                    Media3TurboEngine.evaluateExtractorTenBitFormat(outVideoFormat) == false
                                ) {
                                    tenBitDowngradedAtFrameZero = true
                                    encoderDone = true
                                    break
                                }
                                if (usesGlslColorTransform) {
                                    applySdrBt709MuxerColorMetadata(outVideoFormat)
                                } else if (wants10BitHevc || !inputIsHdr) {
                                    backfillMuxerColorMetadata(
                                        muxerFormat = outVideoFormat,
                                        resolvedColor = resolvedColor,
                                        sourceFormat = inVideoFormat,
                                        includeHdrStaticInfo = wants10BitHevc
                                    )
                                }
                                muxVideoTrack = outMuxer.addTrack(outVideoFormat)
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
                        // Catch OEM decoders that silently ignore KEY_COLOR_TRANSFER_REQUEST ONLY when
                        // decoder tone-mapping was requested; when our GLSL shader is active, raw HDR
                        // output from the decoder is expected and required.
                        if (sentDecoderToneMapRequest &&
                            DirectTranscodeMath.isExplicitHdrTransfer(decoder.outputFormat)
                        ) {
                            return Media3TurboResult(
                                success = false,
                                isUnsupportedFormat = false,
                                errorCodeName = ERROR_HDR_NEEDS_OPENGL,
                                errorDetail = "Hardware decoder ignored SDR tone-map request",
                                elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0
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

            if (tenBitDowngradedAtFrameZero) {
                return Media3TurboResult(
                    success = false,
                    cancelled = false,
                    isUnsupportedFormat = false,
                    errorCodeName = "ERROR_CODE_10BIT_NOT_PRESERVED",
                    errorDetail = "Hardware encoder silently reverted to 8-bit HEVC at Frame 0",
                    elapsedSec = (SystemClock.elapsedRealtime() - startUptimeMs) / 1000.0,
                    outputIs10Bit = false
                )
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
            onProgress(if (request.reportCompletionAs100) 100 else 99, elapsedSec, request.effectiveDurationSec)
            return Media3TurboResult(
                success = true,
                elapsedSec = elapsedSec,
                outputHasAudio = !request.hasAudio || (muxAudioTrack >= 0 && writtenAudioSamples > 0),
                outputIs10Bit = null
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

    internal fun fillMissingColorKeys(
        target: MediaFormat,
        resolvedColor: ResolvedDirectColor
    ) {
        resolvedColor.colorStandard?.takeIf { it > 0 }?.let { std ->
            val existing = DirectTranscodeMath.readIntOrNull(target, MediaFormat.KEY_COLOR_STANDARD) ?: 0
            if (existing <= 0) {
                runCatching { target.setInteger(MediaFormat.KEY_COLOR_STANDARD, std) }
            }
        }
        resolvedColor.colorTransfer?.takeIf { it > 0 }?.let { trc ->
            val existing = DirectTranscodeMath.readIntOrNull(target, MediaFormat.KEY_COLOR_TRANSFER) ?: 0
            if (existing <= 0) {
                runCatching { target.setInteger(MediaFormat.KEY_COLOR_TRANSFER, trc) }
            }
        }
        resolvedColor.colorRange?.takeIf { it > 0 }?.let { rng ->
            val existing = DirectTranscodeMath.readIntOrNull(target, MediaFormat.KEY_COLOR_RANGE) ?: 0
            if (existing <= 0) {
                runCatching { target.setInteger(MediaFormat.KEY_COLOR_RANGE, rng) }
            }
        }
    }

    internal fun applySdrBt709MuxerColorMetadata(muxerFormat: MediaFormat) {
        runCatching { muxerFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709) }
        runCatching { muxerFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO) }
        runCatching { muxerFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { muxerFormat.removeKey(MediaFormat.KEY_HDR_STATIC_INFO) }
            runCatching { muxerFormat.removeKey(KEY_HDR10_PLUS_INFO_COMPAT) }
        }
    }

    internal fun backfillMuxerColorMetadata(
        muxerFormat: MediaFormat,
        resolvedColor: ResolvedDirectColor,
        sourceFormat: MediaFormat? = null,
        includeHdrStaticInfo: Boolean = false
    ) {
        fillMissingColorKeys(muxerFormat, resolvedColor)
        if (includeHdrStaticInfo &&
            !muxerFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO) &&
            sourceFormat != null &&
            sourceFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
        ) {
            runCatching {
                sourceFormat.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.let { srcBuf ->
                    val dup = srcBuf.duplicate()
                    dup.rewind()
                    muxerFormat.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, dup)
                }
            }
        }
    }

    internal fun copyColorMetadata(
        sourceFormat: MediaFormat,
        target: MediaFormat,
        includeHdrStaticInfo: Boolean,
        resolvedColorOverride: ResolvedDirectColor? = null
    ) {
        val effective = resolvedColorOverride ?: DirectTranscodeMath.resolveEffectiveColorMetadata(
            sourceFormat = sourceFormat,
            wants10BitHevc = includeHdrStaticInfo
        )
        effective.colorStandard?.takeIf { it > 0 }?.let { std ->
            runCatching { target.setInteger(MediaFormat.KEY_COLOR_STANDARD, std) }
        }
        effective.colorTransfer?.takeIf { it > 0 }?.let { trc ->
            runCatching { target.setInteger(MediaFormat.KEY_COLOR_TRANSFER, trc) }
        }
        effective.colorRange?.takeIf { it > 0 }?.let { rng ->
            runCatching { target.setInteger(MediaFormat.KEY_COLOR_RANGE, rng) }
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

    internal fun buildVideoEncoderFormat(
        videoMime: String,
        width: Int,
        height: Int,
        bitrateBps: Int,
        vbrFallbackBitrateBps: Int,
        fps: Int,
        useCbr: Boolean,
        withCbr: Boolean,
        profile: Int?,
        level: Int?,
        wants10BitHevc: Boolean,
        inputIsHdr: Boolean,
        sourceFormat: MediaFormat,
        useAbgr2101010ColorFormat: Boolean = false,
        resolvedColor: ResolvedDirectColor? = null,
        forceSdrBt709Output: Boolean = false
    ): MediaFormat =
        MediaFormat.createVideoFormat(videoMime, width, height).apply {
            // For API 33+ 10-bit RGBA1010102 EGL surfaces, request COLOR_Format32bitABGR2101010
            // (matching Media3 DefaultEncoderFactory) so Qualcomm/OEM C2 drivers keep full 10-bit
            // surface precision; fall back to COLOR_FormatSurface if the codec rejects it.
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                if (useAbgr2101010ColorFormat) {
                    COLOR_FORMAT_32BIT_ABGR2101010
                } else {
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                }
            )
            setInteger(
                MediaFormat.KEY_BIT_RATE,
                if (withCbr || !useCbr) bitrateBps else vbrFallbackBitrateBps
            )
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // Non-realtime (1) keeps offline transcoding quality instead of low-latency realtime RC.
            setInteger(MediaFormat.KEY_PRIORITY, 1)
            if (profile != null) {
                setInteger(MediaFormat.KEY_PROFILE, profile)
                if (level != null && level > 0) {
                    setInteger(MediaFormat.KEY_LEVEL, level)
                }
            }
            if (wants10BitHevc) {
                copyColorMetadata(
                    sourceFormat = sourceFormat,
                    target = this,
                    includeHdrStaticInfo = true,
                    resolvedColorOverride = resolvedColor
                )
            } else if (forceSdrBt709Output) {
                copyColorMetadata(
                    sourceFormat = sourceFormat,
                    target = this,
                    includeHdrStaticInfo = false,
                    resolvedColorOverride = DirectTranscodeMath.OUTPUT_SDR_BT709_COLOR
                )
            } else if (!inputIsHdr) {
                copyColorMetadata(
                    sourceFormat = sourceFormat,
                    target = this,
                    includeHdrStaticInfo = false,
                    resolvedColorOverride = resolvedColor
                )
            }
            if (withCbr) {
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                )
            }
        }

    internal data class TenBitEncoderAttempt(
        val withCbr: Boolean,
        val profile: Int,
        val level: Int?,
        val use10BitEgl: Boolean,
        val useAbgr2101010: Boolean
    )

    internal fun buildTenBitEncoderAttempts(
        primaryProfile: Int,
        useCbr: Boolean,
        allow10BitSurface: Boolean,
        inputIsHdr: Boolean,
        highestHevc10Level: Int = -1,
        highestHevc10HdrLevel: Int = -1
    ): List<TenBitEncoderAttempt> {
        val main10Level = highestHevc10Level.takeIf { it > 0 }
        val primaryLevel = if (primaryProfile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10) {
            highestHevc10HdrLevel.takeIf { it > 0 } ?: main10Level
        } else {
            main10Level
        }
        val main10Profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10

        fun MutableList<TenBitEncoderAttempt>.addWithLevelFallback(
            cbr: Boolean,
            profile: Int,
            level: Int?,
            use10BitEgl: Boolean,
            useAbgr2101010: Boolean
        ) {
            if (level != null) {
                add(TenBitEncoderAttempt(cbr, profile, level, use10BitEgl, useAbgr2101010))
            }
            add(TenBitEncoderAttempt(cbr, profile, null, use10BitEgl, useAbgr2101010))
        }

        return buildList {
            if (allow10BitSurface) {
                // Try true 10-bit surface format (COLOR_Format32bitABGR2101010) first on API 33+,
                // pairing KEY_PROFILE with highest supported KEY_LEVEL so C2 HALs never reject
                // {Main10, defaultLevel} on 4K and silently revert to 8-bit HEVCProfileMain.
                if (useCbr) addWithLevelFallback(true, primaryProfile, primaryLevel, use10BitEgl = true, useAbgr2101010 = true)
                addWithLevelFallback(false, primaryProfile, primaryLevel, use10BitEgl = true, useAbgr2101010 = true)
                if (primaryProfile != main10Profile) {
                    addWithLevelFallback(false, main10Profile, main10Level, use10BitEgl = true, useAbgr2101010 = true)
                }
                // Automatic COLOR_FormatSurface fallback with 10-bit RGBA1010102 EGL if OEM codec rejects ABGR2101010
                if (useCbr) addWithLevelFallback(true, primaryProfile, primaryLevel, use10BitEgl = true, useAbgr2101010 = false)
                addWithLevelFallback(false, primaryProfile, primaryLevel, use10BitEgl = true, useAbgr2101010 = false)
                if (primaryProfile != main10Profile) {
                    addWithLevelFallback(false, main10Profile, main10Level, use10BitEgl = true, useAbgr2101010 = false)
                }
            }
            // For 10-bit SDR sources on older devices without 10-bit surface support, try Main10 + standard Surface
            if (!inputIsHdr) {
                if (useCbr) addWithLevelFallback(true, main10Profile, main10Level, use10BitEgl = false, useAbgr2101010 = false)
                addWithLevelFallback(false, main10Profile, main10Level, use10BitEgl = false, useAbgr2101010 = false)
            }
        }.distinct()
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
        resolvedColor: ResolvedDirectColor,
        inputIsHdr: Boolean,
        forceSdrBt709Output: Boolean = false,
        highestAvcHighLevel: Int = -1,
        highestHevcMainLevel: Int = -1,
        highestHevc10Level: Int = -1,
        highestHevc10HdrLevel: Int = -1,
        vbrFallbackBitrateBps: Int = bitrateBps
    ): Triple<MediaCodec, Surface, Boolean> {
        fun buildFormat(
            withCbr: Boolean,
            profile: Int?,
            level: Int?,
            useAbgr2101010: Boolean = false
        ): MediaFormat = buildVideoEncoderFormat(
            videoMime = videoMime,
            width = width,
            height = height,
            bitrateBps = bitrateBps,
            vbrFallbackBitrateBps = vbrFallbackBitrateBps,
            fps = fps,
            useCbr = useCbr,
            withCbr = withCbr,
            profile = profile,
            level = level,
            wants10BitHevc = wants10BitHevc,
            inputIsHdr = inputIsHdr,
            sourceFormat = sourceFormat,
            useAbgr2101010ColorFormat = useAbgr2101010,
            resolvedColor = resolvedColor,
            forceSdrBt709Output = forceSdrBt709Output
        )

        fun openCodec(): MediaCodec = if (!preferredCodecName.isNullOrBlank()) {
            runCatching { MediaCodec.createByCodecName(preferredCodecName) }
                .getOrElse { MediaCodec.createEncoderByType(videoMime) }
        } else {
            MediaCodec.createEncoderByType(videoMime)
        }

        if (wants10BitHevc) {
            val inTransfer = resolvedColor.colorTransfer
                ?: DirectTranscodeMath.readIntOrNull(sourceFormat, MediaFormat.KEY_COLOR_TRANSFER)
            val primaryProfile = if (inTransfer == MediaFormat.COLOR_TRANSFER_ST2084) {
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
            } else {
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            }
            val attempts = buildTenBitEncoderAttempts(
                primaryProfile = primaryProfile,
                useCbr = useCbr,
                allow10BitSurface = allow10BitSurface,
                inputIsHdr = inputIsHdr,
                highestHevc10Level = highestHevc10Level,
                highestHevc10HdrLevel = highestHevc10HdrLevel
            )
            var lastErr: Throwable? = null
            for (attempt in attempts) {
                val codec = openCodec()
                try {
                    codec.configure(
                        buildFormat(
                            withCbr = attempt.withCbr,
                            profile = attempt.profile,
                            level = attempt.level,
                            useAbgr2101010 = attempt.useAbgr2101010
                        ),
                        null,
                        null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE
                    )
                    val surf = codec.createInputSurface()
                    return Triple(codec, surf, attempt.use10BitEgl)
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

        val sdrAttempts = buildList<Triple<Boolean, Int?, Int?>> {
            if (useCbr) {
                if (preferredProfileLevel != null) {
                    add(Triple(true, preferredProfileLevel.first, preferredProfileLevel.second))
                }
                add(Triple(true, null, null))
            }
            if (preferredProfileLevel != null) {
                add(Triple(false, preferredProfileLevel.first, preferredProfileLevel.second))
            }
            add(Triple(false, null, null))
        }

        var lastSdrErr: Throwable? = null
        for ((cbr, prof, lvl) in sdrAttempts) {
            val codec = openCodec()
            try {
                codec.configure(
                    buildFormat(withCbr = cbr, profile = prof, level = lvl),
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE
                )
                val surf = codec.createInputSurface()
                return Triple(codec, surf, false)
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
    ): Pair<Boolean, Long?> {
        var pfd: ParcelFileDescriptor? = null
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        return try {
            val (ext, fd) = openExtractor(context, sourceUri)
            extractor = ext
            pfd = fd
            val audioIdx = findTrackIndex(ext, "audio/")
            if (audioIdx < 0) return false to null

            val inFmt = ext.getTrackFormat(audioIdx)
            val inMime = inFmt.getString(MediaFormat.KEY_MIME) ?: return false to null
            var encSampleRate = if (inFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 48_000)
            } else 48_000
            var encChannels = if (inFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 6)
            } else 2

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
            if (cancelFlag.get() || !muxerStarted) {
                return false to null
            }
            muxerStarted = false
            outMux.stop()
            (outAudioFile.exists() && outAudioFile.length() > 0L) to sharedBaselineUs
        } catch (_: Throwable) {
            false to null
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

    internal fun fragmentShaderSourceForMode(shaderMode: ShaderColorMode): String = when (shaderMode) {
        ShaderColorMode.PASSTHROUGH -> CodecOutputSurface.FRAGMENT_SHADER_ES3
        ShaderColorMode.HDR_PQ_TO_SDR_BT2390 -> CodecOutputSurface.FRAGMENT_SHADER_ES3_HDR_PQ_BT2390
        ShaderColorMode.HDR_HLG_TO_SDR_BT2390 -> CodecOutputSurface.FRAGMENT_SHADER_ES3_HDR_HLG_BT2390
        ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709 -> CodecOutputSurface.FRAGMENT_SHADER_ES3_WIDE_GAMUT_BT2020_TO_BT709
    }

    /**
     * EGL14 window surface wrapping MediaCodec's input Surface for zero-copy GPU frame delivery.
     * Supports 8-bit ES 2.0 passthrough surfaces, 8-bit ES 3.0 RGBA8888 surfaces (for GLSL color
     * mapping), and 10-bit ES 3.0 RGBA1010102 (+ BT.2020 PQ/HLG) surfaces.
     */
    private class CodecInputSurface(
        private val surface: Surface,
        private val use10BitEgl: Boolean = false,
        private val requireEs3: Boolean = use10BitEgl,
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

                val needsEs3Context = use10BitEgl || requireEs3
                val config = chooseEglConfig(eglDisplay, use10BitEgl, needsEs3Context)
                val contextAttribs = intArrayOf(
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, if (needsEs3Context) 3 else 2,
                    EGL14.EGL_NONE
                )
                eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
                if (eglContext == EGL14.EGL_NO_CONTEXT) {
                    if (needsEs3Context && !use10BitEgl) {
                        throw Es3ShaderUnavailableException("Unable to create OpenGL ES 3.0 EGL context on 8-bit surface")
                    }
                    throw IllegalArgumentException("Unable to create EGL context")
                }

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
        ): EGLConfig {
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
                    return configs[0]!!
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
                return configs[0]!!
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
                    return configs[0]!!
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
                    return configs[0]!!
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
                return configs[0]!!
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
            return configs[0]!!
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
     * thread so SurfaceTexture.onFrameAvailable never deadlocks the transcode thread.
     */
    private class CodecOutputSurface(
        width: Int,
        height: Int,
        use10BitEgl: Boolean = false,
        shaderMode: ShaderColorMode = ShaderColorMode.PASSTHROUGH,
        bt2390Params: Bt2390UniformParams? = null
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

        private var program: Int = 0
        private var textureId: Int = 0
        private val mvpMatrixHandle: Int
        private val stMatrixHandle: Int
        private val positionHandle: Int
        private val textureHandle: Int

        private val surfaceTexture: SurfaceTexture
        val surface: Surface

        init {
            var createdTexId = 0
            var createdProgram = 0
            var createdSt: SurfaceTexture? = null
            var createdSurface: Surface? = null
            try {
                createdProgram = when (shaderMode) {
                    ShaderColorMode.PASSTHROUGH -> if (use10BitEgl) {
                        runCatching { createProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_ES3) }
                            .getOrElse { createProgram(VERTEX_SHADER, FRAGMENT_SHADER) }
                    } else {
                        createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
                    }
                    ShaderColorMode.HDR_PQ_TO_SDR_BT2390,
                    ShaderColorMode.HDR_HLG_TO_SDR_BT2390,
                    ShaderColorMode.WIDE_GAMUT_BT2020_SDR_TO_BT709 -> try {
                        createProgram(VERTEX_SHADER_ES3, fragmentShaderSourceForMode(shaderMode))
                    } catch (t: Throwable) {
                        throw Es3ShaderUnavailableException(
                            "Failed to compile OpenGL ES 3.0 color shader ($shaderMode): ${t.message.orEmpty()}",
                            t
                        )
                    }
                }
                program = createdProgram
                positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
                textureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
                mvpMatrixHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")
                stMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")

                // Upload BT.2390 EETF spline constants ONCE per job (stored on program object; 0 per-frame cost).
                if (bt2390Params != null &&
                    (shaderMode == ShaderColorMode.HDR_PQ_TO_SDR_BT2390 ||
                        shaderMode == ShaderColorMode.HDR_HLG_TO_SDR_BT2390)
                ) {
                    val bt2390Handle = GLES20.glGetUniformLocation(program, "uBt2390")
                    if (bt2390Handle >= 0) {
                        GLES20.glUseProgram(program)
                        GLES20.glUniform4f(
                            bt2390Handle,
                            bt2390Params.eMax,
                            bt2390Params.maxLum,
                            bt2390Params.ks,
                            bt2390Params.invOneMinusKs
                        )
                    }
                }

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

            private const val VERTEX_SHADER_ES3 = """#version 300 es
                uniform mat4 uMVPMatrix;
                uniform mat4 uSTMatrix;
                in vec4 aPosition;
                in vec4 aTextureCoord;
                out vec2 vTextureCoord;
                void main() {
                    gl_Position = uMVPMatrix * aPosition;
                    vTextureCoord = (uSTMatrix * aTextureCoord).xy;
                }
            """

            internal const val FRAGMENT_SHADER_ES3 = """#version 300 es
                #extension GL_OES_EGL_image_external_essl3 : require
                precision highp float;
                in vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                out vec4 fragColor;
                void main() {
                    fragColor = texture(sTexture, vTextureCoord);
                }
            """

            internal const val FRAGMENT_SHADER_ES3_HDR_PQ_BT2390 = """#version 300 es
                #extension GL_OES_EGL_image_external_essl3 : require
                precision highp float;
                in vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                uniform vec4 uBt2390;
                out vec4 fragColor;
                const mat3 BT2020_TO_BT709 = mat3(
                     1.6604910, -0.1245505, -0.0181508,
                    -0.5876411,  1.1328999, -0.1005789,
                    -0.0728499, -0.0083494,  1.1187297
                );
                vec3 pqToLinear(vec3 e) {
                    vec3 p = pow(max(e, vec3(1e-12)), vec3(0.0126833135));
                    vec3 num = max(p - 0.8359375, vec3(0.0));
                    vec3 den = max(18.8515625 - 18.6875 * p, vec3(1e-6));
                    vec3 lin = pow(max(num / den, vec3(1e-7)), vec3(6.277394636));
                    return mix(vec3(0.0), lin, step(vec3(1e-7), num));
                }
                float pqToLinear1(float e) {
                    float p = pow(max(e, 1e-12), 0.0126833135);
                    float num = max(p - 0.8359375, 0.0);
                    float den = max(18.8515625 - 18.6875 * p, 1e-6);
                    return num > 1e-7 ? pow(max(num / den, 1e-7), 6.277394636) : 0.0;
                }
                float linearToPq1(float y) {
                    float ym = pow(max(y, 1e-12), 0.1593017578);
                    float pq = pow((0.8359375 + 18.8515625 * ym) / (1.0 + 18.6875 * ym), 78.84375);
                    return y > 0.0 ? pq : 0.0;
                }
                vec3 gamutMapBt709(vec3 rgb) {
                    float luma = clamp(dot(rgb, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
                    float minC = min(rgb.r, min(rgb.g, rgb.b));
                    if (minC < 0.0) {
                        rgb = mix(vec3(luma), rgb, luma / max(luma - minC, 1e-6));
                    }
                    float maxC = max(rgb.r, max(rgb.g, rgb.b));
                    if (maxC > 1.0) {
                        rgb = mix(vec3(luma), rgb, (1.0 - luma) / max(maxC - luma, 1e-6));
                    }
                    return clamp(rgb, 0.0, 1.0);
                }
                vec3 bt1886InvEotf(vec3 lin) {
                    vec3 safe = clamp(lin, 0.0, 1.0);
                    return mix(vec3(0.0), pow(max(safe, vec3(1e-12)), vec3(1.0 / 2.2)), step(vec3(1e-12), safe));
                }
                void main() {
                    vec3 lin2020 = pqToLinear(clamp(texture(sTexture, vTextureCoord).rgb, 0.0, 1.0));
                    float peak = max(lin2020.r, max(lin2020.g, lin2020.b));
                    float e1 = clamp(linearToPq1(peak) / uBt2390.x, 0.0, 1.0);
                    float e2 = e1;
                    if (e1 >= uBt2390.z) {
                        float b = (e1 - uBt2390.z) * uBt2390.w;
                        float b2 = b * b;
                        float b3 = b2 * b;
                        e2 = (2.0 * b3 - 3.0 * b2 + 1.0) * uBt2390.z +
                             (b3 - 2.0 * b2 + b) * (1.0 - uBt2390.z) +
                             (-2.0 * b3 + 3.0 * b2) * uBt2390.y;
                    }
                    float mappedPeak = pqToLinear1(e2 * uBt2390.x);
                    float gain = peak > 1e-7 ? (mappedPeak / peak) * 49.26108374 : 0.0;
                    vec3 sdr709 = gamutMapBt709(BT2020_TO_BT709 * (lin2020 * gain));
                    fragColor = vec4(bt1886InvEotf(sdr709), 1.0);
                }
            """

            internal const val FRAGMENT_SHADER_ES3_HDR_HLG_BT2390 = """#version 300 es
                #extension GL_OES_EGL_image_external_essl3 : require
                precision highp float;
                in vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                uniform vec4 uBt2390;
                out vec4 fragColor;
                const mat3 BT2020_TO_BT709 = mat3(
                     1.6604910, -0.1245505, -0.0181508,
                    -0.5876411,  1.1328999, -0.1005789,
                    -0.0728499, -0.0083494,  1.1187297
                );
                vec3 hlgToLinear1000(vec3 e) {
                    vec3 lo = (e * e) / 3.0;
                    vec3 hi = (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0;
                    vec3 scene = mix(lo, hi, step(vec3(0.5), e));
                    float ys = dot(scene, vec3(0.2627, 0.6780, 0.0593));
                    float ootf = ys > 0.0 ? pow(max(ys, 1e-12), 0.2) : 0.0;
                    return scene * ootf;
                }
                float pqToLinear1(float e) {
                    float p = pow(max(e, 1e-12), 0.0126833135);
                    float num = max(p - 0.8359375, 0.0);
                    float den = max(18.8515625 - 18.6875 * p, 1e-6);
                    return num > 1e-7 ? pow(max(num / den, 1e-7), 6.277394636) : 0.0;
                }
                float linearToPq1(float y) {
                    float ym = pow(max(y, 1e-12), 0.1593017578);
                    float pq = pow((0.8359375 + 18.8515625 * ym) / (1.0 + 18.6875 * ym), 78.84375);
                    return y > 0.0 ? pq : 0.0;
                }
                vec3 gamutMapBt709(vec3 rgb) {
                    float luma = clamp(dot(rgb, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
                    float minC = min(rgb.r, min(rgb.g, rgb.b));
                    if (minC < 0.0) {
                        rgb = mix(vec3(luma), rgb, luma / max(luma - minC, 1e-6));
                    }
                    float maxC = max(rgb.r, max(rgb.g, rgb.b));
                    if (maxC > 1.0) {
                        rgb = mix(vec3(luma), rgb, (1.0 - luma) / max(maxC - luma, 1e-6));
                    }
                    return clamp(rgb, 0.0, 1.0);
                }
                vec3 bt1886InvEotf(vec3 lin) {
                    vec3 safe = clamp(lin, 0.0, 1.0);
                    return mix(vec3(0.0), pow(max(safe, vec3(1e-12)), vec3(1.0 / 2.2)), step(vec3(1e-12), safe));
                }
                void main() {
                    vec3 hlg = clamp(texture(sTexture, vTextureCoord).rgb, 0.0, 1.0);
                    vec3 lin2020 = hlgToLinear1000(hlg) * 0.1;
                    float peak = max(lin2020.r, max(lin2020.g, lin2020.b));
                    float e1 = clamp(linearToPq1(peak) / uBt2390.x, 0.0, 1.0);
                    float e2 = e1;
                    if (e1 >= uBt2390.z) {
                        float b = (e1 - uBt2390.z) * uBt2390.w;
                        float b2 = b * b;
                        float b3 = b2 * b;
                        e2 = (2.0 * b3 - 3.0 * b2 + 1.0) * uBt2390.z +
                             (b3 - 2.0 * b2 + b) * (1.0 - uBt2390.z) +
                             (-2.0 * b3 + 3.0 * b2) * uBt2390.y;
                    }
                    float mappedPeak = pqToLinear1(e2 * uBt2390.x);
                    float gain = peak > 1e-7 ? (mappedPeak / peak) * 49.26108374 : 0.0;
                    vec3 sdr709 = gamutMapBt709(BT2020_TO_BT709 * (lin2020 * gain));
                    fragColor = vec4(bt1886InvEotf(sdr709), 1.0);
                }
            """

            internal const val FRAGMENT_SHADER_ES3_WIDE_GAMUT_BT2020_TO_BT709 = """#version 300 es
                #extension GL_OES_EGL_image_external_essl3 : require
                precision highp float;
                in vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                out vec4 fragColor;
                const mat3 BT2020_TO_BT709 = mat3(
                     1.6604910, -0.1245505, -0.0181508,
                    -0.5876411,  1.1328999, -0.1005789,
                    -0.0728499, -0.0083494,  1.1187297
                );
                vec3 bt709Eotf(vec3 v) {
                    vec3 safe = clamp(v, 0.0, 1.0);
                    vec3 lo = safe / 4.5;
                    vec3 hi = pow(max((safe + 0.0992968268) / 1.0992968268, vec3(0.0001)), vec3(2.2222222222));
                    return mix(lo, hi, step(vec3(0.0812428583), safe));
                }
                vec3 gamutMapBt709(vec3 rgb) {
                    float luma = clamp(dot(rgb, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
                    float minC = min(rgb.r, min(rgb.g, rgb.b));
                    if (minC < 0.0) {
                        rgb = mix(vec3(luma), rgb, luma / max(luma - minC, 1e-6));
                    }
                    float maxC = max(rgb.r, max(rgb.g, rgb.b));
                    if (maxC > 1.0) {
                        rgb = mix(vec3(luma), rgb, (1.0 - luma) / max(maxC - luma, 1e-6));
                    }
                    return clamp(rgb, 0.0, 1.0);
                }
                vec3 bt709Oetf(vec3 lin) {
                    vec3 safe = clamp(lin, 0.0, 1.0);
                    vec3 lo = 4.5 * safe;
                    vec3 hi = 1.0992968268 * pow(max(safe, vec3(0.0180539685)), vec3(0.45)) - 0.0992968268;
                    return mix(lo, hi, step(vec3(0.0180539685), safe));
                }
                void main() {
                    vec3 sdr2020 = clamp(texture(sTexture, vTextureCoord).rgb, 0.0, 1.0);
                    vec3 lin709 = gamutMapBt709(BT2020_TO_BT709 * bt709Eotf(sdr2020));
                    fragColor = vec4(bt709Oetf(lin709), 1.0);
                }
            """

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
                    runCatching { GLES20.glDeleteShader(vs) }
                    throw t
                }
                val program = GLES20.glCreateProgram()
                GLES20.glAttachShader(program, vs)
                GLES20.glAttachShader(program, fs)
                GLES20.glLinkProgram(program)
                runCatching { GLES20.glDeleteShader(vs) }
                runCatching { GLES20.glDeleteShader(fs) }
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
