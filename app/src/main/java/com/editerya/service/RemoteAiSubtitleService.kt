package com.editerya.service

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.arthenica.ffmpegkit.FFmpegKit
import com.editerya.ai.AiModelManager
import com.editerya.data.FfmpegEngine
import com.editerya.domain.ActivePerformanceStamps
import com.editerya.domain.AiAsrEngine
import com.editerya.domain.AiModelSpec
import com.editerya.domain.AiSourceLanguage
import com.editerya.domain.AiSubtitlePlanner
import com.editerya.domain.AiSubtitlePreviewGroup
import com.editerya.domain.AiSubtitleStack
import com.editerya.domain.AiSubtitleStage
import com.editerya.domain.AiTranslationStyle
import com.editerya.domain.AiTranslationTarget
import com.editerya.domain.AppLanguageController
import com.editerya.domain.BalbalCtcDecoder
import com.editerya.domain.CpuSimdProfile
import com.editerya.domain.LiveCpuStatus
import com.editerya.domain.SmartTurnMelExtractor
import com.editerya.domain.SubtitleParser
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.LogSeverity
import com.google.ai.edge.litertlm.RepetitionPenaltyConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.nio.FloatBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

internal data class RemoteAiProgressUpdate(
    val stage: AiSubtitleStage,
    val stepIndex: Int,
    val totalSteps: Int,
    val percent: Int,
    val detailMessage: String,
    val activeEngineLabel: String,
    val processedTimeSec: Double? = null,
    val totalDurationSec: Double? = null,
    val speedFactor: Double? = null,
    val tokensPerSec: Double? = null,
    val elapsedWallSec: Long = 0L,
    val processedUnits: Int = 0,
    val totalUnits: Int = 0,
    val detectedLanguage: String? = null,
    val translatedTargetLanguage: String? = null,
    val liveCpuStatus: LiveCpuStatus? = null,
    val newPreviewGroup: AiSubtitlePreviewGroup? = null,
    val activeEngineStamps: List<String>? = null
)

internal data class RemoteAiSubtitleResult(
    val success: Boolean,
    val cancelled: Boolean,
    val resultSrtFilePath: String? = null,
    val detectedLanguage: String? = null,
    val translatedTargetLanguage: String? = null,
    val cueCount: Int = 0,
    val elapsedWallSec: Long = 0L,
    val errorMessage: String? = null
)

/**
 * Isolated headless AI subtitle & translation worker running in `android:process=":encoder"`.
 *
 * 3-Stage Offline Pipeline (2 stages in No-Translation mode):
 * 1. **Stage 1 — Raw 16 kHz PCM16 Audio + Silero VAD & Smart-Turn v3.2 (`0% -> 100%`):**
 *    Extracts untouched 16 kHz mono PCM16 via zero-copy `saf:` and segments speech turns.
 * 2. **Stage 2 — 3-Specialist Offline ASR (`sherpa-onnx v2.0.3` ARM64 INT8, `0% -> 100%`):**
 *    - Turkish (`tr`): `Balbal-v2-Manas`
 *    - English (`en`) + 24 European languages: `Parakeet Ultra 0.6B`
 *    - Asian / MENA languages + Auto-ID probe: `Qwen3-ASR 0.6B`
 *    Releases the active recognizer immediately before loading the translation model.
 * 3. **Stage 3 — Tencent Hy-MT3-1.8B (`LiteRT-LM 0.20.0`, `GPU OpenCL` with CPU fallback):**
 *    Translates verified ASR lines in delimiter-batched groups with context-leak detection
 *    and isolated single-line fallback.
 */
class RemoteAiSubtitleService : Service() {

    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var cpuBooster: CpuPerformanceBooster
    private var ipcThread: HandlerThread? = null
    private var serviceMessenger: Messenger? = null
    private val activeJob = AtomicReference<Job?>(null)
    private val activeRequestId = AtomicInteger(0)
    private val activeConversationRef = AtomicReference<Conversation?>(null)
    private val cancelRequested = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        AppLanguageController.init(applicationContext)
        cpuBooster = CpuPerformanceBooster(applicationContext)
        val thread = HandlerThread("fflab-ai-sub-ipc").apply { start() }
        ipcThread = thread
        serviceMessenger = Messenger(IncomingHandler(thread.looper))
    }

    override fun onBind(intent: Intent?): IBinder? = serviceMessenger?.binder

    override fun onDestroy() {
        cancelRunningJob()
        runCatching { cpuBooster.stop() }
        runCatching { workerScope.cancel() }
        runCatching { ipcThread?.quitSafely() }
        ipcThread = null
        serviceMessenger = null
        super.onDestroy()
    }

    private fun cancelRunningJob() {
        cancelRequested.set(true)
        activeRequestId.set(0)
        runCatching { FFmpegKit.cancel() }
        activeConversationRef.getAndSet(null)?.let { conv ->
            runCatching { if (conv.isAlive) conv.cancelProcess() }
        }
        activeJob.getAndSet(null)?.cancel()
    }

    private inner class IncomingHandler(looper: Looper) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            val replyTo = msg.replyTo
            val requestId = msg.arg1
            when (msg.what) {
                MSG_START_JOB -> {
                    if (replyTo == null) return
                    val data = msg.data ?: Bundle.EMPTY
                    val mediaUriStr = data.getString(KEY_MEDIA_URI).orEmpty()
                    val mediaDurSec = data.getDouble(KEY_MEDIA_DUR_SEC, -1.0).takeIf { it > 0.0 }
                    val sourceLangName = data.getString(KEY_SOURCE_LANG).orEmpty()
                    val customSourceLang = data.getString(KEY_CUSTOM_SOURCE_LANG)
                    val targetName = data.getString(KEY_TRANSLATION_TARGET).orEmpty()
                    val customTargetLang = data.getString(KEY_CUSTOM_TARGET_LANG)
                    val styleName = data.getString(KEY_TRANSLATION_STYLE).orEmpty()
                    val customSystemPrompt = data.getString(KEY_CUSTOM_SYSTEM_PROMPT)
                    val preloadedSubtitlesPath = data.getString(KEY_PRELOADED_SUBTITLES_PATH)
                    val locsBundle = data.getBundle(KEY_MODEL_LOCS_BUNDLE)
                    val modelLocs = LinkedHashMap<String, String>()
                    if (locsBundle != null) {
                        for (spec in AiModelSpec.entries) {
                            locsBundle.getString(spec.id)?.takeIf { it.isNotBlank() }?.let {
                                modelLocs[spec.id] = it
                            }
                        }
                    }

                    val sourceLang = runCatching { AiSourceLanguage.valueOf(sourceLangName) }
                        .getOrDefault(AiSourceLanguage.AUTO)
                    val target = runCatching { AiTranslationTarget.valueOf(targetName) }
                        .getOrDefault(AiTranslationTarget.AUTO_SWAP_EN_TR)
                    val style = runCatching { AiTranslationStyle.valueOf(styleName) }
                        .getOrDefault(AiTranslationStyle.NATURAL_DAILY)

                    launchAiSubtitlePipeline(
                        requestId = requestId,
                        replyTo = replyTo,
                        mediaUriStr = mediaUriStr,
                        mediaDurationSec = mediaDurSec,
                        sourceLanguage = sourceLang,
                        customSourceLangCode = customSourceLang,
                        translationTarget = target,
                        customTargetLangCode = customTargetLang,
                        translationStyle = style,
                        customSystemPrompt = customSystemPrompt,
                        modelLocations = modelLocs,
                        preloadedSubtitlesPath = preloadedSubtitlesPath
                    )
                }
                MSG_CANCEL_JOB -> {
                    if (requestId == 0 || activeRequestId.get() == requestId) {
                        cancelRunningJob()
                    }
                }
            }
        }
    }

    private fun sendProgress(replyTo: Messenger, requestId: Int, update: RemoteAiProgressUpdate) {
        val msg = Message.obtain(null, MSG_PROGRESS, requestId, 0).apply {
            data = Bundle().apply {
                putString(KEY_STAGE, update.stage.name)
                putInt(KEY_STEP_INDEX, update.stepIndex)
                putInt(KEY_TOTAL_STEPS, update.totalSteps)
                putInt(KEY_PERCENT, update.percent.coerceIn(0, 100))
                putString(KEY_DETAIL, update.detailMessage)
                putString(KEY_ENGINE_LABEL, update.activeEngineLabel)
                putDouble(KEY_PROCESSED_SEC, update.processedTimeSec ?: -1.0)
                putDouble(KEY_TOTAL_DUR_SEC, update.totalDurationSec ?: -1.0)
                putDouble(KEY_SPEED_FACTOR, update.speedFactor ?: -1.0)
                putDouble(KEY_TOKENS_PER_SEC, update.tokensPerSec ?: -1.0)
                putLong(KEY_ELAPSED_WALL_SEC, update.elapsedWallSec)
                putInt(KEY_PROCESSED_UNITS, update.processedUnits)
                putInt(KEY_TOTAL_UNITS, update.totalUnits)
                if (!update.detectedLanguage.isNullOrBlank()) {
                    putString(KEY_DETECTED_LANG, update.detectedLanguage)
                }
                if (!update.translatedTargetLanguage.isNullOrBlank()) {
                    putString(KEY_TARGET_LANG, update.translatedTargetLanguage)
                }
                if (update.liveCpuStatus != null) {
                    RemoteFfmpegWorkerService.packLiveCpuStatus(this, update.liveCpuStatus)
                }
                if (!update.activeEngineStamps.isNullOrEmpty()) {
                    putStringArrayList(KEY_ACTIVE_STAMPS, ArrayList(update.activeEngineStamps))
                }
                update.newPreviewGroup?.let { grp ->
                    putBoolean(KEY_HAS_PREVIEW, true)
                    putString(KEY_PREV_ID, grp.id)
                    putInt(KEY_PREV_NUM, grp.groupNumber)
                    putString(KEY_PREV_RANGE, grp.timeRangeLabel)
                    putString(KEY_PREV_SRC_LANG, grp.sourceLangCode)
                    if (!grp.targetLangCode.isNullOrBlank()) {
                        putString(KEY_PREV_TGT_LANG, grp.targetLangCode)
                    }
                    putString(KEY_PREV_SRC_TEXT, grp.sourceParagraph)
                    if (!grp.translatedParagraph.isNullOrBlank()) {
                        putString(KEY_PREV_TGT_TEXT, grp.translatedParagraph)
                    }
                    putBoolean(KEY_PREV_IS_TRANSLATED, grp.isTranslatedGroup)
                }
            }
        }
        runCatching { replyTo.send(msg) }
    }

    private fun sendDone(replyTo: Messenger, requestId: Int, result: RemoteAiSubtitleResult) {
        val msg = Message.obtain(null, MSG_DONE, requestId, 0).apply {
            data = Bundle().apply {
                putBoolean(KEY_SUCCESS, result.success)
                putBoolean(KEY_CANCELLED, result.cancelled)
                if (!result.resultSrtFilePath.isNullOrBlank()) {
                    putString(KEY_RESULT_SRT_PATH, result.resultSrtFilePath)
                }
                if (!result.detectedLanguage.isNullOrBlank()) {
                    putString(KEY_DETECTED_LANG, result.detectedLanguage)
                }
                if (!result.translatedTargetLanguage.isNullOrBlank()) {
                    putString(KEY_TARGET_LANG, result.translatedTargetLanguage)
                }
                putInt(KEY_CUE_COUNT, result.cueCount)
                putLong(KEY_ELAPSED_WALL_SEC, result.elapsedWallSec)
                if (!result.errorMessage.isNullOrBlank()) {
                    putString(KEY_ERROR_MSG, result.errorMessage)
                }
            }
        }
        runCatching { replyTo.send(msg) }
    }

    private fun launchAiSubtitlePipeline(
        requestId: Int,
        replyTo: Messenger,
        mediaUriStr: String,
        mediaDurationSec: Double?,
        sourceLanguage: AiSourceLanguage,
        customSourceLangCode: String?,
        translationTarget: AiTranslationTarget,
        customTargetLangCode: String?,
        translationStyle: AiTranslationStyle,
        customSystemPrompt: String?,
        modelLocations: Map<String, String>,
        preloadedSubtitlesPath: String? = null
    ) {
        cancelRunningJob()
        cancelRequested.set(false)
        activeRequestId.set(requestId)

        val job = workerScope.launch(Dispatchers.Default) {
            val s = AppLanguageController.currentStrings()
            val workDir = FfmpegEngine.createWorkDir(applicationContext)
            val wavFile = File(workDir, "ai_audio_16k.wav")
            val jobStartMs = SystemClock.elapsedRealtime()
            val isDirectSubtitleTranslation = !preloadedSubtitlesPath.isNullOrBlank()

            val targetLangCode = AiSubtitlePlanner.resolveTargetLanguageCode(
                sourceChoice = if (isDirectSubtitleTranslation) AiSourceLanguage.AUTO else sourceLanguage,
                customSourceLangCode = if (isDirectSubtitleTranslation) null else customSourceLangCode,
                targetChoice = translationTarget,
                customTargetLangCode = customTargetLangCode
            )
            val needsTranslation = isDirectSubtitleTranslation || targetLangCode != null
            val totalSteps = if (isDirectSubtitleTranslation) 1 else if (needsTranslation) 3 else 2

            val wakeLock = runCatching {
                val pm = applicationContext.getSystemService(POWER_SERVICE) as? PowerManager
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fflab:ai_subtitle_worker")?.apply {
                    setReferenceCounted(false)
                    acquire(4L * 60L * 60L * 1000L)
                }
            }.getOrNull()

            fun wallSec(): Long = ((SystemClock.elapsedRealtime() - jobStartMs).coerceAtLeast(0L)) / 1000L

            fun resolveLoc(spec: AiModelSpec): String? =
                modelLocations[spec.id]?.takeIf { it.isNotBlank() }
                    ?: AiModelManager.resolveModel(applicationContext, spec)?.rawLocation

            val ownedHandles = ArrayList<ResolvedModelHandle>()
            var gemmaEngineBundle: InitializedGemmaEngine? = null

            try {
                val requestedAsrEngine = AiSubtitleStack.resolveAsrEngine(sourceLanguage, customSourceLangCode)
                val requiredModelSpecs = if (isDirectSubtitleTranslation) {
                    listOf(AiSubtitleStack.translatorModel)
                } else {
                    AiSubtitleStack.requiredModels(sourceLanguage, customSourceLangCode, needsTranslation)
                }
                // Verify all required models for the chosen pipeline mode exist
                for (spec in requiredModelSpecs) {
                    if (resolveLoc(spec).isNullOrBlank()) {
                        sendDone(
                            replyTo,
                            requestId,
                            RemoteAiSubtitleResult(
                                success = false,
                                cancelled = false,
                                elapsedWallSec = wallSec(),
                                errorMessage = s.aiSubErrModelMissing(spec.displayName)
                            )
                        )
                        return@launch
                    }
                }

                cpuBooster.start(
                    mode = CpuPerformanceBooster.BoostMode.FFMPEG_SOFTWARE,
                    scope = workerScope,
                    includeMainThread = true
                )
                val totalCpus = CpuPerformanceBooster.resolveTotalPhysicalCpus().coerceIn(2, 8)
                val simd = CpuSimdProfile.detect(NativeCpuAffinity::getArm64SimdMask)
                val initCpu = runCatching { cpuBooster.sampleLiveCpuStatusCached(force = true) }.getOrNull()

                var displaySourceTag = if (isDirectSubtitleTranslation) {
                    "SUB"
                } else {
                    when (sourceLanguage) {
                        AiSourceLanguage.ENGLISH -> "EN"
                        AiSourceLanguage.TURKISH -> "TR"
                        AiSourceLanguage.CUSTOM -> customSourceLangCode?.uppercase(Locale.US) ?: "AUTO"
                        AiSourceLanguage.AUTO -> "AUTO"
                    }
                }
                var displayTargetTag = when (targetLangCode) {
                    null -> null
                    AiSubtitlePlanner.AUTO_TARGET_EN_TO_TR_ELSE_EN -> "TR/EN"
                    else -> targetLangCode.uppercase(Locale.US)
                }
                val plannedAsrLabel = if (isDirectSubtitleTranslation) {
                    ""
                } else {
                    when (requestedAsrEngine) {
                        AiAsrEngine.BALBAL_MANAS_TR -> "Balbal-v2-Manas"
                        AiAsrEngine.PARAKEET_ULTRA -> "Parakeet Ultra"
                        AiAsrEngine.QWEN3_ASR -> "Qwen3-ASR 0.6B"
                        AiAsrEngine.AUTO_ALL -> ""
                    }
                }

                val asrUtterances = ArrayList<AiSubtitlePlanner.TimedUtterance>()
                var effectiveTotalDurationSec = mediaDurationSec?.takeIf { it.isFinite() && it > 0.1 } ?: 1.0
                var activeAsrLabel = plannedAsrLabel
                var asrStamps: List<String> = emptyList()
                var detectedSpokenLangCode: String? = null
                var usedSileroVad = false
                var usedSmartTurnV3 = false

                if (isDirectSubtitleTranslation) {
                    val subFile = File(preloadedSubtitlesPath!!)
                    val rawText = if (subFile.isFile) runCatching { subFile.readText(Charsets.UTF_8) }.getOrNull().orEmpty() else ""
                    val parsedCues = SubtitleParser.parse(rawText).filter { it.text.isNotBlank() }
                    for (cue in parsedCues) {
                        val startMs = kotlin.math.round(cue.startSec * 1000.0).toLong().coerceAtLeast(0L)
                        val endMs = kotlin.math.round(cue.endSec * 1000.0).toLong().coerceAtLeast(startMs + 100L)
                        val cleanLine = cue.text.replace("\r\n", "\n").replace("\n", " ").trim()
                        if (cleanLine.isNotEmpty()) {
                            asrUtterances.add(
                                AiSubtitlePlanner.TimedUtterance(
                                    startMs = startMs,
                                    endMs = endMs,
                                    originalText = cleanLine,
                                    translatedText = null
                                )
                            )
                        }
                    }
                    if (asrUtterances.isEmpty()) {
                        sendDone(
                            replyTo,
                            requestId,
                            RemoteAiSubtitleResult(
                                success = false,
                                cancelled = false,
                                elapsedWallSec = wallSec(),
                                errorMessage = s.errNoSubtitlesLoaded
                            )
                        )
                        return@launch
                    }
                    val lastCueSec = (asrUtterances.maxOfOrNull { it.endMs } ?: 1000L) / 1000.0
                    effectiveTotalDurationSec = maxOf(effectiveTotalDurationSec, lastCueSec, 1.0)
                    if (targetLangCode == AiSubtitlePlanner.AUTO_TARGET_EN_TO_TR_ELSE_EN) {
                        val sampleCombined = asrUtterances.take(6).joinToString(" ") { it.originalText }
                        detectedSpokenLangCode = if (AiSubtitlePlanner.looksLikeEnglishText(sampleCombined)) "en" else null
                    }
                } else {
                    val stage1Stamps = ActivePerformanceStamps.resolveForGemmaPipeline(
                        usedGpuBackend = false,
                        usedMtp = false,
                        usedTenVad = true,
                        cpuSimd = simd,
                        scudoLazyDecayActive = NativeCpuAffinity.isLoaded,
                        isTranslationPhase = false,
                        usedOnnxAsr = true,
                        usedSmartTurnV3 = true
                    )

                    // =========================================================================
                    // STAGE 1: Raw Untouched 16 kHz Audio Extraction + Silero VAD + Smart-Turn v3.2 (0->100%)
                    // =========================================================================
                    sendProgress(
                    replyTo,
                    requestId,
                    RemoteAiProgressUpdate(
                        stage = AiSubtitleStage.EXTRACTING_AUDIO,
                        stepIndex = 1,
                        totalSteps = totalSteps,
                        percent = 0,
                        detailMessage = s.aiSubStageExtractingAudio,
                        activeEngineLabel = plannedAsrLabel,
                        processedTimeSec = 0.0,
                        totalDurationSec = mediaDurationSec,
                        elapsedWallSec = wallSec(),
                        detectedLanguage = displaySourceTag.takeUnless { it == "AUTO" },
                        translatedTargetLanguage = displayTargetTag,
                        liveCpuStatus = initCpu,
                        activeEngineStamps = stage1Stamps
                    )
                )

                val safInput = FfmpegEngine.resolveInputPath(applicationContext, Uri.parse(mediaUriStr))
                val extractArgs = listOf(
                    "-y",
                    "-i", safInput,
                    "-vn", "-sn", "-dn",
                    "-ac", "1",
                    "-ar", AiSubtitlePlanner.SAMPLE_RATE_HZ.toString(),
                    "-c:a", "pcm_s16le",
                    wavFile.absolutePath
                )
                val extractRes = FfmpegEngine.executeStep(
                    args = extractArgs,
                    expectedDurationSec = mediaDurationSec,
                    onProgress = { timeSec, pct, speed, _ ->
                        if (activeRequestId.get() != requestId) return@executeStep
                        val stagePct = (((pct ?: 0).coerceIn(0, 100)) * 75) / 100
                        sendProgress(
                            replyTo,
                            requestId,
                            RemoteAiProgressUpdate(
                                stage = AiSubtitleStage.EXTRACTING_AUDIO,
                                stepIndex = 1,
                                totalSteps = totalSteps,
                                percent = stagePct,
                                detailMessage = s.aiSubStageExtractingAudio,
                                activeEngineLabel = plannedAsrLabel,
                                processedTimeSec = timeSec,
                                totalDurationSec = mediaDurationSec,
                                speedFactor = speed
                                    ?.trim()
                                    ?.removeSuffix("x")
                                    ?.removeSuffix("X")
                                    ?.toDoubleOrNull()
                                    ?.takeIf { it > 0.01 },
                                elapsedWallSec = wallSec(),
                                detectedLanguage = displaySourceTag.takeUnless { it == "AUTO" },
                                translatedTargetLanguage = displayTargetTag,
                                liveCpuStatus = runCatching {
                                    cpuBooster.sampleLiveCpuStatusCached(SystemClock.elapsedRealtime())
                                }.getOrNull()
                            )
                        )
                    },
                    onLogLine = {}
                )
                ensureActive()
                if (extractRes.cancelled || cancelRequested.get()) {
                    sendDone(replyTo, requestId, RemoteAiSubtitleResult(success = false, cancelled = true, elapsedWallSec = wallSec()))
                    return@launch
                }
                if (!extractRes.success || !wavFile.isFile || wavFile.length() <= 44L) {
                    sendDone(
                        replyTo,
                        requestId,
                        RemoteAiSubtitleResult(
                            success = false,
                            cancelled = false,
                            elapsedWallSec = wallSec(),
                            errorMessage = s.aiSubErrAudioExtractFailed
                        )
                    )
                    return@launch
                }

                val wavInfo = parseWavDataRegion(wavFile)
                if (wavInfo == null || wavInfo.totalSamples <= 0L) {
                    sendDone(
                        replyTo,
                        requestId,
                        RemoteAiSubtitleResult(
                            success = false,
                            cancelled = false,
                            elapsedWallSec = wallSec(),
                            errorMessage = s.aiSubErrAudioExtractFailed
                        )
                    )
                    return@launch
                }
                effectiveTotalDurationSec = mediaDurationSec
                    ?: (wavInfo.totalSamples.toDouble() / AiSubtitlePlanner.SAMPLE_RATE_HZ.toDouble())
                val totalDurationMs = ((wavInfo.totalSamples * 1000L) / AiSubtitlePlanner.SAMPLE_RATE_HZ)
                    .coerceAtLeast(1L)

                sendProgress(
                    replyTo,
                    requestId,
                    RemoteAiProgressUpdate(
                        stage = AiSubtitleStage.EXTRACTING_AUDIO,
                        stepIndex = 1,
                        totalSteps = totalSteps,
                        percent = 78,
                        detailMessage = s.aiSubStageVadScanning,
                        activeEngineLabel = plannedAsrLabel,
                        processedTimeSec = 0.0,
                        totalDurationSec = effectiveTotalDurationSec,
                        elapsedWallSec = wallSec(),
                        detectedLanguage = displaySourceTag.takeUnless { it == "AUTO" },
                        translatedTargetLanguage = displayTargetTag,
                        liveCpuStatus = runCatching {
                            cpuBooster.sampleLiveCpuStatusCached(SystemClock.elapsedRealtime())
                        }.getOrNull()
                    )
                )

                val vadResult = scanAudioWithSileroAndSmartTurn(
                    wavFile = wavFile,
                    wavInfo = wavInfo,
                    totalDurationMs = totalDurationMs,
                    workDir = workDir,
                    resolveLocation = ::resolveLoc,
                    ownedHandles = ownedHandles,
                    onScanProgress = { frac ->
                        val pct = 78 + (frac * 21.0).toInt().coerceIn(0, 21)
                        sendProgress(
                            replyTo,
                            requestId,
                            RemoteAiProgressUpdate(
                                stage = AiSubtitleStage.EXTRACTING_AUDIO,
                                stepIndex = 1,
                                totalSteps = totalSteps,
                                percent = pct,
                                detailMessage = s.aiSubStageVadScanning,
                                activeEngineLabel = plannedAsrLabel,
                                processedTimeSec = effectiveTotalDurationSec * frac,
                                totalDurationSec = effectiveTotalDurationSec,
                                elapsedWallSec = wallSec(),
                                liveCpuStatus = runCatching {
                                    cpuBooster.sampleLiveCpuStatusCached(SystemClock.elapsedRealtime())
                                }.getOrNull()
                            )
                        )
                    }
                )
                ensureActive()

                val vadSegments = vadResult.segments
                if (vadSegments.isEmpty()) {
                    sendDone(
                        replyTo,
                        requestId,
                        RemoteAiSubtitleResult(
                            success = false,
                            cancelled = false,
                            elapsedWallSec = wallSec(),
                            errorMessage = s.aiSubErrNoSpeechFound
                        )
                    )
                    return@launch
                }

                // =========================================================================
                // STAGE 2: 3-Specialist Offline ASR (0->100%)
                //   - Turkish: erayyapagci/balbal-v2-manas (ONNX Runtime plain + 40 ms CTC)
                //   - English + 24 EU: moondream/parakeet-ultra (Sherpa-ONNX INT8 TDT)
                //   - Asian & MENA: Qwen3-ASR-0.6B (Sherpa-ONNX INT8, Apache 2.0)
                // =========================================================================
                usedSileroVad = vadResult.usedSileroVad
                usedSmartTurnV3 = vadResult.usedSmartTurnV3
                asrStamps = ActivePerformanceStamps.resolveForGemmaPipeline(
                    usedGpuBackend = false,
                    usedMtp = false,
                    usedTenVad = usedSileroVad,
                    cpuSimd = simd,
                    scudoLazyDecayActive = NativeCpuAffinity.isLoaded,
                    isTranslationPhase = false,
                    usedOnnxAsr = true,
                    usedSmartTurnV3 = usedSmartTurnV3
                )
                sendProgress(
                    replyTo,
                    requestId,
                    RemoteAiProgressUpdate(
                        stage = AiSubtitleStage.TRANSCRIBING,
                        stepIndex = 2,
                        totalSteps = totalSteps,
                        percent = 0,
                        detailMessage = s.aiSubStageLoadingAsr,
                        activeEngineLabel = plannedAsrLabel,
                        processedTimeSec = 0.0,
                        totalDurationSec = effectiveTotalDurationSec,
                        elapsedWallSec = wallSec(),
                        processedUnits = 0,
                        totalUnits = vadSegments.size,
                        detectedLanguage = displaySourceTag.takeUnless { it == "AUTO" },
                        translatedTargetLanguage = displayTargetTag,
                        liveCpuStatus = runCatching {
                            cpuBooster.sampleLiveCpuStatusCached(SystemClock.elapsedRealtime())
                        }.getOrNull(),
                        activeEngineStamps = asrStamps
                    )
                )

                val asrThreads = totalCpus.coerceIn(4, 6)
                val resolvedAsr: ActiveAsrSession? = runWithHeartbeat(
                    onTick = tick@{
                        if (activeRequestId.get() != requestId) return@tick
                        sendProgress(
                            replyTo,
                            requestId,
                            RemoteAiProgressUpdate(
                                stage = AiSubtitleStage.TRANSCRIBING,
                                stepIndex = 2,
                                totalSteps = totalSteps,
                                percent = 1,
                                detailMessage = s.aiSubStageLoadingAsr,
                                activeEngineLabel = plannedAsrLabel,
                                processedTimeSec = 0.0,
                                totalDurationSec = effectiveTotalDurationSec,
                                elapsedWallSec = wallSec(),
                                processedUnits = 0,
                                totalUnits = vadSegments.size,
                                liveCpuStatus = runCatching {
                                    cpuBooster.sampleLiveCpuStatusCached(SystemClock.elapsedRealtime())
                                }.getOrNull()
                            )
                        )
                    }
                ) {
                    initializeSpecialistAsrSession(
                        requestedEngine = requestedAsrEngine,
                        explicitSourceLangCode = when (sourceLanguage) {
                            AiSourceLanguage.ENGLISH -> "en"
                            AiSourceLanguage.TURKISH -> "tr"
                            AiSourceLanguage.CUSTOM -> customSourceLangCode
                            AiSourceLanguage.AUTO -> null
                        },
                        wavFile = wavFile,
                        wavInfo = wavInfo,
                        vadSegments = vadSegments,
                        workDir = workDir,
                        asrThreads = asrThreads,
                        resolveLocation = ::resolveLoc,
                        ownedHandles = ownedHandles
                    )
                }

                if (resolvedAsr == null) {
                    val missingLabel = when (requestedAsrEngine) {
                        AiAsrEngine.BALBAL_MANAS_TR -> "Balbal-v2-Manas (ONNX)"
                        AiAsrEngine.PARAKEET_ULTRA -> "Parakeet Ultra (INT8)"
                        AiAsrEngine.QWEN3_ASR -> "Qwen3-ASR 0.6B (INT8)"
                        AiAsrEngine.AUTO_ALL -> "Balbal-v2-Manas / Parakeet Ultra / Qwen3-ASR"
                    }
                    sendDone(
                        replyTo,
                        requestId,
                        RemoteAiSubtitleResult(
                            success = false,
                            cancelled = false,
                            elapsedWallSec = wallSec(),
                            errorMessage = s.aiSubErrModelLoadFailed(missingLabel)
                        )
                    )
                    return@launch
                }

                activeAsrLabel = resolvedAsr.engineDisplayName
                detectedSpokenLangCode = resolvedAsr.detectedLangCode
                if (displaySourceTag == "AUTO" && !detectedSpokenLangCode.isNullOrBlank()) {
                    displaySourceTag = detectedSpokenLangCode.uppercase(Locale.US)
                }

                asrUtterances.ensureCapacity(vadSegments.size)
                val pendingAsrGroup = ArrayList<AiSubtitlePlanner.TimedUtterance>(AiSubtitlePlanner.PREVIEW_GROUP_UTTERANCES)
                var asrPreviewSeq = 0
                val stage2StartMs = SystemClock.elapsedRealtime()

                try {
                    for ((idx, seg) in vadSegments.withIndex()) {
                        ensureActive()
                        if (cancelRequested.get()) {
                            sendDone(replyTo, requestId, RemoteAiSubtitleResult(success = false, cancelled = true, elapsedWallSec = wallSec()))
                            return@launch
                        }

                        val clipNum = idx + 1
                        // Feed ASR generous acoustic context padding (+180ms pre / +220ms post)
                        // while refining the subtitle's display timing directly from word timestamps!
                        val audioSliceStartMs = (seg.startMs - 180L).coerceAtLeast(0L)
                        val audioSliceEndMs = (seg.endMs + 220L).coerceAtMost(totalDurationMs)
                        val audioStartSample = (audioSliceStartMs * AiSubtitlePlanner.SAMPLE_RATE_HZ) / 1000L
                        val audioEndSample = (audioSliceEndMs * AiSubtitlePlanner.SAMPLE_RATE_HZ) / 1000L
                        val paddedPcmSlice = readWavPcm16Slice(wavFile, wavInfo, audioStartSample, audioEndSample)
                        if (paddedPcmSlice.size < AiSubtitlePlanner.SAMPLE_RATE_HZ / 6) continue

                        val floatSamples = AiSubtitlePlanner.prepareAsrFloatSamples(
                            pcm16Samples = paddedPcmSlice,
                            minSamples = if (resolvedAsr.engine == AiAsrEngine.BALBAL_MANAS_TR) {
                                BalbalCtcDecoder.MIN_SAMPLES
                            } else {
                                1_600
                            }
                        )
                        val decoded = resolvedAsr.decodeClip(floatSamples)
                        val cleaned = AiSubtitlePlanner.cleanAsrTranscript(decoded.text)
                        if (cleaned != null) {
                            val (finalStartMs, finalEndMs) = when {
                                decoded.explicitStartOffsetMs != null && decoded.explicitEndOffsetMs != null -> {
                                    // Balbal-v2-Manas 40 ms CTC word span
                                    val sMs = (audioSliceStartMs + decoded.explicitStartOffsetMs - 40L)
                                        .coerceIn(audioSliceStartMs, maxOf(audioSliceStartMs, audioSliceEndMs - 250L))
                                    val eMs = (audioSliceStartMs + decoded.explicitEndOffsetMs + 90L)
                                        .coerceIn(sMs + 320L, minOf(audioSliceEndMs, maxOf(seg.endMs + 160L, sMs + 320L)))
                                    sMs to eMs
                                }
                                decoded.timestamps.isNotEmpty() -> {
                                    // Parakeet Ultra: exact per-token TDT timestamps & durations
                                    AiSubtitlePlanner.refineUtteranceBoundsFromTokenTimestamps(
                                        audioSliceStartMs = audioSliceStartMs,
                                        audioSliceEndMs = audioSliceEndMs,
                                        fallbackStartMs = seg.startMs,
                                        fallbackEndMs = seg.endMs,
                                        timestamps = decoded.timestamps,
                                        durations = decoded.durations
                                    )
                                }
                                else -> {
                                    // Qwen3-ASR: tighten display end cleanly on the unpadded PCM16 speech window (in-RAM slice, zero extra disk I/O)
                                    val tightStartSample = (seg.startMs * AiSubtitlePlanner.SAMPLE_RATE_HZ) / 1000L
                                    val tightEndSample = (seg.endMs * AiSubtitlePlanner.SAMPLE_RATE_HZ) / 1000L
                                    val relStart = (tightStartSample - audioStartSample).toInt().coerceIn(0, paddedPcmSlice.size)
                                    val relEnd = (tightEndSample - audioStartSample).toInt().coerceIn(relStart, paddedPcmSlice.size)
                                    val tightPcm = if (relEnd > relStart) {
                                        paddedPcmSlice.copyOfRange(relStart, relEnd)
                                    } else {
                                        paddedPcmSlice
                                    }
                                    AiSubtitlePlanner.tightenCueBoundsWithPcmEnergy(
                                        startMs = seg.startMs,
                                        endMs = seg.endMs,
                                        pcm16Slice = tightPcm
                                    )
                                }
                            }
                            val u = AiSubtitlePlanner.TimedUtterance(
                                startMs = finalStartMs,
                                endMs = finalEndMs,
                                originalText = cleaned,
                                translatedText = null
                            )
                            asrUtterances.add(u)
                            if (!needsTranslation) {
                                pendingAsrGroup.add(u)
                            }
                        }

                        val isLast = idx == vadSegments.lastIndex
                        val emitAsrPreview = !needsTranslation && (
                            pendingAsrGroup.size >= AiSubtitlePlanner.PREVIEW_GROUP_UTTERANCES ||
                                (isLast && pendingAsrGroup.isNotEmpty())
                            )
                        val asrPreviewGroup: AiSubtitlePreviewGroup? = if (emitAsrPreview) {
                            asrPreviewSeq++
                            val firstSeg = pendingAsrGroup.first()
                            val lastSeg = pendingAsrGroup.last()
                            val para = AiSubtitlePlanner.joinLinesIntoPreviewParagraph(
                                pendingAsrGroup.map { it.originalText }
                            )
                            pendingAsrGroup.clear()
                            AiSubtitlePreviewGroup(
                                id = "asr_$asrPreviewSeq",
                                groupNumber = asrPreviewSeq,
                                timeRangeLabel = AiSubtitlePlanner.formatPreviewTimeRange(
                                    firstSeg.startMs / 1000.0,
                                    lastSeg.endMs / 1000.0
                                ),
                                sourceLangCode = displaySourceTag,
                                targetLangCode = null,
                                sourceParagraph = para,
                                translatedParagraph = null,
                                isTranslatedGroup = false
                            )
                        } else null

                        val nowMs = SystemClock.elapsedRealtime()
                        val elapsedSec = ((nowMs - stage2StartMs).coerceAtLeast(200L)) / 1000.0
                        val doneMediaSec = (seg.endMs / 1000.0).coerceAtMost(effectiveTotalDurationSec)
                        val speedFactor = (doneMediaSec / elapsedSec).takeIf { it.isFinite() && it > 0.01 }
                        val pct = ((clipNum * 100) / vadSegments.size.coerceAtLeast(1)).coerceIn(1, 99)

                        sendProgress(
                            replyTo,
                            requestId,
                            RemoteAiProgressUpdate(
                                stage = AiSubtitleStage.TRANSCRIBING,
                                stepIndex = 2,
                                totalSteps = totalSteps,
                                percent = pct,
                                detailMessage = s.aiSubStageAsrProcessing(clipNum, vadSegments.size),
                                activeEngineLabel = activeAsrLabel,
                                processedTimeSec = doneMediaSec,
                                totalDurationSec = effectiveTotalDurationSec,
                                speedFactor = speedFactor,
                                elapsedWallSec = wallSec(),
                                processedUnits = clipNum,
                                totalUnits = vadSegments.size,
                                detectedLanguage = displaySourceTag.takeUnless { it == "AUTO" },
                                translatedTargetLanguage = displayTargetTag,
                                liveCpuStatus = runCatching {
                                    cpuBooster.sampleLiveCpuStatusCached(nowMs)
                                }.getOrNull(),
                                newPreviewGroup = asrPreviewGroup
                            )
                        )
                    }
                } finally {
                    // Always free ASR engine RAM BEFORE loading Hy-MT3-1.8B!
                    runCatching { resolvedAsr.close() }
                    runCatching { wavFile.delete() }
                }

                ensureActive()
                if (asrUtterances.isEmpty()) {
                    sendDone(
                        replyTo,
                        requestId,
                        RemoteAiSubtitleResult(
                            success = false,
                            cancelled = false,
                            elapsedWallSec = wallSec(),
                            errorMessage = s.aiSubErrNoSpeechFound
                        )
                    )
                    return@launch
                }

                // Resolve concrete target language for AUTO output rule (English -> Turkish, else -> English)
                if (detectedSpokenLangCode.isNullOrBlank() && resolvedAsr.engine == AiAsrEngine.PARAKEET_ULTRA) {
                    val sampleCombined = asrUtterances.take(6).joinToString(" ") { it.originalText }
                    detectedSpokenLangCode = if (AiSubtitlePlanner.looksLikeEnglishText(sampleCombined)) "en" else "eu"
                }
                if (displaySourceTag == "AUTO" && !detectedSpokenLangCode.isNullOrBlank()) {
                    displaySourceTag = detectedSpokenLangCode.uppercase(Locale.US)
                }
                }
                val concreteTargetLangCode: String? = when (targetLangCode) {
                    null -> null
                    AiSubtitlePlanner.AUTO_TARGET_EN_TO_TR_ELSE_EN ->
                        AiSubtitlePlanner.resolveAutoTargetForDetectedLang(detectedSpokenLangCode)
                    else -> targetLangCode
                }
                if (!concreteTargetLangCode.isNullOrBlank()) {
                    displayTargetTag = concreteTargetLangCode.uppercase(Locale.US)
                }

                // =========================================================================
                // STAGE 3 (if translating): Tencent Hy-MT3-1.8B INT8 (LiteRT-LM GPU OpenCL)
                //   Official Tencent Delimiters batching (1-4 lines/call, prefill_128 optimal,
                //   zero default system prompt) with automatic single-line fallback.
                // =========================================================================
                val finalTimedUtterances: List<AiSubtitlePlanner.TimedUtterance>
                var finalStamps = asrStamps

                val effectiveNeedsTranslation = if (isDirectSubtitleTranslation) {
                    !concreteTargetLangCode.isNullOrBlank()
                } else {
                    needsTranslation && !concreteTargetLangCode.isNullOrBlank() &&
                        !concreteTargetLangCode.equals(detectedSpokenLangCode, ignoreCase = true)
                }
                val effectiveTotalSteps = if (isDirectSubtitleTranslation) 1 else if (effectiveNeedsTranslation) 3 else 2
                val stage3StepIndex = if (isDirectSubtitleTranslation) 1 else 3
                val effectiveDisplayTargetTag = if (effectiveNeedsTranslation) displayTargetTag else null

                if (!effectiveNeedsTranslation) {
                    finalTimedUtterances = asrUtterances
                } else {
                    sendProgress(
                        replyTo,
                        requestId,
                        RemoteAiProgressUpdate(
                            stage = AiSubtitleStage.TRANSLATING,
                            stepIndex = stage3StepIndex,
                            totalSteps = effectiveTotalSteps,
                            percent = 0,
                            detailMessage = s.aiSubStageLoadingGemma(AiSubtitleStack.translatorModel.displayName),
                            activeEngineLabel = activeAsrLabel,
                            processedTimeSec = 0.0,
                            totalDurationSec = effectiveTotalDurationSec,
                            elapsedWallSec = wallSec(),
                            processedUnits = 0,
                            totalUnits = asrUtterances.size,
                            detectedLanguage = displaySourceTag.takeUnless { it == "AUTO" || it == "SUB" },
                            translatedTargetLanguage = effectiveDisplayTargetTag,
                            liveCpuStatus = runCatching {
                                cpuBooster.sampleLiveCpuStatusCached(SystemClock.elapsedRealtime())
                            }.getOrNull()
                        )
                    )

                    val gemmaLoc = resolveLoc(AiSubtitleStack.translatorModel)
                    val gemmaHandle = gemmaLoc?.let { resolveModelPathHandle(it, workDir, AiSubtitleStack.translatorModel.fileName) }
                    if (gemmaHandle == null) {
                        sendDone(
                            replyTo,
                            requestId,
                            RemoteAiSubtitleResult(
                                success = false,
                                cancelled = false,
                                elapsedWallSec = wallSec(),
                                errorMessage = s.aiSubErrModelMissing(AiSubtitleStack.translatorModel.displayName)
                            )
                        )
                        return@launch
                    }
                    ownedHandles.add(gemmaHandle)

                    val gpuCacheDir = File(applicationContext.cacheDir, "litertlm_gpu_cache").apply { mkdirs() }
                    gemmaEngineBundle = runWithHeartbeat(
                        onTick = tick@{
                            if (activeRequestId.get() != requestId) return@tick
                            sendProgress(
                                replyTo,
                                requestId,
                                RemoteAiProgressUpdate(
                                    stage = AiSubtitleStage.TRANSLATING,
                                    stepIndex = stage3StepIndex,
                                    totalSteps = effectiveTotalSteps,
                                    percent = 1,
                                    detailMessage = s.aiSubStageLoadingGemma(AiSubtitleStack.translatorModel.displayName),
                                    activeEngineLabel = activeAsrLabel,
                                    processedTimeSec = 0.0,
                                    totalDurationSec = effectiveTotalDurationSec,
                                    elapsedWallSec = wallSec(),
                                    processedUnits = 0,
                                    totalUnits = asrUtterances.size,
                                    detectedLanguage = displaySourceTag.takeUnless { it == "AUTO" || it == "SUB" },
                                    translatedTargetLanguage = effectiveDisplayTargetTag,
                                    liveCpuStatus = runCatching {
                                        cpuBooster.sampleLiveCpuStatusCached(SystemClock.elapsedRealtime())
                                    }.getOrNull()
                                )
                            )
                        }
                    ) {
                        initializeTextOnlyGemmaWithFallback(
                            modelHandle = gemmaHandle,
                            gpuCacheDir = gpuCacheDir,
                            totalCpus = totalCpus
                        )
                    }

                    val activeEngine = gemmaEngineBundle
                    if (activeEngine == null) {
                        sendDone(
                            replyTo,
                            requestId,
                            RemoteAiSubtitleResult(
                                success = false,
                                cancelled = false,
                                elapsedWallSec = wallSec(),
                                errorMessage = s.aiSubErrModelLoadFailed(AiSubtitleStack.translatorModel.displayName)
                            )
                        )
                        return@launch
                    }

                    finalStamps = ActivePerformanceStamps.resolveForGemmaPipeline(
                        usedGpuBackend = activeEngine.usedGpu,
                        usedMtp = false,
                        usedTenVad = usedSileroVad,
                        cpuSimd = simd,
                        scudoLazyDecayActive = NativeCpuAffinity.isLoaded,
                        isTranslationPhase = true,
                        usedOnnxAsr = !isDirectSubtitleTranslation,
                        usedSmartTurnV3 = usedSmartTurnV3
                    )

                    val resolvedTargetCode = requireNotNull(concreteTargetLangCode)
                    val cleanCustomPrompt = customSystemPrompt?.trim()?.takeIf { it.isNotEmpty() }
                    val (resolvedStyleLabel, resolvedCustomPrompt) = AiSubtitlePlanner
                        .resolveEffectiveStyleAndCustomPrompt(translationStyle, cleanCustomPrompt)
                    val hasEffectiveCustomPrompt = resolvedCustomPrompt != null
                    val activeInstructionHint = resolvedCustomPrompt ?: resolvedStyleLabel

                    // Hy-MT3-1.8B LiteRT-LM official optimal config:
                    // - Greedy decoding: temperature = 0.0, topK = 1 (54.32 chrF++ on Snapdragon/Pixel, fastest)
                    // - prefillPrefaceOnInit = false & NO systemInstruction (official card: no default system_prompt)
                    // - Fresh single-turn conversation per prefill_128-sized Delimiters batch (no [Background Information])
                    // - Tencent official repetitionPenalty = 1.05 engaged only on repetition-loop retries
                    val baseSampler = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0)
                    val retryRepetitionPenalty = RepetitionPenaltyConfig(repetitionPenalty = 1.05f, windowSize = 64)
                    val specOff = SpeculativeDecodingConfig(mode = SpeculativeDecodingMode.OFF)

                    val translatedList = ArrayList<AiSubtitlePlanner.TimedUtterance>(asrUtterances.size)
                    val pendingTrGroup = ArrayList<AiSubtitlePlanner.TimedUtterance>(AiSubtitlePlanner.PREVIEW_GROUP_UTTERANCES)
                    var trPreviewSeq = 0
                    var cumulativeApproxTokens = 0L
                    var sentInitialStage3Stamps = true
                    val stage3StartMs = SystemClock.elapsedRealtime()

                    // Signal immediately once Hy-MT3 finishes loading so Stage 3 visibly advances past 1%
                    // and displays live GPU/CPU engine stamps while Batch 1 runs.
                    sendProgress(
                        replyTo,
                        requestId,
                        RemoteAiProgressUpdate(
                            stage = AiSubtitleStage.TRANSLATING,
                            stepIndex = stage3StepIndex,
                            totalSteps = effectiveTotalSteps,
                            percent = 2,
                            detailMessage = s.aiSubStageGemmaFirstBatch(AiSubtitleStack.translatorModel.displayName),
                            activeEngineLabel = activeAsrLabel,
                            processedTimeSec = 0.0,
                            totalDurationSec = effectiveTotalDurationSec,
                            elapsedWallSec = wallSec(),
                            processedUnits = 0,
                            totalUnits = asrUtterances.size,
                            detectedLanguage = displaySourceTag.takeUnless { it == "AUTO" },
                            translatedTargetLanguage = effectiveDisplayTargetTag,
                            liveCpuStatus = runCatching {
                                cpuBooster.sampleLiveCpuStatusCached(stage3StartMs)
                            }.getOrNull(),
                            activeEngineStamps = finalStamps
                        )
                    )

                    fun runHyMt3Query(
                        userPrompt: String,
                        maxOutTokens: Int,
                        useRepetitionPenalty: Boolean = false
                    ): String {
                        val cfg = ConversationConfig(
                            samplerConfig = baseSampler,
                            prefillPrefaceOnInit = false,
                            maxOutputToken = maxOutTokens,
                            speculativeDecodingConfig = specOff
                        )
                        val conv = activeEngine.engine.createConversation(cfg)
                        activeConversationRef.set(conv)
                        return try {
                            val contents = Contents.of(Content.Text(userPrompt))
                            val responseMsg = if (useRepetitionPenalty) {
                                try {
                                    conv.sendMessage(
                                        contents = contents,
                                        repetitionPenaltyConfig = retryRepetitionPenalty,
                                        maxOutputToken = maxOutTokens
                                    )
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    conv.sendMessage(
                                        contents = contents,
                                        maxOutputToken = maxOutTokens
                                    )
                                }
                            } else {
                                conv.sendMessage(
                                    contents = contents,
                                    maxOutputToken = maxOutTokens
                                )
                            }
                            responseMsg.contents.toString()
                        } finally {
                            activeConversationRef.compareAndSet(conv, null)
                            runCatching { if (conv.isAlive) conv.close() }
                        }
                    }

                    fun translateSingleClean(uttIdx: Int): String {
                        val utt = asrUtterances[uttIdx]
                        val maxOut = AiSubtitlePlanner.computeHyMt3MaxOutputTokens(utt.originalText.length, 1)

                        // Attempt 1: Pure isolated official prompt (NEVER emits [Background Information]!)
                        val primaryPrompt = AiSubtitlePlanner.buildHyMt3OfficialSinglePrompt(
                            targetLangCode = resolvedTargetCode,
                            sourceText = utt.originalText,
                            style = translationStyle,
                            customUserPrompt = cleanCustomPrompt,
                            detectedSourceLangCode = detectedSpokenLangCode,
                            previousLineForContext = null
                        )
                        val raw1 = try {
                            runHyMt3Query(primaryPrompt, maxOut, useRepetitionPenalty = false)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            ""
                        }
                        if (raw1.isNotBlank()) {
                            cumulativeApproxTokens += (raw1.length / 3.5).toLong().coerceAtLeast(1L)
                        }
                        val parsed1 = AiSubtitlePlanner.parseGemmaTranslationResponse(raw1)
                        val looped1 = parsed1 != null && AiSubtitlePlanner.isSuspectedRepetitionLoop(parsed1, utt.originalText)
                        val valid1 = parsed1 != null &&
                            !looped1 &&
                            !AiSubtitlePlanner.isSuspectedPromptOrContextLeak(
                                translatedText = parsed1,
                                sourceText = utt.originalText,
                                activeInstructionText = activeInstructionHint
                            )
                        if (valid1) {
                            return parsed1
                        }

                        // Attempt 2: Minimal official Default Translation prompt (zero style/custom/background)
                        // with Tencent's official 1.05 repetition penalty when Attempt 1 hit a repetition loop.
                        val minimalPrompt = AiSubtitlePlanner.buildHyMt3OfficialSinglePrompt(
                            targetLangCode = resolvedTargetCode,
                            sourceText = utt.originalText,
                            style = AiTranslationStyle.NATURAL_DAILY,
                            customUserPrompt = null,
                            detectedSourceLangCode = detectedSpokenLangCode,
                            previousLineForContext = null
                        )
                        val raw2 = try {
                            runHyMt3Query(minimalPrompt, maxOut, useRepetitionPenalty = looped1)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            ""
                        }
                        if (raw2.isNotBlank()) {
                            cumulativeApproxTokens += (raw2.length / 3.5).toLong().coerceAtLeast(1L)
                        }
                        val parsed2 = AiSubtitlePlanner.parseGemmaTranslationResponse(raw2)
                        val valid2 = parsed2 != null &&
                            !AiSubtitlePlanner.isSuspectedRepetitionLoop(parsed2, utt.originalText) &&
                            !AiSubtitlePlanner.isSuspectedPromptOrContextLeak(
                                translatedText = parsed2,
                                sourceText = utt.originalText,
                                activeInstructionText = activeInstructionHint
                            )
                        if (valid2) {
                            return parsed2
                        }

                        // Strict zero-leak guarantee: never return an unvalidated or leaked model output
                        return utt.originalText
                    }

                    val plannedBatches = AiSubtitlePlanner.planHyMt3ExecutionBatches(
                        utterances = asrUtterances,
                        style = translationStyle,
                        customUserPrompt = cleanCustomPrompt
                    )
                    var consecutiveBatchParseFailures = 0

                    for (plannedBatch in plannedBatches) {
                        ensureActive()
                        if (cancelRequested.get()) {
                            sendDone(replyTo, requestId, RemoteAiSubtitleResult(success = false, cancelled = true, elapsedWallSec = wallSec()))
                            return@launch
                        }

                        val batchIndices = plannedBatch.targetIndices
                        val anchorIdx = plannedBatch.contextAnchorIndex
                        val batchLines = batchIndices.map { asrUtterances[it].originalText }
                        var batchTranslations: List<String>? = null
                        val batchCircuitTripped = (hasEffectiveCustomPrompt && consecutiveBatchParseFailures >= 2) ||
                            consecutiveBatchParseFailures >= 3

                        // Path A: Selective 1-cue Delimiters overlap anchor (solo trailing cues or
                        // mid-sentence batch splits) — full dialogue context with zero [Background Information]
                        if (anchorIdx != null && !batchCircuitTripped) {
                            val anchoredLines = ArrayList<String>(batchLines.size + 1).apply {
                                add(asrUtterances[anchorIdx].originalText)
                                addAll(batchLines)
                            }
                            val anchoredChars = anchoredLines.sumOf { it.length }
                            val anchoredMaxOut = AiSubtitlePlanner.computeHyMt3MaxOutputTokens(
                                anchoredChars,
                                anchoredLines.size
                            )
                            val anchoredPrompt = AiSubtitlePlanner.buildHyMt3OfficialBatchPrompt(
                                targetLangCode = resolvedTargetCode,
                                sourceLines = anchoredLines,
                                style = translationStyle,
                                customUserPrompt = cleanCustomPrompt,
                                detectedSourceLangCode = detectedSpokenLangCode
                            )
                            val rawAnchored = try {
                                runHyMt3Query(anchoredPrompt, anchoredMaxOut)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                if (cancelRequested.get()) {
                                    sendDone(replyTo, requestId, RemoteAiSubtitleResult(success = false, cancelled = true, elapsedWallSec = wallSec()))
                                    return@launch
                                }
                                ""
                            }
                            if (rawAnchored.isNotBlank()) {
                                cumulativeApproxTokens += (rawAnchored.length / 3.5).toLong().coerceAtLeast(1L)
                            }
                            val parsedAnchored = AiSubtitlePlanner.parseHyMt3BatchResponse(
                                rawOutput = rawAnchored,
                                expectedCount = anchoredLines.size,
                                sourceLines = anchoredLines,
                                activeInstructionText = activeInstructionHint
                            )
                            if (parsedAnchored != null) {
                                batchTranslations = parsedAnchored.drop(1)
                                consecutiveBatchParseFailures = 0
                            }
                        }

                        // Path B: Standard official Delimiters batch (2–4 cues inside prefill_128)
                        if (batchTranslations == null && batchIndices.size > 1 && !batchCircuitTripped) {
                            val totalChars = batchLines.sumOf { it.length }
                            val maxOut = AiSubtitlePlanner.computeHyMt3MaxOutputTokens(totalChars, batchIndices.size)
                            val batchPrompt = AiSubtitlePlanner.buildHyMt3OfficialBatchPrompt(
                                targetLangCode = resolvedTargetCode,
                                sourceLines = batchLines,
                                style = translationStyle,
                                customUserPrompt = cleanCustomPrompt,
                                detectedSourceLangCode = detectedSpokenLangCode
                            )
                            val rawBatch = try {
                                runHyMt3Query(batchPrompt, maxOut)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                if (cancelRequested.get()) {
                                    sendDone(replyTo, requestId, RemoteAiSubtitleResult(success = false, cancelled = true, elapsedWallSec = wallSec()))
                                    return@launch
                                }
                                ""
                            }
                            if (rawBatch.isNotBlank()) {
                                cumulativeApproxTokens += (rawBatch.length / 3.5).toLong().coerceAtLeast(1L)
                            }
                            batchTranslations = AiSubtitlePlanner.parseHyMt3BatchResponse(
                                rawOutput = rawBatch,
                                expectedCount = batchIndices.size,
                                sourceLines = batchLines,
                                activeInstructionText = activeInstructionHint
                            )
                            if (batchTranslations != null) {
                                consecutiveBatchParseFailures = 0
                            } else {
                                consecutiveBatchParseFailures++
                            }
                        }

                        // Path C: Clean isolated single-line fallback (zero [Background Information])
                        val resolvedLines: List<String> = if (batchTranslations != null) {
                            batchTranslations
                        } else {
                            val fallbackList = ArrayList<String>(batchIndices.size)
                            for ((localIdx, uIdx) in batchIndices.withIndex()) {
                                ensureActive()
                                if (cancelRequested.get()) {
                                    sendDone(replyTo, requestId, RemoteAiSubtitleResult(success = false, cancelled = true, elapsedWallSec = wallSec()))
                                    return@launch
                                }
                                fallbackList.add(translateSingleClean(uIdx))
                                if (batchIndices.size > 1 && localIdx < batchIndices.lastIndex) {
                                    val subDone = uIdx + 1
                                    val subNowMs = SystemClock.elapsedRealtime()
                                    val subElapsedSec = ((subNowMs - stage3StartMs).coerceAtLeast(200L)) / 1000.0
                                    val subMediaSec = (asrUtterances[uIdx].endMs / 1000.0).coerceAtMost(effectiveTotalDurationSec)
                                    val subPct = ((subDone * 100) / asrUtterances.size.coerceAtLeast(1)).coerceIn(2, 99)
                                    val subTokPerSec = if (cumulativeApproxTokens >= 4L) {
                                        (cumulativeApproxTokens.toDouble() / subElapsedSec).takeIf { it.isFinite() && it >= 0.5 }
                                    } else null
                                    sendProgress(
                                        replyTo,
                                        requestId,
                                        RemoteAiProgressUpdate(
                                            stage = AiSubtitleStage.TRANSLATING,
                                            stepIndex = stage3StepIndex,
                                            totalSteps = effectiveTotalSteps,
                                            percent = subPct,
                                            detailMessage = s.aiSubStageGemmaProcessing(subDone, asrUtterances.size),
                                            activeEngineLabel = activeAsrLabel,
                                            processedTimeSec = subMediaSec,
                                            totalDurationSec = effectiveTotalDurationSec,
                                            speedFactor = (subMediaSec / subElapsedSec).takeIf { it.isFinite() && it > 0.01 },
                                            tokensPerSec = subTokPerSec,
                                            elapsedWallSec = wallSec(),
                                            processedUnits = subDone,
                                            totalUnits = asrUtterances.size,
                                            detectedLanguage = displaySourceTag.takeUnless { it == "AUTO" },
                                            translatedTargetLanguage = effectiveDisplayTargetTag,
                                            liveCpuStatus = runCatching {
                                                cpuBooster.sampleLiveCpuStatusCached(subNowMs)
                                            }.getOrNull()
                                        )
                                    )
                                }
                            }
                            fallbackList
                        }

                        var previewGroup: AiSubtitlePreviewGroup? = null
                        for (pos in batchIndices.indices) {
                            val uIdx = batchIndices[pos]
                            val utt = asrUtterances[uIdx]
                            val timed = utt.copy(translatedText = resolvedLines[pos])
                            translatedList.add(timed)
                            pendingTrGroup.add(timed)
                        }

                        val lastBatchUttIdx = batchIndices.last()
                        val lastBatchUtt = asrUtterances[lastBatchUttIdx]
                        val lineNum = lastBatchUttIdx + 1
                        val isLast = lastBatchUttIdx == asrUtterances.lastIndex
                        val emitPreview = pendingTrGroup.size >= AiSubtitlePlanner.PREVIEW_GROUP_UTTERANCES ||
                            (isLast && pendingTrGroup.isNotEmpty())
                        if (emitPreview) {
                            trPreviewSeq++
                            val firstSeg = pendingTrGroup.first()
                            val lastSeg = pendingTrGroup.last()
                            val trgPara = AiSubtitlePlanner.joinLinesIntoPreviewParagraph(
                                pendingTrGroup.map { it.finalText }
                            )
                            pendingTrGroup.clear()
                            previewGroup = AiSubtitlePreviewGroup(
                                id = "hymt3_$trPreviewSeq",
                                groupNumber = trPreviewSeq,
                                timeRangeLabel = AiSubtitlePlanner.formatPreviewTimeRange(
                                    firstSeg.startMs / 1000.0,
                                    lastSeg.endMs / 1000.0
                                ),
                                sourceLangCode = displaySourceTag,
                                targetLangCode = effectiveDisplayTargetTag,
                                sourceParagraph = trgPara,
                                translatedParagraph = trgPara,
                                isTranslatedGroup = true
                            )
                        }

                        val nowMs = SystemClock.elapsedRealtime()
                        val elapsedSec = ((nowMs - stage3StartMs).coerceAtLeast(200L)) / 1000.0
                        val doneMediaSec = (lastBatchUtt.endMs / 1000.0).coerceAtMost(effectiveTotalDurationSec)
                        val speedFactor = (doneMediaSec / elapsedSec).takeIf { it.isFinite() && it > 0.01 }
                        val tokPerSec = if (cumulativeApproxTokens >= 4L) {
                            (cumulativeApproxTokens.toDouble() / elapsedSec).takeIf { it.isFinite() && it >= 0.5 }
                        } else null
                        val pct = ((lineNum * 100) / asrUtterances.size.coerceAtLeast(1)).coerceIn(2, 99)

                        val stampsNow = if (!sentInitialStage3Stamps) {
                            sentInitialStage3Stamps = true
                            finalStamps
                        } else null

                        sendProgress(
                            replyTo,
                            requestId,
                            RemoteAiProgressUpdate(
                                stage = AiSubtitleStage.TRANSLATING,
                                stepIndex = stage3StepIndex,
                                totalSteps = effectiveTotalSteps,
                                percent = pct,
                                detailMessage = s.aiSubStageGemmaProcessing(lineNum, asrUtterances.size),
                                activeEngineLabel = activeAsrLabel,
                                processedTimeSec = doneMediaSec,
                                totalDurationSec = effectiveTotalDurationSec,
                                speedFactor = speedFactor,
                                tokensPerSec = tokPerSec,
                                elapsedWallSec = wallSec(),
                                processedUnits = lineNum,
                                totalUnits = asrUtterances.size,
                                detectedLanguage = displaySourceTag.takeUnless { it == "AUTO" },
                                translatedTargetLanguage = effectiveDisplayTargetTag,
                                liveCpuStatus = runCatching {
                                    cpuBooster.sampleLiveCpuStatusCached(nowMs)
                                }.getOrNull(),
                                newPreviewGroup = previewGroup,
                                activeEngineStamps = stampsNow
                            )
                        )
                    }
                    finalTimedUtterances = translatedList
                }

                ensureActive()

                val finalCues = AiSubtitlePlanner.postProcessTimedUtterances(
                    utterances = finalTimedUtterances,
                    mediaDurationSec = mediaDurationSec
                )
                if (finalCues.isEmpty()) {
                    sendDone(
                        replyTo,
                        requestId,
                        RemoteAiSubtitleResult(
                            success = false,
                            cancelled = false,
                            elapsedWallSec = wallSec(),
                            errorMessage = s.aiSubErrNoSpeechFound
                        )
                    )
                    return@launch
                }

                val outFile = File(applicationContext.cacheDir, "fflab_ai_sub_${System.currentTimeMillis()}.srt")
                outFile.writeText(SubtitleParser.toSrt(finalCues), Charsets.UTF_8)

                sendProgress(
                    replyTo,
                    requestId,
                    RemoteAiProgressUpdate(
                        stage = AiSubtitleStage.COMPLETED,
                        stepIndex = effectiveTotalSteps,
                        totalSteps = effectiveTotalSteps,
                        percent = 100,
                        detailMessage = s.aiSubStageDone(finalCues.size),
                        activeEngineLabel = activeAsrLabel,
                        processedTimeSec = effectiveTotalDurationSec,
                        totalDurationSec = effectiveTotalDurationSec,
                        elapsedWallSec = wallSec(),
                        processedUnits = finalCues.size,
                        totalUnits = finalCues.size,
                        detectedLanguage = displaySourceTag.takeUnless { it == "AUTO" },
                        translatedTargetLanguage = effectiveDisplayTargetTag,
                        liveCpuStatus = runCatching {
                            cpuBooster.sampleLiveCpuStatusCached(SystemClock.elapsedRealtime())
                        }.getOrNull(),
                        activeEngineStamps = finalStamps
                    )
                )
                sendDone(
                    replyTo,
                    requestId,
                    RemoteAiSubtitleResult(
                        success = true,
                        cancelled = false,
                        resultSrtFilePath = outFile.absolutePath,
                        detectedLanguage = displaySourceTag.takeUnless { it == "AUTO" },
                        translatedTargetLanguage = effectiveDisplayTargetTag,
                        cueCount = finalCues.size,
                        elapsedWallSec = wallSec()
                    )
                )
            } catch (ce: CancellationException) {
                sendDone(replyTo, requestId, RemoteAiSubtitleResult(success = false, cancelled = true, elapsedWallSec = wallSec()))
                throw ce
            } catch (t: Throwable) {
                sendDone(
                    replyTo,
                    requestId,
                    RemoteAiSubtitleResult(
                        success = false,
                        cancelled = false,
                        elapsedWallSec = wallSec(),
                        errorMessage = t.message?.trim().orEmpty().ifBlank { t.javaClass.simpleName }
                    )
                )
            } finally {
                activeConversationRef.getAndSet(null)?.let { conv ->
                    runCatching { if (conv.isAlive) conv.close() }
                }
                runCatching { gemmaEngineBundle?.engine?.close() }
                ownedHandles.forEach { runCatching { it.close() } }
                runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
                runCatching { cpuBooster.stop() }
                runCatching { workDir.deleteRecursively() }
                preloadedSubtitlesPath?.let { runCatching { File(it).delete() } }
                activeRequestId.compareAndSet(requestId, 0)
            }
        }
        activeJob.set(job)
    }

    private data class DecodedAsrClip(
        val text: String,
        val lang: String,
        val timestamps: FloatArray,
        val durations: FloatArray,
        val explicitStartOffsetMs: Long? = null,
        val explicitEndOffsetMs: Long? = null
    )

    private interface ActiveAsrSession : AutoCloseable {
        val engine: AiAsrEngine
        val engineDisplayName: String
        val detectedLangCode: String?
        fun decodeClip(floatSamples: FloatArray): DecodedAsrClip
    }

    private class SherpaAsrSession(
        override val engine: AiAsrEngine,
        private val recognizer: OfflineRecognizer,
        override val engineDisplayName: String,
        override var detectedLangCode: String?,
        var streamLanguageOption: String? = null
    ) : ActiveAsrSession {
        override fun decodeClip(floatSamples: FloatArray): DecodedAsrClip {
            return runCatching {
                val stream = recognizer.createStream()
                try {
                    val langOpt = streamLanguageOption
                    if (!langOpt.isNullOrBlank()) {
                        runCatching { stream.setOption("language", langOpt) }
                    }
                    stream.acceptWaveform(floatSamples, AiSubtitlePlanner.SAMPLE_RATE_HZ)
                    recognizer.decode(stream)
                    val res = recognizer.getResult(stream)
                    DecodedAsrClip(
                        text = res.text,
                        lang = res.lang,
                        timestamps = res.timestamps,
                        durations = res.durations
                    )
                } finally {
                    runCatching { stream.release() }
                }
            }.getOrElse {
                DecodedAsrClip("", "", FloatArray(0), FloatArray(0))
            }
        }

        override fun close() {
            runCatching { recognizer.release() }
        }
    }

    /**
     * Native ONNX Runtime session for `erayyapagci/balbal-v2-manas` (`onnx/model-plain.onnx` +
     * `onnx/model-plain.onnx.data`, standard ONNX ops only, zero custom ops).
     * Accepts raw 16 kHz float32 audio `[1, N]` (`N >= 4000`) and decodes CTC log-probs `[T, 2049]`
     * into punctuated Turkish text with exact 40 ms frame boundaries.
     */
    private class BalbalOnnxAsrSession(
        private val env: OrtEnvironment,
        private val session: OrtSession,
        private val options: OrtSession.SessionOptions,
        private val vocab: List<String>,
        override val engineDisplayName: String = "Balbal-v2-Manas",
        override val detectedLangCode: String? = "tr"
    ) : ActiveAsrSession {
        override val engine: AiAsrEngine = AiAsrEngine.BALBAL_MANAS_TR
        private val inputName: String = session.inputNames.firstOrNull() ?: "audio"

        override fun decodeClip(floatSamples: FloatArray): DecodedAsrClip {
            return runCatching {
                val audio = if (floatSamples.size >= BalbalCtcDecoder.MIN_SAMPLES) {
                    floatSamples
                } else {
                    FloatArray(BalbalCtcDecoder.MIN_SAMPLES).also { dst ->
                        System.arraycopy(floatSamples, 0, dst, 0, floatSamples.size)
                    }
                }
                val shape = longArrayOf(1L, audio.size.toLong())
                val inputTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(audio), shape)
                var result: OrtSession.Result? = null
                try {
                    result = session.run(mapOf(inputName to inputTensor))
                    val rawOut = result[0].value
                    val frames: Array<FloatArray> = extractBalbalLogProbFrames(rawOut)
                    if (frames.isEmpty()) {
                        DecodedAsrClip("", "tr", FloatArray(0), FloatArray(0))
                    } else {
                        val decoded = BalbalCtcDecoder.decodeLogProbs(frames, vocab)
                        DecodedAsrClip(
                            text = decoded.text,
                            lang = "tr",
                            timestamps = FloatArray(0),
                            durations = FloatArray(0),
                            explicitStartOffsetMs = if (decoded.firstFrame >= 0) decoded.startOffsetMs else null,
                            explicitEndOffsetMs = if (decoded.lastFrame >= 0) decoded.endOffsetMs else null
                        )
                    }
                } finally {
                    runCatching { result?.close() }
                    runCatching { inputTensor.close() }
                }
            }.getOrElse {
                DecodedAsrClip("", "tr", FloatArray(0), FloatArray(0))
            }
        }

        override fun close() {
            runCatching { session.close() }
            runCatching { options.close() }
        }

        @Suppress("UNCHECKED_CAST")
        private fun extractBalbalLogProbFrames(rawValue: Any?): Array<FloatArray> {
            return when (rawValue) {
                is Array<*> -> {
                    val first = rawValue.firstOrNull()
                    when (first) {
                        is FloatArray -> rawValue as Array<FloatArray>
                        is Array<*> -> (first as? Array<FloatArray>) ?: emptyArray()
                        else -> emptyArray()
                    }
                }
                else -> emptyArray()
            }
        }
    }

    /**
     * Loads the exact specialist ASR engine for [requestedEngine]:
     * - `BALBAL_MANAS_TR`: `erayyapagci/balbal-v2-manas` (ONNX Runtime plain + 40 ms CTC)
     * - `PARAKEET_ULTRA`: `moondream/parakeet-ultra` (Sherpa-ONNX INT8 TDT, CC BY 4.0)
     * - `QWEN3_ASR`: `Qwen3-ASR-0.6B` (Sherpa-ONNX INT8, Apache 2.0)
     * - `AUTO_ALL`: probes at most 1 model in RAM at a time:
     *   1. Parakeet Ultra -> if clear English (`en`), keeps it (0 extra loads).
     *   2. Balbal-v2-Manas -> compares Turkish vs Parakeet; keeps Balbal for Turkish (`tr`).
     *   3. Qwen3-ASR 0.6B -> detects Asian/MENA scripts; else reloads Parakeet Ultra (`eu`).
     */
    private fun initializeSpecialistAsrSession(
        requestedEngine: AiAsrEngine,
        explicitSourceLangCode: String?,
        wavFile: File,
        wavInfo: WavDataRegion,
        vadSegments: List<AiSubtitlePlanner.VadSpeechSegment>,
        workDir: File,
        asrThreads: Int,
        resolveLocation: (AiModelSpec) -> String?,
        ownedHandles: MutableList<ResolvedModelHandle>
    ): ActiveAsrSession? {
        return when (requestedEngine) {
            AiAsrEngine.BALBAL_MANAS_TR -> {
                loadBalbalManasSession(workDir, asrThreads, resolveLocation, ownedHandles)
            }
            AiAsrEngine.PARAKEET_ULTRA -> {
                loadParakeetUltraSession(
                    workDir = workDir,
                    asrThreads = asrThreads,
                    detectedLang = explicitSourceLangCode ?: "en",
                    resolveLocation = resolveLocation,
                    ownedHandles = ownedHandles
                )
            }
            AiAsrEngine.QWEN3_ASR -> {
                val langOpt = AiSubtitlePlanner.resolveQwen3AsrLanguageOption(explicitSourceLangCode)
                loadQwen3AsrSession(
                    workDir = workDir,
                    asrThreads = asrThreads,
                    detectedLang = explicitSourceLangCode,
                    streamLanguageOption = langOpt,
                    resolveLocation = resolveLocation,
                    ownedHandles = ownedHandles
                )
            }
            AiAsrEngine.AUTO_ALL -> {
                val probeClips = selectAutoProbeClips(wavFile, wavInfo, vadSegments)
                if (probeClips.isEmpty()) {
                    return loadQwen3AsrSession(workDir, asrThreads, null, null, resolveLocation, ownedHandles)
                        ?: loadBalbalManasSession(workDir, asrThreads, resolveLocation, ownedHandles)
                        ?: loadParakeetUltraSession(workDir, asrThreads, "en", resolveLocation, ownedHandles)
                }

                // Probe 1 (Specialist-Priority): Run Qwen3-ASR 0.6B FIRST across stratified clips.
                // Because Qwen3-ASR natively understands Asian/MENA, Turkish, AND English, any clip
                // containing Asian/MENA or Turkish speech immediately routes to Qwen3-ASR or
                // Balbal-v2-Manas even when the video also contains English words/intros (preventing
                // Parakeet Ultra from ever hijacking bilingual Japanese/Korean/Chinese/Turkish videos).
                var qwenDecision: AiSubtitlePlanner.QwenAutoProbeDecision? = null
                var qwenFallbackSample = ""
                val qwenSession = loadQwen3AsrSession(workDir, asrThreads, null, null, resolveLocation, ownedHandles)
                if (qwenSession != null) {
                    val clipResults = ArrayList<Pair<String?, String>>(probeClips.size)
                    val sampleSb = StringBuilder()
                    for (clip in probeClips) {
                        val decoded = qwenSession.decodeClip(clip)
                        val code = AiSubtitlePlanner.extractQwen3DetectedLangCode(decoded.lang, decoded.text)
                        val cleaned = AiSubtitlePlanner.cleanAsrTranscript(decoded.text).orEmpty()
                        clipResults.add(code to cleaned)
                        if (cleaned.isNotEmpty()) {
                            if (sampleSb.isNotEmpty()) sampleSb.append(' ')
                            sampleSb.append(cleaned)
                        }
                    }
                    qwenFallbackSample = sampleSb.toString()
                    val decision = AiSubtitlePlanner.resolveSpecialistAutoRouteFromQwenProbe(clipResults)
                    qwenDecision = decision
                    if (decision.targetEngine == AiAsrEngine.QWEN3_ASR && decision.detectedLangCode != null) {
                        if (qwenSession is SherpaAsrSession) {
                            qwenSession.detectedLangCode = decision.detectedLangCode
                            // Keep per-utterance auto language on bilingual (e.g. JP+EN) videos so
                            // English phrases transcribe cleanly alongside Japanese; lock language
                            // when all probed clips are monolingual specialist speech.
                            qwenSession.streamLanguageOption = if (decision.hasMixedEnglish) {
                                null
                            } else {
                                AiSubtitlePlanner.resolveQwen3AsrLanguageOption(decision.detectedLangCode)
                            }
                        }
                        return qwenSession
                    }
                    runCatching { qwenSession.close() }
                }

                // Priority 2: Direct Turkish route to Balbal-v2-Manas (even when mixed with English)
                if (qwenDecision?.targetEngine == AiAsrEngine.BALBAL_MANAS_TR) {
                    loadBalbalManasSession(workDir, asrThreads, resolveLocation, ownedHandles)?.let {
                        return it
                    }
                }

                // Optional Balbal verification when Qwen3 wasn't available or returned ambiguous Latin
                if (qwenDecision == null || qwenDecision.needsBalbalVerification) {
                    val balbalSession = loadBalbalManasSession(workDir, asrThreads, resolveLocation, ownedHandles)
                    if (balbalSession != null) {
                        val sb = StringBuilder()
                        var anyTurkishClip = false
                        for (clip in probeClips) {
                            val decoded = balbalSession.decodeClip(clip)
                            AiSubtitlePlanner.cleanAsrTranscript(decoded.text)?.let { cleaned ->
                                if (sb.isNotEmpty()) sb.append(' ')
                                sb.append(cleaned)
                                val trScore = AiSubtitlePlanner.scoreTurkishText(cleaned)
                                val uniqueTrChars = cleaned.count { it in "ğĞşŞıİ" }
                                if (trScore >= 0.50 && uniqueTrChars >= 2) {
                                    anyTurkishClip = true
                                }
                            }
                        }
                        val balbalSample = sb.toString()
                        val (winnerEngine, _) = AiSubtitlePlanner.chooseAutoAsrBetweenBalbalAndParakeet(
                            balbalSample = balbalSample,
                            parakeetSample = qwenFallbackSample
                        )
                        if (anyTurkishClip || winnerEngine == AiAsrEngine.BALBAL_MANAS_TR) {
                            return balbalSession
                        }
                        runCatching { balbalSession.close() }
                    }
                }

                // Priority 3: Pure English / European (zero Asian/MENA or Turkish speech) -> Parakeet Ultra
                val finalParakeetLang = qwenDecision?.detectedLangCode
                    ?: if (AiSubtitlePlanner.looksLikeEnglishText(qwenFallbackSample)) "en" else "eu"
                loadParakeetUltraSession(workDir, asrThreads, finalParakeetLang, resolveLocation, ownedHandles)
                    ?: loadBalbalManasSession(workDir, asrThreads, resolveLocation, ownedHandles)
                    ?: loadQwen3AsrSession(workDir, asrThreads, null, null, resolveLocation, ownedHandles)
            }
        }
    }

    private fun selectAutoProbeClips(
        wavFile: File,
        wavInfo: WavDataRegion,
        vadSegments: List<AiSubtitlePlanner.VadSpeechSegment>
    ): List<FloatArray> {
        val chosen = AiSubtitlePlanner.selectStratifiedAutoProbeSegments(vadSegments, maxClips = 5)
        val clips = ArrayList<FloatArray>(chosen.size)
        for (seg in chosen) {
            val probeStartMs = (seg.startMs - 160L).coerceAtLeast(0L)
            val maxProbeEndMs = min(seg.endMs + 200L, seg.startMs + 6_500L)
            val startSample = (probeStartMs * AiSubtitlePlanner.SAMPLE_RATE_HZ) / 1000L
            val endSample = (maxProbeEndMs * AiSubtitlePlanner.SAMPLE_RATE_HZ) / 1000L
            val pcm = readWavPcm16Slice(wavFile, wavInfo, startSample, endSample)
            if (pcm.size >= AiSubtitlePlanner.SAMPLE_RATE_HZ / 3) {
                clips.add(AiSubtitlePlanner.prepareAsrFloatSamples(pcm, minSamples = BalbalCtcDecoder.MIN_SAMPLES))
            }
        }
        return clips
    }

    private fun loadBalbalManasSession(
        workDir: File,
        asrThreads: Int,
        resolveLocation: (AiModelSpec) -> String?,
        ownedHandles: MutableList<ResolvedModelHandle>
    ): ActiveAsrSession? {
        val modelLoc = resolveLocation(AiModelSpec.BALBAL_MANAS_MODEL) ?: return null
        val dataLoc = resolveLocation(AiModelSpec.BALBAL_MANAS_DATA) ?: return null
        val vocabLoc = resolveLocation(AiModelSpec.BALBAL_MANAS_VOCAB) ?: return null

        // ONNX Runtime resolves external weights literally as "model-plain.onnx.data" relative to
        // "model-plain.onnx". Stage zero-copy symlinks with exact canonical names inside workDir/balbal/.
        val balbalDir = File(workDir, "balbal").apply { mkdirs() }
        val modelLink = stageZeroCopyModelLink(
            location = modelLoc,
            targetFile = File(balbalDir, "model-plain.onnx"),
            ownedHandles = ownedHandles
        ) ?: return null
        stageZeroCopyModelLink(
            location = dataLoc,
            targetFile = File(balbalDir, "model-plain.onnx.data"),
            ownedHandles = ownedHandles
        ) ?: return null

        val vocabFile = File(balbalDir, "vocab.txt")
        if (!stageSmallTextFile(vocabLoc, vocabFile)) return null
        val vocab = runCatching {
            BalbalCtcDecoder.parseVocabLines(vocabFile.readText(Charsets.UTF_8))
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null

        return runCatching {
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(asrThreads)
                setInterOpNumThreads(1)
                setMemoryPatternOptimization(false) // Dynamic audio sequence lengths [1, N]
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val session = env.createSession(modelLink.absolutePath, opts)
            BalbalOnnxAsrSession(
                env = env,
                session = session,
                options = opts,
                vocab = vocab,
                engineDisplayName = "Balbal-v2-Manas",
                detectedLangCode = "tr"
            )
        }.getOrNull()
    }

    private fun loadParakeetUltraSession(
        workDir: File,
        asrThreads: Int,
        detectedLang: String?,
        resolveLocation: (AiModelSpec) -> String?,
        ownedHandles: MutableList<ResolvedModelHandle>
    ): ActiveAsrSession? {
        val encLoc = resolveLocation(AiModelSpec.PARAKEET_ULTRA_ENCODER) ?: return null
        val decLoc = resolveLocation(AiModelSpec.PARAKEET_ULTRA_DECODER) ?: return null
        val joinLoc = resolveLocation(AiModelSpec.PARAKEET_ULTRA_JOINER) ?: return null
        val tokLoc = resolveLocation(AiModelSpec.PARAKEET_ULTRA_TOKENS) ?: return null

        val encHandle = resolveModelPathHandle(encLoc, workDir, AiModelSpec.PARAKEET_ULTRA_ENCODER.fileName) ?: return null
        val decHandle = resolveModelPathHandle(decLoc, workDir, AiModelSpec.PARAKEET_ULTRA_DECODER.fileName) ?: return null
        val joinHandle = resolveModelPathHandle(joinLoc, workDir, AiModelSpec.PARAKEET_ULTRA_JOINER.fileName) ?: return null
        ownedHandles.add(encHandle)
        ownedHandles.add(decHandle)
        ownedHandles.add(joinHandle)

        val tokFile = File(workDir, AiModelSpec.PARAKEET_ULTRA_TOKENS.fileName)
        if (!stageSmallTextFile(tokLoc, tokFile)) return null

        val rec = runCatching {
            val cfg = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = encHandle.primaryPath,
                        decoder = decHandle.primaryPath,
                        joiner = joinHandle.primaryPath
                    ),
                    tokens = tokFile.absolutePath,
                    modelType = "nemo_transducer",
                    numThreads = asrThreads,
                    debug = false,
                    provider = "cpu"
                ),
                decodingMethod = "greedy_search"
            )
            OfflineRecognizer(assetManager = null, config = cfg)
        }.getOrNull() ?: return null

        return SherpaAsrSession(
            engine = AiAsrEngine.PARAKEET_ULTRA,
            recognizer = rec,
            engineDisplayName = "Parakeet Ultra",
            detectedLangCode = detectedLang
        )
    }

    private fun loadQwen3AsrSession(
        workDir: File,
        asrThreads: Int,
        detectedLang: String?,
        streamLanguageOption: String?,
        resolveLocation: (AiModelSpec) -> String?,
        ownedHandles: MutableList<ResolvedModelHandle>
    ): ActiveAsrSession? {
        val convLoc = resolveLocation(AiModelSpec.QWEN3_ASR_CONV_FRONTEND) ?: return null
        val encLoc = resolveLocation(AiModelSpec.QWEN3_ASR_ENCODER) ?: return null
        val decLoc = resolveLocation(AiModelSpec.QWEN3_ASR_DECODER) ?: return null
        val vocabLoc = resolveLocation(AiModelSpec.QWEN3_ASR_VOCAB) ?: return null
        val mergesLoc = resolveLocation(AiModelSpec.QWEN3_ASR_MERGES) ?: return null
        val tokCfgLoc = resolveLocation(AiModelSpec.QWEN3_ASR_TOKENIZER_CONFIG) ?: return null

        val convHandle = resolveModelPathHandle(convLoc, workDir, AiModelSpec.QWEN3_ASR_CONV_FRONTEND.fileName) ?: return null
        val encHandle = resolveModelPathHandle(encLoc, workDir, AiModelSpec.QWEN3_ASR_ENCODER.fileName) ?: return null
        val decHandle = resolveModelPathHandle(decLoc, workDir, AiModelSpec.QWEN3_ASR_DECODER.fileName) ?: return null
        ownedHandles.add(convHandle)
        ownedHandles.add(encHandle)
        ownedHandles.add(decHandle)

        // sherpa-onnx Qwen3-ASR expects a tokenizer directory containing exact filenames:
        // vocab.json, merges.txt, tokenizer_config.json.
        val tokDir = File(workDir, "qwen3_tokenizer").apply { mkdirs() }
        if (!stageSmallTextFile(vocabLoc, File(tokDir, "vocab.json"))) return null
        if (!stageSmallTextFile(mergesLoc, File(tokDir, "merges.txt"))) return null
        if (!stageSmallTextFile(tokCfgLoc, File(tokDir, "tokenizer_config.json"))) return null

        val rec = runCatching {
            val cfg = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    qwen3Asr = OfflineQwen3AsrModelConfig(
                        convFrontend = convHandle.primaryPath,
                        encoder = encHandle.primaryPath,
                        decoder = decHandle.primaryPath,
                        tokenizer = tokDir.absolutePath,
                        maxTotalLen = 512,
                        maxNewTokens = 160,
                        temperature = 1e-6f,
                        topP = 0.8f
                    ),
                    numThreads = asrThreads,
                    debug = false,
                    provider = "cpu"
                ),
                decodingMethod = "greedy_search"
            )
            OfflineRecognizer(assetManager = null, config = cfg)
        }.getOrNull() ?: return null

        return SherpaAsrSession(
            engine = AiAsrEngine.QWEN3_ASR,
            recognizer = rec,
            engineDisplayName = "Qwen3-ASR 0.6B",
            detectedLangCode = detectedLang,
            streamLanguageOption = streamLanguageOption
        )
    }

    /**
     * Creates a zero-copy symlink at [targetFile] pointing to the resolved model path (or
     * `/proc/self/fd/<fd>` for pure SAF URIs) so multi-file ONNX external data loads directly
     * without copying hundreds of megabytes into cache.
     */
    private fun stageZeroCopyModelLink(
        location: String,
        targetFile: File,
        ownedHandles: MutableList<ResolvedModelHandle>
    ): File? {
        runCatching { if (targetFile.exists()) targetFile.delete() }
        val handle = resolveModelPathHandle(location, targetFile.parentFile ?: targetFile, "src_${targetFile.name}")
            ?: return null
        ownedHandles.add(handle)
        val linked = runCatching {
            Os.symlink(handle.primaryPath, targetFile.absolutePath)
            true
        }.getOrDefault(false)
        return if (linked) targetFile else File(handle.primaryPath).takeIf { it.isFile && it.canRead() }
    }

    private fun stageSmallTextFile(
        location: String,
        targetFile: File
    ): Boolean {
        runCatching { if (targetFile.exists()) targetFile.delete() }
        if (!location.startsWith("content://")) {
            val src = File(location)
            if (!src.isFile || !src.canRead()) return false
            val linked = runCatching {
                Os.symlink(src.absolutePath, targetFile.absolutePath)
                true
            }.getOrDefault(false)
            if (linked) return true
            return runCatching {
                src.copyTo(targetFile, overwrite = true)
                true
            }.getOrDefault(false)
        }

        val uri = Uri.parse(location)
        val directPosix = AiModelManager.resolveDirectlyReadablePosixPath(applicationContext, uri)
        if (!directPosix.isNullOrBlank()) {
            val linked = runCatching {
                Os.symlink(directPosix, targetFile.absolutePath)
                true
            }.getOrDefault(false)
            if (linked) return true
        }

        // Tiny text/JSON tokenizer files: copy cleanly into workDir when SAF URI has no POSIX path
        return runCatching {
            applicationContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(targetFile).use { output ->
                    input.copyTo(output, 64 * 1024)
                }
            } ?: return@runCatching false
            targetFile.isFile && targetFile.length() > 0L
        }.getOrDefault(false)
    }

    private data class ResolvedModelHandle(
        val primaryPath: String,
        val fallbackProcFdPath: String?,
        val ownedPfd: ParcelFileDescriptor?
    ) : AutoCloseable {
        override fun close() {
            runCatching { ownedPfd?.close() }
        }
    }

    private fun resolveModelPathHandle(
        location: String,
        workDir: File,
        canonicalFileName: String
    ): ResolvedModelHandle? {
        if (!location.startsWith("content://")) {
            val file = File(location)
            return if (file.isFile && file.canRead()) {
                ResolvedModelHandle(file.absolutePath, null, null)
            } else null
        }

        val uri = Uri.parse(location)
        // 1. Prefer direct POSIX path via MediaStore FUSE when directly readable (zero copy!)
        val directPosix = AiModelManager.resolveDirectlyReadablePosixPath(applicationContext, uri)
        if (!directPosix.isNullOrBlank()) {
            return ResolvedModelHandle(directPosix, null, null)
        }

        // 2. Zero-copy kernel symlink -> /proc/self/fd/<fd> preserving file extension!
        val pfd = runCatching {
            applicationContext.contentResolver.openFileDescriptor(uri, "r")
        }.getOrNull() ?: return null
        val procFdPath = "/proc/self/fd/${pfd.fd}"
        val symlinkFile = File(workDir, canonicalFileName)
        runCatching { if (symlinkFile.exists()) symlinkFile.delete() }
        val symlinkOk = runCatching {
            Os.symlink(procFdPath, symlinkFile.absolutePath)
            true
        }.getOrDefault(false)

        return if (symlinkOk) {
            ResolvedModelHandle(symlinkFile.absolutePath, procFdPath, pfd)
        } else {
            ResolvedModelHandle(procFdPath, null, pfd)
        }
    }

    private data class InitializedGemmaEngine(
        val engine: Engine,
        val usedGpu: Boolean,
        val usedMtp: Boolean
    )

    /**
     * Initializes Tencent **Hy-MT3-1.8B** (`Hy-MT3-1.8B_int8.litertlm`) via LiteRT-LM in pure
     * text-only mode (`visionBackend = null, audioBackend = null`, `maxNumTokens = 1280`), trying
     * Adreno GPU OpenCL first and falling back cleanly to 4-thread CPU XNNPACK (matches the
     * `litert-community/Hy-MT3-1.8B` thermal/speed sweet spot on big.LITTLE ARM64 SoCs).
     */
    private fun initializeTextOnlyGemmaWithFallback(
        modelHandle: ResolvedModelHandle,
        gpuCacheDir: File,
        totalCpus: Int
    ): InitializedGemmaEngine? {
        runCatching { Engine.setNativeMinLogSeverity(LogSeverity.ERROR) }
        val pathCandidates = listOfNotNull(modelHandle.primaryPath, modelHandle.fallbackProcFdPath).distinct()

        data class Attempt(val backend: Backend, val useGpu: Boolean)
        val cpuThreads = totalCpus.coerceIn(2, 4)
        val attempts = listOf(
            Attempt(Backend.GPU(), useGpu = true),
            Attempt(Backend.CPU(threadCount = cpuThreads), useGpu = false)
        )

        for (modelPath in pathCandidates) {
            for (attempt in attempts) {
                val cfg = EngineConfig(
                    modelPath = modelPath,
                    backend = attempt.backend,
                    visionBackend = null,
                    audioBackend = null,
                    maxNumTokens = 1280,
                    cacheDir = gpuCacheDir.absolutePath,
                    speculativeDecodingConfig = SpeculativeDecodingConfig(
                        mode = SpeculativeDecodingMode.OFF
                    )
                )
                val engine = Engine(cfg)
                val ok = runCatching {
                    engine.initialize()
                    true
                }.getOrDefault(false)
                if (ok) {
                    return InitializedGemmaEngine(
                        engine = engine,
                        usedGpu = attempt.useGpu,
                        usedMtp = false
                    )
                } else {
                    runCatching { if (engine.isInitialized()) engine.close() }
                }
            }
        }
        return null
    }

    private data class VadScanResult(
        val segments: List<AiSubtitlePlanner.VadSpeechSegment>,
        val usedSileroVad: Boolean,
        val usedSmartTurnV3: Boolean
    )

    /**
     * Stage 1a: Streams raw 16 kHz mono WAV through **Silero VAD** (`silero_vad.onnx` via
     * `sherpa-onnx` `Vad`) to detect clean speech segments without clipping word onsets/tails.
     *
     * Stage 1b: Refines short pauses between adjacent Silero segments using Pipecat **Smart-Turn v3.2**
     * (`smart-turn-v3.2-cpu.onnx` via ONNX Runtime): mid-sentence pauses (`p_complete < 0.50`) are
     * merged into coherent clauses while completed turns (`p_complete >= 0.50`) remain cleanly split!
     */
    private suspend fun scanAudioWithSileroAndSmartTurn(
        wavFile: File,
        wavInfo: WavDataRegion,
        totalDurationMs: Long,
        workDir: File,
        resolveLocation: (AiModelSpec) -> String?,
        ownedHandles: MutableList<ResolvedModelHandle>,
        onScanProgress: (Double) -> Unit
    ): VadScanResult {
        if (wavInfo.totalSamples <= 0L) return VadScanResult(emptyList(), false, false)

        // Stage 1a: Silero VAD (sherpa-onnx)
        val sileroHandle = resolveLocation(AiModelSpec.SILERO_VAD)?.let { loc ->
            resolveModelPathHandle(loc, workDir, AiModelSpec.SILERO_VAD.fileName)
        }
        if (sileroHandle != null) ownedHandles.add(sileroHandle)

        var usedSilero = false
        val sileroSegments: List<AiSubtitlePlanner.VadSpeechSegment> = if (sileroHandle != null) {
            val detected = runSileroVadStreaming(
                sileroModelPath = sileroHandle.primaryPath,
                wavFile = wavFile,
                wavInfo = wavInfo,
                totalDurationMs = totalDurationMs,
                onScanProgress = { frac -> onScanProgress(frac * 0.72) }
            )
            if (detected != null) {
                usedSilero = true
                detected
            } else {
                runEnergyFallbackVadStreaming(wavFile, wavInfo, totalDurationMs) { frac ->
                    onScanProgress(frac * 0.72)
                }
            }
        } else {
            runEnergyFallbackVadStreaming(wavFile, wavInfo, totalDurationMs) { frac ->
                onScanProgress(frac * 0.72)
            }
        }

        if (sileroSegments.size < 2) {
            onScanProgress(1.0)
            return VadScanResult(sileroSegments, usedSilero, false)
        }

        // Stage 1b: Smart-Turn v3.2 (Pipecat) end-of-turn semantic boundary refinement
        val smartTurnHandle = resolveLocation(AiModelSpec.SMART_TURN_V3)?.let { loc ->
            resolveModelPathHandle(loc, workDir, AiModelSpec.SMART_TURN_V3.fileName)
        }
        if (smartTurnHandle != null) ownedHandles.add(smartTurnHandle)

        var usedSmartTurn = false
        val refinedSegments = if (smartTurnHandle != null) {
            refineSegmentsWithSmartTurnV3(
                smartTurnModelPath = smartTurnHandle.primaryPath,
                wavFile = wavFile,
                wavInfo = wavInfo,
                segments = sileroSegments,
                onSmartTurnEvaluated = { usedSmartTurn = true },
                onProgress = { frac -> onScanProgress(0.72 + frac * 0.28) }
            )
        } else {
            sileroSegments
        }

        onScanProgress(1.0)
        return VadScanResult(
            segments = refinedSegments,
            usedSileroVad = usedSilero,
            usedSmartTurnV3 = usedSmartTurn
        )
    }

    private suspend fun runSileroVadStreaming(
        sileroModelPath: String,
        wavFile: File,
        wavInfo: WavDataRegion,
        totalDurationMs: Long,
        onScanProgress: (Double) -> Unit
    ): List<AiSubtitlePlanner.VadSpeechSegment>? {
        val vad = runCatching {
            val cfg = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = sileroModelPath,
                    threshold = 0.45f,
                    minSilenceDuration = 0.24f,
                    minSpeechDuration = 0.22f,
                    windowSize = 512,
                    maxSpeechDuration = 7.5f
                ),
                sampleRate = AiSubtitlePlanner.SAMPLE_RATE_HZ,
                numThreads = 2,
                provider = "cpu",
                debug = false
            )
            Vad(assetManager = null, config = cfg)
        }.getOrNull() ?: return null

        val out = ArrayList<AiSubtitlePlanner.VadSpeechSegment>(64)
        val windowSamples = AiSubtitlePlanner.SAMPLE_RATE_HZ * 60
        val sileroWin = 512
        val floatBuf = FloatArray(sileroWin)

        fun drainSegments() {
            while (!vad.empty()) {
                val seg = vad.front()
                vad.pop()
                val startSample = seg.start.toLong().coerceAtLeast(0L)
                val lenSamples = seg.samples.size.toLong().coerceAtLeast(0L)
                if (lenSamples > 0L) {
                    val startMs = ((startSample * 1000L) / AiSubtitlePlanner.SAMPLE_RATE_HZ)
                        .coerceIn(0L, totalDurationMs)
                    val endMs = (((startSample + lenSamples) * 1000L) / AiSubtitlePlanner.SAMPLE_RATE_HZ)
                        .coerceIn(startMs, totalDurationMs)
                    if (endMs - startMs >= 160L) {
                        out.add(AiSubtitlePlanner.VadSpeechSegment(startMs = startMs, endMs = endMs))
                    }
                }
            }
        }

        try {
            var samplePos = 0L
            while (samplePos < wavInfo.totalSamples) {
                currentCoroutineContext().ensureActive()
                val endSample = min(wavInfo.totalSamples, samplePos + windowSamples)
                val pcm = readWavPcm16Slice(wavFile, wavInfo, samplePos, endSample)
                var offset = 0
                while (offset < pcm.size) {
                    val count = min(sileroWin, pcm.size - offset)
                    for (i in 0 until count) {
                        floatBuf[i] = pcm[offset + i] / 32768f
                    }
                    if (count < sileroWin) {
                        floatBuf.fill(0f, count, sileroWin)
                    }
                    vad.acceptWaveform(floatBuf)
                    drainSegments()
                    offset += count
                }
                samplePos = endSample
                onScanProgress((samplePos.toDouble() / wavInfo.totalSamples.toDouble()).coerceIn(0.0, 1.0))
            }
            vad.flush()
            drainSegments()
        } finally {
            runCatching { vad.release() }
        }
        return out
    }

    private suspend fun runEnergyFallbackVadStreaming(
        wavFile: File,
        wavInfo: WavDataRegion,
        totalDurationMs: Long,
        onScanProgress: (Double) -> Unit
    ): List<AiSubtitlePlanner.VadSpeechSegment> {
        val hop = AiSubtitlePlanner.TEN_VAD_HOP_SIZE
        val totalFrames = (wavInfo.totalSamples / hop).toInt()
        if (totalFrames <= 0) return emptyList()

        val allProbs = FloatArray(totalFrames)
        val windowSamples = AiSubtitlePlanner.SAMPLE_RATE_HZ * 60
        var samplePos = 0L
        var frameOffset = 0

        while (samplePos < wavInfo.totalSamples && frameOffset < totalFrames) {
            currentCoroutineContext().ensureActive()
            val endSample = min(wavInfo.totalSamples, samplePos + windowSamples)
            val pcm = readWavPcm16Slice(wavFile, wavInfo, samplePos, endSample)
            val blockProbs = AiSubtitlePlanner.buildEnergyFallbackVadProbabilities(pcm, hop)
            val copyLen = min(blockProbs.size, totalFrames - frameOffset)
            System.arraycopy(blockProbs, 0, allProbs, frameOffset, copyLen)
            frameOffset += copyLen
            samplePos = endSample
            onScanProgress((samplePos.toDouble() / wavInfo.totalSamples.toDouble()).coerceIn(0.0, 1.0))
        }

        return AiSubtitlePlanner.buildVadSpeechSegments(
            frameProbs = allProbs,
            frameMs = AiSubtitlePlanner.TEN_VAD_FRAME_MS,
            totalDurationMs = totalDurationMs,
            onsetThreshold = 0.52f,
            sustainThreshold = 0.44f,
            minSilenceSplitMs = 300L,
            preRollMs = 40L,
            tailPadMs = 80L
        )
    }

    private suspend fun refineSegmentsWithSmartTurnV3(
        smartTurnModelPath: String,
        wavFile: File,
        wavInfo: WavDataRegion,
        segments: List<AiSubtitlePlanner.VadSpeechSegment>,
        onSmartTurnEvaluated: () -> Unit,
        onProgress: (Double) -> Unit
    ): List<AiSubtitlePlanner.VadSpeechSegment> {
        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(4)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        val session = runCatching { env.createSession(smartTurnModelPath, opts) }.getOrNull()
        if (session == null) {
            runCatching { opts.close() }
            return segments
        }

        val inputName = session.inputNames.firstOrNull() ?: "input_features"
        val melShape = longArrayOf(1L, SmartTurnMelExtractor.N_MELS.toLong(), SmartTurnMelExtractor.N_FRAMES.toLong())
        var evaluatedCount = 0
        val totalGaps = (segments.size - 1).coerceAtLeast(1)

        return try {
            AiSubtitlePlanner.mergeSegmentsWithSmartTurn(segments) { segStartMs, segEndMs ->
                // Read up to last 8 seconds ending at segEndMs (Smart-Turn v3.2 window)
                val endSample = ((segEndMs * AiSubtitlePlanner.SAMPLE_RATE_HZ) / 1000L)
                    .coerceIn(0L, wavInfo.totalSamples)
                val startLimitMs = maxOf(segStartMs, segEndMs - (SmartTurnMelExtractor.CHUNK_SECONDS * 1000L))
                val startSample = ((startLimitMs * AiSubtitlePlanner.SAMPLE_RATE_HZ) / 1000L)
                    .coerceIn(0L, endSample)
                val pcm = readWavPcm16Slice(wavFile, wavInfo, startSample, endSample)
                if (pcm.isEmpty()) return@mergeSegmentsWithSmartTurn 1.0f

                val floatAudio = FloatArray(pcm.size) { i -> pcm[i] / 32768f }
                val melFeatures = SmartTurnMelExtractor.extractFeatures(floatAudio)
                val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(melFeatures), melShape)
                var result: OrtSession.Result? = null
                try {
                    result = session.run(mapOf(inputName to tensor))
                    val prob = extractScalarProbability(result[0].value)
                    evaluatedCount++
                    onSmartTurnEvaluated()
                    onProgress((evaluatedCount.toDouble() / totalGaps.toDouble()).coerceIn(0.0, 1.0))
                    prob
                } catch (_: Throwable) {
                    1.0f
                } finally {
                    runCatching { result?.close() }
                    runCatching { tensor.close() }
                }
            }
        } finally {
            runCatching { session.close() }
            runCatching { opts.close() }
        }
    }

    private fun extractScalarProbability(rawValue: Any?): Float {
        return when (rawValue) {
            is Float -> rawValue
            is Double -> rawValue.toFloat()
            is FloatArray -> rawValue.firstOrNull() ?: 1.0f
            is Array<*> -> extractScalarProbability(rawValue.firstOrNull())
            else -> 1.0f
        }.coerceIn(0f, 1f)
    }

    private suspend fun <T> runWithHeartbeat(
        onTick: () -> Unit,
        block: () -> T
    ): T {
        val parentScope = CoroutineScope(currentCoroutineContext())
        val beatJob = parentScope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(LIVE_HEARTBEAT_INTERVAL_MS)
                runCatching { onTick() }
            }
        }
        return try {
            block()
        } finally {
            beatJob.cancel()
        }
    }

    private data class WavDataRegion(
        val dataOffsetBytes: Long,
        val totalSamples: Long
    )

    private fun parseWavDataRegion(file: File): WavDataRegion? {
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                if (fileLen < 44L) return null
                val header = ByteArray(12)
                raf.readFully(header)
                if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                    String(header, 8, 4, Charsets.US_ASCII) != "WAVE"
                ) return null

                var pos = 12L
                val chunkHdr = ByteArray(8)
                while (pos + 8L <= fileLen) {
                    raf.seek(pos)
                    raf.readFully(chunkHdr)
                    val id = String(chunkHdr, 0, 4, Charsets.US_ASCII)
                    val size = ByteBuffer.wrap(chunkHdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    val payloadPos = pos + 8L
                    if (id == "data") {
                        val avail = min(size, (fileLen - payloadPos).coerceAtLeast(0L))
                        return WavDataRegion(payloadPos, avail / 2L)
                    }
                    val step = size + (size and 1L)
                    if (step <= 0L && size == 0L) pos = payloadPos else pos = payloadPos + step
                }
                WavDataRegion(44L, (fileLen - 44L).coerceAtLeast(0L) / 2L)
            }
        }.getOrNull()
    }

    private fun readWavPcm16Slice(
        wavFile: File,
        wavInfo: WavDataRegion,
        startSample: Long,
        endSample: Long
    ): ShortArray {
        val safeStart = startSample.coerceIn(0L, wavInfo.totalSamples)
        val safeEnd = endSample.coerceIn(safeStart, wavInfo.totalSamples)
        val count = (safeEnd - safeStart).toInt()
        if (count <= 0) return ShortArray(0)

        val byteCount = count * 2
        val raw = ByteArray(byteCount)
        RandomAccessFile(wavFile, "r").use { raf ->
            raf.seek(wavInfo.dataOffsetBytes + safeStart * 2L)
            raf.readFully(raw)
        }
        val shorts = ShortArray(count)
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        return shorts
    }

    companion object {
        private const val LIVE_HEARTBEAT_INTERVAL_MS = 1_200L

        const val MSG_START_JOB = 1
        const val MSG_CANCEL_JOB = 2

        const val MSG_PROGRESS = 201
        const val MSG_DONE = 202

        const val KEY_MEDIA_URI = "media_uri"
        const val KEY_MEDIA_DUR_SEC = "media_dur_sec"
        const val KEY_SOURCE_LANG = "source_lang"
        const val KEY_CUSTOM_SOURCE_LANG = "custom_source_lang"
        const val KEY_TRANSLATION_TARGET = "translation_target"
        const val KEY_CUSTOM_TARGET_LANG = "custom_target_lang"
        const val KEY_TRANSLATION_STYLE = "translation_style"
        const val KEY_CUSTOM_SYSTEM_PROMPT = "custom_system_prompt"
        const val KEY_MODEL_LOCS_BUNDLE = "model_locs_bundle"

        const val KEY_STAGE = "stage"
        const val KEY_STEP_INDEX = "step_index"
        const val KEY_TOTAL_STEPS = "total_steps"
        const val KEY_PERCENT = "percent"
        const val KEY_DETAIL = "detail"
        const val KEY_ENGINE_LABEL = "engine_label"
        const val KEY_PROCESSED_SEC = "processed_sec"
        const val KEY_TOTAL_DUR_SEC = "total_dur_sec"
        const val KEY_SPEED_FACTOR = "speed_factor"
        const val KEY_TOKENS_PER_SEC = "tokens_per_sec"
        const val KEY_ELAPSED_WALL_SEC = "elapsed_wall_sec"
        const val KEY_PROCESSED_UNITS = "processed_units"
        const val KEY_TOTAL_UNITS = "total_units"
        const val KEY_DETECTED_LANG = "detected_lang"
        const val KEY_TARGET_LANG = "target_lang"
        const val KEY_ACTIVE_STAMPS = "active_stamps"

        const val KEY_HAS_PREVIEW = "has_preview"
        const val KEY_PREV_ID = "prev_id"
        const val KEY_PREV_NUM = "prev_num"
        const val KEY_PREV_RANGE = "prev_range"
        const val KEY_PREV_SRC_LANG = "prev_src_lang"
        const val KEY_PREV_TGT_LANG = "prev_tgt_lang"
        const val KEY_PREV_SRC_TEXT = "prev_src_text"
        const val KEY_PREV_TGT_TEXT = "prev_tgt_text"
        const val KEY_PREV_IS_TRANSLATED = "prev_is_tr"

        const val KEY_SUCCESS = "success"
        const val KEY_CANCELLED = "cancelled"
        const val KEY_RESULT_SRT_PATH = "result_srt_path"
        const val KEY_PRELOADED_SUBTITLES_PATH = "preloaded_subtitles_path"
        const val KEY_CUE_COUNT = "cue_count"
        const val KEY_ERROR_MSG = "error_msg"
    }
}

/**
 * Bound-service client for [RemoteAiSubtitleService] (`android:process=":encoder"`).
 */
internal object RemoteAiSubtitleClient {

    private val activeSessionRef = AtomicReference<Session?>(null)

    fun cancelActive() {
        activeSessionRef.get()?.cancelCurrent()
    }

    internal data class JobCallbacks(
        val onProgress: (RemoteAiProgressUpdate) -> Unit,
        val completion: CompletableDeferred<RemoteAiSubtitleResult>
    )

    class Session internal constructor(
        private val context: Context,
        private val remoteMessenger: Messenger,
        private val connection: ServiceConnection,
        private val replyThread: HandlerThread,
        private val replyMessenger: Messenger,
        private val activeJobs: ConcurrentHashMap<Int, JobCallbacks>
    ) {
        private val closed = AtomicBoolean(false)
        private val nextRequestId = AtomicInteger(1)
        private val currentRequestId = AtomicInteger(0)

        suspend fun runJob(
            mediaUri: Uri,
            mediaDurationSec: Double?,
            sourceLanguage: AiSourceLanguage,
            customSourceLangCode: String?,
            translationTarget: AiTranslationTarget,
            customTargetLangCode: String?,
            translationStyle: AiTranslationStyle = AiTranslationStyle.NATURAL_DAILY,
            customSystemPrompt: String? = null,
            modelLocations: Map<String, String> = emptyMap(),
            preloadedSubtitlesPath: String? = null,
            onProgress: (RemoteAiProgressUpdate) -> Unit
        ): RemoteAiSubtitleResult {
            if (closed.get()) {
                return RemoteAiSubtitleResult(success = false, cancelled = true)
            }
            val reqId = nextRequestId.getAndIncrement()
            val completion = CompletableDeferred<RemoteAiSubtitleResult>()
            activeJobs[reqId] = JobCallbacks(onProgress = onProgress, completion = completion)
            currentRequestId.set(reqId)

            return try {
                val msg = Message.obtain(null, RemoteAiSubtitleService.MSG_START_JOB, reqId, 0).apply {
                    replyTo = replyMessenger
                    data = Bundle().apply {
                        putString(RemoteAiSubtitleService.KEY_MEDIA_URI, mediaUri.toString())
                        putDouble(RemoteAiSubtitleService.KEY_MEDIA_DUR_SEC, mediaDurationSec ?: -1.0)
                        putString(RemoteAiSubtitleService.KEY_SOURCE_LANG, sourceLanguage.name)
                        if (!customSourceLangCode.isNullOrBlank()) {
                            putString(RemoteAiSubtitleService.KEY_CUSTOM_SOURCE_LANG, customSourceLangCode)
                        }
                        putString(RemoteAiSubtitleService.KEY_TRANSLATION_TARGET, translationTarget.name)
                        if (!customTargetLangCode.isNullOrBlank()) {
                            putString(RemoteAiSubtitleService.KEY_CUSTOM_TARGET_LANG, customTargetLangCode)
                        }
                        putString(RemoteAiSubtitleService.KEY_TRANSLATION_STYLE, translationStyle.name)
                        if (!customSystemPrompt.isNullOrBlank()) {
                            putString(RemoteAiSubtitleService.KEY_CUSTOM_SYSTEM_PROMPT, customSystemPrompt.trim())
                        }
                        if (!preloadedSubtitlesPath.isNullOrBlank()) {
                            putString(RemoteAiSubtitleService.KEY_PRELOADED_SUBTITLES_PATH, preloadedSubtitlesPath)
                        }
                        if (modelLocations.isNotEmpty()) {
                            putBundle(
                                RemoteAiSubtitleService.KEY_MODEL_LOCS_BUNDLE,
                                Bundle().apply {
                                    modelLocations.forEach { (id, loc) ->
                                        if (loc.isNotBlank()) putString(id, loc)
                                    }
                                }
                            )
                        }
                    }
                }
                remoteMessenger.send(msg)
                completion.await()
            } catch (ce: CancellationException) {
                cancelCurrent()
                throw ce
            } catch (t: Throwable) {
                activeJobs.remove(reqId)
                RemoteAiSubtitleResult(
                    success = false,
                    cancelled = false,
                    errorMessage = t.message ?: "AI IPC error"
                )
            } finally {
                activeJobs.remove(reqId)
                currentRequestId.compareAndSet(reqId, 0)
            }
        }

        fun cancelCurrent() {
            val reqId = currentRequestId.get()
            runCatching {
                val cancelMsg = Message.obtain(null, RemoteAiSubtitleService.MSG_CANCEL_JOB, reqId, 0)
                remoteMessenger.send(cancelMsg)
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            activeSessionRef.compareAndSet(this, null)
            activeJobs.values.forEach { cb ->
                if (!cb.completion.isCompleted) {
                    cb.completion.complete(RemoteAiSubtitleResult(success = false, cancelled = true))
                }
            }
            activeJobs.clear()
            runCatching { context.unbindService(connection) }
            runCatching { replyThread.quitSafely() }
        }
    }

    suspend fun bind(context: Context, timeoutMs: Long = 5_000L): Session? {
        val appContext = context.applicationContext
        val connected = CompletableDeferred<Messenger?>()
        val activeJobs = ConcurrentHashMap<Int, JobCallbacks>()
        val replyThread = HandlerThread("fflab-ai-sub-client").apply { start() }
        val replyMessenger = Messenger(object : Handler(replyThread.looper) {
            override fun handleMessage(msg: Message) {
                val reqId = msg.arg1
                val bundle = msg.data
                when (msg.what) {
                    RemoteAiSubtitleService.MSG_PROGRESS -> {
                        val cb = activeJobs[reqId] ?: return
                        if (bundle == null) return
                        val stage = runCatching {
                            AiSubtitleStage.valueOf(bundle.getString(RemoteAiSubtitleService.KEY_STAGE).orEmpty())
                        }.getOrDefault(AiSubtitleStage.TRANSLATING)
                        val previewGroup = if (bundle.getBoolean(RemoteAiSubtitleService.KEY_HAS_PREVIEW, false)) {
                            AiSubtitlePreviewGroup(
                                id = bundle.getString(RemoteAiSubtitleService.KEY_PREV_ID).orEmpty(),
                                groupNumber = bundle.getInt(RemoteAiSubtitleService.KEY_PREV_NUM, 1),
                                timeRangeLabel = bundle.getString(RemoteAiSubtitleService.KEY_PREV_RANGE).orEmpty(),
                                sourceLangCode = bundle.getString(RemoteAiSubtitleService.KEY_PREV_SRC_LANG).orEmpty(),
                                targetLangCode = bundle.getString(RemoteAiSubtitleService.KEY_PREV_TGT_LANG),
                                sourceParagraph = bundle.getString(RemoteAiSubtitleService.KEY_PREV_SRC_TEXT).orEmpty(),
                                translatedParagraph = bundle.getString(RemoteAiSubtitleService.KEY_PREV_TGT_TEXT),
                                isTranslatedGroup = bundle.getBoolean(RemoteAiSubtitleService.KEY_PREV_IS_TRANSLATED, false)
                            )
                        } else null
                        cb.onProgress(
                            RemoteAiProgressUpdate(
                                stage = stage,
                                stepIndex = bundle.getInt(RemoteAiSubtitleService.KEY_STEP_INDEX, 1),
                                totalSteps = bundle.getInt(RemoteAiSubtitleService.KEY_TOTAL_STEPS, 3),
                                percent = bundle.getInt(RemoteAiSubtitleService.KEY_PERCENT, 0),
                                detailMessage = bundle.getString(RemoteAiSubtitleService.KEY_DETAIL).orEmpty(),
                                activeEngineLabel = bundle.getString(RemoteAiSubtitleService.KEY_ENGINE_LABEL).orEmpty(),
                                processedTimeSec = bundle.getDouble(RemoteAiSubtitleService.KEY_PROCESSED_SEC, -1.0)
                                    .takeIf { it >= 0.0 },
                                totalDurationSec = bundle.getDouble(RemoteAiSubtitleService.KEY_TOTAL_DUR_SEC, -1.0)
                                    .takeIf { it > 0.0 },
                                speedFactor = bundle.getDouble(RemoteAiSubtitleService.KEY_SPEED_FACTOR, -1.0)
                                    .takeIf { it > 0.0 },
                                tokensPerSec = bundle.getDouble(RemoteAiSubtitleService.KEY_TOKENS_PER_SEC, -1.0)
                                    .takeIf { it > 0.0 },
                                elapsedWallSec = bundle.getLong(RemoteAiSubtitleService.KEY_ELAPSED_WALL_SEC, 0L),
                                processedUnits = bundle.getInt(RemoteAiSubtitleService.KEY_PROCESSED_UNITS, 0),
                                totalUnits = bundle.getInt(RemoteAiSubtitleService.KEY_TOTAL_UNITS, 0),
                                detectedLanguage = bundle.getString(RemoteAiSubtitleService.KEY_DETECTED_LANG),
                                translatedTargetLanguage = bundle.getString(RemoteAiSubtitleService.KEY_TARGET_LANG),
                                liveCpuStatus = RemoteFfmpegWorkerService.unpackLiveCpuStatus(bundle),
                                newPreviewGroup = previewGroup,
                                activeEngineStamps = bundle.getStringArrayList(RemoteAiSubtitleService.KEY_ACTIVE_STAMPS)
                            )
                        )
                    }
                    RemoteAiSubtitleService.MSG_DONE -> {
                        val cb = activeJobs.remove(reqId) ?: return
                        val result = if (bundle == null) {
                            RemoteAiSubtitleResult(success = false, cancelled = false, errorMessage = "Empty IPC reply")
                        } else {
                            RemoteAiSubtitleResult(
                                success = bundle.getBoolean(RemoteAiSubtitleService.KEY_SUCCESS, false),
                                cancelled = bundle.getBoolean(RemoteAiSubtitleService.KEY_CANCELLED, false),
                                resultSrtFilePath = bundle.getString(RemoteAiSubtitleService.KEY_RESULT_SRT_PATH),
                                detectedLanguage = bundle.getString(RemoteAiSubtitleService.KEY_DETECTED_LANG),
                                translatedTargetLanguage = bundle.getString(RemoteAiSubtitleService.KEY_TARGET_LANG),
                                cueCount = bundle.getInt(RemoteAiSubtitleService.KEY_CUE_COUNT, 0),
                                elapsedWallSec = bundle.getLong(RemoteAiSubtitleService.KEY_ELAPSED_WALL_SEC, 0L),
                                errorMessage = bundle.getString(RemoteAiSubtitleService.KEY_ERROR_MSG)
                            )
                        }
                        cb.completion.complete(result)
                    }
                }
            }
        })

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                connected.complete(service?.let { Messenger(it) })
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!connected.isCompleted) {
                    connected.complete(null)
                }
                activeJobs.values.forEach { cb ->
                    if (!cb.completion.isCompleted) {
                        cb.completion.complete(
                            RemoteAiSubtitleResult(
                                success = false,
                                cancelled = false,
                                errorMessage = "AI worker process disconnected"
                            )
                        )
                    }
                }
                activeJobs.clear()
            }
        }

        val intent = Intent(appContext, RemoteAiSubtitleService::class.java)
        val bound = runCatching {
            appContext.bindService(
                intent,
                connection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
            )
        }.getOrDefault(false)
        if (!bound) {
            runCatching { replyThread.quitSafely() }
            return null
        }

        return try {
            val messenger = withTimeoutOrNull(timeoutMs) { connected.await() }
            if (messenger == null) {
                runCatching { appContext.unbindService(connection) }
                runCatching { replyThread.quitSafely() }
                null
            } else {
                val session = Session(
                    context = appContext,
                    remoteMessenger = messenger,
                    connection = connection,
                    replyThread = replyThread,
                    replyMessenger = replyMessenger,
                    activeJobs = activeJobs
                )
                activeSessionRef.set(session)
                session
            }
        } catch (ce: CancellationException) {
            runCatching { appContext.unbindService(connection) }
            runCatching { replyThread.quitSafely() }
            throw ce
        } catch (_: Throwable) {
            runCatching { appContext.unbindService(connection) }
            runCatching { replyThread.quitSafely() }
            null
        }
    }
}
