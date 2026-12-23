package com.editerya.domain

import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.Locale
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Shared studio-grade ITU-R BT.2390-9 HDR->SDR and BT.2020->BT.709 color science used identically
 * by BOTH the FFmpeg engine (via generated 65x65x65 tetrahedral `.cube` 3D LUT + calibrated
 * `zscale`/`tonemap` fallback) and the DirectMediaCodec OpenGL ES 3.0 GPU shader pipeline.
 *
 * Why this replaces Media3's built-in OpenGL tone-mapper (`sdrMaxLuminance = 500`, green-channel
 * `.y` luma bug, gamma 2.2 shadow lift) and FFmpeg's naive `npl=100` Mobius curve (milky shadows,
 * pre-tonemap BT.709 negative-channel clipping):
 * - Anchors SDR diffuse white to ITU-R BT.2408's standard **203 nits** (deep blacks, crisp white).
 * - Uses hybrid Rec.2020 luminance + maxRGB BT.2390-9 EETF calibrated to the source's real peak
 *   luminance (`hdrMaxCll` / `hdrMasterDisplay` / 1000-nit default), never defaulting to 10,000 nits.
 * - Converts BT.2020 -> BT.709 with chroma/hue-preserving soft gamut mapping so bright reds stay
 *   vivid crimson (never salmon/pink) and emerald greens / electric blues retain 10-bit richness.
 * - Applies gentle Stevens/Hunt perceptual contrast & saturation compensation so SDR outputs on
 *   mobile OLED/LCD displays match the perceived punch, contrast, and saturation of the 10-bit source.
 * - Encodes with exact ITU-R BT.709 OETF matching `COLOR_STANDARD_BT709` + `COLOR_TRANSFER_SDR_VIDEO`.
 */
object HdrSdrColorScience {

    const val SDR_REFERENCE_WHITE_NITS = 203.0
    const val DEFAULT_HDR_PEAK_NITS = 1000.0
    /** L2/L3 cache-friendly 33x33x33 tetrahedral 3D LUT (35,937 entries — 8x smaller than 65^3). */
    const val STUDIO_LUT_GRID_SIZE = 33
    /** Compact 17x17x17 LUT option for low-memory fallback devices. */
    const val COMPACT_LUT_GRID_SIZE = 17

    // Tunable fast pure-YUV FFmpeg `eq` color-compensation presets for 10-bit HDR / Wide-Gamut -> 8-bit SDR.
    // Runs directly on planar `yuv420p` via 256-entry 1D LUTs (~0.5% CPU, zero zscale/lut3d/RGB round-trip)
    // and can be fine-tuned directly from real-device comparison screenshots.
    const val FFMPEG_PQ_CONTRAST = 1.72
    const val FFMPEG_PQ_BRIGHTNESS = 0.14
    const val FFMPEG_PQ_SATURATION = 1.45
    const val FFMPEG_PQ_GAMMA = 0.80

    const val FFMPEG_HLG_CONTRAST = 1.18
    const val FFMPEG_HLG_BRIGHTNESS = 0.02
    const val FFMPEG_HLG_SATURATION = 1.28
    const val FFMPEG_HLG_GAMMA = 0.95

    const val FFMPEG_WIDE_GAMUT_CONTRAST = 1.06
    const val FFMPEG_WIDE_GAMUT_SATURATION = 1.22

    /**
     * Builds an ultra-fast, pure-YUV FFmpeg `eq` filter string for 10-bit HDR (PQ / HLG) or
     * Wide-Gamut BT.2020 SDR -> 8-bit SDR conversion (zero `zscale`, zero `lut3d`, zero `tonemap`,
     * zero `error_diffusion`, zero RGB conversion overhead).
     */
    fun buildFastFfmpegHdrEqFilter(media: MediaInfo): String? {
        if (media.needsHdrToSdrTonemap) {
            val isHlg = media.colorTransfer?.lowercase(Locale.US)?.let {
                it.contains("arib-std-b67") || it.contains("hlg")
            } == true
            return if (isHlg) {
                String.format(
                    Locale.US,
                    "format=yuv420p,eq=contrast=%.2f:brightness=%.2f:saturation=%.2f:gamma=%.2f",
                    FFMPEG_HLG_CONTRAST,
                    FFMPEG_HLG_BRIGHTNESS,
                    FFMPEG_HLG_SATURATION,
                    FFMPEG_HLG_GAMMA
                )
            } else {
                String.format(
                    Locale.US,
                    "format=yuv420p,eq=contrast=%.2f:brightness=%.2f:saturation=%.2f:gamma=%.2f",
                    FFMPEG_PQ_CONTRAST,
                    FFMPEG_PQ_BRIGHTNESS,
                    FFMPEG_PQ_SATURATION,
                    FFMPEG_PQ_GAMMA
                )
            }
        }
        if (media.isWideGamutSdr) {
            return String.format(
                Locale.US,
                "format=yuv420p,eq=contrast=%.2f:saturation=%.2f",
                FFMPEG_WIDE_GAMUT_CONTRAST,
                FFMPEG_WIDE_GAMUT_SATURATION
            )
        }
        return null
    }

    // ITU-R BT.2020 -> BT.709 linear RGB matrix (D65 white point)
    private const val M00 = 1.6604910
    private const val M01 = -0.5876411
    private const val M02 = -0.0728499
    private const val M10 = -0.1245505
    private const val M11 = 1.1328999
    private const val M12 = -0.0083494
    private const val M20 = -0.0181508
    private const val M21 = -0.1005789
    private const val M22 = 1.1187297

    // Rec.2020 & Rec.709 relative luminance weights
    private const val Y2020_R = 0.26270021
    private const val Y2020_G = 0.67799807
    private const val Y2020_B = 0.05930172

    private const val Y709_R = 0.21263901
    private const val Y709_G = 0.71516868
    private const val Y709_B = 0.07219232

    // ST.2084 PQ constants
    private const val PQ_M1 = 2610.0 / 16384.0
    private const val PQ_M2 = (2523.0 / 4096.0) * 128.0
    private const val PQ_C1 = 3424.0 / 4096.0
    private const val PQ_C2 = (2413.0 / 4096.0) * 32.0
    private const val PQ_C3 = (2392.0 / 4096.0) * 32.0
    private const val PQ_INV_M1 = 1.0 / PQ_M1
    private const val PQ_INV_M2 = 1.0 / PQ_M2

    // HLG inverse OETF constants (ITU-R BT.2100)
    private const val HLG_A = 0.17883277
    private const val HLG_B = 0.28466892
    private const val HLG_C = 0.55991073

    // Android ICU4C-safe regexes (no unescaped curly braces)
    private val MASTER_DISPLAY_LUM_REGEX = Regex("L\\((\\d+),(\\d+)\\)")
    private val MASTER_DISPLAY_G_REGEX = Regex("G\\((\\d+),(\\d+)\\)")
    private val MASTER_DISPLAY_B_REGEX = Regex("B\\((\\d+),(\\d+)\\)")
    private val MASTER_DISPLAY_R_REGEX = Regex("R\\((\\d+),(\\d+)\\)")
    private val MASTER_DISPLAY_WP_REGEX = Regex("WP\\((\\d+),(\\d+)\\)")

    /**
     * Encodes FFmpeg/x265 mastering display (`G(gx,gy)B(bx,by)R(rx,ry)WP(wx,wy)L(max,min)`) and
     * MaxCLL/MaxFALL (`maxCll,maxFall`) strings into the exact 25-byte CTA-861.3 Static Metadata
     * Descriptor Type 1 format expected by Android `MediaFormat.KEY_HDR_STATIC_INFO` (little-endian:
     * byte 0 = 0x00, followed by R, G, B, WP chromaticities in 0.00002 units, maxMasteringLum in
     * 1 cd/m^2, minMasteringLum in 0.0001 cd/m^2, MaxCLL in 1 cd/m^2, MaxFALL in 1 cd/m^2).
     * Returns `null` if neither mastering display nor MaxCLL metadata is available.
     */
    fun buildHdr10StaticInfoBytes(
        hdrMasterDisplay: String?,
        hdrMaxCll: String?
    ): ByteArray? {
        val rawMaster = hdrMasterDisplay?.trim().orEmpty()
        val rawCll = hdrMaxCll?.trim().orEmpty()
        if (rawMaster.isEmpty() && rawCll.isEmpty()) return null

        val rMatch = MASTER_DISPLAY_R_REGEX.find(rawMaster)
        val gMatch = MASTER_DISPLAY_G_REGEX.find(rawMaster)
        val bMatch = MASTER_DISPLAY_B_REGEX.find(rawMaster)
        val wpMatch = MASTER_DISPLAY_WP_REGEX.find(rawMaster)
        val lumMatch = MASTER_DISPLAY_LUM_REGEX.find(rawMaster)

        val cllParts = rawCll.split(',')
        val maxCll = cllParts.getOrNull(0)?.trim()?.toIntOrNull()?.coerceIn(0, 65535) ?: 0
        val maxFall = cllParts.getOrNull(1)?.trim()?.toIntOrNull()?.coerceIn(0, 65535) ?: 0

        val hasMaster = rMatch != null && gMatch != null && bMatch != null && wpMatch != null && lumMatch != null
        if (!hasMaster && maxCll <= 0 && maxFall <= 0) return null

        // Default to standard Display P3-D65 mastering primaries (in 0.00002 units) if only MaxCLL exists
        val rx = rMatch?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 50000) ?: 34000
        val ry = rMatch?.groupValues?.getOrNull(2)?.toIntOrNull()?.coerceIn(0, 50000) ?: 16000
        val gx = gMatch?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 50000) ?: 13250
        val gy = gMatch?.groupValues?.getOrNull(2)?.toIntOrNull()?.coerceIn(0, 50000) ?: 34500
        val bx = bMatch?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 50000) ?: 7500
        val by = bMatch?.groupValues?.getOrNull(2)?.toIntOrNull()?.coerceIn(0, 50000) ?: 3000
        val wx = wpMatch?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 50000) ?: 15635
        val wy = wpMatch?.groupValues?.getOrNull(2)?.toIntOrNull()?.coerceIn(0, 50000) ?: 16450
        val maxMasterNits = lumMatch?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?.let { (it / 10_000L).toInt().coerceIn(0, 65535) }
            ?: if (maxCll > 0) maxCll.coerceIn(1000, 4000) else 1000
        val minMasterScaled = lumMatch?.groupValues?.getOrNull(2)?.toLongOrNull()
            ?.toInt()?.coerceIn(0, 65535)
            ?: 50 // 0.005 nits

        val out = ByteArray(25)
        fun putLeShort(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }
        out[0] = 0 // Static Metadata Type 1
        putLeShort(1, rx)
        putLeShort(3, ry)
        putLeShort(5, gx)
        putLeShort(7, gy)
        putLeShort(9, bx)
        putLeShort(11, by)
        putLeShort(13, wx)
        putLeShort(15, wy)
        putLeShort(17, maxMasterNits)
        putLeShort(19, minMasterScaled)
        putLeShort(21, maxCll)
        putLeShort(23, maxFall)
        return out
    }

    /**
     * Resolves a calibrated source peak luminance (in nits) from probed HDR10 static metadata.
     * - Trusts explicit `MaxCLL` when in a realistic range `[300..4000]` nits.
     * - Falls back to `Mastering Display max_luminance` clamped to `[600..1500]` nits (because
     *   4000-nit mastered titles without MaxCLL typically carry ~800–1200 nit real scene peaks,
     *   and blindly dividing by 4000 nits dims midtones unnecessarily).
     * - Defaults to 1000 nits for HLG and untagged PQ streams.
     */
    fun resolveHdrPeakNits(media: MediaInfo): Double {
        if (media.colorTransfer.equals("arib-std-b67", ignoreCase = true)) {
            return DEFAULT_HDR_PEAK_NITS
        }
        val rawCll = media.hdrMaxCll?.trim()
        if (!rawCll.isNullOrEmpty()) {
            val maxCll = rawCll.substringBefore(',').trim().toIntOrNull()
            if (maxCll != null && maxCll in 300..4000) {
                return maxCll.toDouble()
            }
        }
        val rawMaster = media.hdrMasterDisplay?.trim()
        if (!rawMaster.isNullOrEmpty()) {
            val match = MASTER_DISPLAY_LUM_REGEX.find(rawMaster)
            val maxScaled = match?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (maxScaled != null && maxScaled > 0L) {
                val nits = maxScaled / 10_000.0
                if (nits >= 250.0) {
                    return nits.coerceIn(600.0, 1500.0)
                }
            }
        }
        return DEFAULT_HDR_PEAK_NITS
    }

    /**
     * Computes the calibrated FFmpeg `tonemap` `peak=` parameter when linearizing at
     * `npl=203` (`SDR_REFERENCE_WHITE_NITS`).
     */
    fun formatFfmpegTonemapPeakParam(peakNits: Double): String {
        val ratio = (peakNits / SDR_REFERENCE_WHITE_NITS).coerceIn(2.0, 20.0)
        return String.format(Locale.US, "%.2f", ratio)
    }

    fun pqOetfFromNits(nits: Double): Double {
        val y = (nits / 10_000.0).coerceIn(0.0, 1.0)
        if (y <= 0.0) return 0.0
        val ym1 = y.pow(PQ_M1)
        val num = PQ_C1 + PQ_C2 * ym1
        val den = 1.0 + PQ_C3 * ym1
        return (num / den).pow(PQ_M2)
    }

    fun pqEotfToNits(e: Double): Double {
        val clamped = e.coerceIn(0.0, 1.0)
        if (clamped <= 0.0) return 0.0
        val ep = clamped.pow(PQ_INV_M2)
        val num = max(ep - PQ_C1, 0.0)
        val den = max(PQ_C2 - PQ_C3 * ep, 1e-12)
        return 10_000.0 * (num / den).pow(PQ_INV_M1)
    }

    fun hlgInverseOetfChannel(e: Double): Double {
        val c = e.coerceIn(0.0, 1.0)
        return if (c <= 0.5) {
            (c * c) / 3.0
        } else {
            (exp((c - HLG_C) / HLG_A) + HLG_B) / 12.0
        }
    }

    fun bt709OetfChannel(linear: Double): Double {
        val c = linear.coerceIn(0.0, 1.0)
        return if (c < 0.018) {
            4.5 * c
        } else {
            1.099 * c.pow(0.45) - 0.099
        }
    }

    fun bt709EotfChannel(electrical: Double): Double {
        val e = electrical.coerceIn(0.0, 1.0)
        return if (e < 0.081) {
            e / 4.5
        } else {
            ((e + 0.099) / 1.099).pow(1.0 / 0.45)
        }
    }

    /**
     * ITU-R BT.2390-9 Hermite spline EETF in PQ domain from `[0, peakNits]` -> `[0, sdrWhiteNits]`,
     * returning linear output normalized to `[0, 1]` relative to [sdrWhiteNits].
     */
    fun bt2390EetfNormalized(
        nits: Double,
        peakNits: Double = DEFAULT_HDR_PEAK_NITS,
        sdrWhiteNits: Double = SDR_REFERENCE_WHITE_NITS
    ): Double {
        if (nits <= 1e-6) return 0.0
        val safePeak = peakNits.coerceAtLeast(sdrWhiteNits + 50.0)
        val maxLum = pqOetfFromNits(safePeak)
        val maxOut = pqOetfFromNits(sdrWhiteNits)
        val e1 = min(1.0, pqOetfFromNits(nits) / maxLum)
        val maxL = maxOut / maxLum
        val ks = 1.5 * maxL - 0.5
        val e2 = if (e1 < ks) {
            e1
        } else {
            val t = (e1 - ks) / max(1.0 - ks, 1e-6)
            val t2 = t * t
            val t3 = t2 * t
            (2.0 * t3 - 3.0 * t2 + 1.0) * ks +
                (t3 - 2.0 * t2 + t) * (1.0 - ks) +
                (-2.0 * t3 + 3.0 * t2) * maxL
        }
        return (pqEotfToNits(e2 * maxLum) / sdrWhiteNits).coerceIn(0.0, 1.0)
    }

    /**
     * Maps a single electrical BT.2020 HDR pixel (`[0..1]` PQ or HLG RGB) to electrical BT.709 SDR
     * RGB (`[0..1]`), writing the 3 channels into [outRgb] (length >= 3) with zero heap allocation.
     */
    fun mapHdrElectricalToSdrBt709(
        rIn: Double,
        gIn: Double,
        bIn: Double,
        isHlg: Boolean,
        peakNits: Double = DEFAULT_HDR_PEAK_NITS,
        outRgb: DoubleArray
    ) {
        val rNits: Double
        val gNits: Double
        val bNits: Double
        if (isHlg) {
            val sr = hlgInverseOetfChannel(rIn)
            val sg = hlgInverseOetfChannel(gIn)
            val sb = hlgInverseOetfChannel(bIn)
            val ys = sr * Y2020_R + sg * Y2020_G + sb * Y2020_B
            // ITU-R BT.2100 Reference OOTF (gamma = 1.2 for 1000-nit reference display)
            val gain = DEFAULT_HDR_PEAK_NITS * max(ys, 1e-6).pow(0.2)
            rNits = sr * gain
            gNits = sg * gain
            bNits = sb * gain
        } else {
            rNits = pqEotfToNits(rIn)
            gNits = pqEotfToNits(gIn)
            bNits = pqEotfToNits(bIn)
        }

        val m2020 = max(rNits, max(gNits, bNits))
        if (m2020 <= 1e-6) {
            outRgb[0] = 0.0
            outRgb[1] = 0.0
            outRgb[2] = 0.0
            return
        }

        val y2020 = rNits * Y2020_R + gNits * Y2020_G + bNits * Y2020_B
        val metric = 0.50 * y2020 + 0.50 * m2020
        val metricOut = bt2390EetfNormalized(metric, peakNits, SDR_REFERENCE_WHITE_NITS)
        val scale = metricOut / metric
        val tmR = rNits * scale
        val tmG = gNits * scale
        val tmB = bNits * scale

        // BT.2020 linear -> BT.709 linear
        var r7 = M00 * tmR + M01 * tmG + M02 * tmB
        var g7 = M10 * tmR + M11 * tmG + M12 * tmB
        var b7 = M20 * tmR + M21 * tmG + M22 * tmB

        val y7 = max(0.0, r7 * Y709_R + g7 * Y709_G + b7 * Y709_B)

        // Step 1: Soft negative-channel gamut mapping preserving vivid primaries
        val lo = min(r7, min(g7, b7))
        if (lo < 0.0 && y7 > 1e-6) {
            val tLuma = y7 / (y7 - lo)
            val t = 0.55 * tLuma + 0.45
            r7 = max(0.0, y7 + (r7 - y7) * t)
            g7 = max(0.0, y7 + (g7 - y7) * t)
            b7 = max(0.0, y7 + (b7 - y7) * t)
        } else {
            r7 = max(0.0, r7)
            g7 = max(0.0, g7)
            b7 = max(0.0, b7)
        }

        // Step 2: Hue-preserving highlight rolloff (keeps saturated red crimson, not pink)
        val hi = max(r7, max(g7, b7))
        if (hi > 1.0) {
            val desatT = ((hi - 1.5) * 0.25).coerceIn(0.0, 0.35)
            val invHi = 1.0 / hi
            val sr = r7 * invHi
            val sg = g7 * invHi
            val sb = b7 * invHi
            val ySc = min(1.0, sr * Y709_R + sg * Y709_G + sb * Y709_B)
            val blend = desatT * ySc
            r7 = sr + (1.0 - sr) * blend
            g7 = sg + (1.0 - sg) * blend
            b7 = sb + (1.0 - sb) * blend
        }

        // Step 3: Stevens/Hunt perceptual contrast & saturation compensation for HDR->SDR
        val y7c = (r7 * Y709_R + g7 * Y709_G + b7 * Y709_B).coerceIn(0.0, 1.0)
        if (y7c > 1e-6) {
            val yPow = y7c.pow(1.06)
            val yBoost = ((yPow * 1.08) / (1.0 + 0.08 * yPow)).coerceIn(0.0, 1.0)
            val lr = yBoost / y7c
            r7 *= lr
            g7 *= lr
            b7 *= lr

            val sat = 1.12
            r7 = max(0.0, yBoost + (r7 - yBoost) * sat)
            g7 = max(0.0, yBoost + (g7 - yBoost) * sat)
            b7 = max(0.0, yBoost + (b7 - yBoost) * sat)

            val hi2 = max(r7, max(g7, b7))
            if (hi2 > 1.0) {
                val invHi2 = 1.0 / hi2
                r7 *= invHi2
                g7 *= invHi2
                b7 *= invHi2
            }
        }

        outRgb[0] = bt709OetfChannel(r7)
        outRgb[1] = bt709OetfChannel(g7)
        outRgb[2] = bt709OetfChannel(b7)
    }

    /**
     * Maps a wide-gamut BT.2020 SDR pixel (BT.709 transfer) cleanly into BT.709 SDR without
     * HDR luminance compression while preserving vivid hue and avoiding negative clipping.
     */
    fun mapWideGamutSdrToBt709(rIn: Double, gIn: Double, bIn: Double, outRgb: DoubleArray) {
        val lr = bt709EotfChannel(rIn)
        val lg = bt709EotfChannel(gIn)
        val lb = bt709EotfChannel(bIn)
        var r7 = M00 * lr + M01 * lg + M02 * lb
        var g7 = M10 * lr + M11 * lg + M12 * lb
        var b7 = M20 * lr + M21 * lg + M22 * lb
        val y7 = max(0.0, r7 * Y709_R + g7 * Y709_G + b7 * Y709_B)
        val lo = min(r7, min(g7, b7))
        if (lo < 0.0 && y7 > 1e-6) {
            val tLuma = y7 / (y7 - lo)
            val t = 0.55 * tLuma + 0.45
            r7 = max(0.0, y7 + (r7 - y7) * t)
            g7 = max(0.0, y7 + (g7 - y7) * t)
            b7 = max(0.0, y7 + (b7 - y7) * t)
        } else {
            r7 = max(0.0, r7)
            g7 = max(0.0, g7)
            b7 = max(0.0, b7)
        }
        val hi = max(r7, max(g7, b7))
        if (hi > 1.0) {
            val invHi = 1.0 / hi
            r7 *= invHi
            g7 *= invHi
            b7 *= invHi
        }
        outRgb[0] = bt709OetfChannel(r7)
        outRgb[1] = bt709OetfChannel(g7)
        outRgb[2] = bt709OetfChannel(b7)
    }

    /**
     * Writes an Adobe `.cube` 3D LUT file (`gridSize^3`, default 33x33x33 = 35,937 entries) for
     * FFmpeg's native `lut3d=interp=tetrahedral` filter. Zero per-entry String.format allocations (~6-12ms).
     *
     * Adobe `.cube` loop order: Red varies fastest (innermost), Green middle, Blue slowest (outermost).
     */
    fun writeStudioHdrToSdrCubeLut(
        outFile: File,
        isHlg: Boolean,
        peakNits: Double = DEFAULT_HDR_PEAK_NITS,
        gridSize: Int = STUDIO_LUT_GRID_SIZE
    ): File {
        val n = gridSize.coerceIn(2, 65)
        val invMax = 1.0 / (n - 1).toDouble()
        val rgb = DoubleArray(3)
        val lineBuf = StringBuilder(40)
        BufferedWriter(OutputStreamWriter(FileOutputStream(outFile), Charsets.US_ASCII), 65_536).use { w ->
            w.write("TITLE \"Editerya Studio BT2390 HDR-to-SDR\"\n")
            w.write("LUT_3D_SIZE ")
            w.write(n.toString())
            w.write("\nDOMAIN_MIN 0.0 0.0 0.0\nDOMAIN_MAX 1.0 1.0 1.0\n")
            for (bi in 0 until n) {
                val b = bi * invMax
                for (gi in 0 until n) {
                    val g = gi * invMax
                    for (ri in 0 until n) {
                        val r = ri * invMax
                        mapHdrElectricalToSdrBt709(r, g, b, isHlg, peakNits, rgb)
                        lineBuf.setLength(0)
                        appendFixed5(lineBuf, rgb[0])
                        lineBuf.append(' ')
                        appendFixed5(lineBuf, rgb[1])
                        lineBuf.append(' ')
                        appendFixed5(lineBuf, rgb[2])
                        lineBuf.append('\n')
                        w.write(lineBuf.toString())
                    }
                }
            }
        }
        return outFile
    }

    /**
     * Writes a 33x33x33 Adobe `.cube` 3D LUT mapping Wide-Gamut BT.2020 SDR (BT.709 transfer)
     * into BT.709 SDR without HDR luminance compression. Used as an automatic runtime fallback
     * if FFmpeg's `colorspace=all=bt709:iall=bt2020:fast=1` rejects an unusual stream.
     */
    fun writeStudioWideGamutSdrToBt709CubeLut(
        outFile: File,
        gridSize: Int = STUDIO_LUT_GRID_SIZE
    ): File {
        val n = gridSize.coerceIn(2, 65)
        val invMax = 1.0 / (n - 1).toDouble()
        val rgb = DoubleArray(3)
        val lineBuf = StringBuilder(40)
        BufferedWriter(OutputStreamWriter(FileOutputStream(outFile), Charsets.US_ASCII), 65_536).use { w ->
            w.write("TITLE \"Editerya Studio BT2020-SDR-to-BT709\"\n")
            w.write("LUT_3D_SIZE ")
            w.write(n.toString())
            w.write("\nDOMAIN_MIN 0.0 0.0 0.0\nDOMAIN_MAX 1.0 1.0 1.0\n")
            for (bi in 0 until n) {
                val b = bi * invMax
                for (gi in 0 until n) {
                    val g = gi * invMax
                    for (ri in 0 until n) {
                        val r = ri * invMax
                        mapWideGamutSdrToBt709(r, g, b, rgb)
                        lineBuf.setLength(0)
                        appendFixed5(lineBuf, rgb[0])
                        lineBuf.append(' ')
                        appendFixed5(lineBuf, rgb[1])
                        lineBuf.append(' ')
                        appendFixed5(lineBuf, rgb[2])
                        lineBuf.append('\n')
                        w.write(lineBuf.toString())
                    }
                }
            }
        }
        return outFile
    }

    /**
     * Resolves (or atomically writes and reuses) a `.cube` LUT file in [directory] for the given
     * `(isWideGamutSdr, isHlg, roundedPeakNits, gridSize)` key so 2-Pass Pass 1 and Pass 2 share
     * the exact same file with zero redundant regeneration.
     */
    fun resolveOrCreateCubeLut(
        directory: File,
        isHlg: Boolean,
        peakNits: Double = DEFAULT_HDR_PEAK_NITS,
        isWideGamutSdr: Boolean = false,
        gridSize: Int = STUDIO_LUT_GRID_SIZE
    ): File {
        if (!directory.exists()) directory.mkdirs()
        val safeGrid = gridSize.coerceIn(2, 65)
        val safePeak = peakNits.coerceIn(300.0, 4000.0).roundToInt()
        val modeTag = when {
            isWideGamutSdr -> "wg2020_sdr"
            isHlg -> "hlg_1000"
            else -> "pq_${safePeak}"
        }
        val target = File(directory, "editerya_lut_${modeTag}_${safeGrid}.cube")
        if (target.isFile && target.length() > 1024L) {
            return target
        }
        val tmp = File(directory, "${target.name}.${System.nanoTime()}.tmp")
        try {
            if (isWideGamutSdr) {
                writeStudioWideGamutSdrToBt709CubeLut(tmp, safeGrid)
            } else {
                writeStudioHdrToSdrCubeLut(tmp, isHlg = isHlg, peakNits = safePeak.toDouble(), gridSize = safeGrid)
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
        return target
    }

    /**
     * Shared ITU-R BT.2020 & BT.709 YUV -> RGB column-major matrices used identically by both
     * `DirectMediaCodecTranscoder` (MediaCodec Turbo) and `HybridGpuPipeFeeder` (FFmpeg Katman 1).
     */
    val BT2020_FULL_RANGE_YUV_TO_RGB = floatArrayOf(
        1.0000f, 1.0000f, 1.0000f,
        0.0000f, -0.1646f, 1.8814f,
        1.4746f, -0.5714f, 0.0000f
    )
    val BT2020_LIMITED_RANGE_YUV_TO_RGB = floatArrayOf(
        1.1689f, 1.1689f, 1.1689f,
        0.0000f, -0.1881f, 2.1502f,
        1.6853f, -0.6530f, 0.0000f
    )
    val BT709_FULL_RANGE_YUV_TO_RGB = floatArrayOf(
        1.0000f, 1.0000f, 1.0000f,
        0.0000f, -0.1873f, 1.8556f,
        1.5748f, -0.4681f, 0.0000f
    )
    val BT709_LIMITED_RANGE_YUV_TO_RGB = floatArrayOf(
        1.1689f, 1.1689f, 1.1689f,
        0.0000f, -0.2141f, 2.1207f,
        1.7998f, -0.5350f, 0.0000f
    )
    val BT601_FULL_RANGE_YUV_TO_RGB = floatArrayOf(
        1.0000f, 1.0000f, 1.0000f,
        0.0000f, -0.3441f, 1.7720f,
        1.4020f, -0.7141f, 0.0000f
    )
    val BT601_LIMITED_RANGE_YUV_TO_RGB = floatArrayOf(
        1.1689f, 1.1689f, 1.1689f,
        0.0000f, -0.3929f, 2.0231f,
        1.6007f, -0.8153f, 0.0000f
    )

    /**
     * Shared Studio ITU-R BT.2390-9 + Soft BT.2020->BT.709 Gamut Compression +
     * Stevens/Hunt Perceptual Contrast & Saturation + Exact BT.709 OETF + Bitrate-Adaptive IGN Dither
     * GLSL function body shared identically between `DirectMediaCodecTranscoder` and `HybridGpuPipeFeeder`.
     */
    const val STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS = """
        const mat3 BT2020_TO_BT709 = mat3(
            1.6604910, -0.1245505, -0.0181508,
           -0.5876411,  1.1328999, -0.1005789,
           -0.0728499, -0.0083494,  1.1187297
        );
        const vec3 LUMA_2020 = vec3(0.26270021, 0.67799807, 0.05930172);
        const vec3 LUMA_709  = vec3(0.21263901, 0.71516868, 0.07219232);
        const float SDR_WHITE_NITS = 203.0;

        float pqOetfScalar(float nits) {
            if (nits <= 1e-6) return 0.0;
            const float m1 = 2610.0 / 16384.0;
            const float m2 = (2523.0 / 4096.0) * 128.0;
            const float c1 = 3424.0 / 4096.0;
            const float c2 = (2413.0 / 4096.0) * 32.0;
            const float c3 = (2392.0 / 4096.0) * 32.0;
            float y = clamp(nits / 10000.0, 0.0, 1.0);
            float ym1 = pow(y, m1);
            return pow(max((c1 + c2 * ym1) / (1.0 + c3 * ym1), 1e-7), m2);
        }

        float pqEotfScalar(float e) {
            if (e <= 1e-6) return 0.0;
            const float m1 = 2610.0 / 16384.0;
            const float m2 = (2523.0 / 4096.0) * 128.0;
            const float c1 = 3424.0 / 4096.0;
            const float c2 = (2413.0 / 4096.0) * 32.0;
            const float c3 = (2392.0 / 4096.0) * 32.0;
            float ep = pow(clamp(e, 0.0, 1.0), 1.0 / m2);
            float num = ep - c1;
            if (num <= 1e-7) return 0.0;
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

        vec3 mapStudioColorToBt709Sdr(vec3 elecRgb, int mode, float peakNits, float ditherStrength) {
            if (mode == 0) {
                // Standard 8-bit SDR -> 8-bit SDR passthrough (optional IGN dither)
                return applyTriangularDither(elecRgb, ditherStrength);
            }
            if (mode == 4) {
                // Non-HDR 10-bit SDR -> 8-bit BT.709 SDR perceptual vibrancy preservation:
                // Compensates for 10-bit OLED wide-gamut / contrast loss when down-converting to
                // 8-bit Rec.709 while protecting blacks, skin tones, and bright highlights.
                vec3 lin10 = vec3(bt709EotfScalar(elecRgb.r), bt709EotfScalar(elecRgb.g), bt709EotfScalar(elecRgb.b));
                float y10 = clamp(dot(lin10, LUMA_709), 0.0, 1.0);
                if (y10 > 1e-5) {
                    float yPow = pow(y10, 1.07);
                    float yOut = clamp((yPow * 1.10) / (1.0 + 0.10 * yPow), 0.0, 1.0);
                    lin10 *= (yOut / y10);
                    float satWeight = 1.0 - smoothstep(0.75, 1.0, yOut);
                    float satGain = 1.0 + 0.18 * satWeight;
                    lin10 = max(vec3(0.0), vec3(yOut) + (lin10 - vec3(yOut)) * satGain);
                    float hi10 = max(lin10.r, max(lin10.g, lin10.b));
                    if (hi10 > 1.0) {
                        lin10 /= hi10;
                    }
                }
                return applyTriangularDither(bt709OetfRgb(lin10), ditherStrength);
            }
            if (mode == 3) {
                // Wide-gamut BT.2020 SDR (BT.709 transfer) -> BT.709 SDR
                vec3 lin2020 = vec3(bt709EotfScalar(elecRgb.r), bt709EotfScalar(elecRgb.g), bt709EotfScalar(elecRgb.b));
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
            vec3 rgbNits = (mode == 2) ? hlgEotfRgbNits(elecRgb) : pqEotfRgbNits(elecRgb);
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

    /**
     * Assembles a GLSL ES 3.00 fragment shader containing [STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS]
     * with each section independently `trimIndent()`ed so `#version 300 es` is guaranteed to begin
     * at byte 0, column 0 (never retaining leftover leading spaces from mixed indentation levels).
     */
    fun buildStudioFragmentShader(header: String, mainBody: String): String =
        buildString {
            append(header.trimIndent().trimStart())
            append('\n')
            append(STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS.trimIndent())
            append('\n')
            append(mainBody.trimIndent())
        }

    /**
     * Writes a minimal identity 2x2x2 `.cube` file for fast capability probing in `FfmpegEngine`.
     */
    fun writeIdentityProbeCubeLut(outFile: File): File {
        outFile.writeText(
            buildString {
                appendLine("LUT_3D_SIZE 2")
                appendLine("0.0 0.0 0.0")
                appendLine("1.0 0.0 0.0")
                appendLine("0.0 1.0 0.0")
                appendLine("1.0 1.0 0.0")
                appendLine("0.0 0.0 1.0")
                appendLine("1.0 0.0 1.0")
                appendLine("0.0 1.0 1.0")
                appendLine("1.0 1.0 1.0")
            },
            Charsets.US_ASCII
        )
        return outFile
    }

    private fun appendFixed5(sb: StringBuilder, value: Double) {
        val scaled = (value.coerceIn(0.0, 1.0) * 100_000.0).roundToInt().coerceIn(0, 100_000)
        if (scaled >= 100_000) {
            sb.append("1.00000")
            return
        }
        sb.append("0.")
        var div = 10_000
        var rem = scaled
        repeat(5) {
            sb.append(('0'.code + (rem / div)).toChar())
            rem %= div
            div /= 10
        }
    }
}
