package com.editerya.domain

import com.editerya.ai.AiModelManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AiSubtitlePlannerTest {

    @Test
    fun buildsTenVadSpeechSegmentsWithHysteresisPauseSplitAndValleySplit() {
        // 16ms frames -> 625 frames = 10 seconds
        val probs = FloatArray(625) { 0.05f }
        // Utterance 1: 0.80s..2.40s (frames 50..150)
        for (i in 50 until 150) probs[i] = 0.88f
        // Brief dip mid-sentence (below onset 0.50, above sustain 0.35) -> must NOT split!
        for (i in 95 until 105) probs[i] = 0.42f
        // Utterance 2: 3.52s..5.60s (frames 220..350) separated by >320ms silence
        for (i in 220 until 350) probs[i] = 0.92f

        val segs = AiSubtitlePlanner.buildVadSpeechSegments(
            frameProbs = probs,
            frameMs = 16L,
            totalDurationMs = 10_000L
        )
        assertEquals(2, segs.size)
        assertTrue("Utterance 1 should start near 720ms, got ${segs[0].startMs}", segs[0].startMs in 680L..820L)
        assertTrue("Utterance 1 should end near 2520ms, got ${segs[0].endMs}", segs[0].endMs in 2_400L..2_620L)
        assertTrue("Utterance 2 should start near 3440ms, got ${segs[1].startMs}", segs[1].startMs in 3_400L..3_540L)
        assertTrue(segs[0].endMs <= segs[1].startMs)

        // Long continuous 12s monologue (750 frames) with a dip around 5.6s (frame 350) -> splits cleanly <= 7.5s!
        val mono = FloatArray(750) { 0.90f }
        for (i in 346..354) mono[i] = 0.36f
        val splitSegs = AiSubtitlePlanner.buildVadSpeechSegments(
            frameProbs = mono,
            frameMs = 16L,
            totalDurationMs = 12_000L
        )
        assertEquals(2, splitSegs.size)
        assertTrue("First split part should stay <= 7.8s, got ${splitSegs[0].durationMs}", splitSegs[0].durationMs <= 7_800L)
        assertTrue("Second split part should stay <= 7.8s, got ${splitSegs[1].durationMs}", splitSegs[1].durationMs <= 7_800L)
    }

    @Test
    fun refinesVadSegmentsWithAudioEnergyWithoutClippingLowSnr() {
        val sr = 16_000
        // 3.0s PCM16: 0..500ms silence, 500..2100ms speech, 2100..3000ms silence
        val pcm = ShortArray(sr * 3) { idx ->
            val tMs = (idx * 1000L) / sr
            if (tMs in 500L..2100L) 8_000 else 20
        }
        val sloppy = AiSubtitlePlanner.VadSpeechSegment(startMs = 100L, endMs = 2_520L)
        val refined = AiSubtitlePlanner.refineVadSegmentsWithAudioEnergy(
            segments = listOf(sloppy),
            pcm16Samples = pcm,
            sampleRate = sr
        ).single()

        assertTrue("Expected onset tightened near 440ms, got ${refined.startMs}", refined.startMs in 380L..500L)
        assertTrue("Expected offset tightened near 2210ms, got ${refined.endMs}", refined.endMs in 2_120L..2_300L)

        // Uniform loud music -> untouched
        val music = ShortArray(sr * 3) { 6_000 }
        val untouched = AiSubtitlePlanner.refineVadSegmentsWithAudioEnergy(
            segments = listOf(sloppy),
            pcm16Samples = music,
            sampleRate = sr
        ).single()
        assertEquals(sloppy, untouched)
    }

    @Test
    fun encodesInMemoryRiffWaveBytesCleanly() {
        val pcm = ShortArray(1600) { (it % 100).toShort() }
        val wav = AiSubtitlePlanner.encodePcm16ToWavBytes(pcm, sampleRate = 16_000)
        assertEquals(44 + 1600 * 2, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        val sr = ByteBuffer.wrap(wav, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(16_000, sr)
    }

    @Test
    fun buildsHyMt3PromptsDetectsContextLeaksAndRoutesSpecialistsCleanly() {
        val fullPrompt = AiSubtitlePlanner.buildFullEditableTranslationSystemPrompt(
            sourceChoice = AiSourceLanguage.ENGLISH,
            customSourceLangCode = null,
            targetChoice = AiTranslationTarget.TO_TURKISH,
            customTargetLangCode = null,
            translationStyle = AiTranslationStyle.NATURAL_DAILY
        )
        assertTrue(fullPrompt.contains("Turkish"))
        assertTrue(fullPrompt.contains("[Source Text]"))
        assertTrue(fullPrompt.lines().size == 3)

        val slangSys = AiSubtitlePlanner.buildGemmaSystemInstruction(
            sourceChoice = AiSourceLanguage.AUTO,
            customSourceLangCode = null,
            targetLangCode = "tr",
            translationStyle = AiTranslationStyle.STREET_SLANG
        )
        assertTrue(slangSys.contains("never soften profanity"))

        // Full user-edited raw prompt is preserved verbatim, with Auto target clause substituted post-ASR
        val autoDefault = AiSubtitlePlanner.buildFullEditableTranslationSystemPrompt(
            sourceChoice = AiSourceLanguage.AUTO,
            customSourceLangCode = null,
            targetChoice = AiTranslationTarget.AUTO_SWAP_EN_TR,
            customTargetLangCode = null,
            translationStyle = AiTranslationStyle.NATURAL_DAILY
        )
        assertTrue(autoDefault.contains("English -> Turkish, any other language -> English"))
        val resolvedPostAsr = AiSubtitlePlanner.buildGemmaSystemInstruction(
            sourceChoice = AiSourceLanguage.AUTO,
            customSourceLangCode = null,
            targetLangCode = AiSubtitlePlanner.AUTO_TARGET_EN_TO_TR_ELSE_EN,
            customStylePrompt = autoDefault,
            resolvedConcreteTargetCode = "en"
        )
        assertTrue(resolvedPostAsr.contains("into English"))

        // Official Tencent Hy-MT3-1.8B [Background Information] + [Source Text] format (1-2 prior sentences)
        val userPrompt = AiSubtitlePlanner.buildHyMt3UserPrompt(
            instructionText = fullPrompt,
            targetText = "He took it and left.",
            previousLines = listOf("Did you see Sam?", "I left the key on the table.")
        )
        assertTrue(userPrompt.startsWith("[Background Information]\n"))
        assertTrue(userPrompt.contains("Did you see Sam?"))
        assertTrue(userPrompt.contains("I left the key on the table."))
        assertTrue(userPrompt.contains("[Source Text]\nHe took it and left."))

        val isolatedPrompt = AiSubtitlePlanner.buildHyMt3UserPrompt(
            instructionText = fullPrompt,
            targetText = "Let's get out of here!",
            previousLines = emptyList()
        )
        assertFalse(isolatedPrompt.startsWith("[Background Information]"))
        assertTrue(isolatedPrompt.contains("[Source Text]\nLet's get out of here!"))

        val parsed = AiSubtitlePlanner.parseGemmaTranslationResponse(
            "<thought>thinking</thought>\n```\n[Source Text]\nBuradan toz olalım!\n```"
        )
        assertEquals("Buradan toz olalım!", parsed)

        // Context leak detector catches repeated neighbor text or leaked [Background Information]
        assertTrue(
            AiSubtitlePlanner.isSuspectedContextLeak(
                translatedText = "Did you hear that noise? Buradan toz olalım!",
                sourceText = "Let's get out of here!",
                previousLine = "Did you hear that noise?",
                nextLine = "Run to the car!"
            )
        )
        assertFalse(
            AiSubtitlePlanner.isSuspectedContextLeak(
                translatedText = "Buradan toz olalım!",
                sourceText = "Let's get out of here!",
                previousLine = "Did you hear that noise?",
                nextLine = "Run to the car!"
            )
        )

        // Qwen3-ASR prefix cleaning + language ID + Auto Balbal-v2 vs Parakeet Ultra routing
        assertEquals(
            "こんにちは世界",
            AiSubtitlePlanner.cleanAsrTranscript("language Japanese<asr_text>こんにちは世界")
        )
        assertNull(AiSubtitlePlanner.cleanAsrTranscript("<|en|><|BGM|>[Music]"))
        assertEquals("ja", AiSubtitlePlanner.extractQwen3DetectedLangCode("language Japanese<asr_text>こんにちは"))
        assertEquals("ar", AiSubtitlePlanner.extractQwen3DetectedLangCode("", "مرحبا بالعالم"))
        assertTrue(AiSubtitlePlanner.isQwen3SpecialistLang("ja"))
        assertTrue(AiSubtitlePlanner.isQwen3SpecialistLang("ar"))
        assertFalse(AiSubtitlePlanner.isQwen3SpecialistLang("en"))

        val (trEngine, trLang) = AiSubtitlePlanner.chooseAutoAsrBetweenBalbalAndParakeet(
            balbalSample = "Bu akşam burada çok güzel bir şey oldu, değil mi?",
            parakeetSample = "bu aksam bura da cok guzel bir sey oldi"
        )
        assertEquals(AiAsrEngine.BALBAL_MANAS_TR, trEngine)
        assertEquals("tr", trLang)

        val (enEngine, enLang) = AiSubtitlePlanner.chooseAutoAsrBetweenBalbalAndParakeet(
            balbalSample = "vat are yu duing hir rayt nav",
            parakeetSample = "What are you doing here right now? I think we should go."
        )
        assertEquals(AiAsrEngine.PARAKEET_ULTRA, enEngine)
        assertEquals("en", enLang)
    }

    @Test
    fun balbalCtcDecoderAndSmartTurnMelAndTurnMergerWorkAccurately() {
        // 1. Balbal-v2-Manas CTC greedy collapse + ## continuation + ##<0xHH> UTF-8 byte fallback ('ğ' = C4 9F)
        val vocab = listOf(
            "<unk>",     // 0
            "Mer",       // 1
            "##haba",    // 2
            "da",        // 3
            "##<0xC4>",  // 4
            "##<0x9F>"   // 5
        )
        val blank = vocab.size // 6
        fun row(winner: Int): FloatArray = FloatArray(blank + 1) { if (it == winner) 0f else -10f }
        // Frames: [blank, Mer, Mer, ##haba, blank, da, ##<0xC4>, ##<0x9F>, blank]
        val logProbs = arrayOf(
            row(blank),
            row(1),
            row(1),
            row(2),
            row(blank),
            row(3),
            row(4),
            row(5),
            row(blank)
        )
        val decoded = BalbalCtcDecoder.decodeLogProbs(logProbs, vocab)
        assertEquals("Merhaba dağ", decoded.text)
        assertEquals(1, decoded.firstFrame)
        assertEquals(7, decoded.lastFrame)
        assertEquals(40L, decoded.startOffsetMs)
        assertEquals(320L, decoded.endOffsetMs)

        // 2. Smart-Turn v3.2 80-bin x 800-frame Whisper log-Mel extractor produces 64,000 finite features
        val sine = FloatArray(16_000) { i -> kotlin.math.sin(2.0 * Math.PI * 440.0 * i / 16_000.0).toFloat() * 0.4f }
        val mel = SmartTurnMelExtractor.extractFeatures(sine)
        assertEquals(SmartTurnMelExtractor.N_MELS * SmartTurnMelExtractor.N_FRAMES, mel.size)
        assertTrue(mel.all { it.isFinite() })

        // 3. Smart-Turn v3 segment merger merges mid-sentence pause (p < 0.50) and splits completed turn (p >= 0.50)
        val rawSegs = listOf(
            AiSubtitlePlanner.VadSpeechSegment(1_000L, 2_500L),
            AiSubtitlePlanner.VadSpeechSegment(2_900L, 4_200L), // 400ms gap -> incomplete (0.20) -> MERGE
            AiSubtitlePlanner.VadSpeechSegment(4_650L, 6_000L)  // 450ms gap -> complete (0.85) -> SPLIT
        )
        val merged = AiSubtitlePlanner.mergeSegmentsWithSmartTurn(rawSegs) { _, endMs ->
            if (endMs <= 2_600L) 0.20f else 0.85f
        }
        assertEquals(2, merged.size)
        assertEquals(1_000L, merged[0].startMs)
        assertEquals(4_200L, merged[0].endMs)
        assertEquals(4_650L, merged[1].startMs)
        assertEquals(6_000L, merged[1].endMs)
    }

    @Test
    fun postProcessesTimedUtterancesDroppingDuplicatesAndSplittingLongSentences() {
        val raw = listOf(
            AiSubtitlePlanner.TimedUtterance(500L, 2_000L, "Hello there.", "Selam millet."),
            AiSubtitlePlanner.TimedUtterance(2_200L, 3_400L, "Hello there.", "Selam millet."),
            AiSubtitlePlanner.TimedUtterance(
                4_000L,
                10_000L,
                "We waited all night at the train station for the storm to pass. Finally the morning train arrived on time.",
                "Fırtınanın dinmesi için bütün gece tren istasyonunda bekledik. Sonunda sabah treni tam zamanında geldi."
            )
        )
        val cues = AiSubtitlePlanner.postProcessTimedUtterances(raw, mediaDurationSec = 12.0)
        assertEquals(3, cues.size)
        assertEquals("Selam millet.", cues[0].text)
        assertTrue(cues[1].text.replace('\n', ' ').endsWith("bekledik."))
        assertTrue(cues[2].text.replace('\n', ' ').startsWith("Sonunda"))
        assertTrue(cues[0].endSec <= cues[1].startSec + 1e-6)
        assertTrue(cues[1].endSec <= cues[2].startSec + 1e-6)
    }

    @Test
    fun new2026AsrAndHyMt3StackListsRequiredModelsAndMatchesFilenamesCleanly() {
        // Turkish -> Silero+SmartTurn (2) + Balbal-v2-Manas (3) + Hy-MT3-1.8B (1) = 6
        assertEquals(6, AiSubtitleStack.requiredModels(AiSourceLanguage.TURKISH, null, true).size)
        assertEquals(5, AiSubtitleStack.requiredModels(AiSourceLanguage.TURKISH, null, false).size)
        // English -> Silero+SmartTurn (2) + Parakeet Ultra (4) + Hy-MT3-1.8B (1) = 7
        assertEquals(7, AiSubtitleStack.requiredModels(AiSourceLanguage.ENGLISH, null, true).size)
        // Japanese -> Silero+SmartTurn (2) + Qwen3-ASR 0.6B (6) + Hy-MT3-1.8B (1) = 9
        assertEquals(9, AiSubtitleStack.requiredModels(AiSourceLanguage.CUSTOM, "ja", true).size)
        // Auto -> Silero+SmartTurn (2) + All 3 ASR engines (13) + Hy-MT3-1.8B (1) = 16
        assertEquals(16, AiSubtitleStack.requiredModels(AiSourceLanguage.AUTO, null, true).size)
        assertEquals(15, AiSubtitleStack.requiredModels(AiSourceLanguage.AUTO, null, false).size)
        assertTrue(AiModelSpec.HY_MT3_1_8B_LITERTLM in AiSubtitleStack.requiredModels(true))
        assertFalse(AiModelSpec.HY_MT3_1_8B_LITERTLM in AiSubtitleStack.requiredModels(false))
        assertTrue(AiSubtitlePlanner.formatModelSize(AiSubtitleStack.totalRequiredBytes(true)).endsWith("GB"))

        assertEquals("Editerya/AI Models", AiModelManager.PUBLIC_MODELS_SUBFOLDER)
        assertEquals("Download/Editerya/AI Models", AiModelManager.PUBLIC_MODELS_DISPLAY_PATH)
        assertEquals(
            AiModelSpec.SILERO_VAD,
            AiModelManager.matchModelSpecByFileName("Download/Editerya/AI Models/silero_vad.onnx")
        )
        assertEquals(
            AiModelSpec.SMART_TURN_V3,
            AiModelManager.matchModelSpecByFileName("smart-turn-v3.2-cpu (1).onnx")
        )
        assertEquals(
            AiModelSpec.BALBAL_MANAS_DATA,
            AiModelManager.matchModelSpecByFileName("balbal-manas-model-plain.onnx.data.bin")
        )
        assertEquals(
            AiModelSpec.PARAKEET_ULTRA_ENCODER,
            AiModelManager.matchModelSpecByFileName("parakeet-ultra-encoder.int8 (1).onnx")
        )
        assertEquals(
            AiModelSpec.QWEN3_ASR_CONV_FRONTEND,
            AiModelManager.matchModelSpecByFileName("qwen3-asr-conv-frontend.onnx")
        )
        // Hy-MT3-1.8B LiteRT-LM filename + Android MediaStore suffix quirks must all match cleanly!
        assertEquals(
            AiModelSpec.HY_MT3_1_8B_LITERTLM,
            AiModelManager.matchModelSpecByFileName("Hy-MT3-1.8B_int8 (1).litertlm")
        )
        assertEquals(
            AiModelSpec.HY_MT3_1_8B_LITERTLM,
            AiModelManager.matchModelSpecByFileName("Hy-MT3-1.8B_int8.litertlm (1)")
        )
        assertEquals(
            AiModelSpec.HY_MT3_1_8B_LITERTLM,
            AiModelManager.matchModelSpecByFileName("Hy-MT3-1.8B_int8.litertlm.bin")
        )
        assertEquals(
            AiModelSpec.HY_MT3_1_8B_LITERTLM,
            AiModelManager.matchModelSpecByFileName("Hy-MT3-1.8B_int8 (2).litertlm.octet-stream")
        )
        assertNull(AiModelManager.matchModelSpecByFileName("gemma-4-E2B-it.litertlm"))
        assertNull(AiModelManager.matchModelSpecByFileName("random_video.mp4"))
    }

    @Test
    fun moonshineFrameAlignmentAllCapsProtectionCjkGateAndEndTimingTrimmingWork() {
        // 1. Moonshine TR requires audio length to be an exact multiple of 80 samples
        val unaligned = ShortArray(3_328) { 4_000 } // 3328 % 80 == 48
        val padded = AiSubtitlePlanner.prepareAsrFloatSamples(unaligned)
        assertEquals(0, padded.size % 80)
        assertEquals(3_360, padded.size)

        // Quiet clip gets gently normalized without clipping
        val quiet = ShortArray(2_000) { if (it % 2 == 0) 600 else -600 }
        val boosted = AiSubtitlePlanner.prepareAsrFloatSamples(quiet)
        assertTrue(boosted.maxOf { kotlin.math.abs(it) } in 0.14f..0.50f)

        // 2. ALL-CAPS English safeguard + East Asian script verification
        assertEquals(
            "Hello everyone! I'm ready for TV.",
            AiSubtitlePlanner.cleanAsrTranscript("HELLO EVERYONE! I'M READY FOR TV.")
        )
        assertEquals(
            "Hello World, This Is Mixed Case.",
            AiSubtitlePlanner.cleanAsrTranscript("Hello World, This Is Mixed Case.")
        )
        assertTrue(AiSubtitlePlanner.containsEastAsianScript("こんにちは世界"))
        assertTrue(AiSubtitlePlanner.containsEastAsianScript("안녕하세요"))
        assertFalse(AiSubtitlePlanner.containsEastAsianScript("HELLO EVERYONE"))
        assertFalse(AiSubtitlePlanner.containsEastAsianScript("Merhaba dünya"))

        // 3. Token-timestamp tightening trims trailing silence so subtitles exit right after speech
        val (tStart, tEnd) = AiSubtitlePlanner.refineUtteranceBoundsFromTokenTimestamps(
            audioSliceStartMs = 1_000L,
            audioSliceEndMs = 5_000L,
            fallbackStartMs = 1_200L,
            fallbackEndMs = 4_800L,
            timestamps = floatArrayOf(0.24f, 0.55f, 1.10f),
            durations = floatArrayOf(0.20f, 0.25f, 0.22f)
        )
        assertTrue("Expected tightened start ~1200ms, got $tStart", tStart in 1_150L..1_260L)
        assertTrue("Expected tightened end ~2410ms (not 4800ms!), got $tEnd", tEnd in 2_300L..2_550L)

        // 4. PCM energy end-trimming for Moonshine TR trims silent tail cleanly
        val sr = 16_000
        val pcmWithTail = ShortArray(sr * 3) { i ->
            val ms = (i * 1000L) / sr
            if (ms in 100L..1_400L) 7_000 else 15
        }
        val (eStart, eEnd) = AiSubtitlePlanner.tightenCueBoundsWithPcmEnergy(
            startMs = 2_000L,
            endMs = 5_000L,
            pcm16Slice = pcmWithTail,
            sampleRate = sr
        )
        assertTrue("Expected start near 2060ms, got $eStart", eStart in 2_000L..2_150L)
        assertTrue("Expected end trimmed near 3500ms (not 5000ms!), got $eEnd", eEnd in 3_350L..3_650L)
    }

    @Test
    fun prunedLanguageCatalogAndAutoOutputRulesWorkAccurately() {
        assertEquals(37, AiLanguageCatalog.sourceLanguages.size)
        assertEquals(35, AiLanguageCatalog.otherSourceLanguages.size)
        assertEquals(45, AiLanguageCatalog.allLanguages.size)
        assertEquals(43, AiLanguageCatalog.otherTargetLanguages.size)
        assertEquals(45, AiLanguageCatalog.allLanguages.map { it.code.lowercase() }.toSet().size)
        assertEquals("Japanese", AiSubtitlePlanner.languageEnglishName("ja"))

        // Engine routing per input language
        assertEquals(AiAsrEngine.BALBAL_MANAS_TR, AiSubtitleStack.resolveAsrEngine(AiSourceLanguage.TURKISH, null))
        assertEquals(AiAsrEngine.PARAKEET_ULTRA, AiSubtitleStack.resolveAsrEngine(AiSourceLanguage.ENGLISH, null))
        assertEquals(AiAsrEngine.PARAKEET_ULTRA, AiSubtitleStack.resolveAsrEngine(AiSourceLanguage.CUSTOM, "de"))
        assertEquals(AiAsrEngine.QWEN3_ASR, AiSubtitleStack.resolveAsrEngine(AiSourceLanguage.CUSTOM, "ja"))
        assertEquals(AiAsrEngine.QWEN3_ASR, AiSubtitleStack.resolveAsrEngine(AiSourceLanguage.CUSTOM, "ar"))
        assertEquals(AiAsrEngine.AUTO_ALL, AiSubtitleStack.resolveAsrEngine(AiSourceLanguage.AUTO, null))

        // Auto Output Rule: English -> Turkish, ANY non-English -> English!
        assertEquals(
            "tr",
            AiSubtitlePlanner.resolveTargetLanguageCode(
                AiSourceLanguage.ENGLISH, null, AiTranslationTarget.AUTO_SWAP_EN_TR, null
            )
        )
        assertEquals(
            "en",
            AiSubtitlePlanner.resolveTargetLanguageCode(
                AiSourceLanguage.TURKISH, null, AiTranslationTarget.AUTO_SWAP_EN_TR, null
            )
        )
        assertEquals(
            "en",
            AiSubtitlePlanner.resolveTargetLanguageCode(
                AiSourceLanguage.CUSTOM, "ja", AiTranslationTarget.AUTO_SWAP_EN_TR, null
            )
        )
        assertEquals(
            "en",
            AiSubtitlePlanner.resolveTargetLanguageCode(
                AiSourceLanguage.CUSTOM, "de", AiTranslationTarget.AUTO_SWAP_EN_TR, null
            )
        )
        assertEquals("tr", AiSubtitlePlanner.resolveAutoTargetForDetectedLang("en"))
        assertEquals("en", AiSubtitlePlanner.resolveAutoTargetForDetectedLang("tr"))
        assertEquals("en", AiSubtitlePlanner.resolveAutoTargetForDetectedLang("ja"))
        assertEquals("en", AiSubtitlePlanner.resolveAutoTargetForDetectedLang("eu"))

        assertTrue(AiLanguageCatalog.filterSourceLanguages("Japon", isTurkish = true).any { it.code == "ja" })
        assertTrue(AiLanguageCatalog.filterSourceLanguages("Arapça", isTurkish = true).any { it.code == "ar" })
        assertFalse(AiLanguageCatalog.filterSourceLanguages("Gürcüce", isTurkish = true).any { it.code == "ka" })
        assertTrue(AiLanguageCatalog.filterTargetLanguages("Gürcüce", isTurkish = true).any { it.code == "ka" })
    }

    @Test
    fun smartSubtitlesMenuEntryUsesPlainTextSubtitleWithoutBoxedBadge() {
        assertEquals("Akıllı Altyazı", ProcessingMode.EMBED_SUBTITLES.localizedTitle(TurkishStrings))
        assertEquals("Smart Subtitles", ProcessingMode.EMBED_SUBTITLES.localizedTitle(EnglishStrings))
        assertEquals("", ProcessingMode.EMBED_SUBTITLES.localizedQualityTag(TurkishStrings))
        assertEquals("", ProcessingMode.EMBED_SUBTITLES.localizedQualityTag(EnglishStrings))
        val trSub = ProcessingMode.EMBED_SUBTITLES.localizedSubtitle(TurkishStrings)
        assertTrue(trSub.contains("Otomatik altyazı", ignoreCase = true))
        assertTrue(trSub.contains("Hardsub"))
        assertTrue(trSub.contains("Softsub"))
    }

    @Test
    fun officialHyMt3BatchingPromptingAndStrictResponseParsingWorkAccurately() {
        val utterances = listOf(
            AiSubtitlePlanner.TimedUtterance(0L, 1_500L, "Hello everyone.", null),
            AiSubtitlePlanner.TimedUtterance(1_800L, 3_200L, "How are you doing today?", null),
            AiSubtitlePlanner.TimedUtterance(3_500L, 5_000L, "Let's get started right now.", null),
            AiSubtitlePlanner.TimedUtterance(5_300L, 6_800L, "Are you ready?", null),
            // 5th line exceeds max batch size (4) -> new batch
            AiSubtitlePlanner.TimedUtterance(7_000L, 8_500L, "First step is simple.", null),
            // Large gap (> 6s) -> new batch
            AiSubtitlePlanner.TimedUtterance(18_000L, 19_500L, "After the break we continue.", null),
            // Contains literal delimiter -> must be isolated into a single-line batch
            AiSubtitlePlanner.TimedUtterance(20_000L, 21_500L, "A ||| B", null)
        )
        val batches = AiSubtitlePlanner.planHyMt3TranslationBatches(utterances)
        assertEquals(4, batches.size)
        assertEquals(listOf(0, 1, 2, 3), batches[0])
        assertEquals(listOf(4), batches[1])
        assertEquals(listOf(5), batches[2])
        assertEquals(listOf(6), batches[3])

        // Official Template 5 (Delimiters) batch prompt - default (zero system prompt overhead)
        val batchPrompt = AiSubtitlePlanner.buildHyMt3OfficialBatchPrompt(
            targetLangCode = "tr",
            sourceLines = listOf("Hello everyone.", "How are you?"),
            style = AiTranslationStyle.NATURAL_DAILY,
            customUserPrompt = "",
            detectedSourceLangCode = "en"
        )
        assertTrue(batchPrompt.contains("Please accurately translate the following text into Turkish."))
        assertTrue(batchPrompt.contains("retain the exact same number of delimiters"))
        assertTrue(batchPrompt.contains("Hello everyone. ||| How are you?"))

        // Official Style template
        val slangBatch = AiSubtitlePlanner.buildHyMt3OfficialBatchPrompt(
            targetLangCode = "tr",
            sourceLines = listOf("What the hell is this?", "Get out!"),
            style = AiTranslationStyle.STREET_SLANG,
            customUserPrompt = "",
            detectedSourceLangCode = "en"
        )
        assertTrue(slangBatch.contains("[Uncensored colloquial movie subtitles; never soften profanity]"))

        // Official Personalization template when user supplies a short custom instruction
        val customBatch = AiSubtitlePlanner.buildHyMt3OfficialBatchPrompt(
            targetLangCode = "tr",
            sourceLines = listOf("We need to move.", "Now."),
            style = AiTranslationStyle.NATURAL_DAILY,
            customUserPrompt = "Kısa sinema altyazısı tonu kullan.",
            detectedSourceLangCode = "en"
        )
        assertTrue(customBatch.contains("[Source Text]"))
        assertTrue(customBatch.contains("[Translation Tasks]"))
        assertTrue(customBatch.contains("Kısa sinema altyazısı tonu kullan."))

        // Official ZH -> EN compact Chinese prompt template
        val zhSingle = AiSubtitlePlanner.buildHyMt3OfficialSinglePrompt(
            targetLangCode = "en",
            sourceText = "你好，世界。",
            style = AiTranslationStyle.NATURAL_DAILY,
            customUserPrompt = "",
            detectedSourceLangCode = "zh"
        )
        assertTrue(zhSingle.contains("将以下文本翻译为英语"))

        // Official single-line Background Information template (Structured Data 2)
        val singleWithCtx = AiSubtitlePlanner.buildHyMt3OfficialSinglePrompt(
            targetLangCode = "tr",
            sourceText = "He left it there.",
            style = AiTranslationStyle.NATURAL_DAILY,
            customUserPrompt = null,
            detectedSourceLangCode = "en",
            previousLineForContext = "Where is the key?"
        )
        assertTrue(singleWithCtx.startsWith("[Background Information]\n"))
        assertTrue(singleWithCtx.contains("[Source Text]\nHe left it there."))

        // Strict delimiter response parser: valid vs mismatch vs boilerplate vs bloat
        val parsedGood = AiSubtitlePlanner.parseHyMt3BatchResponse(
            rawOutput = "Herkese merhaba. ||| Bugün nasılsınız?",
            expectedCount = 2,
            sourceLines = listOf("Hello everyone.", "How are you?")
        )
        assertEquals(listOf("Herkese merhaba.", "Bugün nasılsınız?"), parsedGood)

        assertNull(
            AiSubtitlePlanner.parseHyMt3BatchResponse(
                rawOutput = "Herkese merhaba, bugün nasılsınız?",
                expectedCount = 2,
                sourceLines = listOf("Hello everyone.", "How are you?")
            )
        )
        assertNull(
            AiSubtitlePlanner.parseHyMt3BatchResponse(
                rawOutput = "You must retain the exact same number of delimiters ||| Nasılsınız?",
                expectedCount = 2,
                sourceLines = listOf("Hello", "How are you?")
            )
        )

        // Token budget scales smoothly and stays bounded
        assertTrue(AiSubtitlePlanner.computeHyMt3MaxOutputTokens(40, 1) in 96..220)
        assertTrue(AiSubtitlePlanner.computeHyMt3MaxOutputTokens(260, 4) in 200..512)
    }

    @Test
    fun allSixteenDownloadedScreenshotModelFilenamesMatchCanonicalSpecsInstantly() {
        val exactExpectedPairs = listOf(
            "balbal-manas-model-plain.onnx" to AiModelSpec.BALBAL_MANAS_MODEL,
            "balbal-manas-model-plain.onnx.data" to AiModelSpec.BALBAL_MANAS_DATA,
            "balbal-manas-vocab.txt" to AiModelSpec.BALBAL_MANAS_VOCAB,
            "Hy-MT3-1.8B_int8.litertlm" to AiModelSpec.HY_MT3_1_8B_LITERTLM,
            "parakeet-ultra-decoder.int8.onnx" to AiModelSpec.PARAKEET_ULTRA_DECODER,
            "parakeet-ultra-encoder.int8.onnx" to AiModelSpec.PARAKEET_ULTRA_ENCODER,
            "parakeet-ultra-joiner.int8.onnx" to AiModelSpec.PARAKEET_ULTRA_JOINER,
            "parakeet-ultra-tokens.txt" to AiModelSpec.PARAKEET_ULTRA_TOKENS,
            "qwen3-asr-conv-frontend.onnx" to AiModelSpec.QWEN3_ASR_CONV_FRONTEND,
            "qwen3-asr-decoder.int8.onnx" to AiModelSpec.QWEN3_ASR_DECODER,
            "qwen3-asr-encoder.int8.onnx" to AiModelSpec.QWEN3_ASR_ENCODER,
            "qwen3-asr-merges.txt" to AiModelSpec.QWEN3_ASR_MERGES,
            "qwen3-asr-tokenizer-config.json" to AiModelSpec.QWEN3_ASR_TOKENIZER_CONFIG,
            "qwen3-asr-vocab.json" to AiModelSpec.QWEN3_ASR_VOCAB,
            "silero_vad.onnx" to AiModelSpec.SILERO_VAD,
            "smart-turn-v3.2-cpu.onnx" to AiModelSpec.SMART_TURN_V3
        )
        assertEquals(16, exactExpectedPairs.size)
        for ((fileName, expectedSpec) in exactExpectedPairs) {
            assertEquals(
                "Exact filename failed to match: $fileName",
                expectedSpec,
                AiModelManager.matchModelSpecByFileName(fileName)
            )
            assertEquals(
                "Prefixed path failed to match: $fileName",
                expectedSpec,
                AiModelManager.matchModelSpecByFileName("Download/Editerya/AI Models/$fileName")
            )
        }
        // Underscore/hyphen variants & collision-free upstream filenames also resolve cleanly
        assertEquals(AiModelSpec.SILERO_VAD, AiModelManager.matchModelSpecByFileName("silero-vad.onnx"))
        assertEquals(AiModelSpec.SMART_TURN_V3, AiModelManager.matchModelSpecByFileName("smart_turn_v3.2_cpu.onnx"))
        assertEquals(AiModelSpec.BALBAL_MANAS_MODEL, AiModelManager.matchModelSpecByFileName("model-plain.onnx"))
        assertEquals(AiModelSpec.BALBAL_MANAS_DATA, AiModelManager.matchModelSpecByFileName("model-plain.onnx.data"))
        assertEquals(AiModelSpec.QWEN3_ASR_CONV_FRONTEND, AiModelManager.matchModelSpecByFileName("conv_frontend.onnx"))
        assertEquals(AiModelSpec.QWEN3_ASR_MERGES, AiModelManager.matchModelSpecByFileName("merges.txt"))
        assertEquals(AiModelSpec.QWEN3_ASR_TOKENIZER_CONFIG, AiModelManager.matchModelSpecByFileName("tokenizer_config.json"))
        assertEquals(AiModelSpec.QWEN3_ASR_VOCAB, AiModelManager.matchModelSpecByFileName("vocab.json"))
    }

    @Test
    fun stylePresetPromptDeduplicatesAndCustomPromptShrinksBatchesForPrefill128() {
        val formalPreset = AiSubtitlePlanner.presetPromptForStyle(AiTranslationStyle.FORMAL)
        val slangPreset = AiSubtitlePlanner.presetPromptForStyle(AiTranslationStyle.STREET_SLANG)
        assertEquals("", AiSubtitlePlanner.presetPromptForStyle(AiTranslationStyle.NATURAL_DAILY))
        assertTrue(formalPreset.isNotBlank())
        assertTrue(slangPreset.isNotBlank())

        // Passing the populated preset text into buildHyMt3OfficialBatchPrompt uses compact Style template (NO [Translation Tasks] bloat!)
        val formalPrompt = AiSubtitlePlanner.buildHyMt3OfficialBatchPrompt(
            targetLangCode = "tr",
            sourceLines = listOf("Good evening.", "Please have a seat."),
            style = AiTranslationStyle.FORMAL,
            customUserPrompt = formalPreset
        )
        assertTrue(formalPrompt.contains("[$formalPreset]"))
        assertFalse("Preset text must NOT inflate into [Translation Tasks]", formalPrompt.contains("[Translation Tasks]"))

        // Batch planning shrinks cleanly for short vs long custom prompts to stay inside prefill_128
        val utterances = (0 until 6).map { i ->
            AiSubtitlePlanner.TimedUtterance(
                startMs = i * 2000L,
                endMs = i * 2000L + 1500L,
                originalText = "This is subtitle sentence number $i in the video.",
                translatedText = null
            )
        }
        val defaultBatches = AiSubtitlePlanner.planHyMt3TranslationBatchesForPrompt(
            utterances = utterances,
            style = AiTranslationStyle.FORMAL,
            customUserPrompt = formalPreset
        )
        assertTrue("Preset prompt keeps full 4-cue batching", defaultBatches.first().size == 4)

        val shortCustomBatches = AiSubtitlePlanner.planHyMt3TranslationBatchesForPrompt(
            utterances = utterances,
            style = AiTranslationStyle.NATURAL_DAILY,
            customUserPrompt = "Use crisp cinema phrasing."
        )
        assertTrue("Short custom prompt caps batch size <= 2", shortCustomBatches.all { it.size <= 2 })

        val longCustomBatches = AiSubtitlePlanner.planHyMt3TranslationBatchesForPrompt(
            utterances = utterances,
            style = AiTranslationStyle.NATURAL_DAILY,
            customUserPrompt = "Translate using classic historical Ottoman period dialogue with formal pronouns and preserve every character title accurately."
        )
        assertTrue("Long custom prompt (>100 chars) uses solo batches to avoid prefill_1024 cliff", longCustomBatches.all { it.size == 1 })
        assertEquals(6, longCustomBatches.size)
    }

    @Test
    fun hyMt3MultilingualLeakGuardsBlockTurkishAndUniversalPromptEchoes() {
        // Exact real-world leak reported in production must be rejected at every layer
        val exactTurkishLeak = "[Arka Plan Bilgileri] [Lütfen metni aşağıdaki arka plan bilgilerini dikkate alarak Türkçe'ye çevirin]"
        assertNull(AiSubtitlePlanner.parseGemmaTranslationResponse(exactTurkishLeak))
        assertTrue(
            AiSubtitlePlanner.isSuspectedPromptOrContextLeak(
                translatedText = exactTurkishLeak,
                sourceText = "Let's go."
            )
        )
        assertNull(
            AiSubtitlePlanner.parseHyMt3BatchResponse(
                rawOutput = "Merhaba. ||| $exactTurkishLeak",
                expectedCount = 2,
                sourceLines = listOf("Hello.", "Let's go.")
            )
        )

        // Full multi-line translated Turkish prompt leak & non-Turkish localized header leaks
        val turkishFullLeak = "[Arka Plan Bilgileri]\nÖnceki satır\n\nLütfen aşağıdaki metni verilen arka plan bilgilerini dikkate alarak Türkçe'ye çevirin.\n\n[Kaynak Metin]\nMerhaba"
        assertNull(AiSubtitlePlanner.parseGemmaTranslationResponse(turkishFullLeak))
        assertNull(AiSubtitlePlanner.parseGemmaTranslationResponse("[Hintergrundinformationen]\nVorheriger Satz\n\n[Quelltext]\nHallo"))
        assertNull(AiSubtitlePlanner.parseGemmaTranslationResponse("【背景信息】\n上一句\n【待翻译文本】\n你好"))

        // Language-agnostic structural bracket leak (2 bracket blocks or single >= 30 char bracket block)
        assertTrue(
            AiSubtitlePlanner.isSuspectedPromptOrContextLeak(
                translatedText = "[Contexte] [Veuillez traduire le texte suivant en français]",
                sourceText = "Good morning."
            )
        )
        assertTrue(
            AiSubtitlePlanner.isSuspectedPromptOrContextLeak(
                translatedText = "[Bitte übersetzen Sie den folgenden Text ohne zusätzliche Erklärung]",
                sourceText = "Okay."
            )
        )

        // Numbered [Translation Tasks] echo & echoed active custom instruction
        assertTrue(
            AiSubtitlePlanner.isSuspectedPromptOrContextLeak(
                translatedText = "1. Kısa sinema dili kullan. 2. Metni çevir.",
                sourceText = "Let's move."
            )
        )
        assertTrue(
            AiSubtitlePlanner.isSuspectedPromptOrContextLeak(
                translatedText = "Use crisp cinema phrasing. Hemen gidelim.",
                sourceText = "Let's go right now.",
                activeInstructionText = "Use crisp cinema phrasing."
            )
        )

        // Short cue (< 8 chars) inflated by long leaked prompt is caught, while natural CJK->TR expansion passes
        assertTrue(
            AiSubtitlePlanner.isSuspectedPromptOrContextLeak(
                translatedText = "Bu cümle kısa bir kelimenin çevirisi olamayacak kadar uzun bir talimat metni ve ekstra açıklama içeriyor.",
                sourceText = "Okay."
            )
        )
        assertFalse(
            AiSubtitlePlanner.isSuspectedPromptOrContextLeak(
                translatedText = "Tamam, anlaşıldı.",
                sourceText = "Okay."
            )
        )
        assertFalse(
            "Dense Japanese sentence expanding naturally into Turkish must NOT false-positive",
            AiSubtitlePlanner.isSuspectedPromptOrContextLeak(
                translatedText = "Bugün burada olduğunuz için hepinize gerçekten çok teşekkür ederim.",
                sourceText = "本日はお越しいただき本当にありがとうございます。"
            )
        )

        // Special token artifacts are stripped cleanly while valid translation passes
        assertEquals(
            "Merhaba dünya!",
            AiSubtitlePlanner.parseGemmaTranslationResponse("<|startoftext|>Merhaba dünya!<|eos|>")
        )

        // Stray leading/trailing delimiters recover cleanly without breaking strict alignment
        assertEquals(
            listOf("Merhaba.", "Nasılsın?"),
            AiSubtitlePlanner.parseHyMt3BatchResponse(
                rawOutput = " ||| Merhaba. ||| Nasılsın? ||| ",
                expectedCount = 2,
                sourceLines = listOf("Hello.", "How are you?")
            )
        )

        // Single prompts for Style and Personalization never emit [Background Information] hybrids
        val styleSingle = AiSubtitlePlanner.buildHyMt3OfficialSinglePrompt(
            targetLangCode = "tr",
            sourceText = "Good evening.",
            style = AiTranslationStyle.FORMAL,
            previousLineForContext = "Welcome to the show."
        )
        assertFalse(styleSingle.contains("[Background Information]"))
        val customSingle = AiSubtitlePlanner.buildHyMt3OfficialSinglePrompt(
            targetLangCode = "tr",
            sourceText = "Good evening.",
            style = AiTranslationStyle.NATURAL_DAILY,
            customUserPrompt = "Use concise cinema subtitles.",
            previousLineForContext = "Welcome to the show."
        )
        assertFalse(customSingle.contains("[Background Information]"))
    }

    @Test
    fun hyMt3RepetitionLoopDetectorCatchesRunawayLoopsWithoutFalsePositives() {
        assertTrue(
            AiSubtitlePlanner.isSuspectedRepetitionLoop(
                text = "tamam tamam tamam tamam tamam tamam",
                sourceText = "Okay."
            )
        )
        assertTrue(
            AiSubtitlePlanner.isSuspectedRepetitionLoop(
                text = "bu doğru değil bu doğru değil bu doğru değil",
                sourceText = "That's not right."
            )
        )
        assertTrue(
            AiSubtitlePlanner.isSuspectedRepetitionLoop(
                text = "ありがとうありがとうありがとうありがとう",
                sourceText = "Thank you."
            )
        )
        // Normal emphatic subtitles and source-present lyrics must NOT trigger
        assertFalse(AiSubtitlePlanner.isSuspectedRepetitionLoop("Hayır, hayır, hayır!", "No, no, no!"))
        assertFalse(AiSubtitlePlanner.isSuspectedRepetitionLoop("Bekle, bekle, bekle, bekle!", "Wait, wait, wait!"))
        assertFalse(AiSubtitlePlanner.isSuspectedRepetitionLoop("la la la la la la", "la la la la la la"))

        // Batch parser rejects a batch if any segment loops
        assertNull(
            AiSubtitlePlanner.parseHyMt3BatchResponse(
                rawOutput = "Merhaba. ||| tamam tamam tamam tamam tamam tamam",
                expectedCount = 2,
                sourceLines = listOf("Hello.", "Okay.")
            )
        )
    }

    @Test
    fun hyMt3ScriptAwareBatchingAndConditionalOverlapAnchoringStayInPrefill128() {
        // 1. Dense Japanese lines (~35 CJK chars each) shrink to <= 2 cues/batch to fit prefill_128
        val jaUtterances = (0 until 6).map { i ->
            AiSubtitlePlanner.TimedUtterance(
                startMs = i * 2_000L,
                endMs = i * 2_000L + 1_600L,
                originalText = "本日は素晴らしいイベントにご参加いただき本当にありがとうございます第${i}部",
                translatedText = null
            )
        }
        val jaBatches = AiSubtitlePlanner.planHyMt3TranslationBatchesForPrompt(jaUtterances)
        assertTrue("Dense Japanese batches shrink to <= 2 cues to avoid prefill_1024", jaBatches.all { it.size <= 2 })
        for (batch in jaBatches) {
            val payload = AiSubtitlePlanner.estimateHyMt3BatchPayloadTokens(batch.map { jaUtterances[it].originalText })
            assertTrue(
                "Every Japanese batch stays within prefill_128 budget (50 + $payload <= 122)",
                50 + payload <= AiSubtitlePlanner.HY_MT3_PREFILL_128_SAFE_TOKENS
            )
        }

        // 2. Conditional 1-cue overlap context anchoring:
        //    - Batch 0: cues 0..3 (no anchor, first batch)
        //    - Batch 1: solo trailing cue 4 -> gets anchor = 3!
        val trailingSolo = listOf(
            AiSubtitlePlanner.TimedUtterance(0L, 1_200L, "Hello everyone.", null),
            AiSubtitlePlanner.TimedUtterance(1_400L, 2_600L, "Where is the key?", null),
            AiSubtitlePlanner.TimedUtterance(2_800L, 4_000L, "I put it on the desk.", null),
            AiSubtitlePlanner.TimedUtterance(4_200L, 5_400L, "Did Sam see it?", null),
            AiSubtitlePlanner.TimedUtterance(5_700L, 6_900L, "He took it and left.", null)
        )
        val trailingPlan = AiSubtitlePlanner.planHyMt3ExecutionBatches(trailingSolo)
        assertEquals(2, trailingPlan.size)
        assertNull(trailingPlan[0].contextAnchorIndex)
        assertEquals(listOf(4), trailingPlan[1].targetIndices)
        assertEquals(3, trailingPlan[1].contextAnchorIndex)

        // 3. Mid-sentence boundary attaches anchor, while clean sentence boundary does NOT waste decode tokens
        val midSentence = listOf(
            AiSubtitlePlanner.TimedUtterance(0L, 1_000L, "Listen closely.", null),
            AiSubtitlePlanner.TimedUtterance(1_200L, 2_200L, "We have no time.", null),
            AiSubtitlePlanner.TimedUtterance(2_400L, 3_400L, "Check the door.", null),
            AiSubtitlePlanner.TimedUtterance(3_600L, 4_600L, "If you see him,", null),
            AiSubtitlePlanner.TimedUtterance(4_900L, 5_900L, "tell him I'm sorry.", null),
            AiSubtitlePlanner.TimedUtterance(6_100L, 7_100L, "That is all.", null)
        )
        val midPlan = AiSubtitlePlanner.planHyMt3ExecutionBatches(midSentence)
        assertEquals(2, midPlan.size)
        assertEquals(3, midPlan[1].contextAnchorIndex)

        val cleanBoundary = listOf(
            AiSubtitlePlanner.TimedUtterance(0L, 1_000L, "Listen closely.", null),
            AiSubtitlePlanner.TimedUtterance(1_200L, 2_200L, "We have no time.", null),
            AiSubtitlePlanner.TimedUtterance(2_400L, 3_400L, "Check the door.", null),
            AiSubtitlePlanner.TimedUtterance(3_600L, 4_600L, "See you tomorrow.", null),
            AiSubtitlePlanner.TimedUtterance(4_900L, 5_900L, "Good morning everyone.", null),
            AiSubtitlePlanner.TimedUtterance(6_100L, 7_100L, "Let's begin today.", null)
        )
        val cleanPlan = AiSubtitlePlanner.planHyMt3ExecutionBatches(cleanBoundary)
        assertEquals(2, cleanPlan.size)
        assertNull("Clean multi-cue sentence boundary skips overlap anchor to save GPU decode tokens", cleanPlan[1].contextAnchorIndex)

        // 4. Scene cut (> 3.8s gap) and literal `|||` cue never attach an overlap anchor
        val sceneCutAndPipe = listOf(
            AiSubtitlePlanner.TimedUtterance(0L, 1_000L, "First scene ends.", null),
            AiSubtitlePlanner.TimedUtterance(10_000L, 11_000L, "New scene starts.", null),
            AiSubtitlePlanner.TimedUtterance(11_500L, 12_500L, "Choice A ||| Choice B", null)
        )
        val cutPlan = AiSubtitlePlanner.planHyMt3ExecutionBatches(sceneCutAndPipe)
        assertTrue(cutPlan.all { it.contextAnchorIndex == null })
    }

    @Test
    fun stratifiedAutoProbePreventsEnglishIntroFromHijackingJapaneseVideo() {
        // 12 VAD segments across a 60s VTuber clip: segment 0 (0..5s) is English intro, 1..11 are Japanese
        val segments = (0 until 12).map { i ->
            AiSubtitlePlanner.VadSpeechSegment(startMs = i * 5_000L, endMs = i * 5_000L + 3_500L)
        }
        val picked = AiSubtitlePlanner.selectStratifiedAutoProbeSegments(segments, maxClips = 5)
        assertEquals(5, picked.size)
        // Must skip segment 0 (brief opening greeting) and spread across the body of the video
        assertTrue("Stratified probe must avoid anchoring on index 0 intro", picked.first().startMs > 0L)
        assertTrue("Stratified probe must reach second half of video", picked.last().startMs >= 40_000L)

        // Short video (4 clips: 1 English intro + 3 Japanese clips where Parakeet hallucinates "no to so")
        val parakeetMixedClips = listOf(
            "Hey hello everyone welcome back to the stream",
            "no to so in a",
            "ne yo to ka no",
            "a so desu no to"
        )
        assertFalse(
            "1/4 English intro + Japanese hallucinations must NOT short-circuit to Parakeet Ultra",
            AiSubtitlePlanner.hasStrongEnglishAutoProbeConsensus(parakeetMixedClips)
        )

        // Genuine English video passes fast consensus with 0 extra model loads
        val parakeetEnglishClips = listOf(
            "Hey hello everyone welcome back to the stream",
            "Today we are going to build something really cool",
            "Let me show you how this works in practice",
            "Thank you so much for watching the video"
        )
        assertTrue(
            "Genuine English video must fast-keep Parakeet Ultra",
            AiSubtitlePlanner.hasStrongEnglishAutoProbeConsensus(parakeetEnglishClips)
        )

        // Qwen3-ASR wins Japanese cleanly even when clip 0 was English
        assertEquals(
            "ja",
            AiSubtitlePlanner.resolveQwen3AutoProbeWinner(
                clipDetectedCodes = listOf("en", "ja", "ja", "ja"),
                totalClips = 4
            )
        )
        assertEquals(
            "ja",
            AiSubtitlePlanner.resolveQwen3AutoProbeWinner(
                clipDetectedCodes = listOf("en", "en", "ja", "ja", "ja"),
                totalClips = 5
            )
        )
        assertNull(
            AiSubtitlePlanner.resolveQwen3AutoProbeWinner(
                clipDetectedCodes = listOf("en", "en", "en", "en", "en"),
                totalClips = 5
            )
        )

        // Specialist-priority Qwen3-first routing:
        // 1) Even 1 Japanese clip among 4 English clips MUST pick Qwen3-ASR (with hasMixedEnglish = true)
        val mixedJpEn = AiSubtitlePlanner.resolveSpecialistAutoRouteFromQwenProbe(
            listOf(
                "en" to "Hey hello everyone welcome back to the stream",
                "en" to "Today we are playing this new game together",
                "en" to "Wait a second let me check the audio",
                "ja" to "こんにちはみんな、今日もよろしくね",
                "en" to "Okay let's go right now"
            )
        )
        assertEquals(AiAsrEngine.QWEN3_ASR, mixedJpEn.targetEngine)
        assertEquals("ja", mixedJpEn.detectedLangCode)
        assertTrue("Bilingual JP+EN clip must set hasMixedEnglish=true", mixedJpEn.hasMixedEnglish)

        // 2) Pure Japanese video picks Qwen3-ASR with hasMixedEnglish = false
        val pureJp = AiSubtitlePlanner.resolveSpecialistAutoRouteFromQwenProbe(
            listOf(
                "ja" to "今日はすごい動画を作りました",
                "ja" to "ぜひ最後まで見てくださいね"
            )
        )
        assertEquals(AiAsrEngine.QWEN3_ASR, pureJp.targetEngine)
        assertEquals("ja", pureJp.detectedLangCode)
        assertFalse(pureJp.hasMixedEnglish)

        // 3) Even 1 Turkish clip among English clips MUST pick Balbal-v2-Manas
        val mixedTrEn = AiSubtitlePlanner.resolveSpecialistAutoRouteFromQwenProbe(
            listOf(
                "en" to "Welcome back to the benchmark test",
                "en" to "Here is the GPU frame rate result",
                "tr" to "Arkadaşlar bugün performans testini yapıyoruz ve sonuçlar çok güzel",
                "en" to "Thank you for watching"
            )
        )
        assertEquals(AiAsrEngine.BALBAL_MANAS_TR, mixedTrEn.targetEngine)
        assertEquals("tr", mixedTrEn.detectedLangCode)

        // 4) Pure English (0 Asian/MENA/Turkish words) routes directly to Parakeet Ultra without Balbal check
        val pureEn = AiSubtitlePlanner.resolveSpecialistAutoRouteFromQwenProbe(
            listOf(
                "en" to "Welcome back everyone to another tutorial video",
                "en" to "Today we will test the encoding speed and quality",
                "en" to "Let's compare the results side by side"
            )
        )
        assertEquals(AiAsrEngine.PARAKEET_ULTRA, pureEn.targetEngine)
        assertEquals("en", pureEn.detectedLangCode)
        assertFalse(pureEn.needsBalbalVerification)

        // 5) Pure German routes directly to Parakeet Ultra ("eu") without Balbal check
        val pureDe = AiSubtitlePlanner.resolveSpecialistAutoRouteFromQwenProbe(
            listOf(
                "de" to "Hallo zusammen und willkommen zu diesem neuen Video",
                "de" to "Heute testen wir die neue Version der Anwendung"
            )
        )
        assertEquals(AiAsrEngine.PARAKEET_ULTRA, pureDe.targetEngine)
        assertEquals("eu", pureDe.detectedLangCode)
        assertFalse(pureDe.needsBalbalVerification)
    }
}


