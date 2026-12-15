package com.editerya.data

import android.net.Uri
import com.editerya.domain.HdrSdrColorScience
import com.editerya.domain.MediaInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HdrKeyframePeakAnalyzerTest {

    private fun hdrMedia(
        transfer: String? = "smpte2084",
        maxCll: String? = null,
        masterDisplay: String? = null,
        durationSec: Double? = 60.0
    ) = MediaInfo(
        uri = Uri.EMPTY,
        fileName = "clip_hdr.mkv",
        baseName = "clip_hdr",
        extension = "mkv",
        sizeBytes = 50_000_000L,
        durationSec = durationSec,
        videoCodec = "hevc",
        width = 3840,
        height = 2160,
        pixFmt = "yuv420p10le",
        audioCodec = "aac",
        colorPrimaries = "bt2020",
        colorTransfer = transfer,
        colorSpace = "bt2020nc",
        hdrMaxCll = maxCll,
        hdrMasterDisplay = masterDisplay
    )

    @Test
    fun shouldRunPeakPreScanTargetsMissingOrContradictingPqMetadataOnly() {
        // Missing MaxCLL on PQ HDR10 -> must run pre-scan
        assertTrue(HdrKeyframePeakAnalyzer.shouldRunPeakPreScan(hdrMedia(maxCll = null)))
        // Out-of-range MaxCLL (e.g. 0 or 9999) -> must run pre-scan
        assertTrue(HdrKeyframePeakAnalyzer.shouldRunPeakPreScan(hdrMedia(maxCll = "0,0")))
        assertTrue(HdrKeyframePeakAnalyzer.shouldRunPeakPreScan(hdrMedia(maxCll = "8000,500")))
        // Contradicting MaxCLL (350) vs 4000-nit MasterDisplay (> 2.5x ratio) -> must run pre-scan
        assertTrue(
            HdrKeyframePeakAnalyzer.shouldRunPeakPreScan(
                hdrMedia(
                    maxCll = "350,100",
                    masterDisplay = "G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(40000000,50)"
                )
            )
        )
        // Consistent MaxCLL + MasterDisplay -> skip pre-scan (0 ms)
        assertFalse(
            HdrKeyframePeakAnalyzer.shouldRunPeakPreScan(
                hdrMedia(
                    maxCll = "1000,350",
                    masterDisplay = "G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,50)"
                )
            )
        )
        // HLG is scene-referred (BT.2100 1000 nits) -> skip PQ pre-scan
        assertFalse(HdrKeyframePeakAnalyzer.shouldRunPeakPreScan(hdrMedia(transfer = "arib-std-b67")))
        // Non-HDR 10-bit SDR -> skip
        val sdr = hdrMedia(transfer = "bt709").copy(colorPrimaries = "bt709", colorSpace = "bt709")
        assertFalse(HdrKeyframePeakAnalyzer.shouldRunPeakPreScan(sdr))
    }

    @Test
    fun sampleTimestampsSpanMiddleNinetyPercentEvenly() {
        val ts = HdrKeyframePeakAnalyzer.computeSampleTimestampsUs(durationSec = 100.0, sampleCount = 10)
        assertEquals(10, ts.size)
        assertEquals(5_000_000L, ts.first())
        assertEquals(95_000_000L, ts.last())
        for (i in 1 until ts.size) {
            assertTrue("Timestamps must strictly increase", ts[i] > ts[i - 1])
        }
    }

    @Test
    fun percentilePeakHistogramAccuratelyMeasuresLimitedAndFullRangePqNits() {
        // Synthetic Limited-range PQ histogram: 99% at 100 nits, 1% highlights at 600 nits
        val hist = IntArray(1024)
        val bin100 = (64.0 + HdrSdrColorScience.pqOetfFromNits(100.0) * 876.0).roundToInt()
        val bin600 = (64.0 + HdrSdrColorScience.pqOetfFromNits(600.0) * 876.0).roundToInt()
        hist[bin100] = 99_000
        hist[bin600] = 1_000
        val peak600 = HdrKeyframePeakAnalyzer.computePercentilePeakNitsFromHistogram(
            histogram = hist,
            totalSamples = 100_000L,
            percentile = 0.995,
            isFullRange = false
        )
        assertTrue("Expected ~600 nit 99.5th percentile (got $peak600)", peak600 != null && peak600 in 560.0..640.0)

        // Very dark video (<300 nits) clamps safely to 300-nit floor
        val darkHist = IntArray(1024)
        darkHist[bin100] = 10_000
        val clampedLow = HdrKeyframePeakAnalyzer.computePercentilePeakNitsFromHistogram(
            histogram = darkHist,
            totalSamples = 10_000L,
            percentile = 0.995,
            isFullRange = false
        )
        assertEquals(300.0, clampedLow!!, 0.1)

        // Full-range 1500-nit highlight
        val fullHist = IntArray(1024)
        val bin1500Full = (HdrSdrColorScience.pqOetfFromNits(1500.0) * 1023.0).roundToInt()
        fullHist[bin1500Full] = 5_000
        val peak1500 = HdrKeyframePeakAnalyzer.computePercentilePeakNitsFromHistogram(
            histogram = fullHist,
            totalSamples = 5_000L,
            percentile = 0.995,
            isFullRange = true
        )
        assertTrue("Expected ~1500 nit full-range peak (got $peak1500)", peak1500 != null && peak1500 in 1400.0..1600.0)

        // Too few samples returns null so static metadata fallback kicks in
        assertNull(HdrKeyframePeakAnalyzer.computePercentilePeakNitsFromHistogram(IntArray(1024), 500L))
    }
}
