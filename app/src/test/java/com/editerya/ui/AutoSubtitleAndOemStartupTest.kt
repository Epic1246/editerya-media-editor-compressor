package com.editerya.ui

import android.app.Application
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.editerya.ai.AiModelManager
import com.editerya.data.PreferencesRepository
import com.editerya.domain.AiModelSpec
import com.editerya.domain.AiTranslationTarget
import com.editerya.domain.EnglishStrings
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.MediaInfo
import com.editerya.domain.TurkishStrings
import com.editerya.service.OemAppLaunchKind
import com.editerya.service.OemBackgroundSupport
import com.editerya.ui.components.AiSubtitleStudioCard
import com.editerya.ui.components.StartupBackgroundSetupDialog
import com.editerya.ui.theme.FFLabTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h2400dp-xxhdpi")
class AutoSubtitleAndOemStartupTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun resetSharedPrefsAndDataStore() = runBlocking {
        GeneratedSubtitleSessionCache.resetForTests()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repo = PreferencesRepository(app)
        repo.clearAiPinnedSecondaryLang()
        repo.setAppLaunchConfirmed(false)
    }

    private fun sampleMedia() = MediaInfo(
        uri = Uri.parse("content://example/clip.mp4"),
        fileName = "clip.mp4",
        baseName = "clip",
        extension = "mp4",
        sizeBytes = 12_000_000L,
        durationSec = 60.0,
        videoCodec = "h264",
        width = 1920,
        height = 1080,
        pixFmt = "yuv420p",
        audioCodec = "aac",
        fps = 30.0,
        audioBitrateKbps = 128,
        audioChannels = 2
    )

    @Test
    fun oemBackgroundSupportReturnsNoneOnStandardDeviceAndDetectsHonorAndXiaomi() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertEquals(OemAppLaunchKind.NONE, OemBackgroundSupport.resolveAppLaunchKind(app))
        assertFalse(OemBackgroundSupport.hasOemAppLaunchManager(app))
        assertNull(OemBackgroundSupport.buildAppLaunchIntent(app))

        val shadowPm = Shadows.shadowOf(app.packageManager)

        val xiaomiPkg = PackageInfo().apply {
            packageName = "com.miui.securitycenter"
            activities = arrayOf(
                ActivityInfo().apply {
                    packageName = "com.miui.securitycenter"
                    name = "com.miui.permcenter.autostart.AutoStartManagementActivity"
                    exported = true
                }
            )
        }
        shadowPm.installPackage(xiaomiPkg)
        assertEquals(OemAppLaunchKind.XIAOMI, OemBackgroundSupport.resolveAppLaunchKind(app))
        assertTrue(OemBackgroundSupport.hasOemAppLaunchManager(app))
        assertEquals(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            OemBackgroundSupport.buildAppLaunchIntent(app)?.component
        )

        val honorPkg = PackageInfo().apply {
            packageName = "com.hihonor.systemmanager"
            activities = arrayOf(
                ActivityInfo().apply {
                    packageName = "com.hihonor.systemmanager"
                    name = "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                    exported = true
                }
            )
        }
        shadowPm.installPackage(honorPkg)
        assertEquals(OemAppLaunchKind.HONOR_HUAWEI, OemBackgroundSupport.resolveAppLaunchKind(app))
        assertNotNull(OemBackgroundSupport.buildAppLaunchIntent(app))
    }

    @Test
    fun freshInstallAppLaunchConfirmedDefaultsFalseUntilExplicitConfirmation() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repo = PreferencesRepository(app)

        assertFalse("Fresh install must never appear pre-approved", repo.appLaunchConfirmedFlow.first())

        repo.setAppLaunchConfirmed(true)
        assertTrue(repo.appLaunchConfirmedFlow.first())

        repo.setAppLaunchConfirmed(false)
        assertFalse(repo.appLaunchConfirmedFlow.first())
    }

    @Test
    fun startupDialogHidesAppLaunchOnStandardDevices() {
        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    StartupBackgroundSetupDialog(
                        isIgnoringBatteryOptimizations = false,
                        showAppLaunchStep = false,
                        oemAppLaunchKind = OemAppLaunchKind.NONE,
                        isAppLaunchConfirmed = false,
                        onRequestBatteryOptimization = {},
                        onOpenAppLaunchSettings = {},
                        onConfirmAppLaunchDone = {},
                        onDismiss = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("bg_setup_battery_card").assertExists()
        composeRule.onNodeWithTag("bg_setup_app_launch_card").assertDoesNotExist()
        composeRule.onNodeWithText("0/1 ONAYLI").assertExists()
    }

    @Test
    fun startupDialogLocksAppLaunchConfirmUntilSettingsOpenedOnOemDevice() {
        var openedSettings = false
        var confirmed = false

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    StartupBackgroundSetupDialog(
                        isIgnoringBatteryOptimizations = false,
                        showAppLaunchStep = true,
                        oemAppLaunchKind = OemAppLaunchKind.HONOR_HUAWEI,
                        isAppLaunchConfirmed = false,
                        onRequestBatteryOptimization = {},
                        onOpenAppLaunchSettings = { openedSettings = true },
                        onConfirmAppLaunchDone = { confirmed = true },
                        onDismiss = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("bg_setup_app_launch_card").assertExists()
        composeRule.onNodeWithText("0/2 ONAYLI").assertExists()
        composeRule.onNodeWithTag("app_launch_confirm_button").assertIsNotEnabled()

        composeRule.onNodeWithTag("app_launch_open_settings_button").performClick()
        composeRule.waitForIdle()
        assertTrue(openedSettings)
        composeRule.onNodeWithTag("app_launch_confirm_button").assertIsEnabled()

        composeRule.onNodeWithTag("app_launch_confirm_button").performClick()
        composeRule.waitForIdle()
        assertTrue(confirmed)
    }

    @Test
    fun autoSubtitlesTurkishUiDefaultsToEnglishHasPinnedTurkishChipNoTranslationBoxAndNoFolderPicker() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        AiSubtitleStudioCard(
                            media = sampleMedia(),
                            hasSubtitles = false,
                            viewModel = vm
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Concise title without "AI" or "& Çeviri"
        composeRule.onNodeWithText("Otomatik Altyazı").assertExists()
        composeRule.onNodeWithText("AI Otomatik Altyazı & Çeviri").assertDoesNotExist()

        // Default output target is English; separate heading toggle & folder/file linkers are removed
        assertEquals(AiTranslationTarget.TO_ENGLISH, vm.uiState.value.aiTranslationTarget)
        composeRule.onNodeWithTag("ai_no_translation_toggle").assertDoesNotExist()
        composeRule.onNodeWithTag("ai_pick_device_models_button").assertDoesNotExist()
        composeRule.onNodeWithTag("ai_pick_device_files_button").assertDoesNotExist()

        // Output Chip 1 is "Çeviri Yok" (replacing "Orijinal"), and Turkish UI defaults pinned 2nd lang to Türkçe
        composeRule.onNodeWithTag("ai_target_no_translation_chip").assertExists()
        composeRule.onNodeWithText("Çeviri Yok").assertExists()
        composeRule.onNodeWithText("Orijinal").assertDoesNotExist()
        assertTrue(composeRule.onAllNodesWithText("Türkçe").fetchSemanticsNodes().size >= 2)
        composeRule.onNodeWithTag("ai_pinned_secondary_lang_edit_source").assertExists()
        composeRule.onNodeWithTag("ai_pinned_secondary_lang_edit_target").assertExists()

        // Clicking "Çeviri Yok" selects ORIGINAL_ONLY; clicking English restores TO_ENGLISH
        composeRule.onNodeWithTag("ai_target_no_translation_chip").performClick()
        composeRule.waitForIdle()
        assertEquals(AiTranslationTarget.ORIGINAL_ONLY, vm.uiState.value.aiTranslationTarget)

        composeRule.onNodeWithTag("ai_target_english_chip").performClick()
        composeRule.waitForIdle()
        assertEquals(AiTranslationTarget.TO_ENGLISH, vm.uiState.value.aiTranslationTarget)

        // Stage 02 ASR workflow order: Parakeet (top) -> Qwen (middle) -> Balbal (bottom)
        val parakeetTop = composeRule.onNodeWithTag("ai_asr_branch_parakeet").fetchSemanticsNode().boundsInRoot.top
        val qwenTop = composeRule.onNodeWithTag("ai_asr_branch_qwen").fetchSemanticsNode().boundsInRoot.top
        val balbalTop = composeRule.onNodeWithTag("ai_asr_branch_balbal").fetchSemanticsNode().boundsInRoot.top

        assertTrue("Expected Parakeet ($parakeetTop) above Qwen ($qwenTop)", parakeetTop < qwenTop)
        assertTrue("Expected Qwen ($qwenTop) above Balbal ($balbalTop)", qwenTop < balbalTop)
    }

    @Test
    fun autoSubtitlesEnglishUiDefaultsToGermanSecondLangAndPersistsCustomSelection() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides EnglishStrings) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        AiSubtitleStudioCard(
                            media = sampleMedia(),
                            hasSubtitles = false,
                            viewModel = vm
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Auto Subtitles").assertExists()
        assertEquals(AiTranslationTarget.TO_ENGLISH, vm.uiState.value.aiTranslationTarget)
        composeRule.onNodeWithText("No Translation").assertExists()
        composeRule.onNodeWithTag("ai_no_translation_toggle").assertDoesNotExist()
        // English UI defaults pinned 2nd quick language to German (both input & output)
        assertTrue(composeRule.onAllNodesWithText("German").fetchSemanticsNodes().size >= 2)

        // Tap edit icon on 2nd output language chip and choose Italian
        composeRule.onNodeWithTag("ai_pinned_secondary_lang_edit_target").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_lang_picker_list").assertExists()
        composeRule.onNodeWithText("Italian").performClick()
        composeRule.waitForIdle()

        assertEquals("it", vm.uiState.value.aiPinnedSecondaryLanguageCode)
        assertEquals(AiTranslationTarget.CUSTOM, vm.uiState.value.aiTranslationTarget)
        assertEquals("it", vm.uiState.value.aiCustomTargetLanguageCode)

        val persisted = runBlocking {
            val repo = PreferencesRepository(app)
            var code: String? = null
            repeat(20) {
                code = repo.aiPinnedSecondaryLangFlow.first()
                if (code == "it") return@repeat
                kotlinx.coroutines.delay(25L)
            }
            code
        }
        assertEquals("it", persisted)
    }

    @Test
    fun aiModelManagerUsesPrivateAppStorageAndQueuesCompleteSuiteTogether() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val privateDir = AiModelManager.modelsDir(app)

        assertTrue(
            "AI models must live inside private app filesDir so uninstall cleans them up",
            privateDir.absolutePath.startsWith(app.filesDir.absolutePath)
        )
        assertEquals(AiModelSpec.entries.size, AiModelManager.missingModelsForFullSuite(app).size)
        assertTrue(AiModelManager.totalFullSuiteBytes() > 2_000_000_000L)
    }

    @Test
    fun generatedSubtitleSessionCacheAppendsWithoutOverwritingAndResetsOnlyOnVideoChange() {
        val videoA = "content://example/video_a.mp4"
        val videoB = "content://example/video_b.mp4"
        val cue1 = listOf(com.editerya.domain.SubtitleCue(1L, 0.0, 2.0, "Merhaba"))
        val cue2 = listOf(com.editerya.domain.SubtitleCue(1L, 0.0, 2.0, "Hello"))
        val cue3 = listOf(com.editerya.domain.SubtitleCue(1L, 0.0, 2.0, "Hallo"))

        val (list1, e1) = GeneratedSubtitleSessionCache.append(
            uri = videoA,
            baseDisplayName = "AI_EN_to_TR.srt",
            cues = cue1,
            sourceLanguage = "EN",
            targetLanguage = "TR",
            isDirectTranslation = false
        )
        assertEquals(1, list1.size)
        assertEquals("AI_EN_to_TR.srt", e1.displayName)

        // Repeated run with same name must append cleanly without overwriting entry #1
        val (list2, e2) = GeneratedSubtitleSessionCache.append(
            uri = videoA,
            baseDisplayName = "AI_EN_to_TR.srt",
            cues = cue2,
            sourceLanguage = null,
            targetLanguage = "TR",
            isDirectTranslation = true
        )
        assertEquals(2, list2.size)
        assertEquals("AI_EN_to_TR (2).srt", e2.displayName)
        assertEquals(cue1, list2[0].cues)

        val (list3, e3) = GeneratedSubtitleSessionCache.append(
            uri = videoA,
            baseDisplayName = "AI_EN_to_DE.srt",
            cues = cue3,
            sourceLanguage = null,
            targetLanguage = "DE",
            isDirectTranslation = true
        )
        assertEquals(3, list3.size)
        assertEquals(e3.id, GeneratedSubtitleSessionCache.syncForVideo(videoA).second)

        // Switching selection back to #1 works and survives syncForVideo on the same video
        val picked = GeneratedSubtitleSessionCache.select(videoA, e1.id)
        assertNotNull(picked)
        assertEquals(e1.id, GeneratedSubtitleSessionCache.syncForVideo(videoA).second)
        assertEquals(3, GeneratedSubtitleSessionCache.syncForVideo(videoA).first.size)

        // Switching to a different video clears the session cache
        val (afterSwitch, activeAfterSwitch) = GeneratedSubtitleSessionCache.syncForVideo(videoB)
        assertTrue(afterSwitch.isEmpty())
        assertNull(activeAfterSwitch)
    }

    @Test
    fun codecBadgesAndStage3WaitingCopyMatchUpdatedRequirements() {
        assertEquals("Uyumluluk", TurkishStrings.codecH264Badge)
        assertEquals("Kalite", TurkishStrings.codecH265Badge)
        assertEquals("Compatibility", EnglishStrings.codecH264Badge)
        assertEquals("Quality", EnglishStrings.codecH265Badge)
        assertEquals(
            "%1 ve %2'de takılırsa endişelenmeyin; çeviri modeli GPU belleğine yükleniyor, birazdan hızlanacaktır. Tamamlanan çeviriler burada kaydırılabilir kartlar halinde görünmeye başlayacak.",
            TurkishStrings.aiSubFeedWaitingPlaceholder
        )

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    com.editerya.ui.components.CodecAndBitDepthSection(
                        media = sampleMedia(),
                        capabilities = com.editerya.domain.EncoderCapabilities(probed = true),
                        selectedCodec = com.editerya.domain.VideoCodecOption.H265,
                        selectedBitDepth = com.editerya.domain.BitDepthOption.BIT_8,
                        showCrfBadge = true,
                        onSelectCodec = {},
                        onSelectBitDepth = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Uyumluluk").assertExists()
        composeRule.onNodeWithText("Kalite").assertExists()
    }

    @Test
    fun pinnedSubtitleActionsHideWhenAccordionClosesAndShowSeparateTranslateButtonWhenSubtitlesLoaded() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val media = sampleMedia()
        val configWithSubs = com.editerya.domain.ModeConfigState(
            mode = com.editerya.domain.ProcessingMode.EMBED_SUBTITLES,
            subtitleEmbedMode = com.editerya.domain.SubtitleEmbedMode.HARDSUB,
            subtitleSourceName = "AI_EN_to_TR.srt",
            subtitleCues = listOf(com.editerya.domain.SubtitleCue(1L, 0.0, 3.0, "Deneme altyazı"))
        )

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    com.editerya.ui.screens.ModeConfigScreen(
                        media = media,
                        config = configWithSubs,
                        capabilities = com.editerya.domain.EncoderCapabilities(probed = true, libassSupportsHardsub = true),
                        validationError = null,
                        viewModel = vm,
                        isActiveStage = true,
                        onStartClick = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Accordion is expanded by default -> pinned bar shows Translate Loaded above Download/Generate, both above Start Encode
        composeRule.onNodeWithTag("ai_pinned_bottom_actions").assertExists()
        composeRule.onNodeWithTag("ai_translate_loaded_subtitle_button").assertExists()
        val translateTop = composeRule.onNodeWithTag("ai_translate_loaded_subtitle_button").fetchSemanticsNode().boundsInRoot.top
        val startTop = composeRule.onNodeWithTag("start_encoding_button").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Expected Translate Loaded ($translateTop) above Start Encode ($startTop)", translateTop < startTop)

        // Collapsing Auto-Subtitle menu hides the pinned buttons while keeping Start Encode visible
        composeRule.onNodeWithTag("ai_subtitle_studio_header").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_pinned_bottom_actions").assertDoesNotExist()
        composeRule.onNodeWithTag("start_encoding_button").assertExists()
    }

    @Test
    fun twoPassAbrDefaultsToSlowPresetWhileCrfKeepsFastPreset() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        vm.setMediaInfoForTests(sampleMedia())

        vm.selectMode(com.editerya.domain.ProcessingMode.CUSTOM_SIZE)
        assertEquals(com.editerya.domain.PresetOption.SLOW, vm.uiState.value.activeConfig?.preset)

        vm.selectMode(com.editerya.domain.ProcessingMode.DISCORD_20MB)
        assertEquals(com.editerya.domain.PresetOption.SLOW, vm.uiState.value.activeConfig?.preset)

        vm.selectMode(com.editerya.domain.ProcessingMode.WHATSAPP_100MB)
        assertEquals(com.editerya.domain.PresetOption.SLOW, vm.uiState.value.activeConfig?.preset)

        vm.selectMode(com.editerya.domain.ProcessingMode.GMAIL_25MB)
        assertEquals(com.editerya.domain.PresetOption.SLOW, vm.uiState.value.activeConfig?.preset)

        vm.selectMode(com.editerya.domain.ProcessingMode.VIDEO_ONLY_CRF)
        assertEquals(com.editerya.domain.PresetOption.FAST, vm.uiState.value.activeConfig?.preset)

        vm.selectMode(com.editerya.domain.ProcessingMode.VIDEO_AND_AUDIO_CRF)
        assertEquals(com.editerya.domain.PresetOption.FAST, vm.uiState.value.activeConfig?.preset)
    }

    @Test
    fun liveTurboSizeSamplerReadsDirectAndSplitAudioFirstTempFiles() {
        val dir = java.io.File(
            ApplicationProvider.getApplicationContext<Application>().cacheDir,
            "turbo_size_test_${System.currentTimeMillis()}"
        ).apply { mkdirs() }
        try {
            val finalOut = java.io.File(dir, "turbo_final.mp4")
            // 1) Empty / non-existent direct output + split Audio-First temp files -> sums latest video + audio KB
            val videoOnly = java.io.File(dir, "video_only_1.mp4").apply { writeBytes(ByteArray(300 * 1024)) }
            val audioFirst = java.io.File(dir, "audio_first_1.m4a").apply { writeBytes(ByteArray(120 * 1024)) }
            assertEquals(
                420L,
                com.editerya.service.EncodingForegroundService.sampleLiveTurboSizeKb(finalOut)
            )
            // 2) Once direct output file is populated, returns direct output KB
            finalOut.writeBytes(ByteArray(512 * 1024))
            assertEquals(
                512L,
                com.editerya.service.EncodingForegroundService.sampleLiveTurboSizeKb(finalOut)
            )
            videoOnly.delete()
            audioFirst.delete()
            finalOut.delete()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun twoPassSummaryCardShowsInlineMediaCodecBitrateCaptionAndStrict700kGuard() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val media4k = sampleMedia().copy(width = 3840, height = 2160, durationSec = 30.0, fps = 30.0)
        vm.setMediaInfoForTests(media4k)
        vm.selectMode(com.editerya.domain.ProcessingMode.DISCORD_20MB)
        val config = vm.uiState.value.activeConfig!!

        assertEquals(com.editerya.domain.PresetOption.SLOW, config.preset)
        assertEquals(com.editerya.domain.ResolutionOption.P1080, config.resolution)

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    com.editerya.ui.screens.ModeConfigScreen(
                        media = media4k,
                        config = config,
                        capabilities = com.editerya.domain.EncoderCapabilities(probed = true),
                        validationError = null,
                        viewModel = vm,
                        isActiveStage = true,
                        onStartClick = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        // Inline MediaCodec bitrate caption appears inside TwoPassTargetSummaryCard
        composeRule.onNodeWithTag("two_pass_mediacodec_bitrate_caption").assertExists()
        // Smart recommendation banner uses smart label copy ("1080p"), never misleading "700k altına"
        composeRule.onNodeWithTag("recommend_30fps_720p_banner").assertExists()
        composeRule.onNodeWithText("700k", substring = true).assertDoesNotExist()
    }

    @Test
    fun processingScreenShowsSeparateTurboH264WarningDialogWhenAdvicePresent() {
        val runningState = com.editerya.domain.EncodingState.Running(
            modeTitle = "Discord",
            outputFileName = "clip_4k_20MB.mp4",
            passIndex = 1,
            totalPasses = 2,
            statusMessage = "1. geçiş",
            currentTimeSec = 10.0,
            totalDurationSec = 60.0,
            percent = 16,
            speed = "1.20x",
            sizeKb = 0L,
            logs = emptyList(),
            summaryBanner = "H.264 8-bit · 4K · AAC 128k",
            videoSpecsSummary = "H.264 8-bit · 4K · AAC 128k",
            presetLabel = "Slow",
            isHardwareTurbo = false,
            canSwitchToTurbo = true
        )
        val advice = MainViewModel.TurboH264HwLimitAdvice(
            resLabel = "4K",
            videoBitrateKbps = 1200,
            stepDownResolution = com.editerya.domain.ResolutionOption.P1080
        )
        var plainTurboCount = 0
        var lastOverrideCodec: com.editerya.domain.VideoCodecOption? = null
        var lastOverrideRes: com.editerya.domain.ResolutionOption? = null

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    com.editerya.ui.screens.ProcessingScreen(
                        state = runningState,
                        isActiveStage = true,
                        onCancel = {},
                        onSwitchToTurbo = { plainTurboCount++ },
                        turboH264LimitAdvice = advice,
                        onSwitchToTurboWithOverride = { c, r ->
                            lastOverrideCodec = c
                            lastOverrideRes = r
                        },
                        onOpenOutput = {},
                        onShareOutput = {},
                        onDoneReturnHome = {},
                        onRetryEdit = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Step 1: Classic "Acelem Var" dialog opens cleanly without the H.264 warning yet
        composeRule.onNodeWithTag("in_a_hurry_turbo_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("turbo_confirm_yes_button").assertExists()
        composeRule.onNodeWithTag("turbo_h264_hw_limit_dialog").assertDoesNotExist()

        // Step 2: Confirming "Hızlandır" opens the separate H.264 hardware limit warning dialog instead of launching directly
        composeRule.onNodeWithTag("turbo_confirm_yes_button").performClick()
        composeRule.waitForIdle()
        assertEquals(0, plainTurboCount)
        composeRule.onNodeWithTag("turbo_h264_hw_limit_dialog").assertExists()
        composeRule.onNodeWithTag("turbo_h264_warn_stepdown_button").assertExists()
        composeRule.onNodeWithTag("turbo_h264_warn_h265_button").assertExists()
        composeRule.onNodeWithTag("turbo_h264_warn_proceed_anyway_button").assertExists()

        // Step-down resolution button must appear ABOVE H.265 button with "çözünürlük" label
        val stepDownBounds = composeRule.onNodeWithTag("turbo_h264_warn_stepdown_button").fetchSemanticsNode().boundsInRoot
        val h265Bounds = composeRule.onNodeWithTag("turbo_h264_warn_h265_button").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected step-down button (${stepDownBounds.top}) above H.265 button (${h265Bounds.top})",
            stepDownBounds.top < h265Bounds.top
        )
        composeRule.onNodeWithText("1080p çözünürlük ile Hızlandır").assertExists()
        listOf("4K", "2K", "1080p", "720p", "480p").forEach { resTag ->
            assertEquals("$resTag çözünürlük ile Hızlandır", TurkishStrings.switchToResAction(resTag))
        }
        val trBody = TurkishStrings.warn4kH264HwLimitText("4K", 1200)
        assertTrue(trBody.contains("boyutu taşabilir"))
        assertTrue(trBody.contains("bulanıklaşma"))
        assertTrue(trBody.indexOf("alt çözünürlük") < trBody.indexOf("H.265 ile"))

        // Step 3: Choosing safe step-down triggers resolution override (P1080) cleanly
        composeRule.onNodeWithTag("turbo_h264_warn_stepdown_button").performClick()
        composeRule.waitForIdle()
        assertNull(lastOverrideCodec)
        assertEquals(com.editerya.domain.ResolutionOption.P1080, lastOverrideRes)
        composeRule.onNodeWithTag("turbo_h264_hw_limit_dialog").assertDoesNotExist()

        // Step 4: Re-open and choose H.265 override
        composeRule.onNodeWithTag("in_a_hurry_turbo_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("turbo_confirm_yes_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("turbo_h264_warn_h265_button").performClick()
        composeRule.waitForIdle()
        assertEquals(com.editerya.domain.VideoCodecOption.H265, lastOverrideCodec)
        assertNull(lastOverrideRes)

        // Step 5: Re-open and choose "Yine de Hızlandır" -> invokes plain onSwitchToTurbo()
        composeRule.onNodeWithTag("in_a_hurry_turbo_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("turbo_confirm_yes_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("turbo_h264_warn_proceed_anyway_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, plainTurboCount)
    }
}
