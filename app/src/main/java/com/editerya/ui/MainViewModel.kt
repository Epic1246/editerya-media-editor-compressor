package com.editerya.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.editerya.ai.AiModelManager
import com.editerya.data.FfmpegEngine
import com.editerya.data.MediaStoreSaver
import com.editerya.data.PreferencesRepository
import com.editerya.domain.ActivePerformanceStamps
import com.editerya.domain.AiLanguageCatalog
import com.editerya.domain.AiModelDownloadState
import com.editerya.domain.AiSourceLanguage
import com.editerya.domain.AiSubtitleJobState
import com.editerya.domain.AiSubtitlePlanner
import com.editerya.domain.AiSubtitleStack
import com.editerya.domain.AiSubtitleStage
import com.editerya.domain.AiTranslationStyle
import com.editerya.domain.AiTranslationTarget
import com.editerya.domain.AppLanguage
import com.editerya.domain.AppLanguageController
import com.editerya.domain.AudioExtractFormat
import com.editerya.domain.BitDepthOption
import com.editerya.domain.CompletedOutput
import com.editerya.domain.CpuSimdProfile
import com.editerya.domain.EncoderCapabilities
import com.editerya.domain.EncodingState
import com.editerya.domain.FfmpegMath
import com.editerya.domain.FpsOption
import com.editerya.domain.LanguagePreference
import com.editerya.domain.Media3CompatibilityAdvisor
import com.editerya.domain.MediaInfo
import com.editerya.domain.MediaPickSource
import com.editerya.domain.ModeConfigState
import com.editerya.domain.PendingTurboContinuation
import com.editerya.domain.PresetOption
import com.editerya.domain.ProcessingMode
import com.editerya.domain.RemuxOutputFormat
import com.editerya.domain.ResolutionOption
import com.editerya.domain.SubtitleCue
import com.editerya.domain.SubtitleEmbedMode
import com.editerya.domain.SubtitleFontOption
import com.editerya.domain.SubtitleFontSizeOption
import com.editerya.domain.SubtitleParser
import com.editerya.domain.SubtitleSoftsubContainer
import com.editerya.domain.SubtitleTrackInfo
import com.editerya.domain.TrimCutStrategy
import com.editerya.domain.TrimScanState
import com.editerya.domain.TrimSubMode
import com.editerya.domain.TrimTimeChoice
import com.editerya.domain.VideoCodecOption
import com.editerya.service.AiModelDownloadController
import com.editerya.service.AiModelDownloadService
import com.editerya.service.EncodingForegroundService
import com.editerya.service.EncodingJobController
import com.editerya.service.NativeCpuAffinity
import com.editerya.service.RemoteAiSubtitleClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

data class GeneratedSubtitleEntry(
    val id: Long,
    val displayName: String,
    val cues: List<SubtitleCue>,
    val sourceLanguage: String? = null,
    val targetLanguage: String? = null,
    val isDirectTranslation: Boolean = false
)

/**
 * Process-scoped in-memory cache of AI-generated / translated subtitles for the active video source.
 * Survives Back navigation and Activity recreation while the Android app process remains alive,
 * and resets automatically whenever the selected video URI changes or the process is killed.
 */
object GeneratedSubtitleSessionCache {
    private val lock = Any()
    private var videoUri: String? = null
    private var entries: List<GeneratedSubtitleEntry> = emptyList()
    private var activeEntryId: Long? = null
    private var nextId: Long = 1L

    fun syncForVideo(uri: String): Pair<List<GeneratedSubtitleEntry>, Long?> = synchronized(lock) {
        if (videoUri != uri) {
            videoUri = uri
            entries = emptyList()
            activeEntryId = null
        }
        entries to activeEntryId
    }

    fun append(
        uri: String,
        baseDisplayName: String,
        cues: List<SubtitleCue>,
        sourceLanguage: String?,
        targetLanguage: String?,
        isDirectTranslation: Boolean
    ): Pair<List<GeneratedSubtitleEntry>, GeneratedSubtitleEntry> = synchronized(lock) {
        if (videoUri != uri) {
            videoUri = uri
            entries = emptyList()
            activeEntryId = null
        }
        val uniqueName = resolveUniqueDisplayName(baseDisplayName, entries)
        val entry = GeneratedSubtitleEntry(
            id = nextId++,
            displayName = uniqueName,
            cues = cues,
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
            isDirectTranslation = isDirectTranslation
        )
        entries = entries + entry
        activeEntryId = entry.id
        entries to entry
    }

    fun select(uri: String, entryId: Long): GeneratedSubtitleEntry? = synchronized(lock) {
        if (videoUri != uri) return null
        val match = entries.firstOrNull { it.id == entryId } ?: return null
        activeEntryId = match.id
        match
    }

    fun updateActiveCues(uri: String, entryId: Long, cues: List<SubtitleCue>): List<GeneratedSubtitleEntry> = synchronized(lock) {
        if (videoUri != uri) return entries
        entries = entries.map { entry ->
            if (entry.id == entryId) entry.copy(cues = cues) else entry
        }
        entries
    }

    fun clearActiveSelection(uri: String) = synchronized(lock) {
        if (videoUri == uri) {
            activeEntryId = null
        }
    }

    internal fun resetForTests() = synchronized(lock) {
        videoUri = null
        entries = emptyList()
        activeEntryId = null
        nextId = 1L
    }

    private fun resolveUniqueDisplayName(
        baseDisplayName: String,
        existing: List<GeneratedSubtitleEntry>
    ): String {
        val existingNames = existing.map { it.displayName }.toSet()
        if (baseDisplayName !in existingNames) return baseDisplayName
        val stem = baseDisplayName.substringBeforeLast('.', baseDisplayName)
        val ext = baseDisplayName.substringAfterLast('.', "")
        var suffix = 2
        while (true) {
            val candidate = if (ext.isNotEmpty() && stem != baseDisplayName) {
                "$stem ($suffix).$ext"
            } else {
                "$baseDisplayName ($suffix)"
            }
            if (candidate !in existingNames) return candidate
            suffix++
        }
    }
}

data class WorkbenchUiState(
    val mediaInfo: MediaInfo? = null,
    val lastMediaPickSource: MediaPickSource = MediaPickSource.FILE_PICKER,
    val isProbing: Boolean = false,
    val probeError: String? = null,
    val capabilities: EncoderCapabilities = EncoderCapabilities(),
    val activeConfig: ModeConfigState? = null,
    val pendingTurboContinuation: PendingTurboContinuation? = null,
    val validationError: String? = null,
    val audioBitrateTouched: Boolean = false,
    val fpsTouched: Boolean = false,
    val resolutionTouched: Boolean = false,
    val isLoadingSubtitle: Boolean = false,
    val showHistorySheet: Boolean = false,
    val aiSourceLanguage: AiSourceLanguage = AiSourceLanguage.AUTO,
    val aiCustomSourceLanguageCode: String? = null,
    val aiTranslationTarget: AiTranslationTarget = AiTranslationTarget.TO_ENGLISH,
    val aiCustomTargetLanguageCode: String? = null,
    val aiLastActiveTranslationTarget: AiTranslationTarget = AiTranslationTarget.TO_ENGLISH,
    val aiLastActiveCustomTargetCode: String? = null,
    val aiPinnedSecondaryLanguageCode: String? = null,
    val aiTranslationStyle: AiTranslationStyle = AiTranslationStyle.NATURAL_DAILY,
    val aiCustomSystemPrompt: String = "",
    val aiSystemPromptEditedByUser: Boolean = false,
    val isAiStudioExpanded: Boolean = true,
    val aiSubtitlesAutoAdded: Boolean = false,
    val aiUseLoadedSubtitleForTranslation: Boolean = true,
    val generatedSubtitles: List<GeneratedSubtitleEntry> = emptyList(),
    val activeGeneratedSubtitleId: Long? = null,
    val aiInstalledModelIds: Set<String> = emptySet(),
    val aiDownloadState: AiModelDownloadState = AiModelDownloadState(),
    val aiJobState: AiSubtitleJobState = AiSubtitleJobState(),
    val aiExportBanner: String? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val prefsRepo = PreferencesRepository(appContext)

    private val _uiState = MutableStateFlow(WorkbenchUiState())
    val uiState: StateFlow<WorkbenchUiState> = _uiState.asStateFlow()
    private var probeErrorAutoClearJob: Job? = null
    private var mediaProbeJob: Job? = null
    private var keyframeScanJob: Job? = null
    private var subtitleLoadJob: Job? = null
    private var aiSubtitleGenJob: Job? = null
    private var bundledVideoPreloadAttempted: Boolean = false

    val encodingState: StateFlow<EncodingState> = EncodingJobController.state
    val appLanguage: StateFlow<AppLanguage> = AppLanguageController.language
    val languagePreference: StateFlow<LanguagePreference> = AppLanguageController.preference

    val history: StateFlow<List<CompletedOutput>> = prefsRepo.historyFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val appLaunchConfirmed: StateFlow<Boolean?> = prefsRepo.appLaunchConfirmedFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = null
    )

    fun setAppLaunchConfirmed(confirmed: Boolean) {
        viewModelScope.launch {
            prefsRepo.setAppLaunchConfirmed(confirmed)
        }
    }

    init {
        AppLanguageController.init(appContext)
        // Restore active media/config if Activity was recreated while a foreground job is running/finished
        val activeSnapshot = EncodingJobController.activeJobSnapshot
        if (activeSnapshot != null && EncodingJobController.state.value !is EncodingState.Idle) {
            _uiState.update {
                it.copy(
                    mediaInfo = activeSnapshot.media,
                    activeConfig = activeSnapshot.config
                )
            }
        }
        viewModelScope.launch {
            FfmpegEngine.cleanupOrphanTempDirsIfIdle(appContext) {
                EncodingJobController.currentActiveRunId() == 0L &&
                    EncodingJobController.state.value is EncodingState.Idle
            }
            val caps = FfmpegEngine.probeEncoderCapabilities()
            _uiState.update { it.copy(capabilities = caps) }
        }
        viewModelScope.launch {
            prefsRepo.aiPinnedSecondaryLangFlow.collect { savedCode ->
                if (!savedCode.isNullOrBlank() && savedCode != "en" && AiLanguageCatalog.findByCode(savedCode) != null) {
                    _uiState.update { it.copy(aiPinnedSecondaryLanguageCode = savedCode) }
                }
            }
        }
        viewModelScope.launch {
            AiModelDownloadController.state.collect { dlState ->
                _uiState.update { it.copy(aiDownloadState = dlState) }
            }
        }
        viewModelScope.launch {
            var lastRefreshGen = AiModelDownloadController.refreshGeneration.value
            AiModelDownloadController.refreshGeneration.collect { gen ->
                if (gen != lastRefreshGen) {
                    lastRefreshGen = gen
                    refreshAiInstalledModels()
                }
            }
        }
        viewModelScope.launch {
            var lastGen = EncodingJobController.cancelGeneration.value
            EncodingJobController.cancelGeneration.collect { gen ->
                if (gen != lastGen) {
                    lastGen = gen
                    _uiState.update {
                        it.copy(
                            activeConfig = null,
                            pendingTurboContinuation = null,
                            validationError = null
                        )
                    }
                }
            }
        }
    }

    fun setLanguagePreference(pref: LanguagePreference) {
        AppLanguageController.setPreference(appContext, pref)
        _uiState.update { it.copy(probeError = null, validationError = null) }
    }

    fun preloadBundledTestVideoIfNeeded() {
        if (bundledVideoPreloadAttempted) return
        if (_uiState.value.mediaInfo != null || _uiState.value.isProbing) return
        if (EncodingJobController.state.value !is EncodingState.Idle) return
        bundledVideoPreloadAttempted = true
        viewModelScope.launch {
            val videoFile = withContext(Dispatchers.IO) {
                extractBundledTestVideoIfPresent()
            } ?: return@launch
            if (
                _uiState.value.mediaInfo == null &&
                !_uiState.value.isProbing &&
                EncodingJobController.state.value is EncodingState.Idle
            ) {
                onMediaSelected(Uri.fromFile(videoFile), MediaPickSource.FILE_PICKER)
            }
        }
    }

    private fun extractBundledTestVideoIfPresent(): File? {
        val assetDir = "bundled_test_video"
        val preferredName = "El Camino - A Breaking Bad Movie 2019  (2160p NV 10bit Joy)_Kesit (1).mkv"
        val entries = runCatching { appContext.assets.list(assetDir) }.getOrNull().orEmpty()
        val assetName = when {
            entries.contains(preferredName) -> preferredName
            else -> entries.firstOrNull {
                it.endsWith(".mkv", ignoreCase = true) || it.endsWith(".mp4", ignoreCase = true)
            }
        } ?: return null

        val assetPath = "$assetDir/$assetName"
        val outDir = File(appContext.filesDir, assetDir).apply { mkdirs() }
        val target = File(outDir, assetName)
        val expectedLength = runCatching {
            appContext.assets.openFd(assetPath).use { it.length }
        }.getOrDefault(-1L)

        if (target.isFile && target.length() > 0L && (expectedLength <= 0L || target.length() == expectedLength)) {
            return target
        }

        val tmp = File(outDir, "$assetName.tmp")
        return runCatching {
            appContext.assets.open(assetPath).use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target.takeIf { it.isFile && it.length() > 0L }
        }.getOrElse {
            runCatching { tmp.delete() }
            null
        }
    }

    fun onMediaSelected(uri: Uri, source: MediaPickSource? = null) {
        val currentEncoding = EncodingJobController.state.value
        if (currentEncoding is EncodingState.Running || _uiState.value.aiJobState.isRunning) {
            showProbeError(AppLanguageController.currentStrings().errEncodingInProgress)
            return
        }
        if (currentEncoding !is EncodingState.Idle) {
            EncodingJobController.forceResetToIdle()
        }
        keyframeScanJob?.cancel()
        keyframeScanJob = null
        mediaProbeJob?.cancel()
        mediaProbeJob = viewModelScope.launch {
            val (cachedSubs, cachedActiveId) = GeneratedSubtitleSessionCache.syncForVideo(uri.toString())
            _uiState.update {
                it.copy(
                    lastMediaPickSource = source ?: it.lastMediaPickSource,
                    isProbing = true,
                    probeError = null,
                    activeConfig = null,
                    pendingTurboContinuation = null,
                    validationError = null,
                    aiSubtitlesAutoAdded = false,
                    isAiStudioExpanded = true,
                    generatedSubtitles = cachedSubs,
                    activeGeneratedSubtitleId = cachedActiveId,
                    aiJobState = if (it.aiJobState.isRunning) it.aiJobState else AiSubtitleJobState(),
                    aiExportBanner = null
                )
            }
            try {
                val info = FfmpegEngine.probeMedia(appContext, uri)
                val (syncedSubs, syncedActiveId) = GeneratedSubtitleSessionCache.syncForVideo(info.uri.toString())
                _uiState.update {
                    it.copy(
                        mediaInfo = info,
                        isProbing = false,
                        probeError = null,
                        generatedSubtitles = syncedSubs,
                        activeGeneratedSubtitleId = syncedActiveId
                    )
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val s = AppLanguageController.currentStrings()
                _uiState.update { it.copy(isProbing = false) }
                showProbeError(s.errAnalyzeFailed(FfmpegEngine.describeError(t)))
            }
        }
    }

    internal fun setMediaInfoForTests(media: MediaInfo) {
        _uiState.update { it.copy(mediaInfo = media) }
    }

    fun selectMode(mode: ProcessingMode) {
        val s = AppLanguageController.currentStrings()
        val media = _uiState.value.mediaInfo
        if (media == null) {
            showProbeError(s.errSelectMediaFirst)
            return
        }
        if (mode.requiresVideo && !media.hasVideo) {
            showProbeError(s.errNoVideoTrack)
            return
        }
        if (mode.requiresAudio && !media.hasAudio) {
            showProbeError(s.errNoAudioTrack)
            return
        }

        val defaultTargetMb = when (mode) {
            ProcessingMode.DISCORD_20MB -> "20"
            ProcessingMode.WHATSAPP_100MB -> "100"
            ProcessingMode.GMAIL_25MB -> "25"
            ProcessingMode.CUSTOM_SIZE -> "10"
            else -> "20"
        }
        val isTwoPassMode = mode == ProcessingMode.DISCORD_20MB ||
            mode == ProcessingMode.WHATSAPP_100MB ||
            mode == ProcessingMode.GMAIL_25MB ||
            mode == ProcessingMode.CUSTOM_SIZE
        val defaultPreset = if (isTwoPassMode) PresetOption.SLOW else PresetOption.FAST
        val baseAudioKbps = when (mode) {
            ProcessingMode.DISCORD_20MB,
            ProcessingMode.WHATSAPP_100MB,
            ProcessingMode.GMAIL_25MB,
            ProcessingMode.CUSTOM_SIZE -> FfmpegMath.defaultAudioBitrateForTwoPass(
                FfmpegMath.parsePositiveDouble(defaultTargetMb) ?: 10.0
            )
            ProcessingMode.TRIM_VIDEO -> 192
            else -> 256
        }
        val defaultAudioInt = FfmpegMath.resolveDefaultAudioBitrate(
            baseDefaultKbps = baseAudioKbps,
            sourceKbps = media.audioBitrateKbps,
            isLosslessSource = media.isLosslessAudio,
            maxKbps = 768,
            sourceCodec = media.audioCodec
        )
        val defaultAudioKbps = defaultAudioInt.toString()
        val (defaultFps, defaultResolution) = if (isTwoPassMode) {
            val targetMb = FfmpegMath.parsePositiveDouble(defaultTargetMb) ?: 20.0
            FfmpegMath.recommendTargetSizeFpsAndResolution(
                media = media,
                targetMb = targetMb,
                durationSec = media.durationSec,
                audioBitrateKbps = if (media.hasAudio) defaultAudioInt else 0,
                codec = VideoCodecOption.H264,
                fpsTouched = false,
                resolutionTouched = false,
                currentFps = FpsOption.ORIGINAL,
                currentResolution = ResolutionOption.ORIGINAL
            )
        } else {
            FpsOption.ORIGINAL to ResolutionOption.ORIGINAL
        }

        val defaultSubEmbedMode = if (_uiState.value.capabilities.libassSupportsHardsub) {
            SubtitleEmbedMode.HARDSUB
        } else {
            SubtitleEmbedMode.SOFTSUB
        }

        val (sessionSubs, sessionActiveId) = if (mode == ProcessingMode.EMBED_SUBTITLES) {
            GeneratedSubtitleSessionCache.syncForVideo(media.uri.toString())
        } else {
            _uiState.value.generatedSubtitles to _uiState.value.activeGeneratedSubtitleId
        }
        val restoredSubEntry = if (mode == ProcessingMode.EMBED_SUBTITLES && sessionSubs.isNotEmpty()) {
            sessionSubs.firstOrNull { it.id == sessionActiveId } ?: sessionSubs.last()
        } else null

        val initialConfig = ModeConfigState(
            mode = mode,
            targetMbInput = defaultTargetMb,
            codec = VideoCodecOption.H264,
            bitDepth = BitDepthOption.BIT_8,
            fps = defaultFps,
            resolution = defaultResolution,
            preset = defaultPreset,
            audioBitrateInput = defaultAudioKbps,
            trimSubMode = TrimSubMode.FULL_LOSSLESS,
            audioExtractFormat = AudioExtractFormat.ORIGINAL,
            preserveSubtitles = false,
            remuxFormat = RemuxOutputFormat.MP4,
            subtitleEmbedMode = defaultSubEmbedMode,
            subtitleSourceName = restoredSubEntry?.displayName ?: "",
            subtitleCues = restoredSubEntry?.cues ?: emptyList(),
            customCommandInput = ""
        )

        keyframeScanJob?.cancel()
        keyframeScanJob = null
        subtitleLoadJob?.cancel()
        subtitleLoadJob = null
        _uiState.update {
            it.copy(
                activeConfig = initialConfig,
                pendingTurboContinuation = null,
                validationError = null,
                audioBitrateTouched = false,
                fpsTouched = false,
                resolutionTouched = false,
                isLoadingSubtitle = false,
                probeError = null,
                aiSubtitlesAutoAdded = restoredSubEntry != null,
                isAiStudioExpanded = restoredSubEntry == null,
                generatedSubtitles = sessionSubs,
                activeGeneratedSubtitleId = restoredSubEntry?.id ?: sessionActiveId,
                aiJobState = if (it.aiJobState.isRunning) it.aiJobState else AiSubtitleJobState(),
                aiExportBanner = null
            )
        }
        if (mode == ProcessingMode.EMBED_SUBTITLES) {
            refreshAiInstalledModels()
        }
    }

    fun closeConfig() {
        keyframeScanJob?.cancel()
        keyframeScanJob = null
        subtitleLoadJob?.cancel()
        subtitleLoadJob = null
        _uiState.update {
            it.copy(
                activeConfig = null,
                pendingTurboContinuation = null,
                validationError = null,
                isLoadingSubtitle = false
            )
        }
    }

    private fun isTargetSizeMode(mode: ProcessingMode): Boolean =
        mode == ProcessingMode.DISCORD_20MB ||
            mode == ProcessingMode.WHATSAPP_100MB ||
            mode == ProcessingMode.GMAIL_25MB ||
            mode == ProcessingMode.CUSTOM_SIZE

    private fun resolveConfigTargetMb(cfg: ModeConfigState): Double? = when (cfg.mode) {
        ProcessingMode.DISCORD_20MB -> 20.0
        ProcessingMode.WHATSAPP_100MB -> 100.0
        ProcessingMode.GMAIL_25MB -> 25.0
        ProcessingMode.CUSTOM_SIZE -> FfmpegMath.parsePositiveDouble(cfg.targetMbInput)
        else -> null
    }

    private fun applyTargetSizeAutoRecommendations(
        media: MediaInfo?,
        cfg: ModeConfigState,
        fpsTouched: Boolean,
        resolutionTouched: Boolean
    ): ModeConfigState {
        if (!isTargetSizeMode(cfg.mode)) return cfg
        val targetMb = resolveConfigTargetMb(cfg)
        val effectiveDur = media?.durationSec ?: FfmpegMath.parsePositiveDouble(cfg.manualDurationInput)
        val effectiveAudioKbps = if (targetMb != null) {
            FfmpegMath.resolveEffectiveTargetSizeAudioBitrateKbps(media, cfg, targetMb)
        } else {
            0
        }
        val (newFps, newResolution) = FfmpegMath.recommendTargetSizeFpsAndResolution(
            media = media,
            targetMb = targetMb,
            durationSec = effectiveDur,
            audioBitrateKbps = effectiveAudioKbps,
            codec = cfg.codec,
            fpsTouched = fpsTouched,
            resolutionTouched = resolutionTouched,
            currentFps = cfg.fps,
            currentResolution = cfg.resolution
        )
        return cfg.copy(
            fps = newFps,
            resolution = newResolution
        )
    }

    fun updateTargetMb(value: String) {
        _uiState.update { state ->
            val cfg = state.activeConfig ?: return@update state
            val media = state.mediaInfo
            val parsedMb = FfmpegMath.parsePositiveDouble(value)
            val newAudio = if (!state.audioBitrateTouched && parsedMb != null) {
                val baseAudio = FfmpegMath.defaultAudioBitrateForTwoPass(parsedMb)
                FfmpegMath.resolveDefaultAudioBitrate(
                    baseDefaultKbps = baseAudio,
                    sourceKbps = media?.audioBitrateKbps,
                    isLosslessSource = media?.isLosslessAudio == true,
                    maxKbps = 768,
                    sourceCodec = media?.audioCodec
                ).toString()
            } else {
                cfg.audioBitrateInput
            }
            val updatedCfg = applyTargetSizeAutoRecommendations(
                media = media,
                cfg = cfg.copy(
                    targetMbInput = value,
                    audioBitrateInput = newAudio
                ),
                fpsTouched = state.fpsTouched,
                resolutionTouched = state.resolutionTouched
            )
            state.copy(
                activeConfig = updatedCfg,
                validationError = null
            )
        }
    }

    fun updateManualDuration(value: String) {
        _uiState.update { state ->
            val cfg = state.activeConfig ?: return@update state
            val updatedCfg = applyTargetSizeAutoRecommendations(
                media = state.mediaInfo,
                cfg = cfg.copy(manualDurationInput = value),
                fpsTouched = state.fpsTouched,
                resolutionTouched = state.resolutionTouched
            )
            state.copy(
                activeConfig = updatedCfg,
                validationError = null
            )
        }
    }

    fun updateCodec(codec: VideoCodecOption) {
        _uiState.update { state ->
            val cfg = state.activeConfig ?: return@update state
            val media = state.mediaInfo
            val caps = state.capabilities
            val recommendedBitDepth = when (codec) {
                VideoCodecOption.H265 -> {
                    val inputHighBit = media?.bitDepthIn == "10bit" || media?.bitDepthIn == "12bit"
                    if (inputHighBit && caps.x265Supports10Bit) BitDepthOption.BIT_10 else BitDepthOption.BIT_8
                }
                VideoCodecOption.H264 -> BitDepthOption.BIT_8
            }
            val updatedCfg = applyTargetSizeAutoRecommendations(
                media = media,
                cfg = cfg.copy(codec = codec, bitDepth = recommendedBitDepth),
                fpsTouched = state.fpsTouched,
                resolutionTouched = state.resolutionTouched
            )
            state.copy(
                activeConfig = updatedCfg,
                validationError = null
            )
        }
    }

    fun updateBitDepth(bitDepth: BitDepthOption) {
        updateConfig { cfg ->
            val safeBitDepth = if (cfg.codec == VideoCodecOption.H264) BitDepthOption.BIT_8 else bitDepth
            cfg.copy(bitDepth = safeBitDepth)
        }
    }

    fun updateFps(fps: FpsOption) {
        _uiState.update { state ->
            val cfg = state.activeConfig ?: return@update state
            val updatedCfg = applyTargetSizeAutoRecommendations(
                media = state.mediaInfo,
                cfg = cfg.copy(fps = fps),
                fpsTouched = true,
                resolutionTouched = state.resolutionTouched
            )
            state.copy(
                activeConfig = updatedCfg,
                fpsTouched = true,
                validationError = null
            )
        }
    }

    fun updateResolution(resolution: ResolutionOption) {
        _uiState.update { state ->
            val cfg = state.activeConfig ?: return@update state
            val updatedCfg = applyTargetSizeAutoRecommendations(
                media = state.mediaInfo,
                cfg = cfg.copy(resolution = resolution),
                fpsTouched = state.fpsTouched,
                resolutionTouched = true
            )
            state.copy(
                activeConfig = updatedCfg,
                resolutionTouched = true,
                validationError = null
            )
        }
    }

    fun updatePreset(preset: PresetOption) {
        updateConfig { it.copy(preset = preset) }
    }

    fun updateAudioBitrate(value: String) {
        _uiState.update { state ->
            val cfg = state.activeConfig ?: return@update state
            val updatedCfg = applyTargetSizeAutoRecommendations(
                media = state.mediaInfo,
                cfg = cfg.copy(audioBitrateInput = value),
                fpsTouched = state.fpsTouched,
                resolutionTouched = state.resolutionTouched
            )
            state.copy(
                activeConfig = updatedCfg,
                audioBitrateTouched = true,
                validationError = null
            )
        }
    }

    fun updateStartTime(value: String) {
        val curCfg = _uiState.value.activeConfig
        val autoRefresh = curCfg != null &&
            curCfg.mode == ProcessingMode.TRIM_VIDEO &&
            curCfg.trimCutStrategy == TrimCutStrategy.LOSSLESS_KEYFRAME &&
            curCfg.trimScan.panelExpanded
        val isBlank = value.trim().isEmpty()

        keyframeScanJob?.cancel()
        keyframeScanJob = null
        updateConfig {
            it.copy(
                startTimeInput = value,
                selectedStartKfSec = null,
                trimScan = it.trimScan.copy(
                    isScanning = false,
                    startScan = if (!autoRefresh || isBlank) null else it.trimScan.startScan,
                    error = null
                )
            )
        }
        if (autoRefresh && !isBlank) {
            scheduleAutoKeyframeRescan(debounceMs = 280L)
        }
    }

    fun updateEndTime(value: String) {
        val curCfg = _uiState.value.activeConfig
        val autoRefresh = curCfg != null &&
            curCfg.mode == ProcessingMode.TRIM_VIDEO &&
            curCfg.trimCutStrategy == TrimCutStrategy.LOSSLESS_KEYFRAME &&
            curCfg.trimScan.panelExpanded
        val isBlank = value.trim().isEmpty()

        keyframeScanJob?.cancel()
        keyframeScanJob = null
        updateConfig {
            it.copy(
                endTimeInput = value,
                selectedEndKfSec = null,
                trimScan = it.trimScan.copy(
                    isScanning = false,
                    endScan = if (!autoRefresh || isBlank) null else it.trimScan.endScan,
                    error = null
                )
            )
        }
        if (autoRefresh && !isBlank) {
            scheduleAutoKeyframeRescan(debounceMs = 280L)
        }
    }

    fun updateTrimRangeFromSlider(
        startSec: Double,
        endSec: Double,
        updateStart: Boolean = true,
        updateEnd: Boolean = true,
        isDragFinished: Boolean = true
    ) {
        val curCfg = _uiState.value.activeConfig
        val autoRefresh = curCfg != null &&
            curCfg.mode == ProcessingMode.TRIM_VIDEO &&
            curCfg.trimCutStrategy == TrimCutStrategy.LOSSLESS_KEYFRAME &&
            curCfg.trimScan.panelExpanded

        keyframeScanJob?.cancel()
        keyframeScanJob = null
        val formattedStart = FfmpegMath.formatSliderTimestamp(startSec)
        val formattedEnd = FfmpegMath.formatSliderTimestamp(endSec)
        updateConfig { cfg ->
            val applyStart = updateStart || cfg.startTimeInput.isBlank()
            val applyEnd = updateEnd || cfg.endTimeInput.isBlank()
            val nextStartInput = if (applyStart) formattedStart else cfg.startTimeInput
            val nextEndInput = if (applyEnd) formattedEnd else cfg.endTimeInput
            val startModified = applyStart && nextStartInput != cfg.startTimeInput
            val endModified = applyEnd && nextEndInput != cfg.endTimeInput

            cfg.copy(
                startTimeInput = nextStartInput,
                endTimeInput = nextEndInput,
                selectedStartKfSec = if (applyStart) null else cfg.selectedStartKfSec,
                selectedEndKfSec = if (applyEnd) null else cfg.selectedEndKfSec,
                trimScan = if (autoRefresh) {
                    // Keep panel open & previous pills visible while dragging (zero layout jump)
                    cfg.trimScan.copy(isScanning = false, error = null)
                } else {
                    cfg.trimScan.copy(
                        isScanning = false,
                        startScan = if (startModified || applyStart) null else cfg.trimScan.startScan,
                        endScan = if (endModified || applyEnd) null else cfg.trimScan.endScan,
                        error = null
                    )
                }
            )
        }
        if (autoRefresh) {
            scheduleAutoKeyframeRescan(
                debounceMs = if (isDragFinished) 60L else 240L,
                syncInputsOnComplete = isDragFinished
            )
        }
    }

    fun selectTrimCutStrategy(strategy: TrimCutStrategy) {
        val current = _uiState.value.activeConfig ?: return
        when (strategy) {
            TrimCutStrategy.LOSSLESS_KEYFRAME -> {
                updateConfig { cfg ->
                    val nextSubMode = if (!cfg.trimSubMode.requiresLosslessKeyframes) {
                        TrimSubMode.FULL_LOSSLESS
                    } else {
                        cfg.trimSubMode
                    }
                    cfg.copy(
                        trimCutStrategy = TrimCutStrategy.LOSSLESS_KEYFRAME,
                        trimTimeChoice = TrimTimeChoice.SNAP_KEYFRAMES,
                        trimSubMode = nextSubMode
                    )
                }
                val startStr = current.startTimeInput.trim().replace(" ", "")
                val endStr = current.endTimeInput.trim().replace(" ", "")
                val needsScan = (startStr.isNotEmpty() && current.trimScan.startScan == null) ||
                    (endStr.isNotEmpty() && current.trimScan.endScan == null)
                if (needsScan && !current.trimScan.isScanning) {
                    scanTrimKeyframes()
                }
            }
            TrimCutStrategy.PRECISE_REENCODE -> {
                keyframeScanJob?.cancel()
                keyframeScanJob = null
                updateConfig { cfg ->
                    val nextSubMode = if (cfg.trimSubMode.requiresLosslessKeyframes) {
                        TrimSubMode.CRF_AUDIO_COPY
                    } else {
                        cfg.trimSubMode
                    }
                    cfg.copy(
                        trimCutStrategy = TrimCutStrategy.PRECISE_REENCODE,
                        trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES,
                        trimSubMode = nextSubMode,
                        trimScan = cfg.trimScan.copy(isScanning = false)
                    )
                }
            }
        }
    }

    fun applyNearbyKeyframeToStart(kfSec: Double) {
        keyframeScanJob?.cancel()
        keyframeScanJob = null
        val formatted = FfmpegMath.formatKeyframeTime(kfSec)
        updateConfig { current ->
            current.copy(
                startTimeInput = formatted,
                selectedStartKfSec = kfSec,
                trimCutStrategy = TrimCutStrategy.LOSSLESS_KEYFRAME,
                trimTimeChoice = TrimTimeChoice.SNAP_KEYFRAMES,
                trimScan = current.trimScan.copy(isScanning = false, error = null)
            )
        }
    }

    fun applyNearbyKeyframeToEnd(kfSec: Double) {
        keyframeScanJob?.cancel()
        keyframeScanJob = null
        val formatted = FfmpegMath.formatKeyframeTime(kfSec)
        updateConfig { current ->
            current.copy(
                endTimeInput = formatted,
                selectedEndKfSec = kfSec,
                trimCutStrategy = TrimCutStrategy.LOSSLESS_KEYFRAME,
                trimTimeChoice = TrimTimeChoice.SNAP_KEYFRAMES,
                trimScan = current.trimScan.copy(isScanning = false, error = null)
            )
        }
    }

    fun updateTrimTimeChoice(choice: TrimTimeChoice) {
        updateConfig { it.copy(trimTimeChoice = choice) }
    }

    fun updateTrimSubMode(subMode: TrimSubMode) {
        if (!subMode.requiresLosslessKeyframes) {
            keyframeScanJob?.cancel()
            keyframeScanJob = null
        }
        updateConfig { current ->
            when {
                current.trimCutStrategy == TrimCutStrategy.PRECISE_REENCODE && subMode.requiresLosslessKeyframes ->
                    current
                !subMode.requiresLosslessKeyframes ->
                    current.copy(
                        trimSubMode = subMode,
                        trimCutStrategy = TrimCutStrategy.PRECISE_REENCODE,
                        trimTimeChoice = TrimTimeChoice.RAW_USER_TIMES,
                        trimScan = current.trimScan.copy(isScanning = false)
                    )
                else ->
                    current.copy(trimSubMode = subMode)
            }
        }
    }

    fun updateAudioExtractFormat(format: AudioExtractFormat) {
        _uiState.update { state ->
            val cfg = state.activeConfig ?: return@update state
            val media = state.mediaInfo
            val maxKbps = if (format == AudioExtractFormat.MP3) 320 else 768
            val adjustedBitrate = if (!state.audioBitrateTouched) {
                FfmpegMath.resolveDefaultAudioBitrate(
                    baseDefaultKbps = 256,
                    sourceKbps = media?.audioBitrateKbps,
                    isLosslessSource = media?.isLosslessAudio == true,
                    maxKbps = maxKbps,
                    sourceCodec = media?.audioCodec
                ).toString()
            } else if (format == AudioExtractFormat.MP3) {
                val parsed = FfmpegMath.parseAudioBitrateInput(cfg.audioBitrateInput)
                if (parsed != null && parsed > 320) "320" else cfg.audioBitrateInput
            } else {
                cfg.audioBitrateInput
            }
            state.copy(
                activeConfig = cfg.copy(audioExtractFormat = format, audioBitrateInput = adjustedBitrate),
                validationError = null
            )
        }
    }

    fun updateCustomCommand(command: String) {
        updateConfig { it.copy(customCommandInput = command) }
    }

    fun updatePreserveSubtitles(preserve: Boolean) {
        updateConfig { it.copy(preserveSubtitles = preserve) }
    }

    fun updateRemuxFormat(format: RemuxOutputFormat) {
        updateConfig { it.copy(remuxFormat = format) }
    }

    fun updateSubtitleEmbedMode(embedMode: SubtitleEmbedMode) {
        updateConfig { it.copy(subtitleEmbedMode = embedMode) }
    }

    fun updateSubtitleFont(font: SubtitleFontOption) {
        updateConfig { it.copy(subtitleFont = font) }
    }

    fun updateSubtitleFontSize(size: SubtitleFontSizeOption) {
        updateConfig { it.copy(subtitleFontSize = size) }
    }

    fun updateSubtitleSoftsubContainer(container: SubtitleSoftsubContainer) {
        updateConfig { it.copy(subtitleSoftsubContainer = container) }
    }

    fun loadExternalSubtitleUri(uri: Uri) {
        subtitleLoadJob?.cancel()
        subtitleLoadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingSubtitle = true, validationError = null) }
            try {
                val loaded = FfmpegEngine.readExternalSubtitleFile(appContext, uri)
                _uiState.update { state ->
                    val cfg = state.activeConfig ?: return@update state.copy(isLoadingSubtitle = false)
                    val hasCues = loaded.cues.any { it.text.isNotBlank() }
                    val restoredTarget = if (hasCues && state.aiTranslationTarget == AiTranslationTarget.ORIGINAL_ONLY) {
                        state.aiLastActiveTranslationTarget.takeUnless { it == AiTranslationTarget.ORIGINAL_ONLY }
                            ?: if (AppLanguageController.language.value == AppLanguage.TR) AiTranslationTarget.TO_TURKISH else AiTranslationTarget.TO_ENGLISH
                    } else {
                        state.aiTranslationTarget
                    }
                    val restoredCustomTarget = if (restoredTarget == AiTranslationTarget.CUSTOM && state.aiCustomTargetLanguageCode.isNullOrBlank()) {
                        state.aiLastActiveCustomTargetCode
                    } else {
                        state.aiCustomTargetLanguageCode
                    }
                    state.mediaInfo?.uri?.toString()?.let { GeneratedSubtitleSessionCache.clearActiveSelection(it) }
                    state.copy(
                        isLoadingSubtitle = false,
                        aiSubtitlesAutoAdded = false,
                        aiUseLoadedSubtitleForTranslation = hasCues,
                        activeGeneratedSubtitleId = null,
                        aiTranslationTarget = restoredTarget,
                        aiCustomTargetLanguageCode = restoredCustomTarget,
                        aiExportBanner = null,
                        activeConfig = cfg.copy(
                            subtitleSourceName = loaded.fileName,
                            subtitleCues = loaded.cues,
                            subtitleSourceEmbeddedIndex = null
                        ),
                        validationError = if (loaded.cues.isEmpty()) {
                            AppLanguageController.currentStrings().errNoSubtitlesLoaded
                        } else null
                    )
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val curS = AppLanguageController.currentStrings()
                _uiState.update {
                    it.copy(
                        isLoadingSubtitle = false,
                        validationError = curS.errSubtitleLoadFailed(t.message ?: curS.errUnknown)
                    )
                }
            }
        }
    }

    fun selectGeneratedSubtitle(entryId: Long) {
        val mediaUri = _uiState.value.mediaInfo?.uri?.toString()
        val match = (if (mediaUri != null) GeneratedSubtitleSessionCache.select(mediaUri, entryId) else null)
            ?: _uiState.value.generatedSubtitles.firstOrNull { it.id == entryId }
            ?: return
        _uiState.update { state ->
            val cfg = state.activeConfig ?: return@update state
            state.copy(
                activeConfig = cfg.copy(
                    subtitleSourceName = match.displayName,
                    subtitleCues = match.cues,
                    subtitleSourceEmbeddedIndex = null
                ),
                aiSubtitlesAutoAdded = true,
                activeGeneratedSubtitleId = match.id,
                aiExportBanner = null,
                validationError = null
            )
        }
    }

    fun setAiUseLoadedSubtitleMode(useLoaded: Boolean) {
        _uiState.update { state ->
            val restoredTarget = if (useLoaded && state.aiTranslationTarget == AiTranslationTarget.ORIGINAL_ONLY) {
                state.aiLastActiveTranslationTarget.takeUnless { it == AiTranslationTarget.ORIGINAL_ONLY }
                    ?: if (AppLanguageController.language.value == AppLanguage.TR) AiTranslationTarget.TO_TURKISH else AiTranslationTarget.TO_ENGLISH
            } else {
                state.aiTranslationTarget
            }
            val restoredCustomTarget = if (restoredTarget == AiTranslationTarget.CUSTOM && state.aiCustomTargetLanguageCode.isNullOrBlank()) {
                state.aiLastActiveCustomTargetCode
            } else {
                state.aiCustomTargetLanguageCode
            }
            state.copy(
                aiUseLoadedSubtitleForTranslation = useLoaded,
                aiTranslationTarget = restoredTarget,
                aiCustomTargetLanguageCode = restoredCustomTarget
            )
        }
    }

    fun loadEmbeddedSubtitleTrack(track: SubtitleTrackInfo) {
        val media = _uiState.value.mediaInfo ?: return
        subtitleLoadJob?.cancel()
        subtitleLoadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingSubtitle = true, validationError = null) }
            try {
                val cues = FfmpegEngine.extractEmbeddedSubtitleCues(
                    context = appContext,
                    uri = media.uri,
                    subtitleStreamIndex = track.subtitleStreamIndex
                )
                val label = buildString {
                    append(track.formatTag)
                    if (!track.language.isNullOrBlank()) append(" (${track.language.uppercase()})")
                    else if (!track.title.isNullOrBlank()) append(" (${track.title.take(14)})")
                    else append(" #${track.subtitleStreamIndex + 1}")
                }
                _uiState.update { state ->
                    val cfg = state.activeConfig ?: return@update state.copy(isLoadingSubtitle = false)
                    val hasCues = cues.any { it.text.isNotBlank() }
                    val restoredTarget = if (hasCues && state.aiTranslationTarget == AiTranslationTarget.ORIGINAL_ONLY) {
                        state.aiLastActiveTranslationTarget.takeUnless { it == AiTranslationTarget.ORIGINAL_ONLY }
                            ?: if (AppLanguageController.language.value == AppLanguage.TR) AiTranslationTarget.TO_TURKISH else AiTranslationTarget.TO_ENGLISH
                    } else {
                        state.aiTranslationTarget
                    }
                    val restoredCustomTarget = if (restoredTarget == AiTranslationTarget.CUSTOM && state.aiCustomTargetLanguageCode.isNullOrBlank()) {
                        state.aiLastActiveCustomTargetCode
                    } else {
                        state.aiCustomTargetLanguageCode
                    }
                    GeneratedSubtitleSessionCache.clearActiveSelection(media.uri.toString())
                    state.copy(
                        isLoadingSubtitle = false,
                        aiSubtitlesAutoAdded = false,
                        aiUseLoadedSubtitleForTranslation = hasCues,
                        activeGeneratedSubtitleId = null,
                        aiTranslationTarget = restoredTarget,
                        aiCustomTargetLanguageCode = restoredCustomTarget,
                        aiExportBanner = null,
                        activeConfig = cfg.copy(
                            subtitleSourceName = label,
                            subtitleCues = cues,
                            subtitleSourceEmbeddedIndex = track.subtitleStreamIndex
                        ),
                        validationError = if (cues.isEmpty()) {
                            AppLanguageController.currentStrings().errNoSubtitlesLoaded
                        } else null
                    )
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val curS = AppLanguageController.currentStrings()
                _uiState.update {
                    it.copy(
                        isLoadingSubtitle = false,
                        validationError = curS.errSubtitleLoadFailed(t.message ?: curS.errUnknown)
                    )
                }
            }
        }
    }

    private fun syncActiveGeneratedSubtitleCues() {
        val cur = _uiState.value
        val activeId = cur.activeGeneratedSubtitleId ?: return
        val mediaUri = cur.mediaInfo?.uri?.toString() ?: return
        val updatedCues = cur.activeConfig?.subtitleCues ?: return
        val updatedEntries = GeneratedSubtitleSessionCache.updateActiveCues(mediaUri, activeId, updatedCues)
        _uiState.update { it.copy(generatedSubtitles = updatedEntries) }
    }

    fun updateSubtitleCue(
        cueId: Long,
        newText: String,
        newStartSec: Double? = null,
        newEndSec: Double? = null
    ) {
        updateConfig { cfg ->
            val updated = cfg.subtitleCues.map { cue ->
                if (cue.id == cueId) {
                    val s = (newStartSec ?: cue.startSec).coerceAtLeast(0.0)
                    val e = maxOf(newEndSec ?: cue.endSec, s + 0.1)
                    cue.copy(startSec = s, endSec = e, text = newText)
                } else {
                    cue
                }
            }
            val finalList = if (newStartSec != null || newEndSec != null) {
                updated.sortedWith(compareBy<SubtitleCue> { it.startSec }.thenBy { it.endSec })
            } else {
                updated
            }
            cfg.copy(subtitleCues = finalList)
        }
        syncActiveGeneratedSubtitleCues()
    }

    fun addSubtitleCueAt(timeSec: Double): Long {
        val mediaDur = _uiState.value.mediaInfo?.durationSec
        val safeStart = if (mediaDur != null && mediaDur > 0.3) {
            timeSec.coerceIn(0.0, (mediaDur - 0.2).coerceAtLeast(0.0))
        } else {
            timeSec.coerceAtLeast(0.0)
        }
        val safeEnd = if (mediaDur != null && mediaDur > safeStart + 0.2) {
            (safeStart + 1.5).coerceAtMost(mediaDur)
        } else {
            safeStart + 1.5
        }
        val nextId = ((_uiState.value.activeConfig?.subtitleCues?.maxOfOrNull { it.id } ?: 0L) + 1L)
        updateConfig { cfg ->
            val nextList = (cfg.subtitleCues + SubtitleCue(
                id = nextId,
                startSec = safeStart,
                endSec = maxOf(safeEnd, safeStart + 0.2),
                text = ""
            )).sortedWith(compareBy<SubtitleCue> { it.startSec }.thenBy { it.endSec })
            cfg.copy(
                subtitleSourceName = cfg.subtitleSourceName.ifBlank { "manual.srt" },
                subtitleCues = nextList
            )
        }
        syncActiveGeneratedSubtitleCues()
        return nextId
    }

    fun deleteSubtitleCue(cueId: Long) {
        updateConfig { cfg ->
            cfg.copy(subtitleCues = cfg.subtitleCues.filterNot { it.id == cueId })
        }
        syncActiveGeneratedSubtitleCues()
    }

    fun toggleAiStudioExpanded() {
        _uiState.update { it.copy(isAiStudioExpanded = !it.isAiStudioExpanded) }
    }

    fun setAiStudioExpanded(expanded: Boolean) {
        _uiState.update { it.copy(isAiStudioExpanded = expanded) }
    }

    fun selectAiSourceLanguage(language: AiSourceLanguage) {
        _uiState.update {
            it.copy(
                aiSourceLanguage = language,
                aiCustomSourceLanguageCode = if (language == AiSourceLanguage.CUSTOM) it.aiCustomSourceLanguageCode else null
            )
        }
    }

    fun selectAiCustomSourceLanguage(langCode: String) {
        val clean = langCode.trim()
        if (clean.isEmpty()) return
        when (clean.lowercase()) {
            "en" -> selectAiSourceLanguage(AiSourceLanguage.ENGLISH)
            "tr" -> selectAiSourceLanguage(AiSourceLanguage.TURKISH)
            else -> _uiState.update {
                it.copy(
                    aiSourceLanguage = AiSourceLanguage.CUSTOM,
                    aiCustomSourceLanguageCode = clean
                )
            }
        }
    }

    fun selectAiTranslationTarget(target: AiTranslationTarget) {
        _uiState.update { cur ->
            val customCode = if (target == AiTranslationTarget.CUSTOM) cur.aiCustomTargetLanguageCode else null
            cur.copy(
                aiTranslationTarget = target,
                aiCustomTargetLanguageCode = customCode,
                aiLastActiveTranslationTarget = if (target != AiTranslationTarget.ORIGINAL_ONLY) target else cur.aiLastActiveTranslationTarget,
                aiLastActiveCustomTargetCode = if (target != AiTranslationTarget.ORIGINAL_ONLY) customCode else cur.aiLastActiveCustomTargetCode
            )
        }
    }

    fun toggleAiNoTranslation() {
        _uiState.update { cur ->
            if (cur.aiTranslationTarget == AiTranslationTarget.ORIGINAL_ONLY) {
                val restored = cur.aiLastActiveTranslationTarget
                    .takeUnless { it == AiTranslationTarget.ORIGINAL_ONLY }
                    ?: AiTranslationTarget.TO_ENGLISH
                cur.copy(
                    aiTranslationTarget = restored,
                    aiCustomTargetLanguageCode = if (restored == AiTranslationTarget.CUSTOM) cur.aiLastActiveCustomTargetCode else null
                )
            } else {
                cur.copy(
                    aiLastActiveTranslationTarget = cur.aiTranslationTarget,
                    aiLastActiveCustomTargetCode = cur.aiCustomTargetLanguageCode,
                    aiTranslationTarget = AiTranslationTarget.ORIGINAL_ONLY,
                    aiCustomTargetLanguageCode = null
                )
            }
        }
    }

    fun selectAiCustomTargetLanguage(langCode: String) {
        val clean = langCode.trim()
        if (clean.isEmpty()) return
        when (clean.lowercase()) {
            "tr" -> selectAiTranslationTarget(AiTranslationTarget.TO_TURKISH)
            "en" -> selectAiTranslationTarget(AiTranslationTarget.TO_ENGLISH)
            else -> _uiState.update {
                it.copy(
                    aiTranslationTarget = AiTranslationTarget.CUSTOM,
                    aiCustomTargetLanguageCode = clean,
                    aiLastActiveTranslationTarget = AiTranslationTarget.CUSTOM,
                    aiLastActiveCustomTargetCode = clean
                )
            }
        }
    }

    fun setAiPinnedSecondaryLanguage(
        langCode: String,
        applyToSource: Boolean = false,
        applyToTarget: Boolean = false
    ) {
        val clean = langCode.trim().lowercase(java.util.Locale.US)
        if (clean.isEmpty() || clean == "en" || AiLanguageCatalog.findByCode(clean) == null) return
        _uiState.update { it.copy(aiPinnedSecondaryLanguageCode = clean) }
        if (applyToSource) {
            selectAiCustomSourceLanguage(clean)
        }
        if (applyToTarget) {
            selectAiCustomTargetLanguage(clean)
        }
        viewModelScope.launch(Dispatchers.IO) {
            prefsRepo.setAiPinnedSecondaryLang(clean)
        }
    }

    fun selectAiTranslationStyle(style: AiTranslationStyle) {
        val presetPrompt = AiSubtitlePlanner.presetPromptForStyle(style)
        _uiState.update {
            it.copy(
                aiTranslationStyle = style,
                aiCustomSystemPrompt = presetPrompt,
                aiSystemPromptEditedByUser = false
            )
        }
    }

    fun updateAiCustomSystemPrompt(prompt: String) {
        val clipped = if (prompt.length > 600) prompt.take(600) else prompt
        val trimmed = clipped.trim()
        val matchedPreset = when {
            trimmed.isEmpty() -> AiTranslationStyle.NATURAL_DAILY
            trimmed.equals(AiSubtitlePlanner.presetPromptForStyle(AiTranslationStyle.FORMAL), ignoreCase = true) ->
                AiTranslationStyle.FORMAL
            trimmed.equals(AiSubtitlePlanner.presetPromptForStyle(AiTranslationStyle.STREET_SLANG), ignoreCase = true) ->
                AiTranslationStyle.STREET_SLANG
            else -> null
        }
        _uiState.update { cur ->
            cur.copy(
                aiTranslationStyle = matchedPreset ?: cur.aiTranslationStyle,
                aiCustomSystemPrompt = clipped,
                aiSystemPromptEditedByUser = clipped.isNotBlank() && matchedPreset == null
            )
        }
    }

    fun refreshAiInstalledModels() {
        viewModelScope.launch(Dispatchers.IO) {
            val installed = AiModelManager.installedModelIds(appContext)
            _uiState.update { it.copy(aiInstalledModelIds = installed) }
        }
    }

    fun downloadRequiredAiModels() {
        val state = _uiState.value
        if (state.aiDownloadState.isDownloading || AiModelDownloadController.state.value.isDownloading) return

        AiModelDownloadController.clearErrorIfIdle()
        _uiState.update {
            it.copy(
                aiDownloadState = AiModelDownloadState(isDownloading = true),
                aiExportBanner = null
            )
        }
        runCatching {
            AiModelDownloadService.startDownload(context = appContext)
        }.onFailure { err ->
            val s = AppLanguageController.currentStrings()
            val errState = AiModelDownloadState(
                errorMessage = s.aiSubErrDownloadFailed(err.message ?: s.errUnknown)
            )
            AiModelDownloadController.updateState(errState)
            _uiState.update { it.copy(aiDownloadState = errState) }
        }
    }

    fun cancelAiModelDownload() {
        AiModelDownloadService.cancelDownload(appContext)
        _uiState.update { it.copy(aiDownloadState = AiModelDownloadState()) }
    }

    fun deleteAllAiStackModels() {
        val state = _uiState.value
        if (state.aiDownloadState.isDownloading || state.aiJobState.isRunning) return
        viewModelScope.launch(Dispatchers.IO) {
            val clearedIds = AiModelManager.deleteAllStackModels(appContext)
            prefsRepo.removeAiLinkedModelUris(clearedIds)
            prefsRepo.setAiModelFolderTreeUri(null)
            val installed = AiModelManager.installedModelIds(appContext)
            _uiState.update {
                it.copy(
                    aiInstalledModelIds = installed,
                    aiDownloadState = AiModelDownloadState(),
                    aiExportBanner = null
                )
            }
        }
    }

    fun dismissAiSubtitleProcessingScreen() {
        _uiState.update { cur ->
            val job = cur.aiJobState
            if (job.isRunning) {
                cur
            } else {
                cur.copy(
                    aiJobState = if (job.stage == AiSubtitleStage.COMPLETED) {
                        job.copy(isScreenOpen = false)
                    } else {
                        AiSubtitleJobState()
                    }
                )
            }
        }
    }

    fun startAiSubtitleGeneration(translateLoadedSubtitle: Boolean = false) {
        val state = _uiState.value
        val media = state.mediaInfo ?: return
        val curS = AppLanguageController.currentStrings()
        val loadedCues = state.activeConfig?.subtitleCues?.filter { it.text.isNotBlank() }.orEmpty()
        val isDirectSubtitleTranslation = translateLoadedSubtitle && loadedCues.isNotEmpty()
        if (!isDirectSubtitleTranslation && !media.hasAudio) {
            _uiState.update {
                it.copy(
                    aiJobState = AiSubtitleJobState(
                        stage = AiSubtitleStage.FAILED,
                        isScreenOpen = false,
                        errorMessage = curS.aiSubNoAudioWarning
                    )
                )
            }
            return
        }
        if (state.aiJobState.isRunning || state.aiDownloadState.isDownloading) return

        val sourceLang = state.aiSourceLanguage
        val customSourceCode = state.aiCustomSourceLanguageCode
        val target = state.aiTranslationTarget
        val customTargetCode = state.aiCustomTargetLanguageCode
        val translationStyle = state.aiTranslationStyle
        val customSystemPrompt = state.aiCustomSystemPrompt.trim()
        val resolvedTargetCode = AiSubtitlePlanner.resolveTargetLanguageCode(
            sourceChoice = if (isDirectSubtitleTranslation) AiSourceLanguage.AUTO else sourceLang,
            customSourceLangCode = if (isDirectSubtitleTranslation) null else customSourceCode,
            targetChoice = target,
            customTargetLangCode = customTargetCode
        )
        if (isDirectSubtitleTranslation && resolvedTargetCode == null) {
            _uiState.update {
                it.copy(
                    aiJobState = AiSubtitleJobState(
                        stage = AiSubtitleStage.FAILED,
                        isScreenOpen = false,
                        errorMessage = curS.aiSubSelectTargetHint
                    )
                )
            }
            return
        }
        val needsTranslation = isDirectSubtitleTranslation || resolvedTargetCode != null
        val totalSteps = if (isDirectSubtitleTranslation) 1 else if (needsTranslation) 3 else 2
        val plannedAsrEngine = AiSubtitleStack.resolveAsrEngine(sourceLang, customSourceCode)
        val initialEngineLabel = if (isDirectSubtitleTranslation) {
            "Hy-MT3-1.8B"
        } else {
            when (plannedAsrEngine) {
                com.editerya.domain.AiAsrEngine.BALBAL_MANAS_TR -> "Balbal-v2-Manas"
                com.editerya.domain.AiAsrEngine.PARAKEET_ULTRA -> "Parakeet Ultra"
                com.editerya.domain.AiAsrEngine.QWEN3_ASR -> "Qwen3-ASR 0.6B"
                com.editerya.domain.AiAsrEngine.AUTO_ALL -> ""
            }
        }
        val initialDetectedLang = if (isDirectSubtitleTranslation) {
            null
        } else {
            when (sourceLang) {
                AiSourceLanguage.ENGLISH -> "EN"
                AiSourceLanguage.TURKISH -> "TR"
                AiSourceLanguage.CUSTOM -> customSourceCode?.uppercase()
                AiSourceLanguage.AUTO -> null
            }
        }
        val initialTargetLang = when (resolvedTargetCode) {
            null -> null
            AiSubtitlePlanner.AUTO_TARGET_EN_TO_TR_ELSE_EN -> "TR/EN"
            else -> resolvedTargetCode.uppercase()
        }

        val simd = CpuSimdProfile.detect(NativeCpuAffinity::getArm64SimdMask)
        val initialStamps = ActivePerformanceStamps.resolveForGemmaPipeline(
            usedGpuBackend = false,
            usedMtp = false,
            usedTenVad = !isDirectSubtitleTranslation,
            cpuSimd = simd,
            scudoLazyDecayActive = NativeCpuAffinity.isLoaded,
            isTranslationPhase = isDirectSubtitleTranslation,
            usedOnnxAsr = !isDirectSubtitleTranslation,
            usedSmartTurnV3 = !isDirectSubtitleTranslation
        )

        aiSubtitleGenJob?.cancel()
        EncodingForegroundService.startAiSubtitleCapsule(
            context = appContext,
            totalSteps = totalSteps,
            onCancel = ::cancelAiSubtitleGeneration
        )
        aiSubtitleGenJob = viewModelScope.launch {
            val initialStage = if (isDirectSubtitleTranslation) {
                AiSubtitleStage.TRANSLATING
            } else {
                AiSubtitleStage.EXTRACTING_AUDIO
            }
            val initialDetail = if (isDirectSubtitleTranslation) {
                curS.aiSubStageLoadingGemma(AiSubtitleStack.translatorModel.displayName)
            } else {
                curS.aiSubStageExtractingAudio
            }
            val loadedSubName = state.activeConfig?.subtitleSourceName?.takeIf { it.isNotBlank() }
            _uiState.update {
                it.copy(
                    aiJobState = AiSubtitleJobState(
                        stage = initialStage,
                        isScreenOpen = true,
                        stepIndex = 1,
                        totalSteps = totalSteps,
                        percent = 1,
                        detailMessage = initialDetail,
                        activeEngineLabel = initialEngineLabel,
                        mediaFileName = if (isDirectSubtitleTranslation && loadedSubName != null) loadedSubName else media.fileName,
                        totalDurationSec = media.durationSec,
                        detectedLanguage = initialDetectedLang,
                        translatedTargetLanguage = initialTargetLang,
                        totalUnits = if (isDirectSubtitleTranslation) loadedCues.size else 0,
                        activeEngineStamps = initialStamps,
                        previewGroups = emptyList()
                    ),
                    aiExportBanner = null,
                    validationError = null
                )
            }

            var session: RemoteAiSubtitleClient.Session? = null
            var tempPreloadedSrtFile: File? = null
            try {
                if (isDirectSubtitleTranslation) {
                    tempPreloadedSrtFile = withContext(Dispatchers.IO) {
                        val f = File(appContext.cacheDir, "preloaded_sub_${System.currentTimeMillis()}.srt")
                        f.writeText(SubtitleParser.toSrt(loadedCues), Charsets.UTF_8)
                        f
                    }
                }
                session = RemoteAiSubtitleClient.bind(appContext)
                if (session == null) {
                    val s = AppLanguageController.currentStrings()
                    _uiState.update {
                        it.copy(
                            aiJobState = it.aiJobState.copy(
                                stage = AiSubtitleStage.FAILED,
                                isScreenOpen = true,
                                errorMessage = s.aiSubErrWorkerBindFailed
                            )
                        )
                    }
                    return@launch
                }

                val requiredSpecs = if (isDirectSubtitleTranslation) {
                    listOf(AiSubtitleStack.translatorModel)
                } else {
                    AiSubtitleStack.requiredModels(sourceLang, customSourceCode, needsTranslation)
                }
                val resolvedModelLocs = withContext(Dispatchers.IO) {
                    val allResolved = AiModelManager.resolveAllModels(appContext)
                    val map = LinkedHashMap<String, String>()
                    for (spec in requiredSpecs) {
                        allResolved[spec]?.rawLocation?.let { loc ->
                            map[spec.id] = loc
                        }
                    }
                    map
                }

                val result = session.runJob(
                    mediaUri = media.uri,
                    mediaDurationSec = media.durationSec,
                    sourceLanguage = sourceLang,
                    customSourceLangCode = customSourceCode,
                    translationTarget = target,
                    customTargetLangCode = customTargetCode,
                    translationStyle = translationStyle,
                    customSystemPrompt = customSystemPrompt.takeIf { it.isNotEmpty() },
                    modelLocations = resolvedModelLocs,
                    preloadedSubtitlesPath = tempPreloadedSrtFile?.absolutePath,
                    onProgress = { prog ->
                        if (prog.stage == AiSubtitleStage.EXTRACTING_AUDIO ||
                            prog.stage == AiSubtitleStage.TRANSCRIBING ||
                            prog.stage == AiSubtitleStage.TRANSLATING
                        ) {
                            val ns = AppLanguageController.currentStrings()
                            val stageTag = when (prog.stage) {
                                AiSubtitleStage.EXTRACTING_AUDIO -> ns.aiSubStepTagAudio
                                AiSubtitleStage.TRANSCRIBING -> ns.aiSubStepTagAsr
                                AiSubtitleStage.TRANSLATING -> ns.aiSubStepTagTranslate
                                else -> ns.aiSubStepTagAsr
                            }
                            EncodingForegroundService.updateAiSubtitleCapsule(
                                title = "${ns.aiSubScreenTitle} · $stageTag",
                                text = prog.detailMessage.ifBlank { ns.aiSubStageExtractingAudio },
                                percent = prog.percent,
                                stepIndex = prog.stepIndex,
                                totalSteps = prog.totalSteps
                            )
                        }
                        _uiState.update { cur ->
                            val prev = cur.aiJobState
                            val stageChanged = prog.stage != prev.stage
                            val updatedGroups = if (prog.newPreviewGroup != null) {
                                val next = ArrayList<com.editerya.domain.AiSubtitlePreviewGroup>(
                                    (prev.previewGroups.size + 1).coerceAtMost(40)
                                )
                                next.add(prog.newPreviewGroup)
                                for (existing in prev.previewGroups) {
                                    if (existing.id != prog.newPreviewGroup.id && next.size < 40) {
                                        next.add(existing)
                                    }
                                }
                                next
                            } else {
                                prev.previewGroups
                            }
                            cur.copy(
                                aiJobState = prev.copy(
                                    stage = prog.stage,
                                    isScreenOpen = true,
                                    stepIndex = prog.stepIndex,
                                    totalSteps = prog.totalSteps,
                                    percent = prog.percent,
                                    detailMessage = prog.detailMessage,
                                    activeEngineLabel = prog.activeEngineLabel.ifBlank { prev.activeEngineLabel },
                                    processedTimeSec = if (stageChanged) prog.processedTimeSec else (prog.processedTimeSec ?: prev.processedTimeSec),
                                    totalDurationSec = prog.totalDurationSec ?: prev.totalDurationSec,
                                    speedFactor = if (stageChanged) prog.speedFactor else (prog.speedFactor ?: prev.speedFactor),
                                    tokensPerSec = if (stageChanged) prog.tokensPerSec else (prog.tokensPerSec ?: prev.tokensPerSec),
                                    elapsedWallSec = prog.elapsedWallSec,
                                    processedUnits = prog.processedUnits,
                                    totalUnits = prog.totalUnits,
                                    detectedLanguage = prog.detectedLanguage ?: prev.detectedLanguage,
                                    translatedTargetLanguage = if (prog.totalSteps <= 2) null else (prog.translatedTargetLanguage ?: prev.translatedTargetLanguage),
                                    liveCpuStatus = prog.liveCpuStatus ?: prev.liveCpuStatus,
                                    activeEngineStamps = prog.activeEngineStamps?.takeIf { it.isNotEmpty() } ?: prev.activeEngineStamps,
                                    previewGroups = updatedGroups
                                )
                            )
                        }
                    }
                )

                if (result.cancelled) {
                    _uiState.update { it.copy(aiJobState = AiSubtitleJobState()) }
                    return@launch
                }

                if (!result.success || result.resultSrtFilePath.isNullOrBlank()) {
                    val s = AppLanguageController.currentStrings()
                    _uiState.update { cur ->
                        cur.copy(
                            aiJobState = cur.aiJobState.copy(
                                stage = AiSubtitleStage.FAILED,
                                isScreenOpen = true,
                                detectedLanguage = result.detectedLanguage ?: cur.aiJobState.detectedLanguage,
                                elapsedWallSec = result.elapsedWallSec,
                                errorMessage = result.errorMessage ?: s.errUnknown
                            )
                        )
                    }
                    return@launch
                }

                val cues = withContext(Dispatchers.IO) {
                    val file = File(result.resultSrtFilePath)
                    try {
                        if (file.isFile) SubtitleParser.parse(file.readText(Charsets.UTF_8)) else emptyList()
                    } finally {
                        runCatching { file.delete() }
                    }
                }
                val s = AppLanguageController.currentStrings()
                if (cues.isEmpty()) {
                    _uiState.update { cur ->
                        cur.copy(
                            aiJobState = cur.aiJobState.copy(
                                stage = AiSubtitleStage.FAILED,
                                isScreenOpen = true,
                                detectedLanguage = result.detectedLanguage ?: cur.aiJobState.detectedLanguage,
                                elapsedWallSec = result.elapsedWallSec,
                                errorMessage = s.aiSubErrNoSpeechFound
                            )
                        )
                    }
                    return@launch
                }

                val srcTag = result.detectedLanguage?.takeUnless { it.equals("SUB", ignoreCase = true) }?.uppercase() ?: "AI"
                val tgtTag = result.translatedTargetLanguage?.uppercase()
                val sourceLabel = if (isDirectSubtitleTranslation) {
                    val base = (state.activeConfig?.subtitleSourceName ?: "subtitle")
                        .substringBeforeLast('.')
                        .ifBlank { "subtitle" }
                    if (tgtTag != null) "${base}_${tgtTag}.srt" else "${base}_translated.srt"
                } else {
                    if (tgtTag != null) "AI_${srcTag}_to_${tgtTag}.srt" else "AI_${srcTag}.srt"
                }
                val (updatedEntries, savedEntry) = GeneratedSubtitleSessionCache.append(
                    uri = media.uri.toString(),
                    baseDisplayName = sourceLabel,
                    cues = cues,
                    sourceLanguage = srcTag.takeUnless { isDirectSubtitleTranslation },
                    targetLanguage = tgtTag,
                    isDirectTranslation = isDirectSubtitleTranslation
                )

                _uiState.update { cur ->
                    val cfg = cur.activeConfig
                    cur.copy(
                        activeConfig = cfg?.copy(
                            subtitleSourceName = savedEntry.displayName,
                            subtitleCues = cues,
                            subtitleSourceEmbeddedIndex = null
                        ),
                        aiSubtitlesAutoAdded = true,
                        isAiStudioExpanded = false,
                        generatedSubtitles = updatedEntries,
                        activeGeneratedSubtitleId = savedEntry.id,
                        aiJobState = cur.aiJobState.copy(
                            stage = AiSubtitleStage.COMPLETED,
                            isScreenOpen = true,
                            percent = 100,
                            detailMessage = s.aiSubStageDone(cues.size),
                            detectedLanguage = result.detectedLanguage ?: cur.aiJobState.detectedLanguage,
                            translatedTargetLanguage = result.translatedTargetLanguage,
                            generatedCueCount = cues.size,
                            elapsedWallSec = result.elapsedWallSec,
                            errorMessage = null
                        ),
                        validationError = null
                    )
                }
            } catch (ce: CancellationException) {
                _uiState.update { it.copy(aiJobState = AiSubtitleJobState()) }
                throw ce
            } catch (t: Throwable) {
                val s = AppLanguageController.currentStrings()
                _uiState.update { cur ->
                    cur.copy(
                        aiJobState = cur.aiJobState.copy(
                            stage = AiSubtitleStage.FAILED,
                            isScreenOpen = true,
                            errorMessage = t.message ?: s.errUnknown
                        )
                    )
                }
            } finally {
                EncodingForegroundService.stopAiSubtitleCapsule(appContext)
                session?.close()
                tempPreloadedSrtFile?.let { runCatching { it.delete() } }
            }
        }
    }

    fun cancelAiSubtitleGeneration() {
        RemoteAiSubtitleClient.cancelActive()
        EncodingForegroundService.stopAiSubtitleCapsule(appContext)
        aiSubtitleGenJob?.cancel()
        aiSubtitleGenJob = null
        _uiState.update { it.copy(aiJobState = AiSubtitleJobState()) }
    }

    fun exportSubtitlesAsFile(asAss: Boolean) {
        val state = _uiState.value
        val media = state.mediaInfo ?: return
        val cfg = state.activeConfig ?: return
        val cues = cfg.subtitleCues.filter { it.text.isNotBlank() }
        if (cues.isEmpty()) return

        viewModelScope.launch {
            val s = AppLanguageController.currentStrings()
            try {
                val saved = withContext(Dispatchers.IO) {
                    val ext = if (asAss) "ass" else "srt"
                    val langSuffix = state.aiJobState.translatedTargetLanguage?.uppercase()
                        ?: state.aiJobState.detectedLanguage?.uppercase()
                    val fileName = buildString {
                        append(media.baseName)
                        append("_Altyazi")
                        if (!langSuffix.isNullOrBlank()) append("_$langSuffix")
                        append('.').append(ext)
                    }
                    val content = if (asAss) {
                        SubtitleParser.toAss(
                            cues = cues,
                            font = cfg.subtitleFont,
                            fontSize = cfg.subtitleFontSize,
                            videoWidth = media.width,
                            videoHeight = media.height
                        )
                    } else {
                        SubtitleParser.toSrt(cues)
                    }
                    val tmp = File(appContext.cacheDir, "export_sub_${System.currentTimeMillis()}.$ext")
                    try {
                        tmp.writeText(content, Charsets.UTF_8)
                        MediaStoreSaver.saveToPublicStorage(appContext, tmp, fileName)
                    } finally {
                        runCatching { tmp.delete() }
                    }
                }
                _uiState.update { it.copy(aiExportBanner = s.aiSubExportSuccess(saved.displayPath)) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update { it.copy(aiExportBanner = s.aiSubExportFailed(t.message ?: s.errUnknown)) }
            }
        }
    }

    override fun onCleared() {
        // Keep background AiModelDownloadService running independently after Activity dismissal.
        cancelAiSubtitleGeneration()
        super.onCleared()
    }

    fun scanTrimKeyframes() {
        val s = AppLanguageController.currentStrings()
        val media = _uiState.value.mediaInfo ?: return
        val cfg = _uiState.value.activeConfig ?: return
        val startStr = cfg.startTimeInput.trim().replace(" ", "").replace(',', '.')
        val endStr = cfg.endTimeInput.trim().replace(" ", "").replace(',', '.')

        if (startStr.isEmpty() && endStr.isEmpty()) {
            _uiState.update { it.copy(validationError = s.errEnterTrimTimeFirst) }
            return
        }

        val startSec = if (startStr.isNotEmpty()) FfmpegMath.parseTimestampToSeconds(startStr) else null
        val endSec = if (endStr.isNotEmpty()) FfmpegMath.parseTimestampToSeconds(endStr) else null

        if (startStr.isNotEmpty() && startSec == null) {
            _uiState.update { it.copy(validationError = s.errInvalidStartTime) }
            return
        }
        if (endStr.isNotEmpty() && endSec == null) {
            _uiState.update { it.copy(validationError = s.errInvalidEndTime) }
            return
        }
        if (startSec != null && endSec != null && endSec <= startSec) {
            _uiState.update { it.copy(validationError = s.errEndBeforeStart) }
            return
        }
        if (media.durationSec != null && startSec != null && startSec >= media.durationSec - 0.05) {
            _uiState.update {
                it.copy(
                    validationError = s.errStartExceedsDuration(
                        FfmpegMath.formatKeyframeTime(media.durationSec, s)
                    )
                )
            }
            return
        }
        if (media.durationSec != null && endSec != null && endSec > media.durationSec + 0.05) {
            _uiState.update {
                it.copy(
                    validationError = s.trimEndExceedsDurationWarning(
                        FfmpegMath.formatKeyframeTime(media.durationSec, s)
                    )
                )
            }
            return
        }

        if (!media.hasVideo) {
            _uiState.update { it.copy(validationError = s.errKeyframeRequiresVideo) }
            return
        }

        keyframeScanJob?.cancel()
        keyframeScanJob = viewModelScope.launch {
            updateConfig {
                it.copy(
                    trimScan = it.trimScan.copy(
                        panelExpanded = true,
                        isScanning = true,
                        error = null
                    )
                )
            }
            try {
                val startDeferred = startSec?.let { st ->
                    async {
                        FfmpegEngine.scanKeyframes(
                            context = appContext,
                            uri = media.uri,
                            targetSec = st,
                            isStart = true,
                            durationSec = media.durationSec
                        )
                    }
                }
                val endDeferred = endSec?.let { en ->
                    async {
                        FfmpegEngine.scanKeyframes(
                            context = appContext,
                            uri = media.uri,
                            targetSec = en,
                            isStart = false,
                            durationSec = media.durationSec
                        )
                    }
                }
                val startResult = startDeferred?.await()
                val endResult = endDeferred?.await()

                updateConfig {
                    val pickedStartKf = startResult?.prevKf
                    val rawEndKf = endResult?.nextKf
                    val pickedEndKf = if (rawEndKf != null && pickedStartKf != null && rawEndKf <= pickedStartKf + 0.05) {
                        endResult.nearbyKeyframes.firstOrNull { kf -> kf > pickedStartKf + 0.05 } ?: rawEndKf
                    } else {
                        rawEndKf
                    }
                    it.copy(
                        startTimeInput = pickedStartKf?.let { kf -> FfmpegMath.formatKeyframeTime(kf) } ?: it.startTimeInput,
                        endTimeInput = pickedEndKf?.let { kf -> FfmpegMath.formatKeyframeTime(kf) } ?: it.endTimeInput,
                        trimScan = TrimScanState(
                            panelExpanded = true,
                            isScanning = false,
                            startScan = startResult,
                            endScan = endResult,
                            error = null
                        ),
                        selectedStartKfSec = pickedStartKf,
                        selectedEndKfSec = pickedEndKf,
                        trimCutStrategy = TrimCutStrategy.LOSSLESS_KEYFRAME,
                        trimTimeChoice = TrimTimeChoice.SNAP_KEYFRAMES
                    )
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val curS = AppLanguageController.currentStrings()
                updateConfig {
                    it.copy(
                        trimScan = it.trimScan.copy(
                            panelExpanded = true,
                            isScanning = false,
                            error = curS.errKeyframeScanFailed(t.message ?: curS.errUnknown)
                        )
                    )
                }
            }
        }
    }

    /**
     * Silently re-scans whichever trim endpoint(s) changed once the keyframe picker is open,
     * preserving the untouched endpoint and avoiding validation-error flicker mid-typing.
     * When [syncInputsOnComplete] is true (slider release), also aligns the changed endpoint's
     * text input with the newly pre-selected safe keyframe chip.
     */
    private fun scheduleAutoKeyframeRescan(
        debounceMs: Long,
        syncInputsOnComplete: Boolean = false
    ) {
        keyframeScanJob?.cancel()
        keyframeScanJob = viewModelScope.launch {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            val media = _uiState.value.mediaInfo ?: return@launch
            val cfg = _uiState.value.activeConfig ?: return@launch
            if (!media.hasVideo ||
                cfg.mode != ProcessingMode.TRIM_VIDEO ||
                cfg.trimCutStrategy != TrimCutStrategy.LOSSLESS_KEYFRAME ||
                !cfg.trimScan.panelExpanded
            ) {
                return@launch
            }

            val startRaw = cfg.startTimeInput.trim().replace(" ", "").replace(',', '.')
            val endRaw = cfg.endTimeInput.trim().replace(" ", "").replace(',', '.')
            val parsedStart = if (startRaw.isNotEmpty()) FfmpegMath.parseTimestampToSeconds(startRaw) else null
            val parsedEnd = if (endRaw.isNotEmpty()) FfmpegMath.parseTimestampToSeconds(endRaw) else null

            val validStartSec = parsedStart?.takeIf { st ->
                media.durationSec == null || st < media.durationSec - 0.05
            }
            val validEndSec = parsedEnd?.takeIf { en ->
                media.durationSec == null || en <= media.durationSec + 0.05
            }

            val prevStartTarget = cfg.trimScan.startScan?.targetSec
            val prevEndTarget = cfg.trimScan.endScan?.targetSec
            val needStartScan = validStartSec != null &&
                cfg.selectedStartKfSec == null &&
                (prevStartTarget == null || abs(prevStartTarget - validStartSec) > 0.02)
            val needEndScan = validEndSec != null &&
                cfg.selectedEndKfSec == null &&
                (prevEndTarget == null || abs(prevEndTarget - validEndSec) > 0.02)

            if (!needStartScan && !needEndScan) return@launch

            updateConfig { it.copy(trimScan = it.trimScan.copy(isScanning = true, error = null)) }
            try {
                val startDeferred = if (needStartScan) {
                    async {
                        FfmpegEngine.scanKeyframes(
                            context = appContext,
                            uri = media.uri,
                            targetSec = validStartSec,
                            isStart = true,
                            durationSec = media.durationSec
                        )
                    }
                } else null
                val endDeferred = if (needEndScan) {
                    async {
                        FfmpegEngine.scanKeyframes(
                            context = appContext,
                            uri = media.uri,
                            targetSec = validEndSec,
                            isStart = false,
                            durationSec = media.durationSec
                        )
                    }
                } else null

                val newStartScan = startDeferred?.await()
                val newEndScan = endDeferred?.await()

                updateConfig { latest ->
                    val latestStartRaw = latest.startTimeInput.trim().replace(" ", "").replace(',', '.')
                    val latestEndRaw = latest.endTimeInput.trim().replace(" ", "").replace(',', '.')
                    val startStillMatches = needStartScan && latestStartRaw == startRaw
                    val endStillMatches = needEndScan && latestEndRaw == endRaw

                    val mergedStartScan = if (startStillMatches) newStartScan else latest.trimScan.startScan
                    val mergedEndScan = if (endStillMatches) newEndScan else latest.trimScan.endScan
                    val mergedStartKf = if (startStillMatches) newStartScan?.prevKf else latest.selectedStartKfSec
                    val rawMergedEndKf = if (endStillMatches) newEndScan?.nextKf else latest.selectedEndKfSec
                    val mergedEndKf = if (endStillMatches && rawMergedEndKf != null && mergedStartKf != null && rawMergedEndKf <= mergedStartKf + 0.05) {
                        newEndScan?.nearbyKeyframes?.firstOrNull { kf -> kf > mergedStartKf + 0.05 } ?: rawMergedEndKf
                    } else {
                        rawMergedEndKf
                    }

                    val nextStartInput = if (syncInputsOnComplete && startStillMatches && mergedStartKf != null) {
                        FfmpegMath.formatKeyframeTime(mergedStartKf)
                    } else {
                        latest.startTimeInput
                    }
                    val nextEndInput = if (syncInputsOnComplete && endStillMatches && mergedEndKf != null) {
                        FfmpegMath.formatKeyframeTime(mergedEndKf)
                    } else {
                        latest.endTimeInput
                    }

                    latest.copy(
                        startTimeInput = nextStartInput,
                        endTimeInput = nextEndInput,
                        trimScan = latest.trimScan.copy(
                            panelExpanded = true,
                            isScanning = false,
                            startScan = mergedStartScan,
                            endScan = mergedEndScan,
                            error = null
                        ),
                        selectedStartKfSec = mergedStartKf,
                        selectedEndKfSec = mergedEndKf
                    )
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                updateConfig { it.copy(trimScan = it.trimScan.copy(isScanning = false)) }
            }
        }
    }

    /**
     * Validates the current mode configuration synchronously before permission dialogs or
     * foreground service launch, updating [WorkbenchUiState.validationError] on failure.
     */
    fun validateBeforeLaunch(): Boolean {
        if (EncodingJobController.state.value is EncodingState.Running) return false
        val s = AppLanguageController.currentStrings()
        val media = _uiState.value.mediaInfo ?: return false
        val cfg = _uiState.value.activeConfig ?: return false

        when (cfg.mode) {
            ProcessingMode.DISCORD_20MB,
            ProcessingMode.WHATSAPP_100MB,
            ProcessingMode.GMAIL_25MB,
            ProcessingMode.CUSTOM_SIZE -> {
                if (cfg.mode == ProcessingMode.CUSTOM_SIZE && FfmpegMath.parsePositiveDouble(cfg.targetMbInput) == null) {
                    _uiState.update { it.copy(validationError = s.errInvalidTargetMb) }
                    return false
                }
                if (media.durationSec == null && FfmpegMath.parsePositiveDouble(cfg.manualDurationInput) == null) {
                    _uiState.update { it.copy(validationError = s.errEnterManualDuration) }
                    return false
                }
            }
            ProcessingMode.TRIM_VIDEO -> {
                val sRaw = cfg.startTimeInput.trim().replace(" ", "").replace(',', '.')
                val eRaw = cfg.endTimeInput.trim().replace(" ", "").replace(',', '.')
                if (sRaw.isEmpty() && eRaw.isEmpty()) {
                    _uiState.update { it.copy(validationError = s.errNoTrimRangeEntered) }
                    return false
                }
                val sSec = if (sRaw.isNotEmpty()) FfmpegMath.parseTimestampToSeconds(sRaw) else null
                val eSec = if (eRaw.isNotEmpty()) FfmpegMath.parseTimestampToSeconds(eRaw) else null
                if ((sRaw.isNotEmpty() && sSec == null) || (eRaw.isNotEmpty() && eSec == null)) {
                    _uiState.update { it.copy(validationError = s.errInvalidTimeFormat) }
                    return false
                }
                val (effStartStr, effEndStr, _) = FfmpegMath.resolveTrimRange(cfg, media.durationSec)
                val effStart = effStartStr?.let { FfmpegMath.parseTimestampToSeconds(it) } ?: sSec
                val effEnd = effEndStr?.let { FfmpegMath.parseTimestampToSeconds(it) } ?: eSec

                if ((sSec != null && eSec != null && eSec <= sSec) ||
                    (effStart != null && effEnd != null && effEnd <= effStart)
                ) {
                    _uiState.update { it.copy(validationError = s.errEndBeforeStart) }
                    return false
                }
                val startToCheck = effStart ?: sSec
                if (media.durationSec != null && startToCheck != null && startToCheck >= media.durationSec - 0.05) {
                    _uiState.update {
                        it.copy(
                            validationError = s.errStartExceedsDuration(
                                FfmpegMath.formatKeyframeTime(media.durationSec, s)
                            )
                        )
                    }
                    return false
                }
                if (media.durationSec != null && eSec != null && eSec > media.durationSec + 0.05) {
                    _uiState.update {
                        it.copy(
                            validationError = s.trimEndExceedsDurationWarning(
                                FfmpegMath.formatKeyframeTime(media.durationSec, s)
                            )
                        )
                    }
                    return false
                }
            }
            ProcessingMode.AUDIO_ONLY_AAC,
            ProcessingMode.EXTRACT_AUDIO -> {
                if (!media.hasAudio) {
                    _uiState.update { it.copy(validationError = s.errNoAudioTrack) }
                    return false
                }
            }
            ProcessingMode.EMBED_SUBTITLES -> {
                if (cfg.subtitleCues.none { it.text.isNotBlank() }) {
                    _uiState.update { it.copy(validationError = s.errNoSubtitlesLoaded) }
                    return false
                }
            }
            ProcessingMode.CUSTOM_COMMAND -> {
                if (cfg.customCommandInput.isBlank()) {
                    _uiState.update { it.copy(validationError = s.errEnterCustomCommand) }
                    return false
                }
                val parsed = com.editerya.domain.CustomFfmpegParser.buildPlan(
                    rawCommand = cfg.customCommandInput,
                    media = media,
                    workDirPath = "",
                    defaultOutputFileName = s.customCmdDefaultOutput,
                    inputTokenProvider = { "\$IN" },
                    isPreview = true
                )
                if (parsed.steps.isEmpty()) {
                    _uiState.update { it.copy(validationError = s.customCmdNoValidCommandWarning) }
                    return false
                }
            }
            else -> Unit
        }

        _uiState.update { it.copy(validationError = null) }
        return true
    }

    fun startEncoding() {
        if (!validateBeforeLaunch()) return
        val media = _uiState.value.mediaInfo ?: return
        val cfg = _uiState.value.activeConfig ?: return
        val continuation = _uiState.value.pendingTurboContinuation
        if (continuation != null &&
            (cfg.mode == ProcessingMode.VIDEO_ONLY_CRF || cfg.mode == ProcessingMode.VIDEO_AND_AUDIO_CRF)
        ) {
            _uiState.update { it.copy(pendingTurboContinuation = null) }
            EncodingForegroundService.startVideoAudioPrepThenTurbo(
                context = appContext,
                media = media,
                prepConfig = cfg,
                turboTargetConfig = continuation.targetConfig
            )
            return
        }
        EncodingForegroundService.startEncoding(appContext, media, cfg)
    }

    data class TurboH264HwLimitAdvice(
        val resLabel: String,
        val videoBitrateKbps: Int,
        val stepDownResolution: ResolutionOption?
    )

    fun resolveActiveJobTurboH264LimitAdvice(): TurboH264HwLimitAdvice? {
        val snapshot = EncodingJobController.activeJobSnapshot
        val media = snapshot?.media ?: _uiState.value.mediaInfo ?: return null
        val cfg = snapshot?.config ?: _uiState.value.activeConfig ?: return null
        if (cfg.codec != VideoCodecOption.H264) return null
        val targetMb = when (cfg.mode) {
            ProcessingMode.DISCORD_20MB -> 20.0
            ProcessingMode.WHATSAPP_100MB -> 100.0
            ProcessingMode.GMAIL_25MB -> 25.0
            ProcessingMode.CUSTOM_SIZE -> FfmpegMath.parsePositiveDouble(cfg.targetMbInput)
            else -> null
        } ?: return null
        val dur = media.durationSec?.takeIf { it > 0.0 } ?: return null
        val audioKbps = if (media.hasAudio) {
            cfg.audioBitrateInput.trim().toIntOrNull()?.coerceIn(32, 768)
                ?: FfmpegMath.defaultAudioBitrateForTwoPass(targetMb)
        } else {
            0
        }
        val vkbps = FfmpegMath.calculateTwoPassVideoBitrateKbps(targetMb, dur, audioKbps)
        val shouldWarn = FfmpegMath.shouldWarnHardwareH264LowBpp(
            width = media.width,
            height = media.height,
            resolution = cfg.resolution,
            fpsOption = cfg.fps,
            sourceFps = media.fps,
            videoBitrateKbps = vkbps,
            codec = cfg.codec,
            sampleAspectRatio = media.sampleAspectRatio,
            durationSec = dur,
            targetMb = targetMb
        )
        if (!shouldWarn) return null
        return TurboH264HwLimitAdvice(
            resLabel = FfmpegMath.formatEffectiveResolutionBadge(
                width = media.width,
                height = media.height,
                resolution = cfg.resolution,
                sampleAspectRatio = media.sampleAspectRatio
            ),
            videoBitrateKbps = vkbps,
            stepDownResolution = FfmpegMath.resolveHardwareH264SafeStepDown(
                width = media.width,
                height = media.height,
                resolution = cfg.resolution,
                fpsOption = cfg.fps,
                sourceFps = media.fps,
                videoBitrateKbps = vkbps,
                sampleAspectRatio = media.sampleAspectRatio,
                durationSec = dur,
                targetMb = targetMb
            )
        )
    }

    fun switchCurrentJobToTurbo(
        overrideCodec: VideoCodecOption? = null,
        overrideResolution: ResolutionOption? = null
    ) {
        val cur = EncodingJobController.state.value
        if (cur !is EncodingState.Running || cur.isHardwareTurbo) return
        val snapshot = EncodingJobController.activeJobSnapshot
        val media = snapshot?.media ?: _uiState.value.mediaInfo ?: return
        val cfg = snapshot?.config ?: _uiState.value.activeConfig ?: return
        val effectiveCfg = cfg.copy(
            codec = overrideCodec ?: cfg.codec,
            resolution = overrideResolution ?: cfg.resolution
        )
        EncodingForegroundService.startTurboEncoding(appContext, media, effectiveCfg)
    }

    fun tryRemuxThenRetryTurbo() {
        val cur = EncodingJobController.state.value
        if (cur !is EncodingState.Failed || !cur.isHardwareTurbo || cur.hasTriedRemux) return
        val snapshot = EncodingJobController.activeJobSnapshot
        val media = snapshot?.media ?: _uiState.value.mediaInfo ?: return
        val cfg = snapshot?.config ?: _uiState.value.activeConfig ?: return
        EncodingForegroundService.startRemuxThenTurbo(appContext, media, cfg)
    }

    fun tryAudioConvertThenRetryTurbo(audioBitrateKbps: Int) {
        val cur = EncodingJobController.state.value
        if (cur !is EncodingState.Failed || !cur.isHardwareTurbo || cur.hasTriedAudioConvert) return
        val snapshot = EncodingJobController.activeJobSnapshot
        val media = snapshot?.media ?: _uiState.value.mediaInfo ?: return
        val cfg = snapshot?.config ?: _uiState.value.activeConfig ?: return
        EncodingForegroundService.startAudioConvertThenTurbo(
            context = appContext,
            media = media,
            config = cfg,
            audioBitrateKbps = audioBitrateKbps
        )
    }

    fun openVideoOnlyPrepForTurbo() {
        openVideoPrepForTurbo(includeAudioEncode = false)
    }

    fun openVideoAudioPrepForTurbo() {
        openVideoPrepForTurbo(includeAudioEncode = true)
    }

    private fun openVideoPrepForTurbo(includeAudioEncode: Boolean) {
        val cur = EncodingJobController.state.value
        if (cur !is EncodingState.Failed || !cur.isHardwareTurbo) return
        val snapshot = EncodingJobController.activeJobSnapshot
        val media = snapshot?.media ?: _uiState.value.mediaInfo ?: return
        val targetCfg = snapshot?.config ?: _uiState.value.activeConfig ?: return
        val caps = _uiState.value.capabilities

        val wants10BitTarget = targetCfg.codec == VideoCodecOption.H265 &&
            targetCfg.bitDepth == BitDepthOption.BIT_10 &&
            caps.x265Supports10Bit
        val prepCodec = if (wants10BitTarget) VideoCodecOption.H265 else VideoCodecOption.H264
        val prepBitDepth = if (wants10BitTarget) BitDepthOption.BIT_10 else BitDepthOption.BIT_8
        val recommendedAudio = Media3CompatibilityAdvisor.recommendHighQualityAudioBitrateKbps(media)

        val prepConfig = ModeConfigState(
            mode = if (includeAudioEncode) ProcessingMode.VIDEO_AND_AUDIO_CRF else ProcessingMode.VIDEO_ONLY_CRF,
            codec = prepCodec,
            bitDepth = prepBitDepth,
            fps = FpsOption.ORIGINAL,
            resolution = ResolutionOption.ORIGINAL,
            preset = PresetOption.FAST,
            audioBitrateInput = recommendedAudio.toString()
        )

        // Update activeConfig & pendingTurboContinuation before resetting EncodingJobController
        // so Compose slides cleanly from Turbo Failed -> Config without flashing Home.
        _uiState.update {
            it.copy(
                mediaInfo = media,
                activeConfig = prepConfig,
                pendingTurboContinuation = PendingTurboContinuation(
                    sourceMedia = media,
                    targetConfig = targetCfg
                ),
                validationError = null,
                audioBitrateTouched = false,
                fpsTouched = false,
                resolutionTouched = false,
                probeError = null
            )
        }
        EncodingJobController.forceResetToIdle()
    }

    fun fallbackFromTurboToFfmpeg(useFastPreset: Boolean = false) {
        val cur = EncodingJobController.state.value
        if (cur !is EncodingState.Failed || !cur.isHardwareTurbo) return
        val snapshot = EncodingJobController.activeJobSnapshot
        val media = snapshot?.media ?: _uiState.value.mediaInfo ?: return
        val cfg = snapshot?.config ?: _uiState.value.activeConfig ?: return
        val targetCfg = if (useFastPreset) cfg.copy(preset = PresetOption.FAST) else cfg
        _uiState.update {
            it.copy(
                activeConfig = targetCfg,
                pendingTurboContinuation = null,
                validationError = null
            )
        }
        EncodingForegroundService.startEncoding(appContext, media, targetCfg)
    }

    fun cancelEncoding() {
        keyframeScanJob?.cancel()
        keyframeScanJob = null
        // Return cleanly to the Home screen (Ana Menü) right away
        _uiState.update {
            it.copy(
                activeConfig = null,
                pendingTurboContinuation = null,
                validationError = null
            )
        }
        // Single atomic cancel: invalidates run ID, cancels native FFmpeg/Media3, and stops ForegroundService
        EncodingForegroundService.cancelEncoding(appContext)
    }

    fun dismissEncodingResult(returnToWorkbench: Boolean = true) {
        EncodingJobController.forceResetToIdle()
        if (returnToWorkbench) {
            _uiState.update {
                it.copy(
                    activeConfig = null,
                    pendingTurboContinuation = null,
                    validationError = null
                )
            }
        }
    }

    /** Loads a completed output file directly back into the Home screen as the selected source media. */
    fun editCompletedOutput(output: CompletedOutput) {
        val uri = runCatching { Uri.parse(output.contentUriString) }.getOrNull() ?: return
        onMediaSelected(uri)
    }

    fun setShowHistorySheet(show: Boolean) {
        _uiState.update { it.copy(showHistorySheet = show) }
    }

    fun clearHistory() {
        viewModelScope.launch { prefsRepo.clearHistory() }
    }

    fun clearProbeError() {
        probeErrorAutoClearJob?.cancel()
        probeErrorAutoClearJob = null
        _uiState.update { it.copy(probeError = null) }
    }

    private fun showProbeError(message: String) {
        probeErrorAutoClearJob?.cancel()
        _uiState.update { it.copy(probeError = message) }
        probeErrorAutoClearJob = viewModelScope.launch {
            delay(5_000L)
            _uiState.update { state ->
                if (state.probeError == message) state.copy(probeError = null) else state
            }
        }
    }

    private fun updateConfig(transform: (ModeConfigState) -> ModeConfigState) {
        _uiState.update { state ->
            val current = state.activeConfig ?: return@update state
            state.copy(activeConfig = transform(current), validationError = null)
        }
    }
}
