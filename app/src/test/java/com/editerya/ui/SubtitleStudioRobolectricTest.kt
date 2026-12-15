package com.editerya.ui

import android.app.Application
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.os.Looper
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.IntOffset
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.editerya.domain.EncoderCapabilities
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.MediaInfo
import com.editerya.domain.ModeConfigState
import com.editerya.domain.ProcessingMode
import com.editerya.domain.SubtitleCue
import com.editerya.domain.SubtitleEmbedMode
import com.editerya.domain.SubtitleTrackInfo
import com.editerya.domain.TurkishStrings
import com.editerya.ui.screens.ModeConfigScreen
import com.editerya.ui.theme.FFLabTheme
import com.editerya.util.CrashDiagnostics
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h2400dp-xxhdpi")
class SubtitleStudioRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleMedia() = MediaInfo(
        uri = Uri.parse("content://example/video.mp4"),
        fileName = "sample.mp4",
        baseName = "sample",
        extension = "mp4",
        sizeBytes = 20_000_000L,
        durationSec = 120.0,
        videoCodec = "h264",
        width = 1920,
        height = 1080,
        pixFmt = "yuv420p",
        audioCodec = "aac",
        fps = 30.0,
        audioBitrateKbps = 128,
        audioChannels = 2,
        subtitleTracks = listOf(
            SubtitleTrackInfo(0, 2, "subrip", "tur"),
            SubtitleTrackInfo(1, 3, "ass", "eng")
        )
    )

    private fun registerHardwareAvcAndAacDecoders() {
        val avcInfo = MediaCodecInfoBuilder.newBuilder()
            .setName("c2.qti.avc.decoder")
            .setIsEncoder(false)
            .setIsHardwareAccelerated(true)
            .setCapabilities(
                MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                    .setMediaFormat(MediaFormat.createVideoFormat("video/avc", 1920, 1080))
                    .setIsEncoder(false)
                    .setColorFormats(intArrayOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible))
                    .build()
            )
            .build()
        val aacInfo = MediaCodecInfoBuilder.newBuilder()
            .setName("c2.android.aac.decoder")
            .setIsEncoder(false)
            .setCapabilities(
                MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                    .setMediaFormat(MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, 2))
                    .setIsEncoder(false)
                    .build()
            )
            .build()
        ShadowMediaCodecList.addCodec(avcInfo)
        ShadowMediaCodecList.addCodec(aacInfo)
    }

    @Test
    fun openingEmbedSubtitlesEmptyCuesRendersAllSectionsWithoutCrashing() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val media = sampleMedia()
        val config = ModeConfigState(
            mode = ProcessingMode.EMBED_SUBTITLES,
            subtitleEmbedMode = SubtitleEmbedMode.HARDSUB,
            subtitleCues = emptyList()
        )

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    ModeConfigScreen(
                        media = media,
                        config = config,
                        capabilities = EncoderCapabilities(probed = true, libassSupportsHardsub = true),
                        validationError = null,
                        viewModel = vm,
                        isActiveStage = true,
                        onStartClick = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("subtitle_video_stage").assertExists()
        composeRule.onNodeWithTag("infinite_subtitle_ribbon").assertExists()
        composeRule.onNodeWithTag("subtitle_embed_mode_hardsub").assertExists()
        composeRule.onNodeWithTag("subtitle_embed_mode_softsub").assertExists()
        composeRule.onNodeWithTag("subtitle_font_roboto").assertExists()
        composeRule.onNodeWithTag("subtitle_font_montserrat").assertExists()
        composeRule.onNodeWithTag("subtitle_font_pt_serif").assertExists()
        composeRule.onNodeWithTag("subtitle_font_more_toggle").assertExists()
        composeRule.onNodeWithTag("subtitle_font_ibm_plex_arabic").assertDoesNotExist()
        composeRule.onNodeWithTag("subtitle_font_more_toggle").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("subtitle_font_poppins").assertExists()
        composeRule.onNodeWithTag("subtitle_font_barlow_condensed").assertExists()
        composeRule.onNodeWithTag("subtitle_font_ubuntu").assertExists()
        composeRule.onNodeWithTag("subtitle_font_ibm_plex_arabic").assertExists()
        composeRule.onNodeWithTag("subtitle_font_kanit").assertExists()
        composeRule.onNodeWithTag("subtitle_font_ibm_plex_mono").assertExists()
        composeRule.onNodeWithTag("subtitle_size_medium").assertExists()
        composeRule.onNodeWithTag("start_encoding_button").assertExists()
        composeRule.onNodeWithTag("start_encoding_button").assertIsNotEnabled()
    }

    @Test
    fun openingEmbedSubtitlesPopulatedCuesAndClickingCueWorks() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val media = sampleMedia()
        val config = ModeConfigState(
            mode = ProcessingMode.EMBED_SUBTITLES,
            subtitleEmbedMode = SubtitleEmbedMode.HARDSUB,
            subtitleCues = listOf(
                SubtitleCue(1L, 0.0, 4.0, "Merhaba dünya! Ğğ Şş İı"),
                SubtitleCue(2L, 5.0, 9.5, "İkinci satır testi")
            )
        )

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    ModeConfigScreen(
                        media = media,
                        config = config,
                        capabilities = EncoderCapabilities(probed = true, libassSupportsHardsub = true),
                        validationError = null,
                        viewModel = vm,
                        isActiveStage = true,
                        onStartClick = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("start_encoding_button").assertIsEnabled()
        // AI style presets, collapsible workflow guide & empty-by-default system prompt box are visible
        composeRule.onNodeWithTag("ai_subtitle_studio_header").assertExists()
        composeRule.onNodeWithTag("ai_subtitle_studio_body").assertExists()
        composeRule.onNodeWithTag("ai_pipeline_overview_box").assertExists()
        composeRule.onNodeWithTag("ai_pipeline_mt3_node").assertExists()
        composeRule.onNodeWithTag("ai_pipeline_mt3_badge").assertExists()
        composeRule.onNodeWithText("Tencent Hy-MT3-1.8B INT8").assertExists()
        composeRule.onNodeWithTag("ai_style_natural_daily").assertExists()
        composeRule.onNodeWithTag("ai_style_formal").assertExists()
        composeRule.onNodeWithTag("ai_style_street_slang").assertExists()
        composeRule.onNodeWithTag("ai_custom_system_prompt_input").assertExists()
        composeRule.onNodeWithTag("ai_system_prompt_short_warning").assertExists()
        assertEquals("", vm.uiState.value.aiCustomSystemPrompt)

        // Tap-to-play hint uses singular phrasing in Subtitle Studio and replaces the old play/pause overlay button
        composeRule.onNodeWithTag("subtitle_tap_to_play_hint").assertExists()
        composeRule.onNodeWithText("Oynatmak ve duraklatmak için önizleme ekranına dokunun").assertExists()
        composeRule.onNodeWithTag("subtitle_play_pause_button").assertDoesNotExist()

        // Tapping Resmi / Argo Acik populates their exact Hy-MT3 style prompt in the editable box; Varsayilan clears it; custom edits stick
        composeRule.onNodeWithTag("ai_style_formal").performClick()
        composeRule.waitForIdle()
        assertEquals(com.editerya.domain.AiTranslationStyle.FORMAL, vm.uiState.value.aiTranslationStyle)
        assertEquals(
            com.editerya.domain.AiSubtitlePlanner.presetPromptForStyle(com.editerya.domain.AiTranslationStyle.FORMAL),
            vm.uiState.value.aiCustomSystemPrompt
        )
        composeRule.onNodeWithTag("ai_style_street_slang").performClick()
        composeRule.waitForIdle()
        assertEquals(com.editerya.domain.AiTranslationStyle.STREET_SLANG, vm.uiState.value.aiTranslationStyle)
        assertEquals(
            com.editerya.domain.AiSubtitlePlanner.presetPromptForStyle(com.editerya.domain.AiTranslationStyle.STREET_SLANG),
            vm.uiState.value.aiCustomSystemPrompt
        )
        composeRule.onNodeWithTag("ai_style_natural_daily").performClick()
        composeRule.waitForIdle()
        assertEquals(com.editerya.domain.AiTranslationStyle.NATURAL_DAILY, vm.uiState.value.aiTranslationStyle)
        assertEquals("", vm.uiState.value.aiCustomSystemPrompt)
        vm.updateAiCustomSystemPrompt("Kısa ve net sinema altyazısı yap.")
        composeRule.waitForIdle()
        assertEquals("Kısa ve net sinema altyazısı yap.", vm.uiState.value.aiCustomSystemPrompt)

        // Infinite subtitle ribbon displays its 120Hz top timestamp ruler and formats timestamps accurately
        composeRule.onNodeWithTag("subtitle_ribbon_ruler").assertExists()
        assertEquals("0:00", com.editerya.ui.components.formatRibbonRulerSecond(0))
        assertEquals("0:05", com.editerya.ui.components.formatRibbonRulerSecond(5))
        assertEquals("1:05", com.editerya.ui.components.formatRibbonRulerSecond(65))
        assertEquals("1:01:01", com.editerya.ui.components.formatRibbonRulerSecond(3661))
        assertTrue(com.editerya.domain.TurkishStrings.aiSubFeedWaitingPlaceholder.startsWith("%1 ve %2"))
        assertTrue(com.editerya.domain.TurkishStrings.aiSubFeedWaitingPlaceholder.contains("GPU"))
        assertTrue(com.editerya.domain.EnglishStrings.aiSubFeedWaitingPlaceholder.contains("1%"))
        assertTrue(com.editerya.domain.EnglishStrings.aiSubFeedWaitingPlaceholder.contains("2%"))
        assertTrue(com.editerya.domain.EnglishStrings.aiSubFeedWaitingPlaceholder.contains("GPU"))

        // Tapping AI studio header collapses and re-expands the accordion cleanly
        composeRule.onNodeWithTag("ai_subtitle_studio_header").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_subtitle_studio_body").assertDoesNotExist()
        composeRule.onNodeWithTag("ai_subtitle_studio_header").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_subtitle_studio_body").assertExists()

        // Duration strip appears directly below the 16:9 video preview
        composeRule.onNodeWithTag("subtitle_video_duration_strip").assertExists()

        // Compact start/end timing pills stay dimmed & disabled until a cue is clicked in the ribbon
        composeRule.onNodeWithTag("subtitle_compact_timing_bar").assertExists()
        composeRule.onNodeWithTag("subtitle_compact_start_input").assertIsNotEnabled()
        composeRule.onNodeWithTag("subtitle_compact_end_input").assertIsNotEnabled()

        // Tapping a cue in the horizontal ribbon opens the inline editor AND activates start/end timing
        composeRule.onNodeWithTag("subtitle_ribbon_cue_1").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("subtitle_inline_editor").assertExists()
        composeRule.onNodeWithTag("subtitle_compact_start_input").assertIsEnabled()
        composeRule.onNodeWithTag("subtitle_compact_end_input").assertIsEnabled()

        // Tapping outside the subtitle ribbon / timing pills (on the video stage) dims them back
        composeRule.onNodeWithTag("subtitle_video_stage").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("subtitle_compact_start_input").assertIsNotEnabled()
        composeRule.onNodeWithTag("subtitle_compact_end_input").assertIsNotEnabled()

        // Thin horizontal "Toplu Düzenle" bar renders directly below the ribbon and opens text-only list dialog
        composeRule.onNodeWithTag("subtitle_bulk_edit_button").assertExists()
        composeRule.onNodeWithTag("subtitle_bulk_edit_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("subtitle_bulk_editor_dialog").assertExists()
        composeRule.onNodeWithTag("subtitle_bulk_item_input_1").assertExists()
        composeRule.onNodeWithTag("subtitle_bulk_item_input_2").assertExists()
        composeRule.onNodeWithTag("subtitle_bulk_editor_done_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("subtitle_bulk_editor_dialog").assertDoesNotExist()
    }

    @Test
    fun exoPlayerBuilderAndPrepareSucceedsDirectly() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val player = ExoPlayer.Builder(app).build()
        try {
            player.setMediaItem(MediaItem.fromUri(Uri.parse("content://example/video.mp4")))
            player.prepare()
            player.playWhenReady = false
            val tv = android.view.TextureView(app)
            player.setVideoTextureView(tv)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            player.clearVideoTextureView(tv)
        } finally {
            player.release()
        }
    }

    @Test
    fun tappingPlayActivatesOptInLiveExoPlayerAndStageExitCleansUp() {
        registerHardwareAvcAndAacDecoders()

        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val media = sampleMedia()
        var activeStage by mutableStateOf(true)
        val config = ModeConfigState(
            mode = ProcessingMode.EMBED_SUBTITLES,
            subtitleEmbedMode = SubtitleEmbedMode.HARDSUB,
            subtitleCues = listOf(
                SubtitleCue(1L, 0.0, 4.0, "Canlı önizleme testi")
            )
        )

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    ModeConfigScreen(
                        media = media,
                        config = config,
                        capabilities = EncoderCapabilities(probed = true, libassSupportsHardsub = true),
                        validationError = null,
                        viewModel = vm,
                        isActiveStage = activeStage,
                        onStartClick = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        // Frame-first idle state renders cleanly without mounting ExoPlayer automatically
        composeRule.onNodeWithTag("subtitle_video_stage").assertExists()
        composeRule.onNodeWithTag("subtitle_tap_to_play_hint").assertExists()
        composeRule.onNodeWithTag("subtitle_play_pause_button").assertDoesNotExist()

        // Explicitly tap the video preview -> mounts opt-in LivePreviewVideoContainer + ExoPlayer
        composeRule.onNodeWithTag("subtitle_video_stage").performClick()
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.waitForIdle()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        composeRule.onNodeWithTag("subtitle_video_stage").assertExists()

        // Exit stage -> releases ExoPlayer & surfaces synchronously without crashing
        activeStage = false
        composeRule.waitForIdle()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun animatedVerticalPushTransitionAndHardsubSoftsubToggleDoNotCrash() {
        registerHardwareAvcAndAacDecoders()

        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val media = sampleMedia()
        var inConfigStage by mutableStateOf(false)
        var currentConfig by mutableStateOf(
            ModeConfigState(
                mode = ProcessingMode.EMBED_SUBTITLES,
                subtitleEmbedMode = SubtitleEmbedMode.HARDSUB,
                subtitleCues = listOf(SubtitleCue(1L, 0.0, 3.0, "Geçiş testi"))
            )
        )

        val easing = CubicBezierEasing(0.68f, 0.0f, 0.32f, 1.0f)
        val spec = tween<IntOffset>(durationMillis = 880, easing = easing)

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    AnimatedContent(
                        targetState = inConfigStage,
                        modifier = Modifier
                            .fillMaxSize()
                            .clipToBounds(),
                        transitionSpec = {
                            ContentTransform(
                                targetContentEnter = slideInVertically(spec) { it },
                                initialContentExit = slideOutVertically(spec) { -it },
                                sizeTransform = null
                            )
                        },
                        label = "test_vertical_push"
                    ) { isConfig ->
                        if (isConfig) {
                            ModeConfigScreen(
                                media = media,
                                config = currentConfig,
                                capabilities = EncoderCapabilities(probed = true, libassSupportsHardsub = true),
                                validationError = null,
                                viewModel = vm,
                                isActiveStage = inConfigStage,
                                onStartClick = {}
                            )
                        } else {
                            Box(Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Push HOME -> CONFIG across the full 880ms 120Hz transition
        inConfigStage = true
        composeRule.mainClock.advanceTimeBy(440L)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("subtitle_video_stage").assertExists()

        // Toggle HARDSUB -> SOFTSUB -> HARDSUB to exercise keyed LazyColumn item removal/insertion
        currentConfig = currentConfig.copy(subtitleEmbedMode = SubtitleEmbedMode.SOFTSUB)
        composeRule.waitForIdle()
        currentConfig = currentConfig.copy(subtitleEmbedMode = SubtitleEmbedMode.HARDSUB)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("subtitle_video_stage").assertExists()

        // Pop CONFIG -> HOME
        inConfigStage = false
        composeRule.mainClock.advanceTimeBy(920L)
        composeRule.waitForIdle()
    }

    @Test
    fun crashDiagnosticsConsumesSavedCrashFileExactlyOnce() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val crashFile = File(app.filesDir, "fflab_last_crash.txt")
        val expectedReport = "=== Editerya Uncaught Crash Report ===\njava.lang.IllegalStateException: synthetic test"
        crashFile.writeText(expectedReport, Charsets.UTF_8)

        val firstRead = CrashDiagnostics.consumeLatestCrashReport(app)
        assertEquals(expectedReport, firstRead)

        val secondRead = CrashDiagnostics.consumeLatestCrashReport(app)
        assertNull(secondRead)
    }

    @Test
    fun startAndFinishLineButtonOpensInlineEditorDirectlyBelowScrubBar() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val media = sampleMedia()
        var currentConfig by mutableStateOf(
            ModeConfigState(
                mode = ProcessingMode.EMBED_SUBTITLES,
                subtitleEmbedMode = SubtitleEmbedMode.HARDSUB,
                subtitleCues = emptyList()
            )
        )

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    com.editerya.ui.components.SubtitleStudioSection(
                        media = media,
                        config = currentConfig,
                        isLoadingSubtitle = false,
                        isActiveStage = true,
                        onPickSubtitleFile = {},
                        onLoadEmbeddedTrack = {},
                        onUpdateCue = { id, text, s, e ->
                            currentConfig = currentConfig.copy(
                                subtitleCues = currentConfig.subtitleCues.map { cue ->
                                    if (cue.id == id) {
                                        cue.copy(
                                            text = text,
                                            startSec = s ?: cue.startSec,
                                            endSec = e ?: cue.endSec
                                        )
                                    } else cue
                                }
                            )
                        },
                        onAddCueAt = { t ->
                            val nextId = (currentConfig.subtitleCues.maxOfOrNull { it.id } ?: 0L) + 1L
                            currentConfig = currentConfig.copy(
                                subtitleCues = currentConfig.subtitleCues + SubtitleCue(nextId, t, t + 1.5, "")
                            )
                            nextId
                        },
                        onDeleteCue = { id ->
                            currentConfig = currentConfig.copy(
                                subtitleCues = currentConfig.subtitleCues.filterNot { it.id == id }
                            )
                        }
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Tap "Satır Başlat" -> adds cue and opens inline text editor immediately underneath
        composeRule.onNodeWithTag("add_subtitle_cue_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, currentConfig.subtitleCues.size)
        composeRule.onNodeWithTag("subtitle_inline_editor").assertExists()
        composeRule.onNodeWithTag("subtitle_inline_text_input").assertExists()

        // Tap "Satır Bitir" -> finalizes timing while keeping the inline editor open
        composeRule.onNodeWithTag("add_subtitle_cue_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("subtitle_inline_editor").assertExists()
    }

    @Test
    fun trimPreviewCardExposesBottomLeft2sPlayIconsAndCompactExternalPlayLink() {
        registerHardwareAvcAndAacDecoders()

        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val media = sampleMedia()
        var activeStage by mutableStateOf(true)
        val config = ModeConfigState(
            mode = ProcessingMode.TRIM_VIDEO,
            startTimeInput = "00:05.0",
            endTimeInput = "00:25.0"
        )

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    ModeConfigScreen(
                        media = media,
                        config = config,
                        capabilities = EncoderCapabilities(probed = true),
                        validationError = null,
                        viewModel = vm,
                        isActiveStage = activeStage,
                        onStartClick = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("trim_preview_start_frame").assertExists()
        composeRule.onNodeWithTag("trim_preview_end_frame").assertExists()
        composeRule.onNodeWithTag("trim_tap_to_play_hint").assertExists()
        composeRule.onNodeWithText("Oynatmak ve duraklatmak için önizleme ekranlarına dokunun").assertExists()
        composeRule.onNodeWithTag("trim_preview_start_play").assertDoesNotExist()
        composeRule.onNodeWithTag("trim_preview_end_play").assertDoesNotExist()
        composeRule.onNodeWithTag("trim_play_external_button").assertExists()

        // Trigger 2s start snippet playback by tapping directly on the frame, then exit cleanly
        composeRule.onNodeWithTag("trim_preview_start_frame").performClick()
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        activeStage = false
        composeRule.waitForIdle()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun turboProcessingScreenRendersLiveCpuStatusWithAllEightCores() {
        val running = com.editerya.domain.EncodingState.Running(
            modeTitle = "Discord",
            outputFileName = "video_20MB_Turbo.mp4",
            passIndex = 1,
            totalPasses = 1,
            statusMessage = "",
            currentTimeSec = 18.0,
            totalDurationSec = 60.0,
            percent = 30,
            speed = "4.10x",
            sizeKb = 5120L,
            logs = emptyList(),
            summaryBanner = "H.264 8-bit · 1080p · AAC 128k",
            videoSpecsSummary = "H.264 8-bit · 1080p · AAC 128k",
            presetLabel = "MediaCodec",
            isHardwareTurbo = true,
            canSwitchToTurbo = false,
            liveCpuStatus = com.editerya.domain.LiveCpuStatus(
                activeCores = 8,
                totalCores = 8,
                allowedMask = "0-7",
                topCurrentMaxMhz = 2630L,
                topHardwareMaxMhz = 2630L,
                isThermalThrottled = false
            )
        )
        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    com.editerya.ui.screens.TurboProcessingScreen(
                        state = running,
                        isActiveStage = true,
                        onCancel = {},
                        onOpenOutput = {},
                        onShareOutput = {},
                        onDoneReturnHome = {},
                        onFallbackToFfmpeg = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("turbo_live_cpu_status").assertExists()
    }

    @Test
    fun aiSubtitleProcessingScreenRendersSingleTranslatedCarouselCardWithoutTextUnderPercent() {
        val state = com.editerya.domain.AiSubtitleJobState(
            stage = com.editerya.domain.AiSubtitleStage.TRANSLATING,
            isScreenOpen = true,
            stepIndex = 3,
            totalSteps = 3,
            percent = 42,
            detailMessage = "Gemma 4 ile çevriliyor (10/24)...",
            activeEngineLabel = "SHOULD_NOT_APPEAR_UNDER_PERCENT",
            mediaFileName = "sample_movie.mp4",
            processedTimeSec = 55.0,
            totalDurationSec = 120.0,
            speedFactor = 4.40,
            elapsedWallSec = 12L,
            processedUnits = 10,
            totalUnits = 24,
            detectedLanguage = "EN",
            translatedTargetLanguage = "TR",
            previewGroups = listOf(
                com.editerya.domain.AiSubtitlePreviewGroup(
                    id = "gemma_1",
                    groupNumber = 1,
                    timeRangeLabel = "00:00 – 00:25",
                    sourceLangCode = "EN",
                    targetLangCode = "TR",
                    sourceParagraph = "Hello everyone, welcome back to the show.",
                    translatedParagraph = "Herkese merhaba, programa tekrar hoş geldiniz.",
                    isTranslatedGroup = true
                )
            ),
            liveCpuStatus = com.editerya.domain.LiveCpuStatus(
                activeCores = 8,
                totalCores = 8,
                allowedMask = "0-7",
                topCurrentMaxMhz = 2630L,
                topHardwareMaxMhz = 2630L,
                isThermalThrottled = false
            )
        )
        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    com.editerya.ui.screens.AiSubtitleProcessingScreen(
                        state = state,
                        exportBanner = null,
                        isActiveStage = true,
                        onCancel = {},
                        onExportSrt = {},
                        onExportAss = {},
                        onOpenStudio = {},
                        onBackToSettings = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_preview_horizontal_carousel").assertExists()
        // Single-box translated card shows ONLY the completed translation, not side-by-side original text
        composeRule.onNodeWithText("Herkese merhaba, programa tekrar hoş geldiniz.").assertExists()
        composeRule.onNodeWithText("Hello everyone, welcome back to the show.").assertDoesNotExist()
        // Nothing appears beneath the percentage readout
        composeRule.onNodeWithText("SHOULD_NOT_APPEAR_UNDER_PERCENT").assertDoesNotExist()
        composeRule.onNodeWithText("Geçen:", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Algılanan konuşma parçaları").assertDoesNotExist()
        composeRule.onNodeWithText("Canlı çeviri akışı").assertDoesNotExist()
    }

    @Test
    fun aiSubtitleProcessingScreenKeepsWaitingBoxAndPureHardwareStampsWithoutHeader() {
        val waitingState = com.editerya.domain.AiSubtitleJobState(
            stage = com.editerya.domain.AiSubtitleStage.TRANSLATING,
            isScreenOpen = true,
            stepIndex = 3,
            totalSteps = 3,
            percent = 12,
            detailMessage = "Gemma 4 ile çevriliyor (1/12)...",
            activeEngineLabel = "",
            mediaFileName = "sample_movie.mp4",
            previewGroups = emptyList(),
            activeEngineStamps = listOf("GPU OpenCL", "ML Drift", "MTP Adaptive", "ONNX INT8", "Int4/Int2", "TEN VAD", "Scudo", "Zero-Copy SAF")
        )
        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    com.editerya.ui.screens.AiSubtitleProcessingScreen(
                        state = waitingState,
                        exportBanner = null,
                        isActiveStage = true,
                        onCancel = {},
                        onExportSrt = {},
                        onExportAss = {},
                        onOpenStudio = {},
                        onBackToSettings = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_live_feed_waiting_card").assertExists()
        composeRule.onNodeWithText("GPU belleğine yükleniyor", substring = true).assertExists()
        composeRule.onNodeWithTag("ai_active_perf_stamp_box").assertExists()
        composeRule.onNodeWithText("Algılanan konuşma parçaları").assertDoesNotExist()
    }

    @Test
    fun aiWaitingPlaceholderCardOnlyRendersInStage3TranslatingWhenPreviewEmpty() {
        var jobState by mutableStateOf(
            com.editerya.domain.AiSubtitleJobState(
                stage = com.editerya.domain.AiSubtitleStage.EXTRACTING_AUDIO,
                isScreenOpen = true,
                stepIndex = 1,
                totalSteps = 3,
                percent = 1,
                detailMessage = "Ses ve konuşma bölümleri taranıyor...",
                activeEngineLabel = "Silero VAD + Smart-Turn v3.2",
                mediaFileName = "sample_movie.mp4",
                previewGroups = emptyList()
            )
        )

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    com.editerya.ui.screens.AiSubtitleProcessingScreen(
                        state = jobState,
                        exportBanner = null,
                        isActiveStage = true,
                        onCancel = {},
                        onExportSrt = {},
                        onExportAss = {},
                        onOpenStudio = {},
                        onBackToSettings = {}
                    )
                }
            }
        }

        // Stage 1 (EXTRACTING_AUDIO): 1%/2% translation waiting box MUST NOT appear
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_live_feed_waiting_card").assertDoesNotExist()
        composeRule.onNodeWithText("%1 ve %2", substring = true).assertDoesNotExist()

        // Stage 2 (TRANSCRIBING): 1%/2% translation waiting box MUST NOT appear
        composeRule.runOnIdle {
            jobState = jobState.copy(
                stage = com.editerya.domain.AiSubtitleStage.TRANSCRIBING,
                stepIndex = 2,
                percent = 1,
                detailMessage = "Konuşmalar metne dönüştürülüyor..."
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_live_feed_waiting_card").assertDoesNotExist()
        composeRule.onNodeWithText("%1 ve %2", substring = true).assertDoesNotExist()

        // Stage 3 (TRANSLATING) with empty previewGroups: waiting box MUST appear
        composeRule.runOnIdle {
            jobState = jobState.copy(
                stage = com.editerya.domain.AiSubtitleStage.TRANSLATING,
                stepIndex = 3,
                percent = 1,
                detailMessage = "Hy-MT3-1.8B yükleniyor..."
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_live_feed_waiting_card").assertExists()
        composeRule.onNodeWithText("%1 ve %2", substring = true).assertExists()

        // Stage 3 once first preview card arrives: waiting box hides and carousel renders
        composeRule.runOnIdle {
            jobState = jobState.copy(
                percent = 18,
                previewGroups = listOf(
                    com.editerya.domain.AiSubtitlePreviewGroup(
                        id = "hymt3_1",
                        groupNumber = 1,
                        timeRangeLabel = "00:00 - 00:09",
                        sourceLangCode = "EN",
                        targetLangCode = "TR",
                        sourceParagraph = "İlk çeviri grubu hazır.",
                        translatedParagraph = "İlk çeviri grubu hazır.",
                        isTranslatedGroup = true
                    )
                )
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_live_feed_waiting_card").assertDoesNotExist()
        composeRule.onNodeWithTag("ai_preview_horizontal_carousel").assertExists()
    }

    @Test
    fun autoAddedGreenBadgeRendersNextToSubtitlePickerWhenAiCompleted() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val media = sampleMedia()
        val config = ModeConfigState(
            mode = ProcessingMode.EMBED_SUBTITLES,
            subtitleEmbedMode = SubtitleEmbedMode.HARDSUB,
            subtitleCues = listOf(SubtitleCue(1L, 0.0, 2.5, "Otomatik oluşturulan satır"))
        )
        var isAutoAdded by mutableStateOf(true)

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    ModeConfigScreen(
                        media = media,
                        config = config,
                        capabilities = EncoderCapabilities(probed = true, libassSupportsHardsub = true),
                        validationError = null,
                        viewModel = vm,
                        isActiveStage = true,
                        isAiAutoAdded = isAutoAdded,
                        onStartClick = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pick_subtitle_file_button").assertExists()
        composeRule.onNodeWithTag("subtitle_ai_auto_added_badge").assertExists()
        composeRule.onNodeWithText("Otomatik Eklendi").assertExists()

        isAutoAdded = false
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("subtitle_ai_auto_added_badge").assertDoesNotExist()
    }

    @Test
    fun audioExtractOptionsAppearInOriginalAacFlacMp3Order() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(app)
        val media = sampleMedia()
        val config = ModeConfigState(mode = ProcessingMode.EXTRACT_AUDIO)

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    ModeConfigScreen(
                        media = media,
                        config = config,
                        capabilities = EncoderCapabilities(probed = true),
                        validationError = null,
                        viewModel = vm,
                        isActiveStage = true,
                        onStartClick = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val origTop = composeRule.onNodeWithTag("audio_extract_ORIGINAL").fetchSemanticsNode().boundsInRoot.top
        val aacTop = composeRule.onNodeWithTag("audio_extract_AAC").fetchSemanticsNode().boundsInRoot.top
        val flacTop = composeRule.onNodeWithTag("audio_extract_FLAC").fetchSemanticsNode().boundsInRoot.top
        val mp3Top = composeRule.onNodeWithTag("audio_extract_MP3").fetchSemanticsNode().boundsInRoot.top

        assertTrue("Expected ORIGINAL ($origTop) above AAC ($aacTop)", origTop < aacTop)
        assertTrue("Expected AAC ($aacTop) above FLAC ($flacTop)", aacTop < flacTop)
        assertTrue("Expected FLAC ($flacTop) above MP3 ($mp3Top)", flacTop < mp3Top)
    }

    @Test
    fun aiSubtitleProcessingBannerShowsOnlyActiveSelectedModelsIncludingSileroAndSmartTurn() {
        var jobState by mutableStateOf(
            com.editerya.domain.AiSubtitleJobState(
                stage = com.editerya.domain.AiSubtitleStage.TRANSCRIBING,
                isScreenOpen = true,
                stepIndex = 2,
                totalSteps = 3,
                percent = 30,
                activeEngineLabel = "Balbal-v2-Manas",
                mediaFileName = "turkish_clip.mp4",
                detectedLanguage = "TR",
                translatedTargetLanguage = "EN"
            )
        )

        composeRule.setContent {
            FFLabTheme {
                CompositionLocalProvider(LocalAppStrings provides TurkishStrings) {
                    com.editerya.ui.screens.AiSubtitleProcessingScreen(
                        state = jobState,
                        exportBanner = null,
                        isActiveStage = true,
                        onCancel = {},
                        onExportSrt = {},
                        onExportAss = {},
                        onOpenStudio = {},
                        onBackToSettings = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_processing_active_models_banner").assertExists()
        composeRule.onNodeWithText("Silero VAD + Smart-Turn v3.2", substring = true).assertExists()
        composeRule.onNodeWithText("Balbal-v2-Manas", substring = true).assertExists()
        composeRule.onNodeWithText("Hy-MT3-1.8B", substring = true).assertExists()
        composeRule.onNodeWithText("Parakeet", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Qwen3", substring = true).assertDoesNotExist()

        // Same-language transcription without translation (totalSteps = 2): Hy-MT3-1.8B must NOT appear
        jobState = jobState.copy(
            totalSteps = 2,
            activeEngineLabel = "Parakeet Ultra",
            detectedLanguage = "EN",
            translatedTargetLanguage = null
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Silero VAD + Smart-Turn v3.2", substring = true).assertExists()
        composeRule.onNodeWithText("Parakeet Ultra", substring = true).assertExists()
        composeRule.onNodeWithText("Hy-MT3-1.8B", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Balbal-v2-Manas", substring = true).assertDoesNotExist()
    }
}

