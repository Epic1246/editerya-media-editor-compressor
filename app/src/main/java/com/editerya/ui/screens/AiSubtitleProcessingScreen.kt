package com.editerya.ui.screens

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.editerya.domain.AiSubtitleJobState
import com.editerya.domain.AiSubtitlePlanner
import com.editerya.domain.AiSubtitlePreviewGroup
import com.editerya.domain.AiSubtitleStage
import com.editerya.domain.LocalAppStrings
import com.editerya.service.CpuPerformanceBooster
import com.editerya.ui.components.AutoFitSingleLineText
import com.editerya.ui.theme.LocalExtendedColors
import com.editerya.ui.theme.MonoCodeStyle
import com.editerya.ui.theme.MonoLabelStyle
import com.editerya.ui.theme.PlayfairDisplayFontFamily
import java.util.Locale

private enum class AiProcPhase { RUNNING, COMPLETED, FAILED }

/**
 * Dedicated Cream & Cello editorial processing screen for on-device AI auto-subtitling
 * (`Whisper Large-v3-Turbo + Silero VAD + Hy-MT3-1.8B` inside isolated `:encoder`).
 *
 * Mirrors [ProcessingScreen] with:
 * - Stage pill, large percentage, Playfair engine subtitle, thick rounded progress bar
 * - Classic telemetry bar (`current / total · 3.42x · units · elapsed`)
 * - Live CPU core status (`8/8 çekirdek aktif (2.63 GHz) · Uyandırma kilidi aktif.`)
 * - Wide editorial live preview feed updating ONLY once per completed ~60s chunk or 8-cue batch
 *   so users can read both original and translated paragraphs side-by-side with zero inference lag.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiSubtitleProcessingScreen(
    state: AiSubtitleJobState,
    exportBanner: String?,
    isActiveStage: Boolean = true,
    onCancel: () -> Unit,
    onExportSrt: () -> Unit,
    onExportAss: () -> Unit,
    onOpenStudio: () -> Unit,
    onBackToSettings: () -> Unit
) {
    BackHandler(enabled = isActiveStage) {
        if (!state.isRunning) {
            onBackToSettings()
        }
    }

    val extColors = LocalExtendedColors.current
    val strings = LocalAppStrings.current
    var showCancelConfirmDialog by remember { mutableStateOf(false) }

    LaunchedEffect(!state.isRunning) {
        if (!state.isRunning) {
            showCancelConfirmDialog = false
        }
    }

    val phase = when {
        state.isRunning -> AiProcPhase.RUNNING
        state.stage == AiSubtitleStage.COMPLETED -> AiProcPhase.COMPLETED
        else -> AiProcPhase.FAILED
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = strings.aiSubScreenTitle,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (state.mediaFileName.isNotBlank()) {
                            Text(
                                text = state.mediaFileName,
                                style = MonoLabelStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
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
                border = BorderStroke(1.dp, extColors.subtleBorder)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    when (phase) {
                        AiProcPhase.RUNNING -> {
                            OutlinedButton(
                                onClick = { showCancelConfirmDialog = true },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp)
                                    .testTag("ai_cancel_processing_button"),
                                shape = MaterialTheme.shapes.small,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                )
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(strings.actionCancel)
                            }
                        }

                        AiProcPhase.COMPLETED -> {
                            Button(
                                onClick = onOpenStudio,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp)
                                    .testTag("ai_open_studio_button"),
                                shape = MaterialTheme.shapes.small
                            ) {
                                Icon(Icons.Rounded.Subtitles, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(strings.aiSubActionOpenStudio)
                            }
                        }

                        AiProcPhase.FAILED -> {
                            Button(
                                onClick = onBackToSettings,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp)
                                    .testTag("ai_failed_back_button"),
                                shape = MaterialTheme.shapes.small
                            ) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(strings.actionBackToSettings)
                            }
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        AnimatedContent(
            targetState = phase,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            transitionSpec = {
                (fadeIn(tween(240)) + slideInVertically(tween(260)) { it / 18 }) togetherWith
                    fadeOut(tween(160))
            },
            label = "ai_processing_phase_transition"
        ) { targetPhase ->
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                when (targetPhase) {
                    AiProcPhase.RUNNING -> {
                        item(key = "ai_monitor_card") {
                            AiRunningMonitorCard(state = state)
                        }
                        if (state.previewGroups.isEmpty()) {
                            if (state.stage == AiSubtitleStage.TRANSLATING) {
                                item(key = "ai_live_feed_empty") {
                                    AiLiveFeedEmptyCard()
                                }
                            }
                        } else {
                            item(key = "ai_live_feed_carousel") {
                                AiPreviewGroupCarousel(groups = state.previewGroups)
                            }
                        }
                        if (state.activeEngineStamps.isNotEmpty()) {
                            item(key = "ai_engine_stamps") {
                                ModestAiEngineStamps(stamps = state.activeEngineStamps)
                            }
                        }
                    }

                    AiProcPhase.COMPLETED -> {
                        item(key = "ai_completed_banner") {
                            AiCompletedSummaryCard(
                                state = state,
                                exportBanner = exportBanner,
                                onExportSrt = onExportSrt,
                                onExportAss = onExportAss
                            )
                        }
                        if (state.previewGroups.isNotEmpty()) {
                            item(key = "ai_completed_feed_carousel") {
                                AiPreviewGroupCarousel(groups = state.previewGroups)
                            }
                        }
                    }

                    AiProcPhase.FAILED -> {
                        item(key = "ai_failed_card") {
                            AiFailureCard(errorMessage = state.errorMessage ?: strings.errUnknown)
                        }
                    }
                }
            }
        }
    }

    if (showCancelConfirmDialog && isActiveStage && state.isRunning) {
        AlertDialog(
            onDismissRequest = { showCancelConfirmDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            icon = {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(28.dp)
                )
            },
            title = {
                Text(
                    text = strings.cancelConfirmTitle,
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Text(
                    text = strings.cancelConfirmBody,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showCancelConfirmDialog = false
                        onCancel()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.testTag("ai_cancel_confirm_yes_button")
                ) {
                    Text(strings.cancelConfirmYes)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showCancelConfirmDialog = false },
                    modifier = Modifier.testTag("ai_cancel_confirm_no_button")
                ) {
                    Text(strings.cancelConfirmKeepRunning)
                }
            }
        )
    }
}

@Composable
private fun AiRunningMonitorCard(state: AiSubtitleJobState) {
    val primary = MaterialTheme.colorScheme.primary
    val extColors = LocalExtendedColors.current
    val strings = LocalAppStrings.current

    val stageTag = when (state.stage) {
        AiSubtitleStage.EXTRACTING_AUDIO -> strings.aiSubStepTagAudio
        AiSubtitleStage.TRANSCRIBING -> strings.aiSubStepTagAsr
        AiSubtitleStage.TRANSLATING -> strings.aiSubStepTagTranslate
        else -> strings.aiSubStepTagAsr
    }

    val isDirectSubtitleTranslation = state.totalSteps == 1 && state.stage == AiSubtitleStage.TRANSLATING
    val summaryBanner = buildString {
        if (isDirectSubtitleTranslation) {
            append(strings.aiSubDirectTranslateBannerLabel)
            append(" · Hy-MT3-1.8B")
        } else {
            append("Silero VAD + Smart-Turn v3.2")
            val knownAsr = state.activeEngineLabel.takeIf {
                it == "Balbal-v2-Manas" || it == "Parakeet Ultra" || it == "Qwen3-ASR 0.6B"
            }
            append(" · ").append(knownAsr ?: strings.aiSubAutoAsrLabel)
            if (state.totalSteps >= 3 || !state.translatedTargetLanguage.isNullOrBlank()) {
                append(" · Hy-MT3-1.8B")
            }
        }
        val det = state.detectedLanguage?.takeUnless { it.equals("SUB", ignoreCase = true) }?.uppercase(Locale.US)
        val tgt = state.translatedTargetLanguage?.uppercase(Locale.US)
        if (!det.isNullOrBlank() && !tgt.isNullOrBlank()) {
            append(" · ").append(det).append(" → ").append(tgt)
        } else if (!det.isNullOrBlank()) {
            append(" · ").append(det)
        } else if (!tgt.isNullOrBlank()) {
            append(" · → ").append(tgt)
        }
    }

    val telemetryLine = buildAiTelemetryLine(state = state, strings = strings)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ai_running_monitor_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, primary.copy(alpha = 0.4f)),
        tonalElevation = 2.dp
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(
                    shape = CircleShape,
                    color = primary.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = strings.aiSubStepBadge(state.stepIndex, state.totalSteps, stageTag),
                        style = MaterialTheme.typography.labelSmall,
                        color = primary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }

                Text(
                    text = strings.formatPercent(state.percent.coerceIn(0, 100)),
                    style = MaterialTheme.typography.displaySmall,
                    color = primary
                )
            }

            Spacer(Modifier.height(8.dp))

            Text(
                text = state.detailMessage.ifBlank { strings.aiSubStageExtractingAudio },
                style = MaterialTheme.typography.titleMedium
            )

            Spacer(Modifier.height(4.dp))

            AutoFitSingleLineText(
                text = summaryBanner,
                style = MonoLabelStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("ai_processing_active_models_banner")
            )

            Spacer(Modifier.height(14.dp))

            AiStageStepperRow(
                currentStep = state.stepIndex,
                totalSteps = state.totalSteps,
                isTranslatingMode = state.stage == AiSubtitleStage.TRANSLATING || !state.translatedTargetLanguage.isNullOrBlank()
            )

            Spacer(Modifier.height(14.dp))

            val fraction = (state.percent / 100f).coerceIn(0f, 1f)
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(CircleShape),
                color = primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                strokeCap = StrokeCap.Round
            )

            Spacer(Modifier.height(16.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.background,
                border = BorderStroke(1.dp, extColors.subtleBorder)
            ) {
                AutoFitSingleLineText(
                    text = telemetryLine,
                    style = MonoCodeStyle.copy(fontWeight = FontWeight.SemiBold, fontSize = 12.sp),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                        .testTag("ai_live_telemetry_line")
                )
            }

            Spacer(Modifier.height(10.dp))

            val staticCpuSummary = remember(strings) { CpuPerformanceBooster.describeCpuBoostSummary(strings) }
            val liveCpu = state.liveCpuStatus
            val cpuSummary = if (liveCpu != null) {
                CpuPerformanceBooster.formatLiveCpuSummary(liveCpu, strings)
            } else {
                staticCpuSummary
            }
            val isCpuDegraded = liveCpu?.isRestrictedOrThrottled == true
            Text(
                text = "$cpuSummary · ${strings.wakeLockActiveSuffix}",
                style = MaterialTheme.typography.bodySmall,
                color = if (isCpuDegraded) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("ai_live_cpu_status_text")
            )

            if (Build.VERSION.SDK_INT >= 36) {
                val context = LocalContext.current
                val lifecycleOwner = LocalLifecycleOwner.current
                var canPromote by remember {
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    mutableStateOf(runCatching { nm?.canPostPromotedNotifications() ?: true }.getOrDefault(true))
                }
                DisposableEffect(lifecycleOwner, context) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                            canPromote = runCatching { nm?.canPostPromotedNotifications() ?: true }.getOrDefault(true)
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }
                if (!canPromote) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            val promoIntent = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
                                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            }
                            runCatching { context.startActivity(promoIntent) }.onFailure {
                                val fallback = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                }
                                runCatching { context.startActivity(fallback) }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("ai_enable_magic_capsule_button"),
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Text(
                            text = strings.enableMagicCapsuleButton,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }
        }
    }
}

private fun buildAiTelemetryLine(
    state: AiSubtitleJobState,
    strings: com.editerya.domain.AppStrings
): String {
    val parts = ArrayList<String>(4)
    val cur = state.processedTimeSec
    val tot = state.totalDurationSec
    if (cur != null && tot != null && tot > 0.1) {
        parts.add("${AiSubtitlePlanner.formatClockSec(cur)} / ${AiSubtitlePlanner.formatClockSec(tot)}")
    } else if (cur != null && cur > 0.0) {
        parts.add(AiSubtitlePlanner.formatClockSec(cur))
    }

    state.speedFactor?.takeIf { it.isFinite() && it > 0.01 }?.let { spd ->
        parts.add(String.format(Locale.US, "%.2fx", spd))
    }

    if (state.stage == AiSubtitleStage.TRANSLATING || state.stage == AiSubtitleStage.TRANSCRIBING) {
        state.tokensPerSec?.takeIf { it.isFinite() && it >= 0.5 }?.let { tps ->
            val unit = if (strings.language == com.editerya.domain.AppLanguage.TR) "tok/sn" else "tok/s"
            parts.add(String.format(Locale.US, "%.1f %s", tps, unit))
        }
    }

    if (state.totalUnits > 0) {
        when (state.stage) {
            AiSubtitleStage.TRANSCRIBING -> parts.add(
                strings.aiSubTelemetryChunks(state.processedUnits, state.totalUnits)
            )
            AiSubtitleStage.TRANSLATING -> parts.add(
                strings.aiSubTelemetryLines(state.processedUnits, state.totalUnits)
            )
            else -> Unit
        }
    }

    return if (parts.isEmpty()) "..." else parts.joinToString("  ·  ")
}

@Composable
private fun AiStageStepperRow(
    currentStep: Int,
    totalSteps: Int,
    isTranslatingMode: Boolean = false
) {
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current
    val primary = MaterialTheme.colorScheme.primary
    val steps = when {
        totalSteps <= 1 -> listOf(1 to strings.aiSubStepTagTranslate)
        totalSteps >= 3 -> listOf(
            1 to strings.aiSubStepTagAudio,
            2 to strings.aiSubStepTagAsr,
            3 to strings.aiSubStepTagTranslate
        )
        else -> listOf(
            1 to strings.aiSubStepTagAudio,
            2 to if (isTranslatingMode) strings.aiSubStepTagTranslate else strings.aiSubStepTagAsr
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ai_stage_stepper_row"),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        steps.forEach { (idx, label) ->
            val isDone = idx < currentStep
            val isActive = idx == currentStep
            val bg = when {
                isDone -> extColors.losslessContainer
                isActive -> primary.copy(alpha = 0.14f)
                else -> MaterialTheme.colorScheme.background
            }
            val border = when {
                isDone -> extColors.lossless.copy(alpha = 0.45f)
                isActive -> primary.copy(alpha = 0.55f)
                else -> extColors.subtleBorder
            }
            val ink = when {
                isDone -> extColors.onLosslessContainer
                isActive -> primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Surface(
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(8.dp),
                color = bg,
                border = BorderStroke(1.dp, border)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = if (isDone) "✓ $label" else "$idx · $label",
                        style = MonoLabelStyle.copy(
                            fontSize = 10.5.sp,
                            fontWeight = if (isActive || isDone) FontWeight.Bold else FontWeight.Medium
                        ),
                        color = ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun AiLiveFeedEmptyCard() {
    val extColors = LocalExtendedColors.current
    val strings = LocalAppStrings.current
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ai_live_feed_waiting_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, extColors.subtleBorder)
    ) {
        Text(
            text = strings.aiSubFeedWaitingPlaceholder,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontFamily = PlayfairDisplayFontFamily,
                fontStyle = FontStyle.Italic,
                lineHeight = 21.sp
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(18.dp)
        )
    }
}

@Composable
private fun AiPreviewGroupCarousel(
    groups: List<AiSubtitlePreviewGroup>
) {
    // Chronological left-to-right order (#1, #2, ... latest) with smooth animated horizontal swipe
    val ordered = remember(groups) { groups.asReversed() }
    val pagerState = rememberPagerState(
        initialPage = (ordered.size - 1).coerceAtLeast(0),
        pageCount = { ordered.size }
    )

    LaunchedEffect(ordered.size) {
        if (ordered.isNotEmpty()) {
            val target = ordered.lastIndex
            if (pagerState.currentPage != target) {
                pagerState.animateScrollToPage(
                    page = target,
                    animationSpec = tween(durationMillis = 360)
                )
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ai_preview_horizontal_carousel"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        HorizontalPager(
            state = pagerState,
            pageSpacing = 10.dp,
            contentPadding = PaddingValues(horizontal = 2.dp),
            beyondViewportPageCount = 1,
            modifier = Modifier.fillMaxWidth()
        ) { pageIdx ->
            val group = ordered[pageIdx]
            AiPreviewGroupCard(
                group = group,
                isLatest = pageIdx == ordered.lastIndex,
                pagePositionLabel = "${pageIdx + 1}/${ordered.size}"
            )
        }

        if (ordered.size > 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val active = pagerState.currentPage
                val startIdx = (active - 3).coerceAtLeast(0)
                val endIdx = (startIdx + 6).coerceAtMost(ordered.lastIndex)
                for (i in startIdx..endIdx) {
                    val isCurrent = i == active
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 3.dp)
                            .size(width = if (isCurrent) 16.dp else 6.dp, height = 6.dp)
                            .clip(CircleShape)
                            .background(
                                if (isCurrent) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.28f)
                            )
                    )
                }
            }
        }
    }
}

@Composable
private fun AiPreviewGroupCard(
    group: AiSubtitlePreviewGroup,
    isLatest: Boolean,
    pagePositionLabel: String = ""
) {
    val extColors = LocalExtendedColors.current
    val strings = LocalAppStrings.current
    val primary = MaterialTheme.colorScheme.primary
    val borderColor = if (isLatest) primary.copy(alpha = 0.45f) else extColors.subtleBorder

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ai_preview_group_${group.id}"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(if (isLatest) 1.25.dp else 1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (isLatest) primary.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Text(
                            text = "#${group.groupNumber}",
                            style = MonoLabelStyle.copy(fontWeight = FontWeight.Bold),
                            color = if (isLatest) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = group.timeRangeLabel,
                        style = MonoLabelStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (isLatest) {
                        Surface(
                            shape = CircleShape,
                            color = extColors.losslessContainer
                        ) {
                            Text(
                                text = strings.aiSubFeedLatestBadge,
                                style = MonoLabelStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                                color = extColors.onLosslessContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                    if (pagePositionLabel.isNotBlank()) {
                        Text(
                            text = pagePositionLabel,
                            style = MonoLabelStyle.copy(fontSize = 10.5.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Single clean full-width card showing ONLY the completed translated (or original-only) block
            val displayText = group.translatedParagraph?.takeIf { it.isNotBlank() } ?: group.sourceParagraph
            val isTranslated = !group.translatedParagraph.isNullOrBlank()
            val headerTag = if (isTranslated) {
                strings.aiSubFeedTranslatedLabel(group.targetLangCode ?: "")
            } else {
                strings.aiSubFeedOriginalLabel(group.sourceLangCode)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 128.dp, max = 250.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(
                        if (isTranslated) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.34f)
                        else MaterialTheme.colorScheme.background
                    )
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = headerTag,
                    style = MonoLabelStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                    color = primary
                )
                Text(
                    text = displayText,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 13.5.sp,
                        lineHeight = 20.sp,
                        fontWeight = if (isTranslated) FontWeight.Medium else FontWeight.Normal
                    ),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun AiCompletedSummaryCard(
    state: AiSubtitleJobState,
    exportBanner: String?,
    onExportSrt: () -> Unit,
    onExportAss: () -> Unit
) {
    val extColors = LocalExtendedColors.current
    val strings = LocalAppStrings.current

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = extColors.losslessContainer,
        border = BorderStroke(1.dp, extColors.lossless.copy(alpha = 0.45f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(extColors.lossless.copy(alpha = 0.18f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = extColors.lossless,
                        modifier = Modifier.size(26.dp)
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.successTitle,
                        style = MaterialTheme.typography.titleLarge,
                        color = extColors.onLosslessContainer
                    )
                    Text(
                        text = state.detailMessage.ifBlank { strings.aiSubStageDone(state.generatedCueCount) },
                        style = MaterialTheme.typography.bodySmall,
                        color = extColors.onLosslessContainer.copy(alpha = 0.9f)
                    )
                    val metaParts = buildList {
                        val det = state.detectedLanguage?.uppercase(Locale.US)
                        val tgt = state.translatedTargetLanguage?.uppercase(Locale.US)
                        if (!det.isNullOrBlank() && !tgt.isNullOrBlank()) {
                            add("$det → $tgt")
                        } else if (!det.isNullOrBlank()) {
                            add(det)
                        }
                    }.joinToString(" · ")
                    if (metaParts.isNotBlank()) {
                        Text(
                            text = metaParts,
                            style = MonoLabelStyle,
                            color = extColors.onLosslessContainer.copy(alpha = 0.85f),
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onExportSrt,
                    modifier = Modifier.weight(1f),
                    shape = MaterialTheme.shapes.small
                ) {
                    Icon(Icons.Rounded.SaveAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(text = strings.aiSubActionExportSrt, style = MaterialTheme.typography.labelLarge)
                }
                OutlinedButton(
                    onClick = onExportAss,
                    modifier = Modifier.weight(1f),
                    shape = MaterialTheme.shapes.small,
                    border = BorderStroke(1.dp, extColors.lossless.copy(alpha = 0.45f))
                ) {
                    Icon(Icons.Rounded.SaveAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(text = strings.aiSubActionExportAss, style = MaterialTheme.typography.labelLarge)
                }
            }

            if (!exportBanner.isNullOrBlank()) {
                Text(
                    text = exportBanner,
                    style = MonoLabelStyle,
                    color = extColors.onLosslessContainer
                )
            }
        }
    }
}

@Composable
private fun AiFailureCard(errorMessage: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(28.dp)
            )
            Spacer(Modifier.width(14.dp))
            Text(
                text = errorMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
        }
    }
}

@Composable
private fun ModestAiEngineStamps(stamps: List<String>) {
    val baseInk = MaterialTheme.colorScheme.onSurfaceVariant
    val styledLine = remember(stamps, baseInk) {
        val count = stamps.size
        val maxSp = 14.5f
        val minSp = 9.5f
        val stepSp = if (count > 1) ((maxSp - minSp) / (count - 1)).coerceAtMost(1.1f) else 0f
        buildAnnotatedString {
            stamps.forEachIndexed { idx, stamp ->
                if (idx > 0) {
                    withStyle(
                        SpanStyle(
                            color = baseInk.copy(alpha = 0.28f),
                            fontSize = 10.sp,
                            fontFamily = PlayfairDisplayFontFamily
                        )
                    ) {
                        append("  ·  ")
                    }
                }
                val sizeSp = (maxSp - idx * stepSp).coerceAtLeast(minSp)
                val fraction = if (count > 1) idx.toFloat() / (count - 1).toFloat() else 0f
                val alpha = (0.78f - fraction * 0.34f).coerceIn(0.42f, 0.80f)
                val weight = when {
                    idx <= 1 -> FontWeight.SemiBold
                    idx <= 3 -> FontWeight.Medium
                    else -> FontWeight.Normal
                }
                withStyle(
                    SpanStyle(
                        color = baseInk.copy(alpha = alpha),
                        fontSize = sizeSp.sp,
                        fontFamily = PlayfairDisplayFontFamily,
                        fontStyle = FontStyle.Italic,
                        fontWeight = weight,
                        letterSpacing = 0.35.sp
                    )
                ) {
                    append(stamp)
                }
            }
        }
    }

    Text(
        text = styledLine,
        textAlign = TextAlign.Center,
        lineHeight = 22.sp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .testTag("ai_active_perf_stamp_box")
    )
}
