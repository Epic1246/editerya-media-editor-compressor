package com.editerya.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FfmpegEngineProgressTrackerTest {

    @Test
    fun monotonicHighWaterPreventsMultiCoreBackwardJumps() {
        val tracker = MonotonicFfmpegProgressTracker(expectedDurationSec = 100.0)

        val step1 = tracker.update(rawTimeMs = 97_000.0, rawSpeed = 2.50, rawSizeBytes = 10_240_000L)
        val step2 = tracker.update(rawTimeMs = 93_000.0, rawSpeed = 2.35, rawSizeBytes = 9_728_000L)
        val step3 = tracker.update(rawTimeMs = 83_000.0, rawSpeed = 2.10, rawSizeBytes = 8_192_000L)
        val step4 = tracker.update(rawTimeMs = 95_000.0, rawSpeed = 2.40, rawSizeBytes = 10_000_000L)
        val step5 = tracker.update(rawTimeMs = 99_000.0, rawSpeed = 2.65, rawSizeBytes = 10_752_000L)

        assertEquals(listOf(97, 97, 97, 97, 99), listOf(step1.percent, step2.percent, step3.percent, step4.percent, step5.percent))
        assertEquals(97.0, step1.currentSec, 1e-6)
        assertEquals(97.0, step2.currentSec, 1e-6)
        assertEquals(97.0, step3.currentSec, 1e-6)
        assertEquals(97.0, step4.currentSec, 1e-6)
        assertEquals(99.0, step5.currentSec, 1e-6)

        assertEquals(10_000L, step1.sizeKb)
        assertEquals(10_000L, step2.sizeKb)
        assertEquals(10_000L, step3.sizeKb)
        assertEquals(10_000L, step4.sizeKb)
        assertEquals(10_500L, step5.sizeKb)

        assertEquals("2.50x", step1.speed)
        assertEquals("2.35x", step2.speed)
        assertEquals("2.10x", step3.speed)
        assertEquals("2.40x", step4.speed)
        assertEquals("2.65x", step5.speed)
    }

    @Test
    fun eofFaststartFlushPreservesLastValidPercentTimeSizeAndSpeed() {
        val tracker = MonotonicFfmpegProgressTracker(expectedDurationSec = 100.0)

        val peak = tracker.update(rawTimeMs = 99_000.0, rawSpeed = 3.14, rawSizeBytes = 20_480_000L)
        assertEquals(99.0, peak.currentSec, 1e-6)
        assertEquals(99, peak.percent)
        assertEquals("3.14x", peak.speed)
        assertEquals(20_000L, peak.sizeKb)

        val flushZero = tracker.update(rawTimeMs = 0.0, rawSpeed = 0.0, rawSizeBytes = 0L)
        assertEquals(99.0, flushZero.currentSec, 1e-6)
        assertEquals(99, flushZero.percent)
        assertEquals("3.14x", flushZero.speed)
        assertEquals(20_000L, flushZero.sizeKb)

        val flushNegative = tracker.update(rawTimeMs = -1.0, rawSpeed = 0.0, rawSizeBytes = 0L)
        assertEquals(99.0, flushNegative.currentSec, 1e-6)
        assertEquals(99, flushNegative.percent)
        assertEquals("3.14x", flushNegative.speed)
        assertEquals(20_000L, flushNegative.sizeKb)

        val flushNonFinite = tracker.update(rawTimeMs = Double.NaN, rawSpeed = Double.NaN, rawSizeBytes = -4096L)
        assertEquals(99.0, flushNonFinite.currentSec, 1e-6)
        assertEquals(99, flushNonFinite.percent)
        assertEquals("3.14x", flushNonFinite.speed)
        assertEquals(20_000L, flushNonFinite.sizeKb)
    }

    @Test
    fun freshTrackerInstanceForSecondPassStartsCleanlyAtZero() {
        val pass1 = MonotonicFfmpegProgressTracker(expectedDurationSec = 100.0)
        val pass1End = pass1.update(rawTimeMs = 100_000.0, rawSpeed = 4.20, rawSizeBytes = 15_360_000L)
        assertEquals(100, pass1End.percent)
        assertEquals(100.0, pass1End.currentSec, 1e-6)

        val pass2 = MonotonicFfmpegProgressTracker(expectedDurationSec = 100.0)
        val pass2Init = pass2.update(rawTimeMs = 0.0, rawSpeed = 0.0, rawSizeBytes = 0L)
        assertEquals(0.0, pass2Init.currentSec, 1e-6)
        assertEquals(0, pass2Init.percent)
        assertEquals("...", pass2Init.speed)
        assertEquals(0L, pass2Init.sizeKb)

        val pass2Start = pass2.update(rawTimeMs = 4_000.0, rawSpeed = 1.75, rawSizeBytes = 512_000L)
        assertEquals(4.0, pass2Start.currentSec, 1e-6)
        assertEquals(4, pass2Start.percent)
        assertEquals("1.75x", pass2Start.speed)
        assertEquals(500L, pass2Start.sizeKb)
    }

    @Test
    fun unknownDurationKeepsPercentNullWhilePreservingMonotonicTimeSpeedAndSize() {
        val tracker = MonotonicFfmpegProgressTracker(expectedDurationSec = null)

        val active = tracker.update(rawTimeMs = 42_500.0, rawSpeed = 1.90, rawSizeBytes = 4_096_000L)
        assertNull(active.percent)
        assertEquals(42.5, active.currentSec, 1e-6)
        assertEquals("1.90x", active.speed)
        assertEquals(4_000L, active.sizeKb)

        val eof = tracker.update(rawTimeMs = 0.0, rawSpeed = 0.0, rawSizeBytes = 0L)
        assertNull(eof.percent)
        assertEquals(42.5, eof.currentSec, 1e-6)
        assertEquals("1.90x", eof.speed)
        assertEquals(4_000L, eof.sizeKb)
    }
}
