package com.editerya.domain

/**
 * Specialized 3-engine offline ASR routing + Silero VAD + Pipecat Smart-Turn v3:
 * - [BALBAL_MANAS_TR]: `erayyapagci/balbal-v2-manas` (Full standard-ONNX, ~941 MB) — dedicated
 *   Turkish FastConformer-CTC + 3-pass looped refiner + product-key acoustic memory with exact
 *   40 ms word timestamps ("Powered by balbal").
 * - [PARAKEET_ULTRA]: `moondream/parakeet-ultra` (CC BY 4.0, `sherpa-onnx` INT8, ~671 MB) —
 *   English + 24 European languages FastConformer-TDT with exact word timestamps & durations.
 * - [QWEN3_ASR]: `Qwen3-ASR-0.6B` (Apache 2.0, `sherpa-onnx` INT8, ~987 MB) — Japanese, Korean,
 *   Chinese, Cantonese, Thai, Vietnamese, Indonesian, Malay, Hindi, Arabic, Persian + Auto-ID.
 * - [AUTO_ALL]: Auto-probes the audio across Qwen3-ASR + Parakeet Ultra + Balbal-v2-Manas and
 *   locks the exact specialist engine for the video's spoken language.
 */
enum class AiAsrEngine {
    BALBAL_MANAS_TR,
    PARAKEET_ULTRA,
    QWEN3_ASR,
    AUTO_ALL
}

/**
 * Curated 2026 offline AI subtitle & translation stack:
 * - **Silero VAD (`644 KB`) + Pipecat Smart-Turn v3.2 (`8.7 MB` INT8)** — semantic end-of-turn
 *   voice activity detection (merges mid-sentence hesitations, splits crisp turn boundaries)
 * - **Balbal-v2-Manas (TR) + Moondream Parakeet Ultra (EN/EU) + Qwen3-ASR-0.6B (Asian)**
 * - **Tencent Hy-MT3-1.8B (`LiteRT-LM 0.20.0`, `1.70 GiB`, Apache 2.0, 102 languages)** —
 *   greedy decoding (`temperature = 0`, `topK = 1`) with 1–2 prior lines of context.
 */
object AiSubtitleStack {
    val vadAndTurnModels: List<AiModelSpec> = listOf(
        AiModelSpec.SILERO_VAD,
        AiModelSpec.SMART_TURN_V3
    )

    val balbalManasModels: List<AiModelSpec> = listOf(
        AiModelSpec.BALBAL_MANAS_MODEL,
        AiModelSpec.BALBAL_MANAS_DATA,
        AiModelSpec.BALBAL_MANAS_VOCAB
    )

    val parakeetUltraModels: List<AiModelSpec> = listOf(
        AiModelSpec.PARAKEET_ULTRA_ENCODER,
        AiModelSpec.PARAKEET_ULTRA_DECODER,
        AiModelSpec.PARAKEET_ULTRA_JOINER,
        AiModelSpec.PARAKEET_ULTRA_TOKENS
    )

    val qwen3AsrModels: List<AiModelSpec> = listOf(
        AiModelSpec.QWEN3_ASR_CONV_FRONTEND,
        AiModelSpec.QWEN3_ASR_ENCODER,
        AiModelSpec.QWEN3_ASR_DECODER,
        AiModelSpec.QWEN3_ASR_VOCAB,
        AiModelSpec.QWEN3_ASR_MERGES,
        AiModelSpec.QWEN3_ASR_TOKENIZER_CONFIG
    )

    val allAsrModels: List<AiModelSpec> = balbalManasModels + parakeetUltraModels + qwen3AsrModels

    val translatorModel: AiModelSpec = AiModelSpec.HY_MT3_1_8B_LITERTLM

    fun resolveAsrEngine(
        sourceLanguage: AiSourceLanguage,
        customSourceLangCode: String? = null
    ): AiAsrEngine = when (sourceLanguage) {
        AiSourceLanguage.TURKISH -> AiAsrEngine.BALBAL_MANAS_TR
        AiSourceLanguage.ENGLISH -> AiAsrEngine.PARAKEET_ULTRA
        AiSourceLanguage.AUTO -> AiAsrEngine.AUTO_ALL
        AiSourceLanguage.CUSTOM -> AiLanguageCatalog.asrEngineForCode(customSourceLangCode)
    }

    fun asrModelsFor(engine: AiAsrEngine): List<AiModelSpec> = when (engine) {
        AiAsrEngine.BALBAL_MANAS_TR -> balbalManasModels
        AiAsrEngine.PARAKEET_ULTRA -> parakeetUltraModels
        AiAsrEngine.QWEN3_ASR -> qwen3AsrModels
        AiAsrEngine.AUTO_ALL -> allAsrModels
    }

    fun requiredModels(
        sourceLanguage: AiSourceLanguage = AiSourceLanguage.AUTO,
        customSourceLangCode: String? = null,
        needsTranslation: Boolean = true
    ): List<AiModelSpec> {
        val base = vadAndTurnModels + asrModelsFor(resolveAsrEngine(sourceLanguage, customSourceLangCode))
        return if (needsTranslation) base + translatorModel else base
    }

    fun requiredModels(needsTranslation: Boolean): List<AiModelSpec> =
        requiredModels(AiSourceLanguage.AUTO, null, needsTranslation)

    fun totalRequiredBytes(
        sourceLanguage: AiSourceLanguage = AiSourceLanguage.AUTO,
        customSourceLangCode: String? = null,
        needsTranslation: Boolean = true
    ): Long = requiredModels(sourceLanguage, customSourceLangCode, needsTranslation).sumOf { it.expectedBytes }

    fun totalRequiredBytes(needsTranslation: Boolean): Long =
        totalRequiredBytes(AiSourceLanguage.AUTO, null, needsTranslation)
}

enum class AiModelKind {
    VAD_SILERO,
    TURN_SMART_TURN_V3,
    ASR_BALBAL_MANAS,
    ASR_PARAKEET_ULTRA,
    ASR_QWEN3,
    TRANSLATOR_HY_MT3
}

/**
 * Verified public, non-gated Hugging Face / GitHub release model specifications with exact byte
 * sizes and collision-free canonical filenames inside `Download/Editerya/AI Models/`.
 */
enum class AiModelSpec(
    val id: String,
    val kind: AiModelKind,
    val displayName: String,
    val fileName: String,
    val expectedBytes: Long,
    val downloadUrl: String
) {
    // 0. Voice Activity Detection + Semantic End-of-Turn (Silero VAD + Pipecat Smart-Turn v3.2)
    SILERO_VAD(
        id = "silero_vad_onnx",
        kind = AiModelKind.VAD_SILERO,
        displayName = "Silero VAD (ONNX)",
        fileName = "silero_vad.onnx",
        expectedBytes = 643_854L,
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"
    ),
    SMART_TURN_V3(
        id = "pipecat_smart_turn_v3_2_cpu",
        kind = AiModelKind.TURN_SMART_TURN_V3,
        displayName = "Smart-Turn v3.2 (Pipecat INT8)",
        fileName = "smart-turn-v3.2-cpu.onnx",
        expectedBytes = 8_679_182L,
        downloadUrl = "https://huggingface.co/pipecat-ai/smart-turn-v3/resolve/main/smart-turn-v3.2-cpu.onnx"
    ),

    // 1. Turkish Specialist: erayyapagci/balbal-v2-manas (Full plain standard-ONNX graph)
    BALBAL_MANAS_MODEL(
        id = "balbal_v2_manas_plain_onnx",
        kind = AiModelKind.ASR_BALBAL_MANAS,
        displayName = "Balbal-v2-Manas (Graph ONNX)",
        fileName = "balbal-manas-model-plain.onnx",
        expectedBytes = 23_783_753L,
        downloadUrl = "https://huggingface.co/erayyapagci/balbal-v2-manas/resolve/main/onnx/model-plain.onnx"
    ),
    BALBAL_MANAS_DATA(
        id = "balbal_v2_manas_plain_data",
        kind = AiModelKind.ASR_BALBAL_MANAS,
        displayName = "Balbal-v2-Manas (Weights)",
        fileName = "balbal-manas-model-plain.onnx.data",
        expectedBytes = 917_242_112L,
        downloadUrl = "https://huggingface.co/erayyapagci/balbal-v2-manas/resolve/main/onnx/model-plain.onnx.data"
    ),
    BALBAL_MANAS_VOCAB(
        id = "balbal_v2_manas_vocab",
        kind = AiModelKind.ASR_BALBAL_MANAS,
        displayName = "Balbal-v2-Manas (Vocab)",
        fileName = "balbal-manas-vocab.txt",
        expectedBytes = 12_647L,
        downloadUrl = "https://huggingface.co/erayyapagci/balbal-v2-manas/resolve/main/tokenizer/vocab.txt"
    ),

    // 2. English & 24 European Specialist: moondream/parakeet-ultra (CC BY 4.0, sherpa-onnx INT8)
    PARAKEET_ULTRA_ENCODER(
        id = "parakeet_ultra_encoder",
        kind = AiModelKind.ASR_PARAKEET_ULTRA,
        displayName = "Parakeet Ultra (Encoder INT8)",
        fileName = "parakeet-ultra-encoder.int8.onnx",
        expectedBytes = 652_282_345L,
        downloadUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-ultra-int8/resolve/main/encoder.int8.onnx"
    ),
    PARAKEET_ULTRA_DECODER(
        id = "parakeet_ultra_decoder",
        kind = AiModelKind.ASR_PARAKEET_ULTRA,
        displayName = "Parakeet Ultra (Decoder INT8)",
        fileName = "parakeet-ultra-decoder.int8.onnx",
        expectedBytes = 11_845_274L,
        downloadUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-ultra-int8/resolve/main/decoder.int8.onnx"
    ),
    PARAKEET_ULTRA_JOINER(
        id = "parakeet_ultra_joiner",
        kind = AiModelKind.ASR_PARAKEET_ULTRA,
        displayName = "Parakeet Ultra (Joiner INT8)",
        fileName = "parakeet-ultra-joiner.int8.onnx",
        expectedBytes = 6_355_277L,
        downloadUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-ultra-int8/resolve/main/joiner.int8.onnx"
    ),
    PARAKEET_ULTRA_TOKENS(
        id = "parakeet_ultra_tokens",
        kind = AiModelKind.ASR_PARAKEET_ULTRA,
        displayName = "Parakeet Ultra (Tokens)",
        fileName = "parakeet-ultra-tokens.txt",
        expectedBytes = 93_939L,
        downloadUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-ultra-int8/resolve/main/tokens.txt"
    ),

    // 3. Asian & MENA Specialist: Qwen3-ASR-0.6B (Apache 2.0, sherpa-onnx INT8)
    QWEN3_ASR_CONV_FRONTEND(
        id = "qwen3_asr_0_6b_conv_frontend",
        kind = AiModelKind.ASR_QWEN3,
        displayName = "Qwen3-ASR 0.6B (Frontend)",
        fileName = "qwen3-asr-conv-frontend.onnx",
        expectedBytes = 44_148_281L,
        downloadUrl = "https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/resolve/main/conv_frontend.onnx"
    ),
    QWEN3_ASR_ENCODER(
        id = "qwen3_asr_0_6b_encoder",
        kind = AiModelKind.ASR_QWEN3,
        displayName = "Qwen3-ASR 0.6B (Encoder INT8)",
        fileName = "qwen3-asr-encoder.int8.onnx",
        expectedBytes = 182_491_662L,
        downloadUrl = "https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/resolve/main/encoder.int8.onnx"
    ),
    QWEN3_ASR_DECODER(
        id = "qwen3_asr_0_6b_decoder",
        kind = AiModelKind.ASR_QWEN3,
        displayName = "Qwen3-ASR 0.6B (Decoder INT8)",
        fileName = "qwen3-asr-decoder.int8.onnx",
        expectedBytes = 755_914_231L,
        downloadUrl = "https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/resolve/main/decoder.int8.onnx"
    ),
    QWEN3_ASR_VOCAB(
        id = "qwen3_asr_0_6b_vocab",
        kind = AiModelKind.ASR_QWEN3,
        displayName = "Qwen3-ASR 0.6B (Vocab)",
        fileName = "qwen3-asr-vocab.json",
        expectedBytes = 2_776_833L,
        downloadUrl = "https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/resolve/main/tokenizer/vocab.json"
    ),
    QWEN3_ASR_MERGES(
        id = "qwen3_asr_0_6b_merges",
        kind = AiModelKind.ASR_QWEN3,
        displayName = "Qwen3-ASR 0.6B (Merges)",
        fileName = "qwen3-asr-merges.txt",
        expectedBytes = 1_671_853L,
        downloadUrl = "https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/resolve/main/tokenizer/merges.txt"
    ),
    QWEN3_ASR_TOKENIZER_CONFIG(
        id = "qwen3_asr_0_6b_tokenizer_config",
        kind = AiModelKind.ASR_QWEN3,
        displayName = "Qwen3-ASR 0.6B (Config)",
        fileName = "qwen3-asr-tokenizer-config.json",
        expectedBytes = 12_487L,
        downloadUrl = "https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/resolve/main/tokenizer/tokenizer_config.json"
    ),

    // 4. Contextual Translator: Tencent Hy-MT3-1.8B — LiteRT-LM (Apache 2.0, INT8, 102 languages)
    HY_MT3_1_8B_LITERTLM(
        id = "hy_mt3_1_8b_litertlm",
        kind = AiModelKind.TRANSLATOR_HY_MT3,
        displayName = "Hy-MT3-1.8B (LiteRT-LM INT8)",
        fileName = "Hy-MT3-1.8B_int8.litertlm",
        expectedBytes = 1_827_115_008L,
        downloadUrl = "https://huggingface.co/litert-community/Hy-MT3-1.8B/resolve/main/Hy-MT3-1.8B_int8.litertlm"
    );

    companion object {
        fun fromId(id: String?): AiModelSpec? = entries.firstOrNull { it.id == id }
    }
}

enum class AiSourceLanguage(val langCode: String) {
    AUTO("auto"),
    ENGLISH("en"),
    TURKISH("tr"),
    CUSTOM("auto")
}

/**
 * Output translation target:
 * - [AUTO_SWAP_EN_TR] ("Otomatik"): English → Turkish; ALL non-English languages (Turkish,
 *   German, Japanese, French, Korean, etc.) → English!
 */
enum class AiTranslationTarget {
    AUTO_SWAP_EN_TR,
    TO_TURKISH,
    TO_ENGLISH,
    CUSTOM,
    ORIGINAL_ONLY;

    val requiresTranslation: Boolean
        get() = this != ORIGINAL_ONLY
}

/**
 * Ultra-concise one-sentence translation tone presets injected into Hy-MT3-1.8B's prompt.
 */
enum class AiTranslationStyle {
    NATURAL_DAILY,
    FORMAL,
    STREET_SLANG
}

enum class AiSubtitleStage {
    IDLE,
    EXTRACTING_AUDIO,
    TRANSCRIBING,
    TRANSLATING,
    COMPLETED,
    FAILED
}

/**
 * One completed subtitle paragraph group emitted at low frequency (every ~4–5 utterances)
 * for the swipeable horizontal live preview carousel (single clean box, no per-token overhead).
 */
data class AiSubtitlePreviewGroup(
    val id: String,
    val groupNumber: Int,
    val timeRangeLabel: String,
    val sourceLangCode: String,
    val targetLangCode: String? = null,
    val sourceParagraph: String,
    val translatedParagraph: String? = null,
    val isTranslatedGroup: Boolean = false
)

data class AiModelDownloadState(
    val isDownloading: Boolean = false,
    val activeModel: AiModelSpec? = null,
    val activeModelIndex: Int = 0,
    val totalModelsInBatch: Int = 0,
    val activeParallelCount: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val errorMessage: String? = null
) {
    val percent: Int
        get() = if (totalBytes > 0L) ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
}

data class AiSubtitleJobState(
    val stage: AiSubtitleStage = AiSubtitleStage.IDLE,
    val isScreenOpen: Boolean = false,
    val stepIndex: Int = 1,
    val totalSteps: Int = 3,
    val percent: Int = 0,
    val detailMessage: String = "",
    val activeEngineLabel: String = "",
    val mediaFileName: String = "",
    val processedTimeSec: Double? = null,
    val totalDurationSec: Double? = null,
    val speedFactor: Double? = null,
    val tokensPerSec: Double? = null,
    val elapsedWallSec: Long = 0L,
    val processedUnits: Int = 0,
    val totalUnits: Int = 0,
    val detectedLanguage: String? = null,
    val translatedTargetLanguage: String? = null,
    val generatedCueCount: Int = 0,
    val errorMessage: String? = null,
    val liveCpuStatus: LiveCpuStatus? = null,
    val activeEngineStamps: List<String> = emptyList(),
    val previewGroups: List<AiSubtitlePreviewGroup> = emptyList()
) {
    val isRunning: Boolean
        get() = stage == AiSubtitleStage.EXTRACTING_AUDIO ||
            stage == AiSubtitleStage.TRANSCRIBING ||
            stage == AiSubtitleStage.TRANSLATING
}
