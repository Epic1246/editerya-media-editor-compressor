package com.editerya.data

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.FilteringMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.editerya.domain.Media3CompatibilityAdvisor
import com.editerya.domain.Media3CompatibilityReport
import com.editerya.domain.Media3IssueKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.roundToLong

/**
 * Silent 3-tier preview playback strategy shared by Trim and Subtitle Studio:
 * - [DIRECT_MEDIA3]: Native Media3/ExoPlayer hardware video + audio playback.
 * - [AUDIO_ONLY_FFMPEG]: Original video track stays on fast hardware Media3/ExoPlayer while only
 *   the incompatible audio track (e.g. DTS, AC-3, E-AC-3, TrueHD) is silently transcoded to AAC
 *   in the background (~25–70 ms per chunk) and merged via [MergingMediaSource].
 * - [FULL_FFMPEG]: Video or container itself is unsupported (or hardware preview failed at runtime),
 *   so both video and audio play via built-in ultrafast FFmpeg segments with zero user prompts.
 */
enum class PreviewPlaybackMode {
    DIRECT_MEDIA3,
    AUDIO_ONLY_FFMPEG,
    FULL_FFMPEG
}

/**
 * Pure-JVM testable math & FFmpeg argument builders for instant in-app preview playback
 * (Trim 2-second Start/End audio-video snippets & Subtitle Studio automatic FFmpeg fallback).
 */
object FfmpegPreviewMath {

    const val PREVIEW_DIR_PREFIX = "fflab_preview_"
    const val TRIM_SNIPPET_DURATION_SEC = 2.0
    const val SUBTITLE_FIRST_CHUNK_SEC = 4.5
    const val SUBTITLE_FOLLOWUP_CHUNK_SEC = 10.0
    const val SUBTITLE_AUDIO_ONLY_FIRST_CHUNK_SEC = 12.0
    const val SUBTITLE_AUDIO_ONLY_FOLLOWUP_CHUNK_SEC = 45.0

    /**
     * Classifies the fastest compatible preview engine from the probed [Media3CompatibilityReport].
     * Keeps hardware Media3 video active whenever ONLY audio is incompatible; routes to full FFmpeg
     * only when video or container extraction itself is incompatible.
     */
    fun resolvePreviewPlaybackMode(
        hasVideo: Boolean,
        hasAudio: Boolean,
        extension: String,
        report: Media3CompatibilityReport
    ): PreviewPlaybackMode {
        if (!hasVideo) return PreviewPlaybackMode.FULL_FFMPEG
        val ext = extension.lowercase(Locale.US).trim()
        if (ext in Media3CompatibilityAdvisor.UNSUPPORTED_CONTAINERS || report.containerIssueTag != null) {
            return PreviewPlaybackMode.FULL_FFMPEG
        }
        return when (report.issueKind) {
            Media3IssueKind.VIDEO_INCOMPATIBLE,
            Media3IssueKind.VIDEO_AND_AUDIO_INCOMPATIBLE,
            Media3IssueKind.CONTAINER_ONLY -> PreviewPlaybackMode.FULL_FFMPEG
            Media3IssueKind.AUDIO_INCOMPATIBLE -> {
                if (hasAudio) PreviewPlaybackMode.AUDIO_ONLY_FFMPEG
                else PreviewPlaybackMode.DIRECT_MEDIA3
            }
            Media3IssueKind.COMPATIBLE -> PreviewPlaybackMode.DIRECT_MEDIA3
        }
    }

    /**
     * Computes the `[startSec, endSec]` range for the Trim Start-frame 2-second preview:
     * plays forward for 2 seconds starting from [startSec], clamped to [durationSec].
     */
    fun computeStartSnippetRange(startSec: Double, durationSec: Double?): Pair<Double, Double> {
        val safeDur = durationSec?.takeIf { it.isFinite() && it > 0.0 }
        val cleanStart = if (startSec.isFinite()) startSec.coerceAtLeast(0.0) else 0.0
        val clampedStart = if (safeDur != null) {
            cleanStart.coerceIn(0.0, (safeDur - 0.15).coerceAtLeast(0.0))
        } else {
            cleanStart
        }
        val rawEnd = clampedStart + TRIM_SNIPPET_DURATION_SEC
        val clampedEnd = if (safeDur != null) {
            rawEnd.coerceAtMost(safeDur).coerceAtLeast(clampedStart + 0.15).coerceAtMost(safeDur)
        } else {
            rawEnd
        }
        return clampedStart to clampedEnd
    }

    /**
     * Computes the `[startSec, endSec]` range for the Trim End-frame 2-second preview:
     * plays the 2 seconds leading up to [endSec], clamped to `[0, durationSec]`.
     */
    fun computeEndSnippetRange(endSec: Double, durationSec: Double?): Pair<Double, Double> {
        val safeDur = durationSec?.takeIf { it.isFinite() && it > 0.0 }
        val cleanEnd = if (endSec.isFinite()) endSec.coerceAtLeast(0.0) else (safeDur ?: 0.0)
        val clampedEnd = if (safeDur != null) {
            cleanEnd.coerceIn(0.0, safeDur)
        } else {
            cleanEnd
        }
        val clampedStart = (clampedEnd - TRIM_SNIPPET_DURATION_SEC).coerceAtLeast(0.0)
        return clampedStart to clampedEnd
    }

    /**
     * Builds ultra-fast, 100%-compatible H.264 (`yuv420p`) + stereo AAC MP4 preview arguments for
     * containers/codecs that Android MediaCodec / ExoPlayer cannot open directly (e.g. MKV/AVI/FLV,
     * DTS/AC3/EAC3/Opus/PCM, 10-bit 4:2:2, MPEG-2, WMV, AV1 without HW decoder).
     *
     * Uses `-preset ultrafast -tune zerolatency` and `fast_bilinear` downscaling so a 2-second
     * Trim snippet completes in ~120–280ms and a 4.5-second Subtitle chunk in ~200–350ms on ARM64.
     */
    fun buildPreviewSegmentArgs(
        safPath: String,
        startSec: Double,
        durationSec: Double,
        hasAudio: Boolean,
        outputPath: String,
        isCompactSquarePreview: Boolean
    ): Array<String> {
        val safeStart = if (startSec.isFinite()) startSec.coerceAtLeast(0.0) else 0.0
        val safeDur = if (durationSec.isFinite()) durationSec.coerceIn(0.15, 15.0) else TRIM_SNIPPET_DURATION_SEC
        val startStr = String.format(Locale.US, "%.3f", safeStart)
        val durStr = String.format(Locale.US, "%.3f", safeDur)
        val scaleFilter = if (isCompactSquarePreview) {
            // Square Trim box (~170dp): cap short edge to 360px for 2x faster ultrafast encode + crisp crop
            "scale='if(gt(iw,ih),-2,min(360,iw))':'if(gt(iw,ih),min(360,ih),-2)':flags=fast_bilinear"
        } else {
            // 16:9 Subtitle Studio stage: cap width to 640px for fast chunked live playback
            "scale='min(640,iw)':-2:flags=fast_bilinear"
        }

        return buildList {
            add("-hide_banner")
            add("-loglevel")
            add("error")
            add("-ss")
            add(startStr)
            add("-i")
            add(safPath)
            add("-t")
            add(durStr)
            add("-map")
            add("0:v:0")
            if (hasAudio) {
                add("-map")
                add("0:a:0?")
            }
            add("-sn")
            add("-dn")
            add("-vf")
            add(scaleFilter)
            add("-c:v")
            add("libx264")
            add("-preset")
            add("ultrafast")
            add("-tune")
            add("zerolatency")
            add("-crf")
            add("26")
            add("-pix_fmt")
            add("yuv420p")
            add("-g")
            add("30")
            if (hasAudio) {
                add("-c:a")
                add("aac")
                add("-b:a")
                add("96k")
                add("-ac")
                add("2")
                add("-ar")
                add("48000")
            } else {
                add("-an")
            }
            add("-movflags")
            add("+faststart")
            add("-threads")
            add("4")
            add("-y")
            add(outputPath)
        }.toTypedArray()
    }

    /**
     * Builds ultra-fast audio-only stereo AAC (`.m4a`) preview segment arguments when the video
     * stream is hardware-decodable by Media3/ExoPlayer and ONLY the audio track is incompatible
     * (e.g. DTS / TrueHD / AC-3 / E-AC-3 / multichannel FLAC). Completes in ~25–70 ms because
     * video frames are never decoded or re-encoded by FFmpeg.
     */
    fun buildPreviewAudioOnlyArgs(
        safPath: String,
        startSec: Double,
        durationSec: Double,
        outputPath: String
    ): Array<String> {
        val safeStart = if (startSec.isFinite()) startSec.coerceAtLeast(0.0) else 0.0
        val safeDur = if (durationSec.isFinite()) durationSec.coerceIn(0.15, 60.0) else TRIM_SNIPPET_DURATION_SEC
        val startStr = String.format(Locale.US, "%.3f", safeStart)
        val durStr = String.format(Locale.US, "%.3f", safeDur)
        return arrayOf(
            "-hide_banner",
            "-loglevel", "error",
            "-ss", startStr,
            "-i", safPath,
            "-t", durStr,
            "-map", "0:a:0",
            "-vn",
            "-sn",
            "-dn",
            "-c:a", "aac",
            "-b:a", "96k",
            "-ac", "2",
            "-ar", "48000",
            "-af", "aresample=async=1:first_pts=0",
            "-use_editlist", "0",
            "-movflags", "+faststart",
            "-threads", "2",
            "-y",
            outputPath
        )
    }
}

/**
 * Creates a merged Media3 [MediaSource] that decodes the original video track via hardware
 * MediaCodec (clipped to `[startMs, endMs]`, stripping the incompatible audio track via
 * [FilteringMediaSource]) synchronized with a fast FFmpeg-converted stereo AAC `.m4a` chunk.
 *
 * Because [MergingMediaSource] delegates [MediaSource.getMediaItem] to its primary child,
 * `player.currentMediaItem?.mediaId` remains equal to [mediaId] for exact Subtitle/Trim sync.
 */
@OptIn(UnstableApi::class)
internal fun createAudioReplacedPreviewMediaSource(
    context: Context,
    videoUri: Uri,
    startMs: Long,
    endMs: Long,
    audioChunkFile: File,
    mediaId: String = startMs.toString(),
    videoEndFlushMarginMs: Long = 0L,
    mediaDurationMs: Long? = null
): MediaSource {
    val factory = DefaultMediaSourceFactory(context.applicationContext)
    val safeStartMs = startMs.coerceAtLeast(0L)
    val safeEndMs = endMs.coerceAtLeast(safeStartMs + 100L)
    val videoClipEndMs = (safeEndMs + videoEndFlushMarginMs.coerceAtLeast(0L)).let { candidate ->
        mediaDurationMs?.takeIf { it > safeStartMs }?.let { candidate.coerceAtMost(it) } ?: candidate
    }
    val clippedVideoItem = MediaItem.Builder()
        .setUri(videoUri)
        .setMediaId(mediaId)
        .setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(safeStartMs)
                .setEndPositionMs(videoClipEndMs)
                .setStartsAtKeyFrame(false)
                .build()
        )
        .build()
    val videoOnlySource = FilteringMediaSource(
        factory.createMediaSource(clippedVideoItem),
        C.TRACK_TYPE_VIDEO
    )
    val audioSource = factory.createMediaSource(
        MediaItem.fromUri(Uri.fromFile(audioChunkFile))
    )
    return MergingMediaSource(
        /* adjustPeriodTimeOffsets = */ true,
        /* clipDurations = */ true,
        videoOnlySource,
        audioSource
    )
}

/**
 * Creates a low-latency local [ExoPlayer] tuned specifically for instant short-clip & interactive
 * preview playback (150ms playback start threshold instead of ExoPlayer's 2500ms streaming default).
 */
@OptIn(UnstableApi::class)
internal fun createLowLatencyPreviewPlayer(context: Context): ExoPlayer {
    val appContext = context.applicationContext
    val renderersFactory = DefaultRenderersFactory(appContext)
        .setEnableDecoderFallback(true)
    val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            /* minBufferMs = */ 1_500,
            /* maxBufferMs = */ 4_000,
            /* bufferForPlaybackMs = */ 150,
            /* bufferForPlaybackAfterRebufferMs = */ 250
        )
        .build()
    return ExoPlayer.Builder(appContext, renderersFactory)
        .setLoadControl(loadControl)
        .setUsePlatformDiagnostics(false)
        .setHandleAudioBecomingNoisy(false)
        .setWakeMode(C.WAKE_MODE_NONE)
        .build()
        .apply {
            setSeekParameters(SeekParameters.EXACT)
            trackSelectionParameters = trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_METADATA, true)
                .build()
        }
}

/**
 * Fast, self-cleaning temporary FFmpeg preview segment renderer with a small LRU disk cache.
 * - Never touches the main encoding executor (`fflab-ffmpeg-exec`) or `EncodingForegroundService`.
 * - Uses fresh zero-copy `saf:` tokens per segment and cancels only its own session ID.
 * - Evicts old preview segments automatically and wipes its entire temp directory on [close].
 */
class FfmpegPreviewClipEngine(
    context: Context,
    private val uri: Uri,
    private val hasAudio: Boolean,
    private val modeTag: String,
    private val maxCachedSegments: Int = 4
) : Closeable {

    private val appContext: Context = context.applicationContext
    private val previewDir: File = File(
        appContext.cacheDir,
        "${FfmpegPreviewMath.PREVIEW_DIR_PREFIX}${modeTag}_${System.nanoTime()}"
    )
    private val renderMutex = Mutex()
    private val activeSessionId = AtomicLong(-1L)
    private val fileCounter = AtomicInteger(0)

    @Volatile
    private var closed: Boolean = false

    // Ordered LRU map: cacheKey -> temporary MP4 file (guarded by renderMutex)
    private val segmentCache = LinkedHashMap<String, File>(maxCachedSegments + 2, 0.75f, true)

    fun cancelInFlight() {
        val sid = activeSessionId.getAndSet(-1L)
        if (sid > 0L) {
            runCatching { FFmpegKit.cancel(sid) }
        }
    }

    /**
     * Renders (or returns from 0ms LRU cache) a universally playable H.264+AAC MP4 preview segment
     * covering `[startSec, startSec + durationSec]`.
     */
    suspend fun getOrRenderSegment(
        startSec: Double,
        durationSec: Double,
        isCompactSquarePreview: Boolean,
        cancelPreviousInFlight: Boolean = true
    ): File? {
        if (closed) return null
        val safeStart = if (startSec.isFinite()) startSec.coerceAtLeast(0.0) else 0.0
        val safeDur = if (durationSec.isFinite()) durationSec.coerceIn(0.15, 15.0) else FfmpegPreviewMath.TRIM_SNIPPET_DURATION_SEC
        val startBucketMs = ((safeStart * 1000.0) / 50.0).roundToLong() * 50L
        val durBucketMs = ((safeDur * 1000.0) / 50.0).roundToLong() * 50L
        val cacheKey = "${startBucketMs}_${durBucketMs}_${if (isCompactSquarePreview) "sq" else "wd"}"

        if (cancelPreviousInFlight) {
            cancelInFlight()
        }

        return withContext(Dispatchers.IO) {
            renderMutex.withLock {
                if (closed) return@withLock null
                segmentCache[cacheKey]?.let { existing ->
                    if (existing.isFile && existing.length() > 0L) {
                        return@withLock existing
                    } else {
                        segmentCache.remove(cacheKey)
                    }
                }

                if (!previewDir.exists()) {
                    previewDir.mkdirs()
                }
                val outFile = File(previewDir, "seg_${fileCounter.incrementAndGet()}.mp4")
                val ok = runCancellableFfmpegSegment(
                    startSec = safeStart,
                    durationSec = safeDur,
                    outputFile = outFile,
                    isCompactSquarePreview = isCompactSquarePreview
                )
                if (ok && !closed && outFile.isFile && outFile.length() > 0L) {
                    segmentCache[cacheKey] = outFile
                    evictExcessLocked()
                    outFile
                } else {
                    runCatching { outFile.delete() }
                    null
                }
            }
        }
    }

    /**
     * Renders (or returns from 0ms LRU cache) a fast audio-only stereo AAC `.m4a` preview segment
     * covering `[startSec, startSec + durationSec]` without decoding or encoding video frames.
     */
    suspend fun getOrRenderAudioOnlySegment(
        startSec: Double,
        durationSec: Double,
        cancelPreviousInFlight: Boolean = true
    ): File? {
        if (closed || !hasAudio) return null
        val safeStart = if (startSec.isFinite()) startSec.coerceAtLeast(0.0) else 0.0
        val safeDur = if (durationSec.isFinite()) durationSec.coerceIn(0.15, 60.0) else FfmpegPreviewMath.TRIM_SNIPPET_DURATION_SEC
        val startBucketMs = ((safeStart * 1000.0) / 50.0).roundToLong() * 50L
        val durBucketMs = ((safeDur * 1000.0) / 50.0).roundToLong() * 50L
        val cacheKey = "${startBucketMs}_${durBucketMs}_ao"

        if (cancelPreviousInFlight) {
            cancelInFlight()
        }

        return withContext(Dispatchers.IO) {
            renderMutex.withLock {
                if (closed) return@withLock null
                segmentCache[cacheKey]?.let { existing ->
                    if (existing.isFile && existing.length() > 0L) {
                        return@withLock existing
                    } else {
                        segmentCache.remove(cacheKey)
                    }
                }

                if (!previewDir.exists()) {
                    previewDir.mkdirs()
                }
                val outFile = File(previewDir, "aud_${fileCounter.incrementAndGet()}.m4a")
                val ok = runCancellableFfmpegAudioOnlySegment(
                    startSec = safeStart,
                    durationSec = safeDur,
                    outputFile = outFile
                )
                if (ok && !closed && outFile.isFile && outFile.length() > 0L) {
                    segmentCache[cacheKey] = outFile
                    evictExcessLocked()
                    outFile
                } else {
                    runCatching { outFile.delete() }
                    null
                }
            }
        }
    }

    private fun evictExcessLocked() {
        val it = segmentCache.entries.iterator()
        while (segmentCache.size > maxCachedSegments && it.hasNext()) {
            val oldest = it.next()
            it.remove()
            runCatching { oldest.value.delete() }
        }
    }

    private suspend fun runCancellableFfmpegSegment(
        startSec: Double,
        durationSec: Double,
        outputFile: File,
        isCompactSquarePreview: Boolean
    ): Boolean {
        if (closed) return false
        return try {
            FfmpegEngine.ensureSilentLogcat()
            val safPath = FfmpegEngine.resolveInputPath(appContext, uri)
            val args = FfmpegPreviewMath.buildPreviewSegmentArgs(
                safPath = safPath,
                startSec = startSec,
                durationSec = durationSec,
                hasAudio = hasAudio,
                outputPath = outputFile.absolutePath,
                isCompactSquarePreview = isCompactSquarePreview
            )
            runCancellableFfmpegArgs(args)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun runCancellableFfmpegAudioOnlySegment(
        startSec: Double,
        durationSec: Double,
        outputFile: File
    ): Boolean {
        if (closed) return false
        return try {
            FfmpegEngine.ensureSilentLogcat()
            val safPath = FfmpegEngine.resolveInputPath(appContext, uri)
            val args = FfmpegPreviewMath.buildPreviewAudioOnlyArgs(
                safPath = safPath,
                startSec = startSec,
                durationSec = durationSec,
                outputPath = outputFile.absolutePath
            )
            runCancellableFfmpegArgs(args)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun runCancellableFfmpegArgs(args: Array<String>): Boolean {
        if (closed) return false
        return try {
            suspendCancellableCoroutine { cont ->
                if (closed) {
                    if (cont.isActive) cont.resume(false)
                    return@suspendCancellableCoroutine
                }
                val session = try {
                    FFmpegKit.executeWithArgumentsAsync(
                        args,
                        { completed ->
                            activeSessionId.compareAndSet(completed.getSessionId(), -1L)
                            if (cont.isActive) {
                                cont.resume(ReturnCode.isSuccess(completed.getReturnCode()))
                            }
                        },
                        null,
                        null
                    )
                } catch (_: Throwable) {
                    if (cont.isActive) cont.resume(false)
                    return@suspendCancellableCoroutine
                }

                val sid = session.getSessionId()
                activeSessionId.set(sid)
                if (closed) {
                    activeSessionId.compareAndSet(sid, -1L)
                    runCatching { FFmpegKit.cancel(sid) }
                }
                cont.invokeOnCancellation {
                    activeSessionId.compareAndSet(sid, -1L)
                    runCatching { FFmpegKit.cancel(sid) }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        cancelInFlight()
        cleanupScope.launch {
            renderMutex.withLock {
                segmentCache.clear()
                runCatching { previewDir.deleteRecursively() }
            }
        }
    }

    companion object {
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
