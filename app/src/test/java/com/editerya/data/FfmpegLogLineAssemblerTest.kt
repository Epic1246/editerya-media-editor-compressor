package com.editerya.data

import com.arthenica.ffmpegkit.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FfmpegLogLineAssemblerTest {

    @Test
    fun reassemblesFragmentedAvLogChunksIntoSingleLogicalLine() {
        val assembler = FfmpegLogLineAssembler()

        assertEquals(emptyList<String>(), assembler.append("  Stream #0"))
        assertEquals(emptyList<String>(), assembler.append(":0"))
        assertEquals(emptyList<String>(), assembler.append("(eng)"))
        assertEquals(
            listOf("  Stream #0:0(eng): Video: vp9 (Profile 0), yuv420p(tv), 1920x1080"),
            assembler.append(": Video: vp9 (Profile 0), yuv420p(tv), 1920x1080\n")
        )
        assertNull(assembler.flush())
    }

    @Test
    fun handlesMultiLineChunkAndTrailingPartialFlush() {
        val assembler = FfmpegLogLineAssembler()

        val firstBatch = assembler.append("bench: utime=6.538s stime=0.823s rtime=1.878s\r\nbench: maxrss=92332KiB")
        assertEquals(listOf("bench: utime=6.538s stime=0.823s rtime=1.878s"), firstBatch)
        assertEquals("bench: maxrss=92332KiB", assembler.flush())
        assertNull(assembler.flush())
    }

    @Test
    fun dropsStandaloneCarriageReturnProgressOverwrites() {
        val assembler = FfmpegLogLineAssembler()

        assertEquals(emptyList<String>(), assembler.append("frame=  120 fps=390 q=-0.0 size=N/A time=00:00:04.00\r"))
        assertEquals(emptyList<String>(), assembler.append("size=   4096kB time=00:00:08.00 bitrate=4194.3kbits/s\r"))
        assertEquals(
            listOf("video:311KiB audio:0KiB subtitle:0KiB"),
            assembler.append("video:311KiB audio:0KiB subtitle:0KiB\n")
        )
    }

    @Test
    fun boundsSingleUnbrokenLineAtMaxLineChars() {
        val assembler = FfmpegLogLineAssembler(maxLineChars = 16)
        val emitted = assembler.append("0123456789ABCDEFrest\n")
        assertEquals(listOf("0123456789ABCDEF", "rest"), emitted)
    }

    @Test
    fun parsesExplicitVerboseAndDebugLogLevelsIncludingPrefixes() {
        assertEquals(Level.AV_LOG_VERBOSE, FfmpegEngine.parseExplicitFfmpegLogLevel(listOf("-v", "verbose", "-i", "in.mp4")))
        assertEquals(Level.AV_LOG_DEBUG, FfmpegEngine.parseExplicitFfmpegLogLevel(listOf("-loglevel", "repeat+level+debug")))
        assertEquals(Level.AV_LOG_DEBUG, FfmpegEngine.parseExplicitFfmpegLogLevel(listOf("-v", "48")))
        assertEquals(Level.AV_LOG_VERBOSE, FfmpegEngine.parseExplicitFfmpegLogLevel(listOf("-v", "warning", "-loglevel", "verbose")))
        assertEquals(Level.AV_LOG_TRACE, FfmpegEngine.parseExplicitFfmpegLogLevel(listOf("-loglevel", "trace")))
        assertNull(FfmpegEngine.parseExplicitFfmpegLogLevel(listOf("-i", "in.mp4", "-c:v", "libx264")))
        assertNull(FfmpegEngine.parseExplicitFfmpegLogLevel(listOf("-v", "not_a_level")))
    }

    @Test
    fun sanitizeRawFfmpegOutputPreservesHeadAndTailWhenTruncated() {
        val header = "[libx264] 264 - core 164 - options: threads=12 lookahead_threads=2\n"
        val middle = buildString {
            repeat(80) { append("[vf#0:0] *** dropping frame $it at ts $it\n") }
        }
        val footer = "bench: utime=96.080s stime=4.348s rtime=18.200s\nbench: maxrss=650000KiB"
        val sanitized = FfmpegEngine.sanitizeRawFfmpegOutput(header + middle + footer, maxChars = 400)

        assertTrue("Expected startup x264 options header to be preserved", sanitized.contains("threads=12"))
        assertTrue("Expected truncation marker", sanitized.contains("[truncated]"))
        assertTrue("Expected final bench summary to be preserved", sanitized.contains("rtime=18.200s"))
    }
}
