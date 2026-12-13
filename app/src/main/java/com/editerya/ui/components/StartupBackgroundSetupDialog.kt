package com.editerya.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.editerya.domain.LocalAppStrings
import com.editerya.service.OemAppLaunchKind
import com.editerya.ui.theme.LocalExtendedColors
import com.editerya.ui.theme.MonoLabelStyle
import com.editerya.ui.theme.PlayfairDisplayFontFamily
import com.editerya.ui.theme.SpaceGroteskFontFamily

/**
 * Editorial startup checklist dialog prompting for Android Battery Optimization exemption and
 * (ONLY on phones that genuinely ship an OEM App Launch / Auto-Start manager) OEM App Launch
 * configuration. The confirm button stays locked until the user actually opens OEM settings so
 * App Launch can never appear approved without explicit user action.
 */
@Composable
fun StartupBackgroundSetupDialog(
    isIgnoringBatteryOptimizations: Boolean,
    showAppLaunchStep: Boolean,
    oemAppLaunchKind: OemAppLaunchKind = OemAppLaunchKind.NONE,
    isAppLaunchConfirmed: Boolean,
    onRequestBatteryOptimization: () -> Unit,
    onOpenAppLaunchSettings: () -> Unit,
    onConfirmAppLaunchDone: () -> Unit,
    onDismiss: () -> Unit
) {
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current
    var hasVisitedAppLaunchSettings by rememberSaveable { mutableStateOf(false) }

    val totalSteps = if (showAppLaunchStep) 2 else 1
    val approvedCount = (if (isIgnoringBatteryOptimizations) 1 else 0) +
        (if (showAppLaunchStep && isAppLaunchConfirmed) 1 else 0)
    val allApproved = approvedCount >= totalSteps

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = strings.bgSetupDialogTitle,
                        style = MaterialTheme.typography.headlineSmall.copy(
                            fontFamily = PlayfairDisplayFontFamily,
                            fontStyle = FontStyle.Italic,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 21.sp,
                            lineHeight = 26.sp
                        ),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (allApproved) {
                            extColors.losslessContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (allApproved) {
                                extColors.lossless.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.secondary.copy(alpha = 0.30f)
                            }
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (allApproved) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = extColors.lossless,
                                    modifier = Modifier.size(12.dp)
                                )
                            }
                            Text(
                                text = strings.bgSetupProgressBadge(approvedCount, totalSteps),
                                style = MonoLabelStyle.copy(
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold
                                ),
                                color = if (allApproved) {
                                    extColors.lossless
                                } else {
                                    MaterialTheme.colorScheme.secondary
                                }
                            )
                        }
                    }
                }
                Text(
                    text = if (showAppLaunchStep) strings.bgSetupDialogSubtitle else strings.bgSetupDialogSubtitleSingle,
                    style = MaterialTheme.typography.bodySmall.copy(lineHeight = 17.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                BackgroundPermissionCard(
                    title = strings.bgSetupBatteryTitle,
                    subtitle = strings.bgSetupBatterySub,
                    icon = Icons.Rounded.BatteryChargingFull,
                    approved = isIgnoringBatteryOptimizations,
                    approvedBadgeText = strings.bgSetupApprovedBadge,
                    cardTestTag = "bg_setup_battery_card",
                    onCardClick = {
                        if (!isIgnoringBatteryOptimizations) {
                            onRequestBatteryOptimization()
                        }
                    },
                    actionContent = if (!isIgnoringBatteryOptimizations) {
                        {
                            Button(
                                onClick = onRequestBatteryOptimization,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(38.dp)
                                    .testTag("battery_opt_allow_button"),
                                shape = MaterialTheme.shapes.small,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp)
                            ) {
                                Text(
                                    text = strings.batteryOptAllowButton,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
                                )
                            }
                        }
                    } else {
                        null
                    }
                )

                if (showAppLaunchStep) {
                    val launchSub = when (oemAppLaunchKind) {
                        OemAppLaunchKind.HONOR_HUAWEI -> strings.bgSetupAppLaunchSub
                        OemAppLaunchKind.XIAOMI -> strings.bgSetupAppLaunchSubXiaomi
                        OemAppLaunchKind.OPPO_REALME_ONEPLUS -> strings.bgSetupAppLaunchSubOppo
                        else -> strings.bgSetupAppLaunchSubGeneric
                    }
                    BackgroundPermissionCard(
                        title = strings.bgSetupAppLaunchTitle,
                        subtitle = launchSub,
                        icon = Icons.Rounded.RocketLaunch,
                        approved = isAppLaunchConfirmed,
                        approvedBadgeText = strings.bgSetupApprovedBadge,
                        cardTestTag = "bg_setup_app_launch_card",
                        onCardClick = {
                            hasVisitedAppLaunchSettings = true
                            onOpenAppLaunchSettings()
                        },
                        actionContent = if (!isAppLaunchConfirmed) {
                            {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Button(
                                        onClick = {
                                            hasVisitedAppLaunchSettings = true
                                            onOpenAppLaunchSettings()
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(38.dp)
                                            .testTag("app_launch_open_settings_button"),
                                        shape = MaterialTheme.shapes.small,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                                    ) {
                                        Text(
                                            text = strings.bgSetupOpenSettingsButton,
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = onConfirmAppLaunchDone,
                                        enabled = hasVisitedAppLaunchSettings,
                                        modifier = Modifier
                                            .height(38.dp)
                                            .testTag("app_launch_confirm_button"),
                                        shape = MaterialTheme.shapes.small,
                                        border = BorderStroke(1.dp, extColors.subtleBorder),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Check,
                                            contentDescription = null,
                                            tint = if (hasVisitedAppLaunchSettings) {
                                                extColors.lossless
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                                            },
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            text = strings.bgSetupConfirmDoneButton,
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (hasVisitedAppLaunchSettings) {
                                                MaterialTheme.colorScheme.onSurface
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                            },
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        } else {
                            null
                        }
                    )
                }
            }
        },
        confirmButton = {
            if (allApproved) {
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("background_setup_done_button"),
                    shape = MaterialTheme.shapes.small
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = strings.bgSetupAllReadyButton,
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        },
        dismissButton = {
            if (!allApproved) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("battery_opt_later_button")
                ) {
                    Text(
                        text = strings.batteryOptLaterButton,
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }
    )
}

@Composable
private fun BackgroundPermissionCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    approved: Boolean,
    approvedBadgeText: String,
    cardTestTag: String,
    onCardClick: () -> Unit,
    actionContent: (@Composable () -> Unit)?
) {
    val extColors = LocalExtendedColors.current
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onCardClick)
            .testTag(cardTestTag),
        shape = MaterialTheme.shapes.medium,
        color = if (approved) {
            extColors.losslessContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.background
        },
        border = BorderStroke(
            width = if (approved) 1.3.dp else 1.dp,
            color = if (approved) {
                extColors.lossless.copy(alpha = 0.55f)
            } else {
                extColors.subtleBorder
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    modifier = Modifier.size(36.dp),
                    shape = RoundedCornerShape(10.dp),
                    color = if (approved) {
                        extColors.losslessContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (approved) Icons.Rounded.CheckCircle else icon,
                            contentDescription = null,
                            tint = if (approved) extColors.lossless else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall.copy(
                                fontFamily = SpaceGroteskFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            ),
                            color = if (approved) {
                                extColors.onLosslessContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (approved) {
                            Spacer(Modifier.width(6.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = approvedBadgeText,
                                    tint = extColors.lossless,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text(
                                    text = approvedBadgeText,
                                    style = MonoLabelStyle.copy(
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold
                                    ),
                                    color = extColors.lossless
                                )
                            }
                        }
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 11.5.sp,
                            lineHeight = 15.5.sp
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (actionContent != null) {
                actionContent()
            }
        }
    }
}
