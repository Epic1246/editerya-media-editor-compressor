package com.editerya.ui.screens

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.editerya.domain.AudioExtractFormat
import com.editerya.domain.CustomCommandPlan
import com.editerya.domain.CustomFfmpegParser
import com.editerya.domain.EncoderCapabilities
import com.editerya.domain.FfmpegMath
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.MediaInfo
import com.editerya.domain.ModeConfigState
import com.editerya.domain.PendingTurboContinuation
import com.editerya.domain.PresetOption
import com.editerya.domain.ProcessingMode
import com.editerya.domain.RemuxOutputFormat
import com.editerya.domain.SubtitleEmbedMode
import com.editerya.domain.SubtitleParser
import com.editerya.domain.TrimSubMode
import com.editerya.domain.localizedLabel
import com.editerya.domain.localizedTitle
import com.editerya.ui.MainViewModel
import com.editerya.ui.components.AiSubtitlePinnedActionButtons
import com.editerya.ui.components.AudioBitrateSection
import com.editerya.ui.components.AutoFitSingleLineText
import com.editerya.ui.components.CodecAndBitDepthSection
import com.editerya.ui.components.ConfigSectionCard
import com.editerya.ui.components.EditorialPencilSilhouetteBadge
import com.editerya.ui.components.FpsAndResolutionSection
import com.editerya.ui.components.OutputAndCommandPreviewCard
import com.editerya.ui.components.PresetSection
import com.editerya.ui.components.AiSubtitleStudioCard
import com.editerya.ui.components.SubtitleEmbedModeCard
import com.editerya.ui.components.SubtitleFontAndSizeSection
import com.editerya.ui.components.SubtitleStudioSection
import com.editerya.ui.components.TrimScrubState
import com.editerya.ui.components.TrimSubModeSelector
import com.editerya.ui.components.TrimTimeAndKeyframeSection
import com.editerya.ui.components.TrimVideoPreviewCard
import com.editerya.ui.theme.LocalExtendedColors
import com.editerya.ui.theme.MonoCodeStyle
import com.editerya.ui.theme.MonoLabelStyle
import com.editerya.ui.theme.SpaceGroteskFontFamily

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun ModeConfigScreen(
    media: MediaInfo,
    config: ModeConfigState,
    capabilities: EncoderCapabilities,
    validationError: String?,
    viewModel: MainViewModel,
    pendingTurboContinuation: PendingTurboContinuation? = null,
    isActiveStage: Boolean = true,
    isLoadingSubtitle: Boolean = false,
    isAiAutoAdded: Boolean = false,
    onPlaySourceMedia: () -> Unit = {},
    onPickSubtitleFile: () -> Unit = {},
    onStartAiSubtitleClick: () -> Unit = { viewModel.startAiSubtitleGeneration(translateLoadedSubtitle = false) },
    onStartTranslateLoadedSubtitleClick: () -> Unit = { viewModel.startAiSubtitleGeneration(translateLoadedSubtitle = true) },
    onDownloadAiModelsClick: () -> Unit = { viewModel.downloadRequiredAiModels() },
    onStartClick: () -> Unit
) {
    BackHandler(enabled = isActiveStage) { viewModel.closeConfig() }

    val vmUiState by viewModel.uiState.collectAsStateWithLifecycle()
    val extColors = LocalExtendedColors.current
    val strings = LocalAppStrings.current
    val listState = rememberLazyListState()
    LaunchedEffect(config.mode) {
        if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
            listState.scrollToItem(0)
        }
    }
    val scrollScope = rememberCoroutineScope()
    val downloadBarRequester = remember { BringIntoViewRequester() }
    val handleDownloadAiModelsClick: () -> Unit = {
        onDownloadAiModelsClick()
        scrollScope.launch {
            if (listState.firstVisibleItemIndex > 0) {
                listState.animateScrollToItem(0)
            }
            delay(80L)
            runCatching { downloadBarRequester.bringIntoView() }
        }
    }
    val canStartEncoding = config.mode != ProcessingMode.EMBED_SUBTITLES || config.subtitleCues.isNotEmpty()
    val trimScrubState = remember(media.uri) { TrimScrubState() }
    val customCommandPreviewPlan = remember(media, config.mode, config.customCommandInput, strings) {
        if (config.mode == ProcessingMode.CUSTOM_COMMAND) {
            CustomFfmpegParser.buildPlan(
                rawCommand = config.customCommandInput,
                media = media,
                workDirPath = "",
                defaultOutputFileName = strings.customCmdDefaultOutput,
                inputTokenProvider = { "\$IN" },
                isPreview = true
            )
        } else {
            null
        }
    }
    val outputFileName = remember(media, config, strings, customCommandPreviewPlan) {
        if (config.mode == ProcessingMode.CUSTOM_COMMAND) {
            customCommandPreviewPlan?.primaryFinalOutputName
                ?: if (customCommandPreviewPlan?.isProbeOnly == true) {
                    strings.customCmdProbeOutputPlaceholder
                } else {
                    strings.customCommandOutputPlaceholder
                }
        } else {
            FfmpegMath.computeOutputFileName(media, config, strings)
        }
    }
    val commandPreview = remember(media, config, strings, customCommandPreviewPlan) {
        if (config.mode == ProcessingMode.CUSTOM_COMMAND) {
            customCommandPreviewPlan?.let { CustomFfmpegParser.formatPreview(it) }
                ?.ifBlank { config.customCommandInput.trim() }
                .orEmpty()
        } else {
            val steps = FfmpegMath.buildFfmpegSteps(
                media = media,
                config = config,
                inputTokenProvider = { "\$IN" },
                outputPath = outputFileName,
                passLogPrefix = "\$PASSDIR/ff2pass",
                strings = strings
            )
            FfmpegMath.formatCommandPreview(steps)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = config.mode.localizedTitle(strings),
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = media.fileName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = { viewModel.closeConfig() },
                        modifier = Modifier.testTag("config_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = strings.actionBack
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        bottomBar = {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, extColors.subtleBorder),
                tonalElevation = 4.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    AnimatedVisibility(
                        visible = !validationError.isNullOrBlank(),
                        enter = fadeIn(tween(180)) + expandVertically(tween(200)),
                        exit = fadeOut(tween(140)) + shrinkVertically(tween(180))
                    ) {
                        Row(
                            modifier = Modifier.padding(bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = validationError.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }

                    AnimatedVisibility(
                        visible = config.mode == ProcessingMode.EMBED_SUBTITLES && vmUiState.isAiStudioExpanded,
                        enter = fadeIn(tween(180)) + expandVertically(tween(200)),
                        exit = fadeOut(tween(140)) + shrinkVertically(tween(180))
                    ) {
                        AiSubtitlePinnedActionButtons(
                            media = media,
                            hasLoadedSubtitles = config.subtitleCues.any { it.text.isNotBlank() },
                            uiState = vmUiState,
                            onStartGenerateClick = onStartAiSubtitleClick,
                            onStartTranslateLoadedClick = onStartTranslateLoadedSubtitleClick,
                            onDownloadModelsClick = handleDownloadAiModelsClick,
                            modifier = Modifier
                                .padding(bottom = 8.dp)
                                .testTag("ai_pinned_bottom_actions")
                        )
                    }

                    Button(
                        onClick = onStartClick,
                        enabled = canStartEncoding,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("start_encoding_button"),
                        shape = MaterialTheme.shapes.small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            disabledContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f),
                            disabledContentColor = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.55f)
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = strings.actionStart,
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (pendingTurboContinuation != null &&
                (config.mode == ProcessingMode.VIDEO_ONLY_CRF || config.mode == ProcessingMode.VIDEO_AND_AUDIO_CRF)
            ) {
                item {
                    val targetTitle = pendingTurboContinuation.targetConfig.mode.localizedTitle(strings)
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("turbo_prep_continuation_banner"),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.30f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Bolt,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .padding(top = 2.dp)
                                    .size(20.dp)
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = strings.turboVideoAudioPrepBannerTitle,
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Text(
                                    text = strings.turboVideoAudioPrepBannerBody(targetTitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.88f)
                                )
                            }
                        }
                    }
                }
            }
            when (config.mode) {
                ProcessingMode.DISCORD_20MB,
                ProcessingMode.WHATSAPP_100MB,
                ProcessingMode.GMAIL_25MB,
                ProcessingMode.CUSTOM_SIZE -> {
                    item {
                        TwoPassTargetSummaryCard(
                            media = media,
                            config = config,
                            onTargetMbChange = viewModel::updateTargetMb,
                            onManualDurChange = viewModel::updateManualDuration
                        )
                    }
                    item {
                        CodecAndBitDepthSection(
                            media = media,
                            capabilities = capabilities,
                            selectedCodec = config.codec,
                            selectedBitDepth = config.bitDepth,
                            showCrfBadge = false,
                            onSelectCodec = viewModel::updateCodec,
                            onSelectBitDepth = viewModel::updateBitDepth
                        )
                    }
                    item {
                        val targetMb = when (config.mode) {
                            ProcessingMode.DISCORD_20MB -> 20.0
                            ProcessingMode.WHATSAPP_100MB -> 100.0
                            ProcessingMode.GMAIL_25MB -> 25.0
                            else -> FfmpegMath.parsePositiveDouble(config.targetMbInput) ?: 10.0
                        }
                        val dur = media.durationSec ?: FfmpegMath.parsePositiveDouble(config.manualDurationInput)
                        val abps = FfmpegMath.resolveEffectiveTargetSizeAudioBitrateKbps(media, config, targetMb)
                        val baseVkbps = if (dur != null && dur > 0.0) {
                            FfmpegMath.calculateTwoPassVideoBitrateKbps(targetMb, dur, abps)
                        } else null
                        val adaptiveVkbps = if (dur != null && dur > 0.0) {
                            FfmpegMath.calculateAdaptiveTwoPassVideoBitrateKbps(
                                targetMb = targetMb,
                                durationSec = dur,
                                audioBitrateKbps = abps,
                                codec = config.codec,
                                width = media.width,
                                height = media.height,
                                resolution = config.resolution,
                                fpsOption = config.fps,
                                sourceFps = media.fps,
                                sampleAspectRatio = media.sampleAspectRatio
                            ).first
                        } else null
                        val effectiveVkbps = adaptiveVkbps ?: baseVkbps
                        val (recFps, recRes) = if (effectiveVkbps != null && dur != null) {
                            FfmpegMath.recommendTargetSizeFpsAndResolutionForBitrate(
                                width = media.width,
                                height = media.height,
                                sampleAspectRatio = media.sampleAspectRatio,
                                sourceFps = media.fps,
                                videoBitrateKbps = effectiveVkbps,
                                codec = config.codec,
                                fpsTouched = false,
                                resolutionTouched = false,
                                currentFps = com.editerya.domain.FpsOption.ORIGINAL,
                                currentResolution = com.editerya.domain.ResolutionOption.ORIGINAL
                            )
                        } else {
                            com.editerya.domain.FpsOption.ORIGINAL to com.editerya.domain.ResolutionOption.ORIGINAL
                        }
                        val recommendedLabel = FfmpegMath.formatRecommendedTargetLabel(recFps, recRes)
                        val shouldRecommend = recommendedLabel != null
                        val recSatisfied = FfmpegMath.isTargetRecommendationSatisfied(
                            selectedFps = config.fps,
                            selectedRes = config.resolution,
                            recommendedFps = recFps,
                            recommendedRes = recRes
                        )

                        FpsAndResolutionSection(
                            media = media,
                            selectedFps = config.fps,
                            selectedResolution = config.resolution,
                            onSelectFps = viewModel::updateFps,
                            onSelectResolution = viewModel::updateResolution,
                            recommend30Fps720p = shouldRecommend,
                            calculatedVideoBitrateKbps = effectiveVkbps,
                            recommendedTargetLabel = recommendedLabel,
                            recommendationSatisfied = recSatisfied
                        )
                    }
                    if (media.hasAudio) {
                        val targetMb = when (config.mode) {
                            ProcessingMode.DISCORD_20MB -> 20.0
                            ProcessingMode.WHATSAPP_100MB -> 100.0
                            ProcessingMode.GMAIL_25MB -> 25.0
                            else -> FfmpegMath.parsePositiveDouble(config.targetMbInput) ?: 10.0
                        }
                        item {
                            AudioBitrateSection(
                                bitrateInput = config.audioBitrateInput,
                                defaultKbps = FfmpegMath.defaultAudioBitrateForTwoPass(targetMb),
                                onBitrateChange = viewModel::updateAudioBitrate,
                                sourceAudioBitrateKbps = media.audioBitrateKbps,
                                sourceAudioCodec = media.audioCodec,
                                sourceAudioChannels = media.audioChannels,
                                isLosslessSource = media.isLosslessAudio
                            )
                        }
                    }
                    item {
                        PresetSection(
                            selectedPreset = config.preset,
                            recommendedPreset = PresetOption.SLOW,
                            isTargetSizeMode = true,
                            onSelectPreset = viewModel::updatePreset
                        )
                    }
                }

                ProcessingMode.TRIM_VIDEO -> {
                    item {
                        TrimVideoPreviewCard(
                            media = media,
                            config = config,
                            onPlayVideoClick = onPlaySourceMedia,
                            scrubState = trimScrubState,
                            isActiveStage = isActiveStage
                        )
                    }
                    item {
                        TrimTimeAndKeyframeSection(
                            media = media,
                            config = config,
                            viewModel = viewModel,
                            capabilities = capabilities,
                            scrubState = trimScrubState
                        )
                    }
                    item {
                        TrimSubModeSelector(
                            cutStrategy = config.trimCutStrategy,
                            selected = config.trimSubMode,
                            onSelect = viewModel::updateTrimSubMode
                        )
                    }
                    val isTrimCrf = config.trimSubMode == TrimSubMode.CRF_AUDIO_COPY ||
                        config.trimSubMode == TrimSubMode.CRF_AUDIO_AAC
                    if (isTrimCrf) {
                        item {
                            CodecAndBitDepthSection(
                                media = media,
                                capabilities = capabilities,
                                selectedCodec = config.codec,
                                selectedBitDepth = config.bitDepth,
                                showCrfBadge = true,
                                onSelectCodec = viewModel::updateCodec,
                                onSelectBitDepth = viewModel::updateBitDepth
                            )
                        }
                        item {
                            FpsAndResolutionSection(
                                media = media,
                                selectedFps = config.fps,
                                selectedResolution = config.resolution,
                                onSelectFps = viewModel::updateFps,
                                onSelectResolution = viewModel::updateResolution
                            )
                        }
                    }
                    if (media.hasAudio && (config.trimSubMode == TrimSubMode.VIDEO_LOSSLESS_AUDIO_AAC ||
                            config.trimSubMode == TrimSubMode.CRF_AUDIO_AAC)
                    ) {
                        item {
                            AudioBitrateSection(
                                bitrateInput = config.audioBitrateInput,
                                defaultKbps = 192,
                                onBitrateChange = viewModel::updateAudioBitrate,
                                sourceAudioBitrateKbps = media.audioBitrateKbps,
                                sourceAudioCodec = media.audioCodec,
                                sourceAudioChannels = media.audioChannels,
                                isLosslessSource = media.isLosslessAudio
                            )
                        }
                    }
                    if (isTrimCrf) {
                        item {
                            PresetSection(
                                selectedPreset = config.preset,
                                recommendedPreset = PresetOption.FAST,
                                isTargetSizeMode = false,
                                onSelectPreset = viewModel::updatePreset
                            )
                        }
                    }
                    if (media.hasSubtitles) {
                        val trimTargetExt = when (config.trimSubMode) {
                            TrimSubMode.FULL_LOSSLESS ->
                                FfmpegMath.resolveFullLosslessTrimExtension(media, config.preserveSubtitles)
                            TrimSubMode.VIDEO_LOSSLESS_AUDIO_AAC ->
                                FfmpegMath.resolveSafeVideoOutputExtension(
                                    media = media,
                                    audioIsCopied = false,
                                    preserveSubtitles = config.preserveSubtitles,
                                    videoIsCopied = true
                                )
                            TrimSubMode.CRF_AUDIO_COPY ->
                                FfmpegMath.resolveSafeVideoOutputExtension(
                                    media = media,
                                    audioIsCopied = true,
                                    preserveSubtitles = config.preserveSubtitles
                                )
                            TrimSubMode.CRF_AUDIO_AAC ->
                                FfmpegMath.resolveSafeVideoOutputExtension(
                                    media = media,
                                    audioIsCopied = false,
                                    preserveSubtitles = config.preserveSubtitles
                                )
                        }
                        item {
                            PreserveSubtitlesToggleCard(
                                media = media,
                                preserveSubtitles = config.preserveSubtitles,
                                targetExtension = trimTargetExt,
                                isTrimMode = true,
                                trimSwitchedToMkv = config.preserveSubtitles &&
                                    trimTargetExt == "mkv" &&
                                    FfmpegMath.shouldPreferMkvForSubtitles(media, config.preserveSubtitles),
                                onToggle = viewModel::updatePreserveSubtitles
                            )
                        }
                    }
                }

                ProcessingMode.REMUX_FORMAT -> {
                    item {
                        RemuxFormatPickerCard(
                            media = media,
                            selectedFormat = config.remuxFormat,
                            preserveSubtitles = config.preserveSubtitles,
                            onSelectFormat = viewModel::updateRemuxFormat
                        )
                    }
                    if (media.hasSubtitles) {
                        item {
                            PreserveSubtitlesToggleCard(
                                media = media,
                                preserveSubtitles = config.preserveSubtitles,
                                targetExtension = config.remuxFormat.extension,
                                isTrimMode = false,
                                trimSwitchedToMkv = false,
                                onToggle = viewModel::updatePreserveSubtitles
                            )
                        }
                    }
                }

                ProcessingMode.AUDIO_ONLY_AAC -> {
                    item {
                        val audioTag = buildString {
                            append(media.audioCodec?.uppercase() ?: "?")
                            val abr = media.audioBitrateKbps
                            if (abr != null && abr > 0) append(" ${abr}k")
                        }
                        ConfigSectionCard(
                            title = strings.audioOnlyCardTitle,
                            subtitle = strings.audioOnlyCardSub(audioTag)
                        ) {
                            Text(
                                text = strings.audioOnlyCardBody,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    item {
                        AudioBitrateSection(
                            bitrateInput = config.audioBitrateInput,
                            defaultKbps = 256,
                            onBitrateChange = viewModel::updateAudioBitrate,
                            sourceAudioBitrateKbps = media.audioBitrateKbps,
                            sourceAudioCodec = media.audioCodec,
                            sourceAudioChannels = media.audioChannels,
                            isLosslessSource = media.isLosslessAudio
                        )
                    }
                    if (media.hasSubtitles) {
                        val audioOnlyExt = FfmpegMath.resolveSafeVideoOutputExtension(
                            media = media,
                            audioIsCopied = false,
                            preserveSubtitles = config.preserveSubtitles,
                            videoIsCopied = true
                        )
                        item {
                            PreserveSubtitlesToggleCard(
                                media = media,
                                preserveSubtitles = config.preserveSubtitles,
                                targetExtension = audioOnlyExt,
                                isTrimMode = false,
                                trimSwitchedToMkv = config.preserveSubtitles && audioOnlyExt == "mkv",
                                onToggle = viewModel::updatePreserveSubtitles
                            )
                        }
                    }
                }

                ProcessingMode.VIDEO_ONLY_CRF -> {
                    item {
                        CodecAndBitDepthSection(
                            media = media,
                            capabilities = capabilities,
                            selectedCodec = config.codec,
                            selectedBitDepth = config.bitDepth,
                            showCrfBadge = true,
                            onSelectCodec = viewModel::updateCodec,
                            onSelectBitDepth = viewModel::updateBitDepth
                        )
                    }
                    item {
                        val audioTag = buildString {
                            append(media.audioCodec?.uppercase() ?: "?")
                            val abr = media.audioBitrateKbps
                            if (abr != null && abr > 0) append(" ${abr}k")
                        }
                        ConfigSectionCard(
                            title = strings.videoOnlyAudioTitle,
                            subtitle = if (media.hasAudio) {
                                strings.videoOnlyAudioCopySub(audioTag)
                            } else {
                                strings.videoOnlyNoAudioSub
                            }
                        ) {
                            Text(
                                text = strings.videoOnlyCrfBody,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    item {
                        PresetSection(
                            selectedPreset = config.preset,
                            recommendedPreset = PresetOption.FAST,
                            isTargetSizeMode = false,
                            onSelectPreset = viewModel::updatePreset
                        )
                    }
                    if (media.hasSubtitles) {
                        val videoOnlyExt = FfmpegMath.resolveSafeVideoOutputExtension(
                            media = media,
                            audioIsCopied = true,
                            preserveSubtitles = config.preserveSubtitles
                        )
                        item {
                            PreserveSubtitlesToggleCard(
                                media = media,
                                preserveSubtitles = config.preserveSubtitles,
                                targetExtension = videoOnlyExt,
                                isTrimMode = false,
                                trimSwitchedToMkv = config.preserveSubtitles && videoOnlyExt == "mkv",
                                onToggle = viewModel::updatePreserveSubtitles
                            )
                        }
                    }
                }

                ProcessingMode.VIDEO_AND_AUDIO_CRF -> {
                    item {
                        CodecAndBitDepthSection(
                            media = media,
                            capabilities = capabilities,
                            selectedCodec = config.codec,
                            selectedBitDepth = config.bitDepth,
                            showCrfBadge = true,
                            onSelectCodec = viewModel::updateCodec,
                            onSelectBitDepth = viewModel::updateBitDepth
                        )
                    }
                    if (media.hasAudio) {
                        item {
                            AudioBitrateSection(
                                bitrateInput = config.audioBitrateInput,
                                defaultKbps = 256,
                                onBitrateChange = viewModel::updateAudioBitrate,
                                sourceAudioBitrateKbps = media.audioBitrateKbps,
                                sourceAudioCodec = media.audioCodec,
                                sourceAudioChannels = media.audioChannels,
                                isLosslessSource = media.isLosslessAudio
                            )
                        }
                    }
                    item {
                        PresetSection(
                            selectedPreset = config.preset,
                            recommendedPreset = PresetOption.FAST,
                            isTargetSizeMode = false,
                            onSelectPreset = viewModel::updatePreset
                        )
                    }
                    if (media.hasSubtitles) {
                        val videoAudioExt = FfmpegMath.resolveSafeVideoOutputExtension(
                            media = media,
                            audioIsCopied = false,
                            preserveSubtitles = config.preserveSubtitles
                        )
                        item {
                            PreserveSubtitlesToggleCard(
                                media = media,
                                preserveSubtitles = config.preserveSubtitles,
                                targetExtension = videoAudioExt,
                                isTrimMode = false,
                                trimSwitchedToMkv = config.preserveSubtitles && videoAudioExt == "mkv",
                                onToggle = viewModel::updatePreserveSubtitles
                            )
                        }
                    }
                }

                ProcessingMode.EXTRACT_AUDIO -> {
                    item {
                        AudioExtractSection(
                            media = media,
                            selectedFormat = config.audioExtractFormat,
                            onSelectFormat = viewModel::updateAudioExtractFormat
                        )
                    }
                    val needsBitrate = (config.audioExtractFormat == AudioExtractFormat.AAC &&
                        !media.audioCodec.equals("aac", ignoreCase = true)) ||
                        (config.audioExtractFormat == AudioExtractFormat.MP3 &&
                            !media.audioCodec.equals("mp3", ignoreCase = true))
                    if (needsBitrate) {
                        item {
                            AudioBitrateSection(
                                bitrateInput = config.audioBitrateInput,
                                defaultKbps = 256,
                                onBitrateChange = viewModel::updateAudioBitrate,
                                title = strings.audioBitrateExtractTitle(config.audioExtractFormat.localizedLabel(strings)),
                                maxKbps = if (config.audioExtractFormat == AudioExtractFormat.MP3) 320 else 768,
                                sourceAudioBitrateKbps = media.audioBitrateKbps,
                                sourceAudioCodec = media.audioCodec,
                                sourceAudioChannels = media.audioChannels,
                                isLosslessSource = media.isLosslessAudio
                            )
                        }
                    }
                }

                ProcessingMode.EMBED_SUBTITLES -> {
                    item(key = "embed_sub_ai_studio") {
                        AiSubtitleStudioCard(
                            media = media,
                            hasSubtitles = config.subtitleCues.any { it.text.isNotBlank() },
                            viewModel = viewModel,
                            onStartGenerateClick = onStartAiSubtitleClick,
                            onStartTranslateLoadedClick = onStartTranslateLoadedSubtitleClick,
                            onDownloadModelsClick = handleDownloadAiModelsClick,
                            showInlineActionButtons = false,
                            downloadProgressBringIntoViewRequester = downloadBarRequester
                        )
                    }
                    item(key = "embed_sub_studio") {
                        SubtitleStudioSection(
                            media = media,
                            config = config,
                            isLoadingSubtitle = isLoadingSubtitle,
                            isActiveStage = isActiveStage,
                            onPickSubtitleFile = onPickSubtitleFile,
                            onLoadEmbeddedTrack = viewModel::loadEmbeddedSubtitleTrack,
                            onUpdateCue = viewModel::updateSubtitleCue,
                            onAddCueAt = viewModel::addSubtitleCueAt,
                            onDeleteCue = viewModel::deleteSubtitleCue,
                            isAiAutoAdded = isAiAutoAdded,
                            generatedSubtitles = vmUiState.generatedSubtitles,
                            activeGeneratedSubtitleId = vmUiState.activeGeneratedSubtitleId,
                            onSelectGeneratedSubtitle = viewModel::selectGeneratedSubtitle
                        )
                    }
                    item(key = "embed_sub_mode") {
                        SubtitleEmbedModeCard(
                            selectedMode = config.subtitleEmbedMode,
                            softsubContainer = config.subtitleSoftsubContainer,
                            capabilities = capabilities,
                            onSelectEmbedMode = viewModel::updateSubtitleEmbedMode,
                            onSelectSoftsubContainer = viewModel::updateSubtitleSoftsubContainer
                        )
                    }
                    item(key = "embed_sub_font_size") {
                        SubtitleFontAndSizeSection(
                            selectedFont = config.subtitleFont,
                            selectedSize = config.subtitleFontSize,
                            onSelectFont = viewModel::updateSubtitleFont,
                            onSelectSize = viewModel::updateSubtitleFontSize
                        )
                    }
                    if (config.subtitleEmbedMode == SubtitleEmbedMode.HARDSUB) {
                        item(key = "embed_sub_codec") {
                            CodecAndBitDepthSection(
                                media = media,
                                capabilities = capabilities,
                                selectedCodec = config.codec,
                                selectedBitDepth = config.bitDepth,
                                showCrfBadge = true,
                                onSelectCodec = viewModel::updateCodec,
                                onSelectBitDepth = viewModel::updateBitDepth
                            )
                        }
                        item(key = "embed_sub_preset") {
                            PresetSection(
                                selectedPreset = config.preset,
                                recommendedPreset = PresetOption.FAST,
                                isTargetSizeMode = false,
                                onSelectPreset = viewModel::updatePreset
                            )
                        }
                    }
                }

                ProcessingMode.CUSTOM_COMMAND -> {
                    item(key = "custom_command_section") {
                        CustomCommandSection(
                            media = media,
                            commandInput = config.customCommandInput,
                            previewPlan = customCommandPreviewPlan,
                            onCommandChange = viewModel::updateCustomCommand
                        )
                    }
                }
            }

            item(key = "config_output_command_preview") {
                OutputAndCommandPreviewCard(
                    outputFileName = outputFileName,
                    commandPreview = commandPreview,
                    resetKey = config.mode,
                    onCustomizeClick = if (config.mode != ProcessingMode.CUSTOM_COMMAND) {
                        { viewModel.customizeCommandInCustomMode(commandPreview) }
                    } else {
                        null
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TwoPassTargetSummaryCard(
    media: MediaInfo,
    config: ModeConfigState,
    onTargetMbChange: (String) -> Unit,
    onManualDurChange: (String) -> Unit
) {
    val strings = LocalAppStrings.current
    val targetMb = when (config.mode) {
        ProcessingMode.DISCORD_20MB -> 20.0
        ProcessingMode.WHATSAPP_100MB -> 100.0
        ProcessingMode.GMAIL_25MB -> 25.0
        else -> FfmpegMath.parsePositiveDouble(config.targetMbInput) ?: 10.0
    }
    val dur = media.durationSec ?: FfmpegMath.parsePositiveDouble(config.manualDurationInput)
    val reqAbps = FfmpegMath.resolveEffectiveTargetSizeAudioBitrateKbps(media, config, targetMb)
    val adaptivePlan = if (dur != null && dur > 0.0) {
        FfmpegMath.calculateAdaptiveTwoPassPlan(
            targetMb = targetMb,
            durationSec = dur,
            audioBitrateKbps = reqAbps,
            codec = config.codec,
            width = media.width,
            height = media.height,
            resolution = config.resolution,
            fpsOption = config.fps,
            sourceFps = media.fps,
            sampleAspectRatio = media.sampleAspectRatio
        )
    } else null
    val vkbps = adaptivePlan?.videoBitrateKbps
    val abps = adaptivePlan?.audioBitrateKbps ?: reqAbps
    val turboVkbps = remember(
        media,
        config.mode,
        config.targetMbInput,
        config.manualDurationInput,
        config.codec,
        config.bitDepth,
        config.resolution,
        config.fps,
        config.audioBitrateInput
    ) {
        if (dur != null && dur > 0.0) {
            runCatching {
                (com.editerya.data.Media3TurboEngine.estimateInitialVideoBitrateBps(media, config) / 1000)
                    .coerceAtLeast(48)
            }.getOrNull()
        } else null
    }
    val isTurkish = strings.language == com.editerya.domain.AppLanguage.TR

    ConfigSectionCard(
        title = strings.twoPassTitle,
        subtitle = strings.twoPassSub
    ) {
        if (config.mode == ProcessingMode.CUSTOM_SIZE) {
            OutlinedTextField(
                value = config.targetMbInput,
                onValueChange = onTargetMbChange,
                label = { Text(strings.targetMbInputLabel) },
                suffix = { Text("MB", style = MonoLabelStyle) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("custom_mb_input")
            )
            Spacer(Modifier.height(10.dp))
        }

        if (media.durationSec == null) {
            OutlinedTextField(
                value = config.manualDurationInput,
                onValueChange = onManualDurChange,
                label = { Text(strings.manualDurationLabel) },
                suffix = { Text(strings.secondsUnitShort, style = MonoLabelStyle) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("manual_duration_input")
            )
            Spacer(Modifier.height(10.dp))
        }

        if (vkbps != null) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                    val summaryStyle = MonoLabelStyle.copy(fontWeight = FontWeight.SemiBold)
                    val summaryColor = MaterialTheme.colorScheme.onSecondaryContainer
                    val sepColor = summaryColor.copy(alpha = 0.45f)
                    val targetPrefix = if (isTurkish) "Hedef:" else "Target:"
                    val audioPrefix = if (isTurkish) "Ses:" else "Audio:"
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.align(Alignment.Bottom)
                        ) {
                            Text(
                                text = "$targetPrefix < ${FfmpegMath.formatMbTag(targetMb)} MB",
                                style = summaryStyle,
                                color = summaryColor
                            )
                            Text(
                                text = "|",
                                style = summaryStyle,
                                color = sepColor
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.align(Alignment.Bottom)
                        ) {
                            Column(horizontalAlignment = Alignment.End) {
                                if (turboVkbps != null) {
                                    Text(
                                        text = "MediaCodec ${turboVkbps}k",
                                        style = TextStyle(
                                            fontFamily = SpaceGroteskFontFamily,
                                            fontWeight = FontWeight.Medium,
                                            fontSize = 10.sp,
                                            lineHeight = 12.sp,
                                            letterSpacing = 0.15.sp
                                        ),
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.88f),
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.testTag("two_pass_mediacodec_bitrate_caption")
                                    )
                                }
                                Text(
                                    text = "${config.codec.tag}${config.bitDepth.tag} ${vkbps}k",
                                    style = summaryStyle,
                                    color = summaryColor,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                            Text(
                                text = "|",
                                style = summaryStyle,
                                color = sepColor
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.align(Alignment.Bottom)
                        ) {
                            Text(
                                text = "$audioPrefix ${abps}k",
                                style = summaryStyle,
                                color = summaryColor
                            )
                            Text(
                                text = "|",
                                style = summaryStyle,
                                color = sepColor
                            )
                        }
                        Text(
                            text = config.preset.value,
                            style = summaryStyle,
                            color = summaryColor,
                            modifier = Modifier.align(Alignment.Bottom)
                        )
                    }
                    if (FfmpegMath.isBitrateWarningLow(vkbps)) {
                        Spacer(Modifier.height(6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = strings.lowBitrateWarning,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AudioExtractSection(
    media: MediaInfo,
    selectedFormat: AudioExtractFormat,
    onSelectFormat: (AudioExtractFormat) -> Unit
) {
    val extColors = LocalExtendedColors.current
    val strings = LocalAppStrings.current
    val origExt = FfmpegMath.resolveOriginalAudioExtension(media.audioCodec)
    val aacLossless = media.audioCodec.equals("aac", ignoreCase = true)
    val mp3Lossless = media.audioCodec.equals("mp3", ignoreCase = true)

    ConfigSectionCard(
        title = strings.audioExtractTitle,
        subtitle = strings.audioExtractSub
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val flacLabel = if (media.is24BitCapableAudioSource) {
                "FLAC (.flac · 24-bit)"
            } else {
                "FLAC (.flac)"
            }
            val items = listOf(
                Triple(
                    AudioExtractFormat.ORIGINAL,
                    strings.audioExtractOriginalOption(media.audioCodec?.uppercase() ?: "?", origExt),
                    true
                ),
                Triple(AudioExtractFormat.AAC, "AAC (.m4a)", aacLossless),
                Triple(AudioExtractFormat.FLAC, flacLabel, true),
                Triple(AudioExtractFormat.MP3, "MP3 (.mp3)", mp3Lossless)
            )
            items.forEach { (fmt, label, isLossless) ->
                val isSelected = fmt == selectedFormat
                val statusColor = if (isLossless) extColors.lossless else MaterialTheme.colorScheme.secondary
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .clickable { onSelectFormat(fmt) }
                        .testTag("audio_extract_${fmt.name}"),
                    shape = MaterialTheme.shapes.small,
                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(
                        width = if (isSelected) 1.5.dp else 1.dp,
                        color = if (isSelected) MaterialTheme.colorScheme.primary else extColors.subtleBorder
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f)
                        )
                        if (isSelected) {
                            EditorialPencilSilhouetteBadge(
                                size = 14.dp,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.testTag("audio_extract_pencil_${fmt.name}")
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = statusColor.copy(alpha = 0.14f)
                        ) {
                            Text(
                                text = if (isLossless) strings.badgeLossless else strings.badgeLossy,
                                style = MaterialTheme.typography.labelSmall,
                                color = statusColor,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomCommandSection(
    media: MediaInfo,
    commandInput: String,
    previewPlan: CustomCommandPlan?,
    onCommandChange: (String) -> Unit
) {
    val context = LocalContext.current
    val extColors = LocalExtendedColors.current
    val strings = LocalAppStrings.current
    val defaultOut = strings.customCmdDefaultOutput
    val twoPassTargetKbps = remember(media.durationSec) {
        FfmpegMath.calculateTwoPassVideoBitrateKbps(
            targetMb = 20.0,
            durationSec = media.durationSec ?: 60.0,
            audioBitrateKbps = if (media.hasAudio) 128 else 0
        )
    }

    ConfigSectionCard(
        title = strings.customCmdTitle,
        subtitle = strings.customCmdSub
    ) {
        // AI-ready reassurance tip banner
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.25f))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(16.dp)
                )
                Text(
                    text = strings.customCmdAiTip,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // One-tap Paste from Clipboard + Clear action bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilledTonalButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clipText = cm?.primaryClip
                        ?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)
                        ?.coerceToText(context)
                        ?.toString()
                    if (!clipText.isNullOrBlank()) {
                        onCommandChange(clipText)
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("custom_cmd_paste_button"),
                shape = MaterialTheme.shapes.small
            ) {
                Icon(
                    imageVector = Icons.Rounded.ContentPaste,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(strings.customCmdPasteButton)
            }

            if (commandInput.isNotBlank()) {
                OutlinedButton(
                    onClick = { onCommandChange("") },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("custom_cmd_clear_button"),
                    shape = MaterialTheme.shapes.small
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Clear,
                        contentDescription = strings.customCmdClearButton,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(strings.customCmdClearButton)
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        OutlinedTextField(
            value = commandInput,
            onValueChange = onCommandChange,
            label = { Text(strings.customCmdInputLabel) },
            placeholder = {
                Text(
                    text = strings.customCmdPlaceholder,
                    style = MonoCodeStyle
                )
            },
            textStyle = MonoCodeStyle,
            minLines = 5,
            maxLines = 12,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("custom_command_input")
        )

        // Live smart-detection & auto-adaptation badges
        if (commandInput.isNotBlank() && previewPlan != null) {
            Spacer(Modifier.height(10.dp))
            if (previewPlan.steps.isEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = strings.customCmdNoValidCommandWarning,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            } else {
                val adapt = previewPlan.adaptations
                val statusBadges = buildList {
                    if (previewPlan.hasProbeStep) add(strings.customCmdBadgeFfprobeDetected)
                    if (adapt.autoBoundInputsCount > 0) add(strings.customCmdBadgeInputAutoBound)
                    if (adapt.autoConfiguredTwoPassLogs) add(strings.customCmdBadgeTwoPassReady)
                    if (adapt.strippedMarkdownOrProse) add(strings.customCmdBadgeMarkdownCleaned)
                    if (adapt.mappedWindowsNull) add(strings.customCmdBadgeWindowsNullFixed)
                    if (adapt.autoAddedOutputFileName != null) add(strings.customCmdBadgeOutputAutoAdded)
                    if (adapt.fixedSyntaxOrTyposCount > 0) add(strings.customCmdBadgeSyntaxFixed)
                    if (adapt.adaptedDesktopCodecCount > 0) add(strings.customCmdBadgeAndroidCodecAdapted)
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = extColors.losslessContainer,
                        border = BorderStroke(1.dp, extColors.lossless.copy(alpha = 0.35f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = extColors.lossless,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = strings.customCmdStepsDetected(previewPlan.steps.size),
                                style = MonoLabelStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                color = extColors.onLosslessContainer
                            )
                        }
                    }

                    statusBadges.forEach { badgeText ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, extColors.subtleBorder)
                        ) {
                            Text(
                                text = badgeText,
                                style = MonoLabelStyle.copy(fontSize = 10.5.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        Text(
            text = strings.customCmdShortcutsLabel,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        val twoPassSample = buildString {
            append("ffmpeg -y -i input.mp4 -c:v libx264 -b:v ${twoPassTargetKbps}k -pass 1 -an -f null /dev/null && \\\n")
            append("ffmpeg -y -i input.mp4 -c:v libx264 -b:v ${twoPassTargetKbps}k -pass 2 ")
            if (media.hasAudio) append("-c:a aac -b:a 128k ") else append("-an ")
            append("-movflags +faststart $defaultOut")
        }
        val gifSample = "ffmpeg -y -i input.mp4 -vf \"fps=15,scale=480:-1:flags=lanczos,palettegen\" palette.png\n" +
            "ffmpeg -y -i input.mp4 -i palette.png -filter_complex \"fps=15,scale=480:-1:flags=lanczos[x];[x][1:v]paletteuse\" animasyon.gif"
        val remuxSample = "ffmpeg -y -i input.mp4 -c copy -movflags +faststart $defaultOut"
        val muteSample = "ffmpeg -y -i input.mp4 -c:v copy -an -movflags +faststart sessiz_$defaultOut"

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(
                strings.customCmdQuickRemuxChip to remuxSample,
                strings.customCmdQuickTwoPassChip to twoPassSample,
                strings.customCmdQuickGifChip to gifSample,
                strings.customCmdQuickMuteChip to muteSample
            ).chunked(2).forEach { rowShortcuts ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    rowShortcuts.forEach { (chipLabel, template) ->
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 40.dp)
                                .clip(MaterialTheme.shapes.small)
                                .clickable { onCommandChange(template) },
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, extColors.subtleBorder)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AutoFitSingleLineText(
                                    text = chipLabel,
                                    style = MonoLabelStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    minFontSize = 9.5.sp,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RemuxFormatPickerCard(
    media: MediaInfo,
    selectedFormat: RemuxOutputFormat,
    preserveSubtitles: Boolean,
    onSelectFormat: (RemuxOutputFormat) -> Unit
) {
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current
    val compatHint = remember(media, selectedFormat, strings) {
        FfmpegMath.checkRemuxCompatibilityHint(media, selectedFormat, strings)
    }

    ConfigSectionCard(
        title = strings.remuxFormatTitle,
        subtitle = strings.remuxFormatSub(selectedFormat.extension)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                RemuxOutputFormat.entries.chunked(3).forEach { rowFormats ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowFormats.forEach { fmt ->
                            val selected = selectedFormat == fmt
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 42.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSelectFormat(fmt) }
                                    .testTag("remux_format_${fmt.extension}"),
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                                border = BorderStroke(
                                    width = if (selected) 1.6.dp else 1.dp,
                                    color = if (selected) MaterialTheme.colorScheme.primary else extColors.subtleBorder
                                )
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)
                                ) {
                                    Text(
                                        text = fmt.label,
                                        style = MonoLabelStyle.copy(
                                            fontSize = 13.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold
                                        ),
                                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1
                                    )
                                    if (fmt.isRecommended) {
                                        val badgeContentColor = if (selected) {
                                            MaterialTheme.colorScheme.onPrimary
                                        } else {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(5.dp),
                                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(2.5.dp)
                                            ) {
                                                if (selected) {
                                                    EditorialPencilSilhouetteBadge(
                                                        size = 10.5.dp,
                                                        tint = badgeContentColor,
                                                        modifier = Modifier.testTag("remux_pencil_${fmt.extension}")
                                                    )
                                                }
                                                Text(
                                                    text = strings.remuxRecommendedTag,
                                                    style = MaterialTheme.typography.labelSmall.copy(
                                                        fontSize = 9.sp,
                                                        fontWeight = FontWeight.Bold
                                                    ),
                                                    color = badgeContentColor,
                                                    maxLines = 1
                                                )
                                            }
                                        }
                                    } else if (selected) {
                                        EditorialPencilSilhouetteBadge(
                                            size = 14.dp,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.testTag("remux_pencil_${fmt.extension}")
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Text(
                text = strings.remuxCardDynamicSub(selectedFormat.extension, preserveSubtitles),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.Bolt,
                    contentDescription = null,
                    tint = extColors.lossless,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = strings.remuxCardHighlight,
                    style = MaterialTheme.typography.titleSmall,
                    color = extColors.lossless
                )
            }

            if (!compatHint.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = compatHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@Composable
private fun PreserveSubtitlesToggleCard(
    media: MediaInfo,
    preserveSubtitles: Boolean,
    targetExtension: String,
    isTrimMode: Boolean,
    trimSwitchedToMkv: Boolean,
    onToggle: (Boolean) -> Unit
) {
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current
    val extLower = targetExtension.lowercase()
    val groupsSummary = remember(media.subtitleTracks) {
        SubtitleParser.groupSubtitleTrackFormats(media.subtitleTracks).joinToString(" · ") { (tag, count) ->
            if (count > 1) "$tag${SubtitleParser.toSuperscriptDigits(count)}" else tag
        }
    }

    val containerSupportsSoftsub = extLower in setOf("mkv", "mka", "mp4", "mov", "m4v", "webm")
    val isMkvTarget = extLower in setOf("mkv", "mka")
    val subExplanation = when {
        !containerSupportsSoftsub -> strings.preserveSubtitlesUnsupportedContainerNote(extLower)
        isMkvTarget -> strings.preserveSubtitlesSubMkv
        else -> strings.preserveSubtitlesSubMp4
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("preserve_subtitles_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = if (preserveSubtitles) 1.3.dp else 1.dp,
            color = if (preserveSubtitles) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f) else extColors.subtleBorder
        ),
        tonalElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Subtitles,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = strings.preserveSubtitlesTitle,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (groupsSummary.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                border = BorderStroke(1.dp, extColors.subtleBorder)
                            ) {
                                Text(
                                    text = groupsSummary,
                                    style = MonoLabelStyle.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = subExplanation,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = preserveSubtitles,
                    onCheckedChange = onToggle,
                    enabled = containerSupportsSoftsub,
                    modifier = Modifier.testTag("preserve_subtitles_switch")
                )
            }

            if (preserveSubtitles && containerSupportsSoftsub) {
                if (isTrimMode) {
                    Text(
                        text = strings.preserveSubtitlesTrimSyncNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = extColors.lossless
                    )
                }
                if (trimSwitchedToMkv) {
                    Text(
                        text = strings.preserveSubtitlesTrimKeepsMkvNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (!isMkvTarget && media.hasBitmapSubtitles) {
                    Text(
                        text = if (media.hasTextSubtitles) {
                            strings.preserveSubtitlesBitmapSkippedNote
                        } else {
                            strings.preserveSubtitlesBitmapOnlyMkvNote
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}
