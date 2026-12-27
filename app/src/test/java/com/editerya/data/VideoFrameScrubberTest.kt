package com.editerya.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoFrameScrubberTest {

    @Test
    fun `clampPreviewSec guards bounds and invalid values`() {
        assertEquals(0.0, TrimPreviewMath.clampPreviewSec(-5.0, 30.0), 0.0001)
        assertEquals(0.0, TrimPreviewMath.clampPreviewSec(Double.NaN, 30.0), 0.0001)
        assertEquals(0.0, TrimPreviewMath.clampPreviewSec(Double.POSITIVE_INFINITY, 30.0), 0.0001)
        assertEquals(29.75, TrimPreviewMath.clampPreviewSec(30.0, 30.0), 0.0001)
        assertEquals(29.75, TrimPreviewMath.clampPreviewSec(99.0, 30.0), 0.0001)
        assertEquals(12.4, TrimPreviewMath.clampPreviewSec(12.4, 30.0), 0.0001)
        assertEquals(0.0, TrimPreviewMath.clampPreviewSec(0.15, 0.2), 0.0001)
        assertEquals(42.5, TrimPreviewMath.clampPreviewSec(42.5, null), 0.0001)
    }

    @Test
    fun `scrubBucketMs scales with duration and clamps to 100ms-1000ms`() {
        assertEquals(250L, TrimPreviewMath.scrubBucketMs(null))
        assertEquals(100L, TrimPreviewMath.scrubBucketMs(6.0))
        assertEquals(500L, TrimPreviewMath.scrubBucketMs(60.0))
        assertEquals(1_000L, TrimPreviewMath.scrubBucketMs(7200.0))
    }

    @Test
    fun `scrubToleranceMs scales with duration and clamps to 1200ms-12000ms`() {
        assertEquals(3_000L, TrimPreviewMath.scrubToleranceMs(null))
        assertEquals(1_200L, TrimPreviewMath.scrubToleranceMs(10.0))
        assertEquals(3_333L, TrimPreviewMath.scrubToleranceMs(60.0))
        assertEquals(12_000L, TrimPreviewMath.scrubToleranceMs(3600.0))
    }

    @Test
    fun `quantizeBucketMs snaps to nearest bucket boundary`() {
        assertEquals(0L, TrimPreviewMath.quantizeBucketMs(0.0, 500L))
        assertEquals(500L, TrimPreviewMath.quantizeBucketMs(0.26, 500L))
        assertEquals(0L, TrimPreviewMath.quantizeBucketMs(0.24, 500L))
        assertEquals(12_350L, TrimPreviewMath.quantizeBucketMs(12.341, 50L))
        assertEquals(12_400L, TrimPreviewMath.quantizeBucketMs(12.389, 50L))
    }

    @Test
    fun `computePrewarmTimestamps generates strictly interior ascending points`() {
        assertTrue(TrimPreviewMath.computePrewarmTimestamps(null).isEmpty())
        assertTrue(TrimPreviewMath.computePrewarmTimestamps(0.8).isEmpty())

        val samples60s = TrimPreviewMath.computePrewarmTimestamps(60.0, maxSamples = 24)
        assertEquals(24, samples60s.size)
        assertTrue(samples60s.first() > 0.0)
        assertTrue(samples60s.last() <= 59.75)
        for (i in 1 until samples60s.size) {
            assertTrue(samples60s[i] > samples60s[i - 1])
        }

        val samplesShort = TrimPreviewMath.computePrewarmTimestamps(3.0, maxSamples = 24)
        assertEquals(6, samplesShort.size)
    }

    @Test
    fun `findNearestCachedKey selects closest key within tolerance`() {
        val keys = listOf(2_000L, 5_000L, 10_000L, 15_000L)
        assertEquals(5_000L, TrimPreviewMath.findNearestCachedKey(5_000L, keys, 2_000L))
        assertEquals(5_000L, TrimPreviewMath.findNearestCachedKey(6_400L, keys, 2_000L))
        assertEquals(10_000L, TrimPreviewMath.findNearestCachedKey(8_100L, keys, 2_000L))
        assertNull(TrimPreviewMath.findNearestCachedKey(20_000L, keys, 2_000L))
        assertNull(TrimPreviewMath.findNearestCachedKey(5_000L, emptyList(), 2_000L))
    }

    @Test
    fun `buildFfmpegThumbArgs uses fast keyframe seek and 256px fast_bilinear for FAST_SCRUB`() {
        val args = TrimPreviewMath.buildFfmpegThumbArgs(
            safPath = "saf:123",
            sec = 12.345,
            outputPath = "/tmp/thumb.jpg",
            fastScrub = true
        ).toList()

        val noAccIdx = args.indexOf("-noaccurate_seek")
        val ssIdx = args.indexOf("-ss")
        val inputIdx = args.indexOf("-i")
        assertTrue("Expected -noaccurate_seek before -ss", noAccIdx in 0 until ssIdx)
        assertTrue("Expected -ss before -i", ssIdx in 0 until inputIdx)
        assertEquals("12.345", args[ssIdx + 1])
        assertEquals("scale='min(256,iw)':-2:flags=fast_bilinear", args[args.indexOf("-vf") + 1])
        assertEquals("8", args[args.indexOf("-q:v") + 1])
        assertEquals("2", args[args.indexOf("-threads") + 1])
        assertTrue(args.contains("-an") && args.contains("-sn") && args.contains("-dn"))
    }

    @Test
    fun `buildFfmpegThumbArgs uses accurate seek and 480px quality 4 for EXACT_CRISP`() {
        val args = TrimPreviewMath.buildFfmpegThumbArgs(
            safPath = "saf:456",
            sec = 7.5,
            outputPath = "/tmp/crisp.jpg",
            fastScrub = false
        ).toList()

        assertFalse("EXACT_CRISP must not use -noaccurate_seek", args.contains("-noaccurate_seek"))
        assertEquals("7.500", args[args.indexOf("-ss") + 1])
        assertEquals("scale='min(480,iw)':-2:flags=fast_bilinear", args[args.indexOf("-vf") + 1])
        assertEquals("4", args[args.indexOf("-q:v") + 1])
        assertEquals("2", args[args.indexOf("-threads") + 1])
    }

    @Test
    fun `computeInterleavedPrewarmOrder visits edges and bisection midpoints preserving all samples`() {
        val ascending = TrimPreviewMath.computePrewarmTimestamps(120.0, maxSamples = 24)
        val ordered = TrimPreviewMath.computeInterleavedPrewarmOrder(ascending)

        assertEquals(ascending.size, ordered.size)
        assertEquals(ascending.toSet(), ordered.toSet())
        assertEquals(ascending.first(), ordered[0], 0.0001)
        assertEquals(ascending.last(), ordered[1], 0.0001)
        // Third sample is the global midpoint (~50%) so all timeline regions warm up immediately
        val midIdx = (1 + (ascending.size - 2)) ushr 1
        assertEquals(ascending[midIdx], ordered[2], 0.0001)
    }

    @Test
    fun `FfmpegPreviewMath computes exact 2s start and end snippet windows`() {
        val (s1, e1) = FfmpegPreviewMath.computeStartSnippetRange(startSec = 10.0, durationSec = 60.0)
        assertEquals(10.0, s1, 0.001)
        assertEquals(12.0, e1, 0.001)

        // Clamped near video end
        val (s2, e2) = FfmpegPreviewMath.computeStartSnippetRange(startSec = 59.2, durationSec = 60.0)
        assertEquals(59.2, s2, 0.001)
        assertEquals(60.0, e2, 0.001)

        // End snippet: 2 seconds BEFORE the end mark
        val (es1, ee1) = FfmpegPreviewMath.computeEndSnippetRange(endSec = 25.5, durationSec = 60.0)
        assertEquals(23.5, es1, 0.001)
        assertEquals(25.5, ee1, 0.001)

        // Clamped near 0.0 when end < 2s
        val (es2, ee2) = FfmpegPreviewMath.computeEndSnippetRange(endSec = 1.2, durationSec = 60.0)
        assertEquals(0.0, es2, 0.001)
        assertEquals(1.2, ee2, 0.001)
    }

    @Test
    fun `FfmpegPreviewMath builds ultrafast universally playable segment args with and without audio`() {
        val withAudio = FfmpegPreviewMath.buildPreviewSegmentArgs(
            safPath = "saf:99",
            startSec = 12.5,
            durationSec = 2.0,
            hasAudio = true,
            outputPath = "/tmp/seg.mp4",
            isCompactSquarePreview = true
        ).toList()

        assertTrue(withAudio.indexOf("-ss") in 0 until withAudio.indexOf("-i"))
        assertEquals("12.500", withAudio[withAudio.indexOf("-ss") + 1])
        assertEquals("2.000", withAudio[withAudio.indexOf("-t") + 1])
        assertEquals("libx264", withAudio[withAudio.indexOf("-c:v") + 1])
        assertEquals("ultrafast", withAudio[withAudio.indexOf("-preset") + 1])
        assertEquals("yuv420p", withAudio[withAudio.indexOf("-pix_fmt") + 1])
        assertEquals("aac", withAudio[withAudio.indexOf("-c:a") + 1])
        assertFalse(withAudio.contains("-an"))

        val silent = FfmpegPreviewMath.buildPreviewSegmentArgs(
            safPath = "saf:100",
            startSec = 0.0,
            durationSec = 4.5,
            hasAudio = false,
            outputPath = "/tmp/seg_silent.mp4",
            isCompactSquarePreview = false
        ).toList()

        assertTrue(silent.contains("-an"))
        assertFalse(silent.contains("-c:a"))
        assertEquals("scale='min(640,iw)':-2:flags=fast_bilinear", silent[silent.indexOf("-vf") + 1])
    }

    @Test
    fun `FfmpegPreviewMath builds fast audio-only AAC args and classifies 3-tier preview mode`() {
        val audioOnlyArgs = FfmpegPreviewMath.buildPreviewAudioOnlyArgs(
            safPath = "saf:202",
            startSec = 42.25,
            durationSec = 12.0,
            outputPath = "/tmp/aud_1.m4a"
        ).toList()

        assertTrue(audioOnlyArgs.indexOf("-ss") in 0 until audioOnlyArgs.indexOf("-i"))
        assertEquals("42.250", audioOnlyArgs[audioOnlyArgs.indexOf("-ss") + 1])
        assertEquals("12.000", audioOnlyArgs[audioOnlyArgs.indexOf("-t") + 1])
        assertTrue("Audio-only preview must skip video decoding/encoding", audioOnlyArgs.contains("-vn"))
        assertFalse("Audio-only preview must never invoke libx264", audioOnlyArgs.contains("libx264"))
        assertEquals("aac", audioOnlyArgs[audioOnlyArgs.indexOf("-c:a") + 1])
        assertEquals("96k", audioOnlyArgs[audioOnlyArgs.indexOf("-b:a") + 1])
        assertEquals("2", audioOnlyArgs[audioOnlyArgs.indexOf("-ac") + 1])
        assertEquals("0", audioOnlyArgs[audioOnlyArgs.indexOf("-use_editlist") + 1])

        // MKV + HEVC + DTS/EAC3 (only audio incompatible) -> AUDIO_ONLY_FFMPEG (keeps fast HW video!)
        val audioOnlyReport = com.editerya.domain.Media3CompatibilityReport(
            issueKind = com.editerya.domain.Media3IssueKind.AUDIO_INCOMPATIBLE,
            requiresImmediateRecovery = true,
            containerName = "MKV",
            videoCodecName = "HEVC",
            audioCodecName = "DTS",
            audioIssueTag = "DTS"
        )
        assertEquals(
            PreviewPlaybackMode.AUDIO_ONLY_FFMPEG,
            FfmpegPreviewMath.resolvePreviewPlaybackMode(
                hasVideo = true,
                hasAudio = true,
                extension = "mkv",
                report = audioOnlyReport
            )
        )
        // Silent file with no audio stays DIRECT_MEDIA3
        assertEquals(
            PreviewPlaybackMode.DIRECT_MEDIA3,
            FfmpegPreviewMath.resolvePreviewPlaybackMode(
                hasVideo = true,
                hasAudio = false,
                extension = "mkv",
                report = audioOnlyReport
            )
        )
        // Unsupported container (even if only audioIssue triggered) -> FULL_FFMPEG
        assertEquals(
            PreviewPlaybackMode.FULL_FFMPEG,
            FfmpegPreviewMath.resolvePreviewPlaybackMode(
                hasVideo = true,
                hasAudio = true,
                extension = "wmv",
                report = audioOnlyReport.copy(containerIssueTag = "WMV")
            )
        )
        // Incompatible video -> FULL_FFMPEG
        val videoBadReport = audioOnlyReport.copy(
            issueKind = com.editerya.domain.Media3IssueKind.VIDEO_INCOMPATIBLE,
            videoIssueTag = "H.264 10bit",
            audioIssueTag = null
        )
        assertEquals(
            PreviewPlaybackMode.FULL_FFMPEG,
            FfmpegPreviewMath.resolvePreviewPlaybackMode(
                hasVideo = true,
                hasAudio = true,
                extension = "mkv",
                report = videoBadReport
            )
        )
        // Fully compatible -> DIRECT_MEDIA3
        val okReport = audioOnlyReport.copy(
            issueKind = com.editerya.domain.Media3IssueKind.COMPATIBLE,
            requiresImmediateRecovery = false,
            audioIssueTag = null
        )
        assertEquals(
            PreviewPlaybackMode.DIRECT_MEDIA3,
            FfmpegPreviewMath.resolvePreviewPlaybackMode(
                hasVideo = true,
                hasAudio = true,
                extension = "mp4",
                report = okReport
            )
        )
    }
}
