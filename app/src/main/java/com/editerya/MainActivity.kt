package com.editerya

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.editerya.data.FfmpegEngine
import com.editerya.domain.AppLanguage
import com.editerya.domain.AppLanguageController
import com.editerya.domain.CompletedOutput
import com.editerya.domain.CpuSimdProfile
import com.editerya.domain.EncodingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.editerya.domain.LanguagePreference
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.MediaPickSource
import com.editerya.domain.ModeCategory
import com.editerya.domain.ModeConfigState
import com.editerya.domain.ProcessingMode
import com.editerya.domain.isHardwareTurboState
import com.editerya.domain.stringsFor
import com.editerya.service.EncodingJobController
import com.editerya.service.OemAppLaunchKind
import com.editerya.service.OemBackgroundSupport
import com.editerya.service.NativeCpuAffinity
import com.editerya.ui.MainViewModel
import com.editerya.ui.components.EditorialPencilInfoIcon
import com.editerya.ui.components.MediaHeroCard
import com.editerya.ui.components.ModeCategoryHeader
import com.editerya.ui.components.OtherModesList
import com.editerya.ui.components.StartupBackgroundSetupDialog
import com.editerya.ui.components.TargetSizeModeRow
import com.editerya.ui.components.TrimFeatureCard
import com.editerya.ui.screens.AiSubtitleProcessingScreen
import com.editerya.ui.screens.HistorySheet
import com.editerya.ui.screens.ModeConfigScreen
import com.editerya.ui.screens.ProcessingScreen
import com.editerya.ui.screens.TurboProcessingScreen
import com.editerya.ui.theme.FFLabTheme
import com.editerya.ui.theme.LocalExtendedColors
import com.editerya.ui.theme.MonoCodeStyle
import com.editerya.ui.theme.MonoLabelStyle
import com.editerya.ui.theme.PlayfairDisplayFontFamily
import com.editerya.ui.theme.SpaceGroteskFontFamily
import com.editerya.util.CrashDiagnostics

private enum class AppScreenStage(val depth: Int) {
    HOME(0),
    CONFIG(1),
    AI_SUBTITLE_PROCESSING(2),
    PROCESSING(2),
    TURBO_PROCESSING(3)
}

private class StageRenderCache {
    var config: ModeConfigState? = null
    var media: com.editerya.domain.MediaInfo? = null
    var standardEncoding: EncodingState = EncodingState.Idle
    var turboEncoding: EncodingState = EncodingState.Idle
    var aiSubtitleJob: com.editerya.domain.AiSubtitleJobState = com.editerya.domain.AiSubtitleJobState()
}

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private var isIgnoringBatteryOptimizations by mutableStateOf(true)
    private var isBackgroundUnrestricted by mutableStateOf(true)
    private var oemAppLaunchKind by mutableStateOf(OemAppLaunchKind.NONE)
    private var isCpuEncodingRefreshRelaxed: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashDiagnostics.installUncaughtExceptionRecorder(applicationContext)
        AppLanguageController.init(applicationContext)
        isIgnoringBatteryOptimizations = checkIgnoringBatteryOptimizations()
        isBackgroundUnrestricted = checkBackgroundUnrestricted()
        oemAppLaunchKind = OemBackgroundSupport.resolveAppLaunchKind(this)
        enableEdgeToEdge()
        requestHighestRefreshRate()
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }

        setContent {
            FFLabTheme {
                FFLabAppRoot(
                    viewModel = viewModel,
                    isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations,
                    isBackgroundUnrestricted = isBackgroundUnrestricted,
                    oemAppLaunchKind = oemAppLaunchKind,
                    onRequestIgnoreBatteryOptimizations = ::requestIgnoreBatteryOptimizations,
                    onOpenAppLaunchSettings = ::openAppLaunchSettings,
                    onSetCpuEncodingRefreshRelaxed = ::setCpuEncodingRefreshRelaxed,
                    onOpenOutput = ::openCompletedOutput,
                    onShareOutput = ::shareCompletedOutput,
                    onPlaySourceMedia = ::openSourceMedia
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        AppLanguageController.init(applicationContext)
        isIgnoringBatteryOptimizations = checkIgnoringBatteryOptimizations()
        isBackgroundUnrestricted = checkBackgroundUnrestricted()
        if (isCpuEncodingRefreshRelaxed) {
            relaxRefreshRateForCpuEncoding()
        } else {
            requestHighestRefreshRate()
        }
    }

    private fun checkIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun checkBackgroundUnrestricted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return true
        val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager ?: return true
        return !am.isBackgroundRestricted
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching {
            startActivity(directIntent)
        }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun openAppLaunchSettings() {
        val oemIntent = OemBackgroundSupport.buildAppLaunchIntent(this)
        if (oemIntent != null) {
            val launched = runCatching {
                startActivity(oemIntent)
                true
            }.getOrDefault(false)
            if (launched) return
        }
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            if (isCpuEncodingRefreshRelaxed) {
                relaxRefreshRateForCpuEncoding()
            } else {
                requestHighestRefreshRate()
            }
        }
    }

    private fun setCpuEncodingRefreshRelaxed(relaxed: Boolean) {
        if (isCpuEncodingRefreshRelaxed == relaxed) return
        isCpuEncodingRefreshRelaxed = relaxed
        if (relaxed) {
            relaxRefreshRateForCpuEncoding()
        } else {
            requestHighestRefreshRate()
        }
    }

    /**
     * Relaxes forced 120Hz display lock while CPU-bound FFmpeg software encoding is settled so
     * LTPO/OEM display controllers can idle the display & GPU and preserve shared SoC thermal headroom for Pass 2.
     */
    private fun relaxRefreshRateForCpuEncoding() {
        runCatching {
            val lp = window.attributes
            if (lp.preferredDisplayModeId != 0 || lp.preferredRefreshRate != 0f) {
                lp.preferredDisplayModeId = 0
                lp.preferredRefreshRate = 0f
                window.attributes = lp
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                window.decorView.requestedFrameRate = android.view.View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT
            }
        }
    }

    /**
     * Explicitly selects the highest refresh-rate Display.Mode matching the current physical
     * resolution (e.g. 120Hz Android displays) so Android does not throttle Compose to 60Hz.
     */
    private fun requestHighestRefreshRate() {
        runCatching {
            val activeDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay
            } ?: return

            val currentMode = activeDisplay.mode
            val bestMode = activeDisplay.supportedModes
                .filter {
                    it.physicalWidth == currentMode.physicalWidth &&
                        it.physicalHeight == currentMode.physicalHeight
                }
                .maxByOrNull { it.refreshRate }
                ?: activeDisplay.supportedModes.maxByOrNull { it.refreshRate }

            if (bestMode != null) {
                val lp = window.attributes
                if (lp.preferredDisplayModeId != bestMode.modeId || lp.preferredRefreshRate != bestMode.refreshRate) {
                    lp.preferredDisplayModeId = bestMode.modeId
                    lp.preferredRefreshRate = bestMode.refreshRate
                    window.attributes = lp
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                window.decorView.requestedFrameRate = android.view.View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val incomingUri: Uri? = when (intent.action) {
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            }
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        if (incomingUri != null) {
            viewModel.onMediaSelected(incomingUri)
        }
    }

    private fun openCompletedOutput(output: CompletedOutput) {
        val s = AppLanguageController.currentStrings()
        val uri = Uri.parse(output.contentUriString)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, output.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(viewIntent, s.actionOpen))
        }.onFailure {
            Toast.makeText(this, s.toastNoAppToOpenFile, Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareCompletedOutput(output: CompletedOutput) {
        val s = AppLanguageController.currentStrings()
        val uri = Uri.parse(output.contentUriString)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = output.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(output.fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(shareIntent, s.actionShare))
        }.onFailure {
            Toast.makeText(this, s.toastShareFailed, Toast.LENGTH_SHORT).show()
        }
    }
    private fun openSourceMedia(media: com.editerya.domain.MediaInfo) {
        val s = AppLanguageController.currentStrings()
        val mime = if (media.hasVideo) {
            com.editerya.domain.FfmpegMath.resolveMimeType(media.fileName).takeIf { it.startsWith("video/") }
                ?: "video/*"
        } else {
            "audio/*"
        }
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(media.uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(viewIntent, s.chooserPlayVideoWith))
        }.onFailure {
            Toast.makeText(this, s.toastNoAppToPlayVideo, Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun FFLabAppRoot(
    viewModel: MainViewModel,
    isIgnoringBatteryOptimizations: Boolean,
    isBackgroundUnrestricted: Boolean,
    oemAppLaunchKind: OemAppLaunchKind,
    onRequestIgnoreBatteryOptimizations: () -> Unit,
    onOpenAppLaunchSettings: () -> Unit,
    onSetCpuEncodingRefreshRelaxed: (Boolean) -> Unit,
    onOpenOutput: (CompletedOutput) -> Unit,
    onShareOutput: (CompletedOutput) -> Unit,
    onPlaySourceMedia: (com.editerya.domain.MediaInfo) -> Unit
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val encodingState by viewModel.encodingState.collectAsStateWithLifecycle()
    val history by viewModel.history.collectAsStateWithLifecycle()
    val appLaunchConfirmedState by viewModel.appLaunchConfirmed.collectAsStateWithLifecycle()
    val appLanguage by viewModel.appLanguage.collectAsStateWithLifecycle()
    val languagePreference by viewModel.languagePreference.collectAsStateWithLifecycle()
    val strings = remember(appLanguage) { stringsFor(appLanguage) }
    var showLanguageMenu by remember { mutableStateOf(false) }
    var showCreditsDialog by remember { mutableStateOf(false) }
    var startupBgSetupEvaluated by rememberSaveable { mutableStateOf(false) }
    var showStartupBgSetupDialog by rememberSaveable { mutableStateOf(false) }
    var pendingCrashReport by remember { mutableStateOf<String?>(null) }

    val hasOemAppLaunchStep = oemAppLaunchKind != OemAppLaunchKind.NONE
    val effectiveAppLaunchApproved = if (hasOemAppLaunchStep) {
        (appLaunchConfirmedState == true) && isBackgroundUnrestricted
    } else {
        true
    }

    LaunchedEffect(appLaunchConfirmedState, isIgnoringBatteryOptimizations, isBackgroundUnrestricted, hasOemAppLaunchStep, pendingCrashReport) {
        val confirmed = appLaunchConfirmedState ?: return@LaunchedEffect
        if (!startupBgSetupEvaluated && pendingCrashReport == null) {
            startupBgSetupEvaluated = true
            val needsAppLaunch = hasOemAppLaunchStep && !(confirmed && isBackgroundUnrestricted)
            if (!isIgnoringBatteryOptimizations || needsAppLaunch) {
                showStartupBgSetupDialog = true
            }
        }
    }

    LaunchedEffect(Unit) {
        if (EncodingJobController.state.value is EncodingState.Idle) {
            val report = try {
                withContext(Dispatchers.IO) {
                    CrashDiagnostics.consumeLatestCrashReport(context)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (!report.isNullOrBlank()) {
                pendingCrashReport = report
            }
        }
    }

    // Zero-permission Android Photo Picker for gallery videos
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            viewModel.onMediaSelected(uri, MediaPickSource.GALLERY_VIDEO)
        }
    }

    // Zero-permission Storage Access Framework picker for MKV / huge movies / audio
    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            viewModel.onMediaSelected(uri, MediaPickSource.FILE_PICKER)
        }
    }

    // Zero-permission Storage Access Framework picker for external subtitle files (.srt / .ass / .vtt)
    val subtitlePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.loadExternalSubtitleUri(uri)
        }
    }

    // Optional notification permission for API 33+ progress / Magic Capsule notification
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.startEncoding()
    }

    // Optional notification permission for API 33+ AI auto-subtitle progress / live updates
    var pendingAiDirectTranslate by remember { mutableStateOf(false) }
    val aiNotifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.startAiSubtitleGeneration(translateLoadedSubtitle = pendingAiDirectTranslate)
    }

    // Optional notification permission for API 33+ background AI model downloads
    val aiDownloadNotifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.downloadRequiredAiModels()
    }

    // Legacy public storage write permission required only on Android 7.0-9.0 (API 24-28)
    val legacyStoragePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.startEncoding()
    }

    fun launchEncodingWithNotifCheck() {
        // Validate configuration first so invalid forms never trigger OS permission popups
        if (!viewModel.validateBeforeLaunch()) return
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.startEncoding()
        }
    }

    fun launchAiSubtitleWithNotifCheck(translateLoadedSubtitle: Boolean = false) {
        pendingAiDirectTranslate = translateLoadedSubtitle
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            aiNotifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.startAiSubtitleGeneration(translateLoadedSubtitle = translateLoadedSubtitle)
        }
    }

    fun launchAiDownloadWithNotifCheck() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            aiDownloadNotifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.downloadRequiredAiModels()
        }
    }

    val targetSizeModes = remember { ProcessingMode.entries.filter { it.category == ModeCategory.TARGET_SIZE } }
    val otherModes = remember { ProcessingMode.entries.filter { it.category == ModeCategory.OTHER } }

    val currentStage = when {
        encodingState.isHardwareTurboState() -> AppScreenStage.TURBO_PROCESSING
        encodingState !is EncodingState.Idle -> AppScreenStage.PROCESSING
        uiState.aiJobState.isScreenOpen -> AppScreenStage.AI_SUBTITLE_PROCESSING
        uiState.activeConfig != null && uiState.mediaInfo != null -> AppScreenStage.CONFIG
        else -> AppScreenStage.HOME
    }

    val isSoftwareEncodingRunning =
        (currentStage == AppScreenStage.PROCESSING && encodingState is EncodingState.Running) ||
            (currentStage == AppScreenStage.AI_SUBTITLE_PROCESSING && uiState.aiJobState.isRunning)
    LaunchedEffect(isSoftwareEncodingRunning) {
        if (isSoftwareEncodingRunning) {
            // Wait for the 880ms 120Hz vertical push transition to finish cleanly before relaxing refresh rate
            delay(950L)
            onSetCpuEncodingRefreshRelaxed(true)
        } else {
            onSetCpuEncodingRefreshRelaxed(false)
        }
    }
    DisposableEffect(Unit) {
        onDispose { onSetCpuEncodingRefreshRelaxed(false) }
    }

    // Keep the last rendered screen payload alive while exiting without triggering extra recompositions
    val renderCache = remember { StageRenderCache() }
    if (uiState.activeConfig != null) {
        renderCache.config = uiState.activeConfig
    }
    if (uiState.mediaInfo != null) {
        renderCache.media = uiState.mediaInfo
    }
    if (encodingState !is EncodingState.Idle && !encodingState.isHardwareTurboState()) {
        renderCache.standardEncoding = encodingState
    }
    if (encodingState.isHardwareTurboState()) {
        renderCache.turboEncoding = encodingState
    }
    if (uiState.aiJobState.isScreenOpen) {
        renderCache.aiSubtitleJob = uiState.aiJobState
    }

    CompositionLocalProvider(LocalAppStrings provides strings) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp)
        ) {
            // 120Hz vertical push transition (0.88s, slow start -> smooth acceleration -> gentle stop):
            // Forward (selecting a mode / starting encode): new screen pushes up from bottom (+H -> 0)
            // while current screen is pushed up off the top (0 -> -H) in lockstep.
            // Backward (going back / cancelling): previous screen pushes down from top (-H -> 0)
            // while exiting screen is pushed down off the bottom (0 -> +H) in lockstep.
            val verticalPushEasing = remember { CubicBezierEasing(0.68f, 0.0f, 0.32f, 1.0f) }
            val verticalPushSpec = remember(verticalPushEasing) {
                tween<IntOffset>(durationMillis = 880, easing = verticalPushEasing)
            }
            AnimatedContent(
                targetState = currentStage,
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds(),
                transitionSpec = {
                    val forward = targetState.depth >= initialState.depth
                    if (forward) {
                        ContentTransform(
                            targetContentEnter = slideInVertically(
                                animationSpec = verticalPushSpec,
                                initialOffsetY = { fullHeight -> fullHeight }
                            ),
                            initialContentExit = slideOutVertically(
                                animationSpec = verticalPushSpec,
                                targetOffsetY = { fullHeight -> -fullHeight }
                            ),
                            targetContentZIndex = targetState.depth.toFloat(),
                            sizeTransform = null
                        )
                    } else {
                        ContentTransform(
                            targetContentEnter = slideInVertically(
                                animationSpec = verticalPushSpec,
                                initialOffsetY = { fullHeight -> -fullHeight }
                            ),
                            initialContentExit = slideOutVertically(
                                animationSpec = verticalPushSpec,
                                targetOffsetY = { fullHeight -> fullHeight }
                            ),
                            targetContentZIndex = targetState.depth.toFloat(),
                            sizeTransform = null
                        )
                    }
                },
                label = "fflab_screen_vertical_push"
            ) { stage ->
                when (stage) {
                    AppScreenStage.TURBO_PROCESSING -> {
                        val renderTurbo = if (encodingState.isHardwareTurboState()) encodingState else renderCache.turboEncoding
                        TurboProcessingScreen(
                            state = renderTurbo,
                            isActiveStage = currentStage == AppScreenStage.TURBO_PROCESSING,
                            onCancel = viewModel::cancelEncoding,
                            onOpenOutput = onOpenOutput,
                            onEditOutput = viewModel::editCompletedOutput,
                            onShareOutput = onShareOutput,
                            onDoneReturnHome = { viewModel.dismissEncodingResult(returnToWorkbench = true) },
                            onTryRemuxAndRetry = viewModel::tryRemuxThenRetryTurbo,
                            onTryAudioConvertAndRetry = viewModel::tryAudioConvertThenRetryTurbo,
                            onOpenVideoOnlyPrep = viewModel::openVideoOnlyPrepForTurbo,
                            onOpenVideoAudioPrep = viewModel::openVideoAudioPrepForTurbo,
                            onFallbackToFfmpeg = { viewModel.fallbackFromTurboToFfmpeg(useFastPreset = false) },
                            onFallbackToFfmpegFast = { viewModel.fallbackFromTurboToFfmpeg(useFastPreset = true) }
                        )
                    }

                    AppScreenStage.PROCESSING -> {
                        val renderEncoding = if (encodingState !is EncodingState.Idle && !encodingState.isHardwareTurboState()) {
                            encodingState
                        } else {
                            renderCache.standardEncoding
                        }
                        ProcessingScreen(
                            state = renderEncoding,
                            isActiveStage = currentStage == AppScreenStage.PROCESSING,
                            onCancel = viewModel::cancelEncoding,
                            onSwitchToTurbo = { viewModel.switchCurrentJobToTurbo() },
                            turboH264LimitAdvice = if (renderEncoding is EncodingState.Running && renderEncoding.canSwitchToTurbo) {
                                viewModel.resolveActiveJobTurboH264LimitAdvice()
                            } else null,
                            onSwitchToTurboWithOverride = { codecOverride, resOverride ->
                                viewModel.switchCurrentJobToTurbo(
                                    overrideCodec = codecOverride,
                                    overrideResolution = resOverride
                                )
                            },
                            onOpenOutput = onOpenOutput,
                            onEditOutput = viewModel::editCompletedOutput,
                            onShareOutput = onShareOutput,
                            onDoneReturnHome = { viewModel.dismissEncodingResult(returnToWorkbench = true) },
                            onRetryEdit = { viewModel.dismissEncodingResult(returnToWorkbench = false) }
                        )
                    }

                    AppScreenStage.AI_SUBTITLE_PROCESSING -> {
                        val renderAiState = if (uiState.aiJobState.isScreenOpen) {
                            uiState.aiJobState
                        } else {
                            renderCache.aiSubtitleJob
                        }
                        AiSubtitleProcessingScreen(
                            state = renderAiState,
                            exportBanner = uiState.aiExportBanner,
                            isActiveStage = currentStage == AppScreenStage.AI_SUBTITLE_PROCESSING,
                            onCancel = viewModel::cancelAiSubtitleGeneration,
                            onExportSrt = { viewModel.exportSubtitlesAsFile(asAss = false) },
                            onExportAss = { viewModel.exportSubtitlesAsFile(asAss = true) },
                            onOpenStudio = viewModel::dismissAiSubtitleProcessingScreen,
                            onBackToSettings = viewModel::dismissAiSubtitleProcessingScreen
                        )
                    }

                    AppScreenStage.CONFIG -> {
                        val activeCfg = uiState.activeConfig ?: renderCache.config
                        val media = uiState.mediaInfo ?: renderCache.media
                        if (activeCfg != null && media != null) {
                            ModeConfigScreen(
                                media = media,
                                config = activeCfg,
                                capabilities = uiState.capabilities,
                                validationError = uiState.validationError,
                                viewModel = viewModel,
                                pendingTurboContinuation = uiState.pendingTurboContinuation,
                                isActiveStage = currentStage == AppScreenStage.CONFIG,
                                isLoadingSubtitle = uiState.isLoadingSubtitle,
                                isAiAutoAdded = uiState.aiSubtitlesAutoAdded,
                                onPlaySourceMedia = { onPlaySourceMedia(media) },
                                onPickSubtitleFile = {
                                    subtitlePickerLauncher.launch(
                                        arrayOf("*/*")
                                    )
                                },
                                onStartAiSubtitleClick = { launchAiSubtitleWithNotifCheck(translateLoadedSubtitle = false) },
                                onStartTranslateLoadedSubtitleClick = { launchAiSubtitleWithNotifCheck(translateLoadedSubtitle = true) },
                                onDownloadAiModelsClick = { launchAiDownloadWithNotifCheck() },
                                onStartClick = { launchEncodingWithNotifCheck() }
                            )
                        }
                    }

                    AppScreenStage.HOME -> {
                        Scaffold(
                            containerColor = MaterialTheme.colorScheme.background,
                            topBar = {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .statusBarsPadding()
                                        .padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 0.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable { showCreditsDialog = true }
                                            .padding(horizontal = 8.dp, vertical = 6.dp)
                                            .testTag("ffmpeg_credits_button"),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        EditorialPencilInfoIcon(
                                            contentDescription = strings.creditsInfoCd,
                                            ringColor = MaterialTheme.colorScheme.secondary
                                        )
                                        Spacer(Modifier.width(7.dp))
                                        Text(
                                            text = stringResource(R.string.app_name),
                                            style = MaterialTheme.typography.headlineSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box {
                                            IconButton(
                                                onClick = { showLanguageMenu = true },
                                                modifier = Modifier.testTag("language_button")
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Language,
                                                    contentDescription = strings.languageSelectorCd,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(21.dp)
                                                )
                                            }
                                            DropdownMenu(
                                                expanded = showLanguageMenu,
                                                onDismissRequest = { showLanguageMenu = false },
                                                containerColor = MaterialTheme.colorScheme.surface
                                            ) {
                                                val systemDetected = remember(showLanguageMenu) {
                                                    AppLanguageController.detectSystemLanguage()
                                                }
                                                DropdownMenuItem(
                                                    text = {
                                                        Text(
                                                            text = "${strings.languageAutoSystem} · ${systemDetected.code.uppercase()}",
                                                            fontWeight = if (languagePreference == LanguagePreference.SYSTEM) FontWeight.SemiBold else FontWeight.Normal,
                                                            color = if (languagePreference == LanguagePreference.SYSTEM) {
                                                                MaterialTheme.colorScheme.primary
                                                            } else {
                                                                MaterialTheme.colorScheme.onSurface
                                                            }
                                                        )
                                                    },
                                                    trailingIcon = if (languagePreference == LanguagePreference.SYSTEM) {
                                                        {
                                                            Icon(
                                                                imageVector = Icons.Rounded.Check,
                                                                contentDescription = null,
                                                                tint = MaterialTheme.colorScheme.primary,
                                                                modifier = Modifier.size(18.dp)
                                                            )
                                                        }
                                                    } else null,
                                                    onClick = {
                                                        showLanguageMenu = false
                                                        viewModel.setLanguagePreference(LanguagePreference.SYSTEM)
                                                    },
                                                    modifier = Modifier.testTag("language_option_system")
                                                )
                                                DropdownMenuItem(
                                                    text = {
                                                        Text(
                                                            text = AppLanguage.TR.nativeName,
                                                            fontWeight = if (languagePreference == LanguagePreference.TR) FontWeight.SemiBold else FontWeight.Normal,
                                                            color = if (languagePreference == LanguagePreference.TR) {
                                                                MaterialTheme.colorScheme.primary
                                                            } else {
                                                                MaterialTheme.colorScheme.onSurface
                                                            }
                                                        )
                                                    },
                                                    trailingIcon = if (languagePreference == LanguagePreference.TR) {
                                                        {
                                                            Icon(
                                                                imageVector = Icons.Rounded.Check,
                                                                contentDescription = null,
                                                                tint = MaterialTheme.colorScheme.primary,
                                                                modifier = Modifier.size(18.dp)
                                                            )
                                                        }
                                                    } else null,
                                                    onClick = {
                                                        showLanguageMenu = false
                                                        viewModel.setLanguagePreference(LanguagePreference.TR)
                                                    },
                                                    modifier = Modifier.testTag("language_option_tr")
                                                )
                                                DropdownMenuItem(
                                                    text = {
                                                        Text(
                                                            text = AppLanguage.EN.nativeName,
                                                            fontWeight = if (languagePreference == LanguagePreference.EN) FontWeight.SemiBold else FontWeight.Normal,
                                                            color = if (languagePreference == LanguagePreference.EN) {
                                                                MaterialTheme.colorScheme.primary
                                                            } else {
                                                                MaterialTheme.colorScheme.onSurface
                                                            }
                                                        )
                                                    },
                                                    trailingIcon = if (languagePreference == LanguagePreference.EN) {
                                                        {
                                                            Icon(
                                                                imageVector = Icons.Rounded.Check,
                                                                contentDescription = null,
                                                                tint = MaterialTheme.colorScheme.primary,
                                                                modifier = Modifier.size(18.dp)
                                                            )
                                                        }
                                                    } else null,
                                                    onClick = {
                                                        showLanguageMenu = false
                                                        viewModel.setLanguagePreference(LanguagePreference.EN)
                                                    },
                                                    modifier = Modifier.testTag("language_option_en")
                                                )
                                            }
                                        }

                                        IconButton(
                                            onClick = { viewModel.setShowHistorySheet(true) },
                                            modifier = Modifier.testTag("history_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.History,
                                                contentDescription = strings.historyTitle,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(21.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        ) { innerPadding ->
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(innerPadding)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val extColors = LocalExtendedColors.current
                                val showAutoAdded = uiState.mediaAutoAddedFromEdit && !uiState.isProbing && uiState.mediaInfo != null
                                val arrivalScale = remember { Animatable(1f) }
                                LaunchedEffect(uiState.mediaInfo?.uri, showAutoAdded) {
                                    if (showAutoAdded) {
                                        arrivalScale.snapTo(1f)
                                        delay(520L)
                                        arrivalScale.animateTo(1.09f, tween(180))
                                        arrivalScale.animateTo(
                                            1f,
                                            spring(
                                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                                stiffness = Spring.StiffnessMedium
                                            )
                                        )
                                    } else {
                                        arrivalScale.snapTo(1f)
                                    }
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    AnimatedVisibility(
                                        visible = showAutoAdded,
                                        enter = fadeIn(tween(340)) +
                                            slideInVertically(
                                                animationSpec = spring(
                                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                                    stiffness = Spring.StiffnessMediumLow
                                                ),
                                                initialOffsetY = { -it }
                                            ) +
                                            scaleIn(
                                                initialScale = 0.84f,
                                                animationSpec = spring(
                                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                                    stiffness = Spring.StiffnessMediumLow
                                                )
                                            ),
                                        exit = fadeOut(tween(180)) + shrinkVertically(tween(180))
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 2.dp, bottom = 2.dp)
                                                .graphicsLayer {
                                                    scaleX = arrivalScale.value
                                                    scaleY = arrivalScale.value
                                                }
                                                .testTag("media_auto_added_label"),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.CheckCircle,
                                                contentDescription = null,
                                                tint = extColors.lossless,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Text(
                                                text = strings.mediaAutoAddedBadge,
                                                style = MaterialTheme.typography.titleSmall.copy(
                                                    fontFamily = PlayfairDisplayFontFamily,
                                                    fontSize = 15.5.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    letterSpacing = 0.35.sp
                                                ),
                                                color = extColors.lossless
                                            )
                                        }
                                    }
                                    MediaHeroCard(
                                        mediaInfo = uiState.mediaInfo,
                                        isProbing = uiState.isProbing,
                                        probeError = uiState.probeError,
                                        onPickGalleryVideo = {
                                            photoPickerLauncher.launch(
                                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                                            )
                                        },
                                        onPickAnyFile = {
                                            documentPickerLauncher.launch(
                                                arrayOf("video/*", "audio/*", "application/octet-stream")
                                            )
                                        },
                                        onChangeMedia = { viewModel.clearSelectedMedia() }
                                    )
                                }

                                // Grup 1: Hedef Boyut (Discord, WhatsApp, Özel Boyut)
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    ModeCategoryHeader(category = ModeCategory.TARGET_SIZE)
                                    TargetSizeModeRow(
                                        modes = targetSizeModes,
                                        mediaInfo = uiState.mediaInfo,
                                        onSelectMode = viewModel::selectMode
                                    )
                                }

                                // Grup 2: Videoyu Kes
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    ModeCategoryHeader(category = ModeCategory.TRIM)
                                    TrimFeatureCard(
                                        mode = ProcessingMode.TRIM_VIDEO,
                                        mediaInfo = uiState.mediaInfo,
                                        onClick = { viewModel.selectMode(ProcessingMode.TRIM_VIDEO) }
                                    )
                                }

                                // Grup 3: Diğer İşlemler (6 mod alt alta, özel sırada)
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    ModeCategoryHeader(category = ModeCategory.OTHER)
                                    OtherModesList(
                                        modes = otherModes,
                                        mediaInfo = uiState.mediaInfo,
                                        onSelectMode = viewModel::selectMode
                                    )
                                }

                                Spacer(Modifier.height(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    if (uiState.showHistorySheet) {
        HistorySheet(
            history = history,
            onDismiss = { viewModel.setShowHistorySheet(false) },
            onOpen = {
                viewModel.setShowHistorySheet(false)
                onOpenOutput(it)
            },
            onShare = {
                viewModel.setShowHistorySheet(false)
                onShareOutput(it)
            },
            onClearAll = viewModel::clearHistory
        )
    }

    val crashReport = pendingCrashReport
    if (crashReport != null) {
        AlertDialog(
            onDismissRequest = { pendingCrashReport = null },
            modifier = Modifier.testTag("crash_report_dialog"),
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    text = strings.crashReportDialogTitle,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.error
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = strings.crashReportDialogSub,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = 300.dp),
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.background,
                        border = BorderStroke(1.dp, LocalExtendedColors.current.subtleBorder)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .horizontalScroll(rememberScrollState())
                                .padding(10.dp)
                        ) {
                            Text(
                                text = crashReport,
                                style = MonoCodeStyle.copy(fontSize = 11.sp, lineHeight = 15.sp),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        runCatching {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("fflab_crash_report", crashReport))
                            Toast.makeText(context, strings.actionCopied, Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.testTag("crash_report_copy_button")
                ) {
                    Text(strings.actionCopyCrashReport)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingCrashReport = null },
                    modifier = Modifier.testTag("crash_report_close_button")
                ) {
                    Text(strings.actionClose)
                }
            }
        )
    }

    if (currentStage == AppScreenStage.HOME && pendingCrashReport == null && showStartupBgSetupDialog) {
        StartupBackgroundSetupDialog(
            isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations,
            showAppLaunchStep = hasOemAppLaunchStep,
            oemAppLaunchKind = oemAppLaunchKind,
            isAppLaunchConfirmed = effectiveAppLaunchApproved,
            onRequestBatteryOptimization = onRequestIgnoreBatteryOptimizations,
            onOpenAppLaunchSettings = onOpenAppLaunchSettings,
            onConfirmAppLaunchDone = { viewModel.setAppLaunchConfirmed(true) },
            onDismiss = { showStartupBgSetupDialog = false }
        )
    }

    if (showCreditsDialog) {
        OpenSourceCreditsDialog(
            onDismiss = { showCreditsDialog = false }
        )
    }
    }
}

@Composable
private fun OpenSourceCreditsDialog(
    onDismiss: () -> Unit
) {
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = strings.creditsDialogTitle,
                    style = MaterialTheme.typography.headlineSmall.copy(
                        fontFamily = PlayfairDisplayFontFamily,
                        fontStyle = FontStyle.Italic,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 23.sp,
                        lineHeight = 28.sp
                    ),
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = strings.creditsDialogSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            val scrollState = rememberScrollState()
            val coroutineScope = rememberCoroutineScope()
            val canScrollDown by remember {
                derivedStateOf { scrollState.maxValue > 0 && scrollState.value < scrollState.maxValue - 4 }
            }
            val surfaceColor = MaterialTheme.colorScheme.surface
            Box(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val runtimeFfmpegVer by produceState<String?>(initialValue = null) {
                        value = withContext(Dispatchers.IO) {
                            FfmpegEngine.getRuntimeFfmpegVersion()
                        }
                    }
                    val simdProfile = remember {
                        CpuSimdProfile.detect(NativeCpuAffinity::getArm64SimdMask)
                    }
                    val activeEncoderSimd by produceState(initialValue = FfmpegEngine.getCachedActiveEncoderSimd()) {
                        if (value == null && EncodingJobController.state.value !is EncodingState.Running) {
                            value = withContext(Dispatchers.IO) {
                                FfmpegEngine.probeActiveEncoderSimd()
                            }
                        }
                    }
                    val runtimeVersionTag = remember(runtimeFfmpegVer) {
                        runtimeFfmpegVer
                            ?.trim()
                            ?.removePrefix("v")
                            ?.removePrefix("n")
                            ?.takeIf { it.isNotBlank() }
                            ?.let { "v$it" }
                    }
                    val simdExtraNote = remember(simdProfile, activeEncoderSimd) {
                        buildList {
                            add("CPU SIMD: ${simdProfile.summaryLabel()}")
                            activeEncoderSimd?.x264Caps?.takeIf { it.isNotBlank() }?.let { add("x264: $it") }
                            activeEncoderSimd?.x265Caps?.takeIf { it.isNotBlank() }?.let { add("x265: $it") }
                        }.joinToString("\n")
                    }
                    CreditEntryCard(
                        sectionLabel = strings.creditsCoreSectionLabel,
                        libraryName = "FFmpeg",
                        authorLine = strings.creditsCoreCreators,
                        extraNote = strings.creditsCoreEncoders,
                        borderColor = extColors.subtleBorder
                    )
                    if (BuildConfig.CUSTOM_ARM64_SIMD_FFMPEG) {
                        CreditEntryCard(
                            sectionLabel = strings.creditsNextLibSectionLabel,
                            libraryName = "FFmpegKit Next (Full GPL · ARM64-O3)",
                            packageTag = buildString {
                                append("arthenica/ffmpeg-kit-next")
                                if (runtimeVersionTag != null) {
                                    append(" · ")
                                    append(runtimeVersionTag)
                                }
                                append(" · Runtime SIMD")
                            },
                            authorLine = strings.creditsOriginalLibCreator,
                            extraNote = simdExtraNote,
                            borderColor = extColors.subtleBorder
                        )
                    } else {
                        CreditEntryCard(
                            sectionLabel = strings.creditsOriginalLibSectionLabel,
                            libraryName = "FFmpegKit",
                            packageTag = if (runtimeVersionTag != null) {
                                "arthenica/ffmpeg-kit · $runtimeVersionTag"
                            } else {
                                "arthenica/ffmpeg-kit"
                            },
                            authorLine = strings.creditsOriginalLibCreator,
                            borderColor = extColors.subtleBorder
                        )
                        CreditEntryCard(
                            sectionLabel = strings.creditsForkSectionLabel,
                            libraryName = "FFmpegKit Maintained (Full GPL)",
                            packageTag = "dev.ffmpegkit-maintained · v8.1.9",
                            authorLine = strings.creditsForkMaintainer,
                            extraNote = simdExtraNote,
                            borderColor = extColors.subtleBorder
                        )
                    }
                    CreditEntryCard(
                        sectionLabel = strings.creditsMedia3SectionLabel,
                        libraryName = "AndroidX Media3 Transformer",
                        packageTag = "androidx.media3 · v1.11.1",
                        authorLine = strings.creditsMedia3Author,
                        borderColor = extColors.subtleBorder
                    )
                    CreditEntryCard(
                        sectionLabel = strings.creditsAiEnginesSectionLabel,
                        libraryName = "Sherpa-ONNX · ONNX Runtime · LiteRT-LM",
                        packageTag = "k2-fsa/sherpa-onnx · microsoft/onnxruntime · google-ai-edge/LiteRT-LM",
                        authorLine = strings.creditsAiEnginesAuthor,
                        extraNote = strings.creditsAiEnginesExtraNote,
                        borderColor = extColors.subtleBorder
                    )
                    CreditEntryCard(
                        sectionLabel = strings.creditsBalbalSectionLabel,
                        libraryName = "Balbal-v2-Manas (Eray Yapağcı)",
                        packageTag = "erayyapagci/balbal-v2-manas · balbal Community License 1.1",
                        authorLine = strings.creditsBalbalAuthor,
                        extraNote = strings.creditsBalbalExtraNote,
                        borderColor = extColors.subtleBorder
                    )
                }
                AnimatedVisibility(
                    visible = canScrollDown,
                    enter = fadeIn(animationSpec = tween(160)),
                    exit = fadeOut(animationSpec = tween(160)),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color.Transparent,
                                        surfaceColor.copy(alpha = 0.88f),
                                        surfaceColor
                                    )
                                )
                            )
                            .padding(top = 18.dp, bottom = 2.dp),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        Surface(
                            onClick = {
                                val step = if (scrollState.viewportSize > 0) {
                                    (scrollState.viewportSize * 0.85f).toInt().coerceAtLeast(240)
                                } else {
                                    scrollState.maxValue
                                }
                                val rawTarget = (scrollState.value + step).coerceAtMost(scrollState.maxValue)
                                val target = if (scrollState.maxValue - rawTarget < 120) {
                                    scrollState.maxValue
                                } else {
                                    rawTarget
                                }
                                coroutineScope.launch {
                                    scrollState.animateScrollTo(
                                        value = target,
                                        animationSpec = tween(durationMillis = 340)
                                    )
                                }
                            },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                            shadowElevation = 4.dp,
                            modifier = Modifier
                                .size(34.dp)
                                .testTag("credits_scroll_down_button")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = strings.creditsScrollDownCd,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("credits_close_button")
            ) {
                Text(
                    text = strings.actionClose,
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    )
}

@Composable
private fun CreditEntryCard(
    sectionLabel: String,
    libraryName: String,
    authorLine: String,
    borderColor: androidx.compose.ui.graphics.Color,
    packageTag: String? = null,
    extraNote: String? = null
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.background,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = sectionLabel,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = PlayfairDisplayFontFamily,
                    fontStyle = FontStyle.Italic,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.5.sp
                ),
                color = MaterialTheme.colorScheme.secondary
            )
            Text(
                text = libraryName,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = SpaceGroteskFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.5.sp
                ),
                color = MaterialTheme.colorScheme.onSurface
            )
            if (!packageTag.isNullOrBlank()) {
                Text(
                    text = packageTag,
                    style = MonoLabelStyle.copy(fontSize = 11.sp),
                    color = MaterialTheme.colorScheme.primary
                )
            }
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 2.dp),
                thickness = 0.8.dp,
                color = borderColor
            )
            Text(
                text = authorLine,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontWeight = FontWeight.Medium,
                    lineHeight = 17.sp
                ),
                color = MaterialTheme.colorScheme.onSurface
            )
            if (!extraNote.isNullOrBlank()) {
                Text(
                    text = extraNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

