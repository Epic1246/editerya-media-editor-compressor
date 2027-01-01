package com.editerya.domain

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CustomCommandTurboCompatibilityTest {

    private fun sample1080pMedia(
        hasAudio: Boolean = true,
        audioCodec: String? = if (hasAudio) "aac" else null,
        audioChannels: Int? = if (hasAudio) 2 else null,
        audioBitrateKbps: Int? = if (hasAudio) 192 else null,
        fps: Double? = 60.0,
        rFrameRate: Double? = 60.0,
        width: Int? = 1920,
        height: Int? = 1080,
        pixFmt: String? = "yuv420p",
        colorTransfer: String? = "bt709",
        colorSpace: String? = "bt709",
        colorPrimaries: String? = "bt709",
        subtitleTracks: List<SubtitleTrackInfo> = emptyList(),
        audioLanguage: String? = null
    ) = MediaInfo(
        uri = Uri.EMPTY,
        fileName = "sample_clip.mp4",
        baseName = "sample_clip",
        extension = "mp4",
        sizeBytes = 50_000_000L,
        durationSec = 60.0,
        videoCodec = "h264",
        width = width,
        height = height,
        pixFmt = pixFmt,
        audioCodec = audioCodec,
        fps = fps,
        rFrameRate = rFrameRate,
        audioBitrateKbps = audioBitrateKbps,
        audioChannels = audioChannels,
        colorTransfer = colorTransfer,
        colorSpace = colorSpace,
        colorPrimaries = colorPrimaries,
        subtitleTracks = subtitleTracks,
        audioLanguage = audioLanguage
    )

    private fun previewCommandFor(media: MediaInfo, config: ModeConfigState): String {
        val outName = FfmpegMath.computeOutputFileName(media, config, TurkishStrings)
        val steps = FfmpegMath.buildFfmpegSteps(
            media = media,
            config = config,
            inputTokenProvider = { "\$IN" },
            outputPath = outName,
            passLogPrefix = "\$PASSDIR/ff2pass",
            strings = TurkishStrings
        )
        return FfmpegMath.formatCommandPreview(steps)
    }

    private fun customConfig(cmd: String) = ModeConfigState(
        mode = ProcessingMode.CUSTOM_COMMAND,
        customCommandInput = cmd
    )

    @Test
    fun editeryaTwoPassDiscordPreviewRoundTripsToMediaCodecTurbo() {
        val media = sample1080pMedia()
        val sourceCfg = ModeConfigState(
            mode = ProcessingMode.DISCORD_20MB,
            codec = VideoCodecOption.H264,
            bitDepth = BitDepthOption.BIT_8,
            fps = FpsOption.FPS_30,
            resolution = ResolutionOption.P720,
            preset = PresetOption.SLOW,
            audioBitrateInput = "128"
        )
        val preview = previewCommandFor(media, sourceCfg)
        val custom = customConfig(preview)

        assertTrue(supportsMedia3HardwareTurbo(media, custom))
        val resolved = CustomCommandTurboCompatibility.resolveTurboConfig(media, custom)
        assertNotNull(resolved)
        assertEquals(ProcessingMode.CUSTOM_SIZE, resolved!!.mode)
        assertEquals(VideoCodecOption.H264, resolved.codec)
        assertEquals(BitDepthOption.BIT_8, resolved.bitDepth)
        assertEquals(FpsOption.FPS_30, resolved.fps)
        assertEquals(ResolutionOption.P720, resolved.resolution)
        assertEquals("128", resolved.audioBitrateInput)
        val mb = FfmpegMath.parsePositiveDouble(resolved.targetMbInput)
        assertNotNull(mb)
        assertTrue("Expected ~20 MB target, got $mb", mb!! in 19.5..20.5)
    }

    @Test
    fun editeryaTwoPassHevc10BitHdrAndVfrPreviewRoundTripsToMediaCodecTurbo() {
        val hdrMedia = sample1080pMedia(
            pixFmt = "yuv420p10le",
            colorTransfer = "smpte2084",
            colorSpace = "bt2020nc",
            colorPrimaries = "bt2020",
            fps = 30.0,
            rFrameRate = 1000.0
        )
        val sourceCfg = ModeConfigState(
            mode = ProcessingMode.WHATSAPP_100MB,
            codec = VideoCodecOption.H265,
            bitDepth = BitDepthOption.BIT_10,
            fps = FpsOption.ORIGINAL,
            resolution = ResolutionOption.ORIGINAL,
            preset = PresetOption.SLOW,
            audioBitrateInput = "128"
        )
        val preview = previewCommandFor(hdrMedia, sourceCfg)
        val custom = customConfig(preview)

        assertTrue(supportsMedia3HardwareTurbo(hdrMedia, custom))
        val resolved = CustomCommandTurboCompatibility.resolveTurboConfig(hdrMedia, custom)!!
        assertEquals(ProcessingMode.CUSTOM_SIZE, resolved.mode)
        assertEquals(VideoCodecOption.H265, resolved.codec)
        assertEquals(BitDepthOption.BIT_10, resolved.bitDepth)
    }

    @Test
    fun editeryaVideoOnlyAndVideoAudioCrfPreviewsRoundTripToMediaCodecTurbo() {
        val media = sample1080pMedia()

        val videoOnlyPreview = previewCommandFor(
            media,
            ModeConfigState(
                mode = ProcessingMode.VIDEO_ONLY_CRF,
                codec = VideoCodecOption.H265,
                bitDepth = BitDepthOption.BIT_10,
                preset = PresetOption.FAST
            )
        )
        val resolvedVideoOnly = CustomCommandTurboCompatibility.resolveTurboConfig(media, customConfig(videoOnlyPreview))
        assertNotNull(resolvedVideoOnly)
        assertEquals(ProcessingMode.VIDEO_ONLY_CRF, resolvedVideoOnly!!.mode)
        assertEquals(VideoCodecOption.H265, resolvedVideoOnly.codec)
        assertEquals(BitDepthOption.BIT_10, resolvedVideoOnly.bitDepth)

        val videoAudioPreview = previewCommandFor(
            media,
            ModeConfigState(
                mode = ProcessingMode.VIDEO_AND_AUDIO_CRF,
                codec = VideoCodecOption.H264,
                bitDepth = BitDepthOption.BIT_8,
                preset = PresetOption.FAST,
                audioBitrateInput = "256"
            )
        )
        val resolvedVideoAudio = CustomCommandTurboCompatibility.resolveTurboConfig(media, customConfig(videoAudioPreview))
        assertNotNull(resolvedVideoAudio)
        assertEquals(ProcessingMode.VIDEO_AND_AUDIO_CRF, resolvedVideoAudio!!.mode)
        assertEquals("256", resolvedVideoAudio.audioBitrateInput)
    }

    @Test
    fun editeryaTrimCrfPreviewRoundTripsWhileLosslessTrimAndSubsAreBlocked() {
        val media = sample1080pMedia(
            audioLanguage = "tur",
            subtitleTracks = listOf(
                SubtitleTrackInfo(
                    globalStreamIndex = 2,
                    subtitleStreamIndex = 0,
                    codec = "mov_text",
                    language = "tur"
                )
            )
        )

        val trimCrfPreview = previewCommandFor(
            media,
            ModeConfigState(
                mode = ProcessingMode.TRIM_VIDEO,
                trimCutStrategy = TrimCutStrategy.PRECISE_REENCODE,
                trimSubMode = TrimSubMode.CRF_AUDIO_AAC,
                trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES,
                startTimeInput = "00:10",
                endTimeInput = "00:35",
                codec = VideoCodecOption.H264,
                resolution = ResolutionOption.P720,
                fps = FpsOption.FPS_30,
                audioBitrateInput = "192",
                preserveSubtitles = false
            )
        )
        val resolvedTrim = CustomCommandTurboCompatibility.resolveTurboConfig(media, customConfig(trimCrfPreview))
        assertNotNull(resolvedTrim)
        assertEquals(ProcessingMode.TRIM_VIDEO, resolvedTrim!!.mode)
        assertEquals(TrimSubMode.CRF_AUDIO_AAC, resolvedTrim.trimSubMode)
        assertEquals(ResolutionOption.P720, resolvedTrim.resolution)
        assertEquals(FpsOption.FPS_30, resolvedTrim.fps)
        assertEquals(10.0, FfmpegMath.parseTimestampToSeconds(resolvedTrim.startTimeInput)!!, 0.001)
        assertEquals(35.0, FfmpegMath.parseTimestampToSeconds(resolvedTrim.endTimeInput)!!, 0.001)

        // Lossless trim (-c:v copy) must NOT offer MediaCodec switch
        val losslessTrimPreview = previewCommandFor(
            media,
            ModeConfigState(
                mode = ProcessingMode.TRIM_VIDEO,
                trimSubMode = TrimSubMode.FULL_LOSSLESS,
                startTimeInput = "00:10",
                endTimeInput = "00:35"
            )
        )
        assertFalse(supportsMedia3HardwareTurbo(media, customConfig(losslessTrimPreview)))

        // Trim CRF with preserved subtitles maps 0:s and must NOT offer MediaCodec switch
        val trimWithSubsPreview = previewCommandFor(
            media,
            ModeConfigState(
                mode = ProcessingMode.TRIM_VIDEO,
                trimSubMode = TrimSubMode.CRF_AUDIO_AAC,
                startTimeInput = "00:10",
                endTimeInput = "00:35",
                preserveSubtitles = true
            )
        )
        assertFalse(supportsMedia3HardwareTurbo(media, customConfig(trimWithSubsPreview)))
    }

    @Test
    fun editeryaRemuxAudioOnlyExtractAndSubtitlesPreviewsAreBlockedForMediaCodec() {
        val media = sample1080pMedia()

        val remuxPreview = previewCommandFor(media, ModeConfigState(mode = ProcessingMode.REMUX_FORMAT))
        val audioOnlyPreview = previewCommandFor(media, ModeConfigState(mode = ProcessingMode.AUDIO_ONLY_AAC))
        val extractPreview = previewCommandFor(media, ModeConfigState(mode = ProcessingMode.EXTRACT_AUDIO))
        val hardsubPreview = previewCommandFor(
            media,
            ModeConfigState(
                mode = ProcessingMode.EMBED_SUBTITLES,
                subtitleEmbedMode = SubtitleEmbedMode.HARDSUB,
                subtitleCues = listOf(SubtitleCue(1L, 0.0, 2.0, "Hello"))
            )
        )

        assertFalse(supportsMedia3HardwareTurbo(media, customConfig(remuxPreview)))
        assertFalse(supportsMedia3HardwareTurbo(media, customConfig(audioOnlyPreview)))
        assertFalse(supportsMedia3HardwareTurbo(media, customConfig(extractPreview)))
        assertFalse(supportsMedia3HardwareTurbo(media, customConfig(hardsubPreview)))
    }

    @Test
    fun handwrittenCompatibleCustomCommandsEnableMediaCodecSwitch() {
        val media = sample1080pMedia()
        val portrait = sample1080pMedia(width = 1080, height = 1920)
        val silent = sample1080pMedia(hasAudio = false)

        val basicCrf = customConfig("ffmpeg -i input.mp4 -c:v libx264 -crf 23 -preset fast -c:a aac -b:a 128k out.mp4")
        val singlePassBitrate = customConfig("ffmpeg -i input.mp4 -c:v libx264 -b:v 2500k -c:a aac -b:a 128k out.mp4")
        val hevc10Copy = customConfig("ffmpeg -i input.mp4 -c:v libx265 -crf 20 -pix_fmt yuv420p10le -c:a copy out.mp4")
        val scaledFps = customConfig("ffmpeg -i input.mp4 -vf \"scale=-2:720,fps=30\" -c:v libx264 -crf 21 -c:a aac -b:a 128k out.mp4")
        val portraitScale = customConfig("ffmpeg -i input.mp4 -vf scale=720:-2 -c:v libx264 -crf 20 -c:a copy out.mp4")
        val silentAn = customConfig("ffmpeg -i input.mp4 -c:v libx264 -crf 20 -an out.mp4")

        assertTrue(supportsMedia3HardwareTurbo(media, basicCrf))
        assertTrue(supportsMedia3HardwareTurbo(media, singlePassBitrate))
        assertTrue(supportsMedia3HardwareTurbo(media, hevc10Copy))

        val scaledResolved = CustomCommandTurboCompatibility.resolveTurboConfig(media, scaledFps)
        assertNotNull(scaledResolved)
        assertEquals(ProcessingMode.TRIM_VIDEO, scaledResolved!!.mode)
        assertEquals(ResolutionOption.P720, scaledResolved.resolution)
        assertEquals(FpsOption.FPS_30, scaledResolved.fps)

        val portraitResolved = CustomCommandTurboCompatibility.resolveTurboConfig(portrait, portraitScale)
        assertNotNull(portraitResolved)
        assertEquals(ResolutionOption.P720, portraitResolved!!.resolution)

        assertTrue(supportsMedia3HardwareTurbo(silent, silentAn))
    }

    @Test
    fun ffmpegSpecificBlockersHideMediaCodecSwitchBox() {
        val media = sample1080pMedia()

        val blockers = listOf(
            // FFmpeg-only video filters
            "ffmpeg -i input.mp4 -vf \"crop=640:480:0:0\" -c:v libx264 out.mp4",
            "ffmpeg -i input.mp4 -vf \"transpose=1\" -c:v libx264 out.mp4",
            "ffmpeg -i input.mp4 -vf \"hflip\" -c:v libx264 out.mp4",
            "ffmpeg -i input.mp4 -vf \"eq=brightness=0.1:contrast=1.2\" -c:v libx264 out.mp4",
            "ffmpeg -i input.mp4 -vf \"unsharp=5:5:1.0\" -c:v libx264 out.mp4",
            "ffmpeg -i input.mp4 -vf \"libplacebo=tonemapping=bt.2390\" -c:v libx264 out.mp4",
            "ffmpeg -i input.mp4 -vf \"zscale=t=linear,tonemap=hable\" -c:v libx264 out.mp4",
            "ffmpeg -i input.mp4 -vf \"subtitles=subs.srt\" -c:v libx264 out.mp4",
            // Non-standard scale or upscaling
            "ffmpeg -i input.mp4 -vf \"scale=500:500\" -c:v libx264 out.mp4",
            "ffmpeg -i input.mp4 -vf \"scale=-2:2160\" -c:v libx264 out.mp4",
            // Complex filtergraph / multi-input
            "ffmpeg -i input.mp4 -i logo.png -filter_complex \"overlay=10:10\" -c:v libx264 out.mp4",
            // Audio filters / non-AAC audio / audio stripping on audio-bearing video
            "ffmpeg -i input.mp4 -c:v libx264 -af \"volume=2.0\" -c:a aac out.mp4",
            "ffmpeg -i input.mp4 -c:v libx264 -af \"loudnorm\" -c:a aac out.mp4",
            "ffmpeg -i input.mp4 -c:v libx264 -c:a libopus -b:a 128k out.mp4",
            "ffmpeg -i input.mp4 -c:v libx264 -c:a libmp3lame -b:a 192k out.mp4",
            "ffmpeg -i input.mp4 -c:v libx264 -an out.mp4",
            "ffmpeg -i input.mp4 -c:v libx264 -c:a aac -ac 1 out.mp4",
            "ffmpeg -i input.mp4 -c:v libx264 -c:a aac -ar 22050 out.mp4",
            // Non-H264/H265 codecs & stream copy & audio-only
            "ffmpeg -i input.mp4 -c:v libvpx-vp9 -crf 30 -b:v 0 out.webm",
            "ffmpeg -i input.mp4 -c:v libaom-av1 -crf 30 out.mp4",
            "ffmpeg -i input.mp4 -c copy out.mp4",
            "ffmpeg -i input.mp4 -c:v copy -c:a aac out.mp4",
            "ffmpeg -i input.mp4 -vn -c:a libmp3lame -b:a 192k audio.mp3",
            // Non-MP4 containers & GIF chain
            "ffmpeg -i input.mp4 -c:v libx264 -crf 22 out.mkv",
            "ffmpeg -i input.mp4 -vf \"fps=15,scale=480:-1:flags=lanczos,palettegen\" palette.png\n" +
                "ffmpeg -i input.mp4 -i palette.png -filter_complex \"fps=15,scale=480:-1:flags=lanczos[x];[x][1:v]paletteuse\" anim.gif",
            // Non-30fps frame rate
            "ffmpeg -i input.mp4 -c:v libx264 -crf 22 -r 24 out.mp4",
            "ffmpeg -i input.mp4 -c:v libx264 -crf 22 -vf \"fps=15\" out.mp4",
            // Lossless CRF 0, 10-bit H.264, FFmpeg-only encoder tuning
            "ffmpeg -i input.mp4 -c:v libx264 -crf 0 out.mp4",
            "ffmpeg -i input.mp4 -c:v libx264 -pix_fmt yuv420p10le out.mp4",
            "ffmpeg -i input.mp4 -c:v libx264 -crf 20 -tune animation out.mp4",
            "ffmpeg -i input.mp4 -c:v libx265 -crf 20 -x265-params aq-mode=3:psy-rd=2.0 out.mp4",
            "ffmpeg -i input.mp4 -c:v libx264 -crf 20 -metadata title=\"Demo\" out.mp4",
            // FFprobe / info queries
            "ffprobe -v error -show_streams input.mp4",
            "ffmpeg -version"
        )

        for (cmd in blockers) {
            val resolved = CustomCommandTurboCompatibility.resolveTurboConfig(media, customConfig(cmd))
            assertNull("Expected blocker to return null for: $cmd", resolved)
            assertFalse("Expected supportsMedia3HardwareTurbo=false for: $cmd", supportsMedia3HardwareTurbo(media, customConfig(cmd)))
        }
    }
}
