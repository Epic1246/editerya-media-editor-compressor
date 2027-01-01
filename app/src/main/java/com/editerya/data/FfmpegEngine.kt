package com.editerya.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.OpenableColumns
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.Level
import com.arthenica.ffmpegkit.LogRedirectionStrategy
import com.arthenica.ffmpegkit.ReturnCode
import com.editerya.BuildConfig
import com.editerya.domain.ActiveEncoderSimdReport
import com.editerya.domain.AppLanguageController
import com.editerya.domain.BitDepthOption
import com.editerya.domain.EncoderCapabilities
import com.editerya.domain.FfmpegMath
import com.editerya.domain.KeyframePointResult
import com.editerya.domain.MediaInfo
import com.editerya.domain.ModeConfigState
import com.editerya.domain.SubtitleCue
import com.editerya.domain.SubtitleEmbedMode
import com.editerya.domain.SubtitleFontOption
import com.editerya.domain.SubtitleParser
import com.editerya.domain.SubtitleTrackInfo
import com.editerya.service.CpuPerformanceBooster
import com.editerya.service.NativeCpuAffinity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

data class FfmpegStepResult(
    val success: Boolean,
    val cancelled: Boolean,
    val returnCode: Int,
    val logs: List<String>,
    val rawOutput: String = ""
)

/**
 * Reassembles partial FFmpeg `av_log` callback fragments (e.g. `"  Stream #0"`, `":0"`, `"(eng)"`,
 * `"\n"`) into complete logical lines before emitting them to UI terminal logs, while cleanly
 * discarding in-place `\r` progress overwrites (`frame=...`, `size=...`).
 */
internal class FfmpegLogLineAssembler(
    private val maxLineChars: Int = 2048
) {
    private val pending = StringBuilder(256)

    fun append(chunk: String): List<String> {
        if (chunk.isEmpty()) return emptyList()
        var emitted: MutableList<String>? = null
        var i = 0
        val len = chunk.length
        while (i < len) {
            when (val ch = chunk[i]) {
                '\n' -> {
                    val line = drainPending()
                    if (line != null) {
                        if (emitted == null) emitted = ArrayList(2)
                        emitted.add(line)
                    }
                }
                '\r' -> {
                    if (i + 1 < len && chunk[i + 1] == '\n') {
                        i++
                        val line = drainPending()
                        if (line != null) {
                            if (emitted == null) emitted = ArrayList(2)
                            emitted.add(line)
                        }
                    } else {
                        // Standalone '\r' is used by FFmpeg for in-place progress overwrites.
                        // Drop progress lines cleanly; flush other non-empty text.
                        if (pending.isNotEmpty()) {
                            val current = pending.toString()
                            pending.setLength(0)
                            if (!FfmpegEngine.isFastDropProgressLine(current)) {
                                if (emitted == null) emitted = ArrayList(2)
                                emitted.add(current)
                            }
                        }
                    }
                }
                else -> {
                    pending.append(ch)
                    if (pending.length >= maxLineChars) {
                        val line = drainPending()
                        if (line != null) {
                            if (emitted == null) emitted = ArrayList(2)
                            emitted.add(line)
                        }
                    }
                }
            }
            i++
        }
        return emitted ?: emptyList()
    }

    fun flush(): String? = drainPending()

    private fun drainPending(): String? {
        if (pending.isEmpty()) return null
        val line = pending.toString()
        pending.setLength(0)
        return line
    }
}

/**
 * Pure-JVM high-water progress tracker for a single FFmpeg execution step.
 * Guards against multi-threaded encoder timestamp regressions (e.g. `97% -> 93% -> 83%`)
 * and EOF / `+faststart` flush resets (`time <= 0`, `speed = 0`, `size = 0`).
 */
internal class MonotonicFfmpegProgressTracker(
    private val expectedDurationSec: Double?
) {
    data class Snapshot(
        val currentSec: Double,
        val percent: Int?,
        val speed: String,
        val sizeKb: Long
    )

    private var highWaterSec: Double = 0.0
    private var highWaterPct: Int? = null
    private var highWaterKb: Long = 0L
    private var lastValidSpeed: String = "..."

    @Synchronized
    fun update(rawTimeMs: Double, rawSpeed: Double, rawSizeBytes: Long): Snapshot {
        val rawSec = if (rawTimeMs.isFinite() && rawTimeMs > 0.0) rawTimeMs / 1000.0 else 0.0
        if (rawSec > 0.0) {
            highWaterSec = maxOf(highWaterSec, rawSec)
        }
        val rawPct = FfmpegMath.calculatePercent(highWaterSec, expectedDurationSec)
        if (rawPct != null) {
            highWaterPct = maxOf(highWaterPct ?: 0, rawPct)
        }
        val rawKb = (rawSizeBytes / 1024L).coerceAtLeast(0L)
        highWaterKb = maxOf(highWaterKb, rawKb)
        if (rawSpeed.isFinite() && rawSpeed > 0.0) {
            lastValidSpeed = String.format(Locale.US, "%.2fx", rawSpeed)
        }
        return Snapshot(
            currentSec = highWaterSec,
            percent = highWaterPct,
            speed = lastValidSpeed,
            sizeKb = highWaterKb
        )
    }
}

object FfmpegEngine {

    private const val WORK_DIR_PREFIX = "fflab_work_"

    @Volatile
    private var cachedCapabilities: EncoderCapabilities? = null

    @Volatile
    private var nativeInitFailure: Throwable? = null

    @Volatile
    private var logRedirectionConfigured: Boolean = false

    @Volatile
    private var cachedFfmpegVersion: String? = null

    @Volatile
    private var cachedEncoderSimd: ActiveEncoderSimdReport? = null

    @Volatile
    private var x264SimdProbed: Boolean = false

    @Volatile
    private var x265SimdProbed: Boolean = false

    @Volatile
    private var cachedLibplaceboVulkanRuntime: Boolean? = null

    private val previewFallbackMutex = Mutex()
    private val simdProbeMutex = Mutex()
    private val libplaceboProbeMutex = Mutex()
    private val activeSessionCompletion = AtomicReference<CompletableDeferred<Unit>?>(null)
    private val ffmpegExecThreadCounter = AtomicInteger(1)

    /**
     * Dedicated FFmpeg execution pool that guarantees every native `ffmpeg_execute` call starts
     * on a clean Termux-parity thread (`nice 0` + all physical/online CPUs unlocked in
     * `sched_getaffinity`) immediately BEFORE `av_cpu_count()`, `x264_cpu_num_processors()`, and
     * encoder `pthread_create()` run. Prevents inheriting demoted priority or narrowed CPU masks
     * from shared JVM/FFmpegKit worker pools.
     */
    private val ffmpegExecutionExecutor: ExecutorService = object : ThreadPoolExecutor(
        1,
        2,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        ThreadFactory { runnable ->
            Thread(runnable, "fflab-ffmpeg-exec-${ffmpegExecThreadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
    ) {
        init {
            allowCoreThreadTimeOut(true)
        }

        override fun beforeExecute(t: Thread?, r: Runnable?) {
            super.beforeExecute(t, r)
            runCatching {
                val totalCpus = CpuPerformanceBooster.resolveTotalPhysicalCpus()
                if (NativeCpuAffinity.isLoaded) {
                    val flags = NativeCpuAffinity.normalizeThreadForCompute(0, totalCpus)
                    NativeCpuAffinity.recordExecNormalizationFlags(flags)
                } else {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                }
            }
        }
    }

    /**
     * Queries the live FFmpeg version string compiled into the bundled native libraries
     * (e.g. `9.0.2` for FFmpegKit Next), cached across calls.
     */
    fun getRuntimeFfmpegVersion(): String? {
        cachedFfmpegVersion?.let { return it }
        return runCatching {
            ensureSilentLogcat()
            FFmpegKitConfig.getFFmpegVersion()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.also { cachedFfmpegVersion = it }
        }.getOrNull()
    }

    fun getCachedActiveEncoderSimd(): ActiveEncoderSimdReport? = cachedEncoderSimd

    /**
     * Runs an ultra-lightweight (~15-25ms per codec, 1 frame of 128x128 /dev/zero rawvideo) null
     * probe against only the requested encoder(s) (`libx264` and/or `libx265`) to read their REAL
     * runtime `using cpu capabilities:` lines (verifying whether NEON / DotProd / I8MM actually
     * fire at encode time). Cached independently per encoder so each codec is probed at most once
     * per process and never polled during encoding.
     */
    suspend fun probeActiveEncoderSimd(
        probeX264: Boolean = true,
        probeX265: Boolean = true
    ): ActiveEncoderSimdReport = withContext(Dispatchers.IO) {
        val needX264Fast = probeX264 && !x264SimdProbed
        val needX265Fast = probeX265 && !x265SimdProbed
        if (!needX264Fast && !needX265Fast) {
            return@withContext cachedEncoderSimd ?: ActiveEncoderSimdReport()
        }
        simdProbeMutex.withLock {
            val needX264 = probeX264 && !x264SimdProbed
            val needX265 = probeX265 && !x265SimdProbed
            if (!needX264 && !needX265) {
                return@withLock cachedEncoderSimd ?: ActiveEncoderSimdReport()
            }
            ensureSilentLogcat()
            val prev = cachedEncoderSimd ?: ActiveEncoderSimdReport()

            val x264Caps = if (needX264) {
                runCatching {
                    val session = FFmpegKit.executeWithArguments(
                        arrayOf(
                            "-hide_banner", "-loglevel", "info",
                            "-f", "rawvideo", "-pix_fmt", "yuv420p", "-s", "128x128", "-r", "1",
                            "-i", "/dev/zero",
                            "-frames:v", "1",
                            "-c:v", "libx264", "-threads", "1", "-preset", "ultrafast",
                            "-f", "null", "/dev/null"
                        )
                    )
                    ActiveEncoderSimdReport.parseEncoderCapabilities(session.getAllLogsAsString().orEmpty())
                }.getOrNull().also { x264SimdProbed = true }
            } else {
                prev.x264Caps
            }

            val x265Caps = if (needX265) {
                runCatching {
                    val capturing = com.editerya.service.NativeCpuAffinity.beginStderrCapture()
                    var avLogs = ""
                    var stderrOut = ""
                    try {
                        val session = FFmpegKit.executeWithArguments(
                            arrayOf(
                                "-hide_banner", "-loglevel", "info",
                                "-f", "rawvideo", "-pix_fmt", "yuv420p", "-s", "128x128", "-r", "1",
                                "-i", "/dev/zero",
                                "-frames:v", "1",
                                "-c:v", "libx265", "-preset", "ultrafast",
                                "-x265-params", "log-level=info:pools=1",
                                "-f", "null", "/dev/null"
                            )
                        )
                        avLogs = session.getAllLogsAsString().orEmpty()
                    } finally {
                        if (capturing) {
                            stderrOut = com.editerya.service.NativeCpuAffinity.endStderrCapture()
                        }
                    }
                    ActiveEncoderSimdReport.parseEncoderCapabilities("$avLogs\n$stderrOut")
                }.getOrNull().also { x265SimdProbed = true }
            } else {
                prev.x265Caps
            }

            val report = ActiveEncoderSimdReport(x264Caps = x264Caps, x265Caps = x265Caps)
            if (x264Caps != null || x265Caps != null) {
                cachedEncoderSimd = report
            }
            report
        }
    }

    /**
     * Cancels any running native FFmpegKit session and suspends until FFmpegKit's native
     * worker thread actually invokes its completion callback (ensuring all libx264 4K buffers
     * and SAF file descriptors are fully freed before MediaCodec initializes).
     */
    suspend fun awaitActiveSessionTermination(timeoutMs: Long = 5_000L) {
        val pending = activeSessionCompletion.get() ?: return
        if (pending.isCompleted) return
        runCatching { FFmpegKit.cancel() }
        withTimeoutOrNull(timeoutMs) {
            runCatching { pending.await() }
        }
    }

    /**
     * Prevents FFmpegKit from dumping normal stdout/stderr (such as `-h encoder=libx264` probes)
     * into Android Logcat at `E/ffmpeg-kit` error level, while still delivering full logs to
     * `session.allLogsAsString` and per-session callbacks.
     */
    internal fun ensureSilentLogcat() {
        if (!logRedirectionConfigured) {
            runCatching {
                FFmpegKitConfig.setLogRedirectionStrategy(LogRedirectionStrategy.NEVER_PRINT_LOGS)
                logRedirectionConfigured = true
            }
        }
    }

    /**
     * Formats the full throwable cause chain so root linkage / IO causes are never hidden
     * behind a generic NoClassDefFoundError class name.
     */
    fun describeError(throwable: Throwable): String {
        val root = if (throwable is NoClassDefFoundError && nativeInitFailure != null) {
            nativeInitFailure!!
        } else {
            throwable
        }
        val parts = mutableListOf<String>()
        var current: Throwable? = root
        var depth = 0
        while (current != null && depth < 4) {
            val label = current.javaClass.simpleName
            val msg = current.message?.trim().orEmpty()
            val entry = if (msg.isNotEmpty()) "$label: $msg" else label
            if (parts.none { it == entry }) {
                parts.add(entry)
            }
            current = current.cause
            depth++
        }
        return parts.joinToString(" → ").ifBlank { AppLanguageController.currentStrings().errUnknown }
    }

    private val orphanCleanupDone = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Cleans any leftover temporary directories from interrupted previous runs.
     * Runs once per process and only when no active encoding job is running so Activity
     * recreation while EncodingForegroundService is active never wipes live workDirs.
     */
    suspend fun cleanupOrphanTempDirsIfIdle(context: Context, isIdle: () -> Boolean) = withContext(Dispatchers.IO) {
        if (!isIdle()) return@withContext
        if (!orphanCleanupDone.compareAndSet(false, true)) return@withContext
        if (!isIdle()) {
            orphanCleanupDone.set(false)
            return@withContext
        }
        cleanupOrphanTempDirs(context)
    }

    /**
     * Cleans any leftover temporary directories from interrupted previous runs.
     */
    fun cleanupOrphanTempDirs(context: Context) {
        runCatching {
            context.cacheDir.listFiles()?.forEach { file ->
                if (file.isDirectory && (
                        file.name.startsWith(WORK_DIR_PREFIX) ||
                            file.name.startsWith(FfmpegPreviewMath.PREVIEW_DIR_PREFIX)
                        )
                ) {
                    file.deleteRecursively()
                }
            }
        }
    }

    fun createWorkDir(context: Context): File {
        val dir = File(context.cacheDir, "${WORK_DIR_PREFIX}${System.currentTimeMillis()}")
        dir.mkdirs()
        return dir
    }

    /**
     * Obtains a fresh zero-copy SAF read token for content:// URIs, or the direct filesystem path
     * for file:// URIs. Must be called per FFmpeg/FFprobe invocation because SAF FDs are closed
     * after each command finishes.
     */
    fun resolveInputPath(context: Context, uri: Uri): String {
        return if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
            uri.path!!
        } else {
            try {
                ensureSilentLogcat()
                FFmpegKitConfig.getSafParameterForRead(context, uri)
                    ?: throw IllegalStateException(AppLanguageController.currentStrings().errSafReadFailed)
            } catch (t: Throwable) {
                if (t is LinkageError || t is ExceptionInInitializerError) {
                    if (nativeInitFailure == null) nativeInitFailure = t
                }
                throw t
            }
        }
    }

    /**
     * Probes media metadata without copying the file to cache (zero-copy even on 15 GB MKV files).
     * Resolves display-rotated portrait dimensions, excludes embedded cover art (`attached_pic`),
     * and extracts source audio bitrate & channel count across MP4/MOV/MKV/WebM/MP3/FLAC.
     */
    suspend fun probeMedia(context: Context, uri: Uri): MediaInfo = withContext(Dispatchers.IO) {
        val (displayName, sizeFromCursor) = queryFileNameAndSize(context, uri)
        val safeFileName = displayName.ifBlank { "media.mp4" }
        val dotIndex = safeFileName.lastIndexOf('.')
        val baseName = if (dotIndex > 0) safeFileName.substring(0, dotIndex) else safeFileName
        val ext = if (dotIndex > 0 && dotIndex < safeFileName.lastIndex) {
            safeFileName.substring(dotIndex + 1)
        } else {
            ""
        }

        val safPath = resolveInputPath(context, uri)
        val session = FFprobeKit.getMediaInformation(safPath)
        val info = session.getMediaInformation()
            ?: throw IllegalStateException(AppLanguageController.currentStrings().errUnsupportedMediaFile)

        val durationSec = info.getDuration()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        val sizeBytes = when {
            sizeFromCursor > 0L -> sizeFromCursor
            else -> info.getSize()?.toLongOrNull() ?: 0L
        }

        var vCodec: String? = null
        var width: Int? = null
        var height: Int? = null
        var pixFmt: String? = null
        var bitsPerRawSample: Int? = null
        var fps: Double? = null
        var rFrameRate: Double? = null
        var sampleAspectRatio: Double? = null
        var vProfile: String? = null
        var colorTransfer: String? = null
        var colorSpace: String? = null
        var colorPrimaries: String? = null
        var colorRange: String? = null
        var hdrMasterDisplay: String? = null
        var hdrMaxCll: String? = null
        var aCodec: String? = null
        var aBitrateKbps: Int? = null
        var aChannels: Int? = null
        var aBitsPerRawSample: Int? = null
        var aSampleFmt: String? = null
        var aLanguage: String? = null
        var aTitle: String? = null

        val streams = info.getStreams().orEmpty()
        val videoStreams = streams.filter { it.getType()?.equals("video", ignoreCase = true) == true }
        // Strictly exclude embedded cover art (`disposition.attached_pic == 1`) so MP3/FLAC/M4A
        // files with album art are never misidentified as videos.
        val primaryVideoStream = videoStreams.firstOrNull { stream ->
            val attachedPic = runCatching {
                stream.getAllProperties()?.optJSONObject("disposition")?.optInt("attached_pic", 0)
            }.getOrNull() ?: 0
            attachedPic != 1
        }

        if (primaryVideoStream != null) {
            vCodec = primaryVideoStream.getCodec()
            val rawW = primaryVideoStream.getWidth()?.toInt()?.takeIf { it > 0 }
            val rawH = primaryVideoStream.getHeight()?.toInt()?.takeIf { it > 0 }
            val rotation = extractStreamRotationDegrees(primaryVideoStream, context, uri)
            val isRotated90 = kotlin.math.abs(rotation) % 180 == 90
            if (rawW != null && rawH != null) {
                if (isRotated90) {
                    width = rawH
                    height = rawW
                } else {
                    width = rawW
                    height = rawH
                }
            }
            val rawSar = FfmpegMath.parseSampleAspectRatio(
                primaryVideoStream.getStringProperty("sample_aspect_ratio")
            )
            sampleAspectRatio = if (rawSar != null && isRotated90) 1.0 / rawSar else rawSar
            pixFmt = primaryVideoStream.getStringProperty("pix_fmt")
            bitsPerRawSample = primaryVideoStream.getStringProperty("bits_per_raw_sample")?.toIntOrNull()
            vProfile = primaryVideoStream.getStringProperty("profile")
            colorTransfer = primaryVideoStream.getStringProperty("color_transfer")
            colorSpace = primaryVideoStream.getStringProperty("color_space")
            colorPrimaries = primaryVideoStream.getStringProperty("color_primaries")
            colorRange = primaryVideoStream.getStringProperty("color_range")
            runCatching {
                val sideDataList = primaryVideoStream.getAllProperties()?.optJSONArray("side_data_list")
                if (sideDataList != null) {
                    val sdParsed = parseSideDataColorAndHdr(sideDataList)
                    if (hdrMasterDisplay == null) hdrMasterDisplay = sdParsed.hdrMasterDisplay
                    if (hdrMaxCll == null) hdrMaxCll = sdParsed.hdrMaxCll
                    if (isMissingOrUnknownColor(colorPrimaries)) colorPrimaries = sdParsed.colorPrimaries
                    if (isMissingOrUnknownColor(colorTransfer)) colorTransfer = sdParsed.colorTransfer
                    if (isMissingOrUnknownColor(colorSpace)) colorSpace = sdParsed.colorSpace
                    if (isMissingOrUnknownColor(colorRange)) colorRange = sdParsed.colorRange
                }
            }
            val isHighBitDepth = (pixFmt?.contains("10") == true) ||
                (pixFmt?.contains("12") == true) ||
                (bitsPerRawSample ?: 0) >= 10 ||
                (vProfile?.contains("10", ignoreCase = true) == true) ||
                (vProfile?.contains("12", ignoreCase = true) == true)
            val hasMissingColorFields = isMissingOrUnknownColor(colorPrimaries) ||
                isMissingOrUnknownColor(colorTransfer) ||
                isMissingOrUnknownColor(colorSpace) ||
                isMissingOrUnknownColor(colorRange)
            if (isHighBitDepth && hasMissingColorFields) {
                val frameFallback = probeVideoColorFromFrameZero(context, uri)
                if (frameFallback != null) {
                    if (isMissingOrUnknownColor(colorPrimaries) && !isMissingOrUnknownColor(frameFallback.colorPrimaries)) {
                        colorPrimaries = frameFallback.colorPrimaries
                    }
                    if (isMissingOrUnknownColor(colorTransfer) && !isMissingOrUnknownColor(frameFallback.colorTransfer)) {
                        colorTransfer = frameFallback.colorTransfer
                    }
                    if (isMissingOrUnknownColor(colorSpace) && !isMissingOrUnknownColor(frameFallback.colorSpace)) {
                        colorSpace = frameFallback.colorSpace
                    }
                    if (isMissingOrUnknownColor(colorRange) && !isMissingOrUnknownColor(frameFallback.colorRange)) {
                        colorRange = frameFallback.colorRange
                    }
                    if (hdrMasterDisplay == null && !frameFallback.hdrMasterDisplay.isNullOrBlank()) {
                        hdrMasterDisplay = frameFallback.hdrMasterDisplay
                    }
                    if (hdrMaxCll == null && !frameFallback.hdrMaxCll.isNullOrBlank()) {
                        hdrMaxCll = frameFallback.hdrMaxCll
                    }
                }
                val stillMissingColor = isMissingOrUnknownColor(colorPrimaries) ||
                    isMissingOrUnknownColor(colorTransfer) ||
                    isMissingOrUnknownColor(colorSpace) ||
                    isMissingOrUnknownColor(colorRange)
                if (stillMissingColor) {
                    val extFallback = probeVideoColorWithExtractor(context, uri)
                    if (extFallback != null) {
                        if (isMissingOrUnknownColor(colorPrimaries) && !isMissingOrUnknownColor(extFallback.colorPrimaries)) {
                            colorPrimaries = extFallback.colorPrimaries
                        }
                        if (isMissingOrUnknownColor(colorTransfer) && !isMissingOrUnknownColor(extFallback.colorTransfer)) {
                            colorTransfer = extFallback.colorTransfer
                        }
                        if (isMissingOrUnknownColor(colorSpace) && !isMissingOrUnknownColor(extFallback.colorSpace)) {
                            colorSpace = extFallback.colorSpace
                        }
                        if (isMissingOrUnknownColor(colorRange) && !isMissingOrUnknownColor(extFallback.colorRange)) {
                            colorRange = extFallback.colorRange
                        }
                    }
                }
            }
            val streamDurSec = primaryVideoStream.getStringProperty("duration")
                ?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it > 0.5 }
                ?: durationSec
            val (resolvedAvgFps, resolvedRFps) = FfmpegMath.resolveVideoFrameRates(
                avgFrameRateRaw = primaryVideoStream.getStringProperty("avg_frame_rate"),
                rFrameRateRaw = primaryVideoStream.getStringProperty("r_frame_rate"),
                frameCount = extractStreamFrameCount(primaryVideoStream),
                durationSec = streamDurSec,
                containerExt = ext
            )
            fps = resolvedAvgFps
            rFrameRate = resolvedRFps
        }

        val primaryAudioStream = streams.firstOrNull { it.getType()?.equals("audio", ignoreCase = true) == true }
        if (primaryAudioStream != null) {
            aCodec = primaryAudioStream.getCodec()
            aChannels = runCatching {
                primaryAudioStream.getAllProperties()?.optInt("channels", 0)?.takeIf { it > 0 }
                    ?: primaryAudioStream.getStringProperty("channels")?.trim()?.toIntOrNull()?.takeIf { it > 0 }
            }.getOrNull() ?: probeAudioChannelsWithExtractor(context, uri)
            aBitsPerRawSample = runCatching {
                val props = primaryAudioStream.getAllProperties()
                props?.optString("bits_per_raw_sample")?.toIntOrNull()?.takeIf { it > 0 }
                    ?: props?.optInt("bits_per_sample", 0)?.takeIf { it > 0 }
            }.getOrNull()
            aSampleFmt = runCatching {
                primaryAudioStream.getStringProperty("sample_fmt")?.trim()?.takeIf { it.isNotEmpty() }
            }.getOrNull()
            runCatching {
                val audioTags = primaryAudioStream.getAllProperties()?.optJSONObject("tags")
                aLanguage = audioTags?.optString("language")?.trim()
                    ?.takeIf { it.isNotEmpty() && !it.equals("und", ignoreCase = true) }
                aTitle = audioTags?.optString("title")?.trim()?.takeIf { it.isNotEmpty() }
            }

            var audioBps = extractStreamBitrateBps(primaryAudioStream, durationSec)
            if (audioBps == null) {
                audioBps = probeAudioBitrateWithExtractor(context, uri, durationSec)
            }
            if (audioBps == null && primaryVideoStream == null) {
                audioBps = info.getBitrate()?.toLongOrNull()?.takeIf { it > 0L }
                    ?: if (sizeBytes > 0L && durationSec != null && durationSec > 0.5) {
                        ((sizeBytes * 8.0) / durationSec).toLong().takeIf { it > 0L }
                    } else null
            }
            if (audioBps == null) {
                audioBps = probeAudioBitrateWithFfprobePackets(context, uri, durationSec)
            }
            aBitrateKbps = audioBps
                ?.let { kotlin.math.round(it / 1000.0).toInt() }
                ?.takeIf { it in 8..20_000 }
        }

        if (vCodec.isNullOrBlank() && aCodec.isNullOrBlank()) {
            throw IllegalStateException(AppLanguageController.currentStrings().errUnsupportedMediaFile)
        }

        val subtitleTracks = mutableListOf<SubtitleTrackInfo>()
        var subStreamIdx = 0
        var attachmentStreamCount = 0
        for (stream in streams) {
            val streamType = stream.getType()
            if (streamType?.equals("subtitle", ignoreCase = true) == true) {
                val codecName = stream.getCodec()?.trim().orEmpty().ifBlank { "sub" }
                val props = runCatching { stream.getAllProperties() }.getOrNull()
                val globalIdx = props?.optInt("index", subStreamIdx) ?: subStreamIdx
                val tags = props?.optJSONObject("tags")
                val lang = tags?.optString("language")?.trim()
                    ?.takeIf { it.isNotEmpty() && !it.equals("und", ignoreCase = true) }
                val title = tags?.optString("title")?.trim()?.takeIf { it.isNotEmpty() }
                subtitleTracks.add(
                    SubtitleTrackInfo(
                        subtitleStreamIndex = subStreamIdx,
                        globalStreamIndex = globalIdx,
                        codec = codecName,
                        language = lang,
                        title = title
                    )
                )
                subStreamIdx++
            } else if (streamType?.equals("attachment", ignoreCase = true) == true) {
                attachmentStreamCount++
            }
        }

        MediaInfo(
            uri = uri,
            fileName = safeFileName,
            baseName = baseName,
            extension = ext,
            sizeBytes = sizeBytes,
            durationSec = durationSec,
            videoCodec = vCodec,
            width = width,
            height = height,
            pixFmt = pixFmt,
            audioCodec = aCodec,
            fps = fps,
            audioBitrateKbps = aBitrateKbps,
            audioChannels = aChannels,
            audioBitsPerRawSample = aBitsPerRawSample,
            audioSampleFmt = aSampleFmt,
            videoProfile = vProfile,
            colorTransfer = colorTransfer,
            colorSpace = colorSpace,
            colorPrimaries = colorPrimaries,
            bitsPerRawSample = bitsPerRawSample,
            subtitleTracks = subtitleTracks,
            rFrameRate = rFrameRate,
            sampleAspectRatio = sampleAspectRatio,
            colorRange = colorRange,
            hdrMasterDisplay = hdrMasterDisplay,
            hdrMaxCll = hdrMaxCll,
            audioLanguage = aLanguage,
            audioTitle = aTitle,
            attachmentStreamCount = attachmentStreamCount
        )
    }

    data class EncodedOutputProbe(
        val hasVideo: Boolean = false,
        val hasAudio: Boolean = false,
        val hasReadableAudioSamples: Boolean = false,
        val videoCodec: String? = null,
        val pixFmt: String? = null,
        val videoProfile: String? = null,
        val is10Bit: Boolean = false,
        val isHdr: Boolean = false
    )

    /**
     * Fast post-encode integrity verification (~20-40ms) on a local output file:
     * 1) Checks MediaExtractor for an actual audio track with >= 1 readable sample (catches silent/empty tracks).
     * 2) Checks FFprobe for real video pixel format & profile (verifies true 10-bit HEVC Main10 output).
     */
    suspend fun probeEncodedOutput(file: File): EncodedOutputProbe = withContext(Dispatchers.IO) {
        if (!file.exists() || file.length() == 0L) {
            return@withContext EncodedOutputProbe()
        }
        var extractorOpened = false
        var extractorHasVideo = false
        var extractorHasAudio = false
        var readableAudioSamples = false

        val extractor = android.media.MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            extractorOpened = true
            var audioIdx = -1
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) extractorHasVideo = true
                if (mime.startsWith("audio/") && audioIdx < 0) {
                    audioIdx = i
                    extractorHasAudio = true
                }
            }
            if (audioIdx >= 0) {
                extractor.selectTrack(audioIdx)
                val sampleBuf = java.nio.ByteBuffer.allocate(64 * 1024)
                val firstSize = runCatching { extractor.readSampleData(sampleBuf, 0) }.getOrDefault(-1)
                readableAudioSamples = firstSize > 0
            }
        } catch (_: Throwable) {
            // Fall through to FFprobe
        } finally {
            runCatching { extractor.release() }
        }

        val probeInfo = runCatching {
            ensureSilentLogcat()
            FFprobeKit.getMediaInformation(file.absolutePath)?.getMediaInformation()
        }.getOrNull()

        if (probeInfo == null) {
            return@withContext EncodedOutputProbe(
                hasVideo = extractorHasVideo,
                hasAudio = extractorHasAudio,
                hasReadableAudioSamples = extractorHasAudio && readableAudioSamples
            )
        }

        val streams = probeInfo.getStreams().orEmpty()
        val videoStream = streams.firstOrNull { stream ->
            stream.getType()?.equals("video", ignoreCase = true) == true &&
                (runCatching {
                    stream.getAllProperties()?.optJSONObject("disposition")?.optInt("attached_pic", 0)
                }.getOrNull() ?: 0) != 1
        }
        val audioStream = streams.firstOrNull { it.getType()?.equals("audio", ignoreCase = true) == true }

        val vCodec = videoStream?.getCodec()
        val pixFmt = videoStream?.getStringProperty("pix_fmt")
        val vProfile = videoStream?.getStringProperty("profile")
        val bitsPerSample = videoStream?.getStringProperty("bits_per_raw_sample")?.toIntOrNull() ?: 0
        val colorTr = videoStream?.getStringProperty("color_transfer")?.lowercase(java.util.Locale.US).orEmpty()
        val colorPr = videoStream?.getStringProperty("color_primaries")?.lowercase(java.util.Locale.US).orEmpty()

        val actual10Bit = (pixFmt?.contains("10") == true) ||
            (pixFmt?.contains("12") == true) ||
            bitsPerSample >= 10 ||
            (vProfile?.contains("10", ignoreCase = true) == true)
        val actualHdr = colorTr == "smpte2084" || colorTr == "arib-std-b67" || colorPr.startsWith("bt2020")

        val ffprobeNbFrames = audioStream?.getStringProperty("nb_frames")?.toLongOrNull()
        val ffprobeAudioHasDur = audioStream?.let { st ->
            val dur = st.getStringProperty("duration")?.toDoubleOrNull()
            (dur != null && dur > 0.05) || (ffprobeNbFrames != null && ffprobeNbFrames > 0L)
        } ?: false
        val verifiedAudioSamples = when {
            ffprobeNbFrames == 0L -> false
            extractorOpened -> extractorHasAudio && readableAudioSamples
            else -> audioStream != null && ffprobeAudioHasDur
        }

        EncodedOutputProbe(
            hasVideo = videoStream != null || extractorHasVideo,
            hasAudio = audioStream != null || extractorHasAudio,
            hasReadableAudioSamples = verifiedAudioSamples,
            videoCodec = vCodec,
            pixFmt = pixFmt,
            videoProfile = vProfile,
            is10Bit = actual10Bit,
            isHdr = actualHdr
        )
    }

    data class ClipTimingProbe(
        val firstVideoPtsSec: Double = 0.0,
        val firstAudioPtsSec: Double? = null,
        val durationSec: Double? = null
    )

    /**
     * Fast (~15ms) header-only probe measuring exact starting video/audio stream PTS and container
     * duration of a local pre-cut/prepared clip so Media3 trim offsets stay sample-accurate.
     */
    suspend fun probeClipTiming(file: File): ClipTimingProbe = withContext(Dispatchers.IO) {
        if (!file.exists() || file.length() == 0L) return@withContext ClipTimingProbe()
        ensureSilentLogcat()
        val info = runCatching {
            FFprobeKit.getMediaInformation(file.absolutePath)?.getMediaInformation()
        }.getOrNull()

        val durationSec = info?.getDuration()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        val streams = info?.getStreams().orEmpty()
        val videoStream = streams.firstOrNull { stream ->
            stream.getType()?.equals("video", ignoreCase = true) == true &&
                (runCatching {
                    stream.getAllProperties()?.optJSONObject("disposition")?.optInt("attached_pic", 0)
                }.getOrNull() ?: 0) != 1
        }
        val audioStream = streams.firstOrNull { it.getType()?.equals("audio", ignoreCase = true) == true }

        var firstVideoPts = videoStream?.getStringProperty("start_time")
            ?.toDoubleOrNull()
            ?.takeIf { it.isFinite() }
        val firstAudioPts = audioStream?.getStringProperty("start_time")
            ?.toDoubleOrNull()
            ?.takeIf { it.isFinite() }

        if (firstVideoPts == null) {
            firstVideoPts = runCatching {
                val pktSession = FFprobeKit.executeWithArguments(
                    arrayOf(
                        "-v", "error",
                        "-select_streams", "v:0",
                        "-read_intervals", "%+#1",
                        "-show_packets",
                        "-show_entries", "packet=pts_time,dts_time",
                        "-of", "compact=p=0",
                        file.absolutePath
                    )
                )
                val out = pktSession.getOutput().orEmpty()
                var ptsVal: Double? = null
                var dtsVal: Double? = null
                for (line in out.lineSequence()) {
                    for (token in line.split('|')) {
                        when {
                            token.startsWith("pts_time=") ->
                                ptsVal = token.removePrefix("pts_time=").trim().toDoubleOrNull()
                            token.startsWith("dts_time=") ->
                                dtsVal = token.removePrefix("dts_time=").trim().toDoubleOrNull()
                        }
                    }
                    if (ptsVal != null || dtsVal != null) break
                }
                (ptsVal ?: dtsVal)?.takeIf { it.isFinite() }
            }.getOrNull()
        }

        ClipTimingProbe(
            firstVideoPtsSec = firstVideoPts ?: 0.0,
            firstAudioPtsSec = firstAudioPts,
            durationSec = durationSec
        )
    }

    private fun extractStreamRotationDegrees(
        stream: com.arthenica.ffmpegkit.StreamInformation,
        context: Context,
        uri: Uri
    ): Int {
        // 1. Check FFprobe `side_data_list` displaymatrix rotation (standard in MP4/MOV/MKV)
        runCatching {
            val sideDataList = stream.getAllProperties()?.optJSONArray("side_data_list")
            if (sideDataList != null) {
                for (i in 0 until sideDataList.length()) {
                    val item = sideDataList.optJSONObject(i) ?: continue
                    if (item.has("rotation")) {
                        val rot = item.optDouble("rotation", Double.NaN)
                        if (rot.isFinite()) return ((kotlin.math.round(rot).toInt() % 360) + 360) % 360
                    }
                }
            }
        }
        // 2. Check legacy stream `tags.rotate`
        runCatching {
            val tagRot = stream.getAllProperties()?.optJSONObject("tags")?.optString("rotate")?.trim()?.toIntOrNull()
            if (tagRot != null) return ((tagRot % 360) + 360) % 360
        }
        // 3. Fallback to Android MediaMetadataRetriever for MOV/MP4 rotation matrix edge cases
        return runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
                    retriever.setDataSource(uri.path)
                } else {
                    val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                    if (pfd != null) {
                        pfd.use { retriever.setDataSource(it.fileDescriptor) }
                    } else {
                        retriever.setDataSource(context, uri)
                    }
                }
                val r = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                ((r % 360) + 360) % 360
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrDefault(0)
    }

    private fun extractStreamBitrateBps(
        stream: com.arthenica.ffmpegkit.StreamInformation,
        containerDurationSec: Double? = null
    ): Long? {
        val direct = stream.getBitrate()?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        if (direct != null) return direct
        return runCatching {
            val props = stream.getAllProperties() ?: return@runCatching null
            val propDirect = props.optString("bit_rate").trim().toLongOrNull()?.takeIf { it > 0L }
                ?: props.optString("max_bit_rate").trim().toLongOrNull()?.takeIf { it > 0L }
            if (propDirect != null) return@runCatching propDirect

            // MKV/WebM files often store exact per-stream bitrate in `tags.BPS`, `tags.BPS-eng`,
            // or `tags.NUMBER_OF_BYTES` + `tags.DURATION`.
            val tags = props.optJSONObject("tags") ?: return@runCatching null
            var numberOfBytes: Long? = null
            var tagDurationSec: Double? = null
            val keys = tags.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                when {
                    key.equals("BPS", ignoreCase = true) || key.startsWith("BPS-", ignoreCase = true) -> {
                        val v = tags.optString(key).trim().toLongOrNull()
                        if (v != null && v > 0L) return@runCatching v
                    }
                    numberOfBytes == null && (key.equals("NUMBER_OF_BYTES", ignoreCase = true) || key.startsWith("NUMBER_OF_BYTES-", ignoreCase = true)) -> {
                        numberOfBytes = tags.optString(key).trim().toLongOrNull()?.takeIf { it > 0L }
                    }
                    tagDurationSec == null && (key.equals("DURATION", ignoreCase = true) || key.startsWith("DURATION-", ignoreCase = true)) -> {
                        tagDurationSec = FfmpegMath.parseTimestampToSeconds(tags.optString(key))?.takeIf { it > 0.2 }
                    }
                }
            }
            val effectiveDur = tagDurationSec ?: containerDurationSec?.takeIf { it > 0.2 }
            if (numberOfBytes != null && effectiveDur != null) {
                val computed = ((numberOfBytes * 8.0) / effectiveDur).toLong()
                if (computed in 8_000L..20_000_000L) return@runCatching computed
            }
            null
        }.getOrNull()
    }

    internal data class ColorMetadataFallback(
        val colorPrimaries: String? = null,
        val colorTransfer: String? = null,
        val colorSpace: String? = null,
        val colorRange: String? = null,
        val hdrMasterDisplay: String? = null,
        val hdrMaxCll: String? = null
    )

    internal fun isMissingOrUnknownColor(raw: String?): Boolean {
        val v = raw?.trim()?.lowercase(Locale.US) ?: return true
        return v.isEmpty() || v == "unknown" || v == "unspecified" || v == "reserved"
    }

    internal fun parseSideDataColorAndHdr(sideDataList: org.json.JSONArray): ColorMetadataFallback {
        var hdrMasterDisplay: String? = null
        var hdrMaxCll: String? = null
        var colorPrimaries: String? = null
        var colorTransfer: String? = null
        var colorSpace: String? = null
        var colorRange: String? = null

        for (i in 0 until sideDataList.length()) {
            val item = sideDataList.optJSONObject(i) ?: continue
            val sdType = item.optString("side_data_type").lowercase(Locale.US)
            if (hdrMasterDisplay == null && sdType.contains("mastering display")) {
                hdrMasterDisplay = FfmpegMath.parseMasteringDisplayToX265(
                    greenXRaw = item.optString("green_x"),
                    greenYRaw = item.optString("green_y"),
                    blueXRaw = item.optString("blue_x"),
                    blueYRaw = item.optString("blue_y"),
                    redXRaw = item.optString("red_x"),
                    redYRaw = item.optString("red_y"),
                    whiteXRaw = item.optString("white_point_x"),
                    whiteYRaw = item.optString("white_point_y"),
                    maxLumRaw = item.optString("max_luminance"),
                    minLumRaw = item.optString("min_luminance")
                )
            } else if (hdrMaxCll == null && sdType.contains("content light level")) {
                val maxContent = item.optInt("max_content", 0)
                val maxAverage = item.optInt("max_average", 0).coerceAtLeast(0)
                if (maxContent > 0) {
                    hdrMaxCll = "$maxContent,$maxAverage"
                }
            } else if (sdType.contains("dovi") || sdType.contains("dolby vision")) {
                val blCompat = item.optInt("dv_bl_signal_compatibility_id", -1)
                when (blCompat) {
                    1 -> {
                        if (colorPrimaries == null) colorPrimaries = "bt2020"
                        if (colorTransfer == null) colorTransfer = "smpte2084"
                        if (colorSpace == null) colorSpace = "bt2020nc"
                        if (colorRange == null) colorRange = "tv"
                    }
                    4 -> {
                        if (colorPrimaries == null) colorPrimaries = "bt2020"
                        if (colorTransfer == null) colorTransfer = "arib-std-b67"
                        if (colorSpace == null) colorSpace = "bt2020nc"
                        if (colorRange == null) colorRange = "tv"
                    }
                }
            } else if (sdType.contains("smpte2094-40")) {
                // HDR10+ dynamic metadata is strictly BT.2020 PQ
                if (colorPrimaries == null) colorPrimaries = "bt2020"
                if (colorTransfer == null) colorTransfer = "smpte2084"
                if (colorSpace == null) colorSpace = "bt2020nc"
                if (colorRange == null) colorRange = "tv"
            } else if (sdType.contains("cuva") || sdType.contains("hdr vivid")) {
                if (colorPrimaries == null) colorPrimaries = "bt2020"
            }
        }
        return ColorMetadataFallback(
            colorPrimaries = colorPrimaries,
            colorTransfer = colorTransfer,
            colorSpace = colorSpace,
            colorRange = colorRange,
            hdrMasterDisplay = hdrMasterDisplay,
            hdrMaxCll = hdrMaxCll
        )
    }

    internal fun parseFrameZeroColorJson(jsonText: String): ColorMetadataFallback? = runCatching {
        if (jsonText.isBlank()) return@runCatching null
        val root = org.json.JSONObject(jsonText)
        val frames = root.optJSONArray("frames") ?: return@runCatching null
        if (frames.length() == 0) return@runCatching null
        val frame = frames.optJSONObject(0) ?: return@runCatching null
        var prim = frame.optString("color_primaries").takeUnless { isMissingOrUnknownColor(it) }
        var trc = frame.optString("color_transfer").takeUnless { isMissingOrUnknownColor(it) }
        var space = frame.optString("color_space").takeUnless { isMissingOrUnknownColor(it) }
        var range = frame.optString("color_range").takeUnless { isMissingOrUnknownColor(it) }
        var masterDisplay: String? = null
        var maxCll: String? = null

        val sdList = frame.optJSONArray("side_data_list")
        if (sdList != null) {
            val sdParsed = parseSideDataColorAndHdr(sdList)
            if (prim == null) prim = sdParsed.colorPrimaries
            if (trc == null) trc = sdParsed.colorTransfer
            if (space == null) space = sdParsed.colorSpace
            if (range == null) range = sdParsed.colorRange
            masterDisplay = sdParsed.hdrMasterDisplay
            maxCll = sdParsed.hdrMaxCll
        }
        if (prim == null && trc == null && space == null && range == null &&
            masterDisplay == null && maxCll == null
        ) {
            null
        } else {
            ColorMetadataFallback(
                colorPrimaries = prim,
                colorTransfer = trc,
                colorSpace = space,
                colorRange = range,
                hdrMasterDisplay = masterDisplay,
                hdrMaxCll = maxCll
            )
        }
    }.getOrNull()

    internal fun mapAndroidColorMetadataToFfmpeg(
        colorStandard: Int?,
        colorTransfer: Int?,
        colorRange: Int?
    ): ColorMetadataFallback? {
        val unwrapped = DirectTranscodeMath.unwrapAndroidColorStandard(colorStandard)
        val prim = when (unwrapped.primaries) {
            DirectTranscodeMath.PRIMARIES_BT709 -> "bt709"
            DirectTranscodeMath.PRIMARIES_BT470M -> "bt470m"
            DirectTranscodeMath.PRIMARIES_BT601_625 -> "bt470bg"
            DirectTranscodeMath.PRIMARIES_BT601_525 -> "smpte170m"
            DirectTranscodeMath.PRIMARIES_FILM -> "film"
            DirectTranscodeMath.PRIMARIES_BT2020 -> "bt2020"
            DirectTranscodeMath.PRIMARIES_RP431 -> "smpte431"
            DirectTranscodeMath.PRIMARIES_EG432 -> "smpte432"
            else -> null
        }
        val space = when (unwrapped.matrix) {
            DirectTranscodeMath.MATRIX_BT709 -> "bt709"
            DirectTranscodeMath.MATRIX_BT470M -> "fcc"
            DirectTranscodeMath.MATRIX_BT601 -> if (unwrapped.primaries == DirectTranscodeMath.PRIMARIES_BT601_625) "bt470bg" else "smpte170m"
            DirectTranscodeMath.MATRIX_SMPTE240M -> "smpte240m"
            DirectTranscodeMath.MATRIX_BT2020 -> "bt2020nc"
            DirectTranscodeMath.MATRIX_BT2020_CONSTANT -> "bt2020c"
            else -> null
        }
        val trc = when (colorTransfer) {
            DirectTranscodeMath.COLOR_TRANSFER_LINEAR -> "linear"
            DirectTranscodeMath.COLOR_TRANSFER_SRGB -> "iec61966-2-1"
            DirectTranscodeMath.COLOR_TRANSFER_SDR_VIDEO -> "bt709"
            DirectTranscodeMath.COLOR_TRANSFER_ST2084 -> "smpte2084"
            DirectTranscodeMath.COLOR_TRANSFER_HLG -> "arib-std-b67"
            else -> null
        }
        val range = when (colorRange) {
            DirectTranscodeMath.COLOR_RANGE_FULL -> "pc"
            DirectTranscodeMath.COLOR_RANGE_LIMITED -> "tv"
            else -> null
        }
        if (prim == null && trc == null && space == null && range == null) return null
        return ColorMetadataFallback(
            colorPrimaries = prim,
            colorTransfer = trc,
            colorSpace = space,
            colorRange = range
        )
    }

    /**
     * Fast single-frame FFprobe fallback for 10-bit/12-bit streams whose container/stream headers
     * report `unknown` colorimetry while frame-0 SEI (e.g. HLG `alternative_transfer_characteristics`,
     * Mastering Display, MaxCLL, Dolby Vision RPU, or HDR10+) carries the true color tags.
     */
    private fun probeVideoColorFromFrameZero(
        context: Context,
        uri: Uri
    ): ColorMetadataFallback? = runCatching {
        ensureSilentLogcat()
        val safPath = resolveInputPath(context, uri)
        val session = FFprobeKit.executeWithArguments(
            arrayOf(
                "-v", "error",
                "-select_streams", "v:0",
                "-read_intervals", "%+#1",
                "-show_frames",
                "-show_entries", "frame=color_space,color_primaries,color_transfer,color_range:frame_side_data",
                "-of", "json",
                safPath
            )
        )
        parseFrameZeroColorJson(session.getOutput().orEmpty())
    }.getOrNull()

    private fun probeVideoColorWithExtractor(
        context: Context,
        uri: Uri
    ): ColorMetadataFallback? {
        val extractor = android.media.MediaExtractor()
        return try {
            if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
                extractor.setDataSource(uri.path!!)
            } else {
                val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                if (pfd != null) {
                    pfd.use { extractor.setDataSource(it.fileDescriptor) }
                } else {
                    extractor.setDataSource(context, uri, null)
                }
            }
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                return mapAndroidColorMetadataToFfmpeg(
                    colorStandard = DirectTranscodeMath.readIntOrNull(fmt, android.media.MediaFormat.KEY_COLOR_STANDARD),
                    colorTransfer = DirectTranscodeMath.readIntOrNull(fmt, android.media.MediaFormat.KEY_COLOR_TRANSFER),
                    colorRange = DirectTranscodeMath.readIntOrNull(fmt, android.media.MediaFormat.KEY_COLOR_RANGE)
                )
            }
            null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun probeAudioChannelsWithExtractor(
        context: Context,
        uri: Uri
    ): Int? {
        val extractor = android.media.MediaExtractor()
        return try {
            if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
                extractor.setDataSource(uri.path!!)
            } else {
                val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                if (pfd != null) {
                    pfd.use { extractor.setDataSource(it.fileDescriptor) }
                } else {
                    extractor.setDataSource(context, uri, null)
                }
            }
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/") && fmt.containsKey(android.media.MediaFormat.KEY_CHANNEL_COUNT)) {
                    val ch = runCatching { fmt.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT) }.getOrNull()
                    if (ch != null && ch > 0) return ch
                }
            }
            null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun probeAudioBitrateWithExtractor(
        context: Context,
        uri: Uri,
        durationSec: Double? = null
    ): Long? {
        val extractor = android.media.MediaExtractor()
        return try {
            if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
                extractor.setDataSource(uri.path!!)
            } else {
                val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                if (pfd != null) {
                    pfd.use { extractor.setDataSource(it.fileDescriptor) }
                } else {
                    extractor.setDataSource(context, uri, null)
                }
            }
            var audioTrackIdx = -1
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    if (audioTrackIdx < 0) audioTrackIdx = i
                    if (fmt.containsKey(android.media.MediaFormat.KEY_BIT_RATE)) {
                        val br = runCatching { fmt.getInteger(android.media.MediaFormat.KEY_BIT_RATE).toLong() }.getOrNull()
                        if (br != null && br > 0L) return br
                    }
                }
            }
            // Fast header-only packet size sampling (~3-8ms, zero decoding) for WebM/MKV Opus & VBR tracks
            // that omit container-level KEY_BIT_RATE.
            if (audioTrackIdx >= 0) {
                extractor.selectTrack(audioTrackIdx)
                val seekPointsUs = if (durationSec != null && durationSec > 24.0) {
                    listOf((durationSec * 0.25 * 1_000_000.0).toLong(), (durationSec * 0.65 * 1_000_000.0).toLong())
                } else {
                    listOf(0L)
                }
                var accumBytes = 0L
                var accumSpanUs = 0L
                val maxPacketsPerWindow = 220
                val maxSpanPerWindowUs = 5_000_000L

                for (seekUs in seekPointsUs) {
                    if (seekUs > 0L) {
                        extractor.seekTo(seekUs, android.media.MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    }
                    var firstPtsUs = -1L
                    var lastPtsUs = -1L
                    var winBytes = 0L
                    var lastSz = 0L
                    var count = 0
                    while (count < maxPacketsPerWindow) {
                        val sz = extractor.sampleSize
                        val pts = extractor.sampleTime
                        if (sz <= 0L || pts < 0L) break
                        if (firstPtsUs < 0L) firstPtsUs = pts
                        if (pts >= lastPtsUs) {
                            lastPtsUs = pts
                            lastSz = sz
                        }
                        winBytes += sz
                        count++
                        if (lastPtsUs - firstPtsUs >= maxSpanPerWindowUs) break
                        if (!extractor.advance()) break
                    }
                    val spanUs = lastPtsUs - firstPtsUs
                    val effectiveBytes = (winBytes - lastSz).coerceAtLeast(0L)
                    if (count >= 8 && spanUs >= 200_000L && effectiveBytes > 0L) {
                        accumBytes += effectiveBytes
                        accumSpanUs += spanUs
                    }
                }
                if (accumSpanUs >= 200_000L && accumBytes > 0L) {
                    val estimatedBps = kotlin.math.round((accumBytes * 8.0 * 1_000_000.0) / accumSpanUs).toLong()
                    if (estimatedBps in 8_000L..20_000_000L) return estimatedBps
                }
            }
            null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Header-only fallback (~15-35ms, zero decoding) via FFprobe packet sizes for containers
     * that Android's MediaExtractor cannot open (e.g. certain MKV/Ogg/Opus/MKA muxes).
     */
    private fun probeAudioBitrateWithFfprobePackets(
        context: Context,
        uri: Uri,
        durationSec: Double?
    ): Long? = runCatching {
        val safPath = resolveInputPath(context, uri)
        val interval = if (durationSec != null && durationSec > 18.0) {
            val startSec = (durationSec * 0.35).toInt().coerceAtLeast(0)
            "${startSec}%+10"
        } else {
            "0%+12"
        }
        val session = FFprobeKit.executeWithArguments(
            arrayOf(
                "-v", "error",
                "-select_streams", "a:0",
                "-read_intervals", interval,
                "-show_packets",
                "-show_entries", "packet=pts_time,dts_time,duration_time,size",
                "-of", "compact=p=0",
                safPath
            )
        )
        FfmpegMath.estimateAudioBitrateBpsFromPackets(session.getOutput().orEmpty())
    }.getOrNull()

    private fun extractStreamFrameCount(stream: com.arthenica.ffmpegkit.StreamInformation): Long? {
        val direct = stream.getStringProperty("nb_frames")?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        if (direct != null) return direct
        return runCatching {
            val tags = stream.getAllProperties()?.optJSONObject("tags") ?: return@runCatching null
            val keys = tags.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key.equals("NUMBER_OF_FRAMES", ignoreCase = true) ||
                    key.startsWith("NUMBER_OF_FRAMES-", ignoreCase = true)
                ) {
                    val v = tags.optString(key).trim().toLongOrNull()
                    if (v != null && v > 0L) return@runCatching v
                }
            }
            null
        }.getOrNull()
    }

    /**
     * Dynamically checks if bundled libx264 and libx265 encoders support yuv420p10le (10-bit).
     * Captures any native initialization failure instead of swallowing it silently.
     */
    suspend fun probeEncoderCapabilities(): EncoderCapabilities = withContext(Dispatchers.IO) {
        cachedCapabilities?.let { return@withContext it }
        try {
            ensureSilentLogcat()
            val x264Session = FFmpegKit.executeWithArguments(arrayOf("-hide_banner", "-h", "encoder=libx264"))
            val x264Out = buildString {
                append(x264Session.getAllLogsAsString().orEmpty())
                append('\n')
                append(x264Session.getOutput().orEmpty())
            }
            val x265Session = FFmpegKit.executeWithArguments(arrayOf("-hide_banner", "-h", "encoder=libx265"))
            val x265Out = buildString {
                append(x265Session.getAllLogsAsString().orEmpty())
                append('\n')
                append(x265Session.getOutput().orEmpty())
            }

            var x265TenBit = x265Out.contains("yuv420p10le")
            if (!x265TenBit) {
                // FFmpeg 9 (`ffmpeg-kit-next`) may print `-h encoder=...` to POSIX stdout instead
                // of av_log. Verify 10-bit libx265 directly via a tiny ~15ms 1-frame null test,
                // ensuring FFmpeg did not auto-downgrade yuv420p10le to yuv420p.
                val testSession = FFmpegKit.executeWithArguments(
                    arrayOf(
                        "-hide_banner",
                        "-loglevel", "warning",
                        "-f", "rawvideo",
                        "-pix_fmt", "yuv420p10le",
                        "-s", "64x64",
                        "-r", "1",
                        "-i", "/dev/zero",
                        "-frames:v", "1",
                        "-c:v", "libx265",
                        "-pix_fmt", "yuv420p10le",
                        "-x265-params", "log-level=warning:pools=1",
                        "-preset", "ultrafast",
                        "-f", "null",
                        "/dev/null"
                    )
                )
                val testLog = buildString {
                    append(testSession.getAllLogsAsString().orEmpty())
                    append('\n')
                    append(testSession.getOutput().orEmpty())
                }
                x265TenBit = ReturnCode.isSuccess(testSession.getReturnCode()) &&
                    !testLog.contains("Incompatible pixel format", ignoreCase = true) &&
                    !testLog.contains("auto-selecting format", ignoreCase = true)
            }

            val assSession = FFmpegKit.executeWithArguments(arrayOf("-hide_banner", "-h", "filter=ass"))
            val assOut = buildString {
                append(assSession.getAllLogsAsString().orEmpty())
                append('\n')
                append(assSession.getOutput().orEmpty())
            }
            val libassSupported = when {
                assOut.contains("Unknown filter", ignoreCase = true) -> false
                assOut.contains("Filter ass", ignoreCase = true) ||
                    assOut.contains("ass AVOptions", ignoreCase = true) ||
                    assOut.contains("fontsdir", ignoreCase = true) -> true
                else -> {
                    val filtersSession = FFmpegKit.executeWithArguments(arrayOf("-hide_banner", "-filters"))
                    val filtersOut = buildString {
                        append(filtersSession.getAllLogsAsString().orEmpty())
                        append('\n')
                        append(filtersSession.getOutput().orEmpty())
                    }
                    when {
                        filtersOut.contains(" ass ") || filtersOut.contains(" subtitles ") -> true
                        filtersOut.isBlank() -> BuildConfig.CUSTOM_ARM64_SIMD_FFMPEG
                        else -> false
                    }
                }
            }

            val zscaleSession = FFmpegKit.executeWithArguments(arrayOf("-hide_banner", "-h", "filter=zscale"))
            val zscaleOut = buildString {
                append(zscaleSession.getAllLogsAsString().orEmpty())
                append('\n')
                append(zscaleSession.getOutput().orEmpty())
            }
            val zscaleSupported = when {
                zscaleOut.contains("Unknown filter", ignoreCase = true) -> false
                zscaleOut.contains("Filter zscale", ignoreCase = true) ||
                    zscaleOut.contains("zscale AVOptions", ignoreCase = true) ||
                    zscaleOut.contains("npl", ignoreCase = true) -> true
                zscaleOut.isBlank() -> BuildConfig.CUSTOM_ARM64_SIMD_FFMPEG
                else -> false
            }

            // Tier 1: `-h filter=libplacebo` (may return empty on FFmpeg 9 due to AV_LOG_STDERR/stdout routing)
            val lpHelpSession = FFmpegKit.executeWithArguments(arrayOf("-hide_banner", "-h", "filter=libplacebo"))
            val lpHelpOut = buildString {
                append(lpHelpSession.getAllLogsAsString().orEmpty())
                append('\n')
                append(lpHelpSession.getOutput().orEmpty())
            }
            var libplaceboCompiled = parseLibplaceboHelpOutput(lpHelpOut)

            // Tier 2: `-buildconf` logs at AV_LOG_INFO in ffmpeg-kit-next opt_common.c (reliable on FFmpeg 9)
            if (libplaceboCompiled == null) {
                val buildconfSession = FFmpegKit.executeWithArguments(arrayOf("-hide_banner", "-buildconf"))
                val buildconfOut = buildString {
                    append(buildconfSession.getAllLogsAsString().orEmpty())
                    append('\n')
                    append(buildconfSession.getOutput().orEmpty())
                }
                libplaceboCompiled = parseLibplaceboBuildconfOutput(buildconfOut)
            }

            // Tier 3: Fall back ONLY to explicit BuildConfig.LIBPLACEBO_BUNDLED (never CUSTOM_ARM64_SIMD_FFMPEG)
            val effectiveLibplaceboCompiled = libplaceboCompiled ?: BuildConfig.LIBPLACEBO_BUNDLED

            // Verify real Android Vulkan ICD + glslang shader compilation via 1-frame 64x64 null smoke test
            // ONLY when libplacebo is actually compiled into this build (0 ms overhead on main/main-test).
            val libplaceboVulkanReady = if (effectiveLibplaceboCompiled) {
                probeLibplaceboVulkanRuntime()
            } else {
                false
            }

            val caps = EncoderCapabilities(
                x264Supports10Bit = x264Out.contains("yuv420p10le"),
                x265Supports10Bit = x265TenBit,
                libassSupportsHardsub = libassSupported,
                zscaleSupportsTonemap = zscaleSupported,
                libplaceboCompiled = effectiveLibplaceboCompiled || libplaceboVulkanReady,
                libplaceboSupportsVulkan = libplaceboVulkanReady && cachedLibplaceboVulkanRuntime != false,
                probed = true
            )
            cachedCapabilities = caps
            caps
        } catch (t: Throwable) {
            if (nativeInitFailure == null) {
                nativeInitFailure = t
            }
            EncoderCapabilities(probed = false)
        }
    }

    /**
     * Parses `ffmpeg -hide_banner -h filter=libplacebo` output.
     * Returns `true` / `false` when conclusive, or `null` when empty/ambiguous (FFmpeg 9 stdout/AV_LOG_STDERR).
     */
    internal fun parseLibplaceboHelpOutput(raw: String): Boolean? {
        if (raw.isBlank()) return null
        if (raw.contains("Unknown filter", ignoreCase = true)) return false
        if (raw.contains("Filter libplacebo", ignoreCase = true) ||
            raw.contains("libplacebo AVOptions", ignoreCase = true) ||
            raw.contains("tonemapping", ignoreCase = true)
        ) {
            return true
        }
        return null
    }

    /**
     * Parses `ffmpeg -hide_banner -buildconf` output (emitted at `AV_LOG_INFO` in ffmpeg-kit-next).
     * Returns `true` when both `--enable-libplacebo` and `--enable-vulkan` are present, `false` when
     * valid configure flags were returned without them, or `null` when output is blank/unrecognized.
     */
    internal fun parseLibplaceboBuildconfOutput(raw: String): Boolean? {
        if (raw.isBlank()) return null
        val hasLibplacebo = raw.contains("--enable-libplacebo")
        val hasVulkan = raw.contains("--enable-vulkan")
        if (hasLibplacebo && hasVulkan) return true
        if (raw.contains("--enable-") || raw.contains("--disable-") || raw.contains("configuration:")) {
            return false
        }
        return null
    }

    /**
     * Verifies real runtime Vulkan ICD + `libplacebo` + `glslang` execution via a single 64x64
     * CPU-frame null test (`ReturnCode.isSuccess` is independent of FFmpeg 9 stdout/av_log behavior,
     * and avoids `hwupload` so mobile GPUs without multi-plane YCbCr Vulkan extensions still succeed).
     * Cached process-wide so the GPU probe runs at most once.
     */
    suspend fun probeLibplaceboVulkanRuntime(): Boolean = withContext(Dispatchers.IO) {
        cachedLibplaceboVulkanRuntime?.let { return@withContext it }
        libplaceboProbeMutex.withLock {
            cachedLibplaceboVulkanRuntime?.let { return@withLock it }
            ensureSilentLogcat()
            val ok = runCatching {
                val session = FFmpegKit.executeWithArguments(
                    arrayOf(
                        "-hide_banner",
                        "-loglevel", "error",
                        "-f", "rawvideo",
                        "-pix_fmt", "yuv420p",
                        "-s", "64x64",
                        "-r", "1",
                        "-i", "/dev/zero",
                        "-frames:v", "1",
                        "-vf", "libplacebo=w=64:h=64:format=yuv420p",
                        "-f", "null",
                        "/dev/null"
                    )
                )
                ReturnCode.isSuccess(session.getReturnCode())
            }.getOrDefault(false)
            cachedLibplaceboVulkanRuntime = ok
            ok
        }
    }

    internal const val LOG_HDR_TONEMAP_LIBPLACEBO = "[HDR→SDR] libplacebo (Vulkan GPU · BT.2390)"
    internal const val LOG_HDR_TONEMAP_ZSCALE = "[HDR→SDR] zscale + hable (CPU)"
    internal const val LOG_HDR_TONEMAP_FALLBACK =
        "[HDR→SDR] Vulkan/libplacebo hatası — zscale + hable (CPU) yedeğine geçiliyor"

    internal const val LOG_GAMUT_MAP_LIBPLACEBO = "[Gamut→BT.709] libplacebo (Vulkan GPU · perceptual)"
    internal const val LOG_GAMUT_MAP_ZSCALE = "[Gamut→BT.709] zscale (CPU)"
    internal const val LOG_GAMUT_MAP_FALLBACK =
        "[Gamut→BT.709] Vulkan/libplacebo hatası — zscale (CPU) yedeğine geçiliyor"

    internal enum class HdrTonemapEngine(
        val terminalLogLine: String?,
        val fallbackLogLine: String? = null
    ) {
        NONE(null, null),
        LIBPLACEBO_VULKAN(LOG_HDR_TONEMAP_LIBPLACEBO, LOG_HDR_TONEMAP_FALLBACK),
        ZSCALE_CPU(LOG_HDR_TONEMAP_ZSCALE, null),
        GAMUT_LIBPLACEBO_VULKAN(LOG_GAMUT_MAP_LIBPLACEBO, LOG_GAMUT_MAP_FALLBACK),
        GAMUT_ZSCALE_CPU(LOG_GAMUT_MAP_ZSCALE, null)
    }

    internal data class HdrTonemapPlan(
        val engine: HdrTonemapEngine,
        val useLibplaceboTonemap: Boolean,
        val enableHdrToSdrTonemap: Boolean,
        val canFallbackToZscale: Boolean
    )

    internal fun resolveHdrTonemapPlan(
        media: MediaInfo,
        config: ModeConfigState,
        capabilities: EncoderCapabilities
    ): HdrTonemapPlan {
        if (config.bitDepth != BitDepthOption.BIT_8 ||
            !FfmpegMath.modeReencodesVideo(config)
        ) {
            return HdrTonemapPlan(
                engine = HdrTonemapEngine.NONE,
                useLibplaceboTonemap = false,
                enableHdrToSdrTonemap = false,
                canFallbackToZscale = false
            )
        }
        if (media.hasExplicitHdrTransfer) {
            return when {
                capabilities.libplaceboSupportsVulkan -> HdrTonemapPlan(
                    engine = HdrTonemapEngine.LIBPLACEBO_VULKAN,
                    useLibplaceboTonemap = true,
                    enableHdrToSdrTonemap = false,
                    canFallbackToZscale = capabilities.zscaleSupportsTonemap
                )
                capabilities.zscaleSupportsTonemap -> HdrTonemapPlan(
                    engine = HdrTonemapEngine.ZSCALE_CPU,
                    useLibplaceboTonemap = false,
                    enableHdrToSdrTonemap = true,
                    canFallbackToZscale = false
                )
                else -> HdrTonemapPlan(
                    engine = HdrTonemapEngine.NONE,
                    useLibplaceboTonemap = false,
                    enableHdrToSdrTonemap = false,
                    canFallbackToZscale = false
                )
            }
        }
        if (FfmpegMath.hasWideGamutSdrSource(media)) {
            return when {
                capabilities.libplaceboSupportsVulkan -> HdrTonemapPlan(
                    engine = HdrTonemapEngine.GAMUT_LIBPLACEBO_VULKAN,
                    useLibplaceboTonemap = true,
                    enableHdrToSdrTonemap = false,
                    canFallbackToZscale = capabilities.zscaleSupportsTonemap
                )
                capabilities.zscaleSupportsTonemap -> HdrTonemapPlan(
                    engine = HdrTonemapEngine.GAMUT_ZSCALE_CPU,
                    useLibplaceboTonemap = false,
                    enableHdrToSdrTonemap = true,
                    canFallbackToZscale = false
                )
                else -> HdrTonemapPlan(
                    engine = HdrTonemapEngine.NONE,
                    useLibplaceboTonemap = false,
                    enableHdrToSdrTonemap = false,
                    canFallbackToZscale = false
                )
            }
        }
        return HdrTonemapPlan(
            engine = HdrTonemapEngine.NONE,
            useLibplaceboTonemap = false,
            enableHdrToSdrTonemap = false,
            canFallbackToZscale = false
        )
    }

    /**
     * Disables Vulkan `libplacebo` for the remainder of the current process after a real-world
     * HDR encode fails with a Vulkan/libplacebo runtime error despite passing the 64x64 probe.
     * Updates both the runtime probe cache and any cached [EncoderCapabilities] snapshot so
     * subsequent jobs immediately route to CPU `zscale + hable` without crashing again.
     */
    fun disableLibplaceboVulkanForSession() {
        cachedLibplaceboVulkanRuntime = false
        cachedCapabilities?.let { prev ->
            if (prev.libplaceboSupportsVulkan) {
                cachedCapabilities = prev.copy(libplaceboSupportsVulkan = false)
            }
        }
    }

    internal fun seedLibplaceboCacheForTest(
        capabilities: EncoderCapabilities?,
        vulkanRuntime: Boolean?
    ) {
        cachedCapabilities = capabilities
        cachedLibplaceboVulkanRuntime = vulkanRuntime
    }

    internal fun getCachedCapabilitiesForTest(): EncoderCapabilities? = cachedCapabilities

    internal fun getCachedLibplaceboVulkanRuntimeForTest(): Boolean? = cachedLibplaceboVulkanRuntime

    private val LIBPLACEBO_VULKAN_ERROR_MARKERS = listOf(
        "libplacebo",
        "vulkan",
        "vkcreatedevice",
        "vkcreateinstance",
        "vk_error_",
        "vkqueue",
        "vkallocate",
        "vkmapmemory",
        "vksubmit",
        "failed creating vulkan device",
        "found no suitable device",
        "pl_vulkan",
        "pl_gpu",
        "pl_renderer",
        "pl_dispatch",
        "pl_shader",
        "glslang",
        "shaderc",
        "spir-v",
        "spirv"
    )

    internal fun isRemoteWorkerDisconnectedFailure(result: FfmpegStepResult): Boolean {
        if (result.success || result.cancelled) return false
        return result.rawOutput.contains("Encoder worker process disconnected", ignoreCase = true) ||
            result.logs.any { it.contains("Encoder worker process disconnected", ignoreCase = true) }
    }

    /**
     * Detects runtime Vulkan / `libplacebo` / shader-compiler failures (including `:encoder`
     * worker disconnects caused by buggy mobile Vulkan ICDs) so software HDR->SDR jobs can
     * transparently fall back to CPU `zscale + hable` without masking unrelated I/O or mux errors.
     */
    internal fun isLibplaceboVulkanFailure(result: FfmpegStepResult): Boolean {
        if (result.success || result.cancelled) return false
        val combined = buildString {
            append(result.rawOutput)
            if (result.logs.isNotEmpty()) {
                append('\n')
                result.logs.forEach {
                    append(it)
                    append('\n')
                }
            }
        }
        if (combined.isBlank()) return false
        val lower = combined.lowercase(Locale.US)
        if (lower.contains("no space left on device") || lower.contains("enospc")) {
            return false
        }
        if (isRemoteWorkerDisconnectedFailure(result)) {
            return true
        }
        return LIBPLACEBO_VULKAN_ERROR_MARKERS.any { marker -> lower.contains(marker) }
    }

    data class LoadedExternalSubtitle(
        val fileName: String,
        val cues: List<SubtitleCue>
    )

    data class PreparedSubtitleWork(
        val subtitleFile: File,
        val fontsDir: File?
    )

    /**
     * Reads and parses an external `.srt`, `.ass`, `.ssa`, or `.vtt` file picked via SAF with
     * automatic UTF-8 / BOM / Turkish Windows-1254 decoding (capped at 10 MB safety limit).
     */
    suspend fun readExternalSubtitleFile(
        context: Context,
        uri: Uri
    ): LoadedExternalSubtitle = withContext(Dispatchers.IO) {
        val (displayName, _) = queryFileNameAndSize(context, uri)
        val safeName = displayName.ifBlank { "subtitles.srt" }
        val maxBytes = 10 * 1024 * 1024
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(chunk)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalArgumentException("Subtitle file exceeds 10 MB limit")
                }
                buf.write(chunk, 0, n)
            }
            buf.toByteArray()
        } ?: throw IllegalStateException(AppLanguageController.currentStrings().errSafReadFailed)
        val decoded = SubtitleParser.decodeBytesSmart(bytes)
        LoadedExternalSubtitle(
            fileName = safeName,
            cues = SubtitleParser.parse(decoded)
        )
    }

    /**
     * Extracts a single embedded text subtitle track (`0:s:<subtitleStreamIndex>`) directly from
     * a video via zero-copy SAF without copying the video, parses it into editable [SubtitleCue]s,
     * and deletes its temporary output file immediately.
     */
    suspend fun extractEmbeddedSubtitleCues(
        context: Context,
        uri: Uri,
        subtitleStreamIndex: Int
    ): List<SubtitleCue> = withContext(Dispatchers.IO) {
        ensureSilentLogcat()
        val tempFile = File(context.cacheDir, "fflab_sub_extract_${System.currentTimeMillis()}.srt")
        try {
            val safPath = resolveInputPath(context, uri)
            val session = FFmpegKit.executeWithArguments(
                arrayOf(
                    "-y",
                    "-i", safPath,
                    "-map", "0:s:$subtitleStreamIndex",
                    "-c:s", "srt",
                    tempFile.absolutePath
                )
            )
            if (ReturnCode.isSuccess(session.getReturnCode()) && tempFile.exists() && tempFile.length() > 0L) {
                val text = SubtitleParser.decodeBytesSmart(tempFile.readBytes())
                return@withContext SubtitleParser.parse(text)
            }
            // Fallback to WebVTT extraction if SRT encoder rejects exotic text stream
            val vttFile = File(context.cacheDir, "fflab_sub_extract_${System.currentTimeMillis()}.vtt")
            try {
                val safPath2 = resolveInputPath(context, uri)
                val vttSession = FFmpegKit.executeWithArguments(
                    arrayOf(
                        "-y",
                        "-i", safPath2,
                        "-map", "0:s:$subtitleStreamIndex",
                        "-c:s", "webvtt",
                        vttFile.absolutePath
                    )
                )
                if (ReturnCode.isSuccess(vttSession.getReturnCode()) && vttFile.exists() && vttFile.length() > 0L) {
                    val text = SubtitleParser.decodeBytesSmart(vttFile.readBytes())
                    return@withContext SubtitleParser.parse(text)
                }
            } finally {
                runCatching { vttFile.delete() }
            }
            emptyList()
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    /**
     * Resolves the ordered fontconfig directory search list for FFmpeg `libass` hardsubbing:
     * 1) App's extracted bundled subtitle fonts ([fontsDir]) FIRST so selected typography always wins.
     * 2) Readable Android system font directories (`/system/fonts`, `/product/fonts`, `/system/font`)
     *    as automatic character-level fallback for Arabic, Persian, Chinese, Japanese, Korean, Hindi,
     *    Thai, and Hebrew via `fontconfig` + `HarfBuzz` + `FriBidi` (zero extra APK bloat).
     */
    internal fun resolveLibassFontDirectories(
        fontsDir: File,
        candidateSystemDirs: List<String> = listOf("/system/fonts", "/product/fonts", "/system/font")
    ): List<String> = buildList {
        add(fontsDir.absolutePath)
        for (dirPath in candidateSystemDirs) {
            val dir = File(dirPath)
            if (dir.isDirectory && dir.canRead() && !contains(dir.absolutePath)) {
                add(dir.absolutePath)
            }
        }
    }

    /**
     * Materializes the user's edited cues into `workDir` (`subtitles.srt` for Softsub, or
     * `subtitles.ass` + bundled full-UTF-8 TTF fonts in `workDir/fonts` + fontconfig registration
     * for Hardsub libass rendering).
     */
    fun prepareSubtitleWorkFiles(
        context: Context,
        workDir: File,
        config: ModeConfigState,
        media: MediaInfo
    ): PreparedSubtitleWork {
        return when (config.subtitleEmbedMode) {
            SubtitleEmbedMode.SOFTSUB -> {
                val srtFile = File(workDir, "subtitles.srt")
                srtFile.writeText(SubtitleParser.toSrt(config.subtitleCues), Charsets.UTF_8)
                PreparedSubtitleWork(subtitleFile = srtFile, fontsDir = null)
            }
            SubtitleEmbedMode.HARDSUB -> {
                val fontsDir = File(workDir, "fonts").apply { mkdirs() }
                for (fontOpt in SubtitleFontOption.entries) {
                    val dest = File(fontsDir, fontOpt.assetFileName)
                    if (!dest.exists()) {
                        runCatching {
                            context.assets.open(fontOpt.assetPath).use { input ->
                                dest.outputStream().use { out -> input.copyTo(out) }
                            }
                        }
                    }
                }
                val fontMap: Map<String?, String?> = buildMap {
                    for (opt in SubtitleFontOption.entries) {
                        put(opt.assFontName, opt.assFontName)
                    }
                }
                val fontDirs = resolveLibassFontDirectories(fontsDir)
                runCatching {
                    FFmpegKitConfig.setFontDirectoryList(
                        context,
                        fontDirs,
                        fontMap
                    )
                }
                val assFile = File(workDir, "subtitles.ass")
                val assText = SubtitleParser.toAss(
                    cues = config.subtitleCues,
                    font = config.subtitleFont,
                    fontSize = config.subtitleFontSize,
                    videoWidth = media.width,
                    videoHeight = media.height
                )
                assFile.writeText(assText, Charsets.UTF_8)
                PreparedSubtitleWork(subtitleFile = assFile, fontsDir = fontsDir)
            }
        }
    }

    /**
     * Scans packet headers without decoding frames to find prev/next/nearby keyframes in
     * milliseconds. Uses a generous [-30s, +35s] window and adaptively widens to [-75s, +80s]
     * for ultra-sparse GOP videos so the user always sees both previous and next keyframe options.
     */
    suspend fun scanKeyframes(
        context: Context,
        uri: Uri,
        targetSec: Double,
        isStart: Boolean,
        durationSec: Double? = null
    ): KeyframePointResult = withContext(Dispatchers.IO) {
        suspend fun runWindowScan(backSec: Int, forwardSec: Int): KeyframePointResult {
            val seekS = (targetSec.toInt() - backSec).coerceAtLeast(0)
            val readSpan = (targetSec.toInt() + forwardSec - seekS).coerceAtLeast(backSec + forwardSec)
            val safPath = resolveInputPath(context, uri)
            val args = arrayOf(
                "-v", "error",
                "-select_streams", "v:0",
                "-read_intervals", "${seekS}%+${readSpan}",
                "-show_packets",
                "-show_entries", "packet=pts_time,dts_time,flags",
                "-of", "compact=p=0",
                safPath
            )
            val session = FFprobeKit.executeWithArguments(args)
            val output = session.getOutput().orEmpty()
            return FfmpegMath.parseKeyframePackets(output, targetSec, isStart)
        }

        val initial = runWindowScan(backSec = 30, forwardSec = 35)
        val missingPrev = initial.prevKf == null && targetSec > 1.0
        val hasStrictlyAfter = initial.nearbyKeyframes.any { it > targetSec + 0.05 }
        val farFromEnd = durationSec == null || targetSec < durationSec - 2.0
        val missingNext = (initial.nextKf == null || !hasStrictlyAfter) && farFromEnd

        if (missingPrev || missingNext) {
            runWindowScan(backSec = 75, forwardSec = 80)
        } else {
            initial
        }
    }

    /**
     * Extracts a lightweight square-ready preview thumbnail at [timeSec] using Android's native
     * [MediaMetadataRetriever] first (15-40ms on gallery MP4/MOV), falling back to a single-frame
     * FFmpeg seek for exotic containers like MKV/10-bit HEVC.
     */
    suspend fun extractPreviewFrame(
        context: Context,
        uri: Uri,
        timeSec: Double,
        durationSec: Double?
    ): Bitmap? = withContext(Dispatchers.IO) {
        val maxSec = durationSec?.let { (it - 0.25).coerceAtLeast(0.0) }
        val clampedSec = when {
            maxSec != null -> timeSec.coerceIn(0.0, maxSec)
            else -> timeSec.coerceAtLeast(0.0)
        }
        val timeUs = (clampedSec * 1_000_000.0).toLong().coerceAtLeast(0L)
        val backoffTimeUs = ((clampedSec - 1.0).coerceAtLeast(0.0) * 1_000_000.0).toLong()

        fun decodeWithRetriever(retriever: MediaMetadataRetriever, targetUs: Long): Bitmap? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST, 480, 480)
                    ?: retriever.getScaledFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_PREVIOUS_SYNC, 480, 480)
                    ?: retriever.getScaledFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480)
            } else {
                retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_PREVIOUS_SYNC)
                    ?: retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        }

        // 1) Fast hardware-backed MediaMetadataRetriever via ParcelFileDescriptor (most reliable on Android 14-16 Photo Picker & SAF)
        val retrieverBitmap = runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                val pfd = if (!uri.scheme.equals("file", ignoreCase = true)) {
                    runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                } else {
                    null
                }
                if (pfd != null) {
                    pfd.use { fd ->
                        retriever.setDataSource(fd.fileDescriptor)
                        decodeWithRetriever(retriever, timeUs)
                            ?: if (backoffTimeUs < timeUs) decodeWithRetriever(retriever, backoffTimeUs) else null
                    }
                } else {
                    retriever.setDataSource(context, uri)
                    decodeWithRetriever(retriever, timeUs)
                        ?: if (backoffTimeUs < timeUs) decodeWithRetriever(retriever, backoffTimeUs) else null
                }
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrNull()

        if (retrieverBitmap != null) return@withContext retrieverBitmap

        // 2) Fallback: serialized single-frame FFmpeg extract for MKV / HEVC 10-bit / exotic codecs
        previewFallbackMutex.withLock {
            suspend fun runFfmpegThumb(sec: Double): Bitmap? = runCatching {
                ensureSilentLogcat()
                val tmpFile = File(context.cacheDir, "fflab_thumb_${System.nanoTime()}.jpg")
                try {
                    val safPath = resolveInputPath(context, uri)
                    val ts = String.format(Locale.US, "%.3f", sec)
                    val session = FFmpegKit.executeWithArguments(
                        arrayOf(
                            "-hide_banner",
                            "-loglevel", "error",
                            "-ss", ts,
                            "-i", safPath,
                            "-an", "-sn", "-dn",
                            "-frames:v", "1",
                            "-vf", "scale='min(480,iw)':-2",
                            "-q:v", "4",
                            "-y", tmpFile.absolutePath
                        )
                    )
                    if (ReturnCode.isSuccess(session.getReturnCode()) && tmpFile.isFile && tmpFile.length() > 0L) {
                        BitmapFactory.decodeFile(tmpFile.absolutePath)
                    } else {
                        null
                    }
                } finally {
                    runCatching { tmpFile.delete() }
                }
            }.getOrNull()

            runFfmpegThumb(clampedSec)
                ?: if (clampedSec > 1.0) runFfmpegThumb((clampedSec - 1.0).coerceAtLeast(0.0)) else null
        }
    }

    private val systemFontsRegistered = AtomicBoolean(false)

    private fun ensureSystemFontsForFilterIfNeeded(context: Context?, args: List<String>) {
        if (context == null || systemFontsRegistered.get()) return
        val needsFontconfig = args.any { arg ->
            val lower = arg.lowercase(Locale.US)
            lower.contains("drawtext") ||
                lower.contains("subtitles=") ||
                lower.contains("ass=")
        }
        if (!needsFontconfig) return
        if (systemFontsRegistered.compareAndSet(false, true)) {
            runCatching {
                FFmpegKitConfig.setFontDirectoryList(
                    context.applicationContext,
                    listOf("/system/fonts"),
                    emptyMap()
                )
            }
        }
    }

    /**
     * Runs a single FFmpeg command asynchronously with real-time progress callbacks and full
     * coroutine cancellation support. Uses `-loglevel warning` and filters noisy lines so the
     * terminal stays silent during normal encoding (zero UI/CPU waste) and only reports real
     * errors or important warnings.
     */
    suspend fun executeStep(
        args: List<String>,
        expectedDurationSec: Double?,
        onProgress: (currentSec: Double, percent: Int?, speed: String, sizeKb: Long) -> Unit,
        onLogLine: (String) -> Unit,
        captureRawOutput: Boolean = false,
        isInfoQuery: Boolean = false,
        context: Context? = null
    ): FfmpegStepResult = suspendCancellableCoroutine { cont ->
        ensureSilentLogcat()
        ensureSystemFontsForFilterIfNeeded(context, args)
        val logsBuffer = mutableListOf<String>()
        val logLineAssembler = FfmpegLogLineAssembler()
        val progressTracker = MonotonicFfmpegProgressTracker(expectedDurationSec)
        var lastStatsEmitMs = 0L

        fun emitAssembledLine(rawLine: String) {
            if (!isInfoQuery && isFastDropProgressLine(rawLine)) return
            val msg = rawLine.trim()
            if (!isInfoQuery && !isImportantLogLine(msg)) return
            if (msg.isBlank()) return
            var added = false
            synchronized(logsBuffer) {
                if (logsBuffer.lastOrNull() != msg) {
                    if (logsBuffer.size >= 80) logsBuffer.removeAt(0)
                    logsBuffer.add(msg)
                    added = true
                }
            }
            if (added) {
                onLogLine(msg)
            }
        }

        val hasExplicitLogLevel = args.any { it.equals("-loglevel", ignoreCase = true) || it.equals("-v", ignoreCase = true) }
        val hasHideBanner = args.any { it.equals("-hide_banner", ignoreCase = true) }
        val isVersionOrBuildQuery = args.any {
            it.equals("-version", ignoreCase = true) ||
                it.equals("-buildconf", ignoreCase = true) ||
                it.equals("-L", ignoreCase = false) ||
                it.equals("-license", ignoreCase = true)
        }
        val hasVideoFilter = args.any {
            it == "-vf" || it == "-filter:v" || it == "-filter_complex" || it == "-lavfi"
        }
        val hasStatsPeriod = args.any { it.equals("-stats_period", ignoreCase = true) }
        val fullArgs = buildList {
            if (isInfoQuery) {
                if (!hasHideBanner && !isVersionOrBuildQuery) {
                    add("-hide_banner")
                }
                addAll(args)
            } else {
                if (!hasHideBanner) {
                    add("-hide_banner")
                }
                if (!hasExplicitLogLevel) {
                    add("-loglevel")
                    add(if (captureRawOutput) "info" else "warning")
                }
                add("-stats")
                if (!hasStatsPeriod) {
                    add("-stats_period")
                    add("0.5")
                }
                if (hasVideoFilter && !args.contains("-filter_threads")) {
                    add("-filter_threads")
                    add("0")
                }
                addAll(args)
            }
        }.toTypedArray()

        val sessionDone = CompletableDeferred<Unit>()
        activeSessionCompletion.getAndSet(sessionDone)?.complete(Unit)

        // When the user explicitly requests higher verbosity (e.g. `-v verbose` or `-loglevel debug`
        // in Custom Command mode), raise FFmpegKitConfig's Java-side log filter temporarily so
        // VERBOSE/DEBUG lines (like libx264 `options: ... threads=XX`) are not silently dropped.
        val requestedExplicitLevel = parseExplicitFfmpegLogLevel(args)
        val previousLogLevel: Level? = if (requestedExplicitLevel != null) {
            runCatching {
                val cur = FFmpegKitConfig.getLogLevel()
                if (requestedExplicitLevel.value > cur.value) {
                    FFmpegKitConfig.setLogLevel(requestedExplicitLevel)
                    cur
                } else {
                    null
                }
            }.getOrNull()
        } else {
            null
        }
        val logLevelRestored = AtomicBoolean(false)
        fun restoreLogLevelIfNeeded() {
            if (previousLogLevel != null && logLevelRestored.compareAndSet(false, true)) {
                runCatching { FFmpegKitConfig.setLogLevel(previousLogLevel) }
            }
        }

        val session = try {
            FFmpegKit.executeWithArgumentsAsync(
                fullArgs,
                { completedSession ->
                    restoreLogLevelIfNeeded()
                    val trailingLine = synchronized(logLineAssembler) { logLineAssembler.flush() }
                    if (trailingLine != null) {
                        emitAssembledLine(trailingLine)
                    }
                    sessionDone.complete(Unit)
                    activeSessionCompletion.compareAndSet(sessionDone, null)
                    val rc = completedSession.getReturnCode()
                    val isSuccess = ReturnCode.isSuccess(rc)
                    val isCancelled = ReturnCode.isCancel(rc)
                    val codeVal = rc?.value ?: -1
                    val rawOut = if (isInfoQuery) {
                        val combined = completedSession.getOutput().orEmpty().trim()
                            .ifBlank { completedSession.getAllLogsAsString().orEmpty().trim() }
                        if (combined.length > 24_000) {
                            combined.take(24_000).trimEnd() + "\n... [truncated] ..."
                        } else {
                            combined
                        }
                    } else if (!isSuccess || captureRawOutput) {
                        sanitizeRawFfmpegOutput(completedSession.getAllLogsAsString().orEmpty())
                    } else {
                        ""
                    }
                    if (cont.isActive) {
                        cont.resume(
                            FfmpegStepResult(
                                success = isSuccess,
                                cancelled = isCancelled,
                                returnCode = codeVal,
                                logs = synchronized(logsBuffer) { logsBuffer.toList() },
                                rawOutput = rawOut
                            )
                        )
                    }
                },
                { log ->
                    val raw = log?.message ?: return@executeWithArgumentsAsync
                    val completedLines = synchronized(logLineAssembler) {
                        logLineAssembler.append(raw)
                    }
                    if (completedLines.isEmpty()) return@executeWithArgumentsAsync
                    for (line in completedLines) {
                        emitAssembledLine(line)
                    }
                },
                { stats ->
                    if (stats != null) {
                        val nowMs = SystemClock.elapsedRealtime()
                        val snapshot = progressTracker.update(
                            rawTimeMs = stats.time,
                            rawSpeed = stats.speed,
                            rawSizeBytes = stats.size
                        )
                        if (lastStatsEmitMs != 0L && snapshot.percent != 100 && nowMs - lastStatsEmitMs < 400L) {
                            return@executeWithArgumentsAsync
                        }
                        lastStatsEmitMs = nowMs
                        onProgress(snapshot.currentSec, snapshot.percent, snapshot.speed, snapshot.sizeKb)
                    }
                },
                ffmpegExecutionExecutor
            )
        } catch (t: Throwable) {
            restoreLogLevelIfNeeded()
            sessionDone.complete(Unit)
            activeSessionCompletion.compareAndSet(sessionDone, null)
            throw t
        }

        cont.invokeOnCancellation {
            runCatching { FFmpegKit.cancel(session.getSessionId()) }
        }
    }

    /**
     * Executes a native `ffprobe` command via bundled FFprobeKit without injecting FFmpeg-only
     * flags (`-stats`, `-filter_threads`), returning both exit status and the exact raw output.
     */
    suspend fun executeProbeStep(
        args: List<String>,
        onLogLine: (String) -> Unit
    ): FfmpegStepResult = withContext(Dispatchers.IO) {
        ensureSilentLogcat()
        val hasBannerOrVerbosity = args.any {
            it.equals("-hide_banner", ignoreCase = true) ||
                it.equals("-v", ignoreCase = true) ||
                it.equals("-loglevel", ignoreCase = true)
        }
        val fullArgs = buildList {
            if (!hasBannerOrVerbosity) {
                add("-hide_banner")
            }
            addAll(args)
        }.toTypedArray()

        val session = FFprobeKit.executeWithArguments(fullArgs)
        val rc = session.getReturnCode()
        val isSuccess = ReturnCode.isSuccess(rc)
        val isCancelled = ReturnCode.isCancel(rc)
        val codeVal = rc?.value ?: -1

        val rawOut = session.getOutput().orEmpty().trim()
            .ifBlank { session.getAllLogsAsString().orEmpty().trim() }
            .let { if (it.length > 24_000) it.takeLast(24_000) else it }

        val lines = rawOut.lineSequence()
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .take(120)
            .toList()
        lines.forEach { onLogLine(it) }

        FfmpegStepResult(
            success = isSuccess,
            cancelled = isCancelled,
            returnCode = codeVal,
            logs = lines,
            rawOutput = rawOut
        )
    }

    /**
     * Parses an explicit FFmpeg `-v` / `-loglevel` flag (e.g. `verbose`, `debug`, `48`,
     * `repeat+verbose`, `level+debug`) into the corresponding [Level], or `null` when absent.
     */
    internal fun parseExplicitFfmpegLogLevel(args: List<String>): Level? {
        var rawSpec: String? = null
        var i = 0
        while (i < args.size) {
            val tok = args[i]
            if ((tok.equals("-v", ignoreCase = true) || tok.equals("-loglevel", ignoreCase = true)) && i + 1 < args.size) {
                rawSpec = args[i + 1]
                i += 2
                continue
            }
            i++
        }
        val spec = rawSpec?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val baseToken = spec.split('+').lastOrNull()?.trim()?.lowercase(Locale.US).orEmpty()
        if (baseToken.isEmpty()) return null
        baseToken.toIntOrNull()?.let { numeric ->
            return when {
                numeric <= Level.AV_LOG_QUIET.value -> Level.AV_LOG_QUIET
                numeric <= Level.AV_LOG_PANIC.value -> Level.AV_LOG_PANIC
                numeric <= Level.AV_LOG_FATAL.value -> Level.AV_LOG_FATAL
                numeric <= Level.AV_LOG_ERROR.value -> Level.AV_LOG_ERROR
                numeric <= Level.AV_LOG_WARNING.value -> Level.AV_LOG_WARNING
                numeric <= Level.AV_LOG_INFO.value -> Level.AV_LOG_INFO
                numeric <= Level.AV_LOG_VERBOSE.value -> Level.AV_LOG_VERBOSE
                numeric <= Level.AV_LOG_DEBUG.value -> Level.AV_LOG_DEBUG
                else -> Level.AV_LOG_TRACE
            }
        }
        return when (baseToken) {
            "quiet" -> Level.AV_LOG_QUIET
            "panic" -> Level.AV_LOG_PANIC
            "fatal" -> Level.AV_LOG_FATAL
            "error" -> Level.AV_LOG_ERROR
            "warning" -> Level.AV_LOG_WARNING
            "info" -> Level.AV_LOG_INFO
            "verbose" -> Level.AV_LOG_VERBOSE
            "debug" -> Level.AV_LOG_DEBUG
            "trace" -> Level.AV_LOG_TRACE
            else -> null
        }
    }

    internal fun sanitizeRawFfmpegOutput(raw: String, maxChars: Int = 16_000): String {
        if (raw.isBlank()) return ""
        val filtered = raw.lineSequence()
            .map { it.trimEnd() }
            .filter { line ->
                val lower = line.trimStart().lowercase(Locale.US)
                line.isNotBlank() && !lower.startsWith("frame=") && !lower.startsWith("size=")
            }
            .joinToString("\n")
            .trim()
        val result = filtered.ifBlank { raw.trim() }
        if (result.length <= maxChars) return result
        val headLen = ((maxChars * 5) / 16).coerceAtLeast(1)
        val tailLen = (maxChars - headLen).coerceAtLeast(1)
        return result.take(headLen).trimEnd() + "\n... [truncated] ...\n" + result.takeLast(tailLen).trimStart()
    }

    internal fun isFastDropProgressLine(raw: String): Boolean {
        var idx = 0
        val len = raw.length
        while (idx < len && raw[idx] <= ' ') idx++
        if (idx >= len) return true
        return raw.regionMatches(idx, "frame=", 0, 6, ignoreCase = true) ||
            raw.regionMatches(idx, "size=", 0, 5, ignoreCase = true)
    }

    private fun isImportantLogLine(line: String): Boolean {
        if (line.isBlank()) return false
        val lower = line.lowercase(Locale.US)
        // Drop continuous progress/stats lines and noisy benign filter/muxer warnings
        if (lower.startsWith("frame=") || lower.startsWith("size=")) return false
        if (lower.contains("changing video frame properties")) return false
        if (lower.contains("filter context - w:")) return false
        if (lower.contains("past duration") && lower.contains("too large")) return false
        if (lower.contains("deprecated pixel format")) return false
        if (lower.contains("non-monotonous dts")) return false
        if (lower.contains("more than 1000 frames duplicated")) return false
        return true
    }

    private fun queryFileNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
            val file = File(uri.path!!)
            return file.name to file.length()
        }
        var name = ""
        var size = 0L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx).orEmpty()
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        if (name.isBlank()) {
            name = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "video.mp4" } ?: "video.mp4"
        }
        return name to size
    }
}
