package com.editerya.data

import android.os.Bundle
import com.editerya.service.RemoteFfmpegWorkerService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.math.roundToLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HybridGpuPipeFeederTest {

    @Test
    fun cfrPipePacerIsDeterministicAcrossPassesAndMaintainsMultiMinuteVfrSync() {
        // 1) 60 fps -> 30 fps over 10 seconds produces exact 300 frames identically on Pass 1 & Pass 2
        val pacer1 = CfrPipePacer(targetFps = 30.0)
        val pacer2 = CfrPipePacer(targetFps = 30.0)
        var pass1Frames = 0L
        var pass2Frames = 0L
        for (i in 0 until 600) {
            val ptsUs = (i * (1_000_000.0 / 60.0)).roundToLong()
            pass1Frames += pacer1.computeEmitCount(ptsUs)
            pass2Frames += pacer2.computeEmitCount(ptsUs)
        }
        assertEquals(pass1Frames, pass2Frames)
        assertTrue("60->30fps 10s must yield ~300 frames (got $pass1Frames)", pass1Frames in 299L..301L)

        // 2) 2-minute VFR phone recording switching between 24 fps, 30 fps, 60 fps, and a 200ms pause
        val vfrPacer = CfrPipePacer(targetFps = 30.0)
        var tUs = 0L
        val segments = listOf(
            30.0 to 30.0,  // 30s @ 30fps
            24.0 to 30.0,  // 30s @ 24fps (must duplicate frames cleanly to stay in sync!)
            60.0 to 30.0,  // 30s @ 60fps (must drop half cleanly!)
            29.97 to 30.0  // 30s @ 29.97fps
        )
        for ((segFps, segDur) in segments) {
            val frames = (segFps * segDur).toInt()
            val dtUs = (1_000_000.0 / segFps).roundToLong()
            repeat(frames) {
                vfrPacer.computeEmitCount(tUs)
                tUs += dtUs
            }
            // Simulate a 200ms VFR camera stall between segments
            tUs += 200_000L
        }
        val actualDurationSec = tUs / 1_000_000.0
        val emittedDurationSec = vfrPacer.totalEmittedFrames / 30.0
        val driftSec = abs(actualDurationSec - emittedDurationSec)
        assertTrue(
            "2-min VFR -> 30fps CFR drift must stay < 0.25s (actual=${actualDurationSec}s, emitted=${emittedDurationSec}s, drift=${driftSec}s)",
            driftSec < 0.25
        )
    }

    @Test
    fun hybridPipeConfigRoundTripsCleanlyAcrossRemoteFfmpegWorkerBundleIpc() {
        val original = HybridGpuPipeConfig(
            outputWidth = 1920,
            outputHeight = 1080,
            targetFps = 29.97,
            sourceIsHlg = true,
            sourceColorRangeFull = false,
            hdrPeakNits = 850.0,
            ditherStrength = 0.0f,
            clipStartUs = 12_500_000L,
            clipEndUs = 45_000_000L
        )
        val bundle = Bundle()
        RemoteFfmpegWorkerService.packHybridPipeConfig(bundle, "__HYBRID_PIPE_INPUT__", original)

        val unpacked = RemoteFfmpegWorkerService.unpackHybridPipeConfig(bundle)
        assertNotNull(unpacked)
        assertEquals(original, unpacked)

        // Empty bundle returns null
        assertNull(RemoteFfmpegWorkerService.unpackHybridPipeConfig(Bundle()))
    }
}
