package com.editerya.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomFfmpegParserTest {

    private fun buildSamplePlan(
        paste: String,
        isPreview: Boolean = false,
        inputTokenProvider: () -> String
    ): CustomCommandPlan = CustomFfmpegParser.buildPlan(
        rawCommand = paste,
        mediaFileName = "VID_20261123_194200.mkv",
        mediaExtension = "mkv",
        mediaDurationSec = 60.0,
        workDirPath = "/cache/work",
        defaultOutputFileName = "cikti.mp4",
        inputTokenProvider = inputTokenProvider,
        isPreview = isPreview
    )

    @Test
    fun parsesMarkdownTwoPassWithMp4NullAndProse() {
        val paste = """
            İşte videonuzu 2 geçişte sıkıştıran FFmpeg komutu:
            ```bash
            # Pass 1: Video analizi
            $ ffmpeg -y -i input.mp4 \
              -c:v libx264 -b:v 2600k -pass 1 -an -movflags +faststart -f mp4 /dev/null && \
            # Pass 2: Final encode
            $ ffmpeg -i input.mp4 \
              -c:v libx264 -b:v 2600k -pass 2 -c:a aac -b:a 128k output.mp4 # final çıktı
            ```
            Bu komut 2 geçişte işlem yapar.
        """.trimIndent()

        var tokenIdx = 0
        val plan = buildSamplePlan(paste) { "saf_${++tokenIdx}" }

        assertEquals(2, plan.steps.size)
        assertTrue(plan.adaptations.strippedMarkdownOrProse)
        assertTrue(plan.adaptations.joinedMultiline)
        assertTrue(plan.adaptations.autoConfiguredTwoPassLogs)
        assertEquals(2, plan.adaptations.autoBoundInputsCount)

        val s1 = plan.steps[0].args
        assertTrue(s1.contains("saf_1"))
        assertTrue(s1.contains("-passlogfile"))
        assertTrue(s1.contains("/cache/work/ffmpeg2pass"))
        // `-f mp4` on `/dev/null` must be rewritten to `-f null` and `-movflags` removed
        assertFalse(s1.contains("mp4"))
        assertFalse(s1.contains("-movflags"))
        assertEquals("/dev/null", s1.last())
        assertTrue(plan.steps[0].isNullOutputOnly)

        val s2 = plan.steps[1].args
        assertEquals("-y", s2.first())
        assertTrue(s2.contains("saf_2"))
        assertTrue(s2.contains("-passlogfile"))
        assertEquals("/cache/work/output.mp4", s2.last())
        assertEquals("output.mp4", plan.primaryFinalOutputName)
    }

    @Test
    fun parsesWindowsCmdTwoPassX265WithCaretNulPathsAndDelCleanup() {
        val paste = """
            ffmpeg -y -i "C:\Users\user\Videos\my clip.mp4" ^
              -c:v libx265 -b:v 1800k -x265-params pass=1 -an -f mp4 NUL
            ffmpeg -i "C:\Users\user\Videos\my clip.mp4" ^
              -c:v libx265 -b:v 1800k -x265-params pass=2 -c:a aac -b:a 128k "C:\Users\user\Desktop\final_video.mp4"
            del x265_2pass.log*
        """.trimIndent()

        var tokenIdx = 0
        val plan = buildSamplePlan(paste) { "saf_${++tokenIdx}" }

        assertEquals(2, plan.steps.size)
        assertTrue(plan.adaptations.mappedWindowsNull)
        assertTrue(plan.adaptations.autoConfiguredTwoPassLogs)
        assertEquals(1, plan.adaptations.ignoredShellCleanupCount)

        val s1 = plan.steps[0].args
        assertEquals("/dev/null", s1.last())
        assertTrue(s1.any { it.contains("pass=1") && it.contains("stats=/cache/work/x265_2pass.log") })

        val s2 = plan.steps[1].args
        assertTrue(s2.any { it.contains("pass=2") && it.contains("stats=/cache/work/x265_2pass.log") })
        assertEquals("/cache/work/final_video.mp4", s2.last())
        assertEquals("final_video.mp4", plan.primaryFinalOutputName)
    }

    @Test
    fun parsesTwoStepPaletteGifPreservingIntermediateInput() {
        val paste = """
            ffmpeg -i video.mov -vf "fps=15,scale=480:-1:flags=lanczos,palettegen" palette.png
            ffmpeg -i video.mov -i palette.png -filter_complex "fps=15,scale=480:-1:flags=lanczos[x];[x][1:v]paletteuse" anim.gif
        """.trimIndent()

        var tokenIdx = 0
        val plan = buildSamplePlan(paste) { "saf_${++tokenIdx}" }

        assertEquals(2, plan.steps.size)
        assertTrue("palette.png" in plan.consumedIntermediateFiles)
        assertEquals("anim.gif", plan.primaryFinalOutputName)

        val s2 = plan.steps[1].args
        val firstInputIdx = s2.indexOf("-i")
        val secondInputIdx = s2.lastIndexOf("-i")
        assertEquals("saf_2", s2[firstInputIdx + 1])
        assertEquals("/cache/work/palette.png", s2[secondInputIdx + 1])
        assertEquals("/cache/work/anim.gif", s2.last())
    }

    @Test
    fun parsesShellVariablesLavfiAndRedirections() {
        val paste = """
            VBIT="1400k"
            OUT="clean_out.mp4"
            ffmpeg -i source.mp4 -f lavfi -i anullsrc=r=44100:cl=stereo -c:v libx264 -b:v ${'$'}VBIT -shortest "${'$'}OUT" 2>&1
        """.trimIndent()

        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        assertTrue(args.contains("1400k"))
        assertTrue(args.contains("anullsrc=r=44100:cl=stereo"))
        assertFalse(args.contains("2>&1"))
        assertEquals("/cache/work/clean_out.mp4", args.last())
    }

    @Test
    fun parsesFlagsOnlySnippetByAutoAddingInputAndOutput() {
        val paste = "-c:v libx264 -crf 23 -vf scale=720:-2"
        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        assertTrue(args.contains("-i"))
        assertTrue(args.contains("saf_1"))
        assertEquals("/cache/work/cikti.mp4", args.last())
        assertEquals("cikti.mp4", plan.adaptations.autoAddedOutputFileName)
    }

    @Test
    fun parsesMultipleOutputsAndTrimsDurationAccurately() {
        val paste = "ffmpeg -ss 00:00:10 -to 00:00:25 -i input.mp4 -an -c:v copy v_only.mp4 -vn -c:a libmp3lame a_only.mp3"
        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        assertEquals(listOf("v_only.mp4", "a_only.mp3"), plan.steps[0].outputFileNames)
        assertEquals(15.0, plan.steps[0].expectedDurationSec ?: -1.0, 0.01)
    }

    @Test
    fun stripsRawAiProseMentioningFfmpegWithoutMarkdownFences() {
        val paste = """
            İşte videonuzu küçülten FFmpeg komutu:
            1. Aşama (Pass 1):
            time ffmpeg -y -i <input.mp4> -c:v libx264 -b:v 1500k -pass 1 -an -f mp4 /dev/null
            2. Aşama (Pass 2):
            ffmpeg -i [input.mp4] -c:v libx264 -b:v 1500k -pass 2 -c:a aac [kucuk_video.mp4]
            Bu FFmpeg komutu en iyi kaliteyi verir.
        """.trimIndent()

        var idx = 0
        val plan = buildSamplePlan(paste) { "saf_${++idx}" }

        assertEquals(2, plan.steps.size)
        assertTrue(plan.adaptations.strippedMarkdownOrProse)
        assertEquals("kucuk_video.mp4", plan.primaryFinalOutputName)
        assertEquals("/cache/work/kucuk_video.mp4", plan.steps[1].args.last())
    }

    @Test
    fun handlesCurlyQuotesAndTypographicDashes() {
        val paste = "ffmpeg –i “my video.mp4” —vf “scale=1280:-2” –c:v libx264 –crf 24 “clean.mp4”"
        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        assertTrue(args.contains("-i"))
        assertTrue(args.contains("saf_1"))
        assertTrue(args.contains("-vf"))
        assertTrue(args.contains("scale=1280:-2"))
        assertTrue(args.contains("-crf"))
        assertEquals("/cache/work/clean.mp4", args.last())
    }

    @Test
    fun ignoresMarkdownBulletExplanationsAfterCommand() {
        val paste = """
            ffmpeg -i clip.mp4 -c:v libx264 -crf 20 out.mp4
            - Uses H.264 for universal playback
            - Keeps crisp visual quality
        """.trimIndent()

        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        assertFalse(args.contains("-"))
        assertFalse(args.contains("Uses"))
        assertEquals("/cache/work/out.mp4", args.last())
    }

    @Test
    fun previewModeDetectsPassLogfileRewriteAccurately() {
        val paste = "ffmpeg -y -i clip.mp4 -c:v libx264 -b:v 1500k -pass 1 -passlogfile /tmp/custom -an -f null /dev/null"
        val previewPlan = CustomFfmpegParser.buildPlan(
            rawCommand = paste,
            mediaFileName = "clip.mp4",
            mediaExtension = "mp4",
            mediaDurationSec = 60.0,
            workDirPath = "",
            defaultOutputFileName = "cikti.mp4",
            inputTokenProvider = { "\$IN" },
            isPreview = true
        )
        assertTrue(previewPlan.adaptations.autoConfiguredTwoPassLogs)
        assertTrue(previewPlan.steps[0].args.contains("custom"))
    }

    @Test
    fun extractsInlineBacktickCommandFromProse() {
        val paste = "Videoyu küçültmek için `ffmpeg -i video.mp4 -c:v libx264 -crf 25 kucuk.mp4` komutunu çalıştırabilirsin."
        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        assertTrue(plan.adaptations.strippedMarkdownOrProse)
        assertEquals("kucuk.mp4", plan.primaryFinalOutputName)
        assertEquals("/cache/work/kucuk.mp4", plan.steps[0].args.last())
    }

    @Test
    fun skipsNonFfmpegInstallCodeBlockAndPicksFfmpegBlock() {
        val paste = """
            Önce FFmpeg kur:
            ```bash
            brew install ffmpeg
            ```
            Sonra dönüştür:
            ~~~bash
            ffmpeg -i input.mp4 -c:v libx264 -crf 22 sonuc.mp4
            ~~~
        """.trimIndent()

        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        assertTrue(plan.adaptations.strippedMarkdownOrProse)
        assertEquals("sonuc.mp4", plan.primaryFinalOutputName)
        assertFalse(plan.steps[0].args.contains("brew"))
    }

    @Test
    fun adaptsDesktopNvencCudaAndFdkAacCommandToAndroidGpl() {
        val paste = """
            ffmpeg -hwaccel cuda -hwaccel_output_format cuda -i input.mp4 \
              -vf "hwupload_cuda,scale_cuda=1280:-2,hwdownload" \
              -c:v h264_nvenc -preset p5 -rc vbr -cq 22 -spatial-aq 1 \
              -c:a libfdk_aac -vbr 4 output.mp4
        """.trimIndent()

        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        assertTrue(plan.adaptations.adaptedDesktopCodecCount > 0)
        val args = plan.steps[0].args
        assertFalse(args.contains("-hwaccel"))
        assertFalse(args.contains("-hwaccel_output_format"))
        assertFalse(args.contains("-rc"))
        assertFalse(args.contains("-spatial-aq"))
        assertFalse(args.contains("-cq"))
        assertFalse(args.contains("-vbr"))
        assertTrue(args.contains("libx264"))
        assertTrue(args.contains("slow"))
        assertTrue(args.contains("-crf"))
        assertTrue(args.contains("22"))
        assertTrue(args.contains("scale=1280:-2"))
        assertTrue(args.contains("aac"))
        assertTrue(args.contains("192k"))
        assertEquals("/cache/work/output.mp4", args.last())
    }

    @Test
    fun repairsMobileKeyboardSpacesCasingDoubleDashEqualsTurkishCommasAndUnits() {
        val paste = "\u200BFFmpeg - I input.mp4 --C: v libx264 -CRF=23,5 -Preset=fast -fps 29,97 -b: a 128 kbps -ss 00: 00: 05,5 -faststart out.mp4."
        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        assertTrue(plan.adaptations.fixedSyntaxOrTyposCount > 0)
        val args = plan.steps[0].args
        assertTrue(args.contains("-i"))
        assertTrue(args.contains("saf_1"))
        assertTrue(args.contains("-c:v"))
        assertTrue(args.contains("libx264"))
        assertTrue(args.contains("-crf"))
        assertTrue(args.contains("23.5"))
        assertTrue(args.contains("-preset"))
        assertTrue(args.contains("fast"))
        assertTrue(args.contains("-r"))
        assertTrue(args.contains("29.97"))
        assertTrue(args.contains("-b:a"))
        assertTrue(args.contains("128k"))
        assertTrue(args.contains("-ss"))
        assertTrue(args.contains("00:00:05.5"))
        assertTrue(args.contains("-movflags"))
        assertTrue(args.contains("+faststart"))
        assertEquals("/cache/work/out.mp4", args.last())
        assertEquals(54.5, plan.steps[0].expectedDurationSec ?: -1.0, 0.05)
    }

    @Test
    fun handlesOmittedInputFlagUnquotedSpacesAndUnquotedFilterCommas() {
        val paste = "ffmpeg my raw video.mp4 -vf scale=1280:-2, fps=30 -c:v x264 -o yeni sonuc.mp4"
        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        assertEquals(listOf("-y", "-i", "saf_1", "-vf", "scale=1280:-2,fps=30", "-c:v", "libx264", "/cache/work/yeni sonuc.mp4"), args)
        assertEquals("yeni sonuc.mp4", plan.primaryFinalOutputName)
    }

    @Test
    fun recoversFromMissingFilenameAfterInputFlagAndUnclosedQuote() {
        val paste = """ffmpeg -i -vf "scale=720:-2,fps=30 -c:v libx264 -crf 24 out.mp4"""
        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        assertEquals(listOf("-y", "-i", "saf_1", "-vf", "scale=720:-2,fps=30", "-c:v", "libx264", "-crf", "24", "/cache/work/out.mp4"), args)
    }

    @Test
    fun parsesBashForLoopWithFilenameStemExpansion() {
        val paste = """for f in *.mp4; do ffmpeg -i "${'$'}f" -c:v libx264 -crf 23 "${'$'}{f%.*}_small.mp4"; done"""
        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        assertEquals("VID_20261123_194200_small.mp4", plan.primaryFinalOutputName)
        assertEquals("/cache/work/VID_20261123_194200_small.mp4", plan.steps[0].args.last())
    }

    @Test
    fun preservesNegativeStreamSpecifiersAndSseofValues() {
        val paste = "ffmpeg -sseof -00:00:10 -i input.mp4 -map 0 -map -0:s? -map -0:a -c:v copy clip.mp4"
        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        val sseofIdx = args.indexOf("-sseof")
        assertEquals("-00:00:10", args[sseofIdx + 1])
        assertTrue(args.contains("-0:s?"))
        assertTrue(args.contains("-0:a"))
        assertEquals("/cache/work/clip.mp4", args.last())
    }

    @Test
    fun preservesUnquotedFilterComplexSemicolon() {
        val paste = "ffmpeg -i in.mp4 -filter_complex [0:v]fps=15,scale=480:-1[x];[x]split[a][b];[a]palettegen[p];[b][p]paletteuse out.gif"
        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        val fcIdx = args.indexOf("-filter_complex")
        assertEquals("[0:v]fps=15,scale=480:-1[x];[x]split[a][b];[a]palettegen[p];[b][p]paletteuse", args[fcIdx + 1])
        assertEquals("/cache/work/out.gif", args.last())
    }

    @Test
    fun injectsMissingNullMuxerBeforeDevNullAndSmartExtensionForAudio() {
        val paste = """
            ffmpeg -i input.mp4 -c:v libx264 -b:v 1500k -pass 1 -an /dev/null
            ffmpeg -i input.mp4 -vn -c:a mp3 -b:a 320kbps
        """.trimIndent()

        var idx = 0
        val plan = buildSamplePlan(paste) { "saf_${++idx}" }

        assertEquals(2, plan.steps.size)
        val s1 = plan.steps[0].args
        assertTrue(s1.contains("-f"))
        assertEquals("null", s1[s1.indexOf("-f") + 1])
        assertEquals("/dev/null", s1.last())

        val s2 = plan.steps[1].args
        assertTrue(s2.contains("libmp3lame"))
        assertTrue(s2.contains("320k"))
        assertEquals("/cache/work/cikti.mp3", s2.last())
    }

    @Test
    fun repairsMissingOutputExtensionAndUnresolvedOutputVariable() {
        val planNoExt = buildSamplePlan("ffmpeg -i in.mp4 -c:v libx264 -crf 23 sonuc") { "saf_1" }
        assertEquals("/cache/work/sonuc.mp4", planNoExt.steps[0].args.last())

        val planUnresolvedVar = buildSamplePlan("""ffmpeg -i "${'$'}INPUT" -c:v libx264 -crf 23 "${'$'}OUTPUT"""") { "saf_1" }
        assertEquals("/cache/work/cikti.mp4", planUnresolvedVar.steps[0].args.last())
    }

    @Test
    fun stripsAiMobileCopyChromeProsePrefixAndBlankLineInsideContinuation() {
        val paste = """
            bash
            Copy code
            1. Adım: **ffmpeg** -i clip.mp4 \

              -c:v libx265 \
              -crf 24 \
              result.mp4 // sıkıştırılmış video
        """.trimIndent()

        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        assertTrue(plan.adaptations.strippedMarkdownOrProse)
        assertTrue(plan.adaptations.joinedMultiline)
        val args = plan.steps[0].args
        assertTrue(args.contains("libx265"))
        assertTrue(args.contains("24"))
        assertEquals("/cache/work/result.mp4", args.last())
    }

    @Test
    fun parsesWindowsQuotedSetVariablesPowerShellAndDuplicateFfmpegPrefix() {
        val paste = """
            set "BIT=2,5 mbps"
            PS C:\Users\user> & ffmpeg ffmpeg -i video.mp4 -c:v h265 -b:v %BIT% "%~n1_h265.mp4"
        """.trimIndent()

        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        assertTrue(args.contains("libx265"))
        assertTrue(args.contains("2.5M"))
        assertEquals("/cache/work/VID_20261123_194200_h265.mp4", args.last())
    }

    @Test
    fun preservesExplicitNegativeMovflagsAndZeroArgFlagsWithoutSwallowingOutput() {
        val paste = "ffmpeg -i input.mp4 -c copy -movflags -faststart -sn -dn -y clean.mp4"
        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        val mfIdx = args.indexOf("-movflags")
        assertEquals("-faststart", args[mfIdx + 1])
        assertEquals("/cache/work/clean.mp4", args.last())
    }

    @Test
    fun handlesUnquotedWindowsPathsGluedQuotesAndStrayCommas() {
        val paste = """ffmpeg -i"C:\Users\user\clip.mp4" -vf"scale=720:-2" -crf 23, -r 30, C:\Users\user\Desktop\final_win.mp4"""
        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        assertTrue(args.contains("-i"))
        assertTrue(args.contains("saf_1"))
        assertTrue(args.contains("scale=720:-2"))
        assertEquals("23", args[args.indexOf("-crf") + 1])
        assertEquals("30", args[args.indexOf("-r") + 1])
        assertEquals("/cache/work/final_win.mp4", args.last())
        assertEquals("final_win.mp4", plan.primaryFinalOutputName)
    }

    @Test
    fun parsesExactUserFfprobeStreamProfileAndPixFmtCommand() {
        val paste = "ffprobe -v error -select_streams v:0 -show_entries stream=profile,pix_fmt -of default=noprint_wrappers=1 video.mp4"
        val plan = buildSamplePlan(paste) { "saf_probe_1" }

        assertEquals(1, plan.steps.size)
        assertTrue(plan.isProbeOnly)
        assertTrue(plan.hasProbeStep)
        assertEquals(null, plan.primaryFinalOutputName)
        assertEquals(1, plan.adaptations.autoBoundInputsCount)

        val step = plan.steps[0]
        assertEquals(CustomCommandTool.FFPROBE, step.tool)
        assertTrue(step.isNullOutputOnly)
        assertTrue(step.outputFileNames.isEmpty())
        assertEquals(
            listOf(
                "-v", "error",
                "-select_streams", "v:0",
                "-show_entries", "stream=profile,pix_fmt",
                "-of", "default=noprint_wrappers=1",
                "saf_probe_1"
            ),
            step.args
        )

        val preview = CustomFfmpegParser.formatPreview(
            CustomFfmpegParser.buildPlan(
                rawCommand = paste,
                mediaFileName = "VID_20260627_201153.mp4",
                mediaExtension = "mp4",
                mediaDurationSec = 60.0,
                workDirPath = "",
                defaultOutputFileName = "cikti.mp4",
                inputTokenProvider = { "\$IN" },
                isPreview = true
            )
        )
        assertEquals(
            "ffprobe -v error -select_streams v:0 -show_entries stream=profile,pix_fmt -of default=noprint_wrappers=1 \$IN",
            preview
        )
    }

    @Test
    fun handlesFfprobeWithMarkdownMissingInputExplicitInputAndShellPipes() {
        val markdownPaste = """
            Videonun 10-bit olup olmadığını şu komutla kontrol edebilirsin:
            ```bash
            $ ffprobe -v quiet --show-streams -print_format json "C:\Users\user\my video.mkv" 2>&1 | grep -i pix_fmt
            ```
        """.trimIndent()
        val plan1 = buildSamplePlan(markdownPaste) { "saf_1" }
        assertEquals(1, plan1.steps.size)
        assertEquals(CustomCommandTool.FFPROBE, plan1.steps[0].tool)
        assertEquals(
            listOf("-v", "quiet", "-show_streams", "-print_format", "json", "saf_1"),
            plan1.steps[0].args
        )

        // Flags-only ffprobe without binary name or input file -> still detected & auto-bound
        val flagsOnly = "-v error -select_streams v:0 -show_entries stream=codec_name,pix_fmt"
        val plan2 = buildSamplePlan(flagsOnly) { "saf_2" }
        assertEquals(1, plan2.steps.size)
        assertEquals(CustomCommandTool.FFPROBE, plan2.steps[0].tool)
        assertEquals("saf_2", plan2.steps[0].args.last())

        // Explicit `-i` and `-o report.txt` (stripped so probe output displays on screen)
        val explicitInput = "ffprobe -i input.mp4 -show_format -o report.txt"
        val plan3 = buildSamplePlan(explicitInput) { "saf_3" }
        assertEquals(1, plan3.steps.size)
        assertEquals(listOf("-i", "saf_3", "-show_format"), plan3.steps[0].args)
    }

    @Test
    fun chainsFfmpegEncodeFollowedByFfprobeInspectionWithoutConsumingOutput() {
        val chain = """
            ffmpeg -i raw.mkv -c:v libx265 -crf 20 encoded.mp4 && \
            ffprobe -v error -select_streams v:0 -show_entries stream=profile,pix_fmt encoded.mp4
        """.trimIndent()

        val plan = buildSamplePlan(chain) { "saf_chain" }

        assertEquals(2, plan.steps.size)
        assertEquals(CustomCommandTool.FFMPEG, plan.steps[0].tool)
        assertEquals(CustomCommandTool.FFPROBE, plan.steps[1].tool)
        assertEquals(false, plan.isProbeOnly)
        assertTrue(plan.hasProbeStep)
        // `encoded.mp4` is inspected by ffprobe, NOT consumed as a disposable intermediate
        assertEquals("encoded.mp4", plan.primaryFinalOutputName)
        assertTrue("encoded.mp4" !in plan.consumedIntermediateFiles)
        assertEquals("/cache/work/encoded.mp4", plan.steps[1].args.last())
    }

    @Test
    fun buildsAiFriendlyRawErrorReportWithSanitizedSafPaths() {
        val cmd = FfmpegMath.formatCommandForErrorReport(
            toolBinary = "ffprobe",
            args = listOf("-v", "error", "-bad_flag", "saf:42.mp4"),
            mediaExtension = "mp4"
        )
        assertEquals("ffprobe -v error -bad_flag input.mp4", cmd)

        val report = FfmpegMath.buildAiRawErrorReport(
            modeTitle = "11 · Özel FFmpeg Komutu",
            errorMessage = "Özel FFmpeg komutu başarısız oldu (kod: 1).",
            mediaFileName = "VID_20260627_201153.mp4",
            mediaSummary = "hevc, 3840x2160, yuv420p10le, aac 128k",
            executedCommand = cmd,
            returnCode = 1,
            rawOutput = "Unrecognized option 'bad_flag'.\nError splitting the argument list: Option not found"
        )
        assertTrue(report.contains("Exit Code: 1"))
        assertTrue(report.contains("ffprobe -v error -bad_flag input.mp4"))
        assertTrue(report.contains("Unrecognized option 'bad_flag'"))
        assertTrue(!report.contains("saf:42.mp4"))
    }

    @Test
    fun supportsRareInfoQueriesWithoutInjectingDummyInputOrOutput() {
        val queries = listOf(
            "ffmpeg -version",
            "ffmpeg -filters",
            "ffmpeg -encoders",
            "ffmpeg -h encoder=libx265",
            "ffmpeg -pix_fmts"
        )
        for (q in queries) {
            val plan = buildSamplePlan(q) { "saf_never" }
            assertEquals("Query '$q' should produce 1 step", 1, plan.steps.size)
            val step = plan.steps[0]
            assertTrue("Query '$q' must set isInfoQuery=true", step.isInfoQuery)
            assertTrue("Query '$q' must set isNullOutputOnly=true", step.isNullOutputOnly)
            assertFalse("Query '$q' must never inject -i", step.args.contains("-i"))
            assertFalse("Query '$q' must never inject -y", step.args.contains("-y"))
            assertFalse("Query '$q' must never bind input token", step.args.contains("saf_never"))
            assertTrue("Query '$q' must not add dummy output", step.outputFileNames.isEmpty())
        }

        val probeVer = buildSamplePlan("ffprobe -version") { "saf_never" }
        assertEquals(1, probeVer.steps.size)
        assertEquals(CustomCommandTool.FFPROBE, probeVer.steps[0].tool)
        assertTrue(probeVer.steps[0].isInfoQuery)
        assertEquals(listOf("-version"), probeVer.steps[0].args)
    }

    @Test
    fun preservesSyntheticLavfiAndRawvideoInputsEvenWithFlagsBetweenFormatAndI() {
        // Flags between `-f lavfi` and `-i` (`-t 5`) must not break synthetic input detection
        val lavfiCmd = "ffmpeg -f lavfi -t 5 -i smptebars=size=1280x720:rate=30 -c:v libx264 bars.mp4"
        val lavfiPlan = buildSamplePlan(lavfiCmd) { "saf_never" }
        assertEquals(1, lavfiPlan.steps.size)
        assertFalse(lavfiPlan.steps[0].args.contains("saf_never"))
        assertTrue(lavfiPlan.steps[0].args.contains("smptebars=size=1280x720:rate=30"))
        assertEquals(listOf("bars.mp4"), lavfiPlan.steps[0].outputFileNames)

        // Flags between `-f rawvideo` and `-i /dev/zero`
        val rawCmd = "ffmpeg -f rawvideo -pix_fmt yuv420p -s 640x360 -r 30 -i /dev/zero -frames:v 10 -c:v libx264 raw.mp4"
        val rawPlan = buildSamplePlan(rawCmd) { "saf_never" }
        assertFalse(rawPlan.steps[0].args.contains("saf_never"))
        assertTrue(rawPlan.steps[0].args.contains("/dev/zero"))

        // Standalone `-lavfi` source generator without `-i`
        val standaloneLavfi = "ffmpeg -lavfi \"testsrc=d=5:s=640x360:r=30\" -c:v libx264 test.mp4"
        val standalonePlan = buildSamplePlan(standaloneLavfi) { "saf_never" }
        assertFalse("Standalone -lavfi must not inject -i", standalonePlan.steps[0].args.contains("-i"))
        assertEquals(listOf("test.mp4"), standalonePlan.steps[0].outputFileNames)
    }

    @Test
    fun handlesFilterComplexTrailingBracketStdoutHashMuxersTeeAndSandboxFilePaths() {
        // 1) `-filter_complex` ending in `[v0]` must NOT swallow trailing `out.mp4`
        val fcPlan = buildSamplePlan("ffmpeg -i in.mp4 -filter_complex \"[0:v]scale=640:-2[v0]\" -map \"[v0]\" out.mp4") { "saf_1" }
        assertEquals(listOf("out.mp4"), fcPlan.steps[0].outputFileNames)
        assertEquals("/cache/work/out.mp4", fcPlan.steps[0].args.last())

        val fcNoMapPlan = buildSamplePlan("ffmpeg -i in.mp4 -filter_complex \"[0:v]scale=640:-2[v0]\" out.mp4") { "saf_1" }
        assertEquals(listOf("out.mp4"), fcNoMapPlan.steps[0].outputFileNames)
        assertEquals("/cache/work/out.mp4", fcNoMapPlan.steps[0].args.last())

        // 2) Stdout hash/metadata muxers (`-f md5 -`, `-f ffmetadata -`) route `-` to internal capture file
        val md5Plan = buildSamplePlan("ffmpeg -i in.mp4 -f md5 -") { "saf_1" }
        assertTrue(md5Plan.steps[0].isNullOutputOnly)
        assertEquals("__fflab_stdout_capture_1.txt", md5Plan.steps[0].stdoutCaptureFileName)
        assertEquals("/cache/work/__fflab_stdout_capture_1.txt", md5Plan.steps[0].args.last())

        val md5Preview = buildSamplePlan("ffmpeg -i in.mp4 -f md5 -", isPreview = true) { "\$IN" }
        assertEquals("-", md5Preview.steps[0].args.last())

        // 3) `-f tee` preserves branch `[options]` and `|` separator while routing every branch into workDir
        val teePlan = buildSamplePlan("ffmpeg -i in.mp4 -c copy -map 0 -f tee \"[f=mp4]out1.mp4|[f=matroska]out2.mkv\"") { "saf_1" }
        assertEquals(listOf("out1.mp4", "out2.mkv"), teePlan.steps[0].outputFileNames)
        assertEquals(
            "[f=mp4]/cache/work/out1.mp4|[f=matroska]/cache/work/out2.mkv",
            teePlan.steps[0].args.last()
        )

        // 4) Two-step subtitle extract + filter burn + segment/HLS/vstats/vidstab workDir path routing
        val twoStepSub = """
            ffmpeg -i in.mkv -map 0:s:0 subs.srt &&
            ffmpeg -i in.mkv -vf "subtitles=subs.srt" burned.mp4
        """.trimIndent()
        val subPlan = buildSamplePlan(twoStepSub) { "saf_1" }
        assertEquals(2, subPlan.steps.size)
        assertTrue("subs.srt" in subPlan.consumedIntermediateFiles)
        val vfArgIdx = subPlan.steps[1].args.indexOf("-vf")
        assertTrue(vfArgIdx >= 0 && subPlan.steps[1].args[vfArgIdx + 1].contains("/cache/work/subs.srt"))

        // 5) HLS / segment side-outputs + rare flags (`-ch_layout`, `-stats_period`, `webp`, `av1_nvenc`)
        val hlsCmd = "ffmpeg -i in.mp4 -c:v av1_nvenc -ch_layout stereo -stats_period 0.2 -f hls -hls_segment_filename seg_%03d.ts playlist.m3u8"
        val hlsPlan = buildSamplePlan(hlsCmd) { "saf_1" }
        val hlsArgs = hlsPlan.steps[0].args
        assertTrue(hlsArgs.contains("libx265"))
        assertTrue(hlsArgs.contains("-ch_layout") && hlsArgs.contains("stereo"))
        assertTrue(hlsArgs.contains("-stats_period") && hlsArgs.contains("0.2"))
        assertTrue(hlsArgs.contains("/cache/work/seg_%03d.ts"))
        assertEquals("/cache/work/playlist.m3u8", hlsArgs.last())

        val webpPlan = buildSamplePlan("ffmpeg -i in.mp4 -c:v webp -frames:v 1") { "saf_1" }
        assertTrue(webpPlan.steps[0].args.contains("libwebp"))
        assertTrue(webpPlan.steps[0].outputFileNames.single().endsWith(".webp"))
    }

    @Test
    fun allCompiledRegexesInCustomFfmpegParserAreAndroidIcuSafe() {
        val quantifierRe = Regex("""^\{\d+(?:,\d*)?\}""")
        val regexFields = CustomFfmpegParser::class.java.declaredFields.filter { it.type == Regex::class.java }
        assertTrue(regexFields.isNotEmpty())
        for (field in regexFields) {
            field.isAccessible = true
            val pattern = (field.get(CustomFfmpegParser) as Regex).pattern
            var i = 0
            var inCharClass = false
            while (i < pattern.length) {
                val ch = pattern[i]
                if (ch == '\\') {
                    i += 2
                    continue
                }
                if (ch == '[' && !inCharClass) {
                    inCharClass = true
                    i++
                    continue
                }
                if (ch == ']' && inCharClass) {
                    inCharClass = false
                    i++
                    continue
                }
                if (!inCharClass && ch == '{') {
                    val qMatch = quantifierRe.find(pattern.substring(i))
                    assertTrue(
                        "Unescaped '{' in ${field.name} ('$pattern') at index $i breaks Android ICU4C",
                        qMatch != null
                    )
                    i += qMatch!!.value.length
                    continue
                }
                if (!inCharClass && ch == '}') {
                    throw AssertionError(
                        "Unescaped '}' in ${field.name} ('$pattern') at index $i breaks Android ICU4C"
                    )
                }
                i++
            }
        }
    }

    @Test
    fun preservesVulkanDeviceFlagsAndHwTransfersWhenLibplaceboIsPresent() {
        val paste = """
            ffmpeg -init_hw_device vulkan=vk:0 -filter_hw_device vk -hwaccel vulkan -hwaccel_output_format vulkan \
              -i input.mp4 \
              -vf "format=yuv420p,hwupload,libplacebo=w=1280:h=720:tonemapping=bt.2390:format=yuv420p,hwdownload,format=yuv420p" \
              -c:v libx264 -crf 20 out.mp4
        """.trimIndent()

        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        assertEquals(0, plan.adaptations.adaptedDesktopCodecCount)
        val args = plan.steps[0].args
        val initIdx = args.indexOf("-init_hw_device")
        assertTrue(initIdx >= 0 && args[initIdx + 1] == "vulkan=vk:0")
        val fhwIdx = args.indexOf("-filter_hw_device")
        assertTrue(fhwIdx >= 0 && args[fhwIdx + 1] == "vk")
        val hwIdx = args.indexOf("-hwaccel")
        assertTrue(hwIdx >= 0 && args[hwIdx + 1] == "vulkan")
        val outFmtIdx = args.indexOf("-hwaccel_output_format")
        assertTrue(outFmtIdx >= 0 && args[outFmtIdx + 1] == "vulkan")
        val vfIdx = args.indexOf("-vf")
        assertTrue(vfIdx >= 0)
        val vf = args[vfIdx + 1]
        assertTrue(vf.contains("hwupload"))
        assertTrue(vf.contains("libplacebo=w=1280:h=720:tonemapping=bt.2390:format=yuv420p"))
        assertTrue(vf.contains("hwdownload"))
    }

    @Test
    fun preScansUnquotedSpaceSplitLibplaceboFilterAndKeepsVulkanFlags() {
        val paste = "ffmpeg -init_hw_device vulkan -filter_hw_device vulkan -i input.mp4 -vf hwupload, libplacebo=w=1920:h=1080, hwdownload out.mp4"

        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        assertTrue(args.contains("-init_hw_device"))
        assertTrue(args.contains("-filter_hw_device"))
        val vfIdx = args.indexOf("-vf")
        assertTrue(vfIdx >= 0)
        assertEquals("hwupload,libplacebo=w=1920:h=1080,hwdownload", args[vfIdx + 1])
    }

    @Test
    fun stillStripsVulkanFlagsAndHwTransfersWhenLibplaceboIsAbsent() {
        val paste = """
            ffmpeg -init_hw_device vulkan=vk:0 -filter_hw_device vk -hwaccel vulkan -hwaccel_output_format vulkan \
              -i input.mp4 -vf "hwupload,scale=1280:-2,hwdownload" -c:v libx264 out.mp4
        """.trimIndent()

        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        assertTrue(plan.adaptations.adaptedDesktopCodecCount > 0)
        val args = plan.steps[0].args
        assertFalse(args.contains("-init_hw_device"))
        assertFalse(args.contains("-filter_hw_device"))
        assertFalse(args.contains("-hwaccel"))
        assertFalse(args.contains("-hwaccel_output_format"))
        val vfIdx = args.indexOf("-vf")
        assertTrue(vfIdx >= 0)
        assertEquals("scale=1280:-2", args[vfIdx + 1])
    }

    @Test
    fun mixedCudaAndLibplaceboStripsCudaFlagsWhileKeepingVulkan() {
        val paste = """
            ffmpeg -hwaccel cuda -init_hw_device cuda=cu:0 -init_hw_device vulkan=vk:0 -filter_hw_device vk \
              -i input.mp4 -vf "hwupload_cuda,hwupload,libplacebo=w=1280:h=720,hwdownload" \
              -c:v h264_nvenc out.mp4
        """.trimIndent()

        val plan = buildSamplePlan(paste) { "saf_1" }

        assertEquals(1, plan.steps.size)
        val args = plan.steps[0].args
        assertFalse(args.contains("-hwaccel"))
        assertFalse(args.contains("cuda=cu:0"))
        assertTrue(args.contains("-init_hw_device"))
        assertTrue(args.contains("vulkan=vk:0"))
        assertTrue(args.contains("-filter_hw_device"))
        assertTrue(args.contains("libx264"))
        val vfIdx = args.indexOf("-vf")
        assertTrue(vfIdx >= 0)
        assertFalse(args[vfIdx + 1].contains("hwupload_cuda"))
        assertTrue(args[vfIdx + 1].contains("hwupload,libplacebo=w=1280:h=720,hwdownload"))
    }
}
