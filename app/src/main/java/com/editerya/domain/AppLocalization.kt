package com.editerya.domain

import android.content.Context
import android.content.res.Resources
import android.os.Build
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

enum class AppLanguage(val code: String, val nativeName: String) {
    TR("tr", "Türkçe"),
    EN("en", "English")
}

enum class LanguagePreference(val storageKey: String) {
    SYSTEM("system"),
    TR("tr"),
    EN("en");

    companion object {
        fun fromStorageKey(key: String?): LanguagePreference = when (key) {
            "tr" -> TR
            "en" -> EN
            else -> SYSTEM
        }
    }
}

/**
 * Process-scoped language controller:
 * - Automatically detects system language on startup: Turkish (`tr`) -> TR, any other locale -> EN.
 * - Persists explicit user overrides in SharedPreferences for instant 0ms cold-start reads.
 * - Exposes reactive StateFlows for Compose UI and direct getters for ForegroundService / helpers.
 */
object AppLanguageController {
    private const val PREFS_NAME = "fflab_language_prefs"
    private const val KEY_LANGUAGE_PREF = "language_preference_v1"

    private val _preference = MutableStateFlow(LanguagePreference.SYSTEM)
    val preference: StateFlow<LanguagePreference> = _preference.asStateFlow()

    private val _language = MutableStateFlow(detectSystemLanguage())
    val language: StateFlow<AppLanguage> = _language.asStateFlow()

    @Volatile
    private var initialized = false

    fun detectSystemLanguage(): AppLanguage {
        val sysLocale = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Resources.getSystem().configuration.locales[0]
            } else {
                @Suppress("DEPRECATION")
                Resources.getSystem().configuration.locale
            }
        }.getOrNull() ?: Locale.getDefault()

        return if (sysLocale.language.equals("tr", ignoreCase = true)) {
            AppLanguage.TR
        } else {
            AppLanguage.EN
        }
    }

    fun init(context: Context) {
        if (initialized) {
            if (_preference.value == LanguagePreference.SYSTEM) {
                _language.value = detectSystemLanguage()
            }
            return
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = LanguagePreference.fromStorageKey(prefs.getString(KEY_LANGUAGE_PREF, null))
        _preference.value = saved
        _language.value = resolveEffectiveLanguage(saved)
        initialized = true
    }

    fun setPreference(context: Context, pref: LanguagePreference) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_LANGUAGE_PREF, pref.storageKey).apply()
        _preference.value = pref
        _language.value = resolveEffectiveLanguage(pref)
        initialized = true
    }

    fun currentLanguage(): AppLanguage = _language.value

    fun currentStrings(): AppStrings = stringsFor(_language.value)

    private fun resolveEffectiveLanguage(pref: LanguagePreference): AppLanguage = when (pref) {
        LanguagePreference.SYSTEM -> detectSystemLanguage()
        LanguagePreference.TR -> AppLanguage.TR
        LanguagePreference.EN -> AppLanguage.EN
    }
}

val LocalAppStrings = staticCompositionLocalOf<AppStrings> { EnglishStrings }

fun stringsFor(language: AppLanguage): AppStrings = when (language) {
    AppLanguage.TR -> TurkishStrings
    AppLanguage.EN -> EnglishStrings
}

/**
 * Interface-backed string table (avoids the 255-parameter JVM/DEX constructor limit
 * that caused ART VerifyError on large data classes).
 */
interface AppStrings {
    val language: AppLanguage
    // Top bar & language menu
    val languageSelectorCd: String
    val languageAutoSystem: String
    val historyTitle: String
    val historyClear: String
    val historyClearCd: String
    val historyEmpty: String
    val batteryOptDialogTitle: String
    val batteryOptDialogBody: String
    val batteryOptAllowButton: String
    val batteryOptLaterButton: String
    val bgSetupDialogTitle: String
    val bgSetupDialogSubtitle: String
    val bgSetupDialogSubtitleSingle: String
    fun bgSetupProgressBadge(approved: Int, total: Int): String
    val bgSetupApprovedBadge: String
    val bgSetupBatteryTitle: String
    val bgSetupBatterySub: String
    val bgSetupAppLaunchTitle: String
    val bgSetupAppLaunchSub: String
    val bgSetupAppLaunchSubXiaomi: String
    val bgSetupAppLaunchSubOppo: String
    val bgSetupAppLaunchSubGeneric: String
    val bgSetupOpenSettingsButton: String
    val bgSetupConfirmDoneButton: String
    val bgSetupAllReadyButton: String
    val creditsInfoCd: String
    val creditsDialogTitle: String
    val creditsDialogSubtitle: String
    val creditsCoreSectionLabel: String
    val creditsCoreCreators: String
    val creditsCoreEncoders: String
    val creditsOriginalLibSectionLabel: String
    val creditsOriginalLibCreator: String
    val creditsNextLibSectionLabel: String
    val creditsForkSectionLabel: String
    val creditsForkMaintainer: String
    val creditsMedia3SectionLabel: String
    val creditsMedia3Author: String
    val creditsAiEnginesSectionLabel: String
    val creditsAiEnginesAuthor: String
    val creditsAiEnginesExtraNote: String
    val creditsBalbalSectionLabel: String
    val creditsBalbalAuthor: String
    val creditsBalbalExtraNote: String
    val creditsScrollDownCd: String
    val actionClose: String

    // Common actions & intent choosers
    val actionBack: String
    val actionCancel: String
    val actionStart: String
    val actionOpen: String
    val actionPlayOutput: String
    val actionEditOutput: String
    val actionShare: String
    val actionNewTask: String
    val actionHome: String
    val actionBackToSettings: String
    val toastNoAppToOpenFile: String
    val toastShareFailed: String
    val chooserPlayVideoWith: String
    val toastNoAppToPlayVideo: String

    // Media hero card
    val analyzingMedia: String
    val selectSourceMedia: String
    val pickGalleryVideo: String
    val pickFile: String
    val changeFile: String
    val changeFileCd: String
    val mediaAutoAddedBadge: String
    val audioOnlyTag: String
    val audioTrackPrefix: String
    val noneLabel: String
    val evenDimensionFixChip: String

    // Home screen badges & categories
    val noVideoBadge: String
    val noAudioBadge: String
    val catTargetSize: String
    val catTrim: String
    val catOther: String

    // Mode names, subtitles & badges
    val modeCustomSizeTitle: String
    val modeCustomSizeShortSub: String
    val modeCustomSizeSub: String
    val modeDiscordSub: String
    val modeWhatsappSub: String
    val modeGmailSub: String
    val modeTrimTitle: String
    val modeTrimSub: String
    val modeTrimShortSub: String
    val modeRemuxTitle: String
    val modeRemuxShortTitle: String
    val modeRemuxSub: String
    val modeExtractAudioTitle: String
    val modeExtractAudioSub: String
    val modeAudioOnlyTitle: String
    val modeAudioOnlySub: String
    val modeVideoOnlyTitle: String
    val modeVideoOnlySub: String
    val modeVideoAndAudioTitle: String
    val modeVideoAndAudioSub: String
    val modeCustomCmdTitle: String
    val modeCustomCmdSub: String
    val modeEmbedSubtitlesTitle: String
    val modeEmbedSubtitlesSub: String
    val badgeLossless: String
    val badgeLossy: String

    // Encoder controls
    val codecSectionTitle: String
    val codecSectionSub: (codec: String, bitDepth: String) -> String
    val codecH264Badge: String
    val codecH265Badge: String
    val colorBitDepthLabel: String
    val bit8Compatible: String
    val bit8Default: String
    val bit10Preserve: String
    val nonNativeTenBitWarning: (sourceBitDepth: String) -> String
    val nativeTenBitSourceBanner: (sourceBitDepth: String, isTenBitSelected: Boolean) -> String
    val nativeTenBitSwitchToHevcHint: (sourceBitDepth: String) -> String
    val fpsResSectionTitle: String
    val fpsResSectionSub: String
    val recommend30Fps720pText: (vkbps: Int) -> String
    val recommend30Fps720pAppliedText: (vkbps: Int) -> String
    val recommendSmartTargetText: (vkbps: Int, target: String) -> String
    val recommendSmartTargetAppliedText: (vkbps: Int, target: String) -> String
    val recommendLowerResFpsText: (vkbps: Int, recommendedTarget: String) -> String
    val turboH264LimitDialogTitle: String
    val warn4kH264HwLimitText: (resLabel: String, vkbps: Int) -> String
    val warn4kH264HwLimitH265OnlyText: (resLabel: String, vkbps: Int) -> String
    val switchToH265Action: String
    val switchToResAction: (resLabel: String) -> String
    val turboH264ProceedAnywayAction: String
    val turboH264BackAction: String
    val fpsOriginalLabel: String
    val fpsKeepSub: String
    val targetResolutionLabel: String
    val resOriginalLabel: String
    val activeFilterPrefix: String
    val presetSectionTitle: String
    val presetCrfSub: (recommended: String) -> String
    val presetTargetSizeSub: (recommended: String) -> String
    val presetTargetSizeHighlight: String
    val presetVerySlowNote: String
    val presetFastTargetSizeNote: String
    val presetFastCrfNote: String
    val audioBitrateTitle: String
    val audioBitrateExtractTitle: (format: String) -> String
    val audioBitrateSub: (activeKbps: Int) -> String
    val audioBitrateMp3Sub: (activeKbps: Int) -> String
    val audioBitrateSourceCapSub: (sourceKbps: Int, activeKbps: Int) -> String
    val audioSourceQualityBanner: (codec: String?, bitrateKbps: Int?, isLossless: Boolean, channels: Int?) -> String
    val audioBitrateUpscaleWarning: (sourceKbps: Int, codec: String, requestedKbps: Int) -> String
    val customBitrateLabel: String
    val customBitrateMp3Label: String
    val cancelConfirmTitle: String
    val cancelConfirmBody: String
    val cancelConfirmYes: String
    val cancelConfirmKeepRunning: String
    val errUnsupportedMediaFile: String
    val errStartExceedsDuration: (durText: String) -> String
    val errEncodingInProgress: String
    val outputFileNameHeader: String
    val ffmpegCommandPreview: String
    val actionHide: String
    val actionShow: String
    val actionCopyCode: String
    val actionCustomizeCode: String

    // Two-pass target card
    val twoPassTitle: String
    val twoPassSub: String
    val targetMbInputLabel: String
    val manualDurationLabel: String
    val secondsUnitShort: String
    val twoPassSummaryLine: (mbTag: String, codecTag: String, bitTag: String, vkbps: Int, abps: Int, preset: String) -> String
    val lowBitrateWarning: String

    // Trim screen
    val previewStartTag: String
    val previewEndTag: String
    val previewFrameCd: (tag: String, time: String) -> String
    val previewFrameFallbackCd: (tag: String) -> String
    val playVideoButton: String
    val trimStartLabel: String
    val trimEndLabel: String
    val trimStartPlaceholder: String
    val trimStartSummaryDefault: String
    val trimEndPlaceholder: String
    val trimEndExceedsDurationWarning: (durText: String) -> String
    val trimEndOutOfBoundsBadge: String
    val trimStrategyLosslessTitle: String
    val trimStrategyLosslessSub: String
    val trimStrategyPreciseTitle: String
    val trimStrategyPreciseSub: String
    val trimLosslessInfo: String
    val trimPreciseInfo: String
    val scanningKeyframes: String
    val showKeyframesButton: String
    val startKeyframesLabel: String
    val endKeyframesLabel: String
    val noNearbyKeyframes: String
    val selectedKeyframeCd: String
    val trimModeTitle: String
    val trimModeSub: String
    val trimModeDisabledCd: String
    val trimSubFullLosslessTitle: String
    val trimSubFullLosslessSub: String
    val trimSubVideoLosslessAudioAacTitle: String
    val trimSubVideoLosslessAudioAacSub: String
    val trimSubCrfAudioCopyTitle: String
    val trimSubCrfAudioCopySub: String
    val trimSubCrfAudioAacTitle: String
    val trimSubCrfAudioAacSub: String

    // Remux / Audio-Only / Video-Only / Audio Extract / Custom Command cards
    val remuxCardTitle: String
    val remuxCardSub: String
    val remuxCardHighlight: String
    val audioOnlyCardTitle: String
    val audioOnlyCardSub: (codec: String) -> String
    val audioOnlyCardBody: String
    val videoOnlyAudioTitle: String
    val videoOnlyAudioCopySub: (codec: String) -> String
    val videoOnlyNoAudioSub: String
    val videoOnlyCrfBody: String
    val audioExtractTitle: String
    val audioExtractSub: String
    val audioExtractOriginalOption: (codec: String, ext: String) -> String
    val audioExtractOriginalLabel: String
    val customCmdTitle: String
    val customCmdSub: String
    val customCmdAiTip: String
    val customCmdPasteButton: String
    val customCmdClearButton: String
    val customCmdShortcutsLabel: String
    val customCmdQuickRemuxChip: String
    val customCmdQuickTwoPassChip: String
    val customCmdQuickGifChip: String
    val customCmdQuickMuteChip: String
    val customCmdDefaultOutput: String
    val customCmdInputLabel: String
    val customCmdPlaceholder: String
    val customCmdStepsDetected: (count: Int) -> String
    val customCmdBadgeInputAutoBound: String
    val customCmdBadgeTwoPassReady: String
    val customCmdBadgeMarkdownCleaned: String
    val customCmdBadgeWindowsNullFixed: String
    val customCmdBadgeOutputAutoAdded: String
    val customCmdBadgeSyntaxFixed: String
    val customCmdBadgeAndroidCodecAdapted: String
    val customCmdBadgeFfprobeDetected: String
    val customCmdProbeOutputPlaceholder: String
    val customCmdNoValidCommandWarning: String

    // Processing screen
    val passBadge: (passIndex: Int, totalPasses: Int) -> String
    val processingBadge: String
    val formatPercent: (percent: Int) -> String
    val cpuBoostWithFreq: (ghz: String, cores: Int) -> String
    val cpuBoostGeneric: (cores: Int) -> String
    val cpuLiveActiveWithFreq: (active: Int, total: Int, ghz: String) -> String
    val cpuLiveActiveGeneric: (active: Int, total: Int) -> String
    val cpuLiveRestricted: (active: Int, total: Int, mask: String, thermal: Boolean) -> String
    val cpuLiveThrottledWithFreq: (active: Int, total: Int, curGhz: String, hwGhz: String) -> String
    val cpuLiveThermalThrottled: (active: Int, total: Int) -> String
    val wakeLockActiveSuffix: String
    val enableMagicCapsuleButton: String
    val successCd: String
    val successTitle: String
    val successMediaStoreNote: String
    val successCommandOutputTitle: String
    val successCustomCmdOutputReady: String
    val actionCopyOutput: String
    val actionCopyRawError: String
    val actionCopied: String
    val rawErrorBoxTitle: String
    val aiErrorCopyGuidance: String
    val smallerPercentBadge: (percent: Int) -> String
    val failedCancelledTitle: String
    val failedErrorTitle: String
    val logConsoleHeader: String
    val logConsoleEmpty: String
    val activePerfStampTitle: String

    // Validation & ViewModel errors
    val errAnalyzeFailed: (detail: String) -> String
    val errSelectMediaFirst: String
    val errNoVideoTrack: String
    val errNoAudioTrack: String
    val errEnterTrimTimeFirst: String
    val errInvalidStartTime: String
    val errInvalidEndTime: String
    val errEndBeforeStart: String
    val errKeyframeRequiresVideo: String
    val errKeyframeScanFailed: (msg: String) -> String
    val errInvalidTargetMb: String
    val errEnterManualDuration: String
    val errNoTrimRangeEntered: String
    val errInvalidTimeFormat: String
    val errEnterCustomCommand: String

    // Foreground service, logs, banners, hints & engine errors
    val notifChannelName: String
    val notifChannelDesc: String
    val notifPreparing: String
    val logTagStarted: String
    val logTagActive: String
    val logTagStep: (passNum: Int, totalPasses: Int) -> String
    val logTagError: String
    val logTagCompleted: String
    val processingSavingToStorageStatus: String
    val processingFinalizingInfoTitle: String
    val processingFinalizingMuxBody: String
    val processingFinalizingPass1Body: String
    val processingFinalizingSavingBody: String
    val errFfmpegExitCode: (code: Int) -> String
    val errOutputNotCreated: String
    val errUnexpected: String
    val successOutputSize: (size: String) -> String
    val errCustomCmdEmpty: String
    val hintCustomCmdExample: String
    val customCmdStepMulti: (passNum: Int, totalSteps: Int) -> String
    val customCmdStepSingle: String
    val customCmdStepProbeMulti: (passNum: Int, totalSteps: Int) -> String
    val customCmdStepProbeSingle: String
    val customCmdOutputLabel: String
    val errCustomCmdFailed: (code: Int) -> String
    val hintCustomCmdSyntax: (ext: String) -> String
    val successCustomCmdDoneNoFiles: String
    val successCustomCmdSavedFiles: (count: Int, totalSize: String) -> String
    val bannerTrimRange: (start: String, end: String, subMode: String) -> String
    val bannerRemux: String
    val bannerAudioOnly: (ab: Int) -> String
    val bannerVideoOnly: (codecTag: String, bitTag: String, crf: Int, preset: String) -> String
    val bannerSilentAudio: String
    val bannerExtractAudio: (formatLabel: String) -> String
    val bannerCustomCmd: String
    val hintTrimLosslessAudio: String
    val hintVideoOnlyAudio: String
    val hintRemuxCompat: String
    val errSafReadFailed: String
    val errUnknown: String
    val errMediaStoreInsertFailed: String
    val errOutputStreamFailed: String
    val errSaveFailed: (detail: String) -> String
    val errUnknownMediaStore: String

    // FfmpegMath step labels, telemetry & filename suffixes
    val telemetryPrefix: String
    val stepPass1: String
    val stepPass2: String
    val stepTrimLossless: String
    val stepTrimVideoLosslessAudioAac: (audioBitrateKbps: Int?) -> String
    val stepTrimCrfAudioCopy: (codecTag: String, bitTag: String, crf: Int, preset: String) -> String
    val stepTrimCrfAudioAac: (codecTag: String, bitTag: String, crf: Int, preset: String, audioBitrateKbps: Int?) -> String
    val stepRemux: String
    val stepAudioOnly: (ab: Int) -> String
    val stepVideoOnly: (codecTag: String, bitTag: String, crf: Int, preset: String) -> String
    val stepExtractOriginal: (codec: String, ext: String) -> String
    val stepExtractFlacCopy: String
    val stepExtractFlac16Transcode: String
    val stepExtractFlac24Transcode: String
    val stepExtractAacCopy: String
    val stepExtractAacTranscode: (ab: Int) -> String
    val stepExtractMp3Copy: String
    val stepExtractMp3Transcode: (ab: Int) -> String
    val customCommandOutputPlaceholder: String
    val fileTagClip: String
    val fileTagSilent: String
    val fileTagOriginal: String
    val fileTagAudio: String

    // Media3 Hardware Turbo ("Acelem Var") mode
    val actionInAHurry: String
    val turboButtonSubBadge: String
    val turboConfirmTitle: String
    val turboConfirmBody: String
    val turboConfirmQuestion: String
    val turboConfirmYes: String
    val turboConfirmNo: String
    val turboScreenTitle: String
    val turboGaugeSubLabel: String
    val turboHardwareChip: String
    val turboStatusPreparing: String
    val turboStatusEncoding: String
    val turboStatusSaving: String
    val turboElapsedLabel: (formatted: String) -> String
    val turboSuccessBadge: String
    val turboUnsupportedTitle: String
    val turboUnsupportedBody: String
    val turboUnsupportedHint: String
    val turboErrorGenericHint: String
    val turboFallbackToFfmpegButton: String
    val turboFallbackFastFfmpegButton: String
    val turboNotifTitle: String
    val turboSettingsPreservedNote: String
    val turboRemuxPromptTitle: String
    val turboRemuxPromptBody: String
    val turboRemuxPromptYes: String
    val turboRemuxPromptNo: String
    val turboTryRemuxButton: String
    val turboRemuxModeTitle: String
    val turboRemuxStepStatus: String
    val turboTrimPreCutStatus: String
    val turboAfterRemuxFailedTitle: String
    val turboAfterRemuxFailedBody: String
    val turboAfterRemuxFastHint: String
    val turboStatusRestoringAudio: String
    val turbo10BitNotPreservedTitle: String
    val turbo10BitNotPreservedBody: String
    val turbo10BitNotPreservedHint: String
    val turboAudioLostBody: String
    val turboDiagAudioIncompatible: (codec: String) -> String
    val turboDiagVideoIncompatible: (codec: String) -> String
    val turboDiagVideoAndAudioIncompatible: (vCodec: String, aCodec: String) -> String
    val turboDiagContainerOnly: (container: String) -> String
    val turboAudioConvertPromptTitle: String
    val turboAudioConvertPromptBody: (afterRemux: Boolean) -> String
    val turboAudioConvertBitrateLabel: String
    val turboAudioConvertSourceHint: (sourceKbps: Int?, isLossless: Boolean, recommendedKbps: Int) -> String
    val turboAudioConvertPromptYes: String
    val turboTryAudioConvertButton: String
    val turboAudioConvertModeTitle: String
    val turboAudioConvertStepStatus: (kbps: Int) -> String
    val turboVideoAudioPromptTitle: String
    val turboVideoAudioPromptBody: (afterAudioConvert: Boolean) -> String
    val turboVideoAudioPromptYes: String
    val turboTryVideoAudioButton: String
    val turboVideoAudioPrepBannerTitle: String
    val turboVideoAudioPrepBannerBody: (targetModeTitle: String) -> String
    val turboVideoAudioPrepModeTitle: String
    val turboVideoOnlyPromptTitle: String
    val turboVideoOnlyPromptBody: (hasAudio: Boolean) -> String
    val turboVideoOnlyPromptYes: String
    val turboTryVideoOnlyButton: String
    val turboVideoOnlyPrepModeTitle: String
    val turboDiagVideoOnlyIncompatible: (vCodec: String, aCodec: String?) -> String
    val turboAfterVideoAudioFailedTitle: String
    val turboAfterVideoAudioFailedBody: String

    // Subtitle metadata, Preserve Subtitles toggle, Multi-format Remux, and Interactive Subtitle Studio
    val subtitleTrackPrefix: String
    val preserveSubtitlesTitle: String
    val preserveSubtitlesSubMkv: String
    val preserveSubtitlesSubMp4: String
    val preserveSubtitlesBitmapSkippedNote: String
    val preserveSubtitlesBitmapOnlyMkvNote: String
    val preserveSubtitlesUnsupportedContainerNote: (ext: String) -> String
    val preserveSubtitlesTrimSyncNote: String
    val preserveSubtitlesTrimKeepsMkvNote: String

    val remuxFormatTitle: String
    val remuxFormatSub: (ext: String) -> String
    val remuxRecommendedTag: String
    val remuxCompatWebmNote: String
    val remuxCompatFlvNote: String
    val remuxCompat3gpNote: String
    val remuxCompatIsoAudioNote: (audioCodec: String, container: String) -> String
    val remuxCardDynamicSub: (ext: String, preserveSubs: Boolean) -> String
    val bannerRemuxFormat: (ext: String) -> String
    val stepRemuxFormat: (ext: String) -> String

    val subSourceCardTitle: String
    val subPickExternalButton: String
    val subGeneratedListTitle: String
    val subLoadEmbeddedButton: (label: String) -> String
    val subAddManualCueButton: String
    val subStartLineButton: String
    val subFinishLineButton: String
    val subRecordingLineHint: String
    val subEmptyCueRibbonLabel: String
    val subInlineEditorTextPlaceholder: String
    val subLoadingTrack: String
    val subLoadedSummary: (name: String, count: Int) -> String
    val subEmptyHint: String
    val subPreviewFallbackBadge: String
    val subPreviewLiveBadge: String
    val subPreviewFfmpegBadge: String
    val trimPlaySnippetStartCd: String
    val trimPlaySnippetEndCd: String
    val trimStopSnippetCd: String
    val subPlayPauseCd: String
    val tapVideoToPlayPauseHint: String
    val tapTrimPreviewsToPlayPauseHint: String
    val subAutoAddedBadge: String
    val subCurrentTimeLabel: String
    val subTotalDurationLabel: String
    val subRibbonTitle: String
    val subRibbonHint: String
    val subRibbonEmptyCueHint: String
    val subInlineEditorTitle: (index: Int) -> String
    val subInlineEditorTextLabel: String
    val subInlineEditorStartLabel: String
    val subInlineEditorEndLabel: String
    val subCompactStartShort: String
    val subCompactEndShort: String
    val subInlineEditorDelete: String
    val subInlineEditorDone: String
    val subBulkEditButton: String
    val subBulkEditTitle: String
    val subBulkEditSubtitle: String
    val subBulkEditCountBadge: (count: Int) -> String
    val subEmbedModeTitle: String
    val subSoftsubTitle: String
    val subSoftsubSub: String
    val subHardsubTitle: String
    val subHardsubSub: String
    val subHardsubUnavailableNote: String
    val subSoftsubContainerLabel: String
    val subFontSectionTitle: String
    val subFontSectionSub: String
    val subFontSizeLabel: String
    val subSizeSmall: String
    val subSizeMedium: String
    val subSizeLarge: String
    val subSizeXLarge: String
    val subFontRobotoTag: String
    val subFontMontserratTag: String
    val subFontPtSerifTag: String
    val subFontPoppinsTag: String
    val subFontBarlowCondTag: String
    val subFontUbuntuTag: String
    val subFontPlexArabicTag: String
    val subFontKanitTag: String
    val subFontPlexMonoTag: String
    val subFontMoreToggle: String
    val subFontLessToggle: String
    val errNoSubtitlesLoaded: String
    val errSubtitleLoadFailed: (msg: String) -> String
    val stepSubSoftsub: (ext: String) -> String
    val stepSubHardsub: (codecTag: String, bitTag: String, crf: Int) -> String
    val bannerSubSoftsub: (ext: String, count: Int) -> String
    val bannerSubHardsub: (codecTag: String, crf: Int, font: String, count: Int) -> String
    val crashReportDialogTitle: String
    val crashReportDialogSub: String
    val actionCopyCrashReport: String
    // On-device AI auto-subtitle & EN<->TR translation
    val aiSubCardTitle: String
    val aiSubCardSubtitle: String
    val aiSubStackBadgeTitle: String
    val aiSubStackBadgeSub: String
    val aiSubWorkflowTitle: String
    val aiSubWorkflowStep1Title: String
    val aiSubWorkflowStep1Body: String
    val aiSubWorkflowStep2Title: String
    val aiSubWorkflowStep3Title: String
    val aiSubWorkflowStep3Body: String
    val aiSubWorkflowStep3Off: String
    val aiSubWorkflowFlowLine: String
    val aiSubAutoAsrLabel: String
    val aiSubSourceLangLabel: String
    val aiSubLangAuto: String
    val aiSubLangEn: String
    val aiSubLangTr: String
    val aiSubLangOther: String
    val aiSubTargetLabel: String
    val aiSubTargetAutoSwap: String
    val aiSubTargetToTr: String
    val aiSubTargetToEn: String
    val aiSubTargetOriginal: String
    val aiSubTargetOriginalChip: String
    val aiSubTargetOther: String
    val aiSubStyleLabel: String
    val aiSubStyleNatural: String
    val aiSubStyleFormal: String
    val aiSubStyleStreetSlang: String
    val aiSubSystemPromptPlaceholder: String
    val aiSubSystemPromptAutoNote: String
    val aiSubSystemPromptShortWarning: String
    val aiSubSystemPromptActiveWarnPill: String
    val aiSubLangPickerSourceTitle: String
    val aiSubLangPickerTargetTitle: String
    val aiSubLangPickerSecondaryTitle: String
    val aiSubEditSecondaryLangCd: String
    val aiSubDownloadNotifChannel: String
    val aiSubDownloadNotifTitle: String
    val aiSubDownloadNotifComplete: String
    val aiSubLangPickerSearchPlaceholder: String
    val aiSubLangPickerEmpty: String
    val aiSubModelsReadyBadge: String
    val aiSubModelsMissingBadge: (sizeText: String) -> String
    val aiSubActionDownloadModels: (sizeText: String) -> String
    val aiSubActionPickDeviceModels: String
    val aiSubActionPickDeviceFolder: String
    val aiSubActionPickDeviceFiles: String
    val aiSubPersistentStorageNote: String
    val aiSubLinkSuccess: (count: Int, names: String) -> String
    val aiSubLinkNoneMatched: String
    val aiSubActionDeleteModels: String
    val aiSubActionGenerate: String
    val aiSubActionTranslateLoaded: String
    val subSaveSubtitleButton: String
    val aiSubLoadedSubtitleBanner: (name: String, count: Int) -> String
    val aiSubUseAudioInsteadButton: String
    val aiSubUseLoadedSubtitleButton: String
    val aiSubDirectTranslateBannerLabel: String
    val aiSubSelectTargetHint: String
    val aiSubActionCancel: String
    val aiSubActionExportSrt: String
    val aiSubActionExportAss: String
    val aiSubDownloadingModel: (name: String, idx: Int, total: Int) -> String
    val aiSubDownloadingParallel: (done: Int, total: Int) -> String
    val aiSubScreenTitle: String
    val aiSubStepBadge: (step: Int, total: Int, tag: String) -> String
    val aiSubStepTagAudio: String
    val aiSubStepTagAsr: String
    val aiSubStepTagTranslate: String
    val aiSubTelemetryChunks: (done: Int, total: Int) -> String
    val aiSubTelemetryLines: (done: Int, total: Int) -> String
    val aiSubTelemetryElapsed: (clock: String) -> String
    val aiSubFeedTitleAsr: String
    val aiSubFeedTitleTranslate: String
    val aiSubFeedSubtitle: String
    val aiSubFeedWaitingPlaceholder: String
    val aiSubFeedLatestBadge: String
    val aiSubFeedOriginalLabel: (lang: String) -> String
    val aiSubFeedTranslatedLabel: (lang: String) -> String
    val aiSubActionOpenStudio: String
    val aiSubStageExtractingAudio: String
    val aiSubStageVadScanning: String
    val aiSubStageLoadingAsr: String
    val aiSubStageAsrProcessing: (current: Int, total: Int) -> String
    val aiSubStageLoadingGemma: (modelName: String) -> String
    val aiSubStageGemmaFirstBatch: (modelName: String) -> String
    val aiSubStageGemmaProcessing: (current: Int, total: Int) -> String
    val aiSubFeedGroupCountBadge: (count: Int) -> String
    val aiSubStageDone: (cueCount: Int) -> String
    val aiSubExportSuccess: (displayPath: String) -> String
    val aiSubExportFailed: (msg: String) -> String
    val aiSubErrNativeEngineMissing: String
    val aiSubErrModelMissing: (modelName: String) -> String
    val aiSubErrModelLoadFailed: (modelName: String) -> String
    val aiSubErrAudioExtractFailed: String
    val aiSubErrNoSpeechFound: String
    val aiSubErrWorkerBindFailed: String
    val aiSubErrDownloadFailed: (msg: String) -> String
    val aiSubNoAudioWarning: String
}

object TurkishStrings : AppStrings {
    override val language = AppLanguage.TR
    override val languageSelectorCd = "Dil seç"
    override val languageAutoSystem = "Sistem Dili (Otomatik)"
    override val historyTitle = "Son Çıktılar"
    override val historyClear = "Temizle"
    override val historyClearCd = "Geçmişi temizle"
    override val historyEmpty = "Henüz işlenmiş dosya yok. Bir video seçerek başlayın."
    override val batteryOptDialogTitle = "Pil Tasarrufunu Yoksay"
    override val batteryOptDialogBody = "FFmpeg uzun video kodlamalarında işlemci çekirdeklerini tam performansta kullanabilmek ve arka planda kısıtlanmamak için pil optimizasyonunun kapatılmasını önerir."
    override val batteryOptAllowButton = "İzin Ver"
    override val batteryOptLaterButton = "Sonra"
    override val bgSetupDialogTitle = "Arka Plan & Performans"
    override val bgSetupDialogSubtitle = "Uzun kodlamaların arka planda donmaması ve tam hızda çalışması için iki ayarı onaylayın."
    override val bgSetupDialogSubtitleSingle = "Uzun kodlamaların ve indirmelerin arka planda kesintiye uğramaması için pil kısıtlamasını kaldırın."
    override fun bgSetupProgressBadge(approved: Int, total: Int) =
        if (approved >= total) "$approved/$total HAZIR" else "$approved/$total ONAYLI"
    override val bgSetupApprovedBadge = "Onaylı"
    override val bgSetupBatteryTitle = "Pil Tasarrufunu Yoksay"
    override val bgSetupBatterySub = "Sistemin CPU çekirdeklerini kısıtlamasını ve işlemi durdurmasını engeller."
    override val bgSetupAppLaunchTitle = "Uygulama Başlatma"
    override val bgSetupAppLaunchSub = "Otomatik yönet'i kapatıp 'Arka planda çalış' seçeneğini açın."
    override val bgSetupAppLaunchSubXiaomi = "Arka planda otomatik başlatmaya izin verin."
    override val bgSetupAppLaunchSubOppo = "Otomatik başlatma ve arka plan etkinliğine izin verin."
    override val bgSetupAppLaunchSubGeneric = "Arka planda çalışma ve otomatik başlatmaya izin verin."
    override val bgSetupOpenSettingsButton = "Ayarları Aç"
    override val bgSetupConfirmDoneButton = "Açtım"
    override val bgSetupAllReadyButton = "Tamam"
    override val creditsInfoCd = "Kütüphane ve emek sahipleri"
    override val creditsDialogTitle = "Açık Kaynak Emeği"
    override val creditsDialogSubtitle = "Bu uygulama aşağıdaki açık kaynak kütüphanelerin ve geliştiricilerinin emeği üzerine kuruludur."
    override val creditsCoreSectionLabel = "Çekirdek Medya Motoru"
    override val creditsCoreCreators = "Kurucu: Fabrice Bellard · Lider & Ekip: Michael Niedermayer ve FFmpeg Geliştiricileri"
    override val creditsCoreEncoders = "Dahili kodekler: x264 (VideoLAN), x265 (MulticoreWare), LAME MP3"
    override val creditsOriginalLibSectionLabel = "Orijinal Android Kütüphanesi"
    override val creditsOriginalLibCreator = "Yapımcı: Taner Şener (ARTHENICA)"
    override val creditsNextLibSectionLabel = "Aktif Android Kütüphanesi"
    override val creditsForkSectionLabel = "Kullanılan Özel Fork"
    override val creditsForkMaintainer = "Sürdürücü: Jokobee & ffmpegkit-maintained Topluluğu"
    override val creditsMedia3SectionLabel = "Donanım Hızlandırma Motoru"
    override val creditsMedia3Author = "Geliştirici: Google / Android Open Source Project (Apache 2.0)"
    override val creditsAiEnginesSectionLabel = "Çevrimdışı Yapay Zeka & Çeviri"
    override val creditsAiEnginesAuthor =
        "Sherpa-ONNX (Apache 2.0) · ONNX Runtime (MIT) · Google LiteRT-LM (Apache 2.0)\n" +
            "Silero VAD (MIT) · Smart-Turn v3.2 (BSD-2) · Parakeet Ultra 0.6B (CC BY 4.0)\n" +
            "Qwen3-ASR 0.6B (Apache 2.0) · Tencent Hy-MT3-1.8B (Apache 2.0)"
    override val creditsAiEnginesExtraNote =
        "AI model ağırlıkları APK'ya gömülmez; kullanıcı isterse cihazdaki özel uygulama depolamasına indirilir."
    override val creditsBalbalSectionLabel = "Türkçe Konuşma Tanıma"
    override val creditsBalbalAuthor =
        "Speech recognition by balbal-v2-manas (Eray Yapağcı) · Powered by balbal (github.com/erayyap/balbal)"
    override val creditsBalbalExtraNote =
        "Kod: Apache 2.0 · Ağırlıklar: balbal Community License 1.1 (araştırma, ticari olmayan kullanım ve uygun küçük işletmeler için ücretsiz). The encoder was initialized from NVIDIA's stt_en_fastconformer_ctc_large (CC BY 4.0)."
    override val creditsScrollDownCd = "Aşağı kaydır"
    override val actionClose = "Kapat"

    override val actionBack = "Geri"
    override val actionCancel = "İptal Et"
    override val actionStart = "İşlemi Başlat"
    override val actionOpen = "Oynat / Aç"
    override val actionPlayOutput = "Oynat"
    override val actionEditOutput = "Editle"
    override val actionShare = "Paylaş"
    override val actionNewTask = "Yeni İşlem"
    override val actionHome = "Ana Menü"
    override val actionBackToSettings = "Ayarlara Dön"
    override val toastNoAppToOpenFile = "Dosyayı açacak uygulama bulunamadı."
    override val toastShareFailed = "Paylaşım başlatılamadı."
    override val chooserPlayVideoWith = "Hangi uygulamada oynatılsın?"
    override val toastNoAppToPlayVideo = "Videoyu açacak uygulama bulunamadı."

    override val analyzingMedia = "Medya analiz ediliyor..."
    override val selectSourceMedia = "Kaynak Medya Seç"
    override val pickGalleryVideo = "Galeri (Video)"
    override val pickFile = "Dosya Seç"
    override val changeFile = "İptal Et"
    override val changeFileCd = "Seçili medyayı iptal et"
    override val mediaAutoAddedBadge = "Otomatik eklendi"
    override val audioOnlyTag = "SES"
    override val audioTrackPrefix = "Ses"
    override val noneLabel = "Yok"
    override val evenDimensionFixChip = "Tek Piksel Koruması"

    override val noVideoBadge = "Video yok"
    override val noAudioBadge = "Ses izi yok"
    override val catTargetSize = "Hedef Boyut"
    override val catTrim = "Videoyu Kes"
    override val catOther = "Daha Fazla"

    override val modeCustomSizeTitle = "Özel Boyut"
    override val modeCustomSizeShortSub = "MB Gir"
    override val modeCustomSizeSub = "İstediğin MB hedefi · 2-Pass"
    override val modeDiscordSub = "< 20 MB · Gerçek 2-Pass ABR"
    override val modeWhatsappSub = "< 100 MB · Gerçek 2-Pass ABR"
    override val modeGmailSub = "< 25 MB · Gerçek 2-Pass ABR"
    override val modeTrimTitle = "Videoyu Kes"
    override val modeTrimSub = "Akıllı Keyframe tarama\nKayıpsız / Hassas"
    override val modeTrimShortSub = "Keyframe · Hassas"
    override val modeRemuxTitle = "Formatı Dönüştür"
    override val modeRemuxShortTitle = "Formatı Dönüştür"
    override val modeRemuxSub = "%100 kayıpsız MP4 kutu yenileme (-c copy)"
    override val modeExtractAudioTitle = "Sesi Çıkart"
    override val modeExtractAudioSub = "Orijinal (Kayıpsız) / AAC / FLAC / MP3"
    override val modeAudioOnlyTitle = "Sadece Sesi Dönüştür"
    override val modeAudioOnlySub = "Görüntü %100 copy · Ses AAC"
    override val modeVideoOnlyTitle = "Sadece Görüntüyü Dönüştür"
    override val modeVideoOnlySub = "CRF 16/20 · Ses %100 copy"
    override val modeVideoAndAudioTitle = "Görüntüyü + Sesi Dönüştür"
    override val modeVideoAndAudioSub = "CRF 16/20 · 8/10-bit · AAC"
    override val modeCustomCmdTitle = "Özel FFmpeg Komutu"
    override val modeCustomCmdSub = "Tam komut yapıştır (&& zinciri dahil)"
    override val modeEmbedSubtitlesTitle = "Akıllı Altyazı"
    override val modeEmbedSubtitlesSub = "Otomatik altyazı ekleme · Çeviri · Hardsub · Softsub"
    override val badgeLossless = "Kayıpsız"
    override val badgeLossy = "Kayıplı"

    override val codecSectionTitle = "Video Kodeği & Renk Derinliği"
    override val codecSectionSub: (String, String) -> String = { codec, bitDepth -> "Girdi: $codec · $bitDepth · H.265 çıktılar otomatik -tag:v hvc1 alır" }
    override val codecH264Badge = "Uyumluluk"
    override val codecH265Badge = "Kalite"
    override val colorBitDepthLabel = "Renk Bit Derinliği"
    override val bit8Compatible = "8-bit (Uyumlu)"
    override val bit8Default = "8-bit (Varsayılan)"
    override val bit10Preserve = "10-bit (Koru)"
    override val nonNativeTenBitWarning: (String) -> String = { src -> "Uyarı: Orijinal kaynak video $src (10-bit değil). 8-bit kaynaktan 10-bit kodlamak ekstra renk derinliği katmaz, kodlama süresini uzatır ve bazı cihazlarda uyumluluğu düşürebilir." }
    override val nativeTenBitSourceBanner: (String, Boolean) -> String = { src, tenBitSelected ->
        if (tenBitSelected) {
            "HDR kaynak ($src): HDR görüntüyü ve 10-bit renk derinliğini korumak için 10-bit (yuv420p10le) etkin."
        } else {
            "HDR kaynak ($src): HDR'yi korumak için 10-bit (Koru) seçeneğini kullanmanız önerilir."
        }
    }
    override val nativeTenBitSwitchToHevcHint: (String) -> String = { src ->
        "HDR kaynak ($src): HDR'yi korumak için H.265 (HEVC) seçip 10-bit kullanmanız önerilir."
    }
    override val fpsResSectionTitle = "FPS & Akıllı Çözünürlük"
    override val fpsResSectionSub = "Akıllı oran motoru: Uzun dikey (9:21–9:16), kare/4:3/4:5, 16:10/16:9, Sinema (21:9/32:9) ve anamorfik SAR otomatik ayarlanır"
    override val recommend30Fps720pText: (Int) -> String = { vkbps -> "Video bit hızı 700k altına düşüyor (${vkbps}k). Daha net görüntü için 30 FPS ve 720p tavsiye edilir." }
    override val recommend30Fps720pAppliedText: (Int) -> String = { vkbps -> "Video bit hızı 700k altına düştüğü için (${vkbps}k) daha net görüntü adına 30 FPS ve 720p otomatik seçildi." }
    override val recommendSmartTargetText: (Int, String) -> String = { vkbps, target -> "Bu bit hızında (${vkbps}k) daha net görüntü için $target tavsiye edilir." }
    override val recommendSmartTargetAppliedText: (Int, String) -> String = { vkbps, target -> "Bit hızına (${vkbps}k) göre daha net görüntü adına $target otomatik seçildi." }
    override val recommendLowerResFpsText: (Int, String) -> String = { vkbps, rec -> "Bu çözünürlük/FPS için video bit hızı düşük (${vkbps}k). Daha net görüntü için $rec tavsiye edilir." }
    override val turboH264LimitDialogTitle = "H.264 Donanım Sınırı Uyarısı"
    override val warn4kH264HwLimitText: (String, Int) -> String = { resLabel, vkbps -> "$resLabel çözünürlükte H.264 bu bit hızında (${vkbps}k) MediaCodec donanım sınırına takıldığı için hedef dosya boyutu taşabilir ve görüntüde bulanıklaşma olabilir. Hedef boyutu tutturmak ve netliği korumak için önce güvenli alt çözünürlükle, dilerseniz H.265 ile hızlandırabilirsiniz (diğer tüm ayarlarınız korunur)." }
    override val warn4kH264HwLimitH265OnlyText: (String, Int) -> String = { resLabel, vkbps -> "$resLabel çözünürlükte H.264 bu bit hızında (${vkbps}k) MediaCodec donanım sınırına takıldığı için hedef dosya boyutu taşabilir ve görüntüde bulanıklaşma olabilir; daha düşük çözünürlükler bile taşmayı önleyemiyor. Hedef boyutu tutturmak ve netliği korumak için H.265 ile hızlandırmanız önerilir (diğer tüm ayarlarınız korunur)." }
    override val switchToH265Action = "H.265 ile Hızlandır"
    override val switchToResAction: (String) -> String = { resLabel -> "$resLabel çözünürlük ile Hızlandır" }
    override val turboH264ProceedAnywayAction = "Yine de Hızlandır"
    override val turboH264BackAction = "Geri Dön"
    override val fpsOriginalLabel = "Orijinal FPS"
    override val fpsKeepSub = "Koru"
    override val targetResolutionLabel = "Hedef Çözünürlük"
    override val resOriginalLabel = "Orijinal"
    override val activeFilterPrefix = "Aktif Filtre:"
    override val presetSectionTitle = "Kodlama Hızı (Preset)"
    override val presetCrfSub: (String) -> String = { rec -> "Önerilen: $rec · CRF dönüşümünde daha yavaş preset daha küçük dosya boyutu üretir, kalite değişmez." }
    override val presetTargetSizeSub: (String) -> String = { rec -> "Önerilen: $rec" }
    override val presetTargetSizeHighlight = "Daha yavaş preset görüntü kalitesini artırır; daha küçük dosya boyutu üreteceği için sıkıştırma kalitesini artırır."
    override val presetVerySlowNote = "Not: slow ile veryslow arasındaki gerçek kalite/verimlilik farkı yalnızca ~%2–4 civarındadır; ancak kodlama süresi yaklaşık 2–3 kat uzar."
    override val presetFastTargetSizeNote = "Not: 2 geçişli hedef boyutta 1. geçiş zaten hızlı analiz yapar; fast asıl farkı 2. geçişte yaratır ve slow'a göre toplamda yaklaşık %35–50 daha hızlı tamamlanır (sıkıştırma verimliliği hafifçe düşer)."
    override val presetFastCrfNote = "Not: Tek geçişli CRF kodlamada fast, slow'a göre yaklaşık %45–65 daha hızlı tamamlanır (aynı kalitede dosya boyutu biraz daha büyük olabilir)."
    override val audioBitrateTitle = "Ses Bitrate (AAC · Kayıplı)"
    override val audioBitrateExtractTitle: (String) -> String = { fmt -> "Çıktı Ses Bitrate ($fmt)" }
    override val audioBitrateSub: (Int) -> String = { kbps -> "32k – 768k aralığı desteklenir (5.1 surround için 320k/384k+ dahil) · Aktif: ${kbps}k" }
    override val audioBitrateMp3Sub: (Int) -> String = { kbps -> "MP3 için 32k – 320k aralığı desteklenir · Aktif: ${kbps}k" }
    override val audioBitrateSourceCapSub: (Int, Int) -> String = { src, kbps -> "Kaynak ses: ${src}k · Hızlı seçenekler kaynak kalitesine göre ayarlandı · Aktif: ${kbps}k" }
    override val audioSourceQualityBanner: (String?, Int?, Boolean, Int?) -> String = { codec, kbps, isLossless, channels ->
        val parts = buildList {
            codec?.takeIf { it.isNotBlank() }?.let { add(it.uppercase()) }
            when {
                isLossless && kbps != null && kbps > 0 -> add("Kayıpsız (${kbps}k)")
                isLossless -> add("Kayıpsız")
                kbps != null && kbps > 0 -> add("${kbps}k")
            }
            when {
                channels != null && channels >= 8 -> add("7.1")
                channels != null && channels >= 6 -> add("5.1")
            }
        }
        val detail = parts.joinToString(" · ").ifBlank { "Bilinmiyor" }
        "Kaynak ses kalitesi: $detail"
    }
    override val audioBitrateUpscaleWarning: (Int, String, Int) -> String = { src, codec, req -> "Uyarı: Kaynağın sesi ${src}k ($codec) seviyesinde. Bundan yüksek bitrate (${req}k) girmek ses kalitesini artırmaz, yalnızca dosya boyutunu gereksiz büyütür." }
    override val customBitrateLabel = "Özel Bitrate (32..768 kbps)"
    override val customBitrateMp3Label = "Özel Bitrate (32..320 kbps)"
    override val cancelConfirmTitle = "İşlemi İptal Et?"
    override val cancelConfirmBody = "Devam eden işlem durdurulacak ve şu ana kadarki ilerleme silinecek. Emin misiniz?"
    override val cancelConfirmYes = "Evet, İptal Et"
    override val cancelConfirmKeepRunning = "Devam Et"
    override val errUnsupportedMediaFile = "Bu dosya geçerli bir video veya ses izi içermiyor."
    override val errStartExceedsDuration: (String) -> String = { dur -> "Başlangıç zamanı video süresinden ($dur) küçük olmalıdır." }
    override val errEncodingInProgress = "Devam eden bir işlem var. Yeni dosya seçmek için önce mevcut işlemi bitirin veya iptal edin."
    override val outputFileNameHeader = "ÇIKTI DOSYA ADI"
    override val ffmpegCommandPreview = "FFmpeg Komutu Önizleme"
    override val actionHide = "Gizle"
    override val actionShow = "Göster"
    override val actionCopyCode = "Kodu Kopyala"
    override val actionCustomizeCode = "Özelleştir"

    override val twoPassTitle = "Gerçek 2-Pass Hedef Boyut Hesabı"
    override val twoPassSub = "Tek seferlik %4 güvenlik payı (MB × 8000 × 0.96) ile kapsayıcı taşması önlenir"
    override val targetMbInputLabel = "Hedef Boyut (MB) · Örn: 1, 10, 25"
    override val manualDurationLabel = "Süre okunamadı · Saniye olarak girin"
    override val secondsUnitShort = "sn"
    override val twoPassSummaryLine: (String, String, String, Int, Int, String) -> String = { mb, codec, bit, vkbps, abps, preset ->
        "Hedef: < $mb MB  |  ${codec}${bit} ${vkbps}k  |  Ses: ${abps}k  |  $preset"
    }
    override val lowBitrateWarning = "Not: Hedef/ses oranına göre video bitrati çok düşük, boyut aşabilir."

    override val previewStartTag = "BAŞLANGIÇ"
    override val previewEndTag = "BİTİŞ"
    override val previewFrameCd: (String, String) -> String = { tag, time -> "$tag karesi ($time)" }
    override val previewFrameFallbackCd: (String) -> String = { tag -> "$tag karesi" }
    override val playVideoButton = "Videoyu Oynat"
    override val trimStartLabel = "Başlangıç"
    override val trimEndLabel = "Bitiş"
    override val trimStartPlaceholder = "00:00 / sn (ör. 15)"
    override val trimStartSummaryDefault = "00:00"
    override val trimEndPlaceholder = "Son"
    override val trimEndExceedsDurationWarning: (String) -> String = { dur -> "Bitiş süresi video uzunluğunu ($dur) aşıyor!" }
    override val trimEndOutOfBoundsBadge = "SÜRE AŞILDI"
    override val trimStrategyLosslessTitle = "Kayıpsız Kes"
    override val trimStrategyLosslessSub = "Keyframe · Orijinal boyut"
    override val trimStrategyPreciseTitle = "Hassas Kes"
    override val trimStrategyPreciseSub = "Tam saniye · CRF kodlama"
    override val trimLosslessInfo = "Keyframe noktalarından kayıpsız kesilir; görüntü yeniden kodlanmadığı için orijinal kalır ve dosya boyutu kesilen süre oranında aynı kalır."
    override val trimPreciseInfo = "Video tam girdiğiniz saniyeden yeniden kodlanacağı için dosya boyutu epey büyüyebilir. CRF 16 (HEVC için CRF 20) ile kodlandığından neredeyse gözle görülemeyecek seviyede görüntü kaybı olur."
    override val scanningKeyframes = "Keyframe noktaları taranıyor..."
    override val showKeyframesButton = "Keyframe Noktalarını Göster"
    override val startKeyframesLabel = "Başlangıç Keyframe'leri"
    override val endKeyframesLabel = "Bitiş Keyframe'leri"
    override val noNearbyKeyframes = "Yakında keyframe bulunamadı"
    override val selectedKeyframeCd = "Seçili keyframe"
    override val trimModeTitle = "Kesim Modu"
    override val trimModeSub = "Kayıpsız kesimler -noaccurate_seek + -avoid_negative_ts make_zero kullanır"
    override val trimModeDisabledCd = "Hassas kesimde seçilemez"
    override val trimSubFullLosslessTitle = "Tam Kayıpsız"
    override val trimSubFullLosslessSub = "Görüntü + Ses copy (-noaccurate_seek)"
    override val trimSubVideoLosslessAudioAacTitle = "Görüntü Kayıpsız + Ses AAC Değiştir"
    override val trimSubVideoLosslessAudioAacSub = "5.1 / DTS / EAC3 için uyumlu kesim"
    override val trimSubCrfAudioCopyTitle = "Görüntü Değiştir (CRF) + Ses Kayıpsız"
    override val trimSubCrfAudioCopySub = "Hassas kesim · Ses %100 kayıpsız"
    override val trimSubCrfAudioAacTitle = "Görüntü + Ses Değiştir (CRF + AAC)"
    override val trimSubCrfAudioAacSub = "Hassas kesim · Tam yeniden kodlama"

    override val remuxCardTitle = "%100 Kayıpsız MP4 Paketleme"
    override val remuxCardSub = "Görüntü ve sese dokunmadan (-c copy) MP4 kabı yenilenir, moov başlığı dosya başına alınır (+faststart) ve uyumsuz altyazı/veri izleri elenir (-sn -dn)."
    override val remuxCardHighlight = "Saniyeler içinde tamamlanır · Sıfır kalite kaybı"
    override val audioOnlyCardTitle = "Görüntü %100 Kayıpsız Kopyalanır"
    override val audioOnlyCardSub: (String) -> String = { codec -> "Yalnızca ses akışı ($codec) seçilen bitrate'te AAC'ye çevrilir (-c:v copy)." }
    override val audioOnlyCardBody = "Opus, DTS, AC3 veya EAC3 sesli videoları telefon, WhatsApp ve MP4 oynatıcılarla tam uyumlu yapmak için idealdir."
    override val videoOnlyAudioTitle = "Ses Akışı"
    override val videoOnlyAudioCopySub: (String) -> String = { codec -> "Kaynak ses ($codec) yeniden kodlanmadan %100 kayıpsız kopyalanır (-c:a copy)." }
    override val videoOnlyNoAudioSub = "Videoda ses izi yok (-an)."
    override val videoOnlyCrfBody = "H.264 için CRF 16, H.265 için buna denk arşiv kalitesi CRF 20 uygulanır."
    override val audioExtractTitle = "Ses Çıkarma Formatı"
    override val audioExtractSub = "Kaynak ses zaten AAC veya MP3 ise yeniden kodlanmadan %100 kayıpsız kopyalanır"
    override val audioExtractOriginalOption: (String, String) -> String = { codec, ext -> "Orijinal ($codec → .$ext)" }
    override val audioExtractOriginalLabel = "Orijinal Kodek"
    override val customCmdTitle = "Özel FFmpeg Komutu (Yapıştır & Çalıştır)"
    override val customCmdSub = "Herhangi bir kaynaktan aldığınız FFmpeg/FFprobe komutunu hiç düzenlemeden doğrudan yapıştırın."
    override val customCmdAiTip = "ffmpeg ve ffprobe komutları, 2-pass, çok satırlı (\\ veya ^), Markdown ``` bloklu, Windows NUL veya farklı girdi dosya adlı (input.mp4, video.mkv vb.) kodlar seçili dosyanıza otomatik uyarlanır."
    override val customCmdPasteButton = "Panodan Yapıştır"
    override val customCmdClearButton = "Temizle"
    override val customCmdShortcutsLabel = "Hazır örnekler (dokunarak dene):"
    override val customCmdQuickRemuxChip = "Hızlı Remux"
    override val customCmdQuickTwoPassChip = "2-Pass (20MB)"
    override val customCmdQuickGifChip = "GIF (Paletli)"
    override val customCmdQuickMuteChip = "Sesi Kaldır"
    override val customCmdDefaultOutput = "cikti.mp4"
    override val customCmdInputLabel = "FFmpeg / FFprobe Kodunu Buraya Yapıştırın"
    override val customCmdPlaceholder = "Örn. yapay zekâdan kopyalanan tek/çoklu ffmpeg veya ffprobe komutu..."
    override val customCmdStepsDetected: (Int) -> String = { count ->
        if (count > 1) "$count aşamalı zincir komut algılandı" else "1 komut hazır"
    }
    override val customCmdBadgeInputAutoBound = "Seçili dosya otomatik bağlandı"
    override val customCmdBadgeTwoPassReady = "2-Pass log & null yolu ayarlandı"
    override val customCmdBadgeMarkdownCleaned = "Kod bloğu / açıklamalar temizlendi"
    override val customCmdBadgeWindowsNullFixed = "NUL → /dev/null"
    override val customCmdBadgeOutputAutoAdded = "Çıktı adı otomatik eklendi"
    override val customCmdBadgeSyntaxFixed = "Yazım / boşluk düzeltildi"
    override val customCmdBadgeAndroidCodecAdapted = "Android kodeğine uyarlandı"
    override val customCmdBadgeFfprobeDetected = "FFprobe analizi"
    override val customCmdProbeOutputPlaceholder = "Analiz çıktısı (ekranda gösterilir)"
    override val customCmdNoValidCommandWarning = "Metinde çalıştırılabilir FFmpeg / FFprobe komutu bulunamadı."

    override val passBadge: (Int, Int) -> String = { p, t -> "GEÇİŞ $p/$t" }
    override val processingBadge = "İŞLENİYOR"
    override val formatPercent: (Int) -> String = { pct -> "%$pct" }
    override val cpuBoostWithFreq: (String, Int) -> String = { ghz, cores -> "Prime ($ghz) öncelikli · $cores çekirdek tam güç" }
    override val cpuBoostGeneric: (Int) -> String = { cores -> "Prime çekirdek öncelikli · $cores çekirdek tam güç" }
    override val cpuLiveActiveWithFreq: (Int, Int, String) -> String = { active, total, ghz -> "$active/$total çekirdek aktif ($ghz)" }
    override val cpuLiveActiveGeneric: (Int, Int) -> String = { active, total -> "$active/$total çekirdek aktif" }
    override val cpuLiveRestricted: (Int, Int, String, Boolean) -> String = { active, total, mask, thermal ->
        if (thermal) "$active/$total çekirdek [$mask · kısıtlı · termal]" else "$active/$total çekirdek [$mask · kısıtlı]"
    }
    override val cpuLiveThrottledWithFreq: (Int, Int, String, String) -> String = { active, total, curGhz, hwGhz ->
        "$active/$total çekirdek · kısma ($curGhz/$hwGhz)"
    }
    override val cpuLiveThermalThrottled: (Int, Int) -> String = { active, total -> "$active/$total çekirdek · termal kısma" }
    override val wakeLockActiveSuffix = "Uyandırma kilidi aktif."
    override val enableMagicCapsuleButton = "Canlı Güncelleme İznini Aç"
    override val successCd = "Başarılı"
    override val successTitle = "İşlem Tamamlandı"
    override val successMediaStoreNote = "Galeri ve Son Dosyalar için MediaStore anında güncellendi."
    override val successCommandOutputTitle = "Komut Çıktısı"
    override val successCustomCmdOutputReady = "Komut çıktısı hazır (ekrandan kopyalayabilirsiniz)."
    override val actionCopyOutput = "Çıktıyı Kopyala"
    override val actionCopyRawError = "Ham Hatayı Kopyala"
    override val actionCopied = "Kopyalandı"
    override val rawErrorBoxTitle = "Ham Hata Metni"
    override val aiErrorCopyGuidance = "Bu ham hata metnini kopyalayıp inceleyerek veya hata ayıklama araçlarıyla paylaşarak Android FFmpegKit ile tam uyumlu komutu kolayca bulabilirsiniz."
    override val smallerPercentBadge: (Int) -> String = { pct -> "%$pct daha küçük" }
    override val failedCancelledTitle = "İşlem İptal Edildi"
    override val failedErrorTitle = "Hata Oluştu"
    override val logConsoleHeader = "Durum ve Hata Günlüğü"
    override val logConsoleEmpty = "Başlatıldı, aşama değişiklikleri ve varsa hatalar burada gösterilir."
    override val activePerfStampTitle = "Aktif Motor Damgası"

    override val errAnalyzeFailed: (String) -> String = { detail -> "Dosya analiz edilemedi: $detail" }
    override val errSelectMediaFirst = "Önce yukarıdan bir video veya dosya seçin."
    override val errNoVideoTrack = "Bu dosyada video akışı bulunamadı! Sesi Çıkart veya Özel Komut kullanın."
    override val errNoAudioTrack = "Bu videoda ses izi bulunamadı!"
    override val errEnterTrimTimeFirst = "Önce başlangıç veya bitiş zamanı girin."
    override val errInvalidStartTime = "Başlangıç zamanı geçersiz (Örn: 00:01:00 veya 01:30)."
    override val errInvalidEndTime = "Bitiş zamanı geçersiz (Örn: 00:02:32 veya 02:32)."
    override val errEndBeforeStart = "Hata: Bitiş zamanı başlangıçtan büyük olmalı!"
    override val errKeyframeRequiresVideo = "Bu dosyada video akışı yok, keyframe taraması yalnızca video için çalışır."
    override val errKeyframeScanFailed: (String) -> String = { msg -> "Keyframe taraması başarısız: $msg" }
    override val errInvalidTargetMb = "Geçerli bir MB değeri girin (Örn: 1, 8, 25)."
    override val errEnterManualDuration = "Video süresi okunamadı, lütfen süreyi saniye olarak girin."
    override val errNoTrimRangeEntered = "Başlangıç veya bitiş zamanı girmediniz!"
    override val errInvalidTimeFormat = "Zaman formatı hatalı (Örn: 01:30 veya 00:01:30)."
    override val errEnterCustomCommand = "Çalıştırmak için bir FFmpeg veya FFprobe komutu girin."

    override val notifChannelName = "Medya İşleme"
    override val notifChannelDesc = "FFmpeg dönüştürme ve kesim ilerleme bildirimi"
    override val notifPreparing = "Hazırlanıyor..."
    override val logTagStarted = "[Başlatıldı]"
    override val logTagActive = "[Aktif]"
    override val logTagStep: (Int, Int) -> String = { p, t -> "[Aşama $p/$t]" }
    override val logTagError = "[Hata]"
    override val logTagCompleted = "[Tamamlandı]"
    override val processingSavingToStorageStatus = "Galeriye kaydediliyor…"
    override val processingFinalizingInfoTitle = "Endişelenmeyin, işlem donmadı"
    override val processingFinalizingMuxBody = "Son kareler dosyaya mühürleniyor ve hızlı oynatma dizini (faststart) düzenleniyor. Birkaç saniye içinde tamamlanacak."
    override val processingFinalizingPass1Body = "1. geçiş analizi tamamlandı, 2. geçişe hazırlanılıyor."
    override val processingFinalizingSavingBody = "Kodlama tamamlandı — dosya galeriye kopyalanıyor, neredeyse bitti."
    override val errFfmpegExitCode: (Int) -> String = { code -> "FFmpeg hata kodu ile durdu (kod: $code)." }
    override val errOutputNotCreated = "Çıktı dosyası oluşturulamadı."
    override val errUnexpected = "Beklenmeyen bir hata oluştu."
    override val successOutputSize: (String) -> String = { size -> "Başarılı! Çıktı Boyutu: $size" }
    override val errCustomCmdEmpty = "Geçerli bir FFmpeg veya FFprobe komutu girilmedi."
    override val hintCustomCmdExample = "Örnek: ffmpeg -i \"\$IN\" -c:v libx264 -crf 20 cikti.mp4 veya ffprobe -v error -show_streams video.mp4"
    override val customCmdStepMulti: (Int, Int) -> String = { p, t -> "Komut $p/$t çalıştırılıyor" }
    override val customCmdStepSingle = "Özel FFmpeg komutu çalıştırılıyor"
    override val customCmdStepProbeMulti: (Int, Int) -> String = { p, t -> "FFprobe komutu $p/$t çalıştırılıyor" }
    override val customCmdStepProbeSingle = "FFprobe analizi çalıştırılıyor"
    override val customCmdOutputLabel = "Özel Komut"
    override val errCustomCmdFailed: (Int) -> String = { code -> "Özel FFmpeg komutu başarısız oldu (kod: $code)." }
    override val hintCustomCmdSyntax: (String) -> String = { _ -> "Hata günlüğündeki FFmpeg mesajına göz atın; desteklenmeyen kodek veya filtre yazım hatası olabilir." }
    override val successCustomCmdDoneNoFiles = "Başarılı! Komut tamamlandı."
    override val successCustomCmdSavedFiles: (Int, String) -> String = { count, total -> "Başarılı! $count dosya kaydedildi ($total)" }
    override val bannerTrimRange: (String, String, String) -> String = { s, e, sub -> "Aralık: $s → $e | $sub" }
    override val bannerRemux = "Kayıpsız MP4 kutu yenileme (-c copy +faststart)"
    override val bannerAudioOnly: (Int) -> String = { ab -> "Görüntü %100 copy | Ses: ${ab}k AAC" }
    override val bannerVideoOnly: (String, String, Int, String) -> String = { codec, bit, crf, preset -> "${codec}${bit} CRF $crf ($preset) | Ses copy" }
    override val bannerSilentAudio = "Sessiz"
    override val bannerExtractAudio: (String) -> String = { fmt -> "Ses Çıkarma · $fmt" }
    override val bannerCustomCmd = "Özel FFmpeg Komutu (Çıktılar otomatik taşınır)"
    override val hintTrimLosslessAudio = "İpucu: Ses kodeği MP4 kutusuna uymuyorsa (ör. Opus/DTS/EAC3) 2. kesim modunu (Görüntü Kayıpsız + Ses AAC Değiştir) seçin."
    override val hintVideoOnlyAudio = "İpucu: Ses kodeği MP4 kutusuna uymuyorsa Görüntüyü + Sesi Dönüştür seçeneğini kullanın."
    override val hintRemuxCompat = "İpucu: Ses veya video kodeği MP4 kabıyla uyumsuzsa Sadece Sesi Dönüştür veya Görüntüyü + Sesi Dönüştür seçeneğini deneyin."
    override val errSafReadFailed = "Dosya okuma erişimi alınamadı (SAF)"
    override val errUnknown = "Bilinmeyen hata"
    override val errMediaStoreInsertFailed = "MediaStore kaydı oluşturulamadı"
    override val errOutputStreamFailed = "Çıktı akışı açılamadı"
    override val errSaveFailed: (String) -> String = { detail -> "Dosya kaydedilemedi: $detail" }
    override val errUnknownMediaStore = "Bilinmeyen MediaStore hatası"

    override val telemetryPrefix = "Süre"
    override val stepPass1 = "1/2 Geçiş (Analiz ediliyor)"
    override val stepPass2 = "2/2 Geçiş (Kodlanıyor)"
    override val stepTrimLossless = "Kayıpsız kesiliyor (-noaccurate_seek)"
    override val stepTrimVideoLosslessAudioAac: (Int?) -> String = { ab ->
        if (ab != null && ab > 0) "Görüntü kayıpsız + Ses ${ab}k AAC kesiliyor" else "Görüntü kayıpsız kesiliyor"
    }
    override val stepTrimCrfAudioCopy: (String, String, Int, String) -> String = { codec, bit, crf, _ -> "Kesilip ${codec}${bit} CRF $crf · Ses copy" }
    override val stepTrimCrfAudioAac: (String, String, Int, String, Int?) -> String = { codec, bit, crf, _, ab ->
        if (ab != null && ab > 0) "Kesilip ${codec}${bit} CRF $crf + AAC ${ab}k" else "Kesilip ${codec}${bit} CRF $crf · Sessiz"
    }
    override val stepRemux = "Kutu / format yenileniyor (-c copy)"
    override val stepAudioOnly: (Int) -> String = { ab -> "Görüntü copy · Ses ${ab}k AAC" }
    override val stepVideoOnly: (String, String, Int, String) -> String = { codec, bit, crf, _ -> "Görüntü ${codec}${bit} CRF $crf · Ses copy" }
    override val stepExtractOriginal: (String, String) -> String = { codec, ext -> "Orijinal ses (%100 kayıpsız: $codec → .$ext)" }
    override val stepExtractFlacCopy = "Ses zaten FLAC · %100 kayıpsız kopyalanıyor"
    override val stepExtractFlac16Transcode = "Ses kayıpsız FLAC (16-bit) olarak çıkarılıyor"
    override val stepExtractFlac24Transcode = "Ses kayıpsız FLAC (24-bit) olarak çıkarılıyor"
    override val stepExtractAacCopy = "Ses zaten AAC · %100 kayıpsız kopyalanıyor"
    override val stepExtractAacTranscode: (Int) -> String = { ab -> "Ses ${ab}k AAC olarak çıkarılıyor" }
    override val stepExtractMp3Copy = "Ses zaten MP3 · %100 kayıpsız kopyalanıyor"
    override val stepExtractMp3Transcode: (Int) -> String = { ab -> "Ses ${ab}k MP3 olarak çıkarılıyor" }
    override val customCommandOutputPlaceholder = "Komutta belirtilen çıktı"
    override val fileTagClip = "Kesit"
    override val fileTagSilent = "Sessiz"
    override val fileTagOriginal = "Orijinal"
    override val fileTagAudio = "Ses"

    override val actionInAHurry = "Acelem Var"
    override val turboButtonSubBadge = "MediaCodec Hızlı"
    override val turboConfirmTitle = "Donanım Hızlandırmaya Geçilsin mi?"
    override val turboConfirmBody = "MediaCodec donanım kodlayıcısı (Media3) kullanılacak ve işlem çok daha hızlı tamamlanacaktır.\n\nAncak şu anki FFmpeg yöntemi gibi videoyu önden analiz edip sahnelere akıllı bitrate dağıtımı yapmaz; bu nedenle görüntü kalitesi FFmpeg kadar yüksek olmayabilir.\n\nSeçtiğiniz tüm ayarlar (kodek, çözünürlük, FPS, hedef boyut vb.) aynen korunur; mevcut işlem anında iptal edilip donanım motoruyla baştan başlar."
    override val turboConfirmQuestion = "Devam etmek istediğinizden emin misiniz?"
    override val turboConfirmYes = "Evet, Hızlandır"
    override val turboConfirmNo = "Vazgeç"
    override val turboScreenTitle = "Turbo · MediaCodec"
    override val turboGaugeSubLabel = "DONANIM HIZLANDIRMA"
    override val turboHardwareChip = "Zero-Copy GPU · MediaCodec HW"
    override val turboStatusPreparing = "MediaCodec donanım motoru hazırlanıyor..."
    override val turboStatusEncoding = ""
    override val turboStatusSaving = "Çıktı Movies/Editerya klasörüne kaydediliyor..."
    override val turboElapsedLabel: (String) -> String = { t -> "Geçen Süre: $t" }
    override val turboSuccessBadge = "MediaCodec Donanım Çıktısı"
    override val turboUnsupportedTitle = "Format Donanım Motorunda Desteklenmiyor"
    override val turboUnsupportedBody = "Bu dosyanın video/ses kodeği veya kapsayıcı biçimi cihazdaki Android MediaCodec donanım motoru tarafından tanınmadı ya da desteklenmiyor."
    override val turboUnsupportedHint = "İpucu: FFmpeg yazılım motoru MKV, DTS, AC3, FLAC ve özel 10-bit formatlar dahil neredeyse her dosyayı sorunsuz işler. Aynı ayarlarla FFmpeg'e dönebilirsiniz."
    override val turboErrorGenericHint = "İpucu: Cihaz donanım kodlayıcısı seçili ayarlarla bu videoyu işleyemedi. Aynı ayarlarla FFmpeg motorunda devam edebilirsiniz."
    override val turboFallbackToFfmpegButton = "FFmpeg ile Devam Et"
    override val turboFallbackFastFfmpegButton = "FFmpeg (Fast) ile Devam Et"
    override val turboNotifTitle = "Turbo · MediaCodec"
    override val turboSettingsPreservedNote = "Seçili tüm ayarlar korundu"
    override val turboRemuxPromptTitle = "Kayıpsız Format Değişimi Denensin mi?"
    override val turboRemuxPromptBody = "Bu format cihazdaki MediaCodec donanım motoru tarafından doğrudan tanınmadı.\n\nÖnce FFmpeg ile saniyeler içinde %100 kayıpsız MP4 format değişimi (-c copy) denenip, başarılı olursa tekrar sormadan otomatik olarak hız göstergesi ekranına dönülerek kodlama yeniden başlatılsın mı?"
    override val turboRemuxPromptYes = "Evet, Dene"
    override val turboRemuxPromptNo = "Hayır"
    override val turboTryRemuxButton = "Kayıpsız Format Değişimi Dene"
    override val turboRemuxModeTitle = "Formatı Dönüştür → Turbo"
    override val turboRemuxStepStatus = "MediaCodec için kayıpsız MP4 formatına çevriliyor (-c copy)"
    override val turboTrimPreCutStatus = "Seçili kesit keyframe sınırından kayıpsız ayrılıyor..."
    override val turboAfterRemuxFailedTitle = "Donanım Hızlandırma Bu Dosyada Desteklenmiyor"
    override val turboAfterRemuxFailedBody = "Kayıpsız format değişimi denendi ancak bu dosyanın video veya ses akışı cihazdaki Android MediaCodec donanım motoruyla uyumlu değil.\n\nBu dosya için ya önce yeniden dönüştürme yapılması ya da doğrudan FFmpeg motorunun kullanılması gerekiyor."
    override val turboAfterRemuxFastHint = "Tavsiye: Hızlı ve sorunsuz sonuç için FFmpeg'i 'fast' (hızlı) preset ile doğrudan kullanabilirsiniz; FFmpeg tüm kodek ve formatları kararlı biçimde işler."
    override val turboStatusRestoringAudio = "Ses akışı senkronlanıyor..."
    override val turbo10BitNotPreservedTitle = "10-Bit Donanım Kodlama Korunamadı"
    override val turbo10BitNotPreservedBody = "Seçtiğiniz 10-bit H.265 ayarı bu cihazın MediaCodec donanım kodlayıcısı tarafından gerçek 10-bit olarak korunamadı; sessizce 8-bit'e düşürülmesi engellendi."
    override val turbo10BitNotPreservedHint = "Tavsiye: Gerçek 10-bit (yuv420p10le) renk derinliğini eksiksiz korumak için FFmpeg yazılım motoruyla devam edebilirsiniz."
    override val turboAudioLostBody = "MediaCodec donanım motoru bu videonun ses akışını koruyamadı; sessiz çıktı kaydedilmesi engellendi."
    override val turboDiagAudioIncompatible: (String) -> String = { codec -> "Tespit: Ses akışı ($codec) Media3 / MediaCodec tarafından desteklenmiyor. Görüntü akışı uyumlu." }
    override val turboDiagVideoIncompatible: (String) -> String = { codec -> "Tespit: Görüntü akışı ($codec) Media3 / MediaCodec donanım motoruyla uyumlu değil." }
    override val turboDiagVideoAndAudioIncompatible: (String, String) -> String = { v, a -> "Tespit: Hem görüntü ($v) hem ses ($a) akışı Media3 / MediaCodec tarafından desteklenmiyor." }
    override val turboDiagContainerOnly: (String) -> String = { c -> "Tespit: $c kapsayıcı biçimi Media3 için kayıpsız MP4 kutusuna alınmalı. Görüntü ve ses uyumlu." }
    override val turboAudioConvertPromptTitle = "Sadece Sesi Dönüştürüp Tekrar Denensin mi?"
    override val turboAudioConvertPromptBody: (Boolean) -> String = { afterRemux ->
        if (afterRemux) {
            "Kayıpsız format değişimi tek başına yetmedi; sorun büyük olasılıkla ses akışından kaynaklanıyor.\n\nGörüntüye hiç dokunmadan (-c:v copy) yalnızca sesi orijinal kaynağa uygun yüksek kalitede AAC'ye çevirip, bitince otomatik olarak hız göstergesi ekranına dönelim mi?"
        } else {
            "Görüntü akışı uyumlu ancak ses kodeği Media3 donanım motorunda desteklenmiyor.\n\nGörüntüye hiç dokunmadan (-c:v copy) yalnızca sesi orijinal kaynağa uygun yüksek kalitede AAC'ye çevirip, bitince otomatik olarak hız göstergesi ekranına dönelim mi?"
        }
    }
    override val turboAudioConvertBitrateLabel = "Ses Kalitesi (AAC)"
    override val turboAudioConvertSourceHint: (Int?, Boolean, Int) -> String = { src, isLossless, rec ->
        when {
            isLossless -> "Kaynak ses kayıpsız · Kaynak kalitesi: ${rec}k"
            src != null -> "Kaynak ses: ${src}k · Kaynağa uygun üst kalite: ${rec}k"
            else -> "Kaynak için önerilen üst kalite: ${rec}k"
        }
    }
    override val turboAudioConvertPromptYes = "Sesi Dönüştür & Dene"
    override val turboTryAudioConvertButton = "Sadece Sesi Dönüştür → Turbo"
    override val turboAudioConvertModeTitle = "Sesi Dönüştür → Turbo"
    override val turboAudioConvertStepStatus: (Int) -> String = { kbps -> "Görüntü %100 copy · Ses ${kbps}k AAC'ye çevriliyor" }
    override val turboVideoAudioPromptTitle = "Görüntü + Sesi Dönüştürmek Gerekiyor"
    override val turboVideoAudioPromptBody: (Boolean) -> String = { afterAudio ->
        if (afterAudio) {
            "Ses dönüştürüldü ancak bu dosyanın görüntü akışı da MediaCodec donanım motoruyla uyumlu değil.\n\nGörüntüyü + Sesi Dönüştür ekranına geçip uyumlu hâle getirelim mi? Kodlama tamamlandığında hiçbir şey sormadan otomatik olarak hız göstergesi ekranına dönüp asıl işleminiz denenecek."
        } else {
            "Bu dosyanın görüntü akışı cihazdaki Media3 / MediaCodec donanım motoruyla uyumlu değil.\n\nÖnce Görüntüyü + Sesi Dönüştür ekranında uyumlu hâle getirelim mi? Kodlama tamamlandığında otomatik olarak hız göstergesi ekranına dönüp asıl işleminiz denenecek."
        }
    }
    override val turboVideoAudioPromptYes = "Görüntü + Sesi Dönüştür"
    override val turboTryVideoAudioButton = "Görüntüyü + Sesi Dönüştür → Turbo"
    override val turboVideoAudioPrepBannerTitle = "Turbo Ön Hazırlık · Otomatik Devam"
    override val turboVideoAudioPrepBannerBody: (String) -> String = { target ->
        "Bu dönüştürme bittiğinde otomatik olarak Turbo (MediaCodec) hız göstergesine dönülecek ve «$target» işlemi bu uyumlu dosya üzerinde çalıştırılacak."
    }
    override val turboVideoAudioPrepModeTitle = "Görüntü + Ses Hazırla → Turbo"
    override val turboVideoOnlyPromptTitle = "Sadece Görüntüyü Dönüştürmek Yeterli"
    override val turboVideoOnlyPromptBody: (Boolean) -> String = { hasAudio ->
        if (hasAudio) {
            "Bu dosyanın ses akışı zaten Media3 ile uyumlu; sesi boş yere yeniden kodlamaya gerek yok.\n\nSadece Görüntüyü Dönüştür ekranına geçip sesi %100 kayıpsız kopyalayarak (-c:a copy · senkron korumalı) yalnızca görüntüyü uyumlu hâle getirelim mi? Bitince otomatik olarak hız göstergesi ekranına dönüp asıl işleminiz denenecek."
        } else {
            "Bu dosyanın görüntü akışı cihazdaki Media3 / MediaCodec donanım motoruyla uyumlu değil.\n\nSadece Görüntüyü Dönüştür ekranında görüntüyü uyumlu hâle getirelim mi? Kodlama bitince otomatik olarak hız göstergesi ekranına dönüp asıl işleminiz denenecek."
        }
    }
    override val turboVideoOnlyPromptYes = "Sadece Görüntüyü Dönüştür"
    override val turboTryVideoOnlyButton = "Sadece Görüntüyü Dönüştür → Turbo"
    override val turboVideoOnlyPrepModeTitle = "Görüntü Hazırla → Turbo"
    override val turboDiagVideoOnlyIncompatible: (String, String?) -> String = { v, a ->
        if (!a.isNullOrBlank()) {
            "Tespit: Görüntü akışı ($v) uyumsuz, ancak ses ($a) uyumlu. Sesi yeniden kodlamadan yalnızca görüntü dönüştürülebilir."
        } else {
            "Tespit: Görüntü akışı ($v) Media3 / MediaCodec donanım motoruyla uyumlu değil."
        }
    }
    override val turboAfterVideoAudioFailedTitle = "Donanım Motoru Bu Dosyada Başarısız Oldu"
    override val turboAfterVideoAudioFailedBody = "Görüntü ve ses uyumlu biçime dönüştürüldü ancak cihazdaki MediaCodec donanım kodlayıcısı yine de işlemi tamamlayamadı.\n\nDoğrudan FFmpeg yazılım motoruyla sorunsuz devam edebilirsiniz."

    override val subtitleTrackPrefix = "Altyazı"
    override val preserveSubtitlesTitle = "Altyazıları Koru"
    override val preserveSubtitlesSubMkv = "Gömülü altyazılar (ve varsa ASS fontları) kayıpsız kopyalanır."
    override val preserveSubtitlesSubMp4 = "Metin altyazılar (SRT/ASS/VTT) MP4 uyumlu mov_text olarak korunur."
    override val preserveSubtitlesBitmapSkippedNote = "Not: PGS / VobSub gibi görsel altyazılar MP4/WebM kutusuna sığmaz; yalnızca metin altyazılar korunur."
    override val preserveSubtitlesBitmapOnlyMkvNote = "Not: Bu videoda yalnızca görsel (PGS/VobSub) altyazı var; bunları korumak için MKV çıktısı gerekir."
    override val preserveSubtitlesUnsupportedContainerNote: (String) -> String = { ext ->
        "Not: .$ext kapsayıcısı gömülü softsub desteklemez; altyazılar dahil edilmez."
    }
    override val preserveSubtitlesTrimSyncNote = "Kesilen aralıktaki altyazı zamanları da otomatik kırpılıp videoya senkronize edilir."
    override val preserveSubtitlesTrimKeepsMkvNote = "ASS/PGS altyazıları eksiksiz korumak için çıktı .mkv olarak kaydedilecek."

    override val remuxFormatTitle = "Hedef Format (Kapsayıcı)"
    override val remuxFormatSub: (String) -> String = { ext -> "Popülerliğe göre sıralı · Aktif: .${ext.uppercase()} (-c copy)" }
    override val remuxRecommendedTag = "Önerilen"
    override val remuxCompatWebmNote = "Not: WebM kutusu VP8/VP9/AV1 video ve Opus/Vorbis ses için tasarlanmıştır. H.264/HEVC/AAC akışları kayıpsız remuxta hata verebilir."
    override val remuxCompatFlvNote = "Not: FLV kutusu yalnızca H.264 video ve AAC/MP3 ses destekler (HEVC/AV1/Opus desteklemez)."
    override val remuxCompat3gpNote = "Not: 3GP kutusu H.264/MPEG-4 video ve AAC/AMR ses için uygundur."
    override val remuxCompatIsoAudioNote: (String, String) -> String = { audioCodec, container ->
        "Not: $audioCodec ses kodeği $container kutusunda sınırlı uyumluluğa sahip olabilir; sorun yaşarsanız MKV seçin veya Sadece Sesi Dönüştür kullanın."
    }
    override val remuxCardDynamicSub: (String, Boolean) -> String = { ext, keepSubs ->
        val subPart = if (keepSubs) "ve uyumlu gömülü altyazılar korunur." else "ve uyumsuz altyazı/veri izleri elenir (-sn -dn)."
        "Görüntü ve sese dokunmadan (-c copy) .${ext.uppercase()} kabı oluşturulur $subPart"
    }
    override val bannerRemuxFormat: (String) -> String = { ext -> "Kayıpsız .${ext.uppercase()} format değişimi (-c copy)" }
    override val stepRemuxFormat: (String) -> String = { ext -> ".${ext.uppercase()} formatına çevriliyor (-c copy)" }

    override val subSourceCardTitle = "Altyazı Kaynağı"
    override val subPickExternalButton = "Dosya Seç (.srt / .ass / .vtt)"
    override val subGeneratedListTitle = "Oluşturulan Altyazılar"
    override val subLoadEmbeddedButton: (String) -> String = { label -> "Videodan Al ($label)" }
    override val subAddManualCueButton = "Satır Ekle"
    override val subStartLineButton = "Satır Başlat"
    override val subFinishLineButton = "Satır Bitir"
    override val subRecordingLineHint = "Süre işliyor · Bitirmek için tekrar basın"
    override val subEmptyCueRibbonLabel = "(Metin yazın...)"
    override val subInlineEditorTextPlaceholder = "Altyazı metnini buraya yazın..."
    override val subLoadingTrack = "Altyazı yükleniyor..."
    override val subLoadedSummary: (String, Int) -> String = { name, count -> "$name · $count satır" }
    override val subEmptyHint = "Harici bir .srt / .ass / .vtt dosyası seçin, videodaki gömülü altyazıyı yükleyin veya aşağıdaki 'Satır Başlat' ile yazmaya başlayın."
    override val subPreviewFallbackBadge = "FFmpeg Önizleme"
    override val subPreviewLiveBadge = "Media3 Canlı Önizleme"
    override val subPreviewFfmpegBadge = "FFmpeg Canlı Önizleme"
    override val trimPlaySnippetStartCd = "Başlangıçtan itibaren 2 saniye oynat"
    override val trimPlaySnippetEndCd = "Bitişten önceki 2 saniyeyi oynat"
    override val trimStopSnippetCd = "2 saniyelik önizlemeyi durdur"
    override val subPlayPauseCd = "Oynat / Duraklat"
    override val tapVideoToPlayPauseHint = "Oynatmak ve duraklatmak için önizleme ekranına dokunun"
    override val tapTrimPreviewsToPlayPauseHint = "Oynatmak ve duraklatmak için önizleme ekranlarına dokunun"
    override val subAutoAddedBadge = "Otomatik Eklendi"
    override val subCurrentTimeLabel = "Anlık Süre"
    override val subTotalDurationLabel = "Toplam Süre"
    override val subRibbonTitle = "Sonsuz Altyazı Şeridi"
    override val subRibbonHint = "Sağa/sola kaydır · Düzenlemek için altyazıya dokun"
    override val subRibbonEmptyCueHint = "Bu noktada altyazı yok — sağa/sola kaydırın veya yeni satır ekleyin"
    override val subInlineEditorTitle: (Int) -> String = { idx -> "Altyazı #$idx Düzenle" }
    override val subInlineEditorTextLabel = "Altyazı Metni (Videoda anlık güncellenir)"
    override val subInlineEditorStartLabel = "Başlangıç"
    override val subInlineEditorEndLabel = "Bitiş"
    override val subCompactStartShort = "Baş"
    override val subCompactEndShort = "Bit"
    override val subInlineEditorDelete = "Satırı Sil"
    override val subInlineEditorDone = "Tamam"
    override val subBulkEditButton = "Toplu Düzenle"
    override val subBulkEditTitle = "Toplu Altyazı Düzenle"
    override val subBulkEditSubtitle = "Yalnızca metinleri düzenleyin · Süreler kilitli ve korunur"
    override val subBulkEditCountBadge: (Int) -> String = { n -> "$n satır" }
    override val subEmbedModeTitle = "Gömme Yöntemi"
    override val subSoftsubTitle = "Softsub (Kayıpsız)"
    override val subSoftsubSub = "Görüntü %100 copy · Saniyeler sürer · Oynatıcıda açılıp kapatılabilir"
    override val subHardsubTitle = "Hardsub (Videoya Yak)"
    override val subHardsubSub = "Kalıcı işlenir · CRF 16 çok az kayıp, büyük boyut · Her yerde açılır"
    override val subHardsubUnavailableNote = "Not: Bu FFmpeg derlemesinde libass filtresi bulunamadı; Softsub kullanabilir veya işlem ekranından 'Acelem Var' (MediaCodec) ile Hardsub yakabilirsiniz."
    override val subSoftsubContainerLabel = "Softsub Çıktı Formatı"
    override val subFontSectionTitle = "Yazı Tipi & Boyut (Tam UTF-8)"
    override val subFontSectionSub = "Türkçe dahil tüm UTF-8 karakterleri sorunsuz destekleyen seçkin fontlar"
    override val subFontSizeLabel = "Altyazı Boyutu"
    override val subSizeSmall = "Küçük"
    override val subSizeMedium = "Orta"
    override val subSizeLarge = "Büyük"
    override val subSizeXLarge = "Çok Büyük"
    override val subFontRobotoTag = "Net · Evrensel"
    override val subFontMontserratTag = "Modern · Sinema"
    override val subFontPtSerifTag = "Klasik · Serif"
    override val subFontPoppinsTag = "Geometrik · Hint"
    override val subFontBarlowCondTag = "Dar · Film"
    override val subFontUbuntuTag = "Sıcak · Kiril"
    override val subFontPlexArabicTag = "Arapça · RTL"
    override val subFontKanitTag = "Modern · Tay"
    override val subFontPlexMonoTag = "Teknik · Mono"
    override val subFontMoreToggle = "Daha fazla font"
    override val subFontLessToggle = "Daha az"
    override val errNoSubtitlesLoaded = "Önce bir altyazı dosyası seçin, videodan altyazı alın veya en az bir satır ekleyin."
    override val errSubtitleLoadFailed: (String) -> String = { msg -> "Altyazı okunamadı: $msg" }
    override val stepSubSoftsub: (String) -> String = { ext -> "Altyazı kayıpsız gömülüyor (Softsub · .${ext.lowercase()})" }
    override val stepSubHardsub: (String, String, Int) -> String = { codec, bit, crf -> "Altyazı videoya yakılıyor (${codec}${bit} CRF $crf)" }
    override val bannerSubSoftsub: (String, Int) -> String = { ext, count -> "Softsub (.${ext.uppercase()}) · $count satır · %100 copy" }
    override val bannerSubHardsub: (String, Int, String, Int) -> String = { codec, crf, font, count -> "Hardsub · $codec CRF $crf · $font · $count satır" }
    override val crashReportDialogTitle = "Son Çökme Raporu"
    override val crashReportDialogSub = "Önceki oturumda beklenmeyen bir kapanma algılandı. Hata detayını kopyalayıp paylaşabilirsiniz."
    override val actionCopyCrashReport = "Raporu Kopyala"
    override val aiSubCardTitle = "Otomatik Altyazı"
    override val aiSubCardSubtitle = "Silero VAD · Smart-Turn v3.2 · 3 Uzman ASR · Hy-MT3-1.8B"
    override val aiSubStackBadgeTitle = "Silero VAD · Smart-Turn v3.2 · Uzman ASR · Hy-MT3-1.8B"
    override val aiSubStackBadgeSub = "TR: Balbal-v2-Manas · EN/EU: Parakeet Ultra INT8 · Asya: Qwen3-ASR 0.6B INT8 · Çeviri: Hy-MT3-1.8B INT8"
    override val aiSubWorkflowTitle = "Çevrimdışı İş Akışı & İndirilen Modeller"
    override val aiSubWorkflowStep1Title = "Ses Ayrıştırma & Konuşma Sınırları"
    override val aiSubWorkflowStep1Body = "Silero VAD (silero_vad.onnx) konuşma bölgelerini yakalar; Pipecat Smart-Turn v3.2 INT8 (smart-turn-v3.2-cpu.onnx) cümle ortası duraksamaları birleştirip biten cümleleri net böler."
    override val aiSubWorkflowStep2Title = "Girdi Diline Göre Uzman Ses Çözümleme"
    override val aiSubWorkflowStep3Title = "Bağlamsal Çeviri (102 Dil)"
    override val aiSubWorkflowStep3Body = "Tencent Hy-MT3-1.8B INT8 (Hy-MT3-1.8B_int8.litertlm · LiteRT-LM GPU OpenCL) çok satırlı bağlam gruplarıyla resmi ayırıcı şablonunda hızlı ve tutarlı çevirir."
    override val aiSubWorkflowStep3Off = "Çevirisiz mod seçili — Hy-MT3-1.8B çalıştırılmaz, çözülen metin doğrudan stüdyoya aktarılır."
    override val aiSubWorkflowFlowLine = "16 kHz Ses → Silero VAD + Smart-Turn v3.2 → Uzman ASR → Hy-MT3-1.8B → Stüdyo"
    override val aiSubAutoAsrLabel = "Oto ASR"
    override val aiSubSourceLangLabel = "Girdi Dili"
    override val aiSubLangAuto = "Otomatik"
    override val aiSubLangEn = "İngilizce"
    override val aiSubLangTr = "Türkçe"
    override val aiSubLangOther = "Diğer ▾"
    override val aiSubTargetLabel = "Çıktı Dili"
    override val aiSubTargetAutoSwap = "Otomatik"
    override val aiSubTargetToTr = "Türkçe"
    override val aiSubTargetToEn = "İngilizce"
    override val aiSubTargetOriginal = "Çeviri Yok"
    override val aiSubTargetOriginalChip = "Orijinal"
    override val aiSubTargetOther = "Diğer ▾"
    override val aiSubStyleLabel = "Çeviri Üslubu & Özel Yönerge (İsteğe Bağlı)"
    override val aiSubStyleNatural = "Varsayılan"
    override val aiSubStyleFormal = "Resmi"
    override val aiSubStyleStreetSlang = "Argo Açık"
    override val aiSubSystemPromptPlaceholder = "İsteğe bağlı · Boş bırakın (Hy-MT3 resmi şablonu otomatik kullanır)"
    override val aiSubSystemPromptAutoNote = "Varsayılan olarak boştur — Hy-MT3-1.8B çok satırlı bağlam ve resmi çeviri formatını otomatik uygular."
    override val aiSubSystemPromptShortWarning = "Kısa tutun: Özel yönerge yazacaksanız en fazla 1 kısa cümle girin; uzun metin çeviri kalitesini ve hızını düşürebilir."
    override val aiSubSystemPromptActiveWarnPill = "Özel yönergeyi kısa tutun (1 kısa cümle en yüksek Hy-MT3 kalitesini verir)."
    override val aiSubLangPickerSourceTitle = "Girdi Dili Seç (Parakeet Ultra & Qwen3-ASR)"
    override val aiSubLangPickerTargetTitle = "Çıktı Dili Seç (Hy-MT3-1.8B)"
    override val aiSubLangPickerSecondaryTitle = "İkinci Hızlı Dili Seç"
    override val aiSubEditSecondaryLangCd = "İkinci dili değiştir"
    override val aiSubDownloadNotifChannel = "Model İndirmeleri"
    override val aiSubDownloadNotifTitle = "Altyazı Modelleri İndiriliyor"
    override val aiSubDownloadNotifComplete = "Altyazı modelleri indirildi"
    override val aiSubLangPickerSearchPlaceholder = "Dil ara (ör. Almanca, Japonca, fr)..."
    override val aiSubLangPickerEmpty = "Eşleşen dil bulunamadı."
    override val aiSubModelsReadyBadge = "Modeller hazır"
    override val aiSubModelsMissingBadge: (String) -> String = { sz -> "İndirme gerekli ($sz)" }
    override val aiSubActionDownloadModels: (String) -> String = { sz -> "Tüm Modelleri İndir ($sz)" }
    override val aiSubActionPickDeviceModels = "Klasörden Bağla"
    override val aiSubActionPickDeviceFolder = "Klasörden Bağla"
    override val aiSubActionPickDeviceFiles = "Dosya Seç"
    override val aiSubPersistentStorageNote = "Modeller sıfır izinle uygulama klasörüne indirilir ve uygulama silindiğinde otomatik temizlenir."
    override val aiSubLinkSuccess: (Int, String) -> String = { count, names -> "$count model cihazdan bağlandı: $names" }
    override val aiSubLinkNoneMatched = "Seçilen dosyalardan uyumlu AI modeli bulunamadı."
    override val aiSubActionDeleteModels = "Modelleri Sil"
    override val aiSubActionGenerate = "Otomatik Altyazı Oluştur"
    override val aiSubActionTranslateLoaded = "Yüklü Altyazıyı Çevir"
    override val subSaveSubtitleButton = "Altyazıyı Kaydet"
    override val aiSubLoadedSubtitleBanner: (String, Int) -> String = { name, count ->
        "Yüklü altyazı seçildi: $name ($count satır) · Doğrudan Hy-MT3 ile çevrilecek"
    }
    override val aiSubUseAudioInsteadButton = "Sesten Üret"
    override val aiSubUseLoadedSubtitleButton = "Yüklü Altyazıyı Çevir"
    override val aiSubDirectTranslateBannerLabel = "Yüklü Altyazı"
    override val aiSubSelectTargetHint = "Yüklü altyazıyı çevirmek için yukarıdan bir çıktı dili seçin."
    override val aiSubActionCancel = "Durdur"
    override val aiSubActionExportSrt = ".SRT Kaydet"
    override val aiSubActionExportAss = ".ASS Kaydet"
    override val aiSubDownloadingModel: (String, Int, Int) -> String = { name, i, n -> "İndiriliyor ($i/$n): $name" }
    override val aiSubDownloadingParallel: (Int, Int) -> String = { done, total -> "Modeller paralel indiriliyor ($done/$total tamamlandı)" }
    override val aiSubScreenTitle = "Otomatik Altyazı & Çeviri"
    override val aiSubStepBadge: (Int, Int, String) -> String = { step, total, tag -> "AŞAMA $step/$total · $tag" }
    override val aiSubStepTagAudio = "SES & VAD"
    override val aiSubStepTagAsr = "SES ÇÖZÜMLEME"
    override val aiSubStepTagTranslate = "HY-MT3 · ÇEVİRİ"
    override val aiSubTelemetryChunks: (Int, Int) -> String = { done, total -> "Parça $done/$total" }
    override val aiSubTelemetryLines: (Int, Int) -> String = { done, total -> "$done/$total satır" }
    override val aiSubTelemetryElapsed: (String) -> String = { clk -> "Geçen: $clk" }
    override val aiSubFeedTitleAsr = "Algılanan Konuşma Parçaları"
    override val aiSubFeedTitleTranslate = "Tamamlanan Çeviriler"
    override val aiSubFeedSubtitle = "Her tamamlanan grupta güncellenir · performansa yük bindirmez"
    override val aiSubFeedWaitingPlaceholder = "%1 ve %2'de takılırsa endişelenmeyin; çeviri modeli GPU belleğine yükleniyor, birazdan hızlanacaktır. Tamamlanan çeviriler burada kaydırılabilir kartlar halinde görünmeye başlayacak."
    override val aiSubFeedLatestBadge = "SON GRUP"
    override val aiSubFeedOriginalLabel: (String) -> String = { lang -> "ALGILANAN · $lang" }
    override val aiSubFeedTranslatedLabel: (String) -> String = { lang -> "ÇEVİRİ · $lang" }
    override val aiSubActionOpenStudio = "Altyazı Stüdyosuna Geç"
    override val aiSubStageExtractingAudio = "16 kHz ham ses çıkarılıyor..."
    override val aiSubStageVadScanning = "Silero VAD + Smart-Turn v3 ile konuşma sınırları tespit ediliyor..."
    override val aiSubStageLoadingAsr = "Konuşma tanıma motoru hazırlanıyor..."
    override val aiSubStageAsrProcessing: (Int, Int) -> String = { c, t -> "Konuşmalar çözülüyor ($c/$t)..." }
    override val aiSubStageLoadingGemma: (String) -> String = { m -> "$m GPU belleğine yükleniyor..." }
    override val aiSubStageGemmaFirstBatch: (String) -> String = { m -> "$m hazır · ilk çeviri grubu hazırlanıyor..." }
    override val aiSubStageGemmaProcessing: (Int, Int) -> String = { c, t -> "Hy-MT3 ile çevriliyor ($c/$t)..." }
    override val aiSubFeedGroupCountBadge: (Int) -> String = { n -> "$n grup" }
    override val aiSubStageDone: (Int) -> String = { n -> "Tamamlandı · $n altyazı satırı stüdyoya yüklendi" }
    override val aiSubExportSuccess: (String) -> String = { p -> "Kaydedildi: $p" }
    override val aiSubExportFailed: (String) -> String = { m -> "Dışa aktarılamadı: $m" }
    override val aiSubErrNativeEngineMissing = "LiteRT-LM AI motoru başlatılamadı."
    override val aiSubErrModelMissing: (String) -> String = { m -> "Model eksik: $m. Önce eksik modelleri indirin." }
    override val aiSubErrModelLoadFailed: (String) -> String = { m -> "$m belleğe yüklenemedi (dosyayı silip yeniden indirmeyi deneyin)." }
    override val aiSubErrAudioExtractFailed = "Videodan ses çıkarılamadı (ses kanalı boş veya bozuk olabilir)."
    override val aiSubErrNoSpeechFound = "Videoda çözülebilecek konuşma tespit edilemedi."
    override val aiSubErrWorkerBindFailed = "İzole :encoder AI işçisine bağlanılamadı."
    override val aiSubErrDownloadFailed: (String) -> String = { m -> "İndirme başarısız: $m" }
    override val aiSubNoAudioWarning = "Bu videoda ses akışı bulunmadığı için otomatik altyazı oluşturulamaz."
}

object EnglishStrings : AppStrings {
    override val language = AppLanguage.EN
    override val languageSelectorCd = "Change language"
    override val languageAutoSystem = "System Language (Auto)"
    override val historyTitle = "Recent Outputs"
    override val historyClear = "Clear"
    override val historyClearCd = "Clear history"
    override val historyEmpty = "No processed files yet. Select a video to get started."
    override val batteryOptDialogTitle = "Ignore Battery Optimizations"
    override val batteryOptDialogBody = "Disable battery optimization so FFmpeg can run CPU cores at full performance and avoid being throttled or stopped by the system during background encodings."
    override val batteryOptAllowButton = "Allow"
    override val batteryOptLaterButton = "Later"
    override val bgSetupDialogTitle = "Background & Performance"
    override val bgSetupDialogSubtitle = "Enable both settings so long encodings stay at full speed without freezing in the background."
    override val bgSetupDialogSubtitleSingle = "Disable battery optimization so long encodings and background downloads run uninterrupted."
    override fun bgSetupProgressBadge(approved: Int, total: Int) =
        if (approved >= total) "$approved/$total READY" else "$approved/$total APPROVED"
    override val bgSetupApprovedBadge = "Approved"
    override val bgSetupBatteryTitle = "Ignore Battery Optimization"
    override val bgSetupBatterySub = "Prevents Android from throttling CPU cores or stopping active encodes."
    override val bgSetupAppLaunchTitle = "App Launch (Background)"
    override val bgSetupAppLaunchSub = "Turn off automatic management and enable 'Run in background'."
    override val bgSetupAppLaunchSubXiaomi = "Enable Autostart so background processing is not stopped."
    override val bgSetupAppLaunchSubOppo = "Allow Auto-launch and background activity."
    override val bgSetupAppLaunchSubGeneric = "Allow automatic launch and background execution."
    override val bgSetupOpenSettingsButton = "Open Settings"
    override val bgSetupConfirmDoneButton = "Done"
    override val bgSetupAllReadyButton = "Done"
    override val creditsInfoCd = "Library & open-source credits"
    override val creditsDialogTitle = "Open-Source Credits"
    override val creditsDialogSubtitle = "This application stands on the shoulders of the following open-source libraries and their authors."
    override val creditsCoreSectionLabel = "Core Media Engine"
    override val creditsCoreCreators = "Creator: Fabrice Bellard · Lead & Team: Michael Niedermayer & FFmpeg Developers"
    override val creditsCoreEncoders = "Bundled encoders: x264 (VideoLAN), x265 (MulticoreWare), LAME MP3"
    override val creditsOriginalLibSectionLabel = "Original Android Library"
    override val creditsOriginalLibCreator = "Author: Taner Şener (ARTHENICA)"
    override val creditsNextLibSectionLabel = "Active Android Library"
    override val creditsForkSectionLabel = "Maintained Fork Used"
    override val creditsForkMaintainer = "Maintainer: Jokobee & ffmpegkit-maintained Contributors"
    override val creditsMedia3SectionLabel = "Hardware Acceleration Engine"
    override val creditsMedia3Author = "Author: Google / Android Open Source Project (Apache 2.0)"
    override val creditsAiEnginesSectionLabel = "Offline AI Speech & Translation"
    override val creditsAiEnginesAuthor =
        "Sherpa-ONNX (Apache 2.0) · ONNX Runtime (MIT) · Google LiteRT-LM (Apache 2.0)\n" +
            "Silero VAD (MIT) · Smart-Turn v3.2 (BSD-2) · Parakeet Ultra 0.6B (CC BY 4.0)\n" +
            "Qwen3-ASR 0.6B (Apache 2.0) · Tencent Hy-MT3-1.8B (Apache 2.0)"
    override val creditsAiEnginesExtraNote =
        "AI model weights are not bundled in the APK; they are downloaded optionally on-demand into private app storage."
    override val creditsBalbalSectionLabel = "Turkish Speech Recognition"
    override val creditsBalbalAuthor =
        "Speech recognition by balbal-v2-manas (Eray Yapağcı) · Powered by balbal (github.com/erayyap/balbal)"
    override val creditsBalbalExtraNote =
        "Code: Apache 2.0 · Weights: balbal Community License 1.1 (free for research, non-commercial use, and qualifying small businesses). The encoder was initialized from NVIDIA's stt_en_fastconformer_ctc_large (CC BY 4.0)."
    override val creditsScrollDownCd = "Scroll down"
    override val actionClose = "Close"

    override val actionBack = "Back"
    override val actionCancel = "Cancel"
    override val actionStart = "Start Processing"
    override val actionOpen = "Play / Open"
    override val actionPlayOutput = "Play"
    override val actionEditOutput = "Edit"
    override val actionShare = "Share"
    override val actionNewTask = "New Task"
    override val actionHome = "Home"
    override val actionBackToSettings = "Back to Settings"
    override val toastNoAppToOpenFile = "No app found to open this file."
    override val toastShareFailed = "Unable to start sharing."
    override val chooserPlayVideoWith = "Play video with"
    override val toastNoAppToPlayVideo = "No app found to play this video."

    override val analyzingMedia = "Analyzing media..."
    override val selectSourceMedia = "Select Source Media"
    override val pickGalleryVideo = "Gallery (Video)"
    override val pickFile = "Pick File"
    override val changeFile = "Cancel"
    override val changeFileCd = "Clear selected media"
    override val mediaAutoAddedBadge = "Auto-added"
    override val audioOnlyTag = "AUDIO"
    override val audioTrackPrefix = "Audio"
    override val noneLabel = "None"
    override val evenDimensionFixChip = "Even-Dimension Fix"

    override val noVideoBadge = "No video"
    override val noAudioBadge = "No audio"
    override val catTargetSize = "Target Size"
    override val catTrim = "Trim Video"
    override val catOther = "More Tools"

    override val modeCustomSizeTitle = "Custom Size"
    override val modeCustomSizeShortSub = "Enter MB"
    override val modeCustomSizeSub = "Custom MB target · 2-Pass ABR"
    override val modeDiscordSub = "< 20 MB · True 2-Pass ABR"
    override val modeWhatsappSub = "< 100 MB · True 2-Pass ABR"
    override val modeGmailSub = "< 25 MB · True 2-Pass ABR"
    override val modeTrimTitle = "Trim Video"
    override val modeTrimSub = "Smart keyframe scan\nLossless / Frame-accurate"
    override val modeTrimShortSub = "Keyframe · Exact"
    override val modeRemuxTitle = "Change Format"
    override val modeRemuxShortTitle = "Change Format"
    override val modeRemuxSub = "100% lossless MP4 container remux (-c copy)"
    override val modeExtractAudioTitle = "Extract Audio"
    override val modeExtractAudioSub = "Original (Lossless) / AAC / FLAC / MP3"
    override val modeAudioOnlyTitle = "Re-encode Audio Only"
    override val modeAudioOnlySub = "Video stream copy · Audio to AAC"
    override val modeVideoOnlyTitle = "Re-encode Video Only"
    override val modeVideoOnlySub = "CRF 16/20 · Audio stream copy"
    override val modeVideoAndAudioTitle = "Re-encode Video + Audio"
    override val modeVideoAndAudioSub = "CRF 16/20 · 8/10-bit · AAC"
    override val modeCustomCmdTitle = "Custom FFmpeg Command"
    override val modeCustomCmdSub = "Paste full CLI command (supports && chains)"
    override val modeEmbedSubtitlesTitle = "Smart Subtitles"
    override val modeEmbedSubtitlesSub = "Auto subtitles · Translate · Hardsub · Softsub"
    override val badgeLossless = "Lossless"
    override val badgeLossy = "Lossy"

    override val codecSectionTitle = "Video Codec & Bit Depth"
    override val codecSectionSub: (String, String) -> String = { codec, bitDepth -> "Source: $codec · $bitDepth · H.265 outputs automatically include -tag:v hvc1" }
    override val codecH264Badge = "Compatibility"
    override val codecH265Badge = "Quality"
    override val colorBitDepthLabel = "Color Bit Depth"
    override val bit8Compatible = "8-bit (Compatible)"
    override val bit8Default = "8-bit (Default)"
    override val bit10Preserve = "10-bit (Preserve)"
    override val nonNativeTenBitWarning: (String) -> String = { src -> "Warning: Source video is $src (not 10-bit). Encoding an 8-bit source as 10-bit adds no real color depth, slows down encoding, and may reduce device compatibility." }
    override val nativeTenBitSourceBanner: (String, Boolean) -> String = { src, tenBitSelected ->
        if (tenBitSelected) {
            "HDR source ($src): 10-bit (yuv420p10le) is active to preserve HDR and native color depth."
        } else {
            "HDR source ($src): Select 10-bit (Preserve) to preserve HDR."
        }
    }
    override val nativeTenBitSwitchToHevcHint: (String) -> String = { src ->
        "HDR source ($src): Switch to H.265 (HEVC) and use 10-bit to preserve HDR."
    }
    override val fpsResSectionTitle = "Frame Rate & Smart Scaling"
    override val fpsResSectionSub = "Smart aspect engine: Tall vertical (9:21–9:16), square/4:3/4:5, 16:10/16:9, Cinema (21:9/32:9) & anamorphic SAR auto-detected"
    override val recommend30Fps720pText: (Int) -> String = { vkbps -> "Video bitrate drops below 700k (${vkbps}k). 30 FPS and 720p are recommended for cleaner sharpness." }
    override val recommend30Fps720pAppliedText: (Int) -> String = { vkbps -> "Video bitrate dropped below 700k (${vkbps}k), so 30 FPS and 720p were pre-selected for cleaner sharpness." }
    override val recommendSmartTargetText: (Int, String) -> String = { vkbps, target -> "For cleaner sharpness at ${vkbps}k, $target is recommended." }
    override val recommendSmartTargetAppliedText: (Int, String) -> String = { vkbps, target -> "Auto-selected $target for cleaner sharpness at ${vkbps}k." }
    override val recommendLowerResFpsText: (Int, String) -> String = { vkbps, rec -> "Video bitrate is low for this resolution/FPS (${vkbps}k). $rec is recommended for cleaner sharpness." }
    override val turboH264LimitDialogTitle = "H.264 Hardware Limit Warning"
    override val warn4kH264HwLimitText: (String, Int) -> String = { resLabel, vkbps -> "$resLabel resolution H.264 at ${vkbps}k hits the MediaCodec hardware floor, which may cause the file size to exceed your target and reduce visual sharpness. To stay within target size and keep clarity, try a safe lower resolution first or switch to H.265 (all other settings stay unchanged)." }
    override val warn4kH264HwLimitH265OnlyText: (String, Int) -> String = { resLabel, vkbps -> "$resLabel resolution H.264 at ${vkbps}k hits the MediaCodec hardware floor, which may cause the file size to exceed your target and reduce visual sharpness; even lower resolutions cannot prevent size overflow. To stay within target size and keep clarity, Turbo with H.265 is recommended (all other settings stay unchanged)." }
    override val switchToH265Action = "Turbo with H.265"
    override val switchToResAction: (String) -> String = { resLabel -> "Turbo at $resLabel resolution" }
    override val turboH264ProceedAnywayAction = "Go Turbo Anyway"
    override val turboH264BackAction = "Go Back"
    override val fpsOriginalLabel = "Original FPS"
    override val fpsKeepSub = "Keep"
    override val targetResolutionLabel = "Target Resolution"
    override val resOriginalLabel = "Original"
    override val activeFilterPrefix = "Active Filter:"
    override val presetSectionTitle = "Encoding Speed (Preset)"
    override val presetCrfSub: (String) -> String = { rec -> "Recommended: $rec · In CRF encoding, slower presets produce smaller files while keeping the exact same visual quality." }
    override val presetTargetSizeSub: (String) -> String = { rec -> "Recommended: $rec" }
    override val presetTargetSizeHighlight = "Slower presets improve visual quality; because they compress more efficiently into smaller sizes, they deliver higher compression quality at your target MB."
    override val presetVerySlowNote = "Note: The real-world quality/efficiency difference between slow and veryslow is only ~2–4%, while encoding takes roughly 2–3× longer."
    override val presetFastTargetSizeNote = "Note: In 2-pass target-size mode, Pass 1 already runs fast analysis; fast mainly speeds up Pass 2, finishing roughly 35–50% faster overall than slow (with slightly lower compression efficiency)."
    override val presetFastCrfNote = "Note: In single-pass CRF mode, fast finishes roughly 45–65% faster than slow (output file size may be slightly larger at the same quality)."
    override val audioBitrateTitle = "Audio Bitrate (AAC · Lossy)"
    override val audioBitrateExtractTitle: (String) -> String = { fmt -> "Output Audio Bitrate ($fmt)" }
    override val audioBitrateSub: (Int) -> String = { kbps -> "Supports 32k – 768k (including 320k/384k+ for 5.1 surround) · Active: ${kbps}k" }
    override val audioBitrateMp3Sub: (Int) -> String = { kbps -> "Supports 32k – 320k for MP3 · Active: ${kbps}k" }
    override val audioBitrateSourceCapSub: (Int, Int) -> String = { src, kbps -> "Source audio: ${src}k · Quick presets capped to source quality · Active: ${kbps}k" }
    override val audioSourceQualityBanner: (String?, Int?, Boolean, Int?) -> String = { codec, kbps, isLossless, channels ->
        val parts = buildList {
            codec?.takeIf { it.isNotBlank() }?.let { add(it.uppercase()) }
            when {
                isLossless && kbps != null && kbps > 0 -> add("Lossless (${kbps}k)")
                isLossless -> add("Lossless")
                kbps != null && kbps > 0 -> add("${kbps}k")
            }
            when {
                channels != null && channels >= 8 -> add("7.1")
                channels != null && channels >= 6 -> add("5.1")
            }
        }
        val detail = parts.joinToString(" · ").ifBlank { "Unknown" }
        "Source audio quality: $detail"
    }
    override val audioBitrateUpscaleWarning: (Int, String, Int) -> String = { src, codec, req -> "Warning: Source audio is ${src}k ($codec). Entering a higher bitrate (${req}k) does not improve audio quality and only inflates file size." }
    override val customBitrateLabel = "Custom Bitrate (32–768 kbps)"
    override val customBitrateMp3Label = "Custom Bitrate (32–320 kbps)"
    override val cancelConfirmTitle = "Cancel Processing?"
    override val cancelConfirmBody = "The current operation will be stopped and progress so far will be discarded. Are you sure?"
    override val cancelConfirmYes = "Yes, Cancel"
    override val cancelConfirmKeepRunning = "Keep Running"
    override val errUnsupportedMediaFile = "This file does not contain a valid video or audio track."
    override val errStartExceedsDuration: (String) -> String = { dur -> "Start time must be less than video duration ($dur)." }
    override val errEncodingInProgress = "An operation is already running. Finish or cancel it before selecting another file."
    override val outputFileNameHeader = "OUTPUT FILENAME"
    override val ffmpegCommandPreview = "FFmpeg Command Preview"
    override val actionHide = "Hide"
    override val actionShow = "Show"
    override val actionCopyCode = "Copy Code"
    override val actionCustomizeCode = "Customize"

    override val twoPassTitle = "True 2-Pass Target Size Calculation"
    override val twoPassSub = "Applies a 4% muxing overhead margin (MB × 8000 × 0.96) to prevent container overflow"
    override val targetMbInputLabel = "Target Size (MB) · e.g. 1, 10, 25"
    override val manualDurationLabel = "Duration unavailable · Enter in seconds"
    override val secondsUnitShort = "s"
    override val twoPassSummaryLine: (String, String, String, Int, Int, String) -> String = { mb, codec, bit, vkbps, abps, preset ->
        "Target: < $mb MB  |  ${codec}${bit} ${vkbps}k  |  Audio: ${abps}k  |  $preset"
    }
    override val lowBitrateWarning = "Note: Video bitrate is very low for this target/audio budget; output may slightly exceed the target size."

    override val previewStartTag = "START"
    override val previewEndTag = "END"
    override val previewFrameCd: (String, String) -> String = { tag, time -> "$tag frame ($time)" }
    override val previewFrameFallbackCd: (String) -> String = { tag -> "$tag frame" }
    override val playVideoButton = "Play Video"
    override val trimStartLabel = "Start"
    override val trimEndLabel = "End"
    override val trimStartPlaceholder = "00:00 / sec (e.g. 15)"
    override val trimStartSummaryDefault = "00:00"
    override val trimEndPlaceholder = "End"
    override val trimEndExceedsDurationWarning: (String) -> String = { dur -> "End time exceeds video duration ($dur)!" }
    override val trimEndOutOfBoundsBadge = "OUT OF RANGE"
    override val trimStrategyLosslessTitle = "Lossless Cut"
    override val trimStrategyLosslessSub = "Keyframes · Original size"
    override val trimStrategyPreciseTitle = "Exact Cut"
    override val trimStrategyPreciseSub = "Frame-accurate · CRF encode"
    override val trimLosslessInfo = "Cuts losslessly on keyframe boundaries without re-encoding; video stays 100% original and file size scales proportionally with the trimmed duration."
    override val trimPreciseInfo = "Re-encodes the video at your exact timestamps, which may noticeably increase file size. Encoded at CRF 16 (CRF 20 for HEVC) for virtually indistinguishable visual quality."
    override val scanningKeyframes = "Scanning keyframes..."
    override val showKeyframesButton = "Show Keyframe Points"
    override val startKeyframesLabel = "Start Keyframes"
    override val endKeyframesLabel = "End Keyframes"
    override val noNearbyKeyframes = "No nearby keyframes found"
    override val selectedKeyframeCd = "Selected keyframe"
    override val trimModeTitle = "Trim Mode"
    override val trimModeSub = "Lossless cuts use -noaccurate_seek + -avoid_negative_ts make_zero"
    override val trimModeDisabledCd = "Unavailable in Exact Cut mode"
    override val trimSubFullLosslessTitle = "Fully Lossless"
    override val trimSubFullLosslessSub = "Video + Audio stream copy (-noaccurate_seek)"
    override val trimSubVideoLosslessAudioAacTitle = "Lossless Video + Convert Audio to AAC"
    override val trimSubVideoLosslessAudioAacSub = "Compatible trim for 5.1 / DTS / EAC3 audio"
    override val trimSubCrfAudioCopyTitle = "Re-encode Video (CRF) + Lossless Audio"
    override val trimSubCrfAudioCopySub = "Frame-accurate cut · 100% lossless audio copy"
    override val trimSubCrfAudioAacTitle = "Re-encode Video + Audio (CRF + AAC)"
    override val trimSubCrfAudioAacSub = "Frame-accurate cut · Full re-encode"

    override val remuxCardTitle = "100% Lossless MP4 Remux"
    override val remuxCardSub = "Rewraps streams into an MP4 container without re-encoding (-c copy), moves the moov atom to the front (+faststart), and strips incompatible subtitle/data tracks (-sn -dn)."
    override val remuxCardHighlight = "Completes in seconds · Zero quality loss"
    override val audioOnlyCardTitle = "100% Lossless Video Stream Copy"
    override val audioOnlyCardSub: (String) -> String = { codec -> "Only the audio track ($codec) is transcoded to AAC at the selected bitrate (-c:v copy)." }
    override val audioOnlyCardBody = "Ideal for making Opus, DTS, AC3, or EAC3 videos fully compatible with mobile players, WhatsApp, and standard MP4 playback."
    override val videoOnlyAudioTitle = "Audio Stream"
    override val videoOnlyAudioCopySub: (String) -> String = { codec -> "Source audio ($codec) is copied losslessly without re-encoding (-c:a copy)." }
    override val videoOnlyNoAudioSub = "No audio track in source video (-an)."
    override val videoOnlyCrfBody = "Applies CRF 16 for H.264 or equivalent archival-grade CRF 20 for H.265."
    override val audioExtractTitle = "Audio Extraction Format"
    override val audioExtractSub = "If the source audio is already AAC or MP3, it is stream-copied losslessly without re-encoding"
    override val audioExtractOriginalOption: (String, String) -> String = { codec, ext -> "Original ($codec → .$ext)" }
    override val audioExtractOriginalLabel = "Original Codec"
    override val customCmdTitle = "Custom FFmpeg Command (Paste & Run)"
    override val customCmdSub = "Paste any FFmpeg or FFprobe snippet straight from tutorials or external tools without manual editing."
    override val customCmdAiTip = "ffmpeg & ffprobe commands, 2-pass chains, multi-line (\\ or ^), Markdown ``` blocks, Windows NUL, and any placeholder filename (input.mp4, video.mkv, etc.) are auto-adapted to your selected file."
    override val customCmdPasteButton = "Paste from Clipboard"
    override val customCmdClearButton = "Clear"
    override val customCmdShortcutsLabel = "Quick templates (tap to insert):"
    override val customCmdQuickRemuxChip = "Quick Remux"
    override val customCmdQuickTwoPassChip = "2-Pass (20MB)"
    override val customCmdQuickGifChip = "Palette GIF"
    override val customCmdQuickMuteChip = "Remove Audio"
    override val customCmdDefaultOutput = "output.mp4"
    override val customCmdInputLabel = "Paste FFmpeg / FFprobe Code Here"
    override val customCmdPlaceholder = "e.g., any single/multi-step ffmpeg or ffprobe snippet copied from an AI..."
    override val customCmdStepsDetected: (Int) -> String = { count ->
        if (count > 1) "$count-step command chain detected" else "1 command ready"
    }
    override val customCmdBadgeInputAutoBound = "Selected file auto-linked"
    override val customCmdBadgeTwoPassReady = "2-Pass log & null path ready"
    override val customCmdBadgeMarkdownCleaned = "Markdown / prose cleaned"
    override val customCmdBadgeWindowsNullFixed = "NUL → /dev/null"
    override val customCmdBadgeOutputAutoAdded = "Output filename auto-added"
    override val customCmdBadgeSyntaxFixed = "Syntax / spacing auto-fixed"
    override val customCmdBadgeAndroidCodecAdapted = "Adapted to Android codec"
    override val customCmdBadgeFfprobeDetected = "FFprobe analysis"
    override val customCmdProbeOutputPlaceholder = "Analysis output (shown on screen)"
    override val customCmdNoValidCommandWarning = "No runnable FFmpeg / FFprobe command found in this text."

    override val passBadge: (Int, Int) -> String = { p, t -> "PASS $p/$t" }
    override val processingBadge = "PROCESSING"
    override val formatPercent: (Int) -> String = { pct -> "$pct%" }
    override val cpuBoostWithFreq: (String, Int) -> String = { ghz, cores -> "Prime ($ghz) priority · $cores cores full power" }
    override val cpuBoostGeneric: (Int) -> String = { cores -> "Prime core priority · $cores cores full power" }
    override val cpuLiveActiveWithFreq: (Int, Int, String) -> String = { active, total, ghz -> "$active/$total cores active ($ghz)" }
    override val cpuLiveActiveGeneric: (Int, Int) -> String = { active, total -> "$active/$total cores active" }
    override val cpuLiveRestricted: (Int, Int, String, Boolean) -> String = { active, total, mask, thermal ->
        if (thermal) "$active/$total cores [$mask · restricted · thermal]" else "$active/$total cores [$mask · restricted]"
    }
    override val cpuLiveThrottledWithFreq: (Int, Int, String, String) -> String = { active, total, curGhz, hwGhz ->
        "$active/$total cores · throttled ($curGhz/$hwGhz)"
    }
    override val cpuLiveThermalThrottled: (Int, Int) -> String = { active, total -> "$active/$total cores · thermal throttle" }
    override val wakeLockActiveSuffix = "Wake lock active."
    override val enableMagicCapsuleButton = "Enable Live Updates"
    override val successCd = "Success"
    override val successTitle = "Processing Complete"
    override val successMediaStoreNote = "MediaStore updated immediately for Gallery and Recent Files."
    override val successCommandOutputTitle = "Command Output"
    override val successCustomCmdOutputReady = "Command output ready (copy directly from screen)."
    override val actionCopyOutput = "Copy Output"
    override val actionCopyRawError = "Copy Raw Error"
    override val actionCopied = "Copied"
    override val rawErrorBoxTitle = "Raw Error Text"
    override val aiErrorCopyGuidance = "Copy this raw diagnostic report to troubleshoot or adapt the command for Android FFmpegKit."
    override val smallerPercentBadge: (Int) -> String = { pct -> "$pct% smaller" }
    override val failedCancelledTitle = "Task Cancelled"
    override val failedErrorTitle = "Encoding Failed"
    override val logConsoleHeader = "Status & Error Log"
    override val logConsoleEmpty = "Startup status, pass transitions, and any errors will appear here."
    override val activePerfStampTitle = "Active Engine Seal"

    override val errAnalyzeFailed: (String) -> String = { detail -> "Failed to analyze file: $detail" }
    override val errSelectMediaFirst = "Select a video or media file above first."
    override val errNoVideoTrack = "No video stream found in this file. Use Extract Audio or Custom Command."
    override val errNoAudioTrack = "No audio track found in this file."
    override val errEnterTrimTimeFirst = "Enter a start or end timestamp first."
    override val errInvalidStartTime = "Invalid start timestamp (e.g., 00:01:00 or 01:30)."
    override val errInvalidEndTime = "Invalid end timestamp (e.g., 00:02:32 or 02:32)."
    override val errEndBeforeStart = "Error: End time must be greater than start time."
    override val errKeyframeRequiresVideo = "No video stream in this file; keyframe scanning requires video."
    override val errKeyframeScanFailed: (String) -> String = { msg -> "Keyframe scan failed: $msg" }
    override val errInvalidTargetMb = "Enter a valid target size in MB (e.g., 1, 8, 25)."
    override val errEnterManualDuration = "Could not detect video duration. Please enter duration in seconds."
    override val errNoTrimRangeEntered = "Please enter a start or end time."
    override val errInvalidTimeFormat = "Invalid timestamp format (e.g., 01:30 or 00:01:30)."
    override val errEnterCustomCommand = "Enter an FFmpeg or FFprobe command to run."

    override val notifChannelName = "Media Processing"
    override val notifChannelDesc = "FFmpeg transcoding and trimming progress notification"
    override val notifPreparing = "Preparing..."
    override val logTagStarted = "[Started]"
    override val logTagActive = "[Active]"
    override val logTagStep: (Int, Int) -> String = { p, t -> "[Step $p/$t]" }
    override val logTagError = "[Error]"
    override val logTagCompleted = "[Completed]"
    override val processingSavingToStorageStatus = "Saving to gallery…"
    override val processingFinalizingInfoTitle = "Don't worry, it's not stuck"
    override val processingFinalizingMuxBody = "Finalizing the last frames and writing the faststart playback index. This will finish in a few seconds."
    override val processingFinalizingPass1Body = "Pass 1 analysis complete, preparing Pass 2."
    override val processingFinalizingSavingBody = "Encoding finished — copying the output file to your gallery, almost done."
    override val errFfmpegExitCode: (Int) -> String = { code -> "FFmpeg exited with an error (code: $code)." }
    override val errOutputNotCreated = "Output file was not created."
    override val errUnexpected = "An unexpected error occurred."
    override val successOutputSize: (String) -> String = { size -> "Done! Output size: $size" }
    override val errCustomCmdEmpty = "No valid FFmpeg or FFprobe command entered."
    override val hintCustomCmdExample = "Example: ffmpeg -i \"\$IN\" -c:v libx264 -crf 20 output.mp4 or ffprobe -v error -show_streams video.mp4"
    override val customCmdStepMulti: (Int, Int) -> String = { p, t -> "Running command $p/$t" }
    override val customCmdStepSingle = "Running custom FFmpeg command"
    override val customCmdStepProbeMulti: (Int, Int) -> String = { p, t -> "Running FFprobe $p/$t" }
    override val customCmdStepProbeSingle = "Running FFprobe analysis"
    override val customCmdOutputLabel = "Custom Command"
    override val errCustomCmdFailed: (Int) -> String = { code -> "Custom FFmpeg command failed (code: $code)." }
    override val hintCustomCmdSyntax: (String) -> String = { _ -> "Check the FFmpeg message in the error log; an unsupported codec or filter syntax error may be present." }
    override val successCustomCmdDoneNoFiles = "Done! Command completed."
    override val successCustomCmdSavedFiles: (Int, String) -> String = { count, total ->
        if (count == 1) "Done! Saved 1 file ($total)" else "Done! Saved $count files ($total)"
    }
    override val bannerTrimRange: (String, String, String) -> String = { s, e, sub -> "Range: $s → $e | $sub" }
    override val bannerRemux = "Lossless MP4 container remux (-c copy +faststart)"
    override val bannerAudioOnly: (Int) -> String = { ab -> "Video stream copy | Audio: ${ab}k AAC" }
    override val bannerVideoOnly: (String, String, Int, String) -> String = { codec, bit, crf, preset -> "${codec}${bit} CRF $crf ($preset) | Audio copy" }
    override val bannerSilentAudio = "Silent"
    override val bannerExtractAudio: (String) -> String = { fmt -> "Extract Audio · $fmt" }
    override val bannerCustomCmd = "Custom FFmpeg Command (Outputs saved automatically)"
    override val hintTrimLosslessAudio = "Tip: If the audio codec isn't MP4-compatible (e.g., Opus/DTS/EAC3), select trim mode 2 (Lossless Video + Convert Audio to AAC)."
    override val hintVideoOnlyAudio = "Tip: If the audio codec isn't MP4-compatible, use Re-encode Video + Audio instead."
    override val hintRemuxCompat = "Tip: If the video or audio codec is incompatible with MP4, try Re-encode Audio Only or Re-encode Video + Audio."
    override val errSafReadFailed = "Unable to open file for reading (SAF)"
    override val errUnknown = "Unknown error"
    override val errMediaStoreInsertFailed = "Could not create MediaStore entry"
    override val errOutputStreamFailed = "Could not open output stream"
    override val errSaveFailed: (String) -> String = { detail -> "Failed to save file: $detail" }
    override val errUnknownMediaStore = "Unknown MediaStore error"

    override val telemetryPrefix = "Time"
    override val stepPass1 = "Pass 1/2 (Analyzing)"
    override val stepPass2 = "Pass 2/2 (Encoding)"
    override val stepTrimLossless = "Trimming losslessly (-noaccurate_seek)"
    override val stepTrimVideoLosslessAudioAac: (Int?) -> String = { ab ->
        if (ab != null && ab > 0) "Trimming (Lossless Video + ${ab}k AAC Audio)" else "Trimming (Lossless Video)"
    }
    override val stepTrimCrfAudioCopy: (String, String, Int, String) -> String = { codec, bit, crf, _ -> "Trimming ${codec}${bit} CRF $crf · Audio copy" }
    override val stepTrimCrfAudioAac: (String, String, Int, String, Int?) -> String = { codec, bit, crf, _, ab ->
        if (ab != null && ab > 0) "Trimming ${codec}${bit} CRF $crf + AAC ${ab}k" else "Trimming ${codec}${bit} CRF $crf · Silent"
    }
    override val stepRemux = "Remuxing container (-c copy)"
    override val stepAudioOnly: (Int) -> String = { ab -> "Video copy · Audio ${ab}k AAC" }
    override val stepVideoOnly: (String, String, Int, String) -> String = { codec, bit, crf, _ -> "Video ${codec}${bit} CRF $crf · Audio copy" }
    override val stepExtractOriginal: (String, String) -> String = { codec, ext -> "Original audio (100% lossless: $codec → .$ext)" }
    override val stepExtractFlacCopy = "Audio is already FLAC · Lossless stream copy"
    override val stepExtractFlac16Transcode = "Extracting audio as lossless FLAC (16-bit)"
    override val stepExtractFlac24Transcode = "Extracting audio as lossless FLAC (24-bit)"
    override val stepExtractAacCopy = "Audio is already AAC · Lossless stream copy"
    override val stepExtractAacTranscode: (Int) -> String = { ab -> "Extracting audio as ${ab}k AAC" }
    override val stepExtractMp3Copy = "Audio is already MP3 · Lossless stream copy"
    override val stepExtractMp3Transcode: (Int) -> String = { ab -> "Extracting audio as ${ab}k MP3" }
    override val customCommandOutputPlaceholder = "Defined by command"
    override val fileTagClip = "Clip"
    override val fileTagSilent = "Mute"
    override val fileTagOriginal = "Original"
    override val fileTagAudio = "Audio"

    override val actionInAHurry = "In a Hurry"
    override val turboButtonSubBadge = "MediaCodec Fast"
    override val turboConfirmTitle = "Switch to Hardware Acceleration?"
    override val turboConfirmBody = "This will use Android's MediaCodec hardware encoder (Media3) for much faster processing.\n\nHowever, unlike FFmpeg's pre-analysis pass, it does not analyze scenes in advance for smart bitrate distribution, so visual quality will not match FFmpeg.\n\nAll your selected settings (codec, resolution, FPS, target size, etc.) will be preserved; the current FFmpeg task will be cancelled immediately and restarted with hardware acceleration."
    override val turboConfirmQuestion = "Are you sure you want to continue?"
    override val turboConfirmYes = "Yes, Go Turbo"
    override val turboConfirmNo = "Cancel"
    override val turboScreenTitle = "Turbo · MediaCodec"
    override val turboGaugeSubLabel = "HARDWARE ACCEL"
    override val turboHardwareChip = "Zero-Copy GPU · MediaCodec HW"
    override val turboStatusPreparing = "Initializing MediaCodec hardware engine..."
    override val turboStatusEncoding = ""
    override val turboStatusSaving = "Saving output to Movies/Editerya..."
    override val turboElapsedLabel: (String) -> String = { t -> "Elapsed: $t" }
    override val turboSuccessBadge = "MediaCodec Hardware Output"
    override val turboUnsupportedTitle = "Format Unsupported by Hardware Engine"
    override val turboUnsupportedBody = "This file's container, video, or audio codec is not recognized or supported by this device's Android MediaCodec hardware pipeline."
    override val turboUnsupportedHint = "Tip: The FFmpeg software engine handles virtually all formats including MKV, DTS, AC3, FLAC, and specialized 10-bit streams. You can seamlessly continue with FFmpeg using the same settings."
    override val turboErrorGenericHint = "Tip: Your device's hardware encoder could not process this video with the selected settings. You can continue on FFmpeg with the exact same settings."
    override val turboFallbackToFfmpegButton = "Continue with FFmpeg"
    override val turboFallbackFastFfmpegButton = "Continue with FFmpeg (Fast)"
    override val turboNotifTitle = "Turbo · MediaCodec"
    override val turboSettingsPreservedNote = "All selected settings preserved"
    override val turboRemuxPromptTitle = "Try Lossless Format Change?"
    override val turboRemuxPromptBody = "This format wasn't recognized directly by your device's MediaCodec hardware engine.\n\nWould you like FFmpeg to try a quick 100% lossless MP4 remux (-c copy) first and, if it succeeds, automatically slide back to the speedometer screen and retry without asking again?"
    override val turboRemuxPromptYes = "Yes, Try It"
    override val turboRemuxPromptNo = "No"
    override val turboTryRemuxButton = "Try Lossless Format Change"
    override val turboRemuxModeTitle = "Change Format → Turbo"
    override val turboRemuxStepStatus = "Remuxing losslessly to MP4 for MediaCodec (-c copy)"
    override val turboTrimPreCutStatus = "Losslessly slicing selected trim range at safe keyframes..."
    override val turboAfterRemuxFailedTitle = "Hardware Acceleration Unsupported for This File"
    override val turboAfterRemuxFailedBody = "A lossless format change was tried, but this file's video or audio stream is still incompatible with your device's Android MediaCodec hardware engine.\n\nYou'll need to re-encode the file or use the FFmpeg software engine directly."
    override val turboAfterRemuxFastHint = "Tip: For quick, reliable results, try running FFmpeg directly with the 'fast' preset — FFmpeg handles virtually all codecs and containers."
    override val turboStatusRestoringAudio = "Syncing audio track..."
    override val turbo10BitNotPreservedTitle = "10-Bit Hardware Encoding Unavailable"
    override val turbo10BitNotPreservedBody = "Your selected 10-bit H.265 setting could not be preserved in true 10-bit by this device's MediaCodec hardware encoder; silent 8-bit downgrade was blocked."
    override val turbo10BitNotPreservedHint = "Tip: Continue with the FFmpeg software engine to preserve genuine 10-bit (yuv420p10le) color depth."
    override val turboAudioLostBody = "The MediaCodec hardware engine could not preserve this video's audio track; saving a silent output was blocked."
    override val turboDiagAudioIncompatible: (String) -> String = { codec -> "Detected: Audio track ($codec) is unsupported by Media3 / MediaCodec. Video stream is compatible." }
    override val turboDiagVideoIncompatible: (String) -> String = { codec -> "Detected: Video stream ($codec) is incompatible with the Media3 / MediaCodec hardware engine." }
    override val turboDiagVideoAndAudioIncompatible: (String, String) -> String = { v, a -> "Detected: Both video ($v) and audio ($a) tracks are unsupported by Media3 / MediaCodec." }
    override val turboDiagContainerOnly: (String) -> String = { c -> "Detected: $c container needs a fast lossless MP4 remux for Media3. Video and audio are compatible." }
    override val turboAudioConvertPromptTitle = "Convert Audio Only and Retry?"
    override val turboAudioConvertPromptBody: (Boolean) -> String = { afterRemux ->
        if (afterRemux) {
            "Lossless format remux alone wasn't enough; the audio track is likely incompatible.\n\nConvert only the audio to high-quality AAC matching your source without touching the video (-c:v copy), then automatically return to the speedometer and retry?"
        } else {
            "The video stream is compatible, but the audio codec is unsupported by Media3 hardware acceleration.\n\nConvert only the audio to high-quality AAC matching your source without touching the video (-c:v copy), then automatically return to the speedometer and retry?"
        }
    }
    override val turboAudioConvertBitrateLabel = "Audio Quality (AAC)"
    override val turboAudioConvertSourceHint: (Int?, Boolean, Int) -> String = { src, isLossless, rec ->
        when {
            isLossless -> "Lossless source audio · Full-fidelity tier: ${rec}k"
            src != null -> "Source audio: ${src}k · Source-matched ceiling: ${rec}k"
            else -> "Recommended high-quality tier: ${rec}k"
        }
    }
    override val turboAudioConvertPromptYes = "Convert Audio & Retry"
    override val turboTryAudioConvertButton = "Convert Audio Only → Turbo"
    override val turboAudioConvertModeTitle = "Convert Audio → Turbo"
    override val turboAudioConvertStepStatus: (Int) -> String = { kbps -> "Video 100% copy · Converting audio to ${kbps}k AAC" }
    override val turboVideoAudioPromptTitle = "Video + Audio Conversion Needed"
    override val turboVideoAudioPromptBody: (Boolean) -> String = { afterAudio ->
        if (afterAudio) {
            "Audio was converted, but this file's video stream is also incompatible with MediaCodec hardware encoding.\n\nOpen Video + Audio conversion to prepare a compatible stream? Once finished, the app will automatically return to the speedometer and run your original target."
        } else {
            "This file's video stream is incompatible with your device's Media3 / MediaCodec hardware engine.\n\nOpen Video + Audio conversion to prepare a compatible stream first? Once finished, the app will automatically return to the speedometer and run your original target."
        }
    }
    override val turboVideoAudioPromptYes = "Open Video + Audio"
    override val turboTryVideoAudioButton = "Convert Video + Audio → Turbo"
    override val turboVideoAudioPrepBannerTitle = "Turbo Prep · Auto-Resume"
    override val turboVideoAudioPrepBannerBody: (String) -> String = { target ->
        "When this conversion finishes, you'll automatically return to the Turbo (MediaCodec) speedometer to run «$target» on the prepared file."
    }
    override val turboVideoAudioPrepModeTitle = "Prepare Video + Audio → Turbo"
    override val turboVideoOnlyPromptTitle = "Convert Video Only"
    override val turboVideoOnlyPromptBody: (Boolean) -> String = { hasAudio ->
        if (hasAudio) {
            "This file's audio stream is already compatible with Media3 — no need to re-encode audio.\n\nOpen Re-encode Video Only to keep audio 100% lossless (-c:a copy · sync-locked) and convert only the video? Once finished, you'll automatically return to the speedometer to run your original target."
        } else {
            "This file's video stream is incompatible with Media3 / MediaCodec.\n\nOpen Re-encode Video Only to prepare a compatible stream? Once finished, you'll automatically return to the speedometer to run your original target."
        }
    }
    override val turboVideoOnlyPromptYes = "Open Video Only"
    override val turboTryVideoOnlyButton = "Convert Video Only → Turbo"
    override val turboVideoOnlyPrepModeTitle = "Prepare Video → Turbo"
    override val turboDiagVideoOnlyIncompatible: (String, String?) -> String = { v, a ->
        if (!a.isNullOrBlank()) {
            "Detected: Video stream ($v) is incompatible, while audio ($a) is already compatible. Only video needs converting (audio stays lossless)."
        } else {
            "Detected: Video stream ($v) is incompatible with the Media3 / MediaCodec hardware engine."
        }
    }
    override val turboAfterVideoAudioFailedTitle = "Hardware Engine Failed on Prepared File"
    override val turboAfterVideoAudioFailedBody = "Video and audio were converted to a compatible format, yet the device's MediaCodec hardware encoder still could not complete the job.\n\nYou can continue reliably with the FFmpeg software engine."

    override val subtitleTrackPrefix = "Sub"
    override val preserveSubtitlesTitle = "Keep Subtitles"
    override val preserveSubtitlesSubMkv = "Embedded subtitles (and ASS fonts if present) are copied losslessly."
    override val preserveSubtitlesSubMp4 = "Text subtitles (SRT/ASS/VTT) are preserved as MP4-compatible mov_text."
    override val preserveSubtitlesBitmapSkippedNote = "Note: Image-based subtitles (PGS/VobSub) cannot be stored in MP4/WebM; only text tracks will be kept."
    override val preserveSubtitlesBitmapOnlyMkvNote = "Note: This video only contains bitmap (PGS/VobSub) subtitles; MKV output is required to keep them."
    override val preserveSubtitlesUnsupportedContainerNote: (String) -> String = { ext ->
        "Note: .$ext container does not support safe softsubs; subtitles will be omitted."
    }
    override val preserveSubtitlesTrimSyncNote = "Subtitle timestamps are automatically trimmed and re-synced to your cut range."
    override val preserveSubtitlesTrimKeepsMkvNote = "Output will stay .mkv to preserve ASS/PGS subtitles without loss."

    override val remuxFormatTitle = "Target Format (Container)"
    override val remuxFormatSub: (String) -> String = { ext -> "Ordered by popularity · Active: .${ext.uppercase()} (-c copy)" }
    override val remuxRecommendedTag = "Recommended"
    override val remuxCompatWebmNote = "Note: WebM expects VP8/VP9/AV1 video and Opus/Vorbis audio. Stream-copying H.264/HEVC/AAC may fail."
    override val remuxCompatFlvNote = "Note: FLV supports H.264 video with AAC/MP3 audio (HEVC/AV1/Opus are unsupported)."
    override val remuxCompat3gpNote = "Note: 3GP is designed for H.264/MPEG-4 video and AAC/AMR audio."
    override val remuxCompatIsoAudioNote: (String, String) -> String = { audioCodec, container ->
        "Note: $audioCodec audio may have limited compatibility in $container; choose MKV or Re-encode Audio Only if needed."
    }
    override val remuxCardDynamicSub: (String, Boolean) -> String = { ext, keepSubs ->
        val subPart = if (keepSubs) "and compatible embedded subtitles are kept." else "and incompatible subtitle/data tracks are stripped (-sn -dn)."
        "Rewraps streams into .${ext.uppercase()} without re-encoding (-c copy) $subPart"
    }
    override val bannerRemuxFormat: (String) -> String = { ext -> "Lossless .${ext.uppercase()} container remux (-c copy)" }
    override val stepRemuxFormat: (String) -> String = { ext -> "Remuxing to .${ext.uppercase()} (-c copy)" }

    override val subSourceCardTitle = "Subtitle Source"
    override val subPickExternalButton = "Pick File (.srt / .ass / .vtt)"
    override val subGeneratedListTitle = "Generated Subtitles"
    override val subLoadEmbeddedButton: (String) -> String = { label -> "Import Track ($label)" }
    override val subAddManualCueButton = "Add Line"
    override val subStartLineButton = "Start Line"
    override val subFinishLineButton = "Finish Line"
    override val subRecordingLineHint = "Recording timing · Tap again to finish"
    override val subEmptyCueRibbonLabel = "(Type text...)"
    override val subInlineEditorTextPlaceholder = "Type subtitle text here..."
    override val subLoadingTrack = "Loading subtitles..."
    override val subLoadedSummary: (String, Int) -> String = { name, count -> "$name · $count cues" }
    override val subEmptyHint = "Pick an external .srt / .ass / .vtt file, import an embedded subtitle track, or tap 'Start Line' below to write from scratch."
    override val subPreviewFallbackBadge = "FFmpeg Preview"
    override val subPreviewLiveBadge = "Media3 Live Preview"
    override val subPreviewFfmpegBadge = "FFmpeg Live Preview"
    override val trimPlaySnippetStartCd = "Play 2 seconds from start"
    override val trimPlaySnippetEndCd = "Play 2 seconds before end"
    override val trimStopSnippetCd = "Stop 2-second preview"
    override val subPlayPauseCd = "Play / Pause"
    override val tapVideoToPlayPauseHint = "Tap the preview screen to play or pause"
    override val tapTrimPreviewsToPlayPauseHint = "Tap the preview screens to play or pause"
    override val subAutoAddedBadge = "Auto-Added"
    override val subCurrentTimeLabel = "Current Time"
    override val subTotalDurationLabel = "Total Duration"
    override val subRibbonTitle = "Infinite Subtitle Ribbon"
    override val subRibbonHint = "Swipe left/right · Tap any subtitle to edit"
    override val subRibbonEmptyCueHint = "No subtitle here — swipe left/right or add a new line"
    override val subInlineEditorTitle: (Int) -> String = { idx -> "Edit Subtitle #$idx" }
    override val subInlineEditorTextLabel = "Subtitle Text (Updates live on video)"
    override val subInlineEditorStartLabel = "Start"
    override val subInlineEditorEndLabel = "End"
    override val subCompactStartShort = "In"
    override val subCompactEndShort = "Out"
    override val subInlineEditorDelete = "Delete Line"
    override val subInlineEditorDone = "Done"
    override val subBulkEditButton = "Bulk Edit"
    override val subBulkEditTitle = "Bulk Edit Subtitles"
    override val subBulkEditSubtitle = "Edit text only · All timestamps are locked and preserved"
    override val subBulkEditCountBadge: (Int) -> String = { n -> "$n lines" }
    override val subEmbedModeTitle = "Embedding Method"
    override val subSoftsubTitle = "Softsub (Lossless)"
    override val subSoftsubSub = "100% video copy · Finishes in seconds · Toggleable in video players"
    override val subHardsubTitle = "Hardsub (Burn-In)"
    override val subHardsubSub = "Burned permanently · CRF 16 near-lossless, larger · Plays anywhere"
    override val subHardsubUnavailableNote = "Note: libass filter is unavailable in this FFmpeg build; you can use Softsub or tap 'In a Hurry' (MediaCodec Turbo) to burn hardsubs."
    override val subSoftsubContainerLabel = "Softsub Output Container"
    override val subFontSectionTitle = "Font & Size (Full UTF-8)"
    override val subFontSectionSub = "Curated fonts with complete UTF-8 & international character support"
    override val subFontSizeLabel = "Subtitle Size"
    override val subSizeSmall = "Small"
    override val subSizeMedium = "Medium"
    override val subSizeLarge = "Large"
    override val subSizeXLarge = "Extra Large"
    override val subFontRobotoTag = "Crisp · Universal"
    override val subFontMontserratTag = "Modern · Cinema"
    override val subFontPtSerifTag = "Classic · Serif"
    override val subFontPoppinsTag = "Geometric · Hindi"
    override val subFontBarlowCondTag = "Tall · Cinema"
    override val subFontUbuntuTag = "Warm · Cyrillic"
    override val subFontPlexArabicTag = "Arabic · RTL"
    override val subFontKanitTag = "Modern · Thai"
    override val subFontPlexMonoTag = "Tech · Mono"
    override val subFontMoreToggle = "More fonts"
    override val subFontLessToggle = "Show less"
    override val errNoSubtitlesLoaded = "Pick a subtitle file, import an embedded track, or add at least one line first."
    override val errSubtitleLoadFailed: (String) -> String = { msg -> "Failed to read subtitles: $msg" }
    override val stepSubSoftsub: (String) -> String = { ext -> "Muxing lossless softsub (.${ext.lowercase()})" }
    override val stepSubHardsub: (String, String, Int) -> String = { codec, bit, crf -> "Burning subtitles (${codec}${bit} CRF $crf)" }
    override val bannerSubSoftsub: (String, Int) -> String = { ext, count -> "Softsub (.${ext.uppercase()}) · $count cues · 100% copy" }
    override val bannerSubHardsub: (String, Int, String, Int) -> String = { codec, crf, font, count -> "Hardsub · $codec CRF $crf · $font · $count cues" }
    override val crashReportDialogTitle = "Last Crash Report"
    override val crashReportDialogSub = "An unexpected exit was detected in the previous session. You can copy and share the trace below."
    override val actionCopyCrashReport = "Copy Report"
    override val aiSubCardTitle = "Auto Subtitles"
    override val aiSubCardSubtitle = "Silero VAD · Smart-Turn v3.2 · 3 Specialist ASR · Hy-MT3-1.8B"
    override val aiSubStackBadgeTitle = "Silero VAD · Smart-Turn v3.2 · Specialist ASR · Hy-MT3-1.8B"
    override val aiSubStackBadgeSub = "TR: Balbal-v2-Manas · EN/EU: Parakeet Ultra INT8 · Asia: Qwen3-ASR 0.6B INT8 · Translate: Hy-MT3-1.8B INT8"
    override val aiSubWorkflowTitle = "Offline Workflow & Downloaded Models"
    override val aiSubWorkflowStep1Title = "Audio Extraction & Turn Boundaries"
    override val aiSubWorkflowStep1Body = "Silero VAD (silero_vad.onnx) detects speech regions; Pipecat Smart-Turn v3.2 INT8 (smart-turn-v3.2-cpu.onnx) merges mid-sentence pauses and splits completed turns cleanly."
    override val aiSubWorkflowStep2Title = "Specialist Speech Recognition by Input Language"
    override val aiSubWorkflowStep3Title = "Contextual Translation (102 Languages)"
    override val aiSubWorkflowStep3Body = "Tencent Hy-MT3-1.8B INT8 (Hy-MT3-1.8B_int8.litertlm · LiteRT-LM GPU OpenCL) translates multi-line context batches with the official delimiter template."
    override val aiSubWorkflowStep3Off = "No-translation mode selected — Hy-MT3-1.8B is skipped and recognized subtitles load straight into the studio."
    override val aiSubWorkflowFlowLine = "16 kHz Audio → Silero VAD + Smart-Turn v3.2 → Specialist ASR → Hy-MT3-1.8B → Studio"
    override val aiSubAutoAsrLabel = "Auto ASR"
    override val aiSubSourceLangLabel = "Input Language"
    override val aiSubLangAuto = "Auto"
    override val aiSubLangEn = "English"
    override val aiSubLangTr = "Turkish"
    override val aiSubLangOther = "Other ▾"
    override val aiSubTargetLabel = "Output Language"
    override val aiSubTargetAutoSwap = "Auto"
    override val aiSubTargetToTr = "Turkish"
    override val aiSubTargetToEn = "English"
    override val aiSubTargetOriginal = "No Translation"
    override val aiSubTargetOriginalChip = "Original"
    override val aiSubTargetOther = "Other ▾"
    override val aiSubStyleLabel = "Translation Style & Custom Prompt (Optional)"
    override val aiSubStyleNatural = "Default"
    override val aiSubStyleFormal = "Formal"
    override val aiSubStyleStreetSlang = "Street Slang"
    override val aiSubSystemPromptPlaceholder = "Optional · Leave empty (Hy-MT3 uses its official template automatically)"
    override val aiSubSystemPromptAutoNote = "Empty by default — Hy-MT3-1.8B automatically applies multi-line context and its official translation template."
    override val aiSubSystemPromptShortWarning = "Keep it short: If writing custom instructions, limit it to one brief sentence; long prompts reduce quality and speed."
    override val aiSubSystemPromptActiveWarnPill = "Keep custom prompt short (one brief sentence gives peak Hy-MT3 quality)."
    override val aiSubLangPickerSourceTitle = "Select Input Language (Parakeet Ultra & Qwen3-ASR)"
    override val aiSubLangPickerTargetTitle = "Select Output Language (Hy-MT3-1.8B)"
    override val aiSubLangPickerSecondaryTitle = "Choose Second Quick Language"
    override val aiSubEditSecondaryLangCd = "Change second language"
    override val aiSubDownloadNotifChannel = "Model Downloads"
    override val aiSubDownloadNotifTitle = "Downloading Subtitle Models"
    override val aiSubDownloadNotifComplete = "Subtitle models ready"
    override val aiSubLangPickerSearchPlaceholder = "Search language (e.g. German, Japanese, fr)..."
    override val aiSubLangPickerEmpty = "No matching languages found."
    override val aiSubModelsReadyBadge = "Models ready"
    override val aiSubModelsMissingBadge: (String) -> String = { sz -> "Download required ($sz)" }
    override val aiSubActionDownloadModels: (String) -> String = { sz -> "Download All Models ($sz)" }
    override val aiSubActionPickDeviceModels = "Link Folder"
    override val aiSubActionPickDeviceFolder = "Link Folder"
    override val aiSubActionPickDeviceFiles = "Pick Files"
    override val aiSubPersistentStorageNote = "Models download into private app storage with zero permissions and are removed automatically if you uninstall the app."
    override val aiSubLinkSuccess: (Int, String) -> String = { count, names -> "Linked $count model(s) from device: $names" }
    override val aiSubLinkNoneMatched = "No compatible AI model matched."
    override val aiSubActionDeleteModels = "Delete Models"
    override val aiSubActionGenerate = "Generate Auto-Subtitles"
    override val aiSubActionTranslateLoaded = "Translate Loaded Subtitle"
    override val subSaveSubtitleButton = "Save Subtitle"
    override val aiSubLoadedSubtitleBanner: (String, Int) -> String = { name, count ->
        "Loaded subtitle selected: $name ($count lines) · Translates directly via Hy-MT3"
    }
    override val aiSubUseAudioInsteadButton = "Use Audio"
    override val aiSubUseLoadedSubtitleButton = "Translate Loaded Subtitle"
    override val aiSubDirectTranslateBannerLabel = "Loaded Subtitle"
    override val aiSubSelectTargetHint = "Select an output language above to translate the loaded subtitle."
    override val aiSubActionCancel = "Stop"
    override val aiSubActionExportSrt = "Save .SRT"
    override val aiSubActionExportAss = "Save .ASS"
    override val aiSubDownloadingModel: (String, Int, Int) -> String = { name, i, n -> "Downloading ($i/$n): $name" }
    override val aiSubDownloadingParallel: (Int, Int) -> String = { done, total -> "Downloading models in parallel ($done/$total done)" }
    override val aiSubScreenTitle = "Auto-Subtitles & Translation"
    override val aiSubStepBadge: (Int, Int, String) -> String = { step, total, tag -> "STAGE $step/$total · $tag" }
    override val aiSubStepTagAudio = "AUDIO & VAD"
    override val aiSubStepTagAsr = "SPEECH ASR"
    override val aiSubStepTagTranslate = "HY-MT3 · TRANSLATE"
    override val aiSubTelemetryChunks: (Int, Int) -> String = { done, total -> "Clip $done/$total" }
    override val aiSubTelemetryLines: (Int, Int) -> String = { done, total -> "$done/$total lines" }
    override val aiSubTelemetryElapsed: (String) -> String = { clk -> "Elapsed: $clk" }
    override val aiSubFeedTitleAsr = "Detected Speech Groups"
    override val aiSubFeedTitleTranslate = "Completed Translations"
    override val aiSubFeedSubtitle = "Updates per completed group · zero overhead on inference speed"
    override val aiSubFeedWaitingPlaceholder = "Don't worry if it pauses at 1% or 2%; the translation model is loading into GPU memory and will speed up shortly. Completed translations will start appearing here as scrollable cards."
    override val aiSubFeedLatestBadge = "LATEST"
    override val aiSubFeedOriginalLabel: (String) -> String = { lang -> "DETECTED · $lang" }
    override val aiSubFeedTranslatedLabel: (String) -> String = { lang -> "TRANSLATION · $lang" }
    override val aiSubActionOpenStudio = "Open Subtitle Studio"
    override val aiSubStageExtractingAudio = "Extracting raw 16 kHz audio..."
    override val aiSubStageVadScanning = "Detecting speech turns with Silero VAD + Smart-Turn v3..."
    override val aiSubStageLoadingAsr = "Initializing speech recognition engine..."
    override val aiSubStageAsrProcessing: (Int, Int) -> String = { c, t -> "Transcribing speech ($c/$t)..." }
    override val aiSubStageLoadingGemma: (String) -> String = { m -> "Loading $m onto GPU..." }
    override val aiSubStageGemmaFirstBatch: (String) -> String = { m -> "$m ready · translating first group..." }
    override val aiSubStageGemmaProcessing: (Int, Int) -> String = { c, t -> "Translating with Hy-MT3 ($c/$t)..." }
    override val aiSubFeedGroupCountBadge: (Int) -> String = { n -> "$n groups" }
    override val aiSubStageDone: (Int) -> String = { n -> "Done · $n cues loaded into studio" }
    override val aiSubExportSuccess: (String) -> String = { p -> "Saved: $p" }
    override val aiSubExportFailed: (String) -> String = { m -> "Export failed: $m" }
    override val aiSubErrNativeEngineMissing = "LiteRT-LM AI engine could not be initialized."
    override val aiSubErrModelMissing: (String) -> String = { m -> "Missing model: $m. Download required models first." }
    override val aiSubErrModelLoadFailed: (String) -> String = { m -> "Failed to load $m into memory (try deleting and re-downloading)." }
    override val aiSubErrAudioExtractFailed = "Could not extract audio from this video."
    override val aiSubErrNoSpeechFound = "No recognizable speech was detected in this video."
    override val aiSubErrWorkerBindFailed = "Could not connect to the isolated :encoder AI worker."
    override val aiSubErrDownloadFailed: (String) -> String = { m -> "Download failed: $m" }
    override val aiSubNoAudioWarning = "This video has no audio track for automatic subtitles."
}

// Localized display helpers for domain enums

fun ModeCategory.localizedTitle(s: AppStrings): String = when (this) {
    ModeCategory.TARGET_SIZE -> s.catTargetSize
    ModeCategory.TRIM -> s.catTrim
    ModeCategory.OTHER -> s.catOther
}

fun ProcessingMode.localizedTitle(s: AppStrings): String = when (this) {
    ProcessingMode.DISCORD_20MB -> "Discord"
    ProcessingMode.WHATSAPP_100MB -> "WhatsApp"
    ProcessingMode.GMAIL_25MB -> "Gmail"
    ProcessingMode.CUSTOM_SIZE -> s.modeCustomSizeTitle
    ProcessingMode.TRIM_VIDEO -> s.modeTrimTitle
    ProcessingMode.REMUX_FORMAT -> s.modeRemuxTitle
    ProcessingMode.EXTRACT_AUDIO -> s.modeExtractAudioTitle
    ProcessingMode.AUDIO_ONLY_AAC -> s.modeAudioOnlyTitle
    ProcessingMode.VIDEO_ONLY_CRF -> s.modeVideoOnlyTitle
    ProcessingMode.VIDEO_AND_AUDIO_CRF -> s.modeVideoAndAudioTitle
    ProcessingMode.EMBED_SUBTITLES -> s.modeEmbedSubtitlesTitle
    ProcessingMode.CUSTOM_COMMAND -> s.modeCustomCmdTitle
}

fun ProcessingMode.localizedShortTitle(s: AppStrings): String = when (this) {
    ProcessingMode.DISCORD_20MB -> "Discord"
    ProcessingMode.WHATSAPP_100MB -> "WhatsApp"
    ProcessingMode.GMAIL_25MB -> "Gmail"
    ProcessingMode.CUSTOM_SIZE -> s.modeCustomSizeTitle
    ProcessingMode.TRIM_VIDEO -> s.modeTrimTitle
    ProcessingMode.REMUX_FORMAT -> s.modeRemuxShortTitle
    ProcessingMode.EXTRACT_AUDIO -> s.modeExtractAudioTitle
    ProcessingMode.AUDIO_ONLY_AAC -> s.modeAudioOnlyTitle
    ProcessingMode.VIDEO_ONLY_CRF -> s.modeVideoOnlyTitle
    ProcessingMode.VIDEO_AND_AUDIO_CRF -> s.modeVideoAndAudioTitle
    ProcessingMode.EMBED_SUBTITLES -> s.modeEmbedSubtitlesTitle
    ProcessingMode.CUSTOM_COMMAND -> s.modeCustomCmdTitle
}

fun ProcessingMode.localizedSubtitle(s: AppStrings): String = when (this) {
    ProcessingMode.DISCORD_20MB -> s.modeDiscordSub
    ProcessingMode.WHATSAPP_100MB -> s.modeWhatsappSub
    ProcessingMode.GMAIL_25MB -> s.modeGmailSub
    ProcessingMode.CUSTOM_SIZE -> s.modeCustomSizeSub
    ProcessingMode.TRIM_VIDEO -> s.modeTrimSub
    ProcessingMode.REMUX_FORMAT -> s.modeRemuxSub
    ProcessingMode.EXTRACT_AUDIO -> s.modeExtractAudioSub
    ProcessingMode.AUDIO_ONLY_AAC -> s.modeAudioOnlySub
    ProcessingMode.VIDEO_ONLY_CRF -> s.modeVideoOnlySub
    ProcessingMode.VIDEO_AND_AUDIO_CRF -> s.modeVideoAndAudioSub
    ProcessingMode.EMBED_SUBTITLES -> s.modeEmbedSubtitlesSub
    ProcessingMode.CUSTOM_COMMAND -> s.modeCustomCmdSub
}

fun ProcessingMode.localizedShortSubtitle(s: AppStrings): String = when (this) {
    ProcessingMode.DISCORD_20MB -> "< 20 MB"
    ProcessingMode.WHATSAPP_100MB -> "< 100 MB"
    ProcessingMode.GMAIL_25MB -> "< 25 MB"
    ProcessingMode.CUSTOM_SIZE -> s.modeCustomSizeShortSub
    ProcessingMode.TRIM_VIDEO -> s.modeTrimShortSub
    ProcessingMode.REMUX_FORMAT -> s.badgeLossless
    ProcessingMode.EXTRACT_AUDIO -> s.badgeLossless
    ProcessingMode.AUDIO_ONLY_AAC -> s.badgeLossless
    ProcessingMode.VIDEO_ONLY_CRF -> s.badgeLossy
    ProcessingMode.VIDEO_AND_AUDIO_CRF -> s.badgeLossy
    ProcessingMode.EMBED_SUBTITLES -> s.modeEmbedSubtitlesSub
    ProcessingMode.CUSTOM_COMMAND -> ""
}

fun ProcessingMode.localizedQualityTag(s: AppStrings): String = when (this) {
    ProcessingMode.DISCORD_20MB,
    ProcessingMode.WHATSAPP_100MB,
    ProcessingMode.GMAIL_25MB,
    ProcessingMode.CUSTOM_SIZE -> "2-Pass"
    ProcessingMode.TRIM_VIDEO,
    ProcessingMode.REMUX_FORMAT,
    ProcessingMode.EXTRACT_AUDIO,
    ProcessingMode.AUDIO_ONLY_AAC -> s.badgeLossless
    ProcessingMode.VIDEO_ONLY_CRF,
    ProcessingMode.VIDEO_AND_AUDIO_CRF -> s.badgeLossy
    ProcessingMode.EMBED_SUBTITLES -> ""
    ProcessingMode.CUSTOM_COMMAND -> ""
}

fun SubtitleFontSizeOption.localizedLabel(s: AppStrings): String = when (this) {
    SubtitleFontSizeOption.SMALL -> s.subSizeSmall
    SubtitleFontSizeOption.MEDIUM -> s.subSizeMedium
    SubtitleFontSizeOption.LARGE -> s.subSizeLarge
    SubtitleFontSizeOption.XLARGE -> s.subSizeXLarge
}

fun SubtitleFontOption.localizedTag(s: AppStrings): String = when (this) {
    SubtitleFontOption.ROBOTO -> s.subFontRobotoTag
    SubtitleFontOption.MONTSERRAT -> s.subFontMontserratTag
    SubtitleFontOption.PT_SERIF -> s.subFontPtSerifTag
    SubtitleFontOption.POPPINS -> s.subFontPoppinsTag
    SubtitleFontOption.BARLOW_CONDENSED -> s.subFontBarlowCondTag
    SubtitleFontOption.UBUNTU -> s.subFontUbuntuTag
    SubtitleFontOption.IBM_PLEX_ARABIC -> s.subFontPlexArabicTag
    SubtitleFontOption.KANIT -> s.subFontKanitTag
    SubtitleFontOption.IBM_PLEX_MONO -> s.subFontPlexMonoTag
}

fun FpsOption.localizedLabel(s: AppStrings): String = when (this) {
    FpsOption.ORIGINAL -> s.fpsOriginalLabel
    FpsOption.FPS_30 -> "30 FPS"
}

fun ResolutionOption.localizedLabel(s: AppStrings): String = when (this) {
    ResolutionOption.ORIGINAL -> s.resOriginalLabel
    else -> label
}

fun TrimCutStrategy.localizedTitle(s: AppStrings): String = when (this) {
    TrimCutStrategy.LOSSLESS_KEYFRAME -> s.trimStrategyLosslessTitle
    TrimCutStrategy.PRECISE_REENCODE -> s.trimStrategyPreciseTitle
}

fun TrimCutStrategy.localizedSubtitle(s: AppStrings): String = when (this) {
    TrimCutStrategy.LOSSLESS_KEYFRAME -> s.trimStrategyLosslessSub
    TrimCutStrategy.PRECISE_REENCODE -> s.trimStrategyPreciseSub
}

fun TrimSubMode.localizedTitle(s: AppStrings): String = when (this) {
    TrimSubMode.FULL_LOSSLESS -> s.trimSubFullLosslessTitle
    TrimSubMode.VIDEO_LOSSLESS_AUDIO_AAC -> s.trimSubVideoLosslessAudioAacTitle
    TrimSubMode.CRF_AUDIO_COPY -> s.trimSubCrfAudioCopyTitle
    TrimSubMode.CRF_AUDIO_AAC -> s.trimSubCrfAudioAacTitle
}

fun TrimSubMode.localizedSubtitle(s: AppStrings): String = when (this) {
    TrimSubMode.FULL_LOSSLESS -> s.trimSubFullLosslessSub
    TrimSubMode.VIDEO_LOSSLESS_AUDIO_AAC -> s.trimSubVideoLosslessAudioAacSub
    TrimSubMode.CRF_AUDIO_COPY -> s.trimSubCrfAudioCopySub
    TrimSubMode.CRF_AUDIO_AAC -> s.trimSubCrfAudioAacSub
}

fun AudioExtractFormat.localizedLabel(s: AppStrings): String = when (this) {
    AudioExtractFormat.ORIGINAL -> s.audioExtractOriginalLabel
    AudioExtractFormat.FLAC -> "FLAC (.flac)"
    AudioExtractFormat.AAC -> "AAC (.m4a)"
    AudioExtractFormat.MP3 -> "MP3 (.mp3)"
}
