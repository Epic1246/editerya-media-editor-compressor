package com.editerya.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected as semanticsSelected
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.delay
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.editerya.domain.BitDepthOption
import com.editerya.domain.EncoderCapabilities
import com.editerya.domain.FfmpegMath
import com.editerya.domain.FpsOption
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.MediaInfo
import com.editerya.domain.PresetOption
import com.editerya.domain.ResolutionOption
import com.editerya.domain.VideoCodecOption
import com.editerya.domain.localizedLabel
import com.editerya.ui.theme.LocalExtendedColors
import com.editerya.ui.theme.MonoCodeStyle
import com.editerya.ui.theme.MonoLabelStyle
import com.editerya.ui.theme.PlayfairDisplayFontFamily

@Composable
fun ConfigSectionCard(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    headerTrailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val extColors = LocalExtendedColors.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, extColors.subtleBorder),
        tonalElevation = 1.dp
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                headerTrailing?.invoke()
            }
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
fun CodecAndBitDepthSection(
    media: MediaInfo,
    capabilities: EncoderCapabilities,
    selectedCodec: VideoCodecOption,
    selectedBitDepth: BitDepthOption,
    showCrfBadge: Boolean,
    onSelectCodec: (VideoCodecOption) -> Unit,
    onSelectBitDepth: (BitDepthOption) -> Unit
) {
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current
    val supports10Bit = selectedCodec == VideoCodecOption.H265 && capabilities.x265Supports10Bit
    val inputHighBit = media.bitDepthIn == "10bit" || media.bitDepthIn == "12bit"
    val isRealHdr = media.isRealHdrSource
    val sourceBitDepthTag = if (isRealHdr) "${media.bitDepthIn} HDR" else media.bitDepthIn

    ConfigSectionCard(
        title = strings.codecSectionTitle,
        subtitle = strings.codecSectionSub(media.videoCodec?.uppercase() ?: "?", sourceBitDepthTag)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            VideoCodecOption.entries.forEach { codec ->
                val isSelected = codec == selectedCodec
                val detail = if (showCrfBadge) "CRF ${codec.crf}" else codec.encoder
                val topBadge = when (codec) {
                    VideoCodecOption.H264 -> strings.codecH264Badge
                    VideoCodecOption.H265 -> strings.codecH265Badge
                }
                SelectableOptionTile(
                    title = codec.label,
                    subtitle = detail,
                    topBadge = topBadge,
                    selected = isSelected,
                    onClick = { onSelectCodec(codec) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("codec_${codec.tag}")
                )
            }
        }

        if (supports10Bit) {
            Spacer(Modifier.height(12.dp))
            Text(
                text = strings.colorBitDepthLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val label8 = if (!inputHighBit) strings.bit8Default else "8-bit"
                val label10 = if (isRealHdr) strings.bit10Preserve else "10-bit"
                SelectableOptionTile(
                    title = label8,
                    subtitle = "yuv420p",
                    selected = selectedBitDepth == BitDepthOption.BIT_8,
                    onClick = { onSelectBitDepth(BitDepthOption.BIT_8) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("bit_depth_8")
                )
                SelectableOptionTile(
                    title = label10,
                    subtitle = "yuv420p10le",
                    selected = selectedBitDepth == BitDepthOption.BIT_10,
                    onClick = { onSelectBitDepth(BitDepthOption.BIT_10) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("bit_depth_10")
                )
            }

            if (isRealHdr) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("native_10bit_source_banner"),
                    shape = MaterialTheme.shapes.small,
                    color = extColors.losslessContainer,
                    border = BorderStroke(1.dp, extColors.lossless.copy(alpha = 0.42f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = extColors.lossless,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(16.dp)
                        )
                        Text(
                            text = strings.nativeTenBitSourceBanner(
                                media.bitDepthIn,
                                selectedBitDepth == BitDepthOption.BIT_10
                            ),
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                            color = extColors.lossless
                        )
                    }
                }
            }
            if (!inputHighBit && selectedBitDepth == BitDepthOption.BIT_10) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.62f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.32f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(16.dp)
                        )
                        Text(
                            text = strings.nonNativeTenBitWarning(media.bitDepthIn),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.testTag("non_native_10bit_warning")
                        )
                    }
                }
            }
        } else if (isRealHdr && capabilities.x265Supports10Bit) {
            Spacer(Modifier.height(10.dp))
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("native_10bit_source_banner"),
                shape = MaterialTheme.shapes.small,
                color = extColors.losslessContainer,
                border = BorderStroke(1.dp, extColors.lossless.copy(alpha = 0.42f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = extColors.lossless,
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .size(16.dp)
                    )
                    Text(
                        text = strings.nativeTenBitSwitchToHevcHint(media.bitDepthIn),
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                        color = extColors.lossless
                    )
                }
            }
        }
    }
}

@Composable
fun FpsAndResolutionSection(
    media: MediaInfo,
    selectedFps: FpsOption,
    selectedResolution: ResolutionOption,
    onSelectFps: (FpsOption) -> Unit,
    onSelectResolution: (ResolutionOption) -> Unit,
    recommend30Fps720p: Boolean = false,
    calculatedVideoBitrateKbps: Int? = null,
    recommendedTargetLabel: String? = null,
    recommendationSatisfied: Boolean? = null
) {
    val strings = LocalAppStrings.current
    val isTurkish = strings.language == com.editerya.domain.AppLanguage.TR
    val computedScale = FfmpegMath.buildScaleFilter(
        width = media.width,
        height = media.height,
        resolution = selectedResolution,
        needsEvenScale = media.needsEvenScale,
        sampleAspectRatio = media.sampleAspectRatio
    )
    val aspectDescriptor = FfmpegMath.describeAspectRatio(
        width = media.width,
        height = media.height,
        sampleAspectRatio = media.sampleAspectRatio
    )
    val resolvedDims = if (media.width != null && media.height != null) {
        FfmpegMath.resolveEffectiveOutputDimensions(
            width = media.width,
            height = media.height,
            resolution = selectedResolution,
            sampleAspectRatio = media.sampleAspectRatio
        )
    } else null

    val isStrictlyBelow700k = calculatedVideoBitrateKbps != null &&
        calculatedVideoBitrateKbps < FfmpegMath.LOW_BITRATE_RECOMMEND_THRESHOLD_KBPS
    val needsAdaptation = recommendationSatisfied?.not() ?: (
        selectedFps != FpsOption.FPS_30 ||
            (selectedResolution != ResolutionOption.P720 && selectedResolution != ResolutionOption.P480)
        )
    val showBanner = recommend30Fps720p && calculatedVideoBitrateKbps != null &&
        (recommendedTargetLabel != null || isStrictlyBelow700k)

    ConfigSectionCard(
        title = strings.fpsResSectionTitle,
        subtitle = strings.fpsResSectionSub
    ) {
        if (showBanner && calculatedVideoBitrateKbps != null) {
            val isWarning = needsAdaptation
            val bannerText = if (recommendedTargetLabel != null) {
                if (isWarning) {
                    strings.recommendSmartTargetText(calculatedVideoBitrateKbps, recommendedTargetLabel)
                } else {
                    strings.recommendSmartTargetAppliedText(calculatedVideoBitrateKbps, recommendedTargetLabel)
                }
            } else if (isWarning) {
                strings.recommend30Fps720pText(calculatedVideoBitrateKbps)
            } else {
                strings.recommend30Fps720pAppliedText(calculatedVideoBitrateKbps)
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
                    .testTag("recommend_30fps_720p_banner"),
                shape = MaterialTheme.shapes.small,
                color = if (isWarning) {
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
                } else {
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f)
                },
                border = BorderStroke(
                    1.dp,
                    if (isWarning) {
                        MaterialTheme.colorScheme.error.copy(alpha = 0.42f)
                    } else {
                        MaterialTheme.colorScheme.secondary.copy(alpha = 0.35f)
                    }
                )
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Icon(
                        imageVector = if (isWarning) Icons.Rounded.WarningAmber else Icons.Rounded.Info,
                        contentDescription = null,
                        tint = if (isWarning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .size(16.dp)
                    )
                    Text(
                        text = bannerText,
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                        color = if (isWarning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FpsOption.entries.forEach { fps ->
                SelectableOptionTile(
                    title = fps.localizedLabel(strings),
                    subtitle = if (fps == FpsOption.FPS_30) "-r 30" else strings.fpsKeepSub,
                    selected = fps == selectedFps,
                    onClick = { onSelectFps(fps) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("fps_${fps.name}")
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        Text(
            text = strings.targetResolutionLabel,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ResolutionOption.entries.chunked(3).forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    rowItems.forEach { res ->
                        AlignedOptionChip(
                            label = res.localizedLabel(strings),
                            selected = res == selectedResolution,
                            onClick = { onSelectResolution(res) },
                            useSecondarySelection = false,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("res_${res.name}")
                        )
                    }
                }
            }
        }

        if (aspectDescriptor != null && resolvedDims != null) {
            Spacer(Modifier.height(8.dp))
            val category = if (isTurkish) aspectDescriptor.categoryTr else aspectDescriptor.categoryEn
            val sarSuffix = if (aspectDescriptor.isAnamorphic) {
                if (isTurkish) " · Anamorfik SAR" else " · Anamorphic SAR"
            } else ""
            val ratioPrefix = if (isTurkish) "Oran:" else "Aspect:"
            val outPrefix = if (isTurkish) "Çıktı:" else "Output:"
            Text(
                text = "$ratioPrefix ${aspectDescriptor.ratioTag} ($category$sarSuffix) · $outPrefix ${resolvedDims.first}×${resolvedDims.second}",
                style = MonoLabelStyle.copy(fontSize = 11.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("detected_aspect_ratio_line")
            )
        }

        if (computedScale != null) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "${strings.activeFilterPrefix} -vf $computedScale",
                style = MonoLabelStyle,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
fun PresetSection(
    selectedPreset: PresetOption,
    recommendedPreset: PresetOption,
    isTargetSizeMode: Boolean,
    onSelectPreset: (PresetOption) -> Unit
) {
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current
    ConfigSectionCard(
        title = strings.presetSectionTitle,
        subtitle = if (isTargetSizeMode) {
            strings.presetTargetSizeSub(recommendedPreset.value)
        } else {
            strings.presetCrfSub(recommendedPreset.value)
        }
    ) {
        if (isTargetSizeMode) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
                shape = MaterialTheme.shapes.small,
                color = extColors.losslessContainer.copy(alpha = 0.72f),
                border = BorderStroke(1.dp, extColors.lossless.copy(alpha = 0.35f))
            ) {
                Text(
                    text = strings.presetTargetSizeHighlight,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = extColors.lossless,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp)
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            PresetOption.entries.forEach { preset ->
                val isRec = preset == recommendedPreset
                AlignedOptionChip(
                    label = preset.label,
                    selected = preset == selectedPreset,
                    onClick = { onSelectPreset(preset) },
                    useSecondarySelection = false,
                    isRecommended = isRec,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("preset_${preset.value}")
                )
            }
        }

        val presetNote = when (selectedPreset) {
            PresetOption.FAST -> "fast_speed_note" to if (isTargetSizeMode) {
                strings.presetFastTargetSizeNote
            } else {
                strings.presetFastCrfNote
            }
            PresetOption.VERYSLOW -> "veryslow_quality_note" to strings.presetVerySlowNote
            PresetOption.SLOW -> null
        }
        if (presetNote != null) {
            val (noteTag, noteText) = presetNote
            Spacer(Modifier.height(10.dp))
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(noteTag),
                shape = MaterialTheme.shapes.small,
                color = extColors.keyframeContainer.copy(alpha = 0.72f),
                border = BorderStroke(1.dp, extColors.keyframe.copy(alpha = 0.32f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Info,
                        contentDescription = null,
                        tint = extColors.keyframe,
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .size(16.dp)
                    )
                    Text(
                        text = noteText,
                        style = MaterialTheme.typography.bodySmall,
                        color = extColors.onKeyframeContainer
                    )
                }
            }
        }
    }
}

@Composable
fun AudioBitrateSection(
    bitrateInput: String,
    defaultKbps: Int,
    onBitrateChange: (String) -> Unit,
    title: String? = null,
    maxKbps: Int = 768,
    sourceAudioBitrateKbps: Int? = null,
    sourceAudioCodec: String? = null,
    sourceAudioChannels: Int? = null,
    isLosslessSource: Boolean = false
) {
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current
    val isMp3 = maxKbps <= 320
    val resolvedTitle = title ?: strings.audioBitrateTitle
    val effectiveDefaultKbps = FfmpegMath.resolveDefaultAudioBitrate(
        baseDefaultKbps = defaultKbps,
        sourceKbps = sourceAudioBitrateKbps,
        isLosslessSource = isLosslessSource,
        maxKbps = maxKbps,
        sourceCodec = sourceAudioCodec
    )
    val quickValues = FfmpegMath.resolveAudioBitrateQuickOptions(
        sourceKbps = sourceAudioBitrateKbps,
        isLosslessSource = isLosslessSource,
        maxKbps = maxKbps,
        sourceCodec = sourceAudioCodec
    )
    val normalized = FfmpegMath.normalizeAudioBitrate(bitrateInput, effectiveDefaultKbps, maxKbps)
    val typedKbps = FfmpegMath.parseAudioBitrateInput(bitrateInput)
    val effectiveRequestedKbps = typedKbps ?: normalized
    val isCappedBySource = !isLosslessSource &&
        sourceAudioBitrateKbps != null &&
        sourceAudioBitrateKbps > 0 &&
        FfmpegMath.effectiveSourceEquivalentAudioKbps(sourceAudioBitrateKbps, sourceAudioCodec, isMp3) < maxKbps
    val subtitleText = when {
        isCappedBySource -> strings.audioBitrateSourceCapSub(sourceAudioBitrateKbps, normalized)
        isMp3 -> strings.audioBitrateMp3Sub(normalized)
        else -> strings.audioBitrateSub(normalized)
    }
    val hasSourceAudioInfo = !sourceAudioCodec.isNullOrBlank() ||
        (sourceAudioBitrateKbps != null && sourceAudioBitrateKbps > 0) ||
        isLosslessSource
    val showUpscaleWarning = FfmpegMath.isAudioBitrateAboveSource(
        requestedKbps = effectiveRequestedKbps,
        sourceKbps = sourceAudioBitrateKbps,
        isLosslessSource = isLosslessSource,
        sourceCodec = sourceAudioCodec,
        targetIsMp3 = isMp3
    )

    ConfigSectionCard(
        title = resolvedTitle,
        subtitle = subtitleText
    ) {
        if (hasSourceAudioInfo) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("audio_source_quality_banner"),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, extColors.subtleBorder)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = strings.audioSourceQualityBanner(
                            sourceAudioCodec,
                            sourceAudioBitrateKbps,
                            isLosslessSource,
                            sourceAudioChannels
                        ),
                        style = MonoLabelStyle.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        val audioColumns = when {
            quickValues.size <= 4 -> quickValues.size.coerceAtLeast(1)
            quickValues.size <= 6 -> 3
            quickValues.size <= 8 -> 4
            else -> 5
        }
        val audioChipSpacing = if (audioColumns >= 5) 6.dp else 8.dp
        val audioChipHorizontalPad = if (audioColumns >= 5) 4.dp else 8.dp

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            quickValues.chunked(audioColumns).forEach { rowValues ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(audioChipSpacing)
                ) {
                    rowValues.forEach { presetKbps ->
                        val presetStr = presetKbps.toString()
                        val selected = bitrateInput.trim().replace("k", "", ignoreCase = true) == presetStr
                        AlignedOptionChip(
                            label = "${presetStr}k",
                            selected = selected,
                            onClick = { onBitrateChange(presetStr) },
                            useSecondarySelection = true,
                            horizontalPadding = audioChipHorizontalPad,
                            minFontSize = 9.5.sp,
                            isRecommended = (presetKbps == effectiveDefaultKbps),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("audio_kbps_$presetStr")
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = bitrateInput,
            onValueChange = onBitrateChange,
            label = { Text(if (isMp3) strings.customBitrateMp3Label else strings.customBitrateLabel) },
            suffix = { Text("k", style = MonoLabelStyle) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("audio_bitrate_input")
        )

        if (showUpscaleWarning && sourceAudioBitrateKbps != null) {
            Spacer(Modifier.height(10.dp))
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("audio_bitrate_upscale_warning"),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.68f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.38f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .size(16.dp)
                    )
                    Text(
                        text = strings.audioBitrateUpscaleWarning(
                            sourceAudioBitrateKbps,
                            sourceAudioCodec?.uppercase() ?: "?",
                            effectiveRequestedKbps
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }
    }
}

@Composable
private fun AlignedOptionChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    useSecondarySelection: Boolean,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 8.dp,
    minFontSize: TextUnit = 10.sp,
    @Suppress("UNUSED_PARAMETER") isRecommended: Boolean = false
) {
    val containerColor = when {
        selected && useSecondarySelection -> MaterialTheme.colorScheme.secondaryContainer
        selected -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val labelColor = when {
        selected && useSecondarySelection -> MaterialTheme.colorScheme.onSecondaryContainer
        selected -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val borderColor = when {
        selected && useSecondarySelection -> MaterialTheme.colorScheme.secondary
        selected -> MaterialTheme.colorScheme.primary
        else -> LocalExtendedColors.current.subtleBorder
    }

    Surface(
        modifier = modifier
            .heightIn(min = 40.dp)
            .clip(MaterialTheme.shapes.small)
            .semantics { semanticsSelected = selected }
            .clickable(onClick = onClick),
        shape = MaterialTheme.shapes.small,
        color = containerColor,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = borderColor
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally)
        ) {
            AutoFitSingleLineText(
                text = label,
                style = MonoLabelStyle.copy(
                    fontSize = 12.5.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                ),
                color = labelColor,
                minFontSize = minFontSize,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (selected) {
                EditorialPencilSilhouetteBadge(
                    size = 14.dp,
                    tint = labelColor,
                    modifier = Modifier.testTag("option_chip_pencil")
                )
            }
        }
    }
}

@Composable
fun SelectableOptionTile(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    topBadge: String? = null
) {
    val primary = MaterialTheme.colorScheme.primary
    val hasTopBadge = !topBadge.isNullOrBlank()
    Surface(
        modifier = modifier
            .then(if (hasTopBadge) Modifier.heightIn(min = 88.dp) else Modifier)
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick),
        shape = MaterialTheme.shapes.small,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) primary else LocalExtendedColors.current.subtleBorder
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = if (hasTopBadge) 13.dp else 10.dp),
            verticalArrangement = Arrangement.Center
        ) {
            if (hasTopBadge) {
                Text(
                    text = topBadge.orEmpty(),
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontFamily = PlayfairDisplayFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.5.sp,
                        letterSpacing = 0.35.sp
                    ),
                    color = if (selected) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(6.dp))
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(2.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = subtitle,
                    style = MonoLabelStyle,
                    color = if (selected) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (selected) {
                    Spacer(Modifier.width(6.dp))
                    EditorialPencilSilhouetteBadge(
                        size = 14.dp,
                        tint = primary,
                        modifier = Modifier.testTag("option_tile_pencil")
                    )
                }
            }
        }
    }
}

@Composable
fun OutputAndCommandPreviewCard(
    outputFileName: String,
    commandPreview: String,
    modifier: Modifier = Modifier,
    resetKey: Any? = Unit,
    onCustomizeClick: (() -> Unit)? = null
) {
    var expanded by remember(resetKey) { mutableStateOf(false) }
    var copied by remember(commandPreview) { mutableStateOf(false) }
    val context = LocalContext.current
    val extColors = LocalExtendedColors.current
    val strings = LocalAppStrings.current

    LaunchedEffect(copied) {
        if (copied) {
            delay(2_000L)
            copied = false
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, extColors.subtleBorder)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = strings.outputFileNameHeader,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = outputFileName,
                style = MonoCodeStyle.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface
            )

            if (commandPreview.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .clickable { expanded = !expanded }
                        .padding(vertical = 4.dp)
                        .testTag("command_preview_toggle"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Code,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = strings.ffmpegCommandPreview,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (expanded) strings.actionHide else strings.actionShow,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }

                AnimatedVisibility(visible = expanded) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.background,
                        border = BorderStroke(1.dp, extColors.subtleBorder)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            SelectionContainer {
                                Text(
                                    text = commandPreview,
                                    style = MonoCodeStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp)
                                )
                            }
                            HorizontalDivider(
                                thickness = 1.dp,
                                color = extColors.subtleBorder
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 38.dp)
                                        .clip(MaterialTheme.shapes.small)
                                        .clickable {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("FFmpeg Command", commandPreview))
                                            copied = true
                                        }
                                        .testTag("copy_preview_command_button"),
                                    shape = MaterialTheme.shapes.small,
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, extColors.subtleBorder)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                            contentDescription = null,
                                            tint = if (copied) extColors.lossless else MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        AutoFitSingleLineText(
                                            text = if (copied) strings.actionCopied else strings.actionCopyCode,
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (copied) extColors.lossless else MaterialTheme.colorScheme.onSurface,
                                            minFontSize = 10.sp,
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                }

                                if (onCustomizeClick != null) {
                                    Surface(
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 38.dp)
                                            .clip(MaterialTheme.shapes.small)
                                            .clickable(onClick = onCustomizeClick)
                                            .testTag("customize_preview_command_button"),
                                        shape = MaterialTheme.shapes.small,
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f))
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Edit,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            AutoFitSingleLineText(
                                                text = strings.actionCustomizeCode,
                                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                                color = MaterialTheme.colorScheme.primary,
                                                minFontSize = 10.sp,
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
        }
    }
}

/**
 * Single-line text that smoothly shrinks down to [minFontSize] whenever a long monospace spec strip
 * would otherwise wrap onto a second line or clip on narrow phone screens.
 */
@Composable
fun AutoFitSingleLineText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    minFontSize: TextUnit = 7.5.sp,
    stepGranularity: TextUnit = 0.5.sp,
    textAlign: TextAlign? = null
) {
    val baseFontSize = if (style.fontSize != TextUnit.Unspecified) style.fontSize else 11.5.sp
    var currentFontSize by remember(text, baseFontSize) { mutableStateOf(baseFontSize) }
    var readyToDraw by remember(text, baseFontSize) { mutableStateOf(false) }

    Text(
        text = text,
        style = style.copy(fontSize = currentFontSize),
        color = color,
        maxLines = 1,
        softWrap = false,
        overflow = if (currentFontSize.value <= minFontSize.value) TextOverflow.Ellipsis else TextOverflow.Clip,
        textAlign = textAlign,
        onTextLayout = { result ->
            if (result.didOverflowWidth && currentFontSize.value > minFontSize.value) {
                val nextSize = (currentFontSize.value - stepGranularity.value)
                    .coerceAtLeast(minFontSize.value)
                currentFontSize = nextSize.sp
            } else {
                readyToDraw = true
            }
        },
        modifier = modifier.drawWithContent {
            if (readyToDraw) drawContent()
        }
    )
}

