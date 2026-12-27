package com.editerya.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.editerya.ai.AiModelManager
import com.editerya.domain.AiAsrEngine
import com.editerya.domain.AiLanguageCatalog
import com.editerya.domain.AiModelSpec
import com.editerya.domain.AiSourceLanguage
import com.editerya.domain.AiSubtitlePlanner
import com.editerya.domain.AiSubtitleStack
import com.editerya.domain.AiSubtitleStage
import com.editerya.domain.AiTranslationStyle
import com.editerya.domain.AiTranslationTarget
import com.editerya.domain.AppLanguage
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.MediaInfo
import com.editerya.ui.MainViewModel
import com.editerya.ui.theme.LocalExtendedColors
import com.editerya.ui.theme.MonoLabelStyle
import com.editerya.ui.theme.PlayfairDisplayFontFamily
import com.editerya.ui.theme.SpaceGroteskFontFamily
import java.util.Locale

private enum class AiLangPickerMode { NONE, SOURCE, TARGET, PINNED_FROM_SOURCE, PINNED_FROM_TARGET }

/**
 * Collapsible Cream & Cello editorial studio card at the top of `Akıllı Altyazı` configuring:
 * - **Silero VAD (`silero_vad.onnx`) + Pipecat Smart-Turn v3.2 INT8 (`smart-turn-v3.2-cpu.onnx`)**
 * - **3-Specialist Offline ASR** (`Balbal-v2-Manas` TR · `Parakeet Ultra 0.6B TDT INT8` EN/24 EU · `Qwen3-ASR 0.6B INT8` Asia/MENA)
 * - **Tencent Hy-MT3-1.8B INT8 (`Hy-MT3-1.8B_int8.litertlm` · LiteRT-LM GPU OpenCL)** with empty default system prompt.
 *
 * Automatically collapses once AI subtitles are generated & loaded into the studio (re-openable anytime on tap).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AiSubtitleStudioCard(
    media: MediaInfo,
    hasSubtitles: Boolean,
    viewModel: MainViewModel,
    onStartGenerateClick: () -> Unit = { viewModel.startAiSubtitleGeneration() },
    onDownloadModelsClick: () -> Unit = { viewModel.downloadRequiredAiModels() },
    downloadProgressBringIntoViewRequester: BringIntoViewRequester? = null,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current
    val isTurkish = strings.language == AppLanguage.TR
    val lifecycleOwner = LocalLifecycleOwner.current

    // Always re-scan private app model storage on open and resume (runs off Main Thread on IO)
    LaunchedEffect(Unit) {
        viewModel.refreshAiInstalledModels()
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshAiInstalledModels()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val sourceLang = uiState.aiSourceLanguage
    val customSourceCode = uiState.aiCustomSourceLanguageCode
    val translationTarget = uiState.aiTranslationTarget
    val customTargetCode = uiState.aiCustomTargetLanguageCode
    val savedPinnedCode = uiState.aiPinnedSecondaryLanguageCode
    val translationStyle = uiState.aiTranslationStyle
    val customSystemPrompt = uiState.aiCustomSystemPrompt
    val isExpanded = uiState.isAiStudioExpanded
    val aiSubtitlesAutoAdded = uiState.aiSubtitlesAutoAdded
    val installedIds = uiState.aiInstalledModelIds
    val downloadState = uiState.aiDownloadState
    val jobState = uiState.aiJobState
    val exportBanner = uiState.aiExportBanner

    var activeLangPicker by remember { mutableStateOf(AiLangPickerMode.NONE) }

    val activeConfig = uiState.activeConfig
    val loadedSubtitleCues = remember(activeConfig?.subtitleCues) {
        activeConfig?.subtitleCues?.filter { it.text.isNotBlank() }.orEmpty()
    }
    val hasLoadedSubtitles = loadedSubtitleCues.isNotEmpty()
    val loadedSubtitleName = activeConfig?.subtitleSourceName.orEmpty().ifBlank { "subtitles.srt" }
    val isDirectSubtitleTranslation = hasLoadedSubtitles && uiState.aiUseLoadedSubtitleForTranslation
    val isNoTranslation = !isDirectSubtitleTranslation && translationTarget == AiTranslationTarget.ORIGINAL_ONLY
    val needsTranslation = isDirectSubtitleTranslation || translationTarget.requiresTranslation
    val inputSectionAlphaState = animateFloatAsState(
        targetValue = if (isDirectSubtitleTranslation) 0.40f else 1f,
        animationSpec = tween(200),
        label = "ai_input_lang_alpha"
    )
    val translationTargetsAlphaState = animateFloatAsState(
        targetValue = if (isNoTranslation) 0.42f else 1f,
        animationSpec = tween(200),
        label = "ai_output_targets_alpha"
    )
    // Default pinned 2nd quick language: Turkish in TR UI, German in EN UI; persisted once user customizes
    val effectivePinnedCode = savedPinnedCode ?: AiLanguageCatalog.defaultSecondaryQuickCode(isTurkish)
    val pinnedSecondaryLang = remember(effectivePinnedCode, isTurkish) {
        AiLanguageCatalog.findByCode(effectivePinnedCode)
            ?: AiLanguageCatalog.findByCode(if (isTurkish) "tr" else "de")!!
    }
    val isPinnedSourceSelected =
        (pinnedSecondaryLang.code == "tr" && sourceLang == AiSourceLanguage.TURKISH) ||
            (sourceLang == AiSourceLanguage.CUSTOM && customSourceCode.equals(pinnedSecondaryLang.code, ignoreCase = true))
    val isPinnedTargetSelected =
        (pinnedSecondaryLang.code == "tr" && translationTarget == AiTranslationTarget.TO_TURKISH) ||
            (translationTarget == AiTranslationTarget.CUSTOM && customTargetCode.equals(pinnedSecondaryLang.code, ignoreCase = true))
    val activeSourceOtherCode = remember(sourceLang, customSourceCode, isPinnedSourceSelected) {
        when {
            isPinnedSourceSelected -> null
            sourceLang == AiSourceLanguage.TURKISH -> "tr"
            sourceLang == AiSourceLanguage.CUSTOM -> customSourceCode
            else -> null
        }
    }
    val activeTargetOtherCode = remember(translationTarget, customTargetCode, isPinnedTargetSelected) {
        when {
            isPinnedTargetSelected -> null
            translationTarget == AiTranslationTarget.TO_TURKISH -> "tr"
            translationTarget == AiTranslationTarget.CUSTOM -> customTargetCode
            else -> null
        }
    }
    val activeAsrEngine = remember(sourceLang, customSourceCode) {
        AiSubtitleStack.resolveAsrEngine(sourceLang, customSourceCode)
    }
    val allSuiteModels = remember { AiModelSpec.entries }
    val missingModels = remember(allSuiteModels, installedIds) {
        allSuiteModels.filterNot { it.id in installedIds }
    }
    val installedSuiteCount = allSuiteModels.size - missingModels.size
    val missingBytes = remember(missingModels) { missingModels.sumOf { it.expectedBytes } }
    val totalStackBytes = remember { AiModelManager.totalFullSuiteBytes() }
    val translatorReady = AiSubtitleStack.translatorModel.id in installedIds
    val allRequiredReady = if (isDirectSubtitleTranslation) translatorReady else missingModels.isEmpty()
    val hasAnyModelInstalled = installedIds.isNotEmpty()
    val controlsLocked = downloadState.isDownloading || jobState.isRunning

    val customSourceLabel = remember(activeSourceOtherCode, isTurkish, strings) {
        if (!activeSourceOtherCode.isNullOrBlank()) {
            val lang = AiLanguageCatalog.findByCode(activeSourceOtherCode)
            val name = lang?.localizedName(isTurkish) ?: activeSourceOtherCode.uppercase(Locale.US)
            "$name ▾"
        } else {
            strings.aiSubLangOther
        }
    }

    val customTargetLabel = remember(activeTargetOtherCode, isTurkish, strings) {
        if (!activeTargetOtherCode.isNullOrBlank()) {
            val lang = AiLanguageCatalog.findByCode(activeTargetOtherCode)
            val name = lang?.localizedName(isTurkish) ?: activeTargetOtherCode.uppercase(Locale.US)
            "$name ▾"
        } else {
            strings.aiSubTargetOther
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("ai_subtitle_studio_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (aiSubtitlesAutoAdded && !isExpanded) {
                extColors.lossless.copy(alpha = 0.45f)
            } else {
                extColors.subtleBorder
            }
        )
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Collapsible Editorial Header (always visible; tap anywhere to expand/collapse)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { viewModel.toggleAiStudioExpanded() }
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag("ai_subtitle_studio_header"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = strings.aiSubCardTitle,
                        fontFamily = PlayfairDisplayFontFamily,
                        fontStyle = FontStyle.Italic,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.5.sp,
                        lineHeight = 22.sp,
                        letterSpacing = 0.2.sp,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = strings.aiSubStackBadgeTitle,
                        fontFamily = SpaceGroteskFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (!isExpanded && aiSubtitlesAutoAdded && hasSubtitles) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = extColors.losslessContainer,
                        border = BorderStroke(1.dp, extColors.lossless.copy(alpha = 0.45f)),
                        modifier = Modifier.testTag("ai_header_auto_added_pill")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = extColors.lossless,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = strings.subAutoAddedBadge,
                                style = MonoLabelStyle.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Bold),
                                color = extColors.onLosslessContainer
                            )
                        }
                    }
                } else {
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = MaterialTheme.colorScheme.background,
                        border = BorderStroke(1.dp, extColors.subtleBorder)
                    ) {
                        Text(
                            text = AiSubtitlePlanner.formatModelSize(totalStackBytes),
                            style = MonoLabelStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                }

                Icon(
                    imageVector = if (isExpanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
            }

            AnimatedVisibility(
                visible = isExpanded,
                enter = expandVertically(tween(240)) + fadeIn(tween(180)),
                exit = shrinkVertically(tween(220)) + fadeOut(tween(140))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                        .testTag("ai_subtitle_studio_body"),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    HorizontalDivider(color = extColors.subtleBorder.copy(alpha = 0.65f))

                    // Aesthetic Editorial Pipeline & Downloaded Models Overview
                    AiPipelineWorkflowShowcase(
                        activeAsrEngine = activeAsrEngine,
                        needsTranslation = needsTranslation,
                        isTurkish = isTurkish
                    )

                    if (!media.hasAudio && !isDirectSubtitleTranslation) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = extColors.keyframeContainer,
                            border = BorderStroke(1.dp, extColors.keyframe.copy(alpha = 0.45f))
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.WarningAmber,
                                    contentDescription = null,
                                    tint = extColors.onKeyframeContainer,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = strings.aiSubNoAudioWarning,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = extColors.onKeyframeContainer
                                )
                            }
                        }
                    }

                    // 1. Input language row (both TR & EN):
                    //    Dimmed & clearly labeled when a loaded subtitle is selected for direct Hy-MT3 translation.
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = strings.aiSubSourceLangLabel,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = if (isDirectSubtitleTranslation) {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                            if (hasLoadedSubtitles && !isDirectSubtitleTranslation) {
                                Surface(
                                    shape = RoundedCornerShape(7.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(7.dp))
                                        .clickable(enabled = !controlsLocked) {
                                            viewModel.setAiUseLoadedSubtitleMode(true)
                                        }
                                        .testTag("ai_switch_to_loaded_subtitle_button")
                                ) {
                                    Text(
                                        text = strings.aiSubUseLoadedSubtitleButton,
                                        style = MonoLabelStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }

                        if (isDirectSubtitleTranslation) {
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("ai_loaded_subtitle_selected_banner"),
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.52f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f))
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Subtitles,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = strings.aiSubLoadedSubtitleBanner(loadedSubtitleName, loadedSubtitleCues.size),
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (media.hasAudio) {
                                        Surface(
                                            shape = RoundedCornerShape(7.dp),
                                            color = MaterialTheme.colorScheme.surface,
                                            border = BorderStroke(1.dp, extColors.subtleBorder),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(7.dp))
                                                .clickable(enabled = !controlsLocked) {
                                                    viewModel.setAiUseLoadedSubtitleMode(false)
                                                }
                                                .testTag("ai_switch_to_audio_asr_button")
                                        ) {
                                            Text(
                                                text = strings.aiSubUseAudioInsteadButton,
                                                style = MonoLabelStyle.copy(fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .graphicsLayer { alpha = inputSectionAlphaState.value }
                                .testTag("ai_input_language_chips_row"),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val inputChipsEnabled = !controlsLocked && !isDirectSubtitleTranslation
                            AiCompactChoiceChip(
                                label = strings.aiSubLangAuto,
                                selected = !isDirectSubtitleTranslation && sourceLang == AiSourceLanguage.AUTO,
                                enabled = inputChipsEnabled,
                                onClick = { viewModel.selectAiSourceLanguage(AiSourceLanguage.AUTO) },
                                modifier = Modifier.weight(1f)
                            )
                            AiCompactChoiceChip(
                                label = strings.aiSubLangEn,
                                selected = !isDirectSubtitleTranslation && sourceLang == AiSourceLanguage.ENGLISH,
                                enabled = inputChipsEnabled,
                                onClick = { viewModel.selectAiSourceLanguage(AiSourceLanguage.ENGLISH) },
                                modifier = Modifier.weight(1f)
                            )
                            AiCustomizableSecondLangChip(
                                label = pinnedSecondaryLang.localizedName(isTurkish),
                                selected = !isDirectSubtitleTranslation && isPinnedSourceSelected,
                                enabled = inputChipsEnabled,
                                editContentDescription = strings.aiSubEditSecondaryLangCd,
                                editTestTag = "ai_pinned_secondary_lang_edit_source",
                                onSelect = { viewModel.selectAiCustomSourceLanguage(pinnedSecondaryLang.code) },
                                onEditClick = { activeLangPicker = AiLangPickerMode.PINNED_FROM_SOURCE },
                                modifier = Modifier
                                    .weight(1.20f)
                                    .testTag("ai_source_pinned_second_chip")
                            )
                            AiCompactChoiceChip(
                                label = customSourceLabel,
                                selected = !isDirectSubtitleTranslation && !activeSourceOtherCode.isNullOrBlank(),
                                enabled = inputChipsEnabled,
                                onClick = { activeLangPicker = AiLangPickerMode.SOURCE },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("ai_source_other_languages_chip")
                            )
                        }
                    }

                    // 2. Output language row (both TR & EN):
                    //    No Translation | English (default) | <Pinned 2nd Lang + edit icon> | Other ▾
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.Translate,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = strings.aiSubTargetLabel,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("ai_output_language_chips_row"),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            AiCompactChoiceChip(
                                label = strings.aiSubTargetOriginal,
                                selected = isNoTranslation,
                                enabled = !controlsLocked && !isDirectSubtitleTranslation,
                                onClick = { viewModel.selectAiTranslationTarget(AiTranslationTarget.ORIGINAL_ONLY) },
                                modifier = Modifier
                                    .weight(1.06f)
                                    .graphicsLayer { alpha = if (isDirectSubtitleTranslation) 0.35f else 1f }
                                    .testTag("ai_target_no_translation_chip")
                            )
                            Row(
                                modifier = Modifier
                                    .weight(3.20f)
                                    .graphicsLayer { alpha = translationTargetsAlphaState.value },
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                AiCompactChoiceChip(
                                    label = strings.aiSubTargetToEn,
                                    selected = translationTarget == AiTranslationTarget.TO_ENGLISH,
                                    enabled = !controlsLocked,
                                    onClick = { viewModel.selectAiTranslationTarget(AiTranslationTarget.TO_ENGLISH) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("ai_target_english_chip")
                                )
                                AiCustomizableSecondLangChip(
                                    label = pinnedSecondaryLang.localizedName(isTurkish),
                                    selected = isPinnedTargetSelected,
                                    enabled = !controlsLocked,
                                    editContentDescription = strings.aiSubEditSecondaryLangCd,
                                    editTestTag = "ai_pinned_secondary_lang_edit_target",
                                    onSelect = { viewModel.selectAiCustomTargetLanguage(pinnedSecondaryLang.code) },
                                    onEditClick = { activeLangPicker = AiLangPickerMode.PINNED_FROM_TARGET },
                                    modifier = Modifier
                                        .weight(1.20f)
                                        .testTag("ai_target_pinned_second_chip")
                                )
                                AiCompactChoiceChip(
                                    label = customTargetLabel,
                                    selected = !activeTargetOtherCode.isNullOrBlank(),
                                    enabled = !controlsLocked,
                                    onClick = { activeLangPicker = AiLangPickerMode.TARGET },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("ai_target_other_languages_chip")
                                )
                            }
                        }
                    }

                    // 3. Translation Style & Optional Empty-by-Default System Prompt for Hy-MT3-1.8B
                    if (needsTranslation) {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.background,
                            border = BorderStroke(1.dp, extColors.subtleBorder.copy(alpha = 0.85f))
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Rounded.Tune,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = strings.aiSubStyleLabel,
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    AiCompactChoiceChip(
                                        label = strings.aiSubStyleNatural,
                                        selected = translationStyle == AiTranslationStyle.NATURAL_DAILY,
                                        enabled = !controlsLocked,
                                        onClick = { viewModel.selectAiTranslationStyle(AiTranslationStyle.NATURAL_DAILY) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("ai_style_natural_daily")
                                    )
                                    AiCompactChoiceChip(
                                        label = strings.aiSubStyleFormal,
                                        selected = translationStyle == AiTranslationStyle.FORMAL,
                                        enabled = !controlsLocked,
                                        onClick = { viewModel.selectAiTranslationStyle(AiTranslationStyle.FORMAL) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("ai_style_formal")
                                    )
                                    AiCompactChoiceChip(
                                        label = strings.aiSubStyleStreetSlang,
                                        selected = translationStyle == AiTranslationStyle.STREET_SLANG,
                                        enabled = !controlsLocked,
                                        onClick = { viewModel.selectAiTranslationStyle(AiTranslationStyle.STREET_SLANG) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("ai_style_street_slang")
                                    )
                                }
                                OutlinedTextField(
                                    value = customSystemPrompt,
                                    onValueChange = { viewModel.updateAiCustomSystemPrompt(it) },
                                    enabled = !controlsLocked,
                                    placeholder = {
                                        Text(
                                            text = strings.aiSubSystemPromptPlaceholder,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                                        )
                                    },
                                    trailingIcon = if (customSystemPrompt.isNotEmpty() && !controlsLocked) {
                                        {
                                            IconButton(
                                                onClick = { viewModel.updateAiCustomSystemPrompt("") },
                                                modifier = Modifier.size(28.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Close,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(15.dp)
                                                )
                                            }
                                        }
                                    } else null,
                                    textStyle = MaterialTheme.typography.bodySmall.copy(
                                        color = MaterialTheme.colorScheme.onSurface,
                                        fontSize = 12.sp,
                                        lineHeight = 16.5.sp
                                    ),
                                    minLines = 2,
                                    maxLines = 4,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("ai_custom_system_prompt_input")
                                )

                                // Explicit "keep it short" guidance right inside the System Prompt area
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (customSystemPrompt.isNotBlank()) {
                                        extColors.keyframeContainer
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    },
                                    border = BorderStroke(
                                        width = 1.dp,
                                        color = if (customSystemPrompt.isNotBlank()) {
                                            extColors.keyframe.copy(alpha = 0.55f)
                                        } else {
                                            extColors.subtleBorder.copy(alpha = 0.75f)
                                        }
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("ai_system_prompt_short_warning")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                                        verticalAlignment = Alignment.Top,
                                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.WarningAmber,
                                            contentDescription = null,
                                            tint = if (customSystemPrompt.isNotBlank()) {
                                                extColors.onKeyframeContainer
                                            } else {
                                                MaterialTheme.colorScheme.secondary
                                            },
                                            modifier = Modifier
                                                .padding(top = 1.dp)
                                                .size(14.dp)
                                        )
                                        Text(
                                            text = if (customSystemPrompt.isNotBlank()) {
                                                strings.aiSubSystemPromptActiveWarnPill
                                            } else {
                                                strings.aiSubSystemPromptShortWarning
                                            },
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontSize = 10.5.sp,
                                                lineHeight = 14.5.sp,
                                                fontWeight = if (customSystemPrompt.isNotBlank()) FontWeight.SemiBold else FontWeight.Normal
                                            ),
                                            color = if (customSystemPrompt.isNotBlank()) {
                                                extColors.onKeyframeContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = extColors.subtleBorder.copy(alpha = 0.65f))

                    // 4. Zero-permission private-storage model status & simultaneous parallel download progress
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (downloadProgressBringIntoViewRequester != null) {
                                    Modifier.bringIntoViewRequester(downloadProgressBringIntoViewRequester)
                                } else {
                                    Modifier
                                }
                            )
                            .testTag("ai_download_status_section"),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (downloadState.isDownloading) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = strings.aiSubDownloadingParallel(
                                        downloadState.activeModelIndex.coerceAtLeast(0),
                                        downloadState.totalModelsInBatch.coerceAtLeast(1)
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                LinearProgressIndicator(
                                    progress = { downloadState.percent / 100f },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(7.dp)
                                        .clip(RoundedCornerShape(4.dp)),
                                    color = MaterialTheme.colorScheme.primary,
                                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val speedMb = downloadState.speedBytesPerSec / (1024.0 * 1024.0)
                                    val speedPart = if (speedMb >= 0.05) {
                                        String.format(Locale.US, " · %.1f MB/s", speedMb)
                                    } else ""
                                    Text(
                                        text = "${AiSubtitlePlanner.formatModelSize(downloadState.downloadedBytes)} / " +
                                            "${AiSubtitlePlanner.formatModelSize(downloadState.totalBytes)} (${downloadState.percent}%)$speedPart",
                                        style = MonoLabelStyle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    TextButton(
                                        onClick = { viewModel.cancelAiModelDownload() },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(text = strings.aiSubActionCancel, style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            imageVector = if (allRequiredReady) Icons.Rounded.CheckCircle else Icons.Rounded.CloudDownload,
                                            contentDescription = null,
                                            tint = if (allRequiredReady) extColors.lossless else MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = if (allRequiredReady) {
                                                "${strings.aiSubModelsReadyBadge} ($installedSuiteCount/${allSuiteModels.size})"
                                            } else {
                                                strings.aiSubModelsMissingBadge(AiSubtitlePlanner.formatModelSize(missingBytes))
                                            },
                                            style = MonoLabelStyle.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                            color = if (allRequiredReady) extColors.lossless else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (hasAnyModelInstalled && !jobState.isRunning) {
                                        IconButton(
                                            onClick = { viewModel.deleteAllAiStackModels() },
                                            modifier = Modifier.size(30.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.DeleteOutline,
                                                contentDescription = strings.aiSubActionDeleteModels,
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(17.dp)
                                            )
                                        }
                                    }
                                }

                                Text(
                                    text = strings.aiSubPersistentStorageNote,
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp, lineHeight = 15.5.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.90f)
                                )
                                if (!downloadState.errorMessage.isNullOrBlank()) {
                                    Text(
                                        text = downloadState.errorMessage,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }

                    // 5. Completed / Failed status feedback after returning from Processing screen
                    if (jobState.stage == AiSubtitleStage.FAILED && !jobState.errorMessage.isNullOrBlank()) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f))
                        ) {
                            Text(
                                text = jobState.errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    } else if (jobState.stage == AiSubtitleStage.COMPLETED && jobState.detailMessage.isNotBlank()) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = extColors.losslessContainer,
                            border = BorderStroke(1.dp, extColors.lossless.copy(alpha = 0.35f))
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = extColors.lossless,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = jobState.detailMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = extColors.onLosslessContainer
                                )
                            }
                        }
                    }

                    // 6. Primary CTA: Download All Missing Models OR Launch Dedicated AI Processing Screen
                    if (!allRequiredReady) {
                        Button(
                            onClick = onDownloadModelsClick,
                            enabled = !downloadState.isDownloading && !jobState.isRunning,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .testTag("ai_download_models_button"),
                            shape = MaterialTheme.shapes.medium,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CloudDownload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = strings.aiSubActionDownloadModels(AiSubtitlePlanner.formatModelSize(missingBytes)),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    } else {
                        val canStartDirect = isDirectSubtitleTranslation &&
                            translationTarget != AiTranslationTarget.ORIGINAL_ONLY &&
                            !controlsLocked
                        val canStartAudio = !isDirectSubtitleTranslation && media.hasAudio && !controlsLocked
                        Button(
                            onClick = onStartGenerateClick,
                            enabled = canStartDirect || canStartAudio,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .testTag("ai_generate_subtitles_button"),
                            shape = MaterialTheme.shapes.medium,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary
                            )
                        ) {
                            Icon(
                                imageVector = if (isDirectSubtitleTranslation) Icons.Rounded.Translate else Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (isDirectSubtitleTranslation) {
                                    strings.aiSubActionTranslateLoaded
                                } else {
                                    strings.aiSubActionGenerate
                                },
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    // 7. Direct .SRT and .ASS export actions whenever subtitles exist in studio
                    if (hasSubtitles && !jobState.isRunning) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilledTonalButton(
                                onClick = { viewModel.exportSubtitlesAsFile(asAss = false) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("ai_export_srt_button"),
                                shape = MaterialTheme.shapes.medium
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.SaveAlt,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(text = strings.aiSubActionExportSrt, style = MaterialTheme.typography.labelLarge)
                            }
                            OutlinedButton(
                                onClick = { viewModel.exportSubtitlesAsFile(asAss = true) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("ai_export_ass_button"),
                                shape = MaterialTheme.shapes.medium,
                                border = BorderStroke(1.dp, extColors.subtleBorder)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.SaveAlt,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(text = strings.aiSubActionExportAss, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }

                    if (!exportBanner.isNullOrBlank()) {
                        Text(
                            text = exportBanner,
                            style = MonoLabelStyle,
                            color = extColors.lossless
                        )
                    }
                }
            }
        }
    }

    if (activeLangPicker != AiLangPickerMode.NONE) {
        val isPinnedPicker = activeLangPicker == AiLangPickerMode.PINNED_FROM_SOURCE ||
            activeLangPicker == AiLangPickerMode.PINNED_FROM_TARGET
        val isTarget = activeLangPicker == AiLangPickerMode.TARGET
        val excludedCodes = if (isPinnedPicker) {
            setOf("en")
        } else {
            setOf("en", pinnedSecondaryLang.code)
        }
        val currentSelectedCode = when (activeLangPicker) {
            AiLangPickerMode.TARGET -> activeTargetOtherCode
            AiLangPickerMode.SOURCE -> activeSourceOtherCode
            AiLangPickerMode.PINNED_FROM_SOURCE,
            AiLangPickerMode.PINNED_FROM_TARGET -> pinnedSecondaryLang.code
            AiLangPickerMode.NONE -> null
        }
        val pickerTitle = when (activeLangPicker) {
            AiLangPickerMode.TARGET -> strings.aiSubLangPickerTargetTitle
            AiLangPickerMode.SOURCE -> strings.aiSubLangPickerSourceTitle
            AiLangPickerMode.PINNED_FROM_SOURCE,
            AiLangPickerMode.PINNED_FROM_TARGET -> strings.aiSubLangPickerSecondaryTitle
            AiLangPickerMode.NONE -> ""
        }
        AiLanguagePickerDialog(
            title = pickerTitle,
            isTargetPicker = isTarget,
            excludeCodes = excludedCodes,
            selectedCode = currentSelectedCode,
            isTurkish = isTurkish,
            onSelect = { code ->
                when (activeLangPicker) {
                    AiLangPickerMode.TARGET -> viewModel.selectAiCustomTargetLanguage(code)
                    AiLangPickerMode.SOURCE -> viewModel.selectAiCustomSourceLanguage(code)
                    AiLangPickerMode.PINNED_FROM_SOURCE ->
                        viewModel.setAiPinnedSecondaryLanguage(code, applyToSource = true)
                    AiLangPickerMode.PINNED_FROM_TARGET ->
                        viewModel.setAiPinnedSecondaryLanguage(code, applyToTarget = true)
                    AiLangPickerMode.NONE -> Unit
                }
                activeLangPicker = AiLangPickerMode.NONE
            },
            onDismiss = { activeLangPicker = AiLangPickerMode.NONE }
        )
    }
}

@Composable
private fun AiPipelineWorkflowShowcase(
    activeAsrEngine: AiAsrEngine,
    needsTranslation: Boolean,
    isTurkish: Boolean
) {
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current
    val primary = MaterialTheme.colorScheme.primary
    val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ai_pipeline_overview_box"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.background,
        border = BorderStroke(1.dp, extColors.subtleBorder.copy(alpha = 0.9f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp)
        ) {
            // Editorial header row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = strings.aiSubWorkflowTitle,
                    fontFamily = PlayfairDisplayFontFamily,
                    fontStyle = FontStyle.Italic,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = primary,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, primary.copy(alpha = 0.25f))
                ) {
                    Text(
                        text = if (isTurkish) "%100 Çevrimdışı" else "100% Offline",
                        style = MonoLabelStyle.copy(fontSize = 9.sp, fontWeight = FontWeight.SemiBold),
                        color = primary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // STAGE 01: Audio -> Silero VAD -> Smart-Turn v3.2
            AiSchematicStageCard(
                stepNum = "01",
                title = strings.aiSubWorkflowStep1Title,
                icon = Icons.Rounded.GraphicEq,
                isActive = true
            ) {
                AiSchematicMiniFlowRow(
                    nodes = listOf(
                        if (isTurkish) "16 kHz Ses" else "16 kHz Audio",
                        "Silero VAD",
                        "Smart-Turn v3.2"
                    ),
                    accentColor = primary,
                    isActive = true
                )
                Text(
                    text = if (isTurkish) {
                        "Konuşma bölgeleri & doğal cümle sınırları"
                    } else {
                        "Speech detection & natural sentence turns"
                    },
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AiSchematicFlowConnector(
                color = primary.copy(alpha = 0.65f),
                dashed = false
            )

            // STAGE 02: 3-Specialist ASR Routing Diagram
            AiSchematicStageCard(
                stepNum = "02",
                title = strings.aiSubWorkflowStep2Title,
                icon = Icons.Rounded.RecordVoiceOver,
                isActive = true
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AiSchematicAsrBranch(
                        langBadge = "EN · 24 EU",
                        modelName = "Parakeet Ultra 0.6B",
                        specTag = "TDT INT8",
                        highlighted = activeAsrEngine == AiAsrEngine.PARAKEET_ULTRA || activeAsrEngine == AiAsrEngine.AUTO_ALL,
                        modifier = Modifier.testTag("ai_asr_branch_parakeet")
                    )
                    AiSchematicAsrBranch(
                        langBadge = if (isTurkish) "Asya · 11" else "Asia · 11",
                        modelName = "Qwen3-ASR 0.6B",
                        specTag = "INT8",
                        highlighted = activeAsrEngine == AiAsrEngine.QWEN3_ASR || activeAsrEngine == AiAsrEngine.AUTO_ALL,
                        modifier = Modifier.testTag("ai_asr_branch_qwen")
                    )
                    AiSchematicAsrBranch(
                        langBadge = "TR",
                        modelName = "Balbal-v2-Manas",
                        specTag = "40 ms CTC",
                        highlighted = activeAsrEngine == AiAsrEngine.BALBAL_MANAS_TR || activeAsrEngine == AiAsrEngine.AUTO_ALL,
                        modifier = Modifier.testTag("ai_asr_branch_balbal")
                    )
                }
            }

            AiSchematicFlowConnector(
                color = if (needsTranslation) primary.copy(alpha = 0.65f) else mutedColor,
                dashed = !needsTranslation
            )

            // STAGE 03: Tencent Hy-MT3-1.8B INT8 Contextual Translation (always fully visible)
            AiSchematicStageCard(
                stepNum = "03",
                title = strings.aiSubWorkflowStep3Title,
                icon = Icons.Rounded.Translate,
                isActive = needsTranslation,
                statusBadge = if (needsTranslation) {
                    if (isTurkish) "GPU · AKTİF" else "GPU · ACTIVE"
                } else {
                    if (isTurkish) "ATLANIR" else "SKIPPED"
                },
                modifier = Modifier.testTag("ai_pipeline_mt3_node")
            ) {
                // Dedicated unclipped Hy-MT3-1.8B model banner
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ai_pipeline_mt3_badge"),
                    shape = RoundedCornerShape(7.dp),
                    color = if (needsTranslation) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.62f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                    },
                    border = BorderStroke(
                        1.dp,
                        if (needsTranslation) primary.copy(alpha = 0.38f) else extColors.subtleBorder.copy(alpha = 0.65f)
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 9.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Tencent Hy-MT3-1.8B INT8",
                            style = MonoLabelStyle.copy(
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            ),
                            color = if (needsTranslation) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Surface(
                            shape = RoundedCornerShape(5.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, extColors.subtleBorder.copy(alpha = 0.7f))
                        ) {
                            Text(
                                text = "LiteRT-LM",
                                style = MonoLabelStyle.copy(fontSize = 8.5.sp, fontWeight = FontWeight.SemiBold),
                                color = if (needsTranslation) primary.copy(alpha = 0.9f) else mutedColor,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.5.dp)
                            )
                        }
                    }
                }

                if (needsTranslation) {
                    AiSchematicMiniFlowRow(
                        nodes = listOf(
                            if (isTurkish) "Bağlam Grubu" else "Context Batch",
                            "Hy-MT3-1.8B",
                            if (isTurkish) "102 Dil" else "102 Langs"
                        ),
                        accentColor = primary,
                        isActive = true
                    )
                } else {
                    Text(
                        text = strings.aiSubWorkflowStep3Off,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp, lineHeight = 14.5.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f)
                    )
                }
            }

            AiSchematicFlowConnector(
                color = primary.copy(alpha = 0.55f),
                dashed = false,
                heightDp = 14
            )

            // Final Studio Output Pill
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(9.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, primary.copy(alpha = 0.28f))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Subtitles,
                        contentDescription = null,
                        tint = primary,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    AutoFitSingleLineText(
                        text = if (isTurkish) {
                            "Altyazı Stüdyosu · .SRT / .ASS · Softsub & Hardsub"
                        } else {
                            "Subtitle Studio · .SRT / .ASS · Softsub & Hardsub"
                        },
                        style = MonoLabelStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                        color = primary,
                        minFontSize = 8.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun AiSchematicStageCard(
    stepNum: String,
    title: String,
    icon: ImageVector,
    isActive: Boolean,
    statusBadge: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val extColors = LocalExtendedColors.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (isActive) primary.copy(alpha = 0.28f) else extColors.subtleBorder.copy(alpha = 0.65f)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (isActive) primary.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Text(
                        text = stepNum,
                        style = MonoLabelStyle.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold),
                        color = if (isActive) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 5.5.dp, vertical = 1.5.dp)
                    )
                }
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (isActive) primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = title,
                    fontFamily = SpaceGroteskFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.5.sp,
                    color = if (isActive) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                if (statusBadge != null) {
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = if (isActive) extColors.losslessContainer else MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(
                            1.dp,
                            if (isActive) extColors.lossless.copy(alpha = 0.4f) else extColors.subtleBorder.copy(alpha = 0.6f)
                        )
                    ) {
                        Text(
                            text = statusBadge,
                            style = MonoLabelStyle.copy(fontSize = 8.5.sp, fontWeight = FontWeight.Bold),
                            color = if (isActive) extColors.onLosslessContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.5.dp)
                        )
                    }
                }
            }
            content()
        }
    }
}

@Composable
private fun AiSchematicFlowConnector(
    color: Color,
    dashed: Boolean,
    heightDp: Int = 18
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(heightDp.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(
            modifier = Modifier
                .width(18.dp)
                .height(heightDp.dp)
        ) {
            val cx = size.width / 2f
            val topY = 2.dp.toPx()
            val tipY = size.height - 2.dp.toPx()
            val arrowHalf = 3.6.dp.toPx()
            val arrowHeight = 4.2.dp.toPx()
            val strokePx = 1.4.dp.toPx()

            drawCircle(
                color = color,
                radius = 1.8.dp.toPx(),
                center = Offset(cx, topY)
            )
            drawLine(
                color = color,
                start = Offset(cx, topY + 1.5.dp.toPx()),
                end = Offset(cx, tipY - 1.dp.toPx()),
                strokeWidth = strokePx,
                cap = StrokeCap.Round,
                pathEffect = if (dashed) {
                    PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
                } else null
            )
            val arrowPath = Path().apply {
                moveTo(cx - arrowHalf, tipY - arrowHeight)
                lineTo(cx, tipY)
                lineTo(cx + arrowHalf, tipY - arrowHeight)
            }
            drawPath(
                path = arrowPath,
                color = color,
                style = Stroke(
                    width = strokePx,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round
                )
            )
        }
    }
}

@Composable
private fun AiSchematicMiniFlowRow(
    nodes: List<String>,
    accentColor: Color,
    isActive: Boolean
) {
    val extColors = LocalExtendedColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        nodes.forEachIndexed { index, label ->
            Surface(
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(6.dp),
                color = MaterialTheme.colorScheme.background,
                border = BorderStroke(
                    1.dp,
                    if (isActive) extColors.subtleBorder.copy(alpha = 0.85f) else extColors.subtleBorder.copy(alpha = 0.45f)
                )
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    AutoFitSingleLineText(
                        text = label,
                        style = MonoLabelStyle.copy(fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold),
                        color = if (isActive) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        minFontSize = 7.5.sp
                    )
                }
            }
            if (index < nodes.lastIndex) {
                Canvas(
                    modifier = Modifier
                        .width(12.dp)
                        .height(12.dp)
                ) {
                    val cy = size.height / 2f
                    val startX = 1.5.dp.toPx()
                    val endX = size.width - 1.5.dp.toPx()
                    val head = 2.6.dp.toPx()
                    val strokePx = 1.25.dp.toPx()
                    val arrowColor = accentColor.copy(alpha = if (isActive) 0.7f else 0.35f)
                    drawLine(
                        color = arrowColor,
                        start = Offset(startX, cy),
                        end = Offset(endX, cy),
                        strokeWidth = strokePx,
                        cap = StrokeCap.Round
                    )
                    val headPath = Path().apply {
                        moveTo(endX - head, cy - head)
                        lineTo(endX, cy)
                        lineTo(endX - head, cy + head)
                    }
                    drawPath(
                        path = headPath,
                        color = arrowColor,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            }
        }
    }
}

@Composable
private fun AiSchematicAsrBranch(
    langBadge: String,
    modelName: String,
    specTag: String,
    highlighted: Boolean,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val extColors = LocalExtendedColors.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(7.dp),
        color = if (highlighted) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.background
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (highlighted) primary.copy(alpha = 0.36f) else extColors.subtleBorder.copy(alpha = 0.6f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (highlighted) primary else extColors.subtleBorder)
            )
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = if (highlighted) primary.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant
            ) {
                Text(
                    text = langBadge,
                    style = MonoLabelStyle.copy(fontSize = 8.5.sp, fontWeight = FontWeight.Bold),
                    color = if (highlighted) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.5.dp)
                )
            }
            Text(
                text = modelName,
                style = MonoLabelStyle.copy(
                    fontSize = 10.sp,
                    fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Normal
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = specTag,
                style = MonoLabelStyle.copy(fontSize = 8.5.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AiLanguagePickerDialog(
    title: String,
    isTargetPicker: Boolean,
    excludeCodes: Set<String> = setOf("en", "tr"),
    selectedCode: String?,
    isTurkish: Boolean,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current
    var query by remember { mutableStateOf("") }
    val filtered = remember(query, isTurkish, isTargetPicker, excludeCodes) {
        AiLanguageCatalog.filterLanguagesExcluding(
            query = query,
            isTurkish = isTurkish,
            isTarget = isTargetPicker,
            excludeCodes = excludeCodes
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.76f)
                .testTag("ai_lang_picker_dialog"),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, extColors.subtleBorder),
            tonalElevation = 3.dp
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header with Close IconButton first so opening the dialog does not auto-focus the search input
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = strings.actionClose,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider(color = extColors.subtleBorder.copy(alpha = 0.7f))

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ai_lang_picker_search"),
                        singleLine = true,
                        placeholder = {
                            Text(
                                text = strings.aiSubLangPickerSearchPlaceholder,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        trailingIcon = if (query.isNotEmpty()) {
                            {
                                IconButton(onClick = { query = "" }) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        } else null
                    )

                    if (filtered.isEmpty()) {
                        Text(
                            text = strings.aiSubLangPickerEmpty,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 14.dp)
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .testTag("ai_lang_picker_list")
                        ) {
                            items(filtered, key = { it.code }) { lang ->
                                val isSelected = selectedCode.equals(lang.code, ignoreCase = true)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onSelect(lang.code) }
                                        .padding(horizontal = 8.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = lang.localizedName(isTurkish),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (isTurkish && !lang.turkishName.equals(lang.englishName, ignoreCase = true)) {
                                            Text(
                                                text = lang.englishName,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        if (!isTargetPicker && lang.asrEngine != null) {
                                            val engineTag = when (lang.asrEngine) {
                                                AiAsrEngine.QWEN3_ASR -> "Qwen3-ASR"
                                                AiAsrEngine.BALBAL_MANAS_TR -> "Balbal-v2"
                                                else -> "Parakeet Ultra"
                                            }
                                            Text(
                                                text = engineTag,
                                                style = MonoLabelStyle.copy(fontSize = 9.5.sp),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f)
                                            )
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = if (isSelected) {
                                                MaterialTheme.colorScheme.primaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceVariant
                                            }
                                        ) {
                                            Text(
                                                text = lang.code.uppercase(Locale.US),
                                                style = MonoLabelStyle,
                                                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                        if (isSelected) {
                                            Icon(
                                                imageVector = Icons.Rounded.Check,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                }
                                HorizontalDivider(color = extColors.subtleBorder.copy(alpha = 0.45f))
                            }
                        }
                    }
                }

                HorizontalDivider(color = extColors.subtleBorder.copy(alpha = 0.7f))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(strings.actionClose)
                    }
                }
            }
        }
    }
}

@Composable
private fun AiCustomizableSecondLangChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    editContentDescription: String,
    editTestTag: String,
    onSelect: () -> Unit,
    onEditClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val extColors = LocalExtendedColors.current
    val fg = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    val dividerColor = if (selected) {
        MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.28f)
    } else {
        extColors.subtleBorder.copy(alpha = 0.85f)
    }
    Surface(
        modifier = modifier.clip(RoundedCornerShape(10.dp)),
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else extColors.subtleBorder
        )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .clickable(enabled = enabled, onClick = onSelect)
                    .padding(start = 6.dp, end = 3.dp, top = 7.dp, bottom = 7.dp)
            ) {
                AutoFitSingleLineText(
                    text = label,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                    ),
                    color = fg,
                    minFontSize = 9.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(16.dp)
                    .background(dividerColor)
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .clickable(enabled = enabled, onClick = onEditClick)
                    .padding(horizontal = 5.dp, vertical = 7.dp)
                    .testTag(editTestTag)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Edit,
                    contentDescription = editContentDescription,
                    tint = fg.copy(alpha = 0.85f),
                    modifier = Modifier.size(12.dp)
                )
            }
        }
    }
}

@Composable
private fun AiCompactChoiceChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val extColors = LocalExtendedColors.current
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else extColors.subtleBorder
        )
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 7.dp)
        ) {
            AutoFitSingleLineText(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                ),
                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                minFontSize = 9.5.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}
