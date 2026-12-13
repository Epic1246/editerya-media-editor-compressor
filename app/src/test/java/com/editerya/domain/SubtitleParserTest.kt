package com.editerya.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

class SubtitleParserTest {

    @Test
    fun parsesStandardSrtWithTurkishUtf8AndHtmlCleanup() {
        val srt = """
            1
            00:00:01,250 --> 00:00:04,500
            <i>Merhaba dünya!</i>
            Şimdi ğ, Ğ, ş, Ş, ı, İ, ö, Ö, ü, Ü, ç, Ç testi.

            2
            00:00:05,000 --> 00:00:08,100
            İkinci satır.
        """.trimIndent()

        val cues = SubtitleParser.parse(srt)
        assertEquals(2, cues.size)
        assertEquals(1.25, cues[0].startSec, 0.001)
        assertEquals(4.5, cues[0].endSec, 0.001)
        assertEquals("Merhaba dünya!\nŞimdi ğ, Ğ, ş, Ş, ı, İ, ö, Ö, ü, Ü, ç, Ç testi.", cues[0].text)
        assertEquals(5.0, cues[1].startSec, 0.001)
        assertEquals("İkinci satır.", cues[1].text)
    }

    @Test
    fun decodesWindows1254TurkishAnsiAndUtf8BomCleanly() {
        val turkishLine = "1\n00:00:01,000 --> 00:00:03,000\nÇağdaş güneş ışığı çok güzel!\n"
        val cp1254Bytes = turkishLine.toByteArray(Charset.forName("windows-1254"))
        val decodedAnsi = SubtitleParser.decodeBytesSmart(cp1254Bytes)
        assertEquals(turkishLine, decodedAnsi)

        val utf8BomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + turkishLine.toByteArray(Charsets.UTF_8)
        val decodedBom = SubtitleParser.decodeBytesSmart(utf8BomBytes)
        assertEquals(turkishLine, decodedBom)
    }

    @Test
    fun parsesAssAndWebVttAndStripsOverrideTags() {
        val ass = """
            [Script Info]
            ScriptType: v4.00+

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:10.50,0:00:13.25,Default,,0,0,0,,{\an8\b1}Üst başlık\Nİkinci satır, virgüllü
        """.trimIndent()

        val assCues = SubtitleParser.parse(ass)
        assertEquals(1, assCues.size)
        assertEquals(10.5, assCues[0].startSec, 0.001)
        assertEquals(13.25, assCues[0].endSec, 0.001)
        assertEquals("Üst başlık\nİkinci satır, virgüllü", assCues[0].text)

        val vtt = """
            WEBVTT

            00:02.500 --> 00:04.750 align:center
            WebVTT satırı
        """.trimIndent()
        val vttCues = SubtitleParser.parse(vtt)
        assertEquals(1, vttCues.size)
        assertEquals(2.5, vttCues[0].startSec, 0.001)
        assertEquals(4.75, vttCues[0].endSec, 0.001)
        assertEquals("WebVTT satırı", vttCues[0].text)
    }

    @Test
    fun generatesValidAssAndSrtWithExactFontAndEscaping() {
        val cues = listOf(
            SubtitleCue(1L, 1.5, 4.25, "Merhaba {test}\nİkinci satır")
        )
        val srt = SubtitleParser.toSrt(cues)
        assertTrue(srt.contains("00:00:01,500 --> 00:00:04,250"))
        assertTrue(srt.contains("Merhaba {test}"))

        val ass = SubtitleParser.toAss(
            cues = cues,
            font = SubtitleFontOption.MONTSERRAT,
            fontSize = SubtitleFontSizeOption.LARGE,
            videoWidth = 1920,
            videoHeight = 1080
        )
        assertTrue(ass.contains("PlayResX: 1920"))
        assertTrue(ass.contains("PlayResY: 1080"))
        assertTrue(ass.contains("Style: Default,Montserrat,"))
        assertTrue(ass.contains("Dialogue: 0,0:00:01.50,0:00:04.25,Default,,0,0,0,,Merhaba \\{test\\}\\Nİkinci satır"))

        val escaped = SubtitleParser.escapeForFfmpegFilterPath("/data/user/0/app/cache/dir:1/sub's.ass")
        assertEquals("/data/user/0/app/cache/dir\\:1/sub\\'s.ass", escaped)
    }

    @Test
    fun binarySearchActiveCueAndVisibleRangeScaleCleanly() {
        val cues = (0 until 1000).map { i ->
            val start = i * 3.0
            SubtitleCue(i + 1L, start, start + 2.0, "Cue #$i")
        }
        assertEquals(-1, SubtitleParser.findActiveCueIndex(cues, 2.5))
        assertEquals(0, SubtitleParser.findActiveCueIndex(cues, 0.5))
        assertEquals(500, SubtitleParser.findActiveCueIndex(cues, 1501.0))
        assertEquals(999, SubtitleParser.findActiveCueIndex(cues, 2998.5))

        val visible = SubtitleParser.findVisibleCueRange(cues, 30.0, 40.0)
        assertFalse(visible.isEmpty())
        assertTrue(visible.first <= 10)
        assertTrue(visible.last >= 13)
        assertTrue(visible.count() <= 10)
    }

    @Test
    fun groupsSubtitleTrackFormatsAndSuperscriptDigits() {
        val tracks = listOf(
            SubtitleTrackInfo(0, 2, "subrip", "tur"),
            SubtitleTrackInfo(1, 3, "srt", "eng"),
            SubtitleTrackInfo(2, 4, "ass", "jpn"),
            SubtitleTrackInfo(3, 5, "subrip", "deu"),
            SubtitleTrackInfo(4, 6, "hdmv_pgs_subtitle", "eng")
        )
        val grouped = SubtitleParser.groupSubtitleTrackFormats(tracks)
        assertEquals(listOf(".srt" to 3, ".ass" to 1, ".pgs" to 1), grouped)
        assertEquals("¹²", SubtitleParser.toSuperscriptDigits(12))
    }

    @Test
    fun computePreviewMetricsScalesProportionallyForLandscapePortraitAndCinema() {
        val stageW = 1068f
        val stageH = 600f

        val landSmall = SubtitleParser.computePreviewMetrics(1920, 1080, stageW, stageH, SubtitleFontSizeOption.SMALL)
        val landMed = SubtitleParser.computePreviewMetrics(1920, 1080, stageW, stageH, SubtitleFontSizeOption.MEDIUM)
        val landLarge = SubtitleParser.computePreviewMetrics(1920, 1080, stageW, stageH, SubtitleFontSizeOption.LARGE)
        val landXLarge = SubtitleParser.computePreviewMetrics(1920, 1080, stageW, stageH, SubtitleFontSizeOption.XLARGE)

        assertEquals(stageW, landMed.videoDrawWidthPx, 2f)
        assertEquals(stageH, landMed.videoDrawHeightPx, 2f)
        assertTrue(landSmall.fontPx < landMed.fontPx)
        assertTrue(landMed.fontPx < landLarge.fontPx)
        assertTrue(landLarge.fontPx < landXLarge.fontPx)
        // Small subtitle on 600px tall preview must be truly small (~23px, ~4% of frame height), never oversized
        assertTrue("Expected small subtitle < 28px on 600px stage, was ${landSmall.fontPx}", landSmall.fontPx < 28f)

        // Portrait 9:16 inside 16:9 stage has narrower rendered short edge (~337.5px vs 600px) -> even smaller font!
        val portraitMed = SubtitleParser.computePreviewMetrics(1080, 1920, stageW, stageH, SubtitleFontSizeOption.MEDIUM)
        assertEquals(stageH, portraitMed.videoDrawHeightPx, 2f)
        assertEquals(stageH * (9f / 16f), portraitMed.videoDrawWidthPx, 2f)
        assertTrue(
            "Portrait preview subtitle (${portraitMed.fontPx}) must be smaller than landscape (${landMed.fontPx})",
            portraitMed.fontPx < landMed.fontPx * 0.65f
        )

        // Cinema 2.39:1 letterboxed inside 16:9 stage has shorter height -> smaller font & tighter bottom margin
        val cinemaMed = SubtitleParser.computePreviewMetrics(2560, 1070, stageW, stageH, SubtitleFontSizeOption.MEDIUM)
        assertEquals(stageW, cinemaMed.videoDrawWidthPx, 2f)
        assertTrue(cinemaMed.videoDrawHeightPx < stageH * 0.8f)
        assertTrue(cinemaMed.fontPx < landMed.fontPx)
    }

    @Test
    fun allCompiledRegexesInSubtitleParserAreAndroidIcuSafe() {
        val quantifierRe = Regex("""^\{\d+(?:,\d*)?\}""")
        val regexFields = SubtitleParser::class.java.declaredFields.filter { it.type == Regex::class.java }
        assertTrue("Expected compiled Regex fields in SubtitleParser", regexFields.isNotEmpty())
        for (field in regexFields) {
            field.isAccessible = true
            val pattern = (field.get(SubtitleParser) as Regex).pattern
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
                        "Unescaped '{' in ${field.name} ('$pattern') at index $i breaks Android ICU4C PatternNative",
                        qMatch != null
                    )
                    i += qMatch!!.value.length
                    continue
                }
                if (!inCharClass && ch == '}') {
                    throw AssertionError(
                        "Unescaped '}' in ${field.name} ('$pattern') at index $i breaks Android ICU4C PatternNative"
                    )
                }
                i++
            }
        }
    }

    @Test
    fun `subtitle font catalog keeps 3 primary cards, 6 expandable fonts, unique ASS names, and libass system fallback`() {
        assertEquals(3, SubtitleFontOption.primaryOptions.size)
        assertEquals(6, SubtitleFontOption.extraOptions.size)
        assertEquals(9, SubtitleFontOption.entries.size)
        assertEquals(
            SubtitleFontOption.entries.size,
            SubtitleFontOption.entries.map { it.assFontName }.distinct().size
        )
        assertEquals(
            SubtitleFontOption.entries.size,
            SubtitleFontOption.entries.map { it.assetFileName }.distinct().size
        )
        for (opt in SubtitleFontOption.entries) {
            assertTrue(opt.displayName.isNotBlank())
            assertTrue(opt.previewSample.isNotBlank())
            assertTrue(opt.localizedTag(TurkishStrings).isNotBlank())
            assertTrue(opt.localizedTag(EnglishStrings).isNotBlank())
        }

        // Verify libass fontconfig search list places app's bundled fontsDir FIRST,
        // followed by readable system font dirs (for Arabic / CJK / Hindi / Thai fallback).
        val tempRoot = java.nio.file.Files.createTempDirectory("editerya_font_test").toFile()
        try {
            val bundled = java.io.File(tempRoot, "fonts").apply { mkdirs() }
            val sysDir = java.io.File(tempRoot, "sys_fonts").apply { mkdirs() }
            val missingDir = java.io.File(tempRoot, "does_not_exist")
            val resolved = com.editerya.data.FfmpegEngine.resolveLibassFontDirectories(
                fontsDir = bundled,
                candidateSystemDirs = listOf(sysDir.absolutePath, missingDir.absolutePath, sysDir.absolutePath)
            )
            assertEquals(listOf(bundled.absolutePath, sysDir.absolutePath), resolved)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
