package com.editerya.domain

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HdrSdrColorScienceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun resolveHdrPeakNitsPrefersMaxCllThenMasterDisplayThenDefault() {
        val base = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "hdr.mkv",
            baseName = "hdr",
            extension = "mkv",
            sizeBytes = 1000L,
            durationSec = 10.0,
            videoCodec = "hevc",
            width = 3840,
            height = 2160,
            pixFmt = "yuv420p10le",
            audioCodec = "aac"
        )
        assertEquals(1000.0, HdrSdrColorScience.resolveHdrPeakNits(base), 0.1)

        // MaxCLL takes priority when in sane range
        val withMaxCll = base.copy(hdrMaxCll = "1400,320")
        assertEquals(1400.0, HdrSdrColorScience.resolveHdrPeakNits(withMaxCll), 0.1)

        // Mastering display L(40000000,50) = 4000 nits clamps to studio ceiling 1500 nits
        val withMaster4000 = base.copy(
            hdrMasterDisplay = "G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(40000000,50)"
        )
        assertEquals(1500.0, HdrSdrColorScience.resolveHdrPeakNits(withMaster4000), 0.1)

        // Peak parameter relative to 203-nit ITU-R BT.2408 diffuse white
        assertEquals("4.93", HdrSdrColorScience.formatFfmpegTonemapPeakParam(1000.0))
    }

    @Test
    fun bt2390PqToSdrPreservesDeepBlacksBright203NitWhiteAndVividCrimsonRed() {
        val out = DoubleArray(3)

        // 1) Pure black stays pure black
        HdrSdrColorScience.mapHdrElectricalToSdrBt709(0.0, 0.0, 0.0, isHlg = false, peakNits = 1000.0, outRgb = out)
        assertEquals(0.0, out[0], 1e-6)
        assertEquals(0.0, out[1], 1e-6)
        assertEquals(0.0, out[2], 1e-6)

        // 2) Deep shadow (~2 nits PQ ≈ 0.181) remains deep rich shadow (< 0.06 under exact BT.709 OETF), never milky grey
        val pq2Nit = HdrSdrColorScience.pqOetfFromNits(2.0)
        HdrSdrColorScience.mapHdrElectricalToSdrBt709(pq2Nit, pq2Nit, pq2Nit, isHlg = false, peakNits = 1000.0, outRgb = out)
        assertTrue("2-nit shadow must stay deep (<0.07), got ${out[0]}", out[0] in 0.01..0.07)

        // 3) Reference diffuse white (203 nits, PQ ≈ 0.581) maps brightly around 0.85..0.95 (NOT 0.66 grey!)
        val pq203Nit = HdrSdrColorScience.pqOetfFromNits(203.0)
        HdrSdrColorScience.mapHdrElectricalToSdrBt709(pq203Nit, pq203Nit, pq203Nit, isHlg = false, peakNits = 1000.0, outRgb = out)
        assertTrue("203-nit white must map brightly (>=0.80), got ${out[0]}", out[0] in 0.80..0.96)
        assertEquals(out[0], out[1], 1e-3)
        assertEquals(out[1], out[2], 1e-3)

        // 4) 1000-nit peak highlight reaches crisp SDR white (~0.98..1.0)
        val pq1000Nit = HdrSdrColorScience.pqOetfFromNits(1000.0)
        HdrSdrColorScience.mapHdrElectricalToSdrBt709(pq1000Nit, pq1000Nit, pq1000Nit, isHlg = false, peakNits = 1000.0, outRgb = out)
        assertTrue("1000-nit peak must map near 1.0, got ${out[0]}", out[0] >= 0.96)

        // 5) Saturated BT.2020 crimson red stays vivid crimson red (NOT salmon/pink!)
        val pqRed = HdrSdrColorScience.pqOetfFromNits(180.0)
        val pqLow = HdrSdrColorScience.pqOetfFromNits(4.0)
        HdrSdrColorScience.mapHdrElectricalToSdrBt709(pqRed, pqLow, pqLow, isHlg = false, peakNits = 1000.0, outRgb = out)
        assertTrue("Red channel must be strongly dominant (${out[0]} vs G=${out[1]}, B=${out[2]})", out[0] > 0.80)
        assertTrue("Green/Blue channels must stay low so red never turns salmon", out[1] < 0.25 && out[2] < 0.25)

        // 6) HLG midtone maps brightly and monotonically
        HdrSdrColorScience.mapHdrElectricalToSdrBt709(0.75, 0.75, 0.75, isHlg = true, peakNits = 1000.0, outRgb = out)
        assertTrue("HLG 75% signal must map near SDR reference white, got ${out[0]}", out[0] in 0.75..0.98)
    }

    @Test
    fun writeStudioCubeLutProducesValidAdobeCubeWithRedFastestOrdering() {
        val lutFile = File(tempFolder.root, "test_bt2390.cube")
        HdrSdrColorScience.writeStudioHdrToSdrCubeLut(
            outFile = lutFile,
            isHlg = false,
            peakNits = 1000.0,
            gridSize = 9
        )
        assertTrue(lutFile.exists() && lutFile.length() > 1000L)
        val lines = lutFile.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(lines.any { it == "LUT_3D_SIZE 9" })
        assertTrue(lines.any { it == "DOMAIN_MIN 0.0 0.0 0.0" })
        assertTrue(lines.any { it == "DOMAIN_MAX 1.0 1.0 1.0" })
        val dataLines = lines.filterNot {
            it.startsWith("TITLE") || it.startsWith("LUT_3D_SIZE") || it.startsWith("DOMAIN_")
        }
        assertEquals(9 * 9 * 9, dataLines.size)

        // First entry (0,0,0) = black
        assertEquals("0.00000 0.00000 0.00000", dataLines.first())

        // Index 8 is (R=1.0, G=0.0, B=0.0) under Adobe .cube R-fastest ordering: R must strongly dominate!
        val pureRed = dataLines[8].split(' ').map { it.toDouble() }
        assertTrue("Entry [R=max,G=0,B=0] must be vivid red (got $pureRed)", pureRed[0] > 0.85 && pureRed[1] < 0.35 && pureRed[2] < 0.35)

        // Last entry (8,8,8) = white
        val white = dataLines.last().split(' ').map { it.toDouble() }
        assertTrue("Last entry must be white (got $white)", white[0] > 0.98 && white[1] > 0.98 && white[2] > 0.98)

        // Identity probe LUT has exact 2x2x2 = 8 entries
        val probeFile = File(tempFolder.root, "probe.cube")
        HdrSdrColorScience.writeIdentityProbeCubeLut(probeFile)
        val probeData = probeFile.readLines().filter { it.isNotBlank() && !it.startsWith("LUT_3D_SIZE") && !it.startsWith("#") }
        assertEquals(8, probeData.size)
        assertEquals("0.0 0.0 0.0", probeData.first())
        assertEquals("1.0 1.0 1.0", probeData.last())
    }

    @Test
    fun fastFfmpegHdrEqFilterReplacesSlowZscaleLut3dWithPureYuvEq() {
        val base10Bit = MediaInfo(
            uri = Uri.EMPTY,
            fileName = "hdr.mkv",
            baseName = "hdr",
            extension = "mkv",
            sizeBytes = 1000L,
            durationSec = 30.0,
            videoCodec = "hevc",
            width = 1920,
            height = 1080,
            pixFmt = "yuv420p10le",
            audioCodec = "aac"
        )

        val pqFilter = HdrSdrColorScience.buildFastFfmpegHdrEqFilter(
            base10Bit.copy(colorPrimaries = "bt2020", colorTransfer = "smpte2084", colorSpace = "bt2020nc")
        )
        assertTrue("PQ filter must start with format=yuv420p,eq=: $pqFilter", pqFilter?.startsWith("format=yuv420p,eq=") == true)
        assertTrue("PQ filter must include contrast/brightness/saturation/gamma: $pqFilter", pqFilter!!.contains("contrast=1.72") && pqFilter.contains("saturation=1.45"))
        assertTrue("PQ filter must never emit zscale/lut3d/tonemap", !pqFilter.contains("zscale") && !pqFilter.contains("lut3d") && !pqFilter.contains("tonemap"))

        val hlgFilter = HdrSdrColorScience.buildFastFfmpegHdrEqFilter(
            base10Bit.copy(colorPrimaries = "bt2020", colorTransfer = "arib-std-b67", colorSpace = "bt2020nc")
        )
        assertTrue("HLG filter must use HLG preset: $hlgFilter", hlgFilter?.contains("contrast=1.18") == true && hlgFilter.contains("saturation=1.28"))

        val wideGamutFilter = HdrSdrColorScience.buildFastFfmpegHdrEqFilter(
            base10Bit.copy(colorPrimaries = "bt2020", colorTransfer = "bt709", colorSpace = "bt2020nc")
        )
        assertTrue("Wide-Gamut SDR must use gentle contrast/saturation boost: $wideGamutFilter", wideGamutFilter?.contains("contrast=1.06") == true && wideGamutFilter.contains("saturation=1.22"))

        val standard10BitSdrFilter = HdrSdrColorScience.buildFastFfmpegHdrEqFilter(
            base10Bit.copy(colorSpace = "bt709")
        )
        assertEquals(null, standard10BitSdrFilter)
    }

    @Test
    fun defaultLutGridSizeIs33AndWideGamutCubeLutCachesCleanly() {
        assertEquals(33, HdrSdrColorScience.STUDIO_LUT_GRID_SIZE)
        assertEquals(17, HdrSdrColorScience.COMPACT_LUT_GRID_SIZE)

        val lutDir = File(tempFolder.root, "luts")
        val pqLut1 = HdrSdrColorScience.resolveOrCreateCubeLut(
            directory = lutDir,
            isHlg = false,
            peakNits = 800.0,
            isWideGamutSdr = false
        )
        assertTrue(pqLut1.isFile && pqLut1.name == "editerya_lut_pq_800_33.cube")
        val pqDataLines = pqLut1.readLines().filterNot {
            it.isBlank() || it.startsWith("#") || it.startsWith("TITLE") || it.startsWith("LUT_3D_SIZE") || it.startsWith("DOMAIN_")
        }
        assertEquals(33 * 33 * 33, pqDataLines.size)

        // Second call reuses exact cached file
        val pqLut2 = HdrSdrColorScience.resolveOrCreateCubeLut(
            directory = lutDir,
            isHlg = false,
            peakNits = 800.0,
            isWideGamutSdr = false
        )
        assertEquals(pqLut1.absolutePath, pqLut2.absolutePath)

        // Wide-Gamut BT.2020 SDR fallback 33^3 LUT
        val wgLut = HdrSdrColorScience.resolveOrCreateCubeLut(
            directory = lutDir,
            isHlg = false,
            isWideGamutSdr = true
        )
        assertTrue(wgLut.isFile && wgLut.name == "editerya_lut_wg2020_sdr_33.cube")
        val wgDataLines = wgLut.readLines().filterNot {
            it.isBlank() || it.startsWith("#") || it.startsWith("TITLE") || it.startsWith("LUT_3D_SIZE") || it.startsWith("DOMAIN_")
        }
        assertEquals(33 * 33 * 33, wgDataLines.size)
        assertEquals("0.00000 0.00000 0.00000", wgDataLines.first())
    }

    @Test
    fun bt709YuvMatricesAndUnifiedGlslShaderHandleNeutralBlackWhiteAndMode4() {
        fun mulColMajor3x3(m: FloatArray, y: Float, u: Float, v: Float): Triple<Float, Float, Float> {
            val r = m[0] * y + m[3] * u + m[6] * v
            val g = m[1] * y + m[4] * u + m[7] * v
            val b = m[2] * y + m[5] * u + m[8] * v
            return Triple(r, g, b)
        }

        // Limited-range BT.709 white (Y = 235/255 - 16/256 ≈ 0.85907, U=0, V=0) -> ~1.0 neutral white
        val (wr, wg, wb) = mulColMajor3x3(
            HdrSdrColorScience.BT709_LIMITED_RANGE_YUV_TO_RGB,
            (235f / 255f) - 0.0625f,
            0f,
            0f
        )
        assertEquals(1.0f, wr, 0.01f)
        assertEquals(1.0f, wg, 0.01f)
        assertEquals(1.0f, wb, 0.01f)

        // Full-range BT.709 white (Y = 1.0, U=0, V=0) -> exact 1.0 neutral white
        val (fr, fg, fb) = mulColMajor3x3(HdrSdrColorScience.BT709_FULL_RANGE_YUV_TO_RGB, 1.0f, 0f, 0f)
        assertEquals(1.0f, fr, 1e-4f)
        assertEquals(1.0f, fg, 1e-4f)
        assertEquals(1.0f, fb, 1e-4f)

        assertTrue(HdrSdrColorScience.STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS.contains("if (mode == 0)"))
        assertTrue(HdrSdrColorScience.STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS.contains("if (mode == 4)"))
        assertTrue(HdrSdrColorScience.STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS.contains("pow(y10, 1.07)"))
        assertTrue(HdrSdrColorScience.STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS.contains("bt709OetfRgb"))
        assertTrue(HdrSdrColorScience.STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS.contains("0.50 * y2020 + 0.50 * m2020"))
        assertTrue(HdrSdrColorScience.STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS.contains("pow(y7c, 1.06)"))
        assertTrue(!HdrSdrColorScience.STUDIO_HDR_TO_SDR_GLSL_FUNCTIONS.contains("srgbDisplayOetfRgb"))
        assertEquals(0.0, HdrSdrColorScience.bt709OetfChannel(0.0), 1e-6)
        assertEquals(0.045, HdrSdrColorScience.bt709OetfChannel(0.01), 1e-4)
        assertEquals(1.0, HdrSdrColorScience.bt709OetfChannel(1.0), 1e-5)

        // Wide-gamut BT.2020 SDR neutral ramp maps identically back to exact BT.709 OETF without milky shadow lift
        val wgOut = DoubleArray(3)
        HdrSdrColorScience.mapWideGamutSdrToBt709(0.045, 0.045, 0.045, wgOut)
        assertEquals(0.045, wgOut[0], 0.005)
        assertEquals(wgOut[0], wgOut[1], 1e-4)
        assertEquals(wgOut[1], wgOut[2], 1e-4)
    }

    @Test
    fun parseFirstFrameColorJsonRecoversBitstreamHdr10AndSideData() {
        val sampleJson = """
            {
              "frames": [
                {
                  "color_range": "tv",
                  "color_space": "bt2020nc",
                  "color_primaries": "bt2020",
                  "color_transfer": "smpte2084",
                  "side_data_list": [
                    {
                      "side_data_type": "Mastering display metadata",
                      "red_x": "34000/50000",
                      "red_y": "16000/50000",
                      "green_x": "13250/50000",
                      "green_y": "34500/50000",
                      "blue_x": "7500/50000",
                      "blue_y": "3000/50000",
                      "white_point_x": "15635/50000",
                      "white_point_y": "16450/50000",
                      "min_luminance": "50/10000",
                      "max_luminance": "10000000/10000"
                    },
                    {
                      "side_data_type": "Content light level metadata",
                      "max_content": 1200,
                      "max_average": 400
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val parsed = com.editerya.data.FfmpegEngine.parseFirstFrameColorJson(sampleJson)
        assertEquals("smpte2084", parsed.transfer)
        assertEquals("bt2020", parsed.primaries)
        assertEquals("bt2020nc", parsed.space)
        assertEquals("tv", parsed.range)
        assertEquals("1200,400", parsed.hdrMaxCll)
        assertTrue(parsed.hdrMasterDisplay?.contains("L(10000000,50)") == true)
    }

    @Test
    fun buildHdr10StaticInfoBytesProducesValid25ByteCta861Descriptor() {
        fun readLeU16(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

        val descriptor = HdrSdrColorScience.buildHdr10StaticInfoBytes(
            hdrMasterDisplay = "G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,50)",
            hdrMaxCll = "1200,400"
        )
        assertTrue("Descriptor must be non-null", descriptor != null)
        assertEquals(25, descriptor!!.size)
        assertEquals(0, descriptor[0].toInt() and 0xFF) // Static Metadata Type 1
        assertEquals(34000, readLeU16(descriptor, 1))  // R x
        assertEquals(16000, readLeU16(descriptor, 3))  // R y
        assertEquals(13250, readLeU16(descriptor, 5))  // G x
        assertEquals(34500, readLeU16(descriptor, 7))  // G y
        assertEquals(7500, readLeU16(descriptor, 9))   // B x
        assertEquals(3000, readLeU16(descriptor, 11))  // B y
        assertEquals(15635, readLeU16(descriptor, 13)) // WP x
        assertEquals(16450, readLeU16(descriptor, 15)) // WP y
        assertEquals(1000, readLeU16(descriptor, 17))  // max mastering luminance (cd/m^2)
        assertEquals(50, readLeU16(descriptor, 19))    // min mastering luminance (0.0001 cd/m^2)
        assertEquals(1200, readLeU16(descriptor, 21))  // MaxCLL
        assertEquals(400, readLeU16(descriptor, 23))   // MaxFALL

        // MaxCLL-only input still produces a valid 25-byte CTA-861.3 descriptor with P3-D65 defaults
        val cllOnly = HdrSdrColorScience.buildHdr10StaticInfoBytes(null, "1500,350")
        assertTrue(cllOnly != null && cllOnly.size == 25)
        assertEquals(1500, readLeU16(cllOnly!!, 21))
        assertEquals(350, readLeU16(cllOnly, 23))

        // Empty / missing metadata returns null
        assertEquals(null, HdrSdrColorScience.buildHdr10StaticInfoBytes(null, null))
        assertEquals(null, HdrSdrColorScience.buildHdr10StaticInfoBytes("", "0,0"))
    }

    @Test
    fun bt601YuvMatricesMapNeutralLimitedAndFullWhiteAccurately() {
        fun mulColMajor3x3(m: FloatArray, y: Float, u: Float, v: Float): Triple<Float, Float, Float> {
            val r = m[0] * y + m[3] * u + m[6] * v
            val g = m[1] * y + m[4] * u + m[7] * v
            val b = m[2] * y + m[5] * u + m[8] * v
            return Triple(r, g, b)
        }

        val (lr, lg, lb) = mulColMajor3x3(
            HdrSdrColorScience.BT601_LIMITED_RANGE_YUV_TO_RGB,
            (235f / 255f) - 0.0625f,
            0f,
            0f
        )
        assertEquals(1.0f, lr, 0.01f)
        assertEquals(1.0f, lg, 0.01f)
        assertEquals(1.0f, lb, 0.01f)

        val (fr, fg, fb) = mulColMajor3x3(HdrSdrColorScience.BT601_FULL_RANGE_YUV_TO_RGB, 1.0f, 0f, 0f)
        assertEquals(1.0f, fr, 1e-4f)
        assertEquals(1.0f, fg, 1e-4f)
        assertEquals(1.0f, fb, 1e-4f)
    }
}
