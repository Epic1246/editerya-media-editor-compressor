package com.editerya.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-JVM planning, TEN VAD utterance segmentation, zero-cost acoustic onset/offset refinement,
 * in-memory WAV encoding, strict zero-commentary Gemma 4 E2B multimodal prompt building, and
 * subtitle post-processing utilities.
 *
 * All regexes strictly escape literal `{` and `}` for Android ART/ICU4C safety.
 */
object AiSubtitlePlanner {

    const val SAMPLE_RATE_HZ = 16_000
    /** Silero VAD window size (512 samples = 32 ms @ 16 kHz). */
    const val SILERO_VAD_WINDOW_SAMPLES = 512
    const val SILERO_VAD_FRAME_MS = 32L
    /** Legacy frame-step constant kept for energy fallback tests (256 samples = 16 ms). */
    const val TEN_VAD_HOP_SIZE = 256
    const val TEN_VAD_FRAME_MS = 16L
    /** Audio frame alignment helper (80 samples = 5 ms). */
    const val MOONSHINE_FRAME_ALIGN_SAMPLES = 80
    /** Hard utterance ceiling kept cleanly under Balbal's 30 s and Parakeet Ultra's 20–25 s window. */
    const val HARD_MAX_UTTERANCE_MS = 24_000L
    /** Target max utterance length for crisp 1–2 line synced subtitles. */
    const val TARGET_MAX_UTTERANCE_MS = 7_500L
    /** Number of prior lines carried in Hy-MT3-1.8B's [Background Information] fallback context. */
    const val SLIDING_CONTEXT_LINES = 2
    /** Number of completed utterances grouped into one horizontal live preview card. */
    const val PREVIEW_GROUP_UTTERANCES = 4
    /** Official Hy-MT3-1.8B Delimiters batching parameters sized to stay inside LiteRT-LM's prefill_128 bucket. */
    const val HY_MT3_BATCH_DELIMITER = " ||| "
    const val HY_MT3_MAX_BATCH_UTTERANCES = 4
    const val HY_MT3_MAX_BATCH_CHARS = 280
    const val HY_MT3_MAX_BATCH_GAP_MS = 6_000L
    /** Safe prompt token ceiling to stay inside Hy-MT3-1.8B_int8.litertlm's fast `prefill_128` signature. */
    const val HY_MT3_PREFILL_128_SAFE_TOKENS = 122
    /** Maximum silence gap (ms) to prepend a 1-cue overlap anchor across adjacent batches. */
    const val HY_MT3_CONTEXT_ANCHOR_MAX_GAP_MS = 3_800L
    /** Maximum source character length for a 1-cue overlap context anchor. */
    const val HY_MT3_CONTEXT_ANCHOR_MAX_CHARS = 90

    private val THOUGHT_BLOCK_REGEX = Regex("(?is)<(?:thought|think)>.*?</(?:thought|think)>")
    private val UNCLOSED_THOUGHT_REGEX = Regex("(?is)<(?:thought|think)>.*$")
    private val CHANNEL_THOUGHT_REGEX = Regex("(?is)<\\|channel>thought.*?<channel\\|>")
    private val SPECIAL_TOKEN_ARTIFACT_REGEX = Regex("<\\|[^|>\\n]{1,48}\\|>")
    private val DASH_BLOCK_EXTRACT_REGEX = Regex("(?s)(?:^|\\n)\\s*---\\s*\\n(.*?)\\n\\s*---\\s*(?:\\n|$)")
    private val STANDALONE_DASH_LINE_REGEX = Regex("(?m)^\\s*-{3,}\\s*$")
    private val STRAY_XML_TAG_REGEX = Regex("(?i)</?(?:translate|target|output|subtitle|context|previous|next)>")
    private val BENIGN_SOURCE_HEADER_LINE_REGEX = Regex("(?im)^\\s*\\[source\\s+text\\]\\s*$")
    private val INLINE_SOURCE_HEADER_REGEX = Regex("(?i)\\[source\\s+text\\]")
    private val CONTEXT_HEADER_LINE_REGEX = Regex(
        "(?im)^\\s*(?:\\[(?:previous|next|context|target|background(?:\\s+information)?|source\\s+text|translation\\s+tasks|arka\\s+plan(?:\\s+bilgileri)?|kaynak\\s+metin|çeviri\\s+görevleri|hintergrund(?:informationen)?|quelltext|übersetzungsaufgaben|informations\\s+de\\s+contexte|texte\\s+source|información\\s+de\\s+contexto|texto\\s+fuente|справочная\\s+информация|исходный\\s+текст|背景信息|待翻译文本|背景情報|배경\\s*정보|معلومات\\s+الخلفية)[^\\]]*\\]|【(?:背景信息|待翻译文本|翻译任务|背景情報)[^】]*】)\\s*$"
    )
    private val LEAKED_META_HEADER_REGEX = Regex(
        "(?i)(?:\\[(?:background(?:\\s+information)?|translation\\s+tasks|arka\\s+plan(?:\\s+bilgileri)?|kaynak\\s+metin|çeviri\\s+görevleri|hintergrund(?:informationen)?|quelltext|übersetzungsaufgaben|informations\\s+de\\s+contexte|texte\\s+source|información\\s+de\\s+contexto|texto\\s+fuente|справочная\\s+информация|исходный\\s+текст|背景信息|待翻译文本|背景情報|배경\\s*정보|معلومات\\s+الخلفية)[^\\]]*\\]|【(?:背景信息|待翻译文本|翻译任务|背景情報)[^】]*】)"
    )
    private val LEAKED_INSTRUCTION_REGEX = Regex(
        "(?is)(?:" +
            "taking\\s+the\\s+provided\\s+background\\s+information\\s+into\\s+consideration|" +
            "please\\s+(?:accurately\\s+)?translate\\s+the\\s+following\\s+text\\s+into|" +
            "translate\\s+the\\s+following\\s+text\\s+into\\s+[a-z][a-z\\s()-]{1,32}[.:]|" +
            "only\\s+output\\s+the\\s+translated\\s+result|" +
            "without\\s+any\\s+additional\\s+explanation|" +
            "retain\\s+the\\s+exact\\s+same\\s+number\\s+of(?:\\s+\\|\\|\\|)?\\s+delimiters|" +
            "strictly\\s+do\\s+not\\s+omit,?\\s+escape,?\\s+or\\s+translate|" +
            "translation\\s+style\\s+(?:must\\s+)?strictly\\s+conform|" +
            "keep\\s+the\\s+translation\\s+style\\s+strictly\\s+conforming|" +
            "do\\s+not\\s+translate|" +
            "arka\\s+plan\\s+bilgilerini\\s+dikkate\\s+alarak|" +
            "verilen\\s+arka\\s+plan\\s+bilgiler|" +
            "l[üu]tfen\\s+(?:a[şs]a[ğg][ıi]daki\\s+)?metni\\b.{0,120}\\b(?:[çc]evir|terc[üu]me)|" +
            "a[şs]a[ğg][ıi]daki\\s+metni\\s+[^\\n]{2,48}\\b(?:[çc]evir|terc[üu]me)|" +
            "ek\\s+a[çc][ıi]klama\\s+olmadan|" +
            "ba[şs]ka\\s+(?:bir\\s+)?a[çc][ıi]klama\\s+olmadan|" +
            "(?:sadece|yaln[ıi]zca)\\s+(?:[çc]evrilmi[şs]|[çc]eviri)\\s+sonuc|" +
            "ayn[ıi]\\s+say[ıi]da\\s+(?:ay[ıi]r[ıi]c[ıi]|s[ıi]n[ıi]rlay[ıi]c[ıi])|" +
            "[çc]eviri\\s+stili\\s+(?:kesinlikle|mutlaka)|" +
            "将以下文本.{0,24}翻译为|" +
            "只需要输出翻译后的结果|" +
            "不要额外解释|" +
            "保留等量的分隔符|" +
            "绝对不可遗漏" +
        ")"
    )
    private val BRACKETED_SEGMENT_REGEX = Regex("(?:\\[[^\\]]+\\]|【[^】]+】)")
    private val NUMBERED_TASK_LINE_REGEX = Regex("(?m)(?:^|\\s)[1-9]\\.\\s+\\S+")
    private val HY_MT3_DELIMITER_SPLIT_REGEX = Regex("\\s*\\|\\|\\|\\s*")
    private val CODE_FENCE_REGEX = Regex("(?m)^```[a-zA-Z0-9_-]*\\s*$")
    private val WHITESPACE_COLLAPSE_REGEX = Regex("\\s+")
    private val BRACKET_NOISE_REGEX = Regex("^\\s*(?:\\[[^\\]]*\\]|\\([^)]*\\)|♪+|\\*+[^*]*\\*+)\\s*$")
    private val SRC_PREFIX_REGEX = Regex("(?i)^(?:src|original|source|transcript)\\s*:\\s*(.+)$")
    private val TRG_PREFIX_REGEX = Regex("(?i)^(?:trg|tr|translation|translated|subtitle|sub|output)\\s*:\\s*(.+)$")
    private val LEADING_BULLET_REGEX = Regex("^\\s*(?:[-•*]|\\d+[.):])\\s+")
    private val QWEN_ASR_PREFIX_REGEX = Regex("(?is)^language\\s+([a-zA-Z\\s-]+)<asr_text>\\s*")
    private val SENSEVOICE_TAG_REGEX = Regex("<\\|[^|]+\\|>")
    private val COMPARE_TOKEN_CLEAN_REGEX = Regex("[^\\p{L}\\p{N}\\s']")

    const val AUTO_TARGET_EN_TO_TR_ELSE_EN = "auto_en_to_tr_else_en"
    private const val AUTO_TARGET_CLAUSE = "(English -> Turkish, any other language -> English)"

    private val TURKISH_STOPWORDS = setOf(
        "bir", "ve", "bu", "de", "da", "ne", "için", "ama", "var", "yok", "değil",
        "ben", "sen", "biz", "siz", "çok", "gibi", "mı", "mi", "mu", "mü", "ile",
        "daha", "şey", "evet", "hayır", "şimdi", "sonra", "burada", "nasıl", "neden",
        "çünkü", "diye", "oldu", "olsun", "tamam", "hadi", "gel", "git", "bak", "seni",
        "beni", "bana", "sana", "onu", "bunu", "şunu", "her", "hiç", "zaten", "yani",
        "kadar", "sadece", "olan", "olarak", "benim", "senin", "bizim", "onun"
    )

    private val ENGLISH_STOPWORDS = setOf(
        "the", "and", "you", "that", "is", "to", "of", "it", "in", "for", "on", "with",
        "are", "this", "was", "have", "not", "be", "we", "they", "what", "do", "can",
        "just", "like", "know", "don't", "i'm", "it's", "he", "she", "my", "your",
        "all", "so", "about", "out", "up", "here", "there", "right", "okay", "yeah",
        "yes", "no", "but", "if", "from", "at", "by", "or", "as", "an", "would", "will",
        "going", "get", "got", "one", "think", "see", "come", "want", "because"
    )

    private val SENSEVOICE_ASIAN_CODES = setOf("ja", "ko", "zh", "yue")
    private val PRESERVED_UPPERCASE_WORDS = setOf(
        "I", "OK", "TV", "FBI", "CIA", "USA", "UK", "EU", "UN", "AI", "DNA", "VIP", "DJ", "CEO", "PC", "FPS", "HD", "4K"
    )
    private val SENTENCE_CAP_REGEX = Regex("""(?:^|[.!?]\s+|"\s*)([a-zçğıöşü])""")
    private val STANDALONE_I_REGEX = Regex("""\b(i)(?:'(m|ll|ve|d))?\b""")

    private val SILENCE_SENTINELS = setOf(
        "none",
        "no speech",
        "no speech.",
        "silence",
        "silence.",
        "[silence]",
        "[music]",
        "[no speech]",
        "n/a",
        "-",
        "—",
        "..."
    )

    data class VadSpeechSegment(
        val startMs: Long,
        val endMs: Long
    ) {
        val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
    }

    data class GemmaUtteranceResult(
        val originalText: String,
        val translatedText: String?
    ) {
        val primaryText: String get() = translatedText?.takeIf { it.isNotBlank() } ?: originalText
    }

    data class TimedUtterance(
        val startMs: Long,
        val endMs: Long,
        val originalText: String,
        val translatedText: String?
    ) {
        val finalText: String get() = translatedText?.takeIf { it.isNotBlank() } ?: originalText
    }

    /**
     * Converts per-frame speech probabilities `[0.0f..1.0f]` (e.g., from Agora TEN VAD at 16 ms
     * hop) into tightly synced, non-overlapping speech utterances ready for Gemma 4 E2B:
     * - Hysteresis thresholding (`onset >= 0.50`, `sustain >= 0.35`) prevents mid-word splits.
     * - Splits cleanly on natural speech pauses (`>= 320 ms`).
     * - Merges tiny fragments (`< 550 ms`) across short gaps (`<= 260 ms`) when total stays `<= 7.5 s`.
     * - Splits long non-stop monologues (`> 7.5 s`) at the quietest TEN VAD valley between `4.0 s`
     *   and `7.5 s` (hard capped at `27.5 s` < Gemma 4's 30 s audio encoder limit).
     * - Applies `80 ms` consonant pre-roll and `120 ms` readability tail, clamped cleanly to
     *   adjacent segments and [totalDurationMs].
     */
    fun buildVadSpeechSegments(
        frameProbs: FloatArray,
        frameMs: Long = TEN_VAD_FRAME_MS,
        totalDurationMs: Long = frameProbs.size * frameMs,
        onsetThreshold: Float = 0.50f,
        sustainThreshold: Float = 0.35f,
        minSpeechMs: Long = 240L,
        minSilenceSplitMs: Long = 320L,
        mergeShortGapMs: Long = 260L,
        targetMaxSegmentMs: Long = TARGET_MAX_UTTERANCE_MS,
        hardMaxSegmentMs: Long = HARD_MAX_UTTERANCE_MS,
        preRollMs: Long = 80L,
        tailPadMs: Long = 120L
    ): List<VadSpeechSegment> {
        if (frameProbs.isEmpty() || totalDurationMs <= 0L) return emptyList()
        val safeFrameMs = frameMs.coerceAtLeast(1L)
        val minSilenceFrames = ((minSilenceSplitMs + safeFrameMs - 1) / safeFrameMs).toInt().coerceAtLeast(1)
        val minSpeechFrames = ((minSpeechMs + safeFrameMs - 1) / safeFrameMs).toInt().coerceAtLeast(1)

        // 1. Hysteresis speech/silence state machine
        val rawRanges = ArrayList<Pair<Int, Int>>()
        var inSpeech = false
        var speechStartFrame = 0
        var lastActiveFrame = 0
        var silenceRun = 0

        for (i in frameProbs.indices) {
            val p = frameProbs[i]
            if (!inSpeech) {
                if (p >= onsetThreshold) {
                    inSpeech = true
                    speechStartFrame = i
                    lastActiveFrame = i
                    silenceRun = 0
                }
            } else {
                if (p >= sustainThreshold) {
                    lastActiveFrame = i
                    silenceRun = 0
                } else {
                    silenceRun++
                    if (silenceRun >= minSilenceFrames) {
                        val endExclusive = lastActiveFrame + 1
                        if (endExclusive - speechStartFrame >= minSpeechFrames) {
                            rawRanges.add(speechStartFrame to endExclusive)
                        }
                        inSpeech = false
                        silenceRun = 0
                    }
                }
            }
        }
        if (inSpeech) {
            val endExclusive = lastActiveFrame + 1
            if (endExclusive - speechStartFrame >= minSpeechFrames) {
                rawRanges.add(speechStartFrame to endExclusive)
            }
        }
        if (rawRanges.isEmpty()) return emptyList()

        // 2. Merge ultra-short fragments across short pauses while staying <= targetMaxSegmentMs
        val mergedRanges = ArrayList<Pair<Int, Int>>(rawRanges.size)
        for (range in rawRanges) {
            val prev = mergedRanges.lastOrNull()
            if (prev != null) {
                val gapMs = (range.first - prev.second) * safeFrameMs
                val prevDurMs = (prev.second - prev.first) * safeFrameMs
                val curDurMs = (range.second - range.first) * safeFrameMs
                val combinedDurMs = (range.second - prev.first) * safeFrameMs
                if (
                    gapMs <= mergeShortGapMs &&
                    (prevDurMs < 550L || curDurMs < 550L) &&
                    combinedDurMs <= targetMaxSegmentMs
                ) {
                    mergedRanges[mergedRanges.lastIndex] = prev.first to range.second
                    continue
                }
            }
            mergedRanges.add(range)
        }

        // 3. Split overly long continuous monologues at the lowest TEN VAD probability valley
        val splitRanges = ArrayList<Pair<Int, Int>>(mergedRanges.size)
        val targetMaxFrames = (targetMaxSegmentMs / safeFrameMs).toInt().coerceAtLeast(30)
        val hardMaxFrames = (hardMaxSegmentMs / safeFrameMs).toInt().coerceAtLeast(targetMaxFrames)
        val minSplitSpanFrames = ((targetMaxSegmentMs * 50L / 100L) / safeFrameMs).toInt().coerceAtLeast(20)

        for ((startF, endF) in mergedRanges) {
            var curStart = startF
            while (endF - curStart > targetMaxFrames) {
                val searchFrom = (curStart + minSplitSpanFrames).coerceAtMost(endF - minSpeechFrames)
                val searchTo = (curStart + targetMaxFrames).coerceAtMost(endF - minSpeechFrames)
                if (searchTo <= searchFrom) break

                // Look for lowest 3-frame smoothed probability valley
                var bestSplit = searchTo
                var bestScore = Float.POSITIVE_INFINITY
                for (f in searchFrom..searchTo) {
                    val leftP = frameProbs[(f - 1).coerceAtLeast(0)]
                    val midP = frameProbs[f]
                    val rightP = frameProbs[(f + 1).coerceAtMost(frameProbs.lastIndex)]
                    val avgP = (leftP + midP + rightP) / 3f
                    if (avgP < bestScore) {
                        bestScore = avgP
                        bestSplit = f
                    }
                }
                val finalSplit = if (endF - curStart > hardMaxFrames && bestSplit - curStart > hardMaxFrames) {
                    curStart + hardMaxFrames
                } else {
                    bestSplit
                }
                splitRanges.add(curStart to finalSplit)
                curStart = finalSplit
            }
            if (endF - curStart >= minSpeechFrames) {
                splitRanges.add(curStart to endF)
            }
        }

        // 4. Convert to milliseconds with onset pre-roll + tail pad, strictly non-overlapping
        val result = ArrayList<VadSpeechSegment>(splitRanges.size)
        for (i in splitRanges.indices) {
            val (sf, ef) = splitRanges[i]
            val rawStart = sf * safeFrameMs
            val rawEnd = min(totalDurationMs, ef * safeFrameMs)
            val prevEnd = result.lastOrNull()?.endMs ?: 0L
            val nextRawStart = splitRanges.getOrNull(i + 1)?.first?.let { it * safeFrameMs }

            val paddedStart = max(prevEnd, (rawStart - preRollMs).coerceAtLeast(0L))
            val upperBound = if (nextRawStart != null) {
                min(totalDurationMs, max(rawEnd, nextRawStart - 30L))
            } else {
                totalDurationMs
            }
            val paddedEnd = min(upperBound, rawEnd + tailPadMs).coerceAtLeast(paddedStart + minSpeechMs)
            if (paddedEnd > paddedStart + 100L) {
                result.add(VadSpeechSegment(startMs = paddedStart, endMs = min(totalDurationMs, paddedEnd)))
            }
        }
        return result
    }

    /**
     * Lightweight adaptive RMS energy probability estimator used ONLY as a graceful fallback when
     * native TEN VAD is unavailable (e.g., desktop JVM unit tests or non-ARM64 emulators).
     */
    fun buildEnergyFallbackVadProbabilities(
        pcm16Samples: ShortArray,
        hopSize: Int = TEN_VAD_HOP_SIZE
    ): FloatArray {
        val safeHop = hopSize.coerceAtLeast(64)
        val nFrames = pcm16Samples.size / safeHop
        if (nFrames <= 0) return FloatArray(0)

        val rms = FloatArray(nFrames)
        for (f in 0 until nFrames) {
            val base = f * safeHop
            var sumSq = 0.0
            for (i in 0 until safeHop) {
                val s = pcm16Samples[base + i].toDouble() / 32768.0
                sumSq += s * s
            }
            rms[f] = sqrt(sumSq / safeHop).toFloat()
        }
        val sorted = rms.copyOf().also { it.sort() }
        val floor = sorted[(nFrames * 20) / 100].coerceAtLeast(0.002f)
        val ceiling = sorted[((nFrames - 1) * 90) / 100].coerceAtLeast(floor * 3.0f)
        val span = (ceiling - floor).coerceAtLeast(0.005f)

        return FloatArray(nFrames) { f ->
            ((rms[f] - floor * 1.4f) / (span * 0.45f)).coerceIn(0f, 1f)
        }
    }

    /**
     * Zero-cost (~0.15 ms per 30 s audio) acoustic onset/offset micro-alignment tightening any
     * excess leading or trailing silence on [segments] using 20 ms PCM16 RMS frames, while leaving
     * loud-music / low-SNR scenes 100% untouched.
     */
    fun refineVadSegmentsWithAudioEnergy(
        segments: List<VadSpeechSegment>,
        pcm16Samples: ShortArray,
        sampleRate: Int = SAMPLE_RATE_HZ
    ): List<VadSpeechSegment> {
        if (segments.isEmpty() || pcm16Samples.size < sampleRate / 4) return segments
        val frameMs = 20L
        val frameSamples = ((sampleRate * frameMs) / 1000L).toInt().coerceAtLeast(64)
        val nFrames = pcm16Samples.size / frameSamples
        if (nFrames < 10) return segments

        val frameRms = FloatArray(nFrames)
        for (f in 0 until nFrames) {
            val base = f * frameSamples
            var sumSq = 0.0
            for (i in 0 until frameSamples) {
                val v = pcm16Samples[base + i].toDouble() / 32768.0
                sumSq += v * v
            }
            frameRms[f] = sqrt(sumSq / frameSamples).toFloat()
        }

        val sortedAll = frameRms.copyOf().also { it.sort() }
        val noiseFloor = sortedAll[(nFrames * 20) / 100].coerceAtLeast(0.0015f)
        val maxOnsetShiftMs = 420L
        val maxOffsetTrimMs = 450L
        val preRollMs = 60L
        val tailPadMs = 110L

        return segments.map { seg ->
            if (seg.durationMs < 360L) return@map seg
            val f0 = (seg.startMs / frameMs).toInt().coerceIn(0, nFrames - 1)
            val f1 = ((seg.endMs + frameMs - 1) / frameMs).toInt().coerceIn(f0 + 1, nFrames)
            val segFrames = f1 - f0
            if (segFrames < 16) return@map seg

            val segCopy = frameRms.copyOfRange(f0, f1).also { it.sort() }
            val segPeak = segCopy[((segFrames - 1) * 85) / 100]
            if (segPeak <= max(0.004f, noiseFloor * 1.6f)) return@map seg

            val threshold = max(noiseFloor * 1.45f, noiseFloor + (segPeak - noiseFloor) * 0.14f)
            var firstActive = f0
            while (firstActive < f1 && frameRms[firstActive] < threshold) firstActive++
            var lastActive = f1 - 1
            while (lastActive >= f0 && frameRms[lastActive] < threshold) lastActive--
            if (firstActive > lastActive) return@map seg

            val newStart = if (firstActive >= f0 + 4) {
                (firstActive * frameMs - preRollMs).coerceIn(seg.startMs, seg.startMs + maxOnsetShiftMs)
            } else seg.startMs

            val newEnd = if (lastActive <= f1 - 6) {
                ((lastActive + 1) * frameMs + tailPadMs).coerceIn(seg.endMs - maxOffsetTrimMs, seg.endMs)
            } else seg.endMs

            if (newEnd - newStart < 240L) seg else VadSpeechSegment(newStart, newEnd)
        }
    }

    /**
     * Encodes a slice `[startSample, endSample)` of 16 kHz mono PCM16 samples into an in-memory
     * standard 44-byte RIFF/WAVE [ByteArray] ready for LiteRT-LM `Content.AudioBytes(...)`
     * with zero disk writes.
     */
    fun encodePcm16ToWavBytes(
        pcm16Samples: ShortArray,
        startSample: Int = 0,
        endSample: Int = pcm16Samples.size,
        sampleRate: Int = SAMPLE_RATE_HZ
    ): ByteArray {
        val safeStart = startSample.coerceIn(0, pcm16Samples.size)
        val safeEnd = endSample.coerceIn(safeStart, pcm16Samples.size)
        val count = safeEnd - safeStart
        val dataBytes = count * 2
        val totalSize = 44 + dataBytes
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)

        // RIFF header
        buf.put('R'.code.toByte()); buf.put('I'.code.toByte()); buf.put('F'.code.toByte()); buf.put('F'.code.toByte())
        buf.putInt(36 + dataBytes)
        buf.put('W'.code.toByte()); buf.put('A'.code.toByte()); buf.put('V'.code.toByte()); buf.put('E'.code.toByte())
        // fmt subchunk
        buf.put('f'.code.toByte()); buf.put('m'.code.toByte()); buf.put('t'.code.toByte()); buf.put(' '.code.toByte())
        buf.putInt(16)                     // PCM subchunk size
        buf.putShort(1)                    // AudioFormat = 1 (PCM)
        buf.putShort(1)                    // NumChannels = 1 (Mono)
        buf.putInt(sampleRate)             // SampleRate = 16000
        buf.putInt(sampleRate * 2)         // ByteRate = SampleRate * 1 * 16/8
        buf.putShort(2)                    // BlockAlign = 2
        buf.putShort(16)                   // BitsPerSample = 16
        // data subchunk
        buf.put('d'.code.toByte()); buf.put('a'.code.toByte()); buf.put('t'.code.toByte()); buf.put('a'.code.toByte())
        buf.putInt(dataBytes)
        for (i in safeStart until safeEnd) {
            buf.putShort(pcm16Samples[i])
        }
        return buf.array()
    }

    fun languageEnglishName(code: String): String = AiLanguageCatalog.englishNameFor(code)

    /**
     * Resolves an explicit target language code for Gemma 4 E2B, or `null` when
     * [targetChoice] is [AiTranslationTarget.ORIGINAL_ONLY] (verbatim transcription only).
     *
     * Auto Output Rule ([AiTranslationTarget.AUTO_SWAP_EN_TR]):
     * - English (`en`) -> Turkish (`tr`)
     * - ANY non-English language (`tr`, `de`, `fr`, `ja`, `ko`, `ru`, ...) -> English (`en`)
     * - Unknown (`AUTO`) -> [AUTO_TARGET_EN_TO_TR_ELSE_EN] (resolved to `"tr"` or `"en"` immediately
     *   after Stage 2 ASR detects the real spoken language).
     */
    fun resolveTargetLanguageCode(
        sourceChoice: AiSourceLanguage,
        customSourceLangCode: String?,
        targetChoice: AiTranslationTarget,
        customTargetLangCode: String?
    ): String? {
        val explicitSource = when (sourceChoice) {
            AiSourceLanguage.ENGLISH -> "en"
            AiSourceLanguage.TURKISH -> "tr"
            AiSourceLanguage.CUSTOM -> customSourceLangCode?.trim()?.takeIf { it.isNotEmpty() }
            AiSourceLanguage.AUTO -> null
        }
        return when (targetChoice) {
            AiTranslationTarget.ORIGINAL_ONLY -> null
            AiTranslationTarget.TO_TURKISH -> if (explicitSource.equals("tr", ignoreCase = true)) null else "tr"
            AiTranslationTarget.TO_ENGLISH -> if (explicitSource.equals("en", ignoreCase = true)) null else "en"
            AiTranslationTarget.AUTO_SWAP_EN_TR -> when {
                explicitSource == null -> AUTO_TARGET_EN_TO_TR_ELSE_EN
                explicitSource.equals("en", ignoreCase = true) -> "tr"
                else -> "en"
            }
            AiTranslationTarget.CUSTOM -> {
                val custom = customTargetLangCode?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                if (explicitSource.equals(custom, ignoreCase = true)) null else custom
            }
        }
    }

    /**
     * Resolves [AUTO_TARGET_EN_TO_TR_ELSE_EN] once Stage 2 ASR has identified the spoken language:
     * English -> `"tr"`, every other spoken language -> `"en"`.
     */
    fun resolveAutoTargetForDetectedLang(detectedLangCode: String?): String =
        if (detectedLangCode.equals("en", ignoreCase = true)) "tr" else "en"

    /**
     * Ultra-concise single-sentence translation style presets.
     */
    fun stylePromptDirective(style: AiTranslationStyle): String = when (style) {
        AiTranslationStyle.NATURAL_DAILY ->
            "Natural, everyday spoken movie subtitles."
        AiTranslationStyle.FORMAL ->
            "Formal, polite, and clear subtitles."
        AiTranslationStyle.STREET_SLANG ->
            "Uncensored street slang and raw colloquial speech; never soften profanity."
    }

    /**
     * Converts a 16 kHz PCM16 slice into normalized `FloatArray` samples ready for `sherpa-onnx`:
     * - Pads trailing zeros to a whole multiple of [alignFrameSize] (`80` samples = 5 ms), which is
     *   REQUIRED by `qitv-asr-tr-moonshine-mid`'s ONNX encoder (unaligned lengths throw an ORT shape
     *   exception that `sherpa-onnx` catches as an empty transcript!).
     * - Gently boosts ultra-quiet clips (`peak < 0.08`) to `0.45` peak (mitigating upstream
     *   `sherpa-onnx#4024` quiet-audio degradation in Parakeet TDT v3) while leaving normal audio untouched.
     */
    fun prepareAsrFloatSamples(
        pcm16Samples: ShortArray,
        alignFrameSize: Int = MOONSHINE_FRAME_ALIGN_SAMPLES,
        minSamples: Int = 1_600
    ): FloatArray {
        val rawLen = pcm16Samples.size
        val baseLen = max(rawLen, minSamples)
        val safeAlign = alignFrameSize.coerceAtLeast(1)
        val rem = baseLen % safeAlign
        val finalLen = if (rem == 0) baseLen else baseLen + (safeAlign - rem)

        var maxAbs = 0f
        val out = FloatArray(finalLen)
        for (i in 0 until rawLen) {
            val v = pcm16Samples[i] / 32768.0f
            out[i] = v
            val a = abs(v)
            if (a > maxAbs) maxAbs = a
        }
        if (maxAbs in 0.001f..0.08f) {
            val gain = (0.45f / maxAbs).coerceAtMost(8.0f)
            for (i in 0 until rawLen) {
                out[i] = (out[i] * gain).coerceIn(-1.0f, 1.0f)
            }
        }
        return out
    }

    /**
     * Tightens an utterance's `[startMs, endMs]` display range using exact per-token timestamps
     * emitted by Parakeet TDT v3 (`timestamps` + `durations`) or SenseVoice Small (`timestamps`),
     * so subtitles disappear crisply when the last word ends instead of lingering until the next cue.
     */
    fun refineUtteranceBoundsFromTokenTimestamps(
        audioSliceStartMs: Long,
        audioSliceEndMs: Long,
        fallbackStartMs: Long,
        fallbackEndMs: Long,
        timestamps: FloatArray,
        durations: FloatArray = FloatArray(0)
    ): Pair<Long, Long> {
        if (timestamps.isEmpty()) return fallbackStartMs to fallbackEndMs
        var firstIdx = -1
        var lastIdx = -1
        for (i in timestamps.indices) {
            val t = timestamps[i]
            if (t.isFinite() && t >= 0f) {
                if (firstIdx < 0) firstIdx = i
                lastIdx = i
            }
        }
        if (firstIdx < 0 || lastIdx < firstIdx) return fallbackStartMs to fallbackEndMs

        val firstSec = timestamps[firstIdx].toDouble()
        val lastSec = timestamps[lastIdx].toDouble()
        val lastDurSec = durations.getOrNull(lastIdx)
            ?.takeIf { it.isFinite() && it in 0.02f..1.8f }
            ?.toDouble()
            ?: 0.24

        val rawStartMs = audioSliceStartMs + (firstSec * 1000.0).toLong() - 40L
        val rawEndMs = audioSliceStartMs + ((lastSec + lastDurSec) * 1000.0).toLong() + 90L

        val safeStart = rawStartMs.coerceIn(audioSliceStartMs, max(audioSliceStartMs, audioSliceEndMs - 250L))
        val safeEnd = rawEndMs.coerceIn(safeStart + 320L, min(audioSliceEndMs, max(fallbackEndMs + 160L, safeStart + 320L)))
        return safeStart to safeEnd
    }

    /**
     * Acoustic speech-end tightener for models without token timestamps (e.g., Moonshine TR):
     * trims silent/low-energy tails off the display `[startMs, endMs]` window using 20 ms RMS
     * frames so subtitles exit crisply when speech finishes instead of hanging until the next cue.
     */
    fun tightenCueBoundsWithPcmEnergy(
        startMs: Long,
        endMs: Long,
        pcm16Slice: ShortArray,
        sampleRate: Int = SAMPLE_RATE_HZ
    ): Pair<Long, Long> {
        val durMs = endMs - startMs
        if (durMs < 480L || pcm16Slice.size < sampleRate / 4) return startMs to endMs
        val frameMs = 20L
        val frameSamples = ((sampleRate * frameMs) / 1000L).toInt().coerceAtLeast(64)
        val nFrames = pcm16Slice.size / frameSamples
        if (nFrames < 12) return startMs to endMs

        val rms = FloatArray(nFrames)
        for (f in 0 until nFrames) {
            val base = f * frameSamples
            var sumSq = 0.0
            for (i in 0 until frameSamples) {
                val v = pcm16Slice[base + i].toDouble() / 32768.0
                sumSq += v * v
            }
            rms[f] = sqrt(sumSq / frameSamples).toFloat()
        }
        val sorted = rms.copyOf().also { it.sort() }
        val floor = sorted[(nFrames * 15) / 100].coerceAtLeast(0.0015f)
        val peak = sorted[((nFrames - 1) * 88) / 100]
        if (peak <= max(0.004f, floor * 1.8f)) return startMs to endMs

        val threshold = max(floor * 1.55f, floor + (peak - floor) * 0.14f)
        var firstActive = 0
        while (firstActive < nFrames && rms[firstActive] < threshold) firstActive++
        var lastActive = nFrames - 1
        while (lastActive >= 0 && rms[lastActive] < threshold) lastActive--
        if (firstActive > lastActive) return startMs to endMs

        val newStart = if (firstActive >= 3) {
            (startMs + firstActive * frameMs - 40L).coerceIn(startMs, endMs - 300L)
        } else startMs
        val newEnd = if (lastActive <= nFrames - 5) {
            (startMs + (lastActive + 1) * frameMs + 95L).coerceIn(newStart + 300L, endMs)
        } else endMs
        return newStart to newEnd
    }

    /**
     * Returns `true` when [text] genuinely contains East Asian script characters (CJK Hanzi/Kanji,
     * Japanese Hiragana/Katakana, or Korean Hangul). Used by `AUTO` mode to verify SenseVoice's
     * Asian language-ID prediction and prevent English/European videos from being misrouted to SenseVoice.
     */
    fun containsEastAsianScript(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            if (code in 0x3040..0x30FF || // Hiragana & Katakana
                code in 0x4E00..0x9FFF || // CJK Unified Ideographs
                code in 0xAC00..0xD7AF    // Hangul Syllables
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Restores natural sentence case if an ASR engine (such as SenseVoice on English words)
     * emitted an ALL-CAPS sentence (`>= 6` Latin letters and `>= 85%` uppercase), while leaving
     * normal mixed-case text 100% untouched.
     */
    fun normalizeAllCapsIfNeeded(text: String): String {
        var latinLetters = 0
        var upperLatin = 0
        for (ch in text) {
            if (ch.isLetter() && (ch in 'A'..'Z' || ch in 'a'..'z' || ch in "ÇĞİÖŞÜçğıöşü")) {
                latinLetters++
                if (ch.isUpperCase()) upperLatin++
            }
        }
        if (latinLetters < 6 || upperLatin * 100 < latinLetters * 85) return text

        var lower = text.lowercase(Locale.US)
        // Restore sentence-initial capitalization
        lower = SENTENCE_CAP_REGEX.replace(lower) { match ->
            val full = match.value
            val last = full.last().uppercaseChar()
            full.dropLast(1) + last
        }
        // Restore standalone English pronoun "I" / "I'm" / "I'll" / "I've" / "I'd"
        lower = STANDALONE_I_REGEX.replace(lower) { match ->
            val suffix = match.groupValues[2]
            if (suffix.isEmpty()) "I" else "I'$suffix"
        }
        // Restore common short acronyms (OK, TV, FBI, CIA, USA, AI, ...)
        val tokens = lower.split(' ').map { tok ->
            val core = tok.trim('.', ',', '!', '?', ';', ':', '"', '\'', '(', ')')
            val upCore = core.uppercase(Locale.US)
            if (upCore in PRESERVED_UPPERCASE_WORDS && core.isNotEmpty()) {
                tok.replace(core, upCore)
            } else {
                tok
            }
        }
        return tokens.joinToString(" ")
    }

    /**
     * Refines Silero VAD speech segments using Pipecat **Smart-Turn v3** semantic end-of-turn
     * probabilities:
     * - Whenever two adjacent speech segments are separated by a short/medium hesitation pause
     *   (`[minGapMs..maxGapMs]`) and merging them stays `<= [maxCombinedMs]`, evaluates
     *   [turnCompleteProbability] at the end of the current segment.
     * - If Smart-Turn v3 predicts **incomplete** (`prob < [completeThreshold]`), the speaker is
     *   mid-sentence so the segments are merged into one coherent subtitle utterance.
     * - If Smart-Turn v3 predicts **complete** (`prob >= [completeThreshold]`), the turn is kept
     *   crisply split so subtitles never run together.
     */
    fun mergeSegmentsWithSmartTurn(
        segments: List<VadSpeechSegment>,
        minGapMs: Long = 160L,
        maxGapMs: Long = 950L,
        maxCombinedMs: Long = 7_200L,
        completeThreshold: Float = 0.50f,
        turnCompleteProbability: (windowStartMs: Long, windowEndMs: Long) -> Float
    ): List<VadSpeechSegment> {
        if (segments.size <= 1) return segments
        val merged = ArrayList<VadSpeechSegment>(segments.size)
        var current = segments.first()
        for (i in 1 until segments.size) {
            val next = segments[i]
            val gapMs = next.startMs - current.endMs
            val combinedMs = next.endMs - current.startMs
            if (gapMs in minGapMs..maxGapMs && combinedMs <= maxCombinedMs) {
                val completeProb = turnCompleteProbability(current.startMs, current.endMs)
                if (completeProb < completeThreshold) {
                    current = VadSpeechSegment(startMs = current.startMs, endMs = next.endMs)
                    continue
                }
            }
            merged.add(current)
            current = next
        }
        merged.add(current)
        return merged
    }

    /**
     * Resolves the language option string expected by `sherpa-onnx` `OfflineRecognizer` for
     * Qwen3-ASR (`stream.setOption("language", ...)`), or empty string for auto-detection.
     */
    fun resolveQwen3AsrLanguageOption(
        sourceChoice: AiSourceLanguage,
        customSourceLangCode: String?
    ): String = when (sourceChoice) {
        AiSourceLanguage.AUTO -> ""
        AiSourceLanguage.ENGLISH -> "English"
        AiSourceLanguage.TURKISH -> "Turkish"
        AiSourceLanguage.CUSTOM -> customSourceLangCode?.trim()?.takeIf { it.isNotEmpty() }?.let {
            languageEnglishName(it)
        }.orEmpty()
    }

    fun resolveQwen3AsrLanguageOption(langCode: String?): String =
        langCode?.trim()?.takeIf { it.isNotEmpty() }?.let { languageEnglishName(it) }.orEmpty()

    /**
     * Extracts a normalized ISO language code from Qwen3-ASR's `OfflineRecognizerResult.lang`
     * or raw `language <Name><asr_text>...` prefix (with script fallback for East Asian/MENA text).
     */
    fun extractQwen3DetectedLangCode(rawLangOrText: String?, rawText: String? = null): String? {
        fun mapName(name: String): String? {
            val l = name.trim().lowercase(Locale.US)
            return when {
                l == "ja" || l.contains("japanese") -> "ja"
                l == "ko" || l.contains("korean") -> "ko"
                l == "yue" || l.contains("cantonese") -> "yue"
                l == "zh" || l.contains("chinese") || l.contains("mandarin") -> "zh"
                l == "ar" || l.contains("arabic") -> "ar"
                l == "fa" || l.contains("persian") || l.contains("farsi") -> "fa"
                l == "hi" || l.contains("hindi") -> "hi"
                l == "id" || l.contains("indonesian") -> "id"
                l == "ms" || l.contains("malay") -> "ms"
                l == "vi" || l.contains("vietnamese") -> "vi"
                l == "th" || l.contains("thai") -> "th"
                l == "tr" || l.contains("turkish") -> "tr"
                l == "en" || l.contains("english") -> "en"
                l == "de" || l.contains("german") -> "de"
                l == "fr" || l.contains("french") -> "fr"
                l == "es" || l.contains("spanish") -> "es"
                l == "it" || l.contains("italian") -> "it"
                l == "pt" || l.contains("portuguese") -> "pt"
                l == "ru" || l.contains("russian") -> "ru"
                l == "nl" || l.contains("dutch") -> "nl"
                l == "pl" || l.contains("polish") -> "pl"
                l == "uk" || l.contains("ukrainian") -> "uk"
                else -> null
            }
        }

        val candidates = listOfNotNull(rawLangOrText, rawText)
        for (c in candidates) {
            if (c.isBlank()) continue
            val match = QWEN_ASR_PREFIX_REGEX.find(c.trim())
            if (match != null) {
                val mapped = match.groupValues.getOrNull(1)?.let(::mapName)
                if (mapped != null) return mapped
            }
            mapName(c)?.let { return it }
        }
        // Script fallback when sherpa-onnx strips the language prefix before returning text
        val textToCheck = rawText ?: rawLangOrText.orEmpty()
        var hasHiraganaKatakana = false
        var hasHangul = false
        var hasHan = false
        var hasArabic = false
        var hasDevanagari = false
        var hasThai = false
        for (ch in textToCheck) {
            val cp = ch.code
            when (cp) {
                in 0x3040..0x30FF -> hasHiraganaKatakana = true
                in 0xAC00..0xD7AF -> hasHangul = true
                in 0x4E00..0x9FFF -> hasHan = true
                in 0x0600..0x06FF -> hasArabic = true
                in 0x0900..0x097F -> hasDevanagari = true
                in 0x0E00..0x0E7F -> hasThai = true
            }
        }
        return when {
            hasHiraganaKatakana -> "ja"
            hasHangul -> "ko"
            hasHan -> "zh"
            hasArabic -> "ar"
            hasDevanagari -> "hi"
            hasThai -> "th"
            else -> null
        }
    }

    fun isQwen3SpecialistLang(code: String?): Boolean =
        code != null && code.lowercase(Locale.US) in setOf(
            "ja", "ko", "zh", "yue", "ar", "fa", "hi", "id", "ms", "vi", "th"
        )

    /**
     * Cleans raw ASR output from Balbal-v2-Manas, Moondream Parakeet Ultra, or Qwen3-ASR-0.6B
     * (strips Qwen3 `language X<asr_text>` prefixes, stray tags, restores natural casing if ALL CAPS,
     * and filters silence/noise sentinels).
     */
    fun cleanAsrTranscript(rawText: String): String? {
        val stripped = rawText
            .replace(QWEN_ASR_PREFIX_REGEX, "")
            .replace(SENSEVOICE_TAG_REGEX, " ")
            .replace(WHITESPACE_COLLAPSE_REGEX, " ")
            .trim()
        if (stripped.isEmpty() || isSilenceOrNoise(stripped)) return null
        return normalizeAllCapsIfNeeded(stripped)
    }

    /**
     * Normalizes `sherpa-onnx` SenseVoice `OfflineRecognizerResult.lang` (e.g. `"<|ja|>"` -> `"ja"`).
     */
    fun extractSenseVoiceLangCode(rawLangTag: String?): String? {
        if (rawLangTag.isNullOrBlank()) return null
        val code = rawLangTag
            .replace("<|", "")
            .replace("|>", "")
            .trim()
            .lowercase(Locale.US)
        return when (code) {
            "ja", "ko", "zh", "yue", "en" -> code
            else -> null
        }
    }

    fun isSenseVoiceAsianLang(code: String?): Boolean =
        code != null && code.lowercase(Locale.US) in SENSEVOICE_ASIAN_CODES

    /**
     * Computes a language confidence score for Turkish text (used by `AUTO` mode to compare
     * Moonshine TR vs. Parakeet TDT v3 probe transcripts).
     */
    fun scoreTurkishText(text: String): Double {
        val clean = text.trim()
        if (clean.isEmpty()) return 0.0
        val tokens = clean.lowercase(Locale("tr", "TR"))
            .replace(COMPARE_TOKEN_CLEAN_REGEX, " ")
            .split(WHITESPACE_COLLAPSE_REGEX)
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return 0.0

        val stopHits = tokens.count { it in TURKISH_STOPWORDS }
        val trDiacritics = clean.count { it in "ğĞşŞıİçÇöÖüÜ" }
        val uniqueTrDiacritics = clean.count { it in "ğĞşŞıİ" }
        val stopRatio = stopHits.toDouble() / tokens.size.toDouble()
        val diacriticRatio = trDiacritics.toDouble() / clean.length.coerceAtLeast(1).toDouble()
        return stopRatio * 3.0 + diacriticRatio * 4.5 + (uniqueTrDiacritics.coerceAtMost(6) * 0.14)
    }

    /**
     * Computes a language confidence score for English text (used both in `AUTO` engine selection
     * and to distinguish English vs. non-English European languages from Parakeet TDT v3).
     */
    fun scoreEnglishText(text: String): Double {
        val clean = text.trim()
        if (clean.isEmpty()) return 0.0
        val tokens = clean.lowercase(Locale.US)
            .replace(COMPARE_TOKEN_CLEAN_REGEX, " ")
            .split(WHITESPACE_COLLAPSE_REGEX)
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return 0.0
        val stopHits = tokens.count { it in ENGLISH_STOPWORDS }
        return (stopHits.toDouble() / tokens.size.toDouble()) * 3.5
    }

    /**
     * Pure heuristic choosing between [AiAsrEngine.BALBAL_MANAS_TR] and [AiAsrEngine.PARAKEET_ULTRA]
     * from a short probe transcript of the same speech clips, returning `(engine, detectedLangCode)`.
     */
    fun chooseAutoAsrBetweenBalbalAndParakeet(
        balbalSample: String,
        parakeetSample: String
    ): Pair<AiAsrEngine, String> {
        val bClean = balbalSample.trim()
        val pClean = parakeetSample.trim()
        if (bClean.isEmpty() && pClean.isEmpty()) return AiAsrEngine.PARAKEET_ULTRA to "en"
        if (pClean.isEmpty()) return AiAsrEngine.BALBAL_MANAS_TR to "tr"
        if (bClean.isEmpty()) {
            val lang = if (looksLikeEnglishText(pClean)) "en" else "eu"
            return AiAsrEngine.PARAKEET_ULTRA to lang
        }

        val trScore = scoreTurkishText(bClean)
        val enScore = scoreEnglishText(pClean)
        val hasStrongUniqueTrChars = bClean.count { it in "ğĞşŞıİ" } >= 2
        val parakeetHasStrongEnglish = enScore >= 0.55

        if (!parakeetHasStrongEnglish && (trScore >= 0.48 || (hasStrongUniqueTrChars && trScore >= 0.28))) {
            return AiAsrEngine.BALBAL_MANAS_TR to "tr"
        }
        if (trScore > enScore + 0.35 && hasStrongUniqueTrChars) {
            return AiAsrEngine.BALBAL_MANAS_TR to "tr"
        }
        val detectedLang = if (looksLikeEnglishText(pClean)) "en" else "eu"
        return AiAsrEngine.PARAKEET_ULTRA to detectedLang
    }

    /**
     * Detects whether a Parakeet TDT v3 transcript is English (`true`) vs. another European
     * language (`false`, e.g., German/French/Spanish/Russian), so Auto Output knows whether to
     * translate into Turkish (`en -> tr`) or into English (`non-en -> en`).
     */
    fun looksLikeEnglishText(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val nonAsciiLetters = clean.count { it.isLetter() && it.code > 127 }
        val totalLetters = clean.count { it.isLetter() }.coerceAtLeast(1)
        if (nonAsciiLetters.toDouble() / totalLetters.toDouble() > 0.08) return false
        return scoreEnglishText(clean) >= 0.35
    }

    /**
     * Multi-letter English function words that do NOT collide with common Japanese/Korean/Chinese
     * romanized syllables ("no", "to", "so", "do", "in", "on", "na", "ni") when a European-only
     * ASR model attempts to decode East Asian speech.
     */
    private val ENGLISH_STRONG_PROBE_WORDS = setOf(
        "the", "and", "you", "that", "this", "with", "have", "from", "they", "what",
        "just", "like", "know", "don't", "i'm", "it's", "about", "here", "there", "right",
        "would", "will", "going", "because", "think", "want", "really", "something",
        "actually", "people", "today", "thank", "please", "sorry", "good", "time",
        "make", "take", "some", "very", "more", "when", "where", "which", "their",
        "could", "should", "been", "were", "into", "your", "our", "out", "not", "but",
        "are", "was", "for", "can", "come", "okay", "yeah", "hello", "everyone", "welcome"
    )

    /**
     * Selects up to [maxClips] speech segments stratified across the ENTIRE video timeline rather
     * than only the first few seconds, preventing a brief 3–5s English intro greeting ("Hey hello!")
     * at the start of a Japanese/Korean/Turkish video from hijacking `AUTO` language detection.
     */
    fun selectStratifiedAutoProbeSegments(
        vadSegments: List<VadSpeechSegment>,
        maxClips: Int = 5
    ): List<VadSpeechSegment> {
        if (vadSegments.isEmpty()) return emptyList()
        val safeMax = maxClips.coerceIn(1, 7)
        val longCandidates = vadSegments.filter { it.durationMs >= 1_200L }
        val pool = if (longCandidates.size >= minOf(3, vadSegments.size)) longCandidates else vadSegments
        if (pool.size <= safeMax) return pool

        // Spread anchors from 12%..88% of speech segments so index 0 (brief intro greeting)
        // never dominates auto language detection on multi-segment videos.
        val pickedIndices = LinkedHashSet<Int>(safeMax)
        val n = pool.size
        for (k in 0 until safeMax) {
            val frac = if (safeMax == 1) 0.5 else 0.12 + (0.76 * k.toDouble() / (safeMax - 1).toDouble())
            var idx = kotlin.math.round(frac * (n - 1)).toInt().coerceIn(0, n - 1)
            while (idx in pickedIndices && idx < n - 1) idx++
            while (idx in pickedIndices && idx > 0) idx--
            pickedIndices.add(idx)
        }
        return pickedIndices.sorted().map { pool[it] }
    }

    /**
     * Checks whether a single Parakeet Ultra probe clip transcript is genuinely high-confidence
     * English speech (requiring >= 4 words, >= 2 distinct non-ambiguous English words, and strong
     * English stopword density), preventing East Asian phoneme hallucinations ("no to so in") or
     * short "hey hello" greetings from short-circuiting `AUTO` probing away from Qwen3-ASR.
     */
    fun isStrongEnglishAutoProbeClip(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val nonAsciiLetters = clean.count { it.isLetter() && it.code > 127 }
        val totalLetters = clean.count { it.isLetter() }.coerceAtLeast(1)
        if (nonAsciiLetters.toDouble() / totalLetters.toDouble() > 0.08) return false

        val tokens = clean.lowercase(Locale.US)
            .replace(COMPARE_TOKEN_CLEAN_REGEX, " ")
            .split(WHITESPACE_COLLAPSE_REGEX)
            .filter { it.isNotEmpty() }
        if (tokens.size < 4) return false

        val distinctStrongHits = tokens.filter { it in ENGLISH_STRONG_PROBE_WORDS }.toSet().size
        if (distinctStrongHits < 2) return false
        return scoreEnglishText(clean) >= 0.55
    }

    /**
     * Requires a strict majority (`> 50%` and `>= 2` clips on multi-clip probes) of stratified
     * probe clips to be high-confidence English before short-circuiting `AUTO_ALL` to Parakeet
     * Ultra without checking Balbal-v2-Manas and Qwen3-ASR.
     */
    fun hasStrongEnglishAutoProbeConsensus(clipTexts: List<String>): Boolean {
        if (clipTexts.isEmpty()) return false
        val strongCount = clipTexts.count { isStrongEnglishAutoProbeClip(it) }
        if (clipTexts.size == 1) {
            val words = clipTexts[0].trim().split(WHITESPACE_COLLAPSE_REGEX).count { it.isNotEmpty() }
            return strongCount == 1 && words >= 6
        }
        return strongCount >= 2 && strongCount * 2 > clipTexts.size
    }

    /**
     * Resolves the winning Asian/MENA specialist language from Qwen3-ASR's per-clip probe results.
     * Any clip containing verified Asian/MENA specialist words wins even when other clips in the
     * video contain English speech (since Qwen3-ASR natively understands both English and Asian/MENA
     * languages, whereas Parakeet Ultra cannot transcribe Asian/MENA scripts at all).
     */
    fun resolveQwen3AutoProbeWinner(
        clipDetectedCodes: List<String?>,
        totalClips: Int
    ): String? {
        if (totalClips <= 0 || clipDetectedCodes.isEmpty()) return null
        val specialistVotes = clipDetectedCodes.filterNotNull().filter { isQwen3SpecialistLang(it) }
        if (specialistVotes.isEmpty()) return null
        return specialistVotes.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            ?: specialistVotes.first()
    }

    data class QwenAutoProbeDecision(
        val targetEngine: AiAsrEngine?,
        val detectedLangCode: String?,
        val hasMixedEnglish: Boolean = false,
        val needsBalbalVerification: Boolean = false
    )

    private val QWEN_EUROPEAN_LANG_CODES = setOf(
        "de", "fr", "es", "it", "pt", "ru", "nl", "pl", "uk", "sv", "da", "fi", "cs", "el", "hu", "ro"
    )

    private fun detectNonLatinSpecialistScriptCode(text: String): String? {
        var jpCount = 0
        var koCount = 0
        var hanCount = 0
        var arCount = 0
        var hiCount = 0
        var thCount = 0
        for (ch in text) {
            when (ch.code) {
                in 0x3040..0x30FF -> jpCount++
                in 0xAC00..0xD7AF -> koCount++
                in 0x4E00..0x9FFF -> hanCount++
                in 0x0600..0x06FF -> arCount++
                in 0x0900..0x097F -> hiCount++
                in 0x0E00..0x0E7F -> thCount++
            }
        }
        return when {
            jpCount >= 2 || (jpCount >= 1 && hanCount >= 1) -> "ja"
            koCount >= 2 -> "ko"
            hanCount >= 2 -> "zh"
            arCount >= 2 -> "ar"
            hiCount >= 2 -> "hi"
            thCount >= 2 -> "th"
            else -> null
        }
    }

    /**
     * Specialist-priority `AUTO_ALL` decision from Qwen3-ASR probe clips `(detectedLangCode, cleanedText)`:
     * 1. **Any** clip containing Asian/MENA specialist words or explicit Qwen3 specialist language tag
     *    (`ja/ko/zh/yue/ar/fa/hi/id/ms/vi/th`) immediately selects [AiAsrEngine.QWEN3_ASR], even if
     *    other clips contain English words (marks [QwenAutoProbeDecision.hasMixedEnglish] so bilingual
     *    videos keep per-utterance auto language instead of forcing a single language option).
     * 2. **Any** clip containing Turkish (`tr` tag or clear Turkish words/diacritics) immediately
     *    selects [AiAsrEngine.BALBAL_MANAS_TR], even if English words are also present.
     * 3. Only when ZERO specialist Asian/MENA or Turkish words exist across all probed clips does
     *    routing proceed to [AiAsrEngine.PARAKEET_ULTRA] (with Balbal verification if Qwen3 returned
     *    ambiguous/untagged Latin speech).
     */
    fun resolveSpecialistAutoRouteFromQwenProbe(
        clipResults: List<Pair<String?, String>>
    ): QwenAutoProbeDecision {
        if (clipResults.isEmpty()) {
            return QwenAutoProbeDecision(
                targetEngine = null,
                detectedLangCode = null,
                needsBalbalVerification = true
            )
        }

        val specialistVotes = mutableListOf<String>()
        var turkishClipHits = 0
        var englishClipHits = 0
        var europeanClipHits = 0
        val combinedTextBuilder = StringBuilder()

        for ((rawCode, rawText) in clipResults) {
            val clean = rawText.trim()
            if (clean.isNotEmpty()) {
                if (combinedTextBuilder.isNotEmpty()) combinedTextBuilder.append(' ')
                combinedTextBuilder.append(clean)
            }
            val normCode = rawCode?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            val scriptCode = detectNonLatinSpecialistScriptCode(clean)

            when {
                scriptCode != null -> specialistVotes.add(scriptCode)
                normCode != null && isQwen3SpecialistLang(normCode) && clean.length >= 2 -> {
                    specialistVotes.add(normCode)
                }
            }

            val trScore = scoreTurkishText(clean)
            val uniqueTrDiacritics = clean.count { it in "ğĞşŞıİ" }
            val isTurkishClip = (normCode == "tr" && clean.length >= 2) ||
                trScore >= 0.45 ||
                (uniqueTrDiacritics >= 2 && trScore >= 0.25)
            if (isTurkishClip) {
                turkishClipHits++
            }

            if (normCode == "en" || isStrongEnglishAutoProbeClip(clean)) {
                englishClipHits++
            } else if (normCode != null && normCode in QWEN_EUROPEAN_LANG_CODES) {
                europeanClipHits++
            }
        }

        // Priority 1: ANY Asian/MENA specialist speech -> Qwen3-ASR (even if English is also spoken)
        if (specialistVotes.isNotEmpty()) {
            val winnerLang = specialistVotes.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
                ?: specialistVotes.first()
            return QwenAutoProbeDecision(
                targetEngine = AiAsrEngine.QWEN3_ASR,
                detectedLangCode = winnerLang,
                hasMixedEnglish = englishClipHits > 0
            )
        }

        // Priority 2: ANY Turkish speech -> Balbal-v2-Manas (even if English is also spoken)
        if (turkishClipHits > 0) {
            return QwenAutoProbeDecision(
                targetEngine = AiAsrEngine.BALBAL_MANAS_TR,
                detectedLangCode = "tr",
                hasMixedEnglish = englishClipHits > 0
            )
        }

        // Priority 3: Pure English or confirmed European -> Parakeet Ultra
        val combined = combinedTextBuilder.toString()
        val confirmedPureEnglish = englishClipHits >= 2 ||
            (englishClipHits >= 1 && europeanClipHits == 0 && looksLikeEnglishText(combined))
        if (confirmedPureEnglish) {
            return QwenAutoProbeDecision(
                targetEngine = AiAsrEngine.PARAKEET_ULTRA,
                detectedLangCode = "en",
                needsBalbalVerification = false
            )
        }
        if (europeanClipHits > 0) {
            return QwenAutoProbeDecision(
                targetEngine = AiAsrEngine.PARAKEET_ULTRA,
                detectedLangCode = "eu",
                needsBalbalVerification = false
            )
        }

        // Ambiguous/untagged Latin speech: verify with Balbal before falling back to Parakeet
        return QwenAutoProbeDecision(
            targetEngine = AiAsrEngine.PARAKEET_ULTRA,
            detectedLangCode = if (looksLikeEnglishText(combined)) "en" else "eu",
            needsBalbalVerification = true
        )
    }

    /**
     * Builds the COMPLETE, ultra-short, editable raw system prompt sent verbatim to Gemma 4 E2B
     * for text-only subtitle translation (Thinking mode is enforced OFF via LiteRT-LM API).
     */
    fun buildFullEditableTranslationSystemPrompt(
        sourceChoice: AiSourceLanguage,
        customSourceLangCode: String?,
        targetChoice: AiTranslationTarget,
        customTargetLangCode: String?,
        translationStyle: AiTranslationStyle = AiTranslationStyle.NATURAL_DAILY
    ): String {
        val targetLangCode = resolveTargetLanguageCode(
            sourceChoice = sourceChoice,
            customSourceLangCode = customSourceLangCode,
            targetChoice = targetChoice,
            customTargetLangCode = customTargetLangCode
        )
        return buildGemmaSystemInstruction(
            sourceChoice = sourceChoice,
            customSourceLangCode = customSourceLangCode,
            targetLangCode = targetLangCode,
            translationStyle = translationStyle,
            customStylePrompt = null
        )
    }

    /**
     * Builds the ultra-short, editable 3-line instruction template for **Hy-MT3-1.8B** (`LiteRT-LM`)
     * following Tencent's official `[Background Information]` + `[Source Text]` translation format.
     */
    fun buildGemmaSystemInstruction(
        sourceChoice: AiSourceLanguage,
        customSourceLangCode: String?,
        targetLangCode: String?,
        translationStyle: AiTranslationStyle = AiTranslationStyle.NATURAL_DAILY,
        customStylePrompt: String? = null,
        resolvedConcreteTargetCode: String? = null
    ): String {
        val effectiveTarget = resolvedConcreteTargetCode?.trim()?.takeIf { it.isNotEmpty() } ?: targetLangCode
        val trimmedCustom = customStylePrompt?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmedCustom != null && (
                trimmedCustom.contains("[Source Text]", ignoreCase = true) ||
                trimmedCustom.contains("Translate", ignoreCase = true) ||
                trimmedCustom.length > 140
            )
        ) {
            return if (
                effectiveTarget != null &&
                effectiveTarget != AUTO_TARGET_EN_TO_TR_ELSE_EN &&
                trimmedCustom.contains(AUTO_TARGET_CLAUSE)
            ) {
                trimmedCustom.replace(AUTO_TARGET_CLAUSE, "into ${languageEnglishName(effectiveTarget)}")
            } else {
                trimmedCustom
            }
        }

        val styleRule = trimmedCustom ?: stylePromptDirective(translationStyle)
        val firstLine = when (effectiveTarget) {
            null ->
                "Keep [Source Text] in its original language, using [Background Information] only for context."
            AUTO_TARGET_EN_TO_TR_ELSE_EN ->
                "Translate [Source Text] $AUTO_TARGET_CLAUSE using [Background Information] only for context and pronouns."
            else ->
                "Translate [Source Text] into ${languageEnglishName(effectiveTarget)} using [Background Information] only for context and pronouns."
        }
        val lastLine = if (effectiveTarget == null) {
            "Output only the subtitle text without any explanation."
        } else {
            "Output only the translated result without any explanation."
        }

        return buildString {
            appendLine(firstLine)
            append("Style: ").appendLine(styleRule)
            append(lastLine)
        }
    }

    /**
     * Builds Tencent Hy-MT3-1.8B's official single-message user prompt (Hy-MT3 has NO system role!):
     * - With 1–2 prior lines (`previousLines`): uses Tencent's fine-tuned `[Background Information]`
     *   + `[Source Text]` structure so pronouns (`o / bunu / gitti`) stay coherent without leaking.
     * - With empty `previousLines` (line 1 or isolated leak retry): uses Tencent's clean direct
     *   translation instruction + source line.
     */
    fun buildHyMt3UserPrompt(
        instructionText: String,
        targetText: String,
        previousLines: List<String> = emptyList()
    ): String {
        val cleanTarget = targetText.replace('\n', ' ').replace(WHITESPACE_COLLAPSE_REGEX, " ").trim()
        val cleanBg = previousLines
            .takeLast(SLIDING_CONTEXT_LINES)
            .map { it.replace('\n', ' ').replace(WHITESPACE_COLLAPSE_REGEX, " ").trim() }
            .filter { it.isNotEmpty() }
        val cleanInstr = instructionText.trim()

        return if (cleanBg.isNotEmpty()) {
            buildString {
                appendLine("[Background Information]")
                for (line in cleanBg) {
                    appendLine(line)
                }
                appendLine()
                appendLine(cleanInstr)
                appendLine()
                appendLine("[Source Text]")
                append(cleanTarget)
            }
        } else {
            buildString {
                appendLine(cleanInstr)
                appendLine()
                appendLine("[Source Text]")
                append(cleanTarget)
            }
        }
    }

    /**
     * Legacy convenience wrapper kept for tests; builds Hy-MT3's `[Background Information]` / `[Source Text]` block.
     */
    fun buildGemmaTranslationUserPrompt(
        targetText: String,
        previousLine: String? = null,
        nextLine: String? = null
    ): String {
        val bg = listOfNotNull(previousLine?.takeIf { it.isNotBlank() })
        return buildHyMt3UserPrompt(
            instructionText = "Translate [Source Text] using [Background Information] only for context and pronouns. Output only the translated result without any explanation.",
            targetText = targetText,
            previousLines = bg
        )
    }

    /**
     * One planned Hy-MT3-1.8B execution batch.
     *
     * When [contextAnchorIndex] is non-null, [RemoteAiSubtitleService] prepends that immediately
     * preceding cue inside Tencent's official `|||` Delimiters prompt (zero `[Background Information]`
     * header) and drops translated index `0`, preserving cross-batch pronoun & clause continuity
     * with zero prompt-leak risk.
     */
    data class HyMt3PlannedBatch(
        val targetIndices: List<Int>,
        val contextAnchorIndex: Int? = null
    )

    private const val HY_MT3_DELIMITER_TOKENS = 2

    /**
     * Estimates Hy-MT3-1.8B (Hunyuan 120k BPE) token count across Latin, extended Latin (Turkish/EU),
     * Cyrillic/Greek/Arabic/Indic/Thai, and CJK/Kana/Hangul scripts so multi-cue batches stay
     * strictly inside LiteRT-LM's fast `prefill_128` signature for every language.
     */
    fun estimateHyMt3Tokens(text: String): Int {
        val clean = text.replace(WHITESPACE_COLLAPSE_REGEX, " ").trim()
        if (clean.isEmpty()) return 0
        var weight = 0.0
        for (ch in clean) {
            val code = ch.code
            weight += when {
                code < 0x0080 -> 0.215
                code in 0x0080..0x024F -> 0.38
                code in 0x0370..0x1FFF -> 0.50
                code >= 0x2E80 -> 0.75
                else -> 0.42
            }
        }
        return ceil(weight).toInt().coerceAtLeast(1)
    }

    /**
     * Computes a Latin-equivalent source length for leak/expansion sanity checks so dense CJK/Kana
     * inputs (where 10 chars naturally expand into 35–45 Latin/Turkish chars) never false-positive.
     */
    internal fun effectiveHyMt3SourceLength(text: String): Int {
        val clean = text.trim()
        if (clean.isEmpty()) return 0
        var units = 0.0
        for (ch in clean) {
            val code = ch.code
            units += when {
                code >= 0x2E80 -> 3.0
                code in 0x0370..0x1FFF -> 1.4
                else -> 1.0
            }
        }
        return ceil(units).toInt().coerceAtLeast(clean.length)
    }

    internal fun estimateHyMt3BatchTemplateOverheadTokens(
        styleLabel: String?,
        effectiveCustomPrompt: String?
    ): Int {
        // Chat template wrapper (~6 tokens) + official Delimiters boilerplate (~44 tokens)
        if (effectiveCustomPrompt != null) {
            val styleExtra = if (styleLabel != null) 10 + estimateHyMt3Tokens(styleLabel) else 0
            return 58 + estimateHyMt3Tokens(effectiveCustomPrompt) + styleExtra
        }
        if (styleLabel != null) {
            return 50 + 10 + estimateHyMt3Tokens(styleLabel)
        }
        return 50
    }

    internal fun estimateHyMt3BatchPayloadTokens(lines: List<String>): Int {
        if (lines.isEmpty()) return 0
        var total = 0
        for (idx in lines.indices) {
            if (idx > 0) total += HY_MT3_DELIMITER_TOKENS
            total += estimateHyMt3Tokens(lines[idx])
        }
        return total
    }

    /**
     * Returns `true` when [nextText] grammatically continues [prevText] across a batch boundary
     * (missing terminal punctuation, trailing ellipsis, or lowercase continuation start).
     */
    internal fun isMidSentenceContinuation(prevText: String, nextText: String): Boolean {
        val prev = prevText.trim()
        val next = nextText.trim()
        if (prev.isEmpty() || next.isEmpty()) return false
        val prevStripped = prev.trimEnd('"', '\'', '”', '’', ')', ']', '»', '」', '』')
        if (prevStripped.isEmpty()) return false
        val lastChar = prevStripped.last()
        val hasTerminal = lastChar == '.' || lastChar == '?' || lastChar == '!' ||
            lastChar == '…' || lastChar == '。' || lastChar == '？' || lastChar == '！'
        if (!hasTerminal) return true
        if (prevStripped.endsWith("...") || lastChar == '…') return true
        val firstLetter = next.firstOrNull { it.isLetter() }
        return firstLetter != null && firstLetter.isLowerCase()
    }

    /**
     * Groups consecutive ASR utterances into high-throughput batches (1–4 cues, <= [maxBatchChars]
     * chars, <= [maxSourceTokens] script-aware tokens, <= [maxGapMs] silence gap) tuned for
     * `Hy-MT3-1.8B_int8.litertlm`:
     * - Keeps prompt length inside LiteRT-LM's fast `prefill_128` bucket (~90–122 tokens), cutting
     *   conversation setup & prefill overhead by ~3x–4x while preserving natural cross-line dialogue
     *   context for pronouns without background-leak retries.
     * - Automatically isolates any utterance that already contains `|||` into a solo batch.
     */
    fun planHyMt3TranslationBatches(
        utterances: List<TimedUtterance>,
        maxUtterancesPerBatch: Int = HY_MT3_MAX_BATCH_UTTERANCES,
        maxBatchChars: Int = HY_MT3_MAX_BATCH_CHARS,
        maxGapMs: Long = HY_MT3_MAX_BATCH_GAP_MS,
        maxSourceTokens: Int = Int.MAX_VALUE
    ): List<List<Int>> {
        if (utterances.isEmpty()) return emptyList()
        val maxItems = maxUtterancesPerBatch.coerceAtLeast(1)
        val batches = ArrayList<List<Int>>((utterances.size + maxItems - 1) / maxItems)
        var current = ArrayList<Int>(maxItems)
        var currentChars = 0
        var currentTokens = 0

        for (i in utterances.indices) {
            val u = utterances[i]
            val cleanText = u.originalText.trim()
            val cleanLen = cleanText.length
            val lineTokens = estimateHyMt3Tokens(cleanText)
            val hasDelimiter = u.originalText.contains("|||")
            if (hasDelimiter) {
                if (current.isNotEmpty()) {
                    batches.add(current)
                    current = ArrayList(maxItems)
                    currentChars = 0
                    currentTokens = 0
                }
                batches.add(listOf(i))
                continue
            }

            if (current.isNotEmpty()) {
                val prev = utterances[current.last()]
                val gapMs = (u.startMs - prev.endMs).coerceAtLeast(0L)
                val projectedChars = currentChars + HY_MT3_BATCH_DELIMITER.length + cleanLen
                val projectedTokens = currentTokens + HY_MT3_DELIMITER_TOKENS + lineTokens
                if (current.size >= maxItems ||
                    projectedChars > maxBatchChars ||
                    projectedTokens > maxSourceTokens ||
                    gapMs > maxGapMs
                ) {
                    batches.add(current)
                    current = ArrayList(maxItems)
                    currentChars = 0
                    currentTokens = 0
                }
            }

            current.add(i)
            if (current.size == 1) {
                currentChars = cleanLen
                currentTokens = lineTokens
            } else {
                currentChars += HY_MT3_BATCH_DELIMITER.length + cleanLen
                currentTokens += HY_MT3_DELIMITER_TOKENS + lineTokens
            }
        }
        if (current.isNotEmpty()) {
            batches.add(current)
        }
        return batches
    }

    /**
     * Computes a tight `maxOutputToken` ceiling for Hy-MT3-1.8B based on input character length and
     * batch size, giving verbose target languages (Turkish, German, Arabic) ample room while
     * preventing runaway decoding loops.
     */
    fun computeHyMt3MaxOutputTokens(sourceTextChars: Int, lineCount: Int): Int {
        val safeChars = sourceTextChars.coerceAtLeast(1)
        val safeLines = lineCount.coerceAtLeast(1)
        return if (safeLines > 1) {
            ((safeChars * 0.95).toInt() + safeLines * 36 + 48).coerceIn(140, 512)
        } else {
            ((safeChars * 1.15).toInt() + 56).coerceIn(96, 220)
        }
    }

    /**
     * Returns the exact English style instruction corresponding to [style] shown in the editable
     * custom prompt box when the user picks a style preset (`NATURAL_DAILY` -> empty string).
     */
    fun presetPromptForStyle(style: AiTranslationStyle): String = when (style) {
        AiTranslationStyle.NATURAL_DAILY -> ""
        AiTranslationStyle.FORMAL -> "Formal, polite, and clear subtitles"
        AiTranslationStyle.STREET_SLANG -> "Uncensored colloquial movie subtitles; never soften profanity"
    }

    /**
     * Resolves `(effectiveStyleLabel, effectiveCustomPrompt)` so selecting a preset chip (which
     * populates the editable box with [presetPromptForStyle]) uses Hy-MT3's compact official Style
     * template without double-injecting or bloating into `[Translation Tasks]`.
     */
    internal fun resolveEffectiveStyleAndCustomPrompt(
        style: AiTranslationStyle,
        customUserPrompt: String?
    ): Pair<String?, String?> {
        val cleanCustom = customUserPrompt
            ?.replace('\r', ' ')
            ?.replace('\n', ' ')
            ?.replace(WHITESPACE_COLLAPSE_REGEX, " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val formalPreset = presetPromptForStyle(AiTranslationStyle.FORMAL)
        val slangPreset = presetPromptForStyle(AiTranslationStyle.STREET_SLANG)
        if (cleanCustom == null) {
            return hyMt3OfficialStyleLabel(style) to null
        }
        if (cleanCustom.equals(formalPreset, ignoreCase = true)) {
            return formalPreset to null
        }
        if (cleanCustom.equals(slangPreset, ignoreCase = true)) {
            return slangPreset to null
        }
        val styleLabel = hyMt3OfficialStyleLabel(style)
        if (styleLabel != null && cleanCustom.contains(styleLabel, ignoreCase = true)) {
            return null to cleanCustom
        }
        return styleLabel to cleanCustom
    }

    /**
     * Plans Hy-MT3-1.8B translation batches sized specifically for the active [style],
     * [customUserPrompt], and utterance script density so prompts stay inside LiteRT-LM's fast
     * `prefill_128` bucket instead of spilling into the ~8x-slower `prefill_1024` signature.
     */
    fun planHyMt3TranslationBatchesForPrompt(
        utterances: List<TimedUtterance>,
        style: AiTranslationStyle = AiTranslationStyle.NATURAL_DAILY,
        customUserPrompt: String? = null
    ): List<List<Int>> {
        val (styleLabel, effectiveCustom) = resolveEffectiveStyleAndCustomPrompt(style, customUserPrompt)
        val templateOverhead = estimateHyMt3BatchTemplateOverheadTokens(styleLabel, effectiveCustom)
        val maxSourceTokens = (HY_MT3_PREFILL_128_SAFE_TOKENS - templateOverhead).coerceAtLeast(18)

        if (effectiveCustom == null) {
            return planHyMt3TranslationBatches(
                utterances = utterances,
                maxUtterancesPerBatch = HY_MT3_MAX_BATCH_UTTERANCES,
                maxBatchChars = HY_MT3_MAX_BATCH_CHARS,
                maxGapMs = HY_MT3_MAX_BATCH_GAP_MS,
                maxSourceTokens = maxSourceTokens
            )
        }
        val customLen = effectiveCustom.length
        return if (customLen > 100 || maxSourceTokens < 24) {
            // Long custom prompts (~31+ tokens) + [Translation Tasks] template (~65 tokens) leave
            // <24 tokens in prefill_128: solo batches drop the delimiter clause (-25 tokens) and
            // eliminate multi-line delimiter parse failures completely.
            planHyMt3TranslationBatches(
                utterances = utterances,
                maxUtterancesPerBatch = 1,
                maxBatchChars = 160
            )
        } else {
            // Short custom prompt: compact 2-cue batches stay inside prefill_128 and surface the
            // first translated cues immediately instead of stalling at 1%.
            planHyMt3TranslationBatches(
                utterances = utterances,
                maxUtterancesPerBatch = 2,
                maxBatchChars = (145 - customLen).coerceIn(70, 140),
                maxSourceTokens = maxSourceTokens
            )
        }
    }

    /**
     * Plans [HyMt3PlannedBatch]es with selective 1-cue overlap context anchoring:
     * - Never emits `[Background Information]` prompts (zero meta-header leak surface).
     * - Attaches `contextAnchorIndex = firstIdx - 1` ONLY when context is actually needed (solo
     *   trailing batch OR mid-sentence boundary continuation), silence gap <= 3.8 s, no literal
     *   `|||`, no custom `[Translation Tasks]` prompt, AND total prompt tokens with the anchor
     *   still fit strictly inside `prefill_128` (`<= 122` tokens).
     */
    fun planHyMt3ExecutionBatches(
        utterances: List<TimedUtterance>,
        style: AiTranslationStyle = AiTranslationStyle.NATURAL_DAILY,
        customUserPrompt: String? = null
    ): List<HyMt3PlannedBatch> {
        val rawBatches = planHyMt3TranslationBatchesForPrompt(utterances, style, customUserPrompt)
        if (rawBatches.isEmpty()) return emptyList()

        val (styleLabel, effectiveCustom) = resolveEffectiveStyleAndCustomPrompt(style, customUserPrompt)
        val templateOverhead = estimateHyMt3BatchTemplateOverheadTokens(styleLabel, effectiveCustom)

        return rawBatches.map { targetIndices ->
            var anchorIdx: Int? = null
            val firstIdx = targetIndices.firstOrNull() ?: -1
            if (effectiveCustom == null &&
                firstIdx > 0 &&
                targetIndices.size <= HY_MT3_MAX_BATCH_UTTERANCES &&
                targetIndices.none { utterances[it].originalText.contains("|||") }
            ) {
                val prevUtt = utterances[firstIdx - 1]
                val firstUtt = utterances[firstIdx]
                val prevText = prevUtt.originalText.trim()
                val firstText = firstUtt.originalText.trim()
                val gapMs = (firstUtt.startMs - prevUtt.endMs).coerceAtLeast(0L)
                val needsAnchor = targetIndices.size == 1 || isMidSentenceContinuation(prevText, firstText)
                if (needsAnchor &&
                    !prevText.contains("|||") &&
                    prevText.length in 2..HY_MT3_CONTEXT_ANCHOR_MAX_CHARS &&
                    gapMs <= HY_MT3_CONTEXT_ANCHOR_MAX_GAP_MS
                ) {
                    val combinedLines = ArrayList<String>(targetIndices.size + 1)
                    combinedLines.add(prevText)
                    for (idx in targetIndices) {
                        combinedLines.add(utterances[idx].originalText.trim())
                    }
                    val totalTokens = templateOverhead + estimateHyMt3BatchPayloadTokens(combinedLines)
                    if (totalTokens <= HY_MT3_PREFILL_128_SAFE_TOKENS) {
                        anchorIdx = firstIdx - 1
                    }
                }
            }
            HyMt3PlannedBatch(targetIndices = targetIndices, contextAnchorIndex = anchorIdx)
        }
    }

    private fun hyMt3OfficialStyleLabel(style: AiTranslationStyle): String? =
        presetPromptForStyle(style).takeIf { it.isNotEmpty() }

    private fun isChineseToEnglish(detectedSourceLangCode: String?, targetLangCode: String): Boolean {
        val src = detectedSourceLangCode?.trim()?.lowercase(Locale.US)
        return (src == "zh" || src == "yue") && targetLangCode.trim().equals("en", ignoreCase = true)
    }

    /**
     * Builds Tencent's EXACT fine-tuned single-utterance user prompt for `Hy-MT3-1.8B` (which has
     * NO default system prompt per `tencent/Hy-MT3-1.8B` & `litert-community/Hy-MT3-1.8B`):
     * - Non-empty custom [customUserPrompt] -> Official **Personalization** (`[Source Text]` + `[Translation Tasks]`)
     * - Non-default [style] (`FORMAL`/`STREET_SLANG`) -> Official **Style** (`[{target_style}]`)
     * - Non-null [previousLineForContext] (legacy/test path; runtime Stage 3 passes `null` and
     *   uses official Delimiters overlap anchors instead) -> Official **Structured Data 2**
     * - Default -> Official **Default Translation** (Chinese prompt for `zh -> en`, English for all others)
     */
    fun buildHyMt3OfficialSinglePrompt(
        targetLangCode: String,
        sourceText: String,
        style: AiTranslationStyle = AiTranslationStyle.NATURAL_DAILY,
        customUserPrompt: String? = null,
        detectedSourceLangCode: String? = null,
        previousLineForContext: String? = null
    ): String {
        val targetName = languageEnglishName(targetLangCode)
        val cleanSource = sourceText.replace('\n', ' ').replace(WHITESPACE_COLLAPSE_REGEX, " ").trim()
        val (styleLabel, cleanCustom) = resolveEffectiveStyleAndCustomPrompt(style, customUserPrompt)
        val cleanPrev = previousLineForContext
            ?.replace('\n', ' ')
            ?.replace(WHITESPACE_COLLAPSE_REGEX, " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        if (cleanCustom != null) {
            return buildString {
                appendLine("[Source Text]")
                appendLine(cleanSource)
                appendLine()
                appendLine("[Translation Tasks]")
                var step = 1
                if (styleLabel != null) {
                    append(step++).append(". Keep the translation style strictly conforming to [")
                        .append(styleLabel).appendLine("].")
                }
                append(step++).append(". ").appendLine(cleanCustom)
                append(step).append(". Translate the [Source Text] into ").append(targetName)
                    .append(". Output only the translated result without any additional explanation.")
            }
        }

        if (styleLabel != null) {
            return buildString {
                append("Please translate the following text into ").append(targetName)
                    .append(". Note that the translation style must strictly conform to [")
                    .append(styleLabel).appendLine("]:")
                appendLine()
                append(cleanSource)
            }
        }

        if (cleanPrev != null) {
            return buildString {
                appendLine("[Background Information]")
                appendLine(cleanPrev)
                appendLine()
                append("Please translate the following text into ").append(targetName)
                    .appendLine(", taking the provided background information into consideration. Output only the translated result without any additional explanation.")
                appendLine()
                appendLine("[Source Text]")
                append(cleanSource)
            }
        }

        if (isChineseToEnglish(detectedSourceLangCode, targetLangCode)) {
            return "将以下文本翻译为英语，注意只需要输出翻译后的结果，不要额外解释：\n\n$cleanSource"
        }

        return "Translate the following text into $targetName. Note that you should only output the translated result without any additional explanation:\n\n$cleanSource"
    }

    /**
     * Builds Tencent's official **Delimiters** prompt (Template 5 on `tencent/Hy-MT3-1.8B`) to
     * translate 2–4 consecutive subtitle cues in a single `prefill_128` GPU pass with full
     * cross-line dialogue context. Automatically delegates to [buildHyMt3OfficialSinglePrompt] when
     * [sourceLines] has only 1 line.
     */
    fun buildHyMt3OfficialBatchPrompt(
        targetLangCode: String,
        sourceLines: List<String>,
        style: AiTranslationStyle = AiTranslationStyle.NATURAL_DAILY,
        customUserPrompt: String? = null,
        detectedSourceLangCode: String? = null
    ): String {
        val cleanedLines = sourceLines.map {
            it.replace('\n', ' ').replace(WHITESPACE_COLLAPSE_REGEX, " ").trim()
        }
        if (cleanedLines.size <= 1) {
            return buildHyMt3OfficialSinglePrompt(
                targetLangCode = targetLangCode,
                sourceText = cleanedLines.firstOrNull().orEmpty(),
                style = style,
                customUserPrompt = customUserPrompt,
                detectedSourceLangCode = detectedSourceLangCode
            )
        }

        val targetName = languageEnglishName(targetLangCode)
        val joined = cleanedLines.joinToString(HY_MT3_BATCH_DELIMITER)
        val (styleLabel, cleanCustom) = resolveEffectiveStyleAndCustomPrompt(style, customUserPrompt)

        if (cleanCustom != null) {
            return buildString {
                appendLine("[Source Text]")
                appendLine(joined)
                appendLine()
                appendLine("[Translation Tasks]")
                var step = 1
                if (styleLabel != null) {
                    append(step++).append(". Keep the translation style strictly conforming to [")
                        .append(styleLabel).appendLine("].")
                }
                append(step++).append(". ").appendLine(cleanCustom)
                append(step++).appendLine(". Retain the exact same number of ||| delimiters in the translation. Strictly do not omit, escape, or translate these symbols.")
                append(step).append(". Translate the [Source Text] into ").append(targetName)
                    .append(". Output only the translated result without any additional explanation.")
            }
        }

        if (styleLabel != null) {
            return buildString {
                append("Please accurately translate the following text into ").append(targetName)
                    .append(". Note that the translation style must strictly conform to [")
                    .append(styleLabel).appendLine("].")
                appendLine("You must retain the exact same number of delimiters in the translation. Strictly do not omit, escape, or translate these symbols, and pay close attention to their placement.")
                appendLine()
                append(joined)
            }
        }

        if (isChineseToEnglish(detectedSourceLangCode, targetLangCode)) {
            return buildString {
                appendLine("请将以下文本准确翻译为英语。")
                appendLine("你必须在译文中保留等量的分隔符，绝对不可遗漏、转义或翻译该符号，并注意分隔符的位置。")
                appendLine()
                append(joined)
            }
        }

        return buildString {
            append("Please accurately translate the following text into ").append(targetName).appendLine(".")
            appendLine("You must retain the exact same number of delimiters in the translation. Strictly do not omit, escape, or translate these symbols, and pay close attention to their placement.")
            appendLine()
            append(joined)
        }
    }

    private fun stripHyMt3WrapperArtifacts(rawOutput: String): String =
        rawOutput
            .replace(CHANNEL_THOUGHT_REGEX, "")
            .replace(THOUGHT_BLOCK_REGEX, "")
            .replace(UNCLOSED_THOUGHT_REGEX, "")
            .replace(SPECIAL_TOKEN_ARTIFACT_REGEX, "")
            .replace(CODE_FENCE_REGEX, "")
            .trim()

    private fun containsLeakedMetaOrInstruction(text: String, sourceReference: String = ""): Boolean {
        LEAKED_META_HEADER_REGEX.find(text)?.let { m ->
            if (!sourceReference.contains(m.value, ignoreCase = true)) return true
        }
        LEAKED_INSTRUCTION_REGEX.find(text)?.let { m ->
            if (!sourceReference.contains(m.value, ignoreCase = true)) return true
        }
        return false
    }

    /**
     * Strictly parses a Hy-MT3-1.8B multi-cue `|||` delimited response.
     * Returns the aligned [List] of length [expectedCount] ONLY when every delimiter, segment,
     * multilingual anti-leak guard, and repetition-loop check passes 100%; otherwise returns `null`
     * so [RemoteAiSubtitleService] immediately falls back with zero dropped, misaligned, or leaked cues.
     */
    fun parseHyMt3BatchResponse(
        rawOutput: String,
        expectedCount: Int,
        sourceLines: List<String>,
        activeInstructionText: String? = null
    ): List<String>? {
        if (rawOutput.isBlank() || expectedCount <= 1 || sourceLines.size != expectedCount) return null
        val joinedSource = sourceLines.joinToString(" ")
        var cleaned = stripHyMt3WrapperArtifacts(rawOutput)
        if (cleaned.isEmpty()) return null

        // Reject any prompt/background/instruction echo immediately before splitting
        if (containsLeakedMetaOrInstruction(cleaned, joinedSource)) return null
        cleaned = cleaned.replace(BENIGN_SOURCE_HEADER_LINE_REGEX, "").trim()
        if (cleaned.isEmpty() || INLINE_SOURCE_HEADER_REGEX.containsMatchIn(cleaned)) return null

        val rawParts = cleaned.split(HY_MT3_DELIMITER_SPLIT_REGEX)
        val alignedParts = when {
            rawParts.size == expectedCount -> rawParts
            else -> {
                // Recover safely if the model only emitted a stray leading or trailing `|||`
                val edgeTrimmed = rawParts.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
                if (edgeTrimmed.size == expectedCount) edgeTrimmed else return null
            }
        }

        val result = ArrayList<String>(expectedCount)
        for (i in 0 until expectedCount) {
            val part = sanitizeSubtitleLine(alignedParts[i].replace('\n', ' '))
            if (part.isEmpty() || isSilenceOrNoise(part)) return null
            if (isSuspectedPromptOrContextLeak(
                    translatedText = part,
                    sourceText = sourceLines[i],
                    activeInstructionText = activeInstructionText
                ) || isSuspectedRepetitionLoop(part, sourceLines[i])
            ) {
                return null
            }
            result.add(part)
        }
        return result
    }

    /**
     * Parses Hy-MT3-1.8B's single-line translation output, stripping `<thought>` / special tokens /
     * markdown fences / a single benign leading `[Source Text]` header, and immediately rejecting
     * any leaked `[Background Information]` / `[Arka Plan Bilgileri]` / `[Translation Tasks]` or
     * translated prompt instruction text.
     */
    fun parseGemmaTranslationResponse(rawOutput: String): String? {
        if (rawOutput.isBlank()) return null
        var cleaned = stripHyMt3WrapperArtifacts(rawOutput)
        if (cleaned.isEmpty()) return null

        // Hard-reject any leaked background/task header or prompt instruction before stripping headers
        if (containsLeakedMetaOrInstruction(cleaned)) return null

        // Allow stripping a single benign standalone `[Source Text]` line, but reject inline tags
        cleaned = cleaned
            .replace(BENIGN_SOURCE_HEADER_LINE_REGEX, "")
            .replace(CONTEXT_HEADER_LINE_REGEX, "")
            .trim()
        if (cleaned.isEmpty() || INLINE_SOURCE_HEADER_REGEX.containsMatchIn(cleaned)) return null

        DASH_BLOCK_EXTRACT_REGEX.find(cleaned)?.let { m ->
            val inner = m.groupValues[1].trim()
            if (inner.isNotEmpty()) cleaned = inner
        }
        cleaned = cleaned
            .replace(STANDALONE_DASH_LINE_REGEX, "")
            .replace(STRAY_XML_TAG_REGEX, "")
            .trim()

        var explicitTrg: String? = null
        val keptLines = ArrayList<String>(2)
        for (rawLine in cleaned.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (SRC_PREFIX_REGEX.matches(line)) continue
            val trgMatch = TRG_PREFIX_REGEX.matchEntire(line)
            if (trgMatch != null && explicitTrg == null) {
                explicitTrg = sanitizeSubtitleLine(trgMatch.groupValues[1])
                continue
            }
            keptLines.add(sanitizeSubtitleLine(line))
        }

        val resolved = explicitTrg?.takeIf { it.isNotEmpty() }
            ?: keptLines.joinToString(" ").replace(WHITESPACE_COLLAPSE_REGEX, " ").trim()
        if (resolved.isEmpty() || isSilenceOrNoise(resolved)) return null
        if (containsLeakedMetaOrInstruction(resolved)) return null
        return resolved
    }

    /**
     * Detects greedy decoding repetition loops (e.g. a word repeated >= 5x consecutively, a
     * multi-word phrase repeated >= 3x consecutively, or a 5+ char CJK/no-space chunk repeated
     * >= 4x consecutively when the source utterance does not contain the same repetition).
     */
    fun isSuspectedRepetitionLoop(text: String, sourceText: String = ""): Boolean {
        val clean = text.replace(WHITESPACE_COLLAPSE_REGEX, " ").trim()
        if (clean.length < 18) return false

        val words = normalizeForLeakCheck(clean).split(' ').filter { it.isNotEmpty() }
        val srcNorm = normalizeForLeakCheck(sourceText)
        val srcWords = srcNorm.split(' ').filter { it.isNotEmpty() }
        if (words.size >= 5) {
            var maxRun = 1
            var run = 1
            for (i in 1 until words.size) {
                if (words[i] == words[i - 1]) {
                    run++
                    if (run > maxRun) maxRun = run
                } else {
                    run = 1
                }
            }
            if (maxRun >= 5 && !hasConsecutiveWordRun(srcWords, 4)) {
                return true
            }
        }

        if (words.size >= 6) {
            val maxPhraseWords = min(6, words.size / 3)
            for (n in 2..maxPhraseWords) {
                var i = 0
                while (i + n * 3 <= words.size) {
                    var matches = true
                    for (rep in 1..2) {
                        for (k in 0 until n) {
                            if (words[i + k] != words[i + rep * n + k]) {
                                matches = false
                                break
                            }
                        }
                        if (!matches) break
                    }
                    if (matches) {
                        val phrase = words.subList(i, i + n).joinToString(" ")
                        if (phrase.length >= 8 && !srcNorm.contains("$phrase $phrase")) {
                            return true
                        }
                    }
                    i++
                }
            }
        }

        val compact = clean.replace(" ", "")
        if (words.size <= 2 && compact.length >= 16) {
            val srcCompact = sourceText.replace(" ", "")
            val maxUnit = min(24, compact.length / 4)
            for (unitLen in 4..maxUnit) {
                var idx = 0
                val limit = compact.length - unitLen * 4
                while (idx <= limit) {
                    val unit = compact.substring(idx, idx + unitLen)
                    if (compact.regionMatches(idx + unitLen, unit, 0, unitLen) &&
                        compact.regionMatches(idx + unitLen * 2, unit, 0, unitLen) &&
                        compact.regionMatches(idx + unitLen * 3, unit, 0, unitLen) &&
                        !srcCompact.contains(unit + unit + unit)
                    ) {
                        return true
                    }
                    idx++
                }
            }
        }
        return false
    }

    private fun hasConsecutiveWordRun(words: List<String>, targetRun: Int): Boolean {
        if (words.size < targetRun) return false
        var run = 1
        for (i in 1 until words.size) {
            if (words[i] == words[i - 1]) {
                run++
                if (run >= targetRun) return true
            } else {
                run = 1
            }
        }
        return false
    }

    /**
     * Universal multilingual leak guard catching:
     * - Translated or raw prompt meta-headers (`[Arka Plan Bilgileri]`, `[Background Information]`,
     *   `[Kaynak Metin]`, `[Çeviri Görevleri]`, `【背景信息】`, DE/FR/ES/RU/JA/KO/AR equivalents)
     * - Translated or raw instruction text (`Lütfen metni aşağıdaki arka plan bilgilerini dikkate
     *   alarak Türkçe'ye çevirin`, `only output the translated result`, delimiter instructions)
     * - Language-agnostic structural leaks for all 45 target languages (>= 2 bracketed segments or
     *   a single long >= 28-char bracketed block when source has none; numbered task lists `1. ... 2. ...`)
     * - Echoed active style/custom instruction text or neighbor context lines
     * - CJK-aware abnormal length inflation (including short < 8-char cues!)
     */
    fun isSuspectedPromptOrContextLeak(
        translatedText: String?,
        sourceText: String,
        previousLine: String? = null,
        nextLine: String? = null,
        activeInstructionText: String? = null
    ): Boolean {
        val out = translatedText?.trim() ?: return true
        if (out.isEmpty()) return true

        val lower = out.lowercase(Locale.US)
        if ((lower.contains("[background") || lower.contains("[source text") || lower.contains("do not translate")) &&
            !sourceText.contains(out, ignoreCase = true)
        ) {
            return true
        }
        if (containsLeakedMetaOrInstruction(out, sourceText)) {
            return true
        }

        // Language-agnostic bracketed meta-header / instruction block leak check (all 45 languages)
        val sourceHasBrackets = sourceText.contains('[') || sourceText.contains('【')
        if (!sourceHasBrackets) {
            val bracketMatches = BRACKETED_SEGMENT_REGEX.findAll(out).toList()
            if (bracketMatches.size >= 2) return true
            if (bracketMatches.any { it.value.length >= 30 }) return true
        }

        // Language-agnostic numbered [Translation Tasks] echo (`1. ... 2. ...`)
        if (!NUMBERED_TASK_LINE_REGEX.containsMatchIn(sourceText) &&
            out.contains("1. ") && out.contains("2. ")
        ) {
            return true
        }

        val normOut = normalizeForLeakCheck(out)
        val normSrc = normalizeForLeakCheck(sourceText)

        // Echoed custom prompt or style label
        if (!activeInstructionText.isNullOrBlank()) {
            val normInstr = normalizeForLeakCheck(activeInstructionText)
            if (normInstr.length >= 12 && !normSrc.contains(normInstr) && normOut.contains(normInstr)) {
                return true
            }
        }

        // Echoed neighbor context
        for (ctx in listOfNotNull(previousLine, nextLine)) {
            val normCtx = normalizeForLeakCheck(ctx)
            if (normCtx.length >= 14 && !normSrc.contains(normCtx) && normOut.contains(normCtx)) {
                return true
            }
        }

        // CJK-weighted length inflation check (also guards short < 8 char utterances against full prompt leaks!)
        val effSrcLen = effectiveHyMt3SourceLength(sourceText).coerceAtLeast(1)
        val maxAllowedChars = if (effSrcLen < 8) {
            max(effSrcLen * 6 + 32, 72)
        } else {
            max(effSrcLen * 3 + 35, 115)
        }
        if (out.length > maxAllowedChars) {
            return true
        }
        return false
    }

    /**
     * Detects when Hy-MT3 accidentally leaked `[Background Information]` context or translated
     * prompt instructions into its output (delegates to [isSuspectedPromptOrContextLeak]).
     */
    fun isSuspectedContextLeak(
        translatedText: String?,
        sourceText: String,
        previousLine: String?,
        nextLine: String?
    ): Boolean = isSuspectedPromptOrContextLeak(
        translatedText = translatedText,
        sourceText = sourceText,
        previousLine = previousLine,
        nextLine = nextLine,
        activeInstructionText = null
    )

    private fun normalizeForLeakCheck(text: String): String =
        text.lowercase(Locale.US)
            .replace(COMPARE_TOKEN_CLEAN_REGEX, " ")
            .replace(WHITESPACE_COLLAPSE_REGEX, " ")
            .trim()

    /**
     * Kept for backward compatibility with unit tests; prefers [buildGemmaTranslationUserPrompt].
     */
    fun buildGemmaUtterancePrompt(
        previousContextLines: List<String>,
        isBilingual: Boolean
    ): String {
        val ctx = previousContextLines
            .takeLast(SLIDING_CONTEXT_LINES)
            .map { it.replace('\n', ' ').replace(WHITESPACE_COLLAPSE_REGEX, " ").trim() }
            .filter { it.isNotEmpty() }
        return buildString {
            if (ctx.isNotEmpty()) {
                append("Prior subtitles (context only, do not repeat):\n")
                for (line in ctx) {
                    append("- ").append(line).append('\n')
                }
            }
            if (isBilingual) {
                append("Translate ONLY the current subtitle line. Output translated subtitle only.")
            } else {
                append("Transcribe this audio clip verbatim. Output subtitle text only.")
            }
        }
    }

    /**
     * Parses Gemma 4 E2B's response for one utterance, stripping stray thought tags, markdown
     * fences, or filler formatting, and returning `null` for silence/noise sentinels.
     */
    fun parseGemmaSubtitleResponse(
        rawOutput: String,
        isBilingual: Boolean
    ): GemmaUtteranceResult? {
        if (rawOutput.isBlank()) return null
        val cleaned = rawOutput
            .replace(THOUGHT_BLOCK_REGEX, "")
            .replace(UNCLOSED_THOUGHT_REGEX, "")
            .replace(CODE_FENCE_REGEX, "")
            .trim()
        if (cleaned.isEmpty()) return null
        if (isSilenceOrNoise(cleaned)) return null

        if (!isBilingual) {
            val single = sanitizeSubtitleLine(cleaned)
            if (single.isEmpty() || isSilenceOrNoise(single)) return null
            return GemmaUtteranceResult(originalText = single, translatedText = null)
        }

        var src: String? = null
        var trg: String? = null
        val fallbackLines = ArrayList<String>(2)
        for (rawLine in cleaned.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val srcMatch = SRC_PREFIX_REGEX.matchEntire(line)
            if (srcMatch != null && src == null) {
                src = sanitizeSubtitleLine(srcMatch.groupValues[1])
                continue
            }
            val trgMatch = TRG_PREFIX_REGEX.matchEntire(line)
            if (trgMatch != null && trg == null) {
                trg = sanitizeSubtitleLine(trgMatch.groupValues[1])
                continue
            }
            fallbackLines.add(sanitizeSubtitleLine(line))
        }

        val resolvedTrg = trg?.takeUnless { it.isEmpty() || isSilenceOrNoise(it) }
        val resolvedSrc = src?.takeUnless { it.isEmpty() || isSilenceOrNoise(it) }

        return when {
            resolvedTrg != null -> GemmaUtteranceResult(
                originalText = resolvedSrc ?: resolvedTrg,
                translatedText = resolvedTrg
            )
            resolvedSrc != null -> GemmaUtteranceResult(
                originalText = resolvedSrc,
                translatedText = resolvedSrc
            )
            fallbackLines.size >= 2 -> {
                val fSrc = fallbackLines[0]
                val fTrg = fallbackLines[1]
                if (isSilenceOrNoise(fTrg)) null else GemmaUtteranceResult(originalText = fSrc, translatedText = fTrg)
            }
            fallbackLines.size == 1 -> {
                val only = fallbackLines[0]
                if (only.isEmpty() || isSilenceOrNoise(only)) null
                else GemmaUtteranceResult(originalText = only, translatedText = only)
            }
            else -> null
        }
    }

    private fun isSilenceOrNoise(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        if (trimmed.lowercase(Locale.US) in SILENCE_SENTINELS) return true
        return BRACKET_NOISE_REGEX.matches(trimmed)
    }

    private fun sanitizeSubtitleLine(raw: String): String {
        var s = raw.replace(WHITESPACE_COLLAPSE_REGEX, " ").trim()
        s = s.replace(LEADING_BULLET_REGEX, "").trim()
        if (s.length >= 2 && ((s.startsWith('"') && s.endsWith('"')) || (s.startsWith('“') && s.endsWith('”')))) {
            s = s.substring(1, s.length - 1).trim()
        }
        return s
    }

    /**
     * Converts timed Gemma 4 utterances into clean, non-overlapping, balanced-line [SubtitleCue]s:
     * - Drops consecutive duplicate hallucinations.
     * - Splits overly long multi-sentence utterances (`> 90` chars & `>= 4.6 s`) proportionally on
     *   a clean mid-sentence boundary (`.`, `?`, `!`).
     * - Applies gentle CPS readability tail strictly into available silence (up to `+0.35 s`).
     * - Wraps lines gently at ~42 chars into at most 2 readable lines.
     */
    fun postProcessTimedUtterances(
        utterances: List<TimedUtterance>,
        mediaDurationSec: Double? = null
    ): List<SubtitleCue> {
        val deduped = ArrayList<TimedUtterance>(utterances.size)
        for (u in utterances.sortedBy { it.startMs }) {
            val txt = u.finalText.trim()
            if (txt.isEmpty() || isSilenceOrNoise(txt)) continue
            val prev = deduped.lastOrNull()
            if (prev != null && prev.finalText.equals(txt, ignoreCase = true) && (u.startMs - prev.endMs) < 1_500L) {
                continue
            }
            deduped.add(u)
        }
        if (deduped.isEmpty()) return emptyList()

        val balanced = ArrayList<TimedUtterance>(deduped.size)
        for (u in deduped) {
            balanced.addAll(splitLongMultiSentenceUtterance(u))
        }

        val maxEndSec = mediaDurationSec?.takeIf { it.isFinite() && it > 0.2 }
        val result = ArrayList<SubtitleCue>(balanced.size)
        for (i in balanced.indices) {
            val u = balanced[i]
            val nextStartSec = balanced.getOrNull(i + 1)?.let { it.startMs / 1000.0 }
            var startSec = (u.startMs / 1000.0).coerceAtLeast(0.0)
            var endSec = max(startSec + 0.55, u.endMs / 1000.0)

            // Gentle readability extension capped strictly at +0.18s into genuine silence
            // so cues exit cleanly when speech stops instead of lingering until the next subtitle.
            val desiredReadSec = (u.finalText.length / 22.0).coerceIn(0.55, 1.50)
            val currentDur = endSec - startSec
            if (currentDur < desiredReadSec) {
                val extraWanted = (desiredReadSec - currentDur).coerceAtMost(0.18)
                val maxAllowedEnd = nextStartSec?.let { it - 0.08 } ?: Double.POSITIVE_INFINITY
                if (endSec + 0.06 < maxAllowedEnd) {
                    endSec = min(endSec + extraWanted, maxAllowedEnd)
                }
            }
            if (nextStartSec != null && endSec > nextStartSec - 0.06) {
                endSec = max(startSec + 0.25, nextStartSec - 0.06)
            }
            if (maxEndSec != null) {
                startSec = min(startSec, max(0.0, maxEndSec - 0.2))
                endSec = min(endSec, maxEndSec).coerceAtLeast(startSec + 0.15)
            }
            val prevCue = result.lastOrNull()
            if (prevCue != null && startSec < prevCue.endSec) {
                startSec = prevCue.endSec
                if (endSec <= startSec + 0.1) {
                    endSec = startSec + 0.25
                }
            }
            result.add(
                SubtitleCue(
                    id = (i + 1).toLong(),
                    startSec = startSec,
                    endSec = endSec,
                    text = wrapSubtitleText(u.finalText)
                )
            )
        }
        return result
    }

    private fun splitLongMultiSentenceUtterance(u: TimedUtterance): List<TimedUtterance> {
        val text = u.finalText.trim()
        val durMs = u.endMs - u.startMs
        if (text.length <= 90 || durMs < 4_600L) return listOf(u)

        val mid = text.length / 2
        val minIdx = (text.length * 30) / 100
        val maxIdx = (text.length * 70) / 100
        var bestBreak = -1
        var bestDist = Int.MAX_VALUE
        for (i in minIdx..maxIdx) {
            val ch = text[i]
            if ((ch == '.' || ch == '?' || ch == '!') && i + 1 < text.length && text[i + 1] == ' ') {
                val dist = abs(i - mid)
                if (dist < bestDist) {
                    bestDist = dist
                    bestBreak = i
                }
            }
        }
        if (bestBreak < 0) return listOf(u)

        val left = text.substring(0, bestBreak + 1).trim()
        val right = text.substring(bestBreak + 1).trim()
        if (left.length < 18 || right.length < 18) return listOf(u)

        val ratio = left.length.toDouble() / (left.length + right.length).toDouble()
        val splitMs = u.startMs + (durMs * ratio).toLong()
        val firstEndMs = (splitMs - 20L).coerceAtLeast(u.startMs + 800L)
        val secondStartMs = (splitMs + 20L).coerceAtMost(u.endMs - 800L)
        if (secondStartMs <= firstEndMs) return listOf(u)

        return listOf(
            TimedUtterance(u.startMs, firstEndMs, left, if (u.translatedText != null) left else null),
            TimedUtterance(secondStartMs, u.endMs, right, if (u.translatedText != null) right else null)
        )
    }

    fun wrapSubtitleText(raw: String, maxLineChars: Int = 42): String {
        val clean = raw.replace(WHITESPACE_COLLAPSE_REGEX, " ").trim()
        if (clean.length <= maxLineChars) return clean
        val mid = clean.length / 2
        var splitIdx = -1
        var bestDist = Int.MAX_VALUE
        for (i in clean.indices) {
            if (clean[i] == ' ') {
                val dist = abs(i - mid)
                if (dist < bestDist) {
                    bestDist = dist
                    splitIdx = i
                }
            }
        }
        if (splitIdx <= 0 || splitIdx >= clean.length - 1) return clean
        return clean.substring(0, splitIdx).trim() + "\n" + clean.substring(splitIdx + 1).trim()
    }

    fun joinLinesIntoPreviewParagraph(lines: List<String>, maxChars: Int = 920): String {
        val joined = lines
            .asSequence()
            .map { it.replace('\n', ' ').replace(WHITESPACE_COLLAPSE_REGEX, " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
        return if (joined.length <= maxChars) joined else joined.take(maxChars - 1).trimEnd() + "…"
    }

    fun formatPreviewTimeRange(startSec: Double, endSec: Double): String {
        return "${formatClockSec(startSec)} – ${formatClockSec(endSec)}"
    }

    fun formatClockSec(sec: Double): String {
        val total = sec.coerceAtLeast(0.0).toLong()
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    fun formatModelSize(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.2f GB", mb / 1024.0)
        } else if (mb >= 10.0) {
            String.format(Locale.US, "%.0f MB", mb)
        } else {
            String.format(Locale.US, "%.1f MB", mb)
        }
    }
}
