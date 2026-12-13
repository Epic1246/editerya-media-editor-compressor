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
}
