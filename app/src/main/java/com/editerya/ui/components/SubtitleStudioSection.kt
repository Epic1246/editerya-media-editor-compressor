package com.editerya.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.graphics.Typeface
import android.net.Uri
import android.os.SystemClock
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.editerya.data.DeviceCodecInventory
import com.editerya.data.FfmpegPreviewClipEngine
import com.editerya.data.FfmpegPreviewMath
import com.editerya.data.PreviewPlaybackMode
import com.editerya.data.PreviewQuality
import com.editerya.data.VideoFrameScrubber
import com.editerya.data.createAudioReplacedPreviewMediaSource
import com.editerya.data.createLowLatencyPreviewPlayer
import com.editerya.domain.AppStrings
import com.editerya.domain.EncoderCapabilities
import com.editerya.domain.FfmpegMath
import com.editerya.domain.LocalAppStrings
import com.editerya.domain.Media3CompatibilityAdvisor
import com.editerya.domain.Media3IssueKind
import com.editerya.domain.MediaInfo
import com.editerya.domain.ModeConfigState
import com.editerya.domain.SubtitleCue
import com.editerya.domain.SubtitleEmbedMode
import com.editerya.domain.SubtitleFontOption
import com.editerya.domain.SubtitleFontSizeOption
import com.editerya.domain.SubtitleParser
import com.editerya.domain.SubtitlePreviewMetrics
import com.editerya.domain.SubtitleSoftsubContainer
import com.editerya.domain.SubtitleTrackInfo
import com.editerya.domain.localizedLabel
import com.editerya.domain.localizedTag
import com.editerya.ui.GeneratedSubtitleEntry
import com.editerya.ui.theme.ExtendedColors
import com.editerya.ui.theme.LocalExtendedColors
import com.editerya.ui.theme.MonoLabelStyle
import com.editerya.ui.theme.SpaceGroteskFontFamily
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Thread-safe process-scoped cache for bundled UTF-8 subtitle fonts (`assets/subtitle_fonts/`).
 * Preloaded asynchronously on [Dispatchers.IO] so [Typeface.createFromAsset] never performs asset
 * or decompression I/O on the Main Thread during 120Hz Compose composition.
 */
internal object SubtitleFontCache {
    private val familyCache = ConcurrentHashMap<SubtitleFontOption, FontFamily>(12)

    fun peekFontFamily(option: SubtitleFontOption): FontFamily? = familyCache[option]

    fun areAllLoaded(): Boolean = familyCache.size >= SubtitleFontOption.entries.size

    suspend fun preloadAll(context: Context) {
        if (areAllLoaded()) return
        val appContext = context.applicationContext
        withContext(Dispatchers.IO) {
            for (opt in SubtitleFontOption.entries) {
                if (familyCache.containsKey(opt)) continue
                val family = runCatching {
                    val tf = Typeface.createFromAsset(appContext.assets, opt.assetPath)
                    FontFamily(tf)
                }.getOrDefault(FontFamily.SansSerif)
                familyCache.putIfAbsent(opt, family)
            }
        }
    }
}

/**
 * Self-contained Android [FrameLayout] hosting the opt-in live [TextureView] for Media3 [ExoPlayer]:
 * - Uses native Android [ViewOutlineProvider] rounded-corner clipping instead of Compose `.clip()`
 *   over a hardware `TextureLayer`, preventing `libhwui` `RenderThread` `SIGABRT`/`SIGSEGV` crashes
 *   on Android 15-16 during `LazyColumn` / `AnimatedContent` compositing.
 * - Measures the child [TextureView] to exact letterbox/pillarbox dimensions inside [onMeasure]
 *   without requiring `BoxWithConstraints` (`SubcomposeLayout`) or clobbering ExoPlayer's own
 *   rotation matrix on 90°/270° portrait videos.
 * - Attaches/detaches [ExoPlayer.setVideoTextureView] idempotently only when the player reference
 *   changes, avoiding redundant surface rebinds during Compose recompositions.
 */
internal class LivePreviewVideoContainer(
    context: Context,
    cornerRadiusPx: Float,
    private val centerCrop: Boolean = false
) : FrameLayout(context) {

    private val textureView = TextureView(context).apply {
        layoutParams = LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
    }

    private var videoAspectRatio: Float = 16f / 9f
    private var boundPlayer: ExoPlayer? = null

    init {
        val safeRadius = cornerRadiusPx.takeIf { it.isFinite() && it > 0f } ?: 0f
        if (safeRadius > 0f) {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val w = view.width
                    val h = view.height
                    if (w > 0 && h > 0) {
                        outline.setRoundRect(0, 0, w, h, safeRadius)
                    }
                }
            }
            clipToOutline = true
        }
        addView(textureView)
    }

    fun updateAspectRatio(aspect: Float) {
        val clean = aspect.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.25f, 4.0f) ?: (16f / 9f)
        if (abs(clean - videoAspectRatio) > 0.005f) {
            videoAspectRatio = clean
            requestLayout()
        }
    }

    fun bindPlayer(player: ExoPlayer?) {
        if (boundPlayer === player) return
        boundPlayer?.let { prev ->
            runCatching { prev.clearVideoTextureView(textureView) }
        }
        boundPlayer = player
        player?.let { next ->
            runCatching { next.setVideoTextureView(textureView) }
        }
    }

    fun releasePlayerSurface() {
        boundPlayer?.let { prev ->
            runCatching { prev.clearVideoTextureView(textureView) }
        }
        boundPlayer = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val parentW = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(0)
        val parentH = MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(0)
        setMeasuredDimension(parentW, parentH)
        if (parentW <= 0 || parentH <= 0) return

        val ratio = videoAspectRatio.takeIf { it.isFinite() && it > 0f } ?: (16f / 9f)
        val parentRatio = parentW.toFloat() / parentH.toFloat()
        val childW: Int
        val childH: Int
        if (centerCrop) {
            if (ratio > parentRatio) {
                childH = parentH
                childW = (parentH * ratio).roundToInt().coerceAtLeast(parentW)
            } else {
                childW = parentW
                childH = (parentW / ratio).roundToInt().coerceAtLeast(parentH)
            }
        } else {
            if (ratio > parentRatio) {
                childW = parentW
                childH = (parentW / ratio).roundToInt().coerceIn(1, parentH)
            } else {
                childH = parentH
                childW = (parentH * ratio).roundToInt().coerceIn(1, parentW)
            }
        }
        textureView.measure(
            MeasureSpec.makeMeasureSpec(childW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(childH, MeasureSpec.EXACTLY)
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val parentW = (right - left).coerceAtLeast(0)
        val parentH = (bottom - top).coerceAtLeast(0)
        val cw = textureView.measuredWidth
        val ch = textureView.measuredHeight
        val cx = (parentW - cw) / 2
        val cy = (parentH - ch) / 2
        textureView.layout(cx, cy, cx + cw, cy + ch)
    }
}

/**
 * Interactive Subtitle Studio:
 * - Frame-first 16:9 preview powered by [VideoFrameScrubber] on open and during 120Hz scrubbing
 *   (zero auto-mounted `TextureView` or hardware `MediaCodec` spin-up while opening the screen).
 * - Opt-in live Jetpack Media3 [ExoPlayer] playback with audio when the user taps Play (with
 *   automatic seamless fallback to silent frame-stepping whenever the source container/codec is
 *   unsupported by Media3).
 * - Live WYSIWYG subtitle overlay rendered in the exact bundled full-UTF-8 font and size.
 * - Trim-style dark-brown 120Hz timeline bar + editable timestamp & active cue range boxes.
 * - Infinite right-to-left virtualized horizontal subtitle ribbon with momentum fling physics,
 *   real-time 4-way synchronization (ribbon <-> bar <-> time box <-> video), and direct inline
 *   tap-to-edit box immediately underneath.
 */
@OptIn(ExperimentalLayoutApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun SubtitleStudioSection(
    media: MediaInfo,
    config: ModeConfigState,
    isLoadingSubtitle: Boolean,
    isActiveStage: Boolean,
    onPickSubtitleFile: () -> Unit,
    onLoadEmbeddedTrack: (SubtitleTrackInfo) -> Unit,
    onUpdateCue: (cueId: Long, newText: String, newStartSec: Double?, newEndSec: Double?) -> Unit,
    onAddCueAt: (timeSec: Double) -> Long,
    onDeleteCue: (cueId: Long) -> Unit,
    onSaveSubtitleClick: () -> Unit = {},
    exportBanner: String? = null,
    isAiAutoAdded: Boolean = false,
    generatedSubtitles: List<GeneratedSubtitleEntry> = emptyList(),
    activeGeneratedSubtitleId: Long? = null,
    onSelectGeneratedSubtitle: (Long) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current

    val totalDurationSec = remember(media.durationSec, config.subtitleCues) {
        val mediaDur = media.durationSec?.takeIf { it.isFinite() && it > 0.2 }
        val lastCueEnd = config.subtitleCues
            .mapNotNull { it.endSec.takeIf { end -> end.isFinite() && end > 0.0 } }
            .maxOrNull()
        maxOf(mediaDur ?: 0.0, lastCueEnd ?: 0.0, 10.0)
    }

    // Check container support instantly without Binder IPC; probe MediaCodecList off Main Thread
    val containerUnsupported = remember(media.extension, media.hasVideo) {
        !media.hasVideo || media.extension.lowercase() in Media3CompatibilityAdvisor.UNSUPPORTED_CONTAINERS
    }
    var compatChecked by remember(media.uri) { mutableStateOf(containerUnsupported) }
    // 3-tier silent playback strategy:
    // - DIRECT_MEDIA3: native hardware Media3 video + audio
    // - AUDIO_ONLY_FFMPEG: hardware Media3 video + fast background FFmpeg AAC audio chunks (~50ms)
    // - FULL_FFMPEG: full FFmpeg video+audio chunks when video/container itself is incompatible
    var playbackMode by remember(media.uri) {
        mutableStateOf(
            if (containerUnsupported) PreviewPlaybackMode.FULL_FFMPEG
            else PreviewPlaybackMode.DIRECT_MEDIA3
        )
    }
    val isChunkedPlaybackMode = playbackMode != PreviewPlaybackMode.DIRECT_MEDIA3
    var isLiveExoRequested by remember(media.uri) { mutableStateOf(false) }
    var pendingAutoPlay by remember(media.uri) { mutableStateOf(false) }
    var isFfmpegPlaybackActive by remember(media.uri) { mutableStateOf(false) }
    var isFfmpegBuffering by remember(media.uri) { mutableStateOf(false) }
    var ffmpegStreamOriginSec by remember(media.uri) { mutableDoubleStateOf(0.0) }
    var ffmpegStreamNonce by remember(media.uri) { mutableIntStateOf(0) }
    var exoFirstFrameRendered by remember(media.uri) { mutableStateOf(false) }
    var isInitialFrameLoading by remember(media.uri) { mutableStateOf(media.hasVideo) }

    LaunchedEffect(media.uri, media.videoCodec, media.audioCodec, media.extension, isActiveStage) {
        if (!isActiveStage || compatChecked) return@LaunchedEffect
        val resolvedMode = try {
            withContext(Dispatchers.Default) {
                val compat = Media3CompatibilityAdvisor.diagnose(
                    media = media,
                    config = config,
                    device = DeviceCodecInventory.queryCurrentDevice()
                )
                FfmpegPreviewMath.resolvePreviewPlaybackMode(
                    hasVideo = media.hasVideo,
                    hasAudio = media.hasAudio,
                    extension = media.extension,
                    report = compat
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            PreviewPlaybackMode.FULL_FFMPEG
        }
        if (resolvedMode != PreviewPlaybackMode.DIRECT_MEDIA3) {
            playbackMode = resolvedMode
            isLiveExoRequested = false
            pendingAutoPlay = false
        }
        compatChecked = true
    }

    var currentTimeSec by remember(media.uri) { mutableDoubleStateOf(0.0) }
    var isPlaying by remember(media.uri) { mutableStateOf(false) }
    var isScrubbing by remember(media.uri) { mutableStateOf(false) }
    var selectedCueId by remember(media.uri) { mutableStateOf<Long?>(null) }
    var showBulkEditorDialog by remember(media.uri) { mutableStateOf(false) }
    var recordingCueId by remember(media.uri) { mutableStateOf<Long?>(null) }
    var recordingStartSec by remember(media.uri) { mutableStateOf<Double?>(null) }
    var stageSizePx by remember(media.uri) { mutableStateOf(IntSize.Zero) }
    var videoAspect by remember(media.uri) {
        val w = (media.width ?: 16).coerceAtLeast(1)
        val h = (media.height ?: 9).coerceAtLeast(1)
        val ratio = w.toFloat() / h.toFloat()
        mutableFloatStateOf(if (ratio.isFinite() && ratio > 0f) ratio.coerceIn(0.25f, 4.0f) else (16f / 9f))
    }

    // Exclusive VPU ownership:
    // - On screen open / idle / scrubbing in FFmpeg mode: ONLY VideoFrameScrubber holds a session.
    // - When live playback is active (direct Media3 OR built-in FFmpeg chunked MP4 playback):
    //   VideoFrameScrubber closes FIRST before ExoPlayer spins up, while previewBitmap stays visible
    //   until onRenderedFirstFrame() fires so there is zero black flash.
    // - On Back or Start Encoding (isActiveStage == false): all engines close synchronously.
    val shouldRunExoPlayer = isActiveStage && media.hasVideo && (
        (!isChunkedPlaybackMode && isLiveExoRequested) ||
            (isChunkedPlaybackMode && isFfmpegPlaybackActive)
        )
    val shouldRunScrubber = isActiveStage && media.hasVideo && !shouldRunExoPlayer

    var previewScrubber by remember(media.uri) { mutableStateOf<VideoFrameScrubber?>(null) }
    var previewBitmap by remember(media.uri) { mutableStateOf<Bitmap?>(null) }
    var ffmpegPreviewEngine by remember(media.uri) { mutableStateOf<FfmpegPreviewClipEngine?>(null) }

    DisposableEffect(media.uri, isActiveStage, isChunkedPlaybackMode) {
        if (!isActiveStage || !media.hasVideo || !isChunkedPlaybackMode) {
            ffmpegPreviewEngine = null
            onDispose {}
        } else {
            val engine = FfmpegPreviewClipEngine(
                context = appContext,
                uri = media.uri,
                hasAudio = media.hasAudio,
                modeTag = "sub",
                maxCachedSegments = 4
            )
            ffmpegPreviewEngine = engine
            onDispose {
                ffmpegPreviewEngine = null
                runCatching { engine.close() }
            }
        }
    }

    DisposableEffect(media.uri, shouldRunScrubber) {
        if (!shouldRunScrubber) {
            previewScrubber = null
            onDispose {}
        } else {
            val scrubber = runCatching {
                VideoFrameScrubber(appContext, media.uri, media.durationSec)
            }.getOrNull()
            previewScrubber = scrubber
            onDispose {
                previewScrubber = null
                runCatching { scrubber?.close() }
            }
        }
    }

    val latestTimeSec = rememberUpdatedState(currentTimeSec)
    val latestIsScrubbing = rememberUpdatedState(isScrubbing)
    val latestPlaybackMode = rememberUpdatedState(playbackMode)

    // Pre-warm timeline keyframes gently in background (always rethrows CancellationException)
    LaunchedEffect(previewScrubber) {
        val activeScrubber = previewScrubber ?: return@LaunchedEffect
        try {
            activeScrubber.prewarmTimeline(maxSamples = 18)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        }
    }

    // Stage 0: 0ms RAM lookup on every scrub tick
    LaunchedEffect(previewScrubber, currentTimeSec) {
        val activeScrubber = previewScrubber ?: return@LaunchedEffect
        val safeSec = if (currentTimeSec.isFinite()) currentTimeSec.coerceAtLeast(0.0) else 0.0
        val cached = activeScrubber.peekInstantFrame(
            timeSec = safeSec,
            allowNearbyFallback = latestIsScrubbing.value
        )
        if (cached != null) {
            previewBitmap = cached.bitmap
            isInitialFrameLoading = false
        }
    }

    // Stage 1: Conflated 120Hz fast keyframe decode (never starves during fast ribbon/bar drag)
    LaunchedEffect(previewScrubber) {
        val activeScrubber = previewScrubber ?: return@LaunchedEffect
        snapshotFlow { latestTimeSec.value }
            .distinctUntilChanged()
            .conflate()
            .collect { rawSec ->
                val sec = if (rawSec.isFinite()) rawSec.coerceAtLeast(0.0) else 0.0
                if (activeScrubber.hasCrispFrame(sec)) {
                    activeScrubber.peekInstantFrame(sec, allowNearbyFallback = false)?.let { cached ->
                        previewBitmap = cached.bitmap
                    }
                    isInitialFrameLoading = false
                    return@collect
                }
                val fastDecoded = try {
                    activeScrubber.extractFrame(sec, PreviewQuality.FAST_SCRUB)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                if (fastDecoded != null) {
                    previewBitmap = fastDecoded
                }
                isInitialFrameLoading = false
            }
    }

    // Stage 2: Crisp 480p ARGB_8888 frame refinement when settled or paused
    LaunchedEffect(previewScrubber, currentTimeSec, isScrubbing) {
        val activeScrubber = previewScrubber ?: return@LaunchedEffect
        val targetSec = if (currentTimeSec.isFinite()) currentTimeSec.coerceAtLeast(0.0) else 0.0
        if (activeScrubber.hasCrispFrame(targetSec)) {
            activeScrubber.peekInstantFrame(targetSec, allowNearbyFallback = false)?.let { cached ->
                previewBitmap = cached.bitmap
            }
            return@LaunchedEffect
        }
        delay(if (isScrubbing) 220L else 65L)
        val crisp = try {
            activeScrubber.extractFrame(targetSec, PreviewQuality.EXACT_CRISP)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        if (crisp != null && abs(latestTimeSec.value - targetSec) < 0.08) {
            previewBitmap = crisp
        }
    }

    // Low-latency Media3 ExoPlayer lifecycle (serves direct playback, audio-only FFmpeg, & full FFmpeg chunks)
    var exoPlayer by remember(media.uri) { mutableStateOf<ExoPlayer?>(null) }
    var lastExoSeekWallMs by remember(media.uri) { mutableLongStateOf(0L) }

    DisposableEffect(media.uri, shouldRunExoPlayer, playbackMode) {
        if (!shouldRunExoPlayer) {
            exoPlayer = null
            exoFirstFrameRendered = false
            if (!isActiveStage) {
                isLiveExoRequested = false
                isFfmpegPlaybackActive = false
                isFfmpegBuffering = false
                pendingAutoPlay = false
                isPlaying = false
            }
            onDispose {}
        } else {
            val isDirectMode = playbackMode == PreviewPlaybackMode.DIRECT_MEDIA3
            val autoPlayDirectNow = pendingAutoPlay && isDirectMode
            pendingAutoPlay = false
            val player = runCatching {
                createLowLatencyPreviewPlayer(appContext).apply {
                    if (isDirectMode) {
                        setMediaItem(MediaItem.fromUri(media.uri))
                        val startPosMs = if (currentTimeSec.isFinite() && currentTimeSec > 0.05) {
                            (currentTimeSec * 1000.0).toLong().coerceAtLeast(0L)
                        } else {
                            0L
                        }
                        if (startPosMs > 0L) {
                            seekTo(startPosMs)
                        }
                        playWhenReady = autoPlayDirectNow
                        prepare()
                    }
                }
            }.getOrNull()

            if (player == null) {
                exoFirstFrameRendered = false
                isLiveExoRequested = false
                isFfmpegPlaybackActive = false
                isFfmpegBuffering = false
                isPlaying = false
                onDispose {}
            } else {
                val listener = object : Player.Listener {
                    override fun onRenderedFirstFrame() {
                        exoFirstFrameRendered = true
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val mode = latestPlaybackMode.value
                        if (mode != PreviewPlaybackMode.FULL_FFMPEG) {
                            // Silently escalate in background with zero prompts:
                            // - Audio-specific error in DIRECT_MEDIA3 -> fast AUDIO_ONLY_FFMPEG first
                            // - Video/container error OR AUDIO_ONLY_FFMPEG failure -> FULL_FFMPEG
                            val audioOnlyErr = mode == PreviewPlaybackMode.DIRECT_MEDIA3 &&
                                media.hasAudio &&
                                (error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                                    error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ||
                                    Media3CompatibilityAdvisor.isAudioSpecificFailure(error.errorCodeName, error.message))
                            exoFirstFrameRendered = false
                            isLiveExoRequested = false
                            playbackMode = if (audioOnlyErr) {
                                PreviewPlaybackMode.AUDIO_ONLY_FFMPEG
                            } else {
                                PreviewPlaybackMode.FULL_FFMPEG
                            }
                            ffmpegStreamOriginSec = latestTimeSec.value.coerceIn(0.0, totalDurationSec)
                            isFfmpegBuffering = true
                            isFfmpegPlaybackActive = true
                            ffmpegStreamNonce += 1
                        } else {
                            isPlaying = false
                            isFfmpegBuffering = false
                            isFfmpegPlaybackActive = false
                            exoFirstFrameRendered = false
                        }
                    }

                    override fun onIsPlayingChanged(playingNow: Boolean) {
                        isPlaying = playingNow
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED && !isFfmpegBuffering) {
                            isPlaying = false
                            if (latestPlaybackMode.value != PreviewPlaybackMode.DIRECT_MEDIA3) {
                                isFfmpegPlaybackActive = false
                            }
                        }
                    }

                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (videoSize.width > 0 && videoSize.height > 0) {
                            val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) /
                                videoSize.height.toFloat()
                            if (ratio.isFinite() && ratio > 0f) {
                                videoAspect = ratio.coerceIn(0.25f, 4.0f)
                            }
                        }
                    }
                }
                val attached = runCatching {
                    player.addListener(listener)
                }.isSuccess
                if (!attached) {
                    runCatching { player.release() }
                    exoFirstFrameRendered = false
                    isLiveExoRequested = false
                    isFfmpegPlaybackActive = false
                    isFfmpegBuffering = false
                    isPlaying = false
                    onDispose {}
                } else {
                    exoPlayer = player
                    onDispose {
                        runCatching { player.removeListener(listener) }
                        runCatching { player.release() }
                        exoPlayer = null
                        exoFirstFrameRendered = false
                    }
                }
            }
        }
    }

    // Built-in FFmpeg sliding-chunk player:
    // - AUDIO_ONLY_FFMPEG: converts ONLY audio to AAC (~50ms chunks) while original video decodes on hardware Media3
    // - FULL_FFMPEG: converts both video+audio whenever video/container itself is incompatible
    LaunchedEffect(playbackMode, isFfmpegPlaybackActive, ffmpegStreamNonce, exoPlayer, ffmpegPreviewEngine) {
        if (playbackMode == PreviewPlaybackMode.DIRECT_MEDIA3 || !isFfmpegPlaybackActive) return@LaunchedEffect
        val player = exoPlayer ?: return@LaunchedEffect
        val engine = ffmpegPreviewEngine ?: return@LaunchedEffect
        val isAudioOnlyMode = playbackMode == PreviewPlaybackMode.AUDIO_ONLY_FFMPEG

        val originSec = ffmpegStreamOriginSec.coerceIn(0.0, (totalDurationSec - 0.15).coerceAtLeast(0.0))
        val remainingFromOrigin = (totalDurationSec - originSec).coerceAtLeast(0.2)
        val firstDur = if (isAudioOnlyMode) {
            if (remainingFromOrigin <= 20.0) remainingFromOrigin
            else FfmpegPreviewMath.SUBTITLE_AUDIO_ONLY_FIRST_CHUNK_SEC
        } else {
            minOf(FfmpegPreviewMath.SUBTITLE_FIRST_CHUNK_SEC, remainingFromOrigin)
        }
        isFfmpegBuffering = true
        exoFirstFrameRendered = false

        val firstFile = try {
            if (isAudioOnlyMode) {
                engine.getOrRenderAudioOnlySegment(
                    startSec = originSec,
                    durationSec = firstDur,
                    cancelPreviousInFlight = true
                )
            } else {
                engine.getOrRenderSegment(
                    startSec = originSec,
                    durationSec = firstDur,
                    isCompactSquarePreview = false,
                    cancelPreviousInFlight = true
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }

        if (!isActive || !isFfmpegPlaybackActive) {
            isFfmpegBuffering = false
            return@LaunchedEffect
        }
        if (firstFile == null) {
            if (isAudioOnlyMode) {
                // Silent escalation to full FFmpeg preview
                playbackMode = PreviewPlaybackMode.FULL_FFMPEG
                isFfmpegBuffering = true
                ffmpegStreamNonce += 1
            } else {
                isFfmpegBuffering = false
                isFfmpegPlaybackActive = false
                isPlaying = false
            }
            return@LaunchedEffect
        }

        val firstStartMs = (originSec * 1000.0).roundToLong().coerceAtLeast(0L)
        val firstEndMs = ((originSec + firstDur) * 1000.0).roundToLong().coerceAtLeast(firstStartMs + 150L)
        val started = runCatching {
            if (isAudioOnlyMode) {
                val mergedFirst = createAudioReplacedPreviewMediaSource(
                    context = appContext,
                    videoUri = media.uri,
                    startMs = firstStartMs,
                    endMs = firstEndMs,
                    audioChunkFile = firstFile,
                    mediaId = firstStartMs.toString()
                )
                player.setMediaSource(mergedFirst)
            } else {
                val firstItem = MediaItem.Builder()
                    .setUri(Uri.fromFile(firstFile))
                    .setMediaId(firstStartMs.toString())
                    .build()
                player.setMediaItem(firstItem)
            }
            player.prepare()
            player.play()
            true
        }.getOrDefault(false)
        isFfmpegBuffering = false
        if (!started) {
            if (isAudioOnlyMode) {
                playbackMode = PreviewPlaybackMode.FULL_FFMPEG
                isFfmpegBuffering = true
                ffmpegStreamNonce += 1
            } else {
                isFfmpegPlaybackActive = false
                isPlaying = false
            }
            return@LaunchedEffect
        }

        // In AUDIO_ONLY_FFMPEG mode, guard against silent hardware video decoder stalls on exotic containers
        if (isAudioOnlyMode) {
            val launchWallMs = SystemClock.elapsedRealtime()
            var startedOnce = false
            while (isActive && isFfmpegPlaybackActive && playbackMode == PreviewPlaybackMode.AUDIO_ONLY_FFMPEG) {
                val nowPlaying = runCatching { player.isPlaying }.getOrDefault(false)
                if (nowPlaying || exoFirstFrameRendered) {
                    startedOnce = true
                    break
                }
                if (SystemClock.elapsedRealtime() - launchWallMs > 4_500L) {
                    runCatching { player.pause() }
                    playbackMode = PreviewPlaybackMode.FULL_FFMPEG
                    ffmpegStreamOriginSec = latestTimeSec.value.coerceIn(0.0, totalDurationSec)
                    isFfmpegBuffering = true
                    ffmpegStreamNonce += 1
                    return@LaunchedEffect
                }
                delay(50L)
            }
            if (!startedOnce) return@LaunchedEffect
        }

        // Continuously pre-render follow-up chunks in the background (staying 1-2 chunks ahead)
        // for seamless, gapless playback across long videos with minimal cache footprint.
        val followupSec = if (isAudioOnlyMode) {
            FfmpegPreviewMath.SUBTITLE_AUDIO_ONLY_FOLLOWUP_CHUNK_SEC
        } else {
            FfmpegPreviewMath.SUBTITLE_FOLLOWUP_CHUNK_SEC
        }
        var nextChunkStart = originSec + firstDur
        while (isActive && isFfmpegPlaybackActive && nextChunkStart < totalDurationSec - 0.12) {
            val remainingQueued = runCatching {
                player.mediaItemCount - player.currentMediaItemIndex - 1
            }.getOrDefault(0)
            if (remainingQueued >= 2) {
                delay(250L)
                continue
            }
            val chunkDur = minOf(
                followupSec,
                (totalDurationSec - nextChunkStart).coerceAtLeast(0.2)
            )
            val nextFile = try {
                if (isAudioOnlyMode) {
                    engine.getOrRenderAudioOnlySegment(
                        startSec = nextChunkStart,
                        durationSec = chunkDur,
                        cancelPreviousInFlight = false
                    )
                } else {
                    engine.getOrRenderSegment(
                        startSec = nextChunkStart,
                        durationSec = chunkDur,
                        isCompactSquarePreview = false,
                        cancelPreviousInFlight = false
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (nextFile == null || !isActive || !isFfmpegPlaybackActive) break

            val chunkStartMs = (nextChunkStart * 1000.0).roundToLong().coerceAtLeast(0L)
            val chunkEndMs = ((nextChunkStart + chunkDur) * 1000.0).roundToLong().coerceAtLeast(chunkStartMs + 150L)
            val queued = runCatching {
                if (isAudioOnlyMode) {
                    val mergedNext = createAudioReplacedPreviewMediaSource(
                        context = appContext,
                        videoUri = media.uri,
                        startMs = chunkStartMs,
                        endMs = chunkEndMs,
                        audioChunkFile = nextFile,
                        mediaId = chunkStartMs.toString()
                    )
                    player.addMediaSource(mergedNext)
                } else {
                    val nextItem = MediaItem.Builder()
                        .setUri(Uri.fromFile(nextFile))
                        .setMediaId(chunkStartMs.toString())
                        .build()
                    player.addMediaItem(nextItem)
                }
                true
            }.getOrDefault(false)
            if (!queued) break
            nextChunkStart += chunkDur
        }
    }

    // Pause playback cleanly whenever app moves to background
    DisposableEffect(lifecycleOwner, exoPlayer) {
        val player = exoPlayer
        if (player == null) {
            onDispose {}
        } else {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                    runCatching {
                        if (player.isPlaying) {
                            player.pause()
                        }
                    }
                    ffmpegPreviewEngine?.cancelInFlight()
                    isPlaying = false
                    isFfmpegBuffering = false
                    if (latestPlaybackMode.value != PreviewPlaybackMode.DIRECT_MEDIA3) {
                        isFfmpegPlaybackActive = false
                    }
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }
    }

    // 60-120Hz live position sync while ExoPlayer is genuinely playing (direct, audio-only, OR full FFmpeg)
    LaunchedEffect(exoPlayer, isPlaying, isScrubbing, playbackMode) {
        val player = exoPlayer ?: return@LaunchedEffect
        val isChunked = playbackMode != PreviewPlaybackMode.DIRECT_MEDIA3
        while (isActive && isPlaying && !isScrubbing) {
            val actuallyPlaying = runCatching { player.isPlaying }.getOrDefault(false)
            if (!actuallyPlaying) break
            val posMs = runCatching { player.currentPosition.coerceAtLeast(0L) }.getOrNull()
            if (posMs == null) {
                isPlaying = false
                if (!isChunked) {
                    isLiveExoRequested = false
                    playbackMode = PreviewPlaybackMode.FULL_FFMPEG
                } else {
                    isFfmpegPlaybackActive = false
                }
                break
            }
            val baseMs = if (isChunked) {
                runCatching { player.currentMediaItem?.mediaId?.toLongOrNull() }.getOrNull() ?: 0L
            } else {
                0L
            }
            currentTimeSec = ((baseMs + posMs) / 1000.0).coerceIn(0.0, totalDurationSec)
            delay(16L)
        }
    }

    fun seekVideoTo(targetSec: Double, dragging: Boolean) {
        if (!targetSec.isFinite()) return
        val clamped = targetSec.coerceIn(0.0, totalDurationSec)
        currentTimeSec = clamped
        val player = exoPlayer
        if (player != null && playbackMode == PreviewPlaybackMode.DIRECT_MEDIA3) {
            val nowMs = SystemClock.elapsedRealtime()
            if (!dragging || nowMs - lastExoSeekWallMs >= 65L) {
                lastExoSeekWallMs = nowMs
                runCatching { player.seekTo((clamped * 1000.0).toLong().coerceAtLeast(0L)) }
            }
        }
    }

    fun pausePlayback() {
        val player = exoPlayer
        if (player != null) {
            runCatching {
                if (player.isPlaying || player.playWhenReady) {
                    player.pause()
                }
            }
        }
        ffmpegPreviewEngine?.cancelInFlight()
        if (playbackMode != PreviewPlaybackMode.DIRECT_MEDIA3) {
            isFfmpegPlaybackActive = false
            isFfmpegBuffering = false
        }
        isPlaying = false
        pendingAutoPlay = false
    }

    fun togglePlayPause() {
        if (playbackMode == PreviewPlaybackMode.DIRECT_MEDIA3) {
            val player = exoPlayer
            if (player == null) {
                if (currentTimeSec >= totalDurationSec - 0.15) {
                    currentTimeSec = 0.0
                }
                exoFirstFrameRendered = false
                pendingAutoPlay = true
                isLiveExoRequested = true
                return
            }
            val ok = runCatching {
                if (player.isPlaying || player.playWhenReady) {
                    player.pause()
                    isPlaying = false
                } else {
                    if (player.playbackState == Player.STATE_ENDED || currentTimeSec >= totalDurationSec - 0.15) {
                        player.seekTo(0L)
                        currentTimeSec = 0.0
                    } else if (currentTimeSec.isFinite()) {
                        player.seekTo((currentTimeSec * 1000.0).toLong().coerceAtLeast(0L))
                    }
                    player.play()
                }
            }.isSuccess
            if (!ok) {
                exoFirstFrameRendered = false
                isLiveExoRequested = false
                playbackMode = PreviewPlaybackMode.FULL_FFMPEG
                ffmpegStreamOriginSec = currentTimeSec.coerceIn(0.0, totalDurationSec)
                isFfmpegBuffering = true
                isFfmpegPlaybackActive = true
                ffmpegStreamNonce += 1
            }
        } else {
            if (isPlaying || isFfmpegBuffering || isFfmpegPlaybackActive) {
                pausePlayback()
            } else {
                if (currentTimeSec >= totalDurationSec - 0.15) {
                    currentTimeSec = 0.0
                }
                ffmpegStreamOriginSec = currentTimeSec.coerceIn(0.0, totalDurationSec)
                exoFirstFrameRendered = false
                isFfmpegBuffering = true
                isFfmpegPlaybackActive = true
                ffmpegStreamNonce += 1
            }
        }
    }

    // Preload bundled UTF-8 Typefaces off the Main Thread
    var fontsReady by remember { mutableStateOf(SubtitleFontCache.areAllLoaded()) }
    LaunchedEffect(appContext) {
        if (!fontsReady) {
            SubtitleFontCache.preloadAll(appContext)
            fontsReady = true
        }
    }
    val previewFontFamily = remember(config.subtitleFont, fontsReady) {
        SubtitleFontCache.peekFontFamily(config.subtitleFont) ?: FontFamily.SansSerif
    }

    val safeCurrentTimeSec = if (currentTimeSec.isFinite()) currentTimeSec.coerceIn(0.0, totalDurationSec) else 0.0
    val selectedCueIndex = remember(config.subtitleCues, selectedCueId) {
        selectedCueId?.let { id -> config.subtitleCues.indexOfFirst { it.id == id } } ?: -1
    }
    val selectedCue = config.subtitleCues.getOrNull(selectedCueIndex)

    // Keep recording state clean if the cue being recorded was deleted externally
    val isRecordingLine = recordingCueId != null &&
        recordingStartSec != null &&
        config.subtitleCues.any { it.id == recordingCueId }
    val liveRecStartSec = if (isRecordingLine) {
        minOf(recordingStartSec!!, safeCurrentTimeSec).coerceIn(0.0, totalDurationSec)
    } else null
    val liveRecEndSec = if (isRecordingLine) {
        maxOf(recordingStartSec!! + 0.2, safeCurrentTimeSec).coerceAtMost(totalDurationSec)
    } else null

    val activeCueIndex = remember(config.subtitleCues, safeCurrentTimeSec) {
        SubtitleParser.findActiveCueIndex(config.subtitleCues, safeCurrentTimeSec)
    }
    val recordingCue = if (isRecordingLine) config.subtitleCues.firstOrNull { it.id == recordingCueId } else null
    val activeCue = when {
        recordingCue != null &&
            recordingCue.text.isNotBlank() &&
            liveRecStartSec != null &&
            liveRecEndSec != null &&
            safeCurrentTimeSec >= liveRecStartSec - 0.05 &&
            safeCurrentTimeSec <= liveRecEndSec + 0.05 ->
            recordingCue.copy(startSec = liveRecStartSec, endSec = liveRecEndSec)
        else -> config.subtitleCues.getOrNull(activeCueIndex)
    }
    val stageCornerRadiusPx = with(density) { 12.dp.toPx() }
    val previewMetrics = remember(
        media.width,
        media.height,
        videoAspect,
        stageSizePx,
        config.subtitleFontSize
    ) {
        SubtitleParser.computePreviewMetrics(
            videoWidth = media.width,
            videoHeight = media.height,
            stageWidthPx = if (stageSizePx.width > 0) stageSizePx.width.toFloat() else with(density) { 356.dp.toPx() },
            stageHeightPx = if (stageSizePx.height > 0) stageSizePx.height.toFloat() else with(density) { 200.dp.toPx() },
            fontSize = config.subtitleFontSize,
            videoAspectOverride = videoAspect
        )
    }

    fun finishActiveRecording() {
        val recId = recordingCueId ?: return
        val recStart = recordingStartSec ?: return
        val existing = config.subtitleCues.firstOrNull { it.id == recId }
        if (existing != null) {
            val finalStart = minOf(recStart, safeCurrentTimeSec).coerceIn(0.0, totalDurationSec)
            val finalEnd = maxOf(finalStart + 0.2, maxOf(recStart, safeCurrentTimeSec))
                .coerceAtMost(totalDurationSec)
            onUpdateCue(recId, existing.text, finalStart, finalEnd)
        }
        recordingCueId = null
        recordingStartSec = null
    }

    fun toggleStartFinishLine() {
        if (isRecordingLine) {
            finishActiveRecording()
        } else {
            val newId = onAddCueAt(safeCurrentTimeSec)
            recordingCueId = newId
            recordingStartSec = safeCurrentTimeSec
            selectedCueId = newId
        }
    }

    // If user leaves the stage or starts encoding while a line is actively recording, commit its range cleanly
    LaunchedEffect(isActiveStage) {
        if (!isActiveStage && isRecordingLine) {
            finishActiveRecording()
        }
    }

    // Auto-dim/deselect selected cue as soon as scrubbing or playback moves past that cue's boundaries
    LaunchedEffect(safeCurrentTimeSec, isScrubbing, isPlaying, selectedCueId, isRecordingLine) {
        val sel = selectedCue
        if (sel != null && !isRecordingLine && (isScrubbing || isPlaying)) {
            if (safeCurrentTimeSec < sel.startSec - 0.08 || safeCurrentTimeSec > sel.endSec + 0.08) {
                selectedCueId = null
            }
        }
    }

    fun dismissCueSelectionIfNotRecording() {
        if (selectedCueId != null && !isRecordingLine) {
            selectedCueId = null
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(selectedCueId, isRecordingLine) {
                detectTapGestures(onTap = { dismissCueSelectionIfNotRecording() })
            },
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Subtitle Source Bar (External .srt/.ass/.vtt picker + embedded tracks)
        ConfigSectionCard(
            title = strings.subSourceCardTitle,
            subtitle = if (config.subtitleCues.isNotEmpty()) {
                strings.subLoadedSummary(
                    config.subtitleSourceName.ifBlank { "subtitles.srt" },
                    config.subtitleCues.size
                )
            } else {
                strings.subEmptyHint
            },
            headerTrailing = if (isAiAutoAdded && config.subtitleCues.isNotEmpty()) {
                {
                    Surface(
                        modifier = Modifier.testTag("subtitle_ai_auto_added_badge"),
                        shape = RoundedCornerShape(999.dp),
                        color = extColors.losslessContainer,
                        border = BorderStroke(1.2.dp, extColors.lossless)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = extColors.lossless,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = strings.subAutoAddedBadge,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.1.sp
                                ),
                                color = extColors.lossless,
                                maxLines = 1
                            )
                        }
                    }
                }
            } else null
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalButton(
                    onClick = onPickSubtitleFile,
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .testTag("pick_subtitle_file_button"),
                    shape = MaterialTheme.shapes.small,
                    contentPadding = PaddingValues(horizontal = 12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FileOpen,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = strings.subPickExternalButton,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (config.subtitleCues.any { it.text.isNotBlank() }) {
                    FilledTonalButton(
                        onClick = onSaveSubtitleClick,
                        modifier = Modifier
                            .height(44.dp)
                            .testTag("subtitle_save_srt_button"),
                        shape = MaterialTheme.shapes.small,
                        contentPadding = PaddingValues(horizontal = 12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SaveAlt,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = strings.subSaveSubtitleButton,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1
                        )
                    }
                }
            }

            if (generatedSubtitles.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("generated_subtitles_list"),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = strings.subGeneratedListTitle,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    generatedSubtitles.forEach { entry ->
                        val isSelected = entry.id == activeGeneratedSubtitleId
                        val langBadge = buildString {
                            if (!entry.sourceLanguage.isNullOrBlank() && !entry.targetLanguage.isNullOrBlank()) {
                                append("${entry.sourceLanguage} → ${entry.targetLanguage}")
                            } else if (!entry.targetLanguage.isNullOrBlank()) {
                                append(entry.targetLanguage)
                            } else if (!entry.sourceLanguage.isNullOrBlank()) {
                                append(entry.sourceLanguage)
                            }
                            if (isNotEmpty()) append(" · ")
                            append("${entry.cues.size}")
                        }
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onSelectGeneratedSubtitle(entry.id) }
                                .testTag("generated_subtitle_item_${entry.id}"),
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.78f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                            border = BorderStroke(
                                width = if (isSelected) 1.5.dp else 1.dp,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else extColors.subtleBorder
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 11.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = if (entry.isDirectTranslation) Icons.Rounded.Translate else Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = entry.displayName,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                        ),
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = langBadge,
                                        style = MonoLabelStyle.copy(fontSize = 10.5.sp),
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1
                                    )
                                }
                                if (isSelected) {
                                    Icon(
                                        imageVector = Icons.Rounded.CheckCircle,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (!exportBanner.isNullOrBlank()) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("subtitle_source_export_banner"),
                    shape = MaterialTheme.shapes.small,
                    color = extColors.losslessContainer,
                    border = BorderStroke(1.dp, extColors.lossless.copy(alpha = 0.45f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = extColors.lossless,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = exportBanner,
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                            color = extColors.onLosslessContainer
                        )
                    }
                }
            }

            val embeddedTextTracks = remember(media.subtitleTracks) {
                media.subtitleTracks.filter { it.isTextBased }
            }
            if (embeddedTextTracks.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    embeddedTextTracks.take(6).forEach { track ->
                        val isLoaded = config.subtitleSourceEmbeddedIndex == track.subtitleStreamIndex
                        val trackLabel = buildString {
                            append(track.formatTag)
                            if (!track.language.isNullOrBlank()) append(" · ${track.language.uppercase()}")
                            else if (!track.title.isNullOrBlank()) append(" · ${track.title.take(12)}")
                            else append(" #${track.subtitleStreamIndex + 1}")
                        }
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onLoadEmbeddedTrack(track) },
                            shape = RoundedCornerShape(8.dp),
                            color = if (isLoaded) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(
                                width = if (isLoaded) 1.3.dp else 1.dp,
                                color = if (isLoaded) MaterialTheme.colorScheme.primary else extColors.subtleBorder
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Subtitles,
                                    contentDescription = null,
                                    tint = if (isLoaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = strings.subLoadEmbeddedButton(trackLabel),
                                    style = MonoLabelStyle.copy(
                                        fontSize = 11.sp,
                                        fontWeight = if (isLoaded) FontWeight.Bold else FontWeight.Medium
                                    ),
                                    color = if (isLoaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }

            if (isLoadingSubtitle) {
                Spacer(Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = strings.subLoadingTrack,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 2. Large Horizontal 16:9 Video Stage + Scrub Bar + Time Boxes + Infinite Ribbon + Inline Editor
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, extColors.subtleBorder),
            tonalElevation = 0.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Plain Box (zero BoxWithConstraints / SubcomposeLayout; zero Compose .clip() over TextureView)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .onSizeChanged { sz ->
                            if (sz.width > 0 && sz.height > 0 && sz != stageSizePx) {
                                stageSizePx = sz
                            }
                        }
                        .background(Color(0xFF14100C), RoundedCornerShape(12.dp))
                        .clickable {
                            dismissCueSelectionIfNotRecording()
                            togglePlayPause()
                        }
                        .testTag("subtitle_video_stage"),
                    contentAlignment = Alignment.Center
                ) {
                    if (shouldRunExoPlayer) {
                        val activePlayer = exoPlayer
                        val currentAspect = videoAspect
                        AndroidView(
                            factory = { ctx ->
                                LivePreviewVideoContainer(ctx, stageCornerRadiusPx).apply {
                                    updateAspectRatio(currentAspect)
                                    bindPlayer(activePlayer)
                                }
                            },
                            update = { container ->
                                container.updateAspectRatio(currentAspect)
                                container.bindPlayer(activePlayer)
                            },
                            onRelease = { container ->
                                container.releasePlayerSurface()
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }

                    // Keep crisp decoded bitmap visible on open, while scrubbing, and until ExoPlayer renders frame 1
                    if (!shouldRunExoPlayer || !exoFirstFrameRendered) {
                        val bmp = previewBitmap
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(RoundedCornerShape(12.dp))
                            )
                        } else if (media.hasVideo && isInitialFrameLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(10.dp)
                                    .size(16.dp),
                                strokeWidth = 2.dp,
                                color = Color(0xCCF3ECE4)
                            )
                        }
                    }

                    // Top-left engine indicator pill (Media3 Live vs Built-in FFmpeg Live Playback)
                    Surface(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp),
                        shape = RoundedCornerShape(6.dp),
                        color = Color(0xAA1A1410)
                    ) {
                        Text(
                            text = if (playbackMode == PreviewPlaybackMode.FULL_FFMPEG) strings.subPreviewFfmpegBadge else strings.subPreviewLiveBadge,
                            style = MonoLabelStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
                            color = Color(0xFFF6EFE8),
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }

                    // Live 1:1 WYSIWYG Subtitle Overlay anchored strictly inside the rendered video frame rect
                    if (activeCue != null && activeCue.text.isNotBlank()) {
                        val videoFrameW = with(density) { previewMetrics.videoDrawWidthPx.toDp() }
                        val videoFrameH = with(density) { previewMetrics.videoDrawHeightPx.toDp() }
                        val marginHDp = with(density) { previewMetrics.marginHorizontalPx.toDp() }
                        val marginBottomDp = with(density) { previewMetrics.marginBottomPx.toDp() }
                        Box(
                            modifier = Modifier
                                .size(width = videoFrameW, height = videoFrameH)
                                .align(Alignment.Center)
                                .clipToBounds(),
                            contentAlignment = Alignment.BottomCenter
                        ) {
                            LiveSubtitleOverlayText(
                                text = activeCue.text,
                                fontFamily = previewFontFamily,
                                metrics = previewMetrics,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        start = marginHDp,
                                        end = marginHDp,
                                        bottom = marginBottomDp
                                    )
                            )
                        }
                    }

                    // Subtle buffering spinner only when FFmpeg preview is preparing (tapping anywhere toggles play/pause)
                    if (isFfmpegBuffering) {
                        Surface(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .size(38.dp),
                            shape = CircleShape,
                            color = Color(0xBD2E180B)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(19.dp),
                                    strokeWidth = 2.2.dp,
                                    color = Color(0xFFFFF8F0)
                                )
                            }
                        }
                    }
                }

                // Sleek compact current-time / total-duration readout right beneath the video preview
                CompactVideoDurationStrip(
                    currentTimeSec = safeCurrentTimeSec,
                    totalDurationSec = totalDurationSec,
                    isExternalMotionActive = isScrubbing || isPlaying,
                    onJumpToTime = { target ->
                        dismissCueSelectionIfNotRecording()
                        pausePlayback()
                        seekVideoTo(target, dragging = false)
                    }
                )

                // Subtle tap-to-play/pause hint directly above the scrub bar
                Text(
                    text = strings.tapVideoToPlayPauseHint,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.5.sp,
                        letterSpacing = 0.15.sp
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("subtitle_tap_to_play_hint")
                )

                // Trim-Style 120Hz Dark-Brown Scrub Bar with Subtle Subtitle Cue Ticks
                SubtitleTimelineScrubBar(
                    currentTimeSec = safeCurrentTimeSec,
                    totalDurationSec = totalDurationSec,
                    cues = config.subtitleCues,
                    onScrubStart = {
                        pausePlayback()
                        isScrubbing = true
                    },
                    onScrubMove = { sec ->
                        seekVideoTo(sec, dragging = true)
                    },
                    onScrubEnd = { sec ->
                        isScrubbing = false
                        seekVideoTo(sec, dragging = false)
                    }
                )

                // Start Line / Finish Line toggle button directly beneath the scrub bar
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(MaterialTheme.shapes.small)
                        .clickable { toggleStartFinishLine() }
                        .testTag("add_subtitle_cue_button"),
                    shape = MaterialTheme.shapes.small,
                    color = if (isRecordingLine) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                    border = BorderStroke(
                        width = if (isRecordingLine) 1.5.dp else 1.dp,
                        color = if (isRecordingLine) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.42f)
                        }
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = if (isRecordingLine) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord,
                            contentDescription = null,
                            tint = if (isRecordingLine) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = if (isRecordingLine && liveRecStartSec != null && liveRecEndSec != null) {
                                "${strings.subFinishLineButton} · ${FfmpegMath.formatKeyframeTime(liveRecStartSec, strings)} → ${FfmpegMath.formatKeyframeTime(liveRecEndSec, strings)}"
                            } else {
                                strings.subStartLineButton
                            },
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = if (isRecordingLine) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Direct Inline Subtitle Text Editor — opens immediately beneath Start/Finish Line!
                AnimatedVisibility(
                    visible = selectedCue != null,
                    enter = fadeIn(tween(150)) + expandVertically(tween(190)),
                    exit = fadeOut(tween(120)) + shrinkVertically(tween(170))
                ) {
                    if (selectedCue != null) {
                        val editingRecordingCue = isRecordingLine && selectedCue.id == recordingCueId
                        InlineSubtitleEditorCard(
                            cue = selectedCue,
                            cueDisplayNumber = selectedCueIndex + 1,
                            isRecording = editingRecordingCue,
                            onUpdateCue = onUpdateCue,
                            onDelete = {
                                if (selectedCue.id == recordingCueId) {
                                    recordingCueId = null
                                    recordingStartSec = null
                                }
                                onDeleteCue(selectedCue.id)
                                selectedCueId = null
                            },
                            onClose = {
                                if (editingRecordingCue) {
                                    finishActiveRecording()
                                }
                                selectedCueId = null
                            }
                        )
                    }
                }

                // Infinite Right-to-Left Virtualized Horizontal Subtitle Preview Ribbon + Compact Timing Strip
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = strings.subRibbonTitle,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = strings.subRibbonHint,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Compact Start/End pills ONLY: softly dimmed until a cue is tapped in the ribbon below,
                    // brightening and becoming directly selectable/editable when active, and auto-dimming
                    // when scrolling past the cue or tapping anywhere outside.
                    val editingRecordingCue = isRecordingLine && selectedCue != null && selectedCue.id == recordingCueId
                    CompactCueStartEndBar(
                        totalDurationSec = totalDurationSec,
                        selectedCue = selectedCue,
                        activeCue = activeCue,
                        isRecordingSelectedCue = editingRecordingCue,
                        liveRecStartSec = if (editingRecordingCue) liveRecStartSec else null,
                        liveRecEndSec = if (editingRecordingCue) liveRecEndSec else null,
                        onUpdateSelectedCueTiming = { cue, newStart, newEnd ->
                            onUpdateCue(cue.id, cue.text, newStart, newEnd)
                        }
                    )

                    InfiniteHorizontalSubtitleRibbon(
                        cues = config.subtitleCues,
                        currentTimeSec = safeCurrentTimeSec,
                        totalDurationSec = totalDurationSec,
                        activeCueIndex = activeCueIndex,
                        selectedCueId = selectedCueId,
                        recordingCueId = if (isRecordingLine) recordingCueId else null,
                        recordingLiveStartSec = liveRecStartSec,
                        recordingLiveEndSec = liveRecEndSec,
                        emptyHint = strings.subRibbonEmptyCueHint,
                        emptyCueLabel = strings.subEmptyCueRibbonLabel,
                        onDragStart = {
                            pausePlayback()
                            isScrubbing = true
                        },
                        onTimeUpdate = { sec, dragging ->
                            seekVideoTo(sec, dragging = dragging)
                        },
                        onDragSettled = { finalSec ->
                            isScrubbing = false
                            seekVideoTo(finalSec, dragging = false)
                        },
                        onCueTapped = { cue ->
                            if (isRecordingLine && cue.id != recordingCueId) {
                                finishActiveRecording()
                            }
                            pausePlayback()
                            selectedCueId = cue.id
                            val span = (cue.endSec - cue.startSec).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                            val focusTime = (cue.startSec + minOf(0.25, span * 0.25))
                                .takeIf { it.isFinite() }
                                ?.coerceIn(0.0, totalDurationSec)
                                ?: 0.0
                            seekVideoTo(focusTime, dragging = false)
                        },
                        onEmptyAreaTapped = {
                            dismissCueSelectionIfNotRecording()
                        }
                    )

                    // Thin horizontal full-width "Bulk Edit" bar directly below the infinite ribbon
                    if (config.subtitleCues.isNotEmpty()) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    pausePlayback()
                                    if (isRecordingLine) finishActiveRecording()
                                    showBulkEditorDialog = true
                                }
                                .testTag("subtitle_bulk_edit_button"),
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, extColors.subtleBorder)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.EditNote,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = strings.subBulkEditButton,
                                        style = MaterialTheme.typography.labelLarge.copy(
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 12.5.sp
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                Text(
                                    text = strings.subBulkEditCountBadge(config.subtitleCues.size),
                                    style = MonoLabelStyle.copy(fontSize = 11.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showBulkEditorDialog && config.subtitleCues.isNotEmpty()) {
        BulkSubtitleTextEditorDialog(
            cues = config.subtitleCues,
            onUpdateCueTextOnly = { cueId, newText ->
                // Explicitly pass null for start & end so timestamps can NEVER be changed here
                onUpdateCue(cueId, newText, null, null)
            },
            onDismiss = { showBulkEditorDialog = false }
        )
    }
}

@Composable
private fun LiveSubtitleOverlayText(
    text: String,
    fontFamily: FontFamily,
    metrics: SubtitlePreviewMetrics,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    // Convert exact video-relative pixels into fontScale-independent Sp so Android system
    // font scaling never inflates the true burned-in video subtitle size.
    val pxToUnscaledSp = 1f / (density.density * density.fontScale).coerceAtLeast(0.5f)
    val exactFontSp = (metrics.fontPx * pxToUnscaledSp).coerceAtLeast(3.5f)
    val exactLineHeightSp = (metrics.lineHeightPx * pxToUnscaledSp).coerceAtLeast(exactFontSp * 1.12f)

    val baseStyle = MaterialTheme.typography.bodyLarge.copy(
        fontFamily = fontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = exactFontSp.sp,
        lineHeight = exactLineHeightSp.sp,
        textAlign = TextAlign.Center
    )
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        // Crisp dark outline layer scaled proportionally to the real video frame
        Text(
            text = text,
            style = baseStyle.copy(
                color = Color(0xFF120E0A),
                drawStyle = Stroke(
                    width = metrics.strokeWidthPx,
                    join = StrokeJoin.Round
                )
            ),
            textAlign = TextAlign.Center
        )
        // Bright white fill with proportional drop shadow
        Text(
            text = text,
            style = baseStyle.copy(
                color = Color.White,
                shadow = Shadow(
                    color = Color(0xC8000000),
                    offset = Offset(0f, metrics.shadowOffsetYPx),
                    blurRadius = metrics.shadowBlurPx
                )
            ),
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun SubtitleTimelineScrubBar(
    currentTimeSec: Double,
    totalDurationSec: Double,
    cues: List<SubtitleCue>,
    onScrubStart: () -> Unit,
    onScrubMove: (Double) -> Unit,
    onScrubEnd: (Double) -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val trackBg = MaterialTheme.colorScheme.surfaceVariant
    val thumbFill = MaterialTheme.colorScheme.surface
    val safeDur = if (totalDurationSec.isFinite() && totalDurationSec > 0.1) totalDurationSec else 10.0
    val safeNow = if (currentTimeSec.isFinite()) currentTimeSec.coerceIn(0.0, safeDur) else 0.0
    val latestDur by rememberUpdatedState(safeDur)
    val latestOnStart by rememberUpdatedState(onScrubStart)
    val latestOnMove by rememberUpdatedState(onScrubMove)
    val latestOnEnd by rememberUpdatedState(onScrubEnd)

    var lastDraggedSec by remember { mutableDoubleStateOf(safeNow) }

    val rawFraction = (safeNow / safeDur).toFloat()
    val fraction = if (rawFraction.isFinite()) rawFraction.coerceIn(0f, 1f) else 0f

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp)
            .pointerInput(safeDur) {
                detectTapGestures { offset ->
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val rawF = offset.x / w
                    val f = if (rawF.isFinite()) rawF.coerceIn(0f, 1f) else 0f
                    val sec = f * latestDur
                    latestOnStart()
                    latestOnEnd(sec)
                }
            }
            .pointerInput(safeDur) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val rawF = offset.x / w
                        val f = if (rawF.isFinite()) rawF.coerceIn(0f, 1f) else 0f
                        lastDraggedSec = f * latestDur
                        latestOnStart()
                        latestOnMove(lastDraggedSec)
                    },
                    onDragEnd = {
                        latestOnEnd(lastDraggedSec)
                    },
                    onDragCancel = {
                        latestOnEnd(lastDraggedSec)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val rawF = change.position.x / w
                        val f = if (rawF.isFinite()) rawF.coerceIn(0f, 1f) else 0f
                        lastDraggedSec = f * latestDur
                        latestOnMove(lastDraggedSec)
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
        ) {
            val padX = 11.dp.toPx()
            val trackW = (size.width - padX * 2f).coerceAtLeast(1f)
            val centerY = size.height / 2f
            val trackH = 6.dp.toPx()
            val radius = CornerRadius(trackH / 2f, trackH / 2f)

            // Base rail
            drawRoundRect(
                color = trackBg,
                topLeft = Offset(padX, centerY - trackH / 2f),
                size = Size(trackW, trackH),
                cornerRadius = radius
            )

            // Subtle cue tick markers along the rail (capped at 160 ticks for O(1) 120Hz paint)
            if (cues.isNotEmpty() && safeDur > 0.1) {
                val stride = (cues.size / 160).coerceAtLeast(1)
                var i = 0
                while (i < cues.size) {
                    val c = cues[i]
                    val rawStart = (c.startSec / safeDur).toFloat()
                    val rawEnd = (c.endSec / safeDur).toFloat()
                    if (rawStart.isFinite() && rawEnd.isFinite()) {
                        val fStart = rawStart.coerceIn(0f, 1f)
                        val fEnd = rawEnd.coerceIn(fStart, 1f)
                        val x0 = padX + fStart * trackW
                        val x1 = (padX + fEnd * trackW).coerceAtLeast(x0 + 2.dp.toPx())
                        drawRoundRect(
                            color = secondary.copy(alpha = 0.35f),
                            topLeft = Offset(x0, centerY - trackH / 2f),
                            size = Size((x1 - x0).coerceIn(0f, (padX + trackW - x0).coerceAtLeast(0f)), trackH),
                            cornerRadius = radius
                        )
                    }
                    i += stride
                }
            }

            // Filled elapsed rail
            val thumbX = padX + fraction * trackW
            drawRoundRect(
                color = primary,
                topLeft = Offset(padX, centerY - trackH / 2f),
                size = Size((thumbX - padX).coerceAtLeast(0f), trackH),
                cornerRadius = radius
            )

            // Crisp Cello-brown thumb ring
            val thumbR = 9.5.dp.toPx()
            drawCircle(
                color = primary,
                radius = thumbR,
                center = Offset(thumbX, centerY)
            )
            drawCircle(
                color = thumbFill,
                radius = thumbR * 0.52f,
                center = Offset(thumbX, centerY)
            )
        }
    }
}

@Composable
private fun CompactInlineTimeChip(
    shortLabel: String,
    value: String,
    onValueChange: (String) -> Unit,
    highlighted: Boolean,
    editable: Boolean,
    isRecording: Boolean = false,
    onDone: (() -> Unit)? = null,
    inputTestTag: String? = null,
    modifier: Modifier = Modifier
) {
    val extColors = LocalExtendedColors.current
    val focusRequester = remember { FocusRequester() }
    var isFocused by remember { mutableStateOf(false) }

    val chipBg = when {
        isRecording -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
        highlighted -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val chipBorder = when {
        isRecording -> MaterialTheme.colorScheme.error
        isFocused && editable -> MaterialTheme.colorScheme.primary
        highlighted -> MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
        else -> extColors.subtleBorder
    }
    val labelTint = when {
        isRecording -> MaterialTheme.colorScheme.error
        highlighted -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = modifier
            .height(28.dp)
            .alpha(if (highlighted) 1f else 0.42f)
            .clip(RoundedCornerShape(7.dp))
            .clickable(enabled = editable) {
                runCatching { focusRequester.requestFocus() }
            },
        shape = RoundedCornerShape(7.dp),
        color = chipBg,
        border = BorderStroke(
            width = if (highlighted || (isFocused && editable)) 1.25.dp else 0.9.dp,
            color = chipBorder
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = shortLabel,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 9.5.sp,
                    fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Medium
                ),
                color = labelTint,
                maxLines = 1
            )
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                readOnly = !editable,
                enabled = editable,
                singleLine = true,
                textStyle = MonoLabelStyle.copy(
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Medium,
                    color = if (highlighted) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = { onDone?.invoke() }
                ),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester)
                    .onFocusChanged { isFocused = it.isFocused }
                    .let { base -> if (inputTestTag != null) base.testTag(inputTestTag) else base }
            )
        }
    }
}

@Composable
private fun CompactVideoDurationStrip(
    currentTimeSec: Double,
    totalDurationSec: Double,
    isExternalMotionActive: Boolean,
    onJumpToTime: (Double) -> Unit
) {
    val strings = LocalAppStrings.current
    val formattedNow = FfmpegMath.formatKeyframeTime(currentTimeSec, strings)
    val formattedTotal = FfmpegMath.formatKeyframeTime(totalDurationSec, strings)
    var editingNowText by remember { mutableStateOf<String?>(null) }
    val focusRequesterNow = remember { FocusRequester() }
    var nowFocused by remember { mutableStateOf(false) }

    LaunchedEffect(isExternalMotionActive) {
        if (isExternalMotionActive && editingNowText != null) {
            editingNowText = null
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .testTag("subtitle_video_duration_strip"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { runCatching { focusRequesterNow.requestFocus() } }
                .padding(horizontal = 4.dp, vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            BasicTextField(
                value = editingNowText ?: formattedNow,
                onValueChange = { raw ->
                    editingNowText = raw
                    val parsed = FfmpegMath.parseTimestampToSeconds(raw)
                    if (parsed != null && parsed.isFinite() && parsed in 0.0..totalDurationSec) {
                        onJumpToTime(parsed)
                    }
                },
                singleLine = true,
                textStyle = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = SpaceGroteskFontFamily,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.35.sp,
                    color = if (nowFocused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = {
                        editingNowText?.let { raw ->
                            FfmpegMath.parseTimestampToSeconds(raw)?.takeIf { it.isFinite() }?.let { onJumpToTime(it) }
                        }
                        editingNowText = null
                    }
                ),
                modifier = Modifier
                    .width(66.dp)
                    .focusRequester(focusRequesterNow)
                    .onFocusChanged { nowFocused = it.isFocused }
                    .testTag("subtitle_current_time_input")
            )
        }
        Text(
            text = formattedTotal,
            style = MaterialTheme.typography.labelMedium.copy(
                fontFamily = SpaceGroteskFontFamily,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.35.sp
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
    }
}

@Composable
private fun CompactCueStartEndBar(
    totalDurationSec: Double,
    selectedCue: SubtitleCue?,
    activeCue: SubtitleCue?,
    isRecordingSelectedCue: Boolean,
    liveRecStartSec: Double?,
    liveRecEndSec: Double?,
    onUpdateSelectedCueTiming: (cue: SubtitleCue, newStartSec: Double?, newEndSec: Double?) -> Unit
) {
    val strings = LocalAppStrings.current
    val isCueSelected = selectedCue != null
    val displayedCue = selectedCue ?: activeCue

    var startEditText by remember(selectedCue?.id) {
        mutableStateOf(selectedCue?.let { FfmpegMath.formatKeyframeTime(it.startSec, strings) } ?: "")
    }
    var endEditText by remember(selectedCue?.id) {
        mutableStateOf(selectedCue?.let { FfmpegMath.formatKeyframeTime(it.endSec, strings) } ?: "")
    }

    LaunchedEffect(selectedCue?.id, selectedCue?.startSec, selectedCue?.endSec, isRecordingSelectedCue) {
        if (selectedCue != null && !isRecordingSelectedCue) {
            val parsedStart = FfmpegMath.parseTimestampToSeconds(startEditText)
            if (parsedStart == null || abs(parsedStart - selectedCue.startSec) > 0.005) {
                startEditText = FfmpegMath.formatKeyframeTime(selectedCue.startSec, strings)
            }
            val parsedEnd = FfmpegMath.parseTimestampToSeconds(endEditText)
            if (parsedEnd == null || abs(parsedEnd - selectedCue.endSec) > 0.005) {
                endEditText = FfmpegMath.formatKeyframeTime(selectedCue.endSec, strings)
            }
        }
    }

    val startValueText = when {
        selectedCue != null && isRecordingSelectedCue && liveRecStartSec != null ->
            FfmpegMath.formatKeyframeTime(liveRecStartSec, strings)
        selectedCue != null -> startEditText
        displayedCue != null -> FfmpegMath.formatKeyframeTime(displayedCue.startSec, strings)
        else -> "--:--"
    }
    val endValueText = when {
        selectedCue != null && isRecordingSelectedCue && liveRecEndSec != null ->
            FfmpegMath.formatKeyframeTime(liveRecEndSec, strings)
        selectedCue != null -> endEditText
        displayedCue != null -> FfmpegMath.formatKeyframeTime(displayedCue.endSec, strings)
        else -> "--:--"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(Unit) {
                detectTapGestures { /* Keep cue selection active when tapping inside Start/End bar */ }
            }
            .testTag("subtitle_compact_timing_bar"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Compact Start pill: softly dimmed when idle, prominent & editable when a ribbon cue is tapped
        CompactInlineTimeChip(
            shortLabel = strings.subCompactStartShort,
            value = startValueText,
            onValueChange = { raw ->
                val cue = selectedCue ?: return@CompactInlineTimeChip
                if (isRecordingSelectedCue) return@CompactInlineTimeChip
                startEditText = raw
                val parsed = FfmpegMath.parseTimestampToSeconds(raw)
                if (parsed != null && parsed.isFinite() && parsed >= 0.0 && parsed < totalDurationSec) {
                    onUpdateSelectedCueTiming(cue, parsed, null)
                }
            },
            highlighted = isCueSelected,
            editable = isCueSelected && !isRecordingSelectedCue,
            isRecording = isRecordingSelectedCue,
            inputTestTag = "subtitle_compact_start_input",
            modifier = Modifier.weight(1f)
        )

        // Compact End pill: softly dimmed when idle, prominent & editable when a ribbon cue is tapped
        CompactInlineTimeChip(
            shortLabel = strings.subCompactEndShort,
            value = endValueText,
            onValueChange = { raw ->
                val cue = selectedCue ?: return@CompactInlineTimeChip
                if (isRecordingSelectedCue) return@CompactInlineTimeChip
                endEditText = raw
                val parsed = FfmpegMath.parseTimestampToSeconds(raw)
                if (parsed != null && parsed.isFinite() && parsed > cue.startSec + 0.09) {
                    onUpdateSelectedCueTiming(cue, null, parsed)
                }
            },
            highlighted = isCueSelected,
            editable = isCueSelected && !isRecordingSelectedCue,
            isRecording = isRecordingSelectedCue,
            inputTestTag = "subtitle_compact_end_input",
            modifier = Modifier.weight(1f)
        )
    }
}

/**
 * Zero-allocation timestamp writer for [InfiniteHorizontalSubtitleRibbon]'s 120Hz top ruler:
 * writes `"0:00"`, `"0:05"`, `"1:05"`, or `"1:01:01"` directly into a caller-owned [CharArray].
 */
internal fun writeRibbonRulerSecond(totalSec: Int, buf: CharArray): Int {
    val s = totalSec.coerceAtLeast(0)
    val hours = s / 3600
    val mins = (s % 3600) / 60
    val secs = s % 60
    var pos = 0
    if (hours > 0) {
        pos = writePositiveIntChars(hours, buf, pos)
        buf[pos++] = ':'
        buf[pos++] = ('0'.code + (mins / 10)).toChar()
        buf[pos++] = ('0'.code + (mins % 10)).toChar()
        buf[pos++] = ':'
        buf[pos++] = ('0'.code + (secs / 10)).toChar()
        buf[pos++] = ('0'.code + (secs % 10)).toChar()
    } else {
        pos = writePositiveIntChars(mins, buf, pos)
        buf[pos++] = ':'
        buf[pos++] = ('0'.code + (secs / 10)).toChar()
        buf[pos++] = ('0'.code + (secs % 10)).toChar()
    }
    return pos
}

private fun writePositiveIntChars(value: Int, buf: CharArray, startPos: Int): Int {
    if (value == 0) {
        buf[startPos] = '0'
        return startPos + 1
    }
    var v = value
    var len = 0
    var tmp = v
    while (tmp > 0) {
        len++
        tmp /= 10
    }
    var idx = startPos + len - 1
    while (v > 0) {
        buf[idx--] = ('0'.code + (v % 10)).toChar()
        v /= 10
    }
    return startPos + len
}

internal fun formatRibbonRulerSecond(totalSec: Int): String {
    val buf = CharArray(16)
    val len = writeRibbonRulerSecond(totalSec, buf)
    return String(buf, 0, len)
}

/**
 * 120Hz Virtualized Infinite Right-to-Left Horizontal Subtitle Ribbon:
 * - Dragging right-to-left glides subtitles continuously to the left past a fixed center playhead.
 * - Full momentum fling decay via [Animatable.animateDecay].
 * - Plain [Box] + [Modifier.onSizeChanged] (zero `BoxWithConstraints` / `SubcomposeLayout` nesting).
 * - Only composes visible viewport cues via O(log N) [SubtitleParser.findVisibleCueRange].
 */
@Composable
private fun InfiniteHorizontalSubtitleRibbon(
    cues: List<SubtitleCue>,
    currentTimeSec: Double,
    totalDurationSec: Double,
    activeCueIndex: Int,
    selectedCueId: Long?,
    recordingCueId: Long?,
    recordingLiveStartSec: Double?,
    recordingLiveEndSec: Double?,
    emptyHint: String,
    emptyCueLabel: String,
    onDragStart: () -> Unit,
    onTimeUpdate: (Double, Boolean) -> Unit,
    onDragSettled: (Double) -> Unit,
    onCueTapped: (SubtitleCue) -> Unit,
    onEmptyAreaTapped: () -> Unit = {}
) {
    val extColors = LocalExtendedColors.current
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val rulerMajorTextColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.88f).toArgb()
    val rulerMinorTextColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.60f).toArgb()
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val pxPerSec = with(density) { 112.dp.toPx() }.coerceAtLeast(1f)
    val fallbackViewportWidthPx = with(density) { 340.dp.toPx() }
    val rulerLabelTextSizePx = with(density) { 9.5.sp.toPx() }
    val rulerLabelBuf = remember { CharArray(16) }
    val rulerLabelPaint = remember(rulerLabelTextSizePx) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
            textSize = rulerLabelTextSizePx
            typeface = Typeface.MONOSPACE
        }
    }
    var measuredWidthPx by remember { mutableIntStateOf(0) }

    val safeDur = if (totalDurationSec.isFinite() && totalDurationSec > 0.1) totalDurationSec else 10.0
    val safeNow = if (currentTimeSec.isFinite()) currentTimeSec.coerceIn(0.0, safeDur) else 0.0

    val latestTime by rememberUpdatedState(safeNow)
    val latestDur by rememberUpdatedState(safeDur)
    val latestOnDragStart by rememberUpdatedState(onDragStart)
    val latestOnTimeUpdate by rememberUpdatedState(onTimeUpdate)
    val latestOnDragSettled by rememberUpdatedState(onDragSettled)
    val latestOnEmptyAreaTapped by rememberUpdatedState(onEmptyAreaTapped)

    var flingJob by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(Unit) {
        onDispose { flingJob?.cancel() }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(132.dp)
            .testTag("infinite_subtitle_ribbon"),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.background,
        border = BorderStroke(1.dp, extColors.subtleBorder)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
                .onSizeChanged { sz ->
                    if (sz.width > 0 && sz.width != measuredWidthPx) {
                        measuredWidthPx = sz.width
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(onTap = { latestOnEmptyAreaTapped() })
                }
                .pointerInput(safeDur, pxPerSec) {
                    val velocityTracker = VelocityTracker()
                    var dragTimeSec = 0.0
                    detectHorizontalDragGestures(
                        onDragStart = {
                            flingJob?.cancel()
                            flingJob = null
                            velocityTracker.resetTracking()
                            dragTimeSec = latestTime
                            latestOnDragStart()
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            velocityTracker.addPosition(change.uptimeMillis, change.position)
                            // Right-to-left drag (dragAmount < 0) moves time forward so subtitles glide left endlessly
                            val deltaSec = if (dragAmount.isFinite()) (-dragAmount / pxPerSec).toDouble() else 0.0
                            dragTimeSec = (dragTimeSec + deltaSec).coerceIn(0.0, latestDur)
                            latestOnTimeUpdate(dragTimeSec, true)
                        },
                        onDragEnd = {
                            val rawVx = velocityTracker.calculateVelocity().x
                            val vx = if (rawVx.isFinite()) rawVx else 0f
                            val velSecPerSec = (-vx / pxPerSec).coerceIn(-60f, 60f)
                            if (abs(velSecPerSec) > 0.35f) {
                                flingJob?.cancel()
                                val startVal = dragTimeSec.toFloat().coerceAtLeast(0f)
                                val maxVal = latestDur.toFloat().coerceAtLeast(0.1f)
                                flingJob = scope.launch {
                                    val anim = Animatable(startVal.coerceIn(0f, maxVal))
                                    anim.updateBounds(lowerBound = 0f, upperBound = maxVal)
                                    try {
                                        anim.animateDecay(
                                            initialVelocity = velSecPerSec,
                                            animationSpec = exponentialDecay(frictionMultiplier = 1.65f)
                                        ) {
                                            latestOnTimeUpdate(value.toDouble(), true)
                                        }
                                    } finally {
                                        latestOnDragSettled(anim.value.toDouble())
                                    }
                                }
                            } else {
                                latestOnDragSettled(dragTimeSec)
                            }
                        },
                        onDragCancel = {
                            latestOnDragSettled(dragTimeSec)
                        }
                    )
                }
        ) {
            val viewportW = (if (measuredWidthPx > 0) measuredWidthPx.toFloat() else fallbackViewportWidthPx).coerceAtLeast(1f)
            val halfW = viewportW / 2f
            val halfWindowSec = (halfW / pxPerSec) + 2.5
            val windowStart = (safeNow - halfWindowSec).coerceAtLeast(0.0)
            val windowEnd = safeNow + halfWindowSec

            // Top infinite scrolling time-tick + second-timestamp ruler drawn directly on Canvas
            // (0 recompositions, 0 per-frame String/Paint allocations at 120Hz).
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(26.dp)
                    .align(Alignment.TopStart)
                    .testTag("subtitle_ribbon_ruler")
            ) {
                val canvasHalfW = size.width / 2f
                val canvasHalfSec = (canvasHalfW / pxPerSec) + 2.0
                val firstSec = floor((safeNow - canvasHalfSec).coerceAtLeast(0.0)).toInt().coerceAtLeast(0)
                val lastSec = ceil(safeNow + canvasHalfSec).toInt().coerceAtMost(ceil(safeDur).toInt() + 2)
                val majorTickH = 6.dp.toPx()
                val minorTickH = 4.dp.toPx()
                val majorStroke = 1.5.dp.toPx()
                val minorStroke = 1.dp.toPx()
                val labelBaselineY = size.height - 5.dp.toPx()
                val edgePadPx = 36.dp.toPx()
                val nativeCanvas = drawContext.canvas.nativeCanvas
                for (sec in firstSec..lastSec) {
                    val x = canvasHalfW + ((sec - safeNow) * pxPerSec).toFloat()
                    if (!x.isFinite() || x < -edgePadPx || x > size.width + edgePadPx) continue
                    val isMajor = sec % 5 == 0
                    val tickH = if (isMajor) majorTickH else minorTickH
                    drawLine(
                        color = if (isMajor) secondary.copy(alpha = 0.58f) else secondary.copy(alpha = 0.28f),
                        start = Offset(x, 0f),
                        end = Offset(x, tickH),
                        strokeWidth = if (isMajor) majorStroke else minorStroke
                    )
                    rulerLabelPaint.color = if (isMajor) rulerMajorTextColor else rulerMinorTextColor
                    rulerLabelPaint.isFakeBoldText = isMajor
                    val charLen = writeRibbonRulerSecond(sec, rulerLabelBuf)
                    nativeCanvas.drawText(rulerLabelBuf, 0, charLen, x, labelBaselineY, rulerLabelPaint)
                }
                // Baseline divider under timestamps
                drawLine(
                    color = secondary.copy(alpha = 0.16f),
                    start = Offset(0f, size.height - 1f),
                    end = Offset(size.width, size.height - 1f),
                    strokeWidth = 1f
                )
            }

            // Virtualized visible subtitle cue pills positioned with graphicsLayer { translationX }
            val visibleRange = SubtitleParser.findVisibleCueRange(cues, windowStart, windowEnd)
            if (cues.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = 26.dp, start = 16.dp, end = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = emptyHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 2
                    )
                }
            } else {
                val minVisualPx = with(density) { 44.dp.toPx() }
                val gapSeamPx = with(density) { 2.5.dp.toPx() }
                for (idx in visibleRange) {
                    val cue = cues[idx]
                    val isBeingRecorded = recordingCueId != null && cue.id == recordingCueId
                    val cueStart = if (isBeingRecorded && recordingLiveStartSec != null) recordingLiveStartSec else cue.startSec
                    val cueEnd = if (isBeingRecorded && recordingLiveEndSec != null) recordingLiveEndSec else cue.endSec
                    val rawLeftPx = halfW + ((cueStart - safeNow) * pxPerSec).toFloat()
                    val rawRightPx = halfW + ((cueEnd - safeNow) * pxPerSec).toFloat()
                    if (!rawLeftPx.isFinite() || !rawRightPx.isFinite()) continue

                    // Preserve exact timeline cueEnd on the right edge (even for 10s+ cues!):
                    // Clamp ONLY to the visible viewport [0f, viewportW] so Jetpack Compose Box's
                    // maxWidth constraint NEVER silently truncates a cue pill wider than the screen!
                    val nextCueStart = cues.getOrNull(idx + 1)?.startSec
                    val maxRightPx = if (nextCueStart != null && nextCueStart > cueStart) {
                        halfW + ((nextCueStart - safeNow) * pxPerSec).toFloat() - gapSeamPx
                    } else {
                        Float.POSITIVE_INFINITY
                    }
                    val effectiveRightPx = maxOf(
                        rawLeftPx + minVisualPx,
                        rawRightPx
                    ).coerceAtMost(maxRightPx).coerceAtLeast(rawLeftPx + 18f)

                    val visLeftPx = rawLeftPx.coerceIn(0f, viewportW)
                    val visRightPx = effectiveRightPx.coerceIn(visLeftPx, viewportW)
                    val visWidthPx = visRightPx - visLeftPx
                    if (visWidthPx < 2f) continue

                    val visWidthDp = with(density) { visWidthPx.toDp() }
                    val pillShape = RoundedCornerShape(
                        topStart = if (rawLeftPx >= 0f) 11.dp else 0.dp,
                        bottomStart = if (rawLeftPx >= 0f) 11.dp else 0.dp,
                        topEnd = if (effectiveRightPx <= viewportW) 11.dp else 0.dp,
                        bottomEnd = if (effectiveRightPx <= viewportW) 11.dp else 0.dp
                    )
                    val isSelected = cue.id == selectedCueId
                    val isActive = idx == activeCueIndex || isBeingRecorded
                    val displayText = cue.text.replace('\n', ' ').trim()

                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(bottom = 12.dp)
                            .graphicsLayer { translationX = visLeftPx }
                            .width(visWidthDp)
                            .height(86.dp)
                            .clip(pillShape)
                            .clickable { onCueTapped(cue) }
                            .testTag("subtitle_ribbon_cue_${cue.id}"),
                        shape = pillShape,
                        color = when {
                            isBeingRecorded -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
                            isSelected -> MaterialTheme.colorScheme.primaryContainer
                            isActive -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.85f)
                            else -> MaterialTheme.colorScheme.surface
                        },
                        border = BorderStroke(
                            width = if (isBeingRecorded || isSelected) 2.dp else if (isActive) 1.3.dp else 1.dp,
                            color = when {
                                isBeingRecorded -> MaterialTheme.colorScheme.error
                                isSelected -> primary
                                isActive -> primary.copy(alpha = 0.55f)
                                else -> extColors.subtleBorder
                            }
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = "${FfmpegMath.formatKeyframeTime(cueStart)} – ${FfmpegMath.formatKeyframeTime(cueEnd)}",
                                style = MonoLabelStyle.copy(fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold),
                                color = when {
                                    isBeingRecorded -> MaterialTheme.colorScheme.error
                                    isSelected || isActive -> primary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                text = displayText.ifEmpty { emptyCueLabel },
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontSize = 12.5.sp,
                                    lineHeight = 15.5.sp,
                                    fontWeight = if (isSelected || isActive) FontWeight.SemiBold else FontWeight.Medium
                                ),
                                color = if (displayText.isEmpty()) {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Fixed Center Playhead Needle (stays locked at 50% X while subtitles glide past right-to-left)
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = size.width / 2f
                drawLine(
                    color = primary,
                    start = Offset(cx, 0f),
                    end = Offset(cx, size.height),
                    strokeWidth = 2.dp.toPx()
                )
                val triW = 6.dp.toPx()
                val triH = 7.dp.toPx()
                val path = Path().apply {
                    moveTo(cx - triW, 0f)
                    lineTo(cx + triW, 0f)
                    lineTo(cx, triH)
                    close()
                }
                drawPath(path = path, color = primary)
            }
        }
    }
}

@Composable
private fun InlineSubtitleEditorCard(
    cue: SubtitleCue,
    cueDisplayNumber: Int,
    isRecording: Boolean = false,
    onUpdateCue: (cueId: Long, newText: String, newStartSec: Double?, newEndSec: Double?) -> Unit,
    onDelete: () -> Unit,
    onClose: () -> Unit
) {
    val strings = LocalAppStrings.current

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(Unit) {
                detectTapGestures { /* Keep cue selection active when tapping inside inline editor */ }
            }
            .testTag("subtitle_inline_editor"),
        shape = RoundedCornerShape(12.dp),
        color = if (isRecording) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.28f)
        } else {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f)
        },
        border = BorderStroke(
            width = 1.2.dp,
            color = if (isRecording) {
                MaterialTheme.colorScheme.error.copy(alpha = 0.50f)
            } else {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.36f)
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.subInlineEditorTitle(cueDisplayNumber),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = if (isRecording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                    if (isRecording) {
                        Text(
                            text = strings.subRecordingLineHint,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = strings.subInlineEditorDelete,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    TextButton(
                        onClick = onClose,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = strings.subInlineEditorDone,
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            OutlinedTextField(
                value = cue.text,
                onValueChange = { next ->
                    onUpdateCue(cue.id, next, null, null)
                },
                label = { Text(strings.subInlineEditorTextLabel) },
                placeholder = { Text(strings.subInlineEditorTextPlaceholder) },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("subtitle_inline_text_input")
            )
        }
    }
}

/**
 * Full-height chronological bulk text editor dialog:
 * Lists every subtitle line top-to-bottom so the user can edit all texts rapidly in one place,
 * while start/end timestamps remain strictly read-only & locked.
 */
@Composable
private fun BulkSubtitleTextEditorDialog(
    cues: List<SubtitleCue>,
    onUpdateCueTextOnly: (cueId: Long, newText: String) -> Unit,
    onDismiss: () -> Unit
) {
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.86f)
                .testTag("subtitle_bulk_editor_dialog"),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, extColors.subtleBorder),
            tonalElevation = 3.dp
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = strings.subBulkEditTitle,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(11.dp)
                            )
                            Text(
                                text = strings.subBulkEditSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = strings.actionClose,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider(color = extColors.subtleBorder)

                // Chronological scrollable list of all cues (text editable, timestamps strictly locked)
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .testTag("subtitle_bulk_editor_list"),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    itemsIndexed(cues, key = { _, cue -> cue.id }) { idx, cue ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.background,
                            border = BorderStroke(1.dp, extColors.subtleBorder.copy(alpha = 0.85f))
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
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "#${idx + 1}",
                                        style = MonoLabelStyle.copy(
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 11.sp
                                        ),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Lock,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                            modifier = Modifier.size(10.dp)
                                        )
                                        Text(
                                            text = "${FfmpegMath.formatKeyframeTime(cue.startSec, strings)} → ${FfmpegMath.formatKeyframeTime(cue.endSec, strings)}",
                                            style = MonoLabelStyle.copy(fontSize = 10.5.sp),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                OutlinedTextField(
                                    value = cue.text,
                                    onValueChange = { updated ->
                                        onUpdateCueTextOnly(cue.id, updated)
                                    },
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                                        fontSize = 13.5.sp,
                                        lineHeight = 18.sp
                                    ),
                                    minLines = 1,
                                    maxLines = 4,
                                    shape = RoundedCornerShape(9.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("subtitle_bulk_item_input_${cue.id}")
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = extColors.subtleBorder)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    Button(
                        onClick = onDismiss,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.testTag("subtitle_bulk_editor_done_button")
                    ) {
                        Text(
                            text = strings.subInlineEditorDone,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SubtitleEmbedModeCard(
    selectedMode: SubtitleEmbedMode,
    softsubContainer: SubtitleSoftsubContainer,
    capabilities: EncoderCapabilities,
    onSelectEmbedMode: (SubtitleEmbedMode) -> Unit,
    onSelectSoftsubContainer: (SubtitleSoftsubContainer) -> Unit
) {
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current

    ConfigSectionCard(
        title = strings.subEmbedModeTitle
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Max),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    Triple(SubtitleEmbedMode.SOFTSUB, strings.subSoftsubTitle, strings.subSoftsubSub),
                    Triple(SubtitleEmbedMode.HARDSUB, strings.subHardsubTitle, strings.subHardsubSub)
                ).forEach { (mode, title, sub) ->
                    val selected = selectedMode == mode
                    val isHardsub = mode == SubtitleEmbedMode.HARDSUB
                    val cardBg = when {
                        isHardsub && selected -> Color(0xFF471F0D)
                        isHardsub -> Color(0xFFECE0D2)
                        selected -> MaterialTheme.colorScheme.primaryContainer
                        else -> MaterialTheme.colorScheme.surfaceContainer
                    }
                    val cardBorderColor = when {
                        isHardsub && selected -> Color(0xFF2F1206)
                        isHardsub -> Color(0xFF8C6245).copy(alpha = 0.55f)
                        selected -> MaterialTheme.colorScheme.primary
                        else -> extColors.subtleBorder
                    }
                    val titleColor = when {
                        isHardsub && selected -> Color(0xFFFFF8F0)
                        isHardsub -> Color(0xFF3E1C0B)
                        selected -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                    val subColor = when {
                        isHardsub && selected -> Color(0xFFEBD9C8)
                        isHardsub -> Color(0xFF5D3A24)
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(MaterialTheme.shapes.small)
                            .clickable { onSelectEmbedMode(mode) }
                            .testTag("subtitle_embed_mode_${mode.name.lowercase()}"),
                        shape = MaterialTheme.shapes.small,
                        color = cardBg,
                        border = BorderStroke(
                            width = if (selected) 1.7.dp else 1.dp,
                            color = cardBorderColor
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = titleColor,
                                    modifier = Modifier.weight(1f)
                                )
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Rounded.CheckCircle,
                                        contentDescription = null,
                                        tint = titleColor,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                            Text(
                                text = sub,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 14.5.sp),
                                color = subColor
                            )
                        }
                    }
                }
            }

            if (selectedMode == SubtitleEmbedMode.SOFTSUB) {
                Text(
                    text = strings.subSoftsubContainerLabel,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SubtitleSoftsubContainer.entries.forEach { container ->
                        val selected = softsubContainer == container
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onSelectSoftsubContainer(container) },
                            shape = RoundedCornerShape(8.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) MaterialTheme.colorScheme.primary else extColors.subtleBorder
                            )
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 9.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = container.label,
                                    style = MonoLabelStyle.copy(
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                    ),
                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }

            if (selectedMode == SubtitleEmbedMode.HARDSUB && capabilities.probed && !capabilities.libassSupportsHardsub) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f))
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
                        text = strings.subHardsubUnavailableNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@Composable
fun SubtitleFontAndSizeSection(
    selectedFont: SubtitleFontOption,
    selectedSize: SubtitleFontSizeOption,
    onSelectFont: (SubtitleFontOption) -> Unit,
    onSelectSize: (SubtitleFontSizeOption) -> Unit
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val strings = LocalAppStrings.current
    val extColors = LocalExtendedColors.current

    var fontsReady by remember { mutableStateOf(SubtitleFontCache.areAllLoaded()) }
    var showMoreFonts by remember { mutableStateOf(!selectedFont.isPrimary) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (showMoreFonts) 180f else 0f,
        animationSpec = tween(durationMillis = 200),
        label = "subtitle_font_chevron_rotation"
    )
    LaunchedEffect(appContext) {
        if (!fontsReady) {
            SubtitleFontCache.preloadAll(appContext)
            fontsReady = true
        }
    }

    ConfigSectionCard(
        title = strings.subFontSectionTitle,
        subtitle = strings.subFontSectionSub
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // Primary 3-font row (preserves the original 3-card editorial aesthetic)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SubtitleFontOption.primaryOptions.forEach { fontOpt ->
                    SubtitleFontOptionCard(
                        fontOpt = fontOpt,
                        selected = selectedFont == fontOpt,
                        fontsReady = fontsReady,
                        strings = strings,
                        extColors = extColors,
                        onSelect = { onSelectFont(fontOpt) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Expandable additional subtitle fonts (2 balanced 3-column rows)
            AnimatedVisibility(
                visible = showMoreFonts,
                enter = expandVertically(animationSpec = tween(220)) + fadeIn(animationSpec = tween(180)),
                exit = shrinkVertically(animationSpec = tween(200)) + fadeOut(animationSpec = tween(140))
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SubtitleFontOption.extraOptions.chunked(3).forEach { rowFonts ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            rowFonts.forEach { fontOpt ->
                                SubtitleFontOptionCard(
                                    fontOpt = fontOpt,
                                    selected = selectedFont == fontOpt,
                                    fontsReady = fontsReady,
                                    strings = strings,
                                    extColors = extColors,
                                    onSelect = { onSelectFont(fontOpt) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }

            // Sleek compact downward chevron toggle bar (highlights active extra font when collapsed)
            val extraSelectedWhileCollapsed = !showMoreFonts && !selectedFont.isPrimary
            val activeExtraFamily = remember(selectedFont, fontsReady) {
                SubtitleFontCache.peekFontFamily(selectedFont) ?: FontFamily.SansSerif
            }
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showMoreFonts = !showMoreFonts }
                        .testTag("subtitle_font_more_toggle"),
                    shape = RoundedCornerShape(8.dp),
                    color = if (extraSelectedWhileCollapsed) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    },
                    border = BorderStroke(
                        width = if (extraSelectedWhileCollapsed) 1.3.dp else 1.dp,
                        color = if (extraSelectedWhileCollapsed) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            extColors.subtleBorder
                        }
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            text = when {
                                showMoreFonts -> strings.subFontLessToggle
                                extraSelectedWhileCollapsed -> selectedFont.displayName
                                else -> strings.subFontMoreToggle
                            },
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = if (extraSelectedWhileCollapsed) activeExtraFamily else MaterialTheme.typography.labelSmall.fontFamily,
                                fontWeight = if (extraSelectedWhileCollapsed) FontWeight.Bold else FontWeight.Medium,
                                fontSize = 11.sp
                            ),
                            color = if (extraSelectedWhileCollapsed) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1
                        )
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = if (showMoreFonts) strings.subFontLessToggle else strings.subFontMoreToggle,
                            tint = if (extraSelectedWhileCollapsed) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier
                                .size(16.dp)
                                .graphicsLayer { rotationZ = chevronRotation }
                        )
                    }
                }
            }

            Text(
                text = strings.subFontSizeLabel,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SubtitleFontSizeOption.entries.forEach { sizeOpt ->
                    val selected = selectedSize == sizeOpt
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onSelectSize(sizeOpt) }
                            .testTag("subtitle_size_${sizeOpt.name.lowercase()}"),
                        shape = RoundedCornerShape(8.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(
                            width = if (selected) 1.5.dp else 1.dp,
                            color = if (selected) MaterialTheme.colorScheme.primary else extColors.subtleBorder
                        )
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = sizeOpt.localizedLabel(strings) + if (sizeOpt.isRecommended) " ★" else "",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontSize = 11.5.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                ),
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubtitleFontOptionCard(
    fontOpt: SubtitleFontOption,
    selected: Boolean,
    fontsReady: Boolean,
    strings: AppStrings,
    extColors: ExtendedColors,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier
) {
    val family = remember(fontOpt, fontsReady) {
        SubtitleFontCache.peekFontFamily(fontOpt) ?: FontFamily.SansSerif
    }
    Surface(
        modifier = modifier
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onSelect)
            .testTag("subtitle_font_${fontOpt.name.lowercase()}"),
        shape = MaterialTheme.shapes.small,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            width = if (selected) 1.6.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else extColors.subtleBorder
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = fontOpt.displayName,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontFamily = family,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.5.sp
                ),
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = fontOpt.previewSample,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = family,
                    fontSize = 11.5.sp
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = fontOpt.localizedTag(strings),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp),
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
