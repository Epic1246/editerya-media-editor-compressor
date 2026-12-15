package com.editerya.service

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import com.arthenica.ffmpegkit.FFmpegKit
import com.editerya.data.FfmpegEngine
import com.editerya.data.FfmpegStepResult
import com.editerya.data.HybridGpuPipeConfig
import com.editerya.data.HybridGpuPipeFeeder
import com.editerya.data.HybridGpuPipeResult
import com.editerya.domain.AppLanguageController
import com.editerya.domain.LiveCpuStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Result of executing a software FFmpeg step inside the isolated `:encoder` process, including
 * optional `-benchmark`-only `[BenchDiag]` snapshots captured directly inside `:encoder`.
 */
internal data class RemoteFfmpegExecutionOutcome(
    val result: FfmpegStepResult,
    val earlyBenchDiag: String? = null,
    val lateBenchDiag: String? = null
)

/**
 * Isolated headless FFmpeg worker service running in `android:process=":encoder"`.
 *
 * Why this process separation matters (especially on aggressive OEM Android schedulers):
 * - Foreground UI Activity processes can be moved into restricted cpuset groups (such as
 *   `/game` or a 3-core affinity clamp) whenever sustained heavy CPU load runs inside the
 *   Activity PID, even under normal thermal conditions.
 * - A headless worker process (`:encoder`, no Activity / Window / RenderThread) bound with
 *   `BIND_AUTO_CREATE | BIND_IMPORTANT` runs in `cpuset=/vip` (`0-7`, all 8 physical cores
 *   unlocked) — matching Termux's separate UI (`cpuset=/vip`) + `ffmpeg` (`cpuset=/top-app`) split.
 * - Shares the exact same Linux UID and app storage/URI permissions as the main process, so zero-copy
 *   `ffkitsaf:` FDs (256 KB buffer) are opened directly inside `:encoder` with zero file copying.
 */
class RemoteFfmpegWorkerService : Service() {

    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var cpuBooster: CpuPerformanceBooster
    private var ipcThread: HandlerThread? = null
    private var serviceMessenger: Messenger? = null
    private val activeStepJob = AtomicReference<Job?>(null)
    private val activeRequestId = AtomicInteger(0)
    private val activePipeCancelFlag = AtomicReference<AtomicBoolean?>(null)
    private val activePipeReadPfd = AtomicReference<android.os.ParcelFileDescriptor?>(null)

    override fun onCreate() {
        super.onCreate()
        AppLanguageController.init(applicationContext)
        cpuBooster = CpuPerformanceBooster(applicationContext)
        val thread = HandlerThread("fflab-remote-ffmpeg-ipc").apply { start() }
        ipcThread = thread
        serviceMessenger = Messenger(IncomingHandler(thread.looper))
    }

    override fun onBind(intent: Intent?): IBinder? = serviceMessenger?.binder

    override fun onDestroy() {
        cancelRunningStep()
        runCatching { cpuBooster.stop() }
        runCatching { workerScope.cancel() }
        runCatching { ipcThread?.quitSafely() }
        ipcThread = null
        serviceMessenger = null
        super.onDestroy()
    }

    private fun cancelRunningStep() {
        activeRequestId.set(0)
        activePipeCancelFlag.getAndSet(null)?.set(true)
        runCatching { activePipeReadPfd.getAndSet(null)?.close() }
        runCatching { FFmpegKit.cancel() }
        activeStepJob.getAndSet(null)?.cancel()
    }

    private inner class IncomingHandler(looper: Looper) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            val replyTo = msg.replyTo
            val requestId = msg.arg1
            when (msg.what) {
                MSG_EXECUTE_STEP -> {
                    if (replyTo == null) return
                    val data = msg.data ?: Bundle.EMPTY
                    val rawArgs = data.getStringArrayList(KEY_ARGS) ?: arrayListOf()
                    val placeholder = data.getString(KEY_INPUT_PLACEHOLDER).orEmpty()
                    val inputUriStr = data.getString(KEY_INPUT_URI).orEmpty()
                    val expectedDurRaw = data.getDouble(KEY_EXPECTED_DUR_SEC, -1.0)
                    val expectedDurSec = expectedDurRaw.takeIf { it > 0.0 }
                    val captureRawOutput = data.getBoolean(KEY_CAPTURE_RAW_OUTPUT, false)
                    val wantsBenchDiag = data.getBoolean(KEY_WANTS_BENCH_DIAG, false)
                    val isInfoQuery = data.getBoolean(KEY_IS_INFO_QUERY, false)
                    val hybridPipePlaceholder = data.getString(KEY_HYBRID_PIPE_PLACEHOLDER).orEmpty()
                    val hybridPipeConfig = unpackHybridPipeConfig(data)
                    launchRemoteFfmpegStep(
                        requestId = requestId,
                        replyTo = replyTo,
                        rawArgs = rawArgs,
                        inputPlaceholder = placeholder,
                        inputUriString = inputUriStr,
                        expectedDurationSec = expectedDurSec,
                        captureRawOutput = captureRawOutput,
                        wantsBenchDiag = wantsBenchDiag,
                        isInfoQuery = isInfoQuery,
                        hybridPipePlaceholder = hybridPipePlaceholder,
                        hybridPipeConfig = hybridPipeConfig
                    )
                }
                MSG_CANCEL -> {
                    if (requestId == 0 || activeRequestId.get() == requestId) {
                        cancelRunningStep()
                    }
                }
                MSG_QUERY_LIVE_CPU -> {
                    if (replyTo == null) return
                    val liveCpu = runCatching {
                        cpuBooster.sampleLiveCpuStatusCached(force = true)
                    }.getOrNull()
                    val reply = Message.obtain(null, MSG_QUERY_LIVE_CPU_REPLY, requestId, 0).apply {
                        data = Bundle().also { bundle ->
                            if (liveCpu != null) packLiveCpuStatus(bundle, liveCpu)
                        }
                    }
                    runCatching { replyTo.send(reply) }
                }
            }
        }
    }

    private fun launchRemoteFfmpegStep(
        requestId: Int,
        replyTo: Messenger,
        rawArgs: List<String>,
        inputPlaceholder: String,
        inputUriString: String,
        expectedDurationSec: Double?,
        captureRawOutput: Boolean,
        wantsBenchDiag: Boolean,
        isInfoQuery: Boolean = false,
        hybridPipePlaceholder: String = "",
        hybridPipeConfig: HybridGpuPipeConfig? = null
    ) {
        cancelRunningStep()
        activeRequestId.set(requestId)

        val job = workerScope.launch(Dispatchers.Default) {
            val earlyBenchDiag = AtomicReference<String?>(null)
            val lateBenchDiag = AtomicReference<String?>(null)
            val pendingLogsLock = Any()
            val pendingLogs = ArrayList<String>(16)
            var lastLogFlushMs = 0L
            var lastProgressEmitMs = 0L
            var lastEmittedPct: Int? = null

            fun flushLogs(force: Boolean) {
                val now = SystemClock.elapsedRealtime()
                val batch: ArrayList<String>? = synchronized(pendingLogsLock) {
                    if (pendingLogs.isEmpty()) {
                        null
                    } else if (!force && (now - lastLogFlushMs) < LOG_IPC_INTERVAL_MS && pendingLogs.size < MAX_LOG_BATCH_SIZE) {
                        null
                    } else {
                        lastLogFlushMs = now
                        val copy = ArrayList<String>(pendingLogs.size)
                        copy.addAll(pendingLogs)
                        pendingLogs.clear()
                        copy
                    }
                }
                if (batch != null && batch.isNotEmpty()) {
                    val logMsg = Message.obtain(null, MSG_LOGS, requestId, 0).apply {
                        data = Bundle().apply {
                            putStringArrayList(KEY_LOGS, batch)
                        }
                    }
                    runCatching { replyTo.send(logMsg) }
                }
            }

            var benchDiagJob: Job? = null
            var pipeReadPfd: android.os.ParcelFileDescriptor? = null
            var feederCancelFlag: AtomicBoolean? = null
            var feederThread: Thread? = null
            val feederResultRef = AtomicReference<HybridGpuPipeResult?>(null)
            try {
                var workingArgs = rawArgs
                if (hybridPipeConfig != null && hybridPipePlaceholder.isNotBlank()) {
                    if (inputUriString.isBlank()) {
                        throw IllegalStateException(AppLanguageController.currentStrings().errSafReadFailed)
                    }
                    val pipeFds = android.os.ParcelFileDescriptor.createPipe()
                    val rPfd = pipeFds[0]
                    val wPfd = pipeFds[1]
                    pipeReadPfd = rPfd
                    activePipeReadPfd.set(rPfd)
                    val cancelFlag = AtomicBoolean(false)
                    feederCancelFlag = cancelFlag
                    activePipeCancelFlag.set(cancelFlag)
                    val pipeArg = "pipe:${rPfd.fd}"
                    workingArgs = workingArgs.map { arg ->
                        if (arg == hybridPipePlaceholder) pipeArg else arg
                    }
                    val sourceUri = Uri.parse(inputUriString)
                    feederThread = Thread({
                        val res = HybridGpuPipeFeeder.feedPipe(
                            context = applicationContext,
                            sourceUri = sourceUri,
                            config = hybridPipeConfig,
                            writePfd = wPfd,
                            cancelFlag = cancelFlag
                        )
                        feederResultRef.set(res)
                    }, "fflab-hybrid-gpu-pipe").apply { start() }
                }

                val resolvedArgs = resolveArgsWithUri(
                    args = workingArgs,
                    inputPlaceholder = inputPlaceholder,
                    resolveUri = {
                        if (inputUriString.isBlank()) {
                            throw IllegalStateException(AppLanguageController.currentStrings().errSafReadFailed)
                        }
                        FfmpegEngine.resolveInputPath(applicationContext, Uri.parse(inputUriString))
                    }
                )

                cpuBooster.start(
                    mode = CpuPerformanceBooster.BoostMode.FFMPEG_SOFTWARE,
                    scope = workerScope,
                    includeMainThread = true
                )
                cpuBooster.scheduleEarlyThreadDiscovery(workerScope)

                if (wantsBenchDiag) {
                    benchDiagJob = launch(Dispatchers.Default) {
                        delay(2_200L)
                        if (activeRequestId.get() == requestId) {
                            earlyBenchDiag.set(
                                runCatching {
                                    cpuBooster.captureBenchmarkKernelDiagnostic("BenchDiag@2s:enc")
                                }.getOrNull()
                            )
                        }
                        delay(17_800L)
                        if (activeRequestId.get() == requestId) {
                            lateBenchDiag.set(
                                runCatching {
                                    cpuBooster.captureBenchmarkKernelDiagnostic("BenchDiag@20s:enc")
                                }.getOrNull()
                            )
                        }
                    }
                }

                val rawStepResult = FfmpegEngine.executeStep(
                    args = resolvedArgs,
                    expectedDurationSec = expectedDurationSec,
                    captureRawOutput = captureRawOutput || wantsBenchDiag || isInfoQuery,
                    isInfoQuery = isInfoQuery,
                    context = applicationContext,
                    onProgress = { curSec, pct, spd, kb ->
                        if (activeRequestId.get() != requestId) return@executeStep
                        val now = SystemClock.elapsedRealtime()
                        val reachedBoundary = lastProgressEmitMs == 0L || (pct == 100 && lastEmittedPct != 100)
                        if (!reachedBoundary && (now - lastProgressEmitMs) < PROGRESS_IPC_INTERVAL_MS) {
                            return@executeStep
                        }
                        lastProgressEmitMs = now
                        lastEmittedPct = pct
                        val liveCpu = runCatching { cpuBooster.sampleLiveCpuStatusCached(now) }.getOrNull()
                        val progressMsg = Message.obtain(null, MSG_PROGRESS, requestId, 0).apply {
                            data = Bundle().apply {
                                putDouble(KEY_CUR_SEC, curSec)
                                putInt(KEY_PERCENT, pct ?: -1)
                                putString(KEY_SPEED, spd)
                                putLong(KEY_SIZE_KB, kb)
                                if (liveCpu != null) {
                                    packLiveCpuStatus(this, liveCpu)
                                }
                            }
                        }
                        runCatching { replyTo.send(progressMsg) }
                    },
                    onLogLine = { line ->
                        if (activeRequestId.get() != requestId) return@executeStep
                        synchronized(pendingLogsLock) {
                            if (pendingLogs.size >= MAX_LOG_BATCH_SIZE) {
                                pendingLogs.removeAt(0)
                            }
                            pendingLogs.add(line)
                        }
                        flushLogs(force = false)
                    }
                )

                // Always tear down the pipe reader & wait for GPU feeder completion before reporting
                // so EGL/MediaCodec resources are freed and truncated pipe feeds never masquerade as success.
                if (feederThread != null) {
                    if (!rawStepResult.success || rawStepResult.cancelled) {
                        feederCancelFlag?.set(true)
                    }
                    runCatching { pipeReadPfd?.close() }
                    activePipeReadPfd.compareAndSet(pipeReadPfd, null)
                    pipeReadPfd = null
                    runCatching { feederThread.join(2_500L) }
                    feederThread = null
                }
                val feederRes = feederResultRef.get()
                val stepResult = if (
                    hybridPipeConfig != null &&
                    !rawStepResult.cancelled &&
                    (feederRes == null || !feederRes.success)
                ) {
                    val detail = feederRes?.errorDetail ?: "Hybrid GPU pipe feeder terminated unexpectedly"
                    rawStepResult.copy(
                        success = false,
                        returnCode = if (rawStepResult.returnCode == 0) -2 else rawStepResult.returnCode,
                        logs = (rawStepResult.logs + detail).takeLast(80),
                        rawOutput = if (rawStepResult.rawOutput.isBlank()) detail else "${rawStepResult.rawOutput}\n$detail"
                    )
                } else {
                    rawStepResult
                }

                val finalEarly = if (wantsBenchDiag) {
                    earlyBenchDiag.get() ?: runCatching {
                        cpuBooster.captureBenchmarkKernelDiagnostic("BenchDiag:enc")
                    }.getOrNull()
                } else {
                    null
                }
                val finalLate = if (wantsBenchDiag) lateBenchDiag.get() else null

                flushLogs(force = true)
                val doneMsg = Message.obtain(null, MSG_DONE, requestId, 0).apply {
                    data = Bundle().also { bundle ->
                        packStepOutcome(
                            bundle = bundle,
                            result = stepResult,
                            earlyBenchDiag = finalEarly,
                            lateBenchDiag = finalLate
                        )
                    }
                }
                runCatching { replyTo.send(doneMsg) }
            } catch (ce: CancellationException) {
                val cancelledMsg = Message.obtain(null, MSG_DONE, requestId, 0).apply {
                    data = Bundle().also { bundle ->
                        packStepOutcome(
                            bundle = bundle,
                            result = FfmpegStepResult(
                                success = false,
                                cancelled = true,
                                returnCode = -1,
                                logs = emptyList(),
                                rawOutput = ""
                            ),
                            earlyBenchDiag = null,
                            lateBenchDiag = null
                        )
                    }
                }
                runCatching { replyTo.send(cancelledMsg) }
                throw ce
            } catch (t: Throwable) {
                val errLine = t.message?.trim().orEmpty().ifBlank { t.javaClass.simpleName }
                val failMsg = Message.obtain(null, MSG_DONE, requestId, 0).apply {
                    data = Bundle().also { bundle ->
                        packStepOutcome(
                            bundle = bundle,
                            result = FfmpegStepResult(
                                success = false,
                                cancelled = false,
                                returnCode = -1,
                                logs = listOf(errLine),
                                rawOutput = errLine
                            ),
                            earlyBenchDiag = null,
                            lateBenchDiag = null
                        )
                    }
                }
                runCatching { replyTo.send(failMsg) }
            } finally {
                feederCancelFlag?.set(true)
                activePipeCancelFlag.compareAndSet(feederCancelFlag, null)
                runCatching { pipeReadPfd?.close() }
                activePipeReadPfd.compareAndSet(pipeReadPfd, null)
                runCatching { feederThread?.join(2_000L) }
                benchDiagJob?.cancel()
                runCatching { cpuBooster.stop() }
                activeRequestId.compareAndSet(requestId, 0)
            }
        }
        activeStepJob.set(job)
    }

    companion object {
        const val MSG_EXECUTE_STEP = 1
        const val MSG_CANCEL = 2
        const val MSG_QUERY_LIVE_CPU = 3

        const val MSG_PROGRESS = 101
        const val MSG_LOGS = 102
        const val MSG_DONE = 103
        const val MSG_QUERY_LIVE_CPU_REPLY = 104

        const val KEY_ARGS = "args"
        const val KEY_INPUT_PLACEHOLDER = "input_placeholder"
        const val KEY_INPUT_URI = "input_uri"
        const val KEY_EXPECTED_DUR_SEC = "expected_dur_sec"
        const val KEY_CAPTURE_RAW_OUTPUT = "capture_raw_output"
        const val KEY_WANTS_BENCH_DIAG = "wants_bench_diag"
        const val KEY_IS_INFO_QUERY = "is_info_query"
        const val KEY_HYBRID_PIPE_ENABLED = "hybrid_pipe_enabled"
        const val KEY_HYBRID_PIPE_PLACEHOLDER = "hybrid_pipe_placeholder"
        const val KEY_HYBRID_PIPE_W = "hybrid_pipe_w"
        const val KEY_HYBRID_PIPE_H = "hybrid_pipe_h"
        const val KEY_HYBRID_PIPE_FPS = "hybrid_pipe_fps"
        const val KEY_HYBRID_PIPE_HLG = "hybrid_pipe_hlg"
        const val KEY_HYBRID_PIPE_FULL_RANGE = "hybrid_pipe_full_range"
        const val KEY_HYBRID_PIPE_PEAK_NITS = "hybrid_pipe_peak_nits"
        const val KEY_HYBRID_PIPE_DITHER = "hybrid_pipe_dither"
        const val KEY_HYBRID_PIPE_CLIP_START_US = "hybrid_pipe_clip_start_us"
        const val KEY_HYBRID_PIPE_CLIP_END_US = "hybrid_pipe_clip_end_us"

        const val KEY_CUR_SEC = "cur_sec"
        const val KEY_PERCENT = "percent"
        const val KEY_SPEED = "speed"
        const val KEY_SIZE_KB = "size_kb"

        const val KEY_SUCCESS = "success"
        const val KEY_CANCELLED = "cancelled"
        const val KEY_RETURN_CODE = "return_code"
        const val KEY_LOGS = "logs"
        const val KEY_RAW_OUTPUT = "raw_output"
        const val KEY_BENCH_EARLY = "bench_early"
        const val KEY_BENCH_LATE = "bench_late"

        const val KEY_HAS_LIVE_CPU = "has_live_cpu"
        const val KEY_CPU_ACTIVE = "cpu_active"
        const val KEY_CPU_TOTAL = "cpu_total"
        const val KEY_CPU_MASK = "cpu_mask"
        const val KEY_CPU_CUR_MAX_MHZ = "cpu_cur_max_mhz"
        const val KEY_CPU_HW_MAX_MHZ = "cpu_hw_max_mhz"
        const val KEY_CPU_THERMAL = "cpu_thermal"

        private const val PROGRESS_IPC_INTERVAL_MS = 400L
        private const val LOG_IPC_INTERVAL_MS = 320L
        private const val MAX_LOG_BATCH_SIZE = 40
        internal const val MAX_BINDER_RAW_OUTPUT_CHARS = 32_000

        /**
         * Replaces every occurrence of [inputPlaceholder] inside [args] using [resolveUri] so each
         * input slot receives its own fresh zero-copy `ffkitsaf:` file descriptor inside `:encoder`.
         */
        internal fun resolveArgsWithUri(
            args: List<String>,
            inputPlaceholder: String,
            resolveUri: () -> String
        ): List<String> {
            if (inputPlaceholder.isBlank()) return args
            return args.map { arg ->
                if (arg == inputPlaceholder) resolveUri() else arg
            }
        }

        internal fun safeTruncateForBinder(text: String, maxChars: Int = MAX_BINDER_RAW_OUTPUT_CHARS): String {
            if (text.length <= maxChars || maxChars <= 0) return text
            val headLen = maxChars / 3
            val tailLen = (maxChars - headLen - 24).coerceAtLeast(0)
            return text.take(headLen) + "\n...[truncated]...\n" + text.takeLast(tailLen)
        }

        internal fun packLiveCpuStatus(bundle: Bundle, status: LiveCpuStatus) {
            bundle.putBoolean(KEY_HAS_LIVE_CPU, true)
            bundle.putInt(KEY_CPU_ACTIVE, status.activeCores)
            bundle.putInt(KEY_CPU_TOTAL, status.totalCores)
            bundle.putString(KEY_CPU_MASK, status.allowedMask)
            bundle.putLong(KEY_CPU_CUR_MAX_MHZ, status.topCurrentMaxMhz ?: -1L)
            bundle.putLong(KEY_CPU_HW_MAX_MHZ, status.topHardwareMaxMhz ?: -1L)
            bundle.putBoolean(KEY_CPU_THERMAL, status.isThermalThrottled)
        }

        internal fun unpackLiveCpuStatus(bundle: Bundle?): LiveCpuStatus? {
            if (bundle == null || !bundle.getBoolean(KEY_HAS_LIVE_CPU, false)) return null
            val active = bundle.getInt(KEY_CPU_ACTIVE, 0)
            val total = bundle.getInt(KEY_CPU_TOTAL, 0)
            if (active <= 0 || total <= 0) return null
            val mask = bundle.getString(KEY_CPU_MASK).orEmpty().ifBlank { "?" }
            val curMax = bundle.getLong(KEY_CPU_CUR_MAX_MHZ, -1L).takeIf { it > 0L }
            val hwMax = bundle.getLong(KEY_CPU_HW_MAX_MHZ, -1L).takeIf { it > 0L }
            val thermal = bundle.getBoolean(KEY_CPU_THERMAL, false)
            return LiveCpuStatus(
                activeCores = active,
                totalCores = total,
                allowedMask = mask,
                topCurrentMaxMhz = curMax,
                topHardwareMaxMhz = hwMax,
                isThermalThrottled = thermal
            )
        }

        internal fun packHybridPipeConfig(
            bundle: Bundle,
            placeholder: String,
            config: HybridGpuPipeConfig
        ) {
            bundle.putBoolean(KEY_HYBRID_PIPE_ENABLED, true)
            bundle.putString(KEY_HYBRID_PIPE_PLACEHOLDER, placeholder)
            bundle.putInt(KEY_HYBRID_PIPE_W, config.outputWidth)
            bundle.putInt(KEY_HYBRID_PIPE_H, config.outputHeight)
            bundle.putDouble(KEY_HYBRID_PIPE_FPS, config.targetFps)
            bundle.putBoolean(KEY_HYBRID_PIPE_HLG, config.sourceIsHlg)
            bundle.putBoolean(KEY_HYBRID_PIPE_FULL_RANGE, config.sourceColorRangeFull)
            bundle.putDouble(KEY_HYBRID_PIPE_PEAK_NITS, config.hdrPeakNits)
            bundle.putFloat(KEY_HYBRID_PIPE_DITHER, config.ditherStrength)
            bundle.putLong(KEY_HYBRID_PIPE_CLIP_START_US, config.clipStartUs ?: -1L)
            bundle.putLong(KEY_HYBRID_PIPE_CLIP_END_US, config.clipEndUs ?: -1L)
        }

        internal fun unpackHybridPipeConfig(bundle: Bundle?): HybridGpuPipeConfig? {
            if (bundle == null || !bundle.getBoolean(KEY_HYBRID_PIPE_ENABLED, false)) return null
            val w = bundle.getInt(KEY_HYBRID_PIPE_W, 0)
            val h = bundle.getInt(KEY_HYBRID_PIPE_H, 0)
            if (w < 16 || h < 16) return null
            val startRaw = bundle.getLong(KEY_HYBRID_PIPE_CLIP_START_US, -1L)
            val endRaw = bundle.getLong(KEY_HYBRID_PIPE_CLIP_END_US, -1L)
            return HybridGpuPipeConfig(
                outputWidth = w,
                outputHeight = h,
                targetFps = bundle.getDouble(KEY_HYBRID_PIPE_FPS, 30.0),
                sourceIsHlg = bundle.getBoolean(KEY_HYBRID_PIPE_HLG, false),
                sourceColorRangeFull = bundle.getBoolean(KEY_HYBRID_PIPE_FULL_RANGE, false),
                hdrPeakNits = bundle.getDouble(KEY_HYBRID_PIPE_PEAK_NITS, 1000.0),
                ditherStrength = bundle.getFloat(KEY_HYBRID_PIPE_DITHER, 0.0f),
                clipStartUs = startRaw.takeIf { it >= 0L },
                clipEndUs = endRaw.takeIf { it >= 0L }
            )
        }

        internal fun packStepOutcome(
            bundle: Bundle,
            result: FfmpegStepResult,
            earlyBenchDiag: String?,
            lateBenchDiag: String?
        ) {
            bundle.putBoolean(KEY_SUCCESS, result.success)
            bundle.putBoolean(KEY_CANCELLED, result.cancelled)
            bundle.putInt(KEY_RETURN_CODE, result.returnCode)
            bundle.putStringArrayList(KEY_LOGS, ArrayList(result.logs.takeLast(80)))
            bundle.putString(KEY_RAW_OUTPUT, safeTruncateForBinder(result.rawOutput))
            if (!earlyBenchDiag.isNullOrBlank()) {
                bundle.putString(KEY_BENCH_EARLY, safeTruncateForBinder(earlyBenchDiag, 8_192))
            }
            if (!lateBenchDiag.isNullOrBlank()) {
                bundle.putString(KEY_BENCH_LATE, safeTruncateForBinder(lateBenchDiag, 8_192))
            }
        }

        internal fun unpackStepOutcome(bundle: Bundle?): RemoteFfmpegExecutionOutcome {
            if (bundle == null) {
                return RemoteFfmpegExecutionOutcome(
                    result = FfmpegStepResult(
                        success = false,
                        cancelled = false,
                        returnCode = -1,
                        logs = emptyList(),
                        rawOutput = ""
                    )
                )
            }
            val result = FfmpegStepResult(
                success = bundle.getBoolean(KEY_SUCCESS, false),
                cancelled = bundle.getBoolean(KEY_CANCELLED, false),
                returnCode = bundle.getInt(KEY_RETURN_CODE, -1),
                logs = bundle.getStringArrayList(KEY_LOGS)?.toList().orEmpty(),
                rawOutput = bundle.getString(KEY_RAW_OUTPUT).orEmpty()
            )
            return RemoteFfmpegExecutionOutcome(
                result = result,
                earlyBenchDiag = bundle.getString(KEY_BENCH_EARLY),
                lateBenchDiag = bundle.getString(KEY_BENCH_LATE)
            )
        }
    }
}

/**
 * Bound-service IPC client for [RemoteFfmpegWorkerService] (`android:process=":encoder"`).
 *
 * Keeps a single warm `:encoder` process bound across multi-pass steps (Pass 1 + Pass 2) of a job
 * with `BIND_AUTO_CREATE | BIND_IMPORTANT`, routes instant cancellations via [cancelActive], and
 * releases `:encoder` cleanly on [Session.close].
 */
internal object RemoteFfmpegWorkerClient {

    private val activeSessionRef = AtomicReference<Session?>(null)

    /**
     * Immediately cancels any FFmpeg command currently executing inside `:encoder`. Safe to call
     * from any thread (including UI cancel button or Switch-to-Turbo handoff).
     */
    fun cancelActive() {
        activeSessionRef.get()?.cancelCurrentStep()
    }

    internal data class StepCallbacks(
        val onProgress: (currentSec: Double, percent: Int?, speed: String, sizeKb: Long, remoteLiveCpu: LiveCpuStatus?) -> Unit,
        val onLogLine: (String) -> Unit,
        val completion: CompletableDeferred<RemoteFfmpegExecutionOutcome>
    )

    class Session internal constructor(
        private val context: Context,
        private val remoteMessenger: Messenger,
        private val connection: ServiceConnection,
        private val replyThread: HandlerThread,
        private val replyMessenger: Messenger,
        private val activeSteps: ConcurrentHashMap<Int, StepCallbacks>,
        private val pendingCpuQueries: ConcurrentHashMap<Int, CompletableDeferred<LiveCpuStatus?>>
    ) {
        private val closed = AtomicBoolean(false)
        private val nextRequestId = AtomicInteger(1)
        private val currentRequestId = AtomicInteger(0)

        fun isClosed(): Boolean = closed.get()

        suspend fun queryInitialLiveCpu(timeoutMs: Long = 1_500L): LiveCpuStatus? {
            if (closed.get()) return null
            val reqId = nextRequestId.getAndIncrement()
            val deferred = CompletableDeferred<LiveCpuStatus?>()
            pendingCpuQueries[reqId] = deferred
            return try {
                val msg = Message.obtain(null, RemoteFfmpegWorkerService.MSG_QUERY_LIVE_CPU, reqId, 0).apply {
                    replyTo = replyMessenger
                }
                remoteMessenger.send(msg)
                withTimeoutOrNull(timeoutMs) { deferred.await() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } finally {
                pendingCpuQueries.remove(reqId)
            }
        }

        suspend fun executeStep(
            args: List<String>,
            inputPlaceholder: String,
            inputUri: Uri?,
            expectedDurationSec: Double?,
            captureRawOutput: Boolean = false,
            wantsBenchDiag: Boolean = false,
            isInfoQuery: Boolean = false,
            hybridPipePlaceholder: String = "",
            hybridPipeConfig: HybridGpuPipeConfig? = null,
            onProgress: (currentSec: Double, percent: Int?, speed: String, sizeKb: Long, remoteLiveCpu: LiveCpuStatus?) -> Unit,
            onLogLine: (String) -> Unit
        ): RemoteFfmpegExecutionOutcome? {
            if (closed.get()) return null
            val reqId = nextRequestId.getAndIncrement()
            val completion = CompletableDeferred<RemoteFfmpegExecutionOutcome>()
            activeSteps[reqId] = StepCallbacks(
                onProgress = onProgress,
                onLogLine = onLogLine,
                completion = completion
            )
            currentRequestId.set(reqId)
            return try {
                val msg = Message.obtain(null, RemoteFfmpegWorkerService.MSG_EXECUTE_STEP, reqId, 0).apply {
                    replyTo = replyMessenger
                    data = Bundle().apply {
                        putStringArrayList(RemoteFfmpegWorkerService.KEY_ARGS, ArrayList(args))
                        putString(RemoteFfmpegWorkerService.KEY_INPUT_PLACEHOLDER, inputPlaceholder)
                        putString(RemoteFfmpegWorkerService.KEY_INPUT_URI, inputUri?.toString().orEmpty())
                        putDouble(RemoteFfmpegWorkerService.KEY_EXPECTED_DUR_SEC, expectedDurationSec ?: -1.0)
                        putBoolean(RemoteFfmpegWorkerService.KEY_CAPTURE_RAW_OUTPUT, captureRawOutput)
                        putBoolean(RemoteFfmpegWorkerService.KEY_WANTS_BENCH_DIAG, wantsBenchDiag)
                        putBoolean(RemoteFfmpegWorkerService.KEY_IS_INFO_QUERY, isInfoQuery)
                        if (hybridPipeConfig != null && hybridPipePlaceholder.isNotBlank()) {
                            RemoteFfmpegWorkerService.packHybridPipeConfig(this, hybridPipePlaceholder, hybridPipeConfig)
                        }
                    }
                }
                remoteMessenger.send(msg)
                completion.await()
            } catch (ce: CancellationException) {
                cancelStep(reqId)
                throw ce
            } catch (_: Throwable) {
                null
            } finally {
                activeSteps.remove(reqId)
                currentRequestId.compareAndSet(reqId, 0)
            }
        }

        fun cancelCurrentStep() {
            cancelStep(currentRequestId.get())
        }

        private fun cancelStep(reqId: Int) {
            if (closed.get()) return
            val cancelMsg = Message.obtain(null, RemoteFfmpegWorkerService.MSG_CANCEL, reqId, 0)
            runCatching { remoteMessenger.send(cancelMsg) }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            activeSessionRef.compareAndSet(this, null)
            cancelStep(0)
            activeSteps.values.forEach { cb ->
                if (!cb.completion.isCompleted) {
                    cb.completion.complete(
                        RemoteFfmpegExecutionOutcome(
                            result = FfmpegStepResult(
                                success = false,
                                cancelled = true,
                                returnCode = -1,
                                logs = emptyList(),
                                rawOutput = ""
                            )
                        )
                    )
                }
            }
            activeSteps.clear()
            pendingCpuQueries.values.forEach { if (!it.isCompleted) it.complete(null) }
            pendingCpuQueries.clear()
            runCatching { context.unbindService(connection) }
            runCatching { replyThread.quitSafely() }
        }
    }

    suspend fun bind(context: Context, timeoutMs: Long = 3_500L): Session? {
        val appContext = context.applicationContext
        val connected = CompletableDeferred<Messenger?>()
        val activeSteps = ConcurrentHashMap<Int, StepCallbacks>()
        val pendingCpuQueries = ConcurrentHashMap<Int, CompletableDeferred<LiveCpuStatus?>>()
        val replyThread = HandlerThread("fflab-remote-ffmpeg-client").apply { start() }
        val replyMessenger = Messenger(object : Handler(replyThread.looper) {
            override fun handleMessage(msg: Message) {
                val reqId = msg.arg1
                val bundle = msg.data
                when (msg.what) {
                    RemoteFfmpegWorkerService.MSG_PROGRESS -> {
                        val cb = activeSteps[reqId] ?: return
                        if (bundle == null) return
                        val curSec = bundle.getDouble(RemoteFfmpegWorkerService.KEY_CUR_SEC, 0.0)
                        val pctRaw = bundle.getInt(RemoteFfmpegWorkerService.KEY_PERCENT, -1)
                        val pct = pctRaw.takeIf { it >= 0 }
                        val spd = bundle.getString(RemoteFfmpegWorkerService.KEY_SPEED).orEmpty().ifBlank { "..." }
                        val kb = bundle.getLong(RemoteFfmpegWorkerService.KEY_SIZE_KB, 0L)
                        val liveCpu = RemoteFfmpegWorkerService.unpackLiveCpuStatus(bundle)
                        cb.onProgress(curSec, pct, spd, kb, liveCpu)
                    }
                    RemoteFfmpegWorkerService.MSG_LOGS -> {
                        val cb = activeSteps[reqId] ?: return
                        val lines = bundle?.getStringArrayList(RemoteFfmpegWorkerService.KEY_LOGS) ?: return
                        for (line in lines) {
                            cb.onLogLine(line)
                        }
                    }
                    RemoteFfmpegWorkerService.MSG_DONE -> {
                        val cb = activeSteps.remove(reqId) ?: return
                        cb.completion.complete(RemoteFfmpegWorkerService.unpackStepOutcome(bundle))
                    }
                    RemoteFfmpegWorkerService.MSG_QUERY_LIVE_CPU_REPLY -> {
                        val waiter = pendingCpuQueries.remove(reqId) ?: return
                        waiter.complete(RemoteFfmpegWorkerService.unpackLiveCpuStatus(bundle))
                    }
                }
            }
        })

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                connected.complete(service?.let { Messenger(it) })
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!connected.isCompleted) {
                    connected.complete(null)
                }
                activeSteps.values.forEach { cb ->
                    if (!cb.completion.isCompleted) {
                        cb.completion.complete(
                            RemoteFfmpegExecutionOutcome(
                                result = FfmpegStepResult(
                                    success = false,
                                    cancelled = false,
                                    returnCode = -1,
                                    logs = listOf("Encoder worker process disconnected"),
                                    rawOutput = "Encoder worker process disconnected"
                                )
                            )
                        )
                    }
                }
                activeSteps.clear()
                pendingCpuQueries.values.forEach { if (!it.isCompleted) it.complete(null) }
                pendingCpuQueries.clear()
            }
        }

        val intent = Intent(appContext, RemoteFfmpegWorkerService::class.java)
        val bound = runCatching {
            appContext.bindService(
                intent,
                connection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
            )
        }.getOrDefault(false)
        if (!bound) {
            runCatching { replyThread.quitSafely() }
            return null
        }

        return try {
            val messenger = withTimeoutOrNull(timeoutMs) { connected.await() }
            if (messenger == null) {
                runCatching { appContext.unbindService(connection) }
                runCatching { replyThread.quitSafely() }
                null
            } else {
                val session = Session(
                    context = appContext,
                    remoteMessenger = messenger,
                    connection = connection,
                    replyThread = replyThread,
                    replyMessenger = replyMessenger,
                    activeSteps = activeSteps,
                    pendingCpuQueries = pendingCpuQueries
                )
                activeSessionRef.set(session)
                session
            }
        } catch (ce: CancellationException) {
            runCatching { appContext.unbindService(connection) }
            runCatching { replyThread.quitSafely() }
            throw ce
        } catch (_: Throwable) {
            runCatching { appContext.unbindService(connection) }
            runCatching { replyThread.quitSafely() }
            null
        }
    }
}
