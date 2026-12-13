package com.editerya.service

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.editerya.domain.AppLanguageController
import com.editerya.domain.AppStrings
import com.editerya.domain.CpuTopology
import com.editerya.domain.LiveCpuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * Mode-aware CPU scheduling & thermal guard for both software FFmpeg (`libx264`/`libx265`)
 * and hardware Turbo (`Media3`/`DirectMediaCodec`):
 *
 * - **[BoostMode.FFMPEG_SOFTWARE] (Termux-Parity Neutral Profile):**
 *   Keeps all CPU cores unlocked (NO `sched_setaffinity`), opens NO ADPF `PerformanceHintManager`
 *   session (avoiding `uclamp.min` over-volting and premature OEM/Snapdragon thermal clamping
 *   by Pass 2), and leaves all encoder threads at Linux default `nice 0` (`THREAD_PRIORITY_DEFAULT`)
 *   just like native Termux. A lightweight 15s guard inspects thread priorities without parsing
 *   `/proc/<tid>/stat` and only restores a worker thread back to `0` if an OEM background
 *   scheduler demotes it to `> 0` (e.g., `+10` `THREAD_PRIORITY_BACKGROUND`).
 *
 * - **[BoostMode.TURBO_MEDIACODEC] (Neutral VPU-Friendly Affinity Guard):**
 *   Hardware MediaCodec/Surface transcoding executes on the dedicated VPU/GPU rather than
 *   saturating the CPU. Keeping neutral Linux `nice 0` (NO `URGENT_DISPLAY` priority escalation
 *   and NO ADPF fake-deadline session spamming) prevents OEM/Honor PowerHAL from repeatedly
 *   clamping `:turbo` threads into restricted cpusets (`4-6` / `0-3`), keeping all physical cores
 *   smoothly unlocked (`8/8`) with zero scheduler tug-of-war.
 */
class CpuPerformanceBooster(private val context: Context) {

    enum class BoostMode {
        FFMPEG_SOFTWARE,
        TURBO_MEDIACODEC
    }

    private data class ThreadSample(
        val tid: Int,
        val comm: String,
        val ticks: Long
    )

    internal data class QuickThreadStat(
        val comm: String,
        val state: Char,
        val processor: Int
    )

    internal data class CpuFreqEntry(
        val cpu: Int,
        val curMHz: Long,
        val scalingMaxMHz: Long,
        val hwMaxMHz: Long
    )

    private var perfHintSession: PerformanceHintManager.Session? = null
    private var lastRegisteredTids: IntArray = IntArray(0)
    private var boostedPriorityTids: HashSet<Int> = hashSetOf()
    private var hasPreviousCpuSample: Boolean = false
    private var lastSampledCpuTicks: Map<Int, Long> = emptyMap()
    private var lastBoostPulseElapsedMs: Long = 0L
    private var lastSessionReassertElapsedMs: Long = 0L
    private var tickerJob: Job? = null
    private var earlyDiscoveryJob: Job? = null
    private var allocatorEncodingModeActive: Boolean = false
    private var softwareNiceRestoredCount: Int = 0
    private var softwareAffinityExpandedCount: Int = 0
    private var softwareAffinityClampedCount: Int = 0
    private var softwareUclampRestoredCount: Int = 0
    private var softwareUclampClampedCount: Int = 0
    @Volatile
    private var lastLiveCpuStatus: LiveCpuStatus? = null
    @Volatile
    private var lastLiveCpuSampleElapsedMs: Long = 0L

    @Volatile
    var isScudoLazyDecayActive: Boolean = false
        private set

    private val commonIgnoredThreadPrefixes = listOf(
        "Binder:", "RenderThread", "HeapTaskDaemon", "ReferenceQueue",
        "FinalizerDaemon", "FinalizerWatch", "Profile Saver", "Jit thread",
        "Signal Catcher", "perfetto", "hwuiTask", "ConnectivityThr", "OkHttp",
        "Okio", "AudioTrack", "AudioOut"
    )
    private val softwareOnlyIgnoredThreadPrefixes = listOf(
        "MediaCodec_", "DefaultDispatch", "AsyncTask"
    )

    private val lock = Any()

    @Volatile
    private var active: Boolean = false

    @Volatile
    private var currentMode: BoostMode = BoostMode.FFMPEG_SOFTWARE

    @Volatile
    private var includeMainThreadInSoftwareGuard: Boolean = false

    fun start(
        mode: BoostMode = BoostMode.FFMPEG_SOFTWARE,
        scope: CoroutineScope? = null,
        includeMainThread: Boolean = false
    ) {
        synchronized(lock) {
            active = true
            currentMode = mode
            includeMainThreadInSoftwareGuard = includeMainThread && mode == BoostMode.FFMPEG_SOFTWARE
            tickerJob?.cancel()
            tickerJob = null
            earlyDiscoveryJob?.cancel()
            earlyDiscoveryJob = null
            boostedPriorityTids.clear()
            hasPreviousCpuSample = false
            lastSampledCpuTicks = emptyMap()
            lastSessionReassertElapsedMs = 0L
            lastLiveCpuStatus = null
            lastLiveCpuSampleElapsedMs = 0L

            if (mode == BoostMode.FFMPEG_SOFTWARE) {
                // Close any lingering Turbo ADPF session so PowerHAL drops uclamp overrides
                // immediately and Android OEM/Snapdragon schedulers treat FFmpeg neutrally.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { perfHintSession?.close() }
                }
                perfHintSession = null
                lastRegisteredTids = IntArray(0)
                softwareNiceRestoredCount = 0
                softwareAffinityExpandedCount = 0
                softwareAffinityClampedCount = 0
                softwareUclampRestoredCount = 0
                softwareUclampClampedCount = 0
                NativeCpuAffinity.resetExecNormalizationCounters()
                val totalCpus = resolveTotalPhysicalCpus()
                val selfFlags = NativeCpuAffinity.normalizeThreadForCompute(0, totalCpus)
                if (!NativeCpuAffinity.isLoaded) {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) }
                } else {
                    recordNormalizationFlagsLocked(selfFlags)
                }
                if (!allocatorEncodingModeActive) {
                    val applied = NativeCpuAffinity.setAllocatorEncodingMode(true)
                    allocatorEncodingModeActive = applied
                    isScudoLazyDecayActive = applied
                }
                // Immediate t=0 sweep catches any pre-existing pooled threads demoted while idle.
                guardAgainstBackgroundDemotionLocked()

                tickerJob = scope?.launch(Dispatchers.Default) {
                    var tick = 0
                    while (isActive && active) {
                        delay(SOFTWARE_FAST_CHECK_INTERVAL_MS)
                        if (!active) break
                        tick++
                        val fullSweepDue = (tick % SOFTWARE_FULL_SWEEP_TICK_MODULO) == 0
                        val fastTriggered = !fullSweepDue &&
                            NativeCpuAffinity.isLoaded &&
                            NativeCpuAffinity.needsComputeNormalization(0, totalCpus)
                        if (fullSweepDue || fastTriggered) {
                            synchronized(lock) {
                                if (!active || currentMode != BoostMode.FFMPEG_SOFTWARE) return@synchronized
                                guardAgainstBackgroundDemotionLocked()
                            }
                        }
                    }
                }
                return
            }

            // TURBO_MEDIACODEC: release any cached software-FFmpeg pages & close any ADPF session
            // so OEM/Honor PowerHAL treats `:turbo` neutrally (preventing 8/8 <-> restricted cpuset
            // ping-pong and watchdog pressure during heavy 4K 10-bit VPU/EGL transcodes).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { perfHintSession?.close() }
            }
            perfHintSession = null
            lastRegisteredTids = IntArray(0)
            if (allocatorEncodingModeActive) {
                allocatorEncodingModeActive = false
                isScudoLazyDecayActive = false
                NativeCpuAffinity.setAllocatorEncodingMode(false)
            } else {
                isScudoLazyDecayActive = false
            }
            val totalCpus = resolveTotalPhysicalCpus()
            if (NativeCpuAffinity.isLoaded) {
                NativeCpuAffinity.normalizeThreadForCompute(0, totalCpus)
            } else {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) }
            }
            guardAgainstBackgroundDemotionLocked(isSoftwareFfmpeg = false)

            tickerJob = scope?.launch(Dispatchers.Default) {
                var tick = 0
                while (isActive && active) {
                    delay(SOFTWARE_FAST_CHECK_INTERVAL_MS)
                    if (!active) break
                    tick++
                    val fullSweepDue = (tick % SOFTWARE_FULL_SWEEP_TICK_MODULO) == 0
                    val fastTriggered = !fullSweepDue &&
                        NativeCpuAffinity.isLoaded &&
                        NativeCpuAffinity.needsComputeNormalization(0, totalCpus)
                    if (fullSweepDue || fastTriggered) {
                        synchronized(lock) {
                            if (!active || currentMode != BoostMode.TURBO_MEDIACODEC) return@synchronized
                            guardAgainstBackgroundDemotionLocked(isSoftwareFfmpeg = false)
                        }
                    }
                }
            }
        }
    }

    /**
     * Triggers an early, finite one/two-shot thread scan shortly after a pipeline step starts:
     * - **[BoostMode.FFMPEG_SOFTWARE]**: Runs two lightweight zero-polling normalization checks
     *   (`650ms` and `1800ms`) right after `FFmpeg`/`libx264`/`libx265` finish spawning their
     *   worker threads so any OEM-demoted `nice > 0` or narrowed `sched_getaffinity` mask is
     *   unlocked back to neutral `nice 0` + all online CPUs without ever opening an ADPF session.
     * - **[BoostMode.TURBO_MEDIACODEC]**: Runs a single `650ms` scan to bind new MediaCodec
     *   feeder threads into the balanced Turbo ADPF session.
     */
    fun scheduleEarlyThreadDiscovery(scope: CoroutineScope) {
        synchronized(lock) {
            if (!active) return
            val modeSnapshot = currentMode
            earlyDiscoveryJob?.cancel()
            earlyDiscoveryJob = scope.launch(Dispatchers.Default) {
                if (modeSnapshot == BoostMode.FFMPEG_SOFTWARE) {
                    delay(EARLY_DISCOVERY_DELAY_MS)
                    synchronized(lock) {
                        if (!active || currentMode != BoostMode.FFMPEG_SOFTWARE) return@synchronized
                        guardAgainstBackgroundDemotionLocked()
                    }
                    delay(EARLY_SOFTWARE_SECOND_PASS_DELTA_MS)
                    synchronized(lock) {
                        if (!active || currentMode != BoostMode.FFMPEG_SOFTWARE) return@synchronized
                        guardAgainstBackgroundDemotionLocked()
                    }
                    delay(EARLY_SOFTWARE_THIRD_PASS_DELTA_MS)
                    synchronized(lock) {
                        if (!active || currentMode != BoostMode.FFMPEG_SOFTWARE) return@synchronized
                        guardAgainstBackgroundDemotionLocked()
                    }
                    return@launch
                }
                delay(EARLY_DISCOVERY_DELAY_MS)
                synchronized(lock) {
                    if (!active || currentMode != BoostMode.TURBO_MEDIACODEC) return@synchronized
                    guardAgainstBackgroundDemotionLocked(isSoftwareFfmpeg = false)
                }
                delay(EARLY_SOFTWARE_SECOND_PASS_DELTA_MS)
                synchronized(lock) {
                    if (!active || currentMode != BoostMode.TURBO_MEDIACODEC) return@synchronized
                    guardAgainstBackgroundDemotionLocked(isSoftwareFfmpeg = false)
                }
                delay(EARLY_SOFTWARE_THIRD_PASS_DELTA_MS)
                synchronized(lock) {
                    if (!active || currentMode != BoostMode.TURBO_MEDIACODEC) return@synchronized
                    guardAgainstBackgroundDemotionLocked(isSoftwareFfmpeg = false)
                }
            }
        }
    }

    fun pulseIfDue() {
        if (!active || currentMode != BoostMode.TURBO_MEDIACODEC) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastBoostPulseElapsedMs >= TURBO_PULSE_MIN_INTERVAL_MS) {
            synchronized(lock) {
                if (!active || currentMode != BoostMode.TURBO_MEDIACODEC) return
                val checkNow = SystemClock.elapsedRealtime()
                if (checkNow - lastBoostPulseElapsedMs >= TURBO_PULSE_MIN_INTERVAL_MS) {
                    lastBoostPulseElapsedMs = checkNow
                    guardAgainstBackgroundDemotionLocked(isSoftwareFfmpeg = false)
                }
            }
        }
    }

    /**
     * Ultra-lightweight live CPU core & thermal/frequency ceiling check throttled to once every
     * 3 seconds (~0.03 ms per sample = <0.001% CPU, zero `/proc/self/task` scans):
     * - 1× `SYS_sched_getaffinity` syscall for exact permitted core count & mask (`0-7` vs `4-6`).
     * - 1× top/Prime `scaling_max_freq` sysfs read vs cached hardware `maxFreqKhz` for DVFS cap detection.
     * - 1× `PowerManager.currentThermalStatus` check (`>= MODERATE`).
     */
    fun sampleLiveCpuStatusCached(
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        force: Boolean = false
    ): LiveCpuStatus {
        val cached = lastLiveCpuStatus
        if (!force && cached != null && (nowElapsedMs - lastLiveCpuSampleElapsedMs) < LIVE_CPU_SAMPLE_INTERVAL_MS) {
            return cached
        }
        val topology = CpuTopology.current()
        val totalCpus = resolveTotalPhysicalCpus()
        val allowed = NativeCpuAffinity.getAllowedCpus()
        val activeCores = if (allowed.isNotEmpty()) {
            allowed.size.coerceIn(1, totalCpus)
        } else {
            Runtime.getRuntime().availableProcessors().coerceIn(1, totalCpus)
        }
        val allowedMask = if (allowed.isNotEmpty()) {
            formatCpuListCompact(allowed)
        } else {
            if (activeCores <= 1) "0" else "0-${activeCores - 1}"
        }

        val hwMaxMhz = topology.maxFreqKhz?.takeIf { it > 0L }?.div(1000L)
        val topCpuId = topology.primeCpuIds.lastOrNull()
            ?: topology.performanceCpuIds.lastOrNull()
            ?: (totalCpus - 1).coerceAtLeast(0)
        val scalingMaxMhz = runCatching {
            File("/sys/devices/system/cpu/cpu$topCpuId/cpufreq/scaling_max_freq")
                .readText()
                .trim()
                .toLongOrNull()
                ?.takeIf { it > 0L }
                ?.div(1000L)
        }.getOrNull()

        val thermalThrottled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = runCatching { context.getSystemService(Context.POWER_SERVICE) as? PowerManager }.getOrNull()
            val status = runCatching { pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE }
                .getOrDefault(PowerManager.THERMAL_STATUS_NONE)
            status >= PowerManager.THERMAL_STATUS_MODERATE
        } else {
            false
        }

        val snapshot = LiveCpuStatus(
            activeCores = activeCores,
            totalCores = totalCpus,
            allowedMask = allowedMask,
            topCurrentMaxMhz = scalingMaxMhz,
            topHardwareMaxMhz = hwMaxMhz,
            isThermalThrottled = thermalThrottled
        )
        lastLiveCpuStatus = snapshot
        lastLiveCpuSampleElapsedMs = nowElapsedMs
        return snapshot
    }

    fun stop() {
        synchronized(lock) {
            active = false
            tickerJob?.cancel()
            tickerJob = null
            earlyDiscoveryJob?.cancel()
            earlyDiscoveryJob = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { perfHintSession?.close() }
            }
            perfHintSession = null
            lastRegisteredTids = IntArray(0)
            boostedPriorityTids.clear()
            hasPreviousCpuSample = false
            lastSampledCpuTicks = emptyMap()
            lastBoostPulseElapsedMs = 0L
            lastSessionReassertElapsedMs = 0L
            lastLiveCpuStatus = null
            lastLiveCpuSampleElapsedMs = 0L
            if (allocatorEncodingModeActive) {
                allocatorEncodingModeActive = false
                isScudoLazyDecayActive = false
                NativeCpuAffinity.setAllocatorEncodingMode(false)
            } else {
                isScudoLazyDecayActive = false
            }
        }
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) }
    }

    /**
     * Ultra-lightweight Termux-parity guard for software FFmpeg:
     * In foreground when all worker threads are already at `nice <= 0` and allowed across all
     * online CPUs, performs ZERO `/comm` opens and ZERO write syscalls. Whenever an OEM scheduler
     * demotes a worker thread to `nice > 0` or narrows its `sched_getaffinity` mask below the
     * device's physical core count, lazily checks `comm` (skipping ignored system threads) and
     * restores neutral `nice 0` + full online CPU affinity via a single native call.
     */
    private fun guardAgainstBackgroundDemotionLocked(isSoftwareFfmpeg: Boolean = true) {
        if (!active) return
        val mainPid = Process.myPid()
        val totalCpus = resolveTotalPhysicalCpus()
        val hasNativeAffinity = NativeCpuAffinity.isLoaded
        runCatching {
            val tidNames = File("/proc/self/task").list() ?: return
            for (tidName in tidNames) {
                val tid = tidName.toIntOrNull() ?: continue
                if (tid == mainPid && !includeMainThreadInSoftwareGuard && isSoftwareFfmpeg) continue
                val needsFix = if (hasNativeAffinity) {
                    NativeCpuAffinity.needsComputeNormalization(tid, totalCpus)
                } else {
                    val currentNice = runCatching { Process.getThreadPriority(tid) }.getOrNull() ?: continue
                    currentNice > Process.THREAD_PRIORITY_DEFAULT
                }
                if (needsFix) {
                    val comm = runCatching { File("/proc/self/task/$tid/comm").readText().trim() }
                        .getOrNull()
                        .orEmpty()
                    if (!isIgnoredComm(comm, isSoftwareFfmpeg = isSoftwareFfmpeg)) {
                        if (hasNativeAffinity) {
                            val flags = NativeCpuAffinity.normalizeThreadForCompute(tid, totalCpus)
                            recordNormalizationFlagsLocked(flags)
                        } else {
                            val ok = runCatching {
                                Process.setThreadPriority(tid, Process.THREAD_PRIORITY_DEFAULT)
                                true
                            }.getOrDefault(false)
                            if (ok) softwareNiceRestoredCount++
                        }
                    }
                }
            }
        }
    }

    private fun recordNormalizationFlagsLocked(flags: Int) {
        if ((flags and NativeCpuAffinity.NORM_FLAG_NICE_RESTORED) != 0) {
            softwareNiceRestoredCount++
        }
        if ((flags and NativeCpuAffinity.NORM_FLAG_AFFINITY_EXPANDED) != 0) {
            softwareAffinityExpandedCount++
        }
        if ((flags and NativeCpuAffinity.NORM_FLAG_AFFINITY_STILL_CLAMPED) != 0) {
            softwareAffinityClampedCount++
        }
        if ((flags and NativeCpuAffinity.NORM_FLAG_UCLAMP_RESTORED) != 0) {
            softwareUclampRestoredCount++
        }
        if ((flags and NativeCpuAffinity.NORM_FLAG_UCLAMP_STILL_CLAMPED) != 0) {
            softwareUclampClampedCount++
        }
    }

    /**
     * Captures a single one-shot Linux/Android kernel scheduling & thermal snapshot mid-run.
     * Invoked EXCLUSIVELY when the user explicitly passes `-benchmark` in Custom Command mode
     * (0ms / never executed during standard encodes).
     */
    fun captureBenchmarkKernelDiagnostic(tag: String = "BenchDiag"): String {
        val totalCpus = resolveTotalPhysicalCpus()
        val procCpus = formatCpuListCompact(NativeCpuAffinity.getAllowedCpus())
        val statusCpus = readStatusCpusAllowedList("/proc/self/status")
        val cgroupSummary = readCompactCgroup("/proc/self/cgroup")
        val mainPid = Process.myPid()

        var workerCount = 0
        var minNice = Int.MAX_VALUE
        var maxNice = Int.MIN_VALUE
        var minUclampMax = Int.MAX_VALUE
        var maxUclampMin = Int.MIN_VALUE
        var hasUclamp = false
        var demotedPolicyCount = 0
        val maskHistogram = LinkedHashMap<String, Int>()
        val runnableCoreHistogram = sortedMapOf<Int, Int>()
        var execThreadSummary: String? = null

        runCatching {
            val tidNames = File("/proc/self/task").list().orEmpty()
            for (tidName in tidNames) {
                val tid = tidName.toIntOrNull() ?: continue
                if (tid == mainPid) continue
                val statInfo = readThreadStatQuick("/proc/self/task/$tid/stat")
                val comm = statInfo?.comm ?: runCatching { File("/proc/self/task/$tid/comm").readText().trim() }
                    .getOrNull()
                    .orEmpty()
                if (isIgnoredComm(comm, isSoftwareFfmpeg = true)) continue
                val schedInfo = NativeCpuAffinity.getThreadSchedInfo(tid)
                val nice = schedInfo?.nice ?: runCatching { Process.getThreadPriority(tid) }.getOrNull()
                val mask = if (NativeCpuAffinity.isLoaded) {
                    formatCpuListCompact(NativeCpuAffinity.getThreadAllowedCpus(tid))
                } else {
                    readStatusCpusAllowedList("/proc/self/task/$tid/status")
                }
                workerCount++
                if (nice != null) {
                    if (nice < minNice) minNice = nice
                    if (nice > maxNice) maxNice = nice
                }
                if (schedInfo != null) {
                    if (schedInfo.policy == 3 || schedInfo.policy == 5) {
                        demotedPolicyCount++
                    }
                    if (schedInfo.uclampMin != null && schedInfo.uclampMax != null) {
                        hasUclamp = true
                        if (schedInfo.uclampMin > maxUclampMin) maxUclampMin = schedInfo.uclampMin
                        if (schedInfo.uclampMax < minUclampMax) minUclampMax = schedInfo.uclampMax
                    }
                }
                if (statInfo != null && statInfo.state == 'R' && statInfo.processor >= 0) {
                    runnableCoreHistogram[statInfo.processor] = (runnableCoreHistogram[statInfo.processor] ?: 0) + 1
                }
                maskHistogram[mask] = (maskHistogram[mask] ?: 0) + 1
                val isPrimaryExec = comm.startsWith("fflab-ffmpeg", ignoreCase = true) ||
                    comm.startsWith("enc0:", ignoreCase = true) ||
                    comm.startsWith("x264", ignoreCase = true) ||
                    comm.startsWith("x265", ignoreCase = true)
                if (execThreadSummary == null && isPrimaryExec) {
                    val uPart = schedInfo?.uclampMax?.let { ",umax=$it" }.orEmpty()
                    execThreadSummary = "${comm}(nice=${nice ?: "?"},cpus=$mask$uPart)"
                }
            }
        }

        val uclampSummary = buildString {
            if (hasUclamp) {
                append("${maxUclampMin}..${minUclampMax}")
            } else {
                append("n/a")
            }
            if (demotedPolicyCount > 0) {
                append("(batch=$demotedPolicyCount)")
            }
        }
        val onCpuSummary = if (runnableCoreHistogram.isEmpty()) {
            null
        } else {
            runnableCoreHistogram.entries.joinToString(",") { "c${it.key}:${it.value}" }
        }

        val freqSummary = readClusterFrequenciesSummary(totalCpus)
        val pm = runCatching { context.getSystemService(Context.POWER_SERVICE) as? PowerManager }.getOrNull()
        val thermalLabel = if (pm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            thermalStatusName(runCatching { pm.currentThermalStatus }.getOrDefault(-1))
        } else {
            "n/a"
        }
        val powerSave = runCatching { pm?.isPowerSaveMode }.getOrNull()
        val batteryUnrestricted = runCatching { pm?.isIgnoringBatteryOptimizations(context.packageName) }.getOrNull()
        val execCounters = NativeCpuAffinity.readExecNormalizationCounters()
        val (niceFixed, affExpanded, affClamped, uclampFixed, uclampClamped) = synchronized(lock) {
            NativeCpuAffinity.ExecNormCounters(
                niceFixed = softwareNiceRestoredCount + execCounters.niceFixed,
                affExpanded = softwareAffinityExpandedCount + execCounters.affExpanded,
                affClamped = softwareAffinityClampedCount + execCounters.affClamped,
                uclampFixed = softwareUclampRestoredCount + execCounters.uclampFixed,
                uclampClamped = softwareUclampClampedCount + execCounters.uclampClamped
            )
        }

        return formatBenchmarkKernelDiagnostic(
            totalPhysicalCpus = totalCpus,
            availProcessors = Runtime.getRuntime().availableProcessors(),
            procAllowedCpus = procCpus,
            statusAllowedCpus = statusCpus,
            cgroupSummary = cgroupSummary,
            workerCount = workerCount,
            workerNiceMin = if (minNice == Int.MAX_VALUE) null else minNice,
            workerNiceMax = if (maxNice == Int.MIN_VALUE) null else maxNice,
            workerMaskCounts = maskHistogram,
            execThreadSummary = execThreadSummary,
            freqSummary = freqSummary,
            thermalLabel = thermalLabel,
            powerSave = powerSave,
            batteryUnrestricted = batteryUnrestricted,
            scudoActive = isScudoLazyDecayActive,
            niceFixed = niceFixed,
            affExpanded = affExpanded,
            affClamped = affClamped,
            tag = tag,
            uclampSummary = uclampSummary,
            onCpuSummary = onCpuSummary,
            uclampFixed = uclampFixed,
            uclampClamped = uclampClamped
        )
    }

    private fun refreshTurboLocked(force: Boolean) {
        if (!active) return
        val now = SystemClock.elapsedRealtime()
        lastBoostPulseElapsedMs = now
        val samples = readProcessThreadSamples()
        val mainPid = Process.myPid()
        val maxThreads = 16

        val candidates = samples
            .filter { sample -> sample.tid != mainPid && !isIgnoredComm(sample.comm, isSoftwareFfmpeg = false) }
            .map { sample ->
                val prev = lastSampledCpuTicks[sample.tid] ?: 0L
                val delta = (sample.ticks - prev).coerceAtLeast(0L)
                Triple(sample.tid, delta, sample.ticks)
            }

        val activeCandidates = if (hasPreviousCpuSample) {
            candidates.filter { it.second > 0L }.ifEmpty { candidates.filter { it.third > 0L } }
        } else {
            candidates.filter { it.third > 0L }.ifEmpty { candidates }
        }

        val rankedFeederTids = activeCandidates
            .sortedWith(compareByDescending<Triple<Int, Long, Long>> { it.second }.thenByDescending { it.third })
            .map { it.first }
            .take(maxThreads)

        lastSampledCpuTicks = samples.associate { it.tid to it.ticks }
        hasPreviousCpuSample = true

        val targetTids = if (rankedFeederTids.isNotEmpty()) {
            rankedFeederTids.toIntArray()
        } else {
            intArrayOf(Process.myTid())
        }

        if (force) {
            boostedPriorityTids.clear()
        }
        val totalCpus = resolveTotalPhysicalCpus()
        val hasNativeAffinity = NativeCpuAffinity.isLoaded
        targetTids.forEachIndexed { index, tid ->
            val needsAffinityOrUclampUnlock = hasNativeAffinity &&
                NativeCpuAffinity.needsComputeNormalization(tid, totalCpus)
            if (needsAffinityOrUclampUnlock) {
                NativeCpuAffinity.normalizeThreadForCompute(tid, totalCpus)
            }
            if (force || needsAffinityOrUclampUnlock || boostedPriorityTids.add(tid)) {
                when {
                    index <= 3 -> setHighestAllowedPriority(
                        tid = tid,
                        preferredNice = Process.THREAD_PRIORITY_URGENT_DISPLAY,
                        fallbackNice = Process.THREAD_PRIORITY_DISPLAY
                    )
                    else -> setHighestAllowedPriority(
                        tid = tid,
                        preferredNice = Process.THREAD_PRIORITY_DISPLAY,
                        fallbackNice = Process.THREAD_PRIORITY_MORE_FAVORABLE
                    )
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            updateTurboAdpfSession(targetTids, force, now)
        }
    }

    private fun setHighestAllowedPriority(tid: Int, preferredNice: Int, fallbackNice: Int) {
        val applied = runCatching {
            Process.setThreadPriority(tid, preferredNice)
            true
        }.getOrDefault(false)
        if (!applied) {
            runCatching { Process.setThreadPriority(tid, fallbackNice) }
        }
    }

    private fun updateTurboAdpfSession(tids: IntArray, force: Boolean, nowElapsedMs: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val adpfTids = if (tids.size > 16) tids.copyOf(16) else tids
        val tidsChanged = !adpfTids.contentEquals(lastRegisteredTids)

        runCatching {
            val phm = context.getSystemService(PerformanceHintManager::class.java) ?: return
            var session = perfHintSession

            if (session == null) {
                session = createTurboSession(phm, adpfTids)
                if (session != null) {
                    perfHintSession = session
                    lastRegisteredTids = adpfTids.copyOf()
                    lastSessionReassertElapsedMs = nowElapsedMs
                }
            } else {
                if (tidsChanged || force) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        val updated = runCatching {
                            session.setThreads(adpfTids)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                                session.setPreferPowerEfficiency(false)
                            }
                            true
                        }.getOrDefault(false)
                        if (updated) {
                            lastRegisteredTids = adpfTids.copyOf()
                            lastSessionReassertElapsedMs = nowElapsedMs
                        } else {
                            runCatching { session.close() }
                            session = createTurboSession(phm, adpfTids)
                            perfHintSession = session
                            lastRegisteredTids = if (session != null) adpfTids.copyOf() else IntArray(0)
                            lastSessionReassertElapsedMs = nowElapsedMs
                        }
                    } else {
                        runCatching { session.close() }
                        session = createTurboSession(phm, adpfTids)
                        perfHintSession = session
                        lastRegisteredTids = if (session != null) adpfTids.copyOf() else IntArray(0)
                        lastSessionReassertElapsedMs = nowElapsedMs
                    }
                }
                val reported = runCatching {
                    session?.reportActualWorkDuration(ADPF_TURBO_ACTUAL_DURATION_NS)
                    true
                }.getOrDefault(false)
                if (!reported) {
                    runCatching { session?.close() }
                    val recreated = createTurboSession(phm, adpfTids)
                    perfHintSession = recreated
                    lastRegisteredTids = if (recreated != null) adpfTids.copyOf() else IntArray(0)
                    lastSessionReassertElapsedMs = nowElapsedMs
                }
            }
        }
    }

    private fun createTurboSession(
        phm: PerformanceHintManager,
        tids: IntArray
    ): PerformanceHintManager.Session? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val created = runCatching {
            phm.createHintSession(tids, ADPF_TARGET_DURATION_NS)
        }.getOrNull() ?: return null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            runCatching { created.setPreferPowerEfficiency(false) }
        }
        runCatching { created.reportActualWorkDuration(ADPF_TURBO_ACTUAL_DURATION_NS) }
        return created
    }

    /**
     * Reads `/proc/self/task/<tid>/stat` in a single file open per thread to extract both the
     * thread name `(comm)` and `utime + stime` CPU ticks without opening `/comm` separately.
     */
    private fun readProcessThreadSamples(): List<ThreadSample> {
        val result = ArrayList<ThreadSample>(48)
        runCatching {
            val taskDir = File("/proc/self/task")
            taskDir.listFiles()?.forEach { dir ->
                val tid = dir.name.toIntOrNull() ?: return@forEach
                val statText = runCatching { File(dir, "stat").readText() }.getOrNull() ?: return@forEach
                val openParen = statText.indexOf('(')
                val closeParen = statText.lastIndexOf(')')
                if (openParen >= 0 && closeParen > openParen && closeParen + 2 < statText.length) {
                    val comm = statText.substring(openParen + 1, closeParen)
                    val fields = statText.substring(closeParen + 2).trim().split(' ')
                    if (fields.size > 12) {
                        val utime = fields[11].toLongOrNull() ?: 0L
                        val stime = fields[12].toLongOrNull() ?: 0L
                        result.add(ThreadSample(tid = tid, comm = comm, ticks = utime + stime))
                    }
                }
            }
        }
        return result
    }

    private fun isIgnoredComm(comm: String, isSoftwareFfmpeg: Boolean): Boolean {
        if (commonIgnoredThreadPrefixes.any { prefix -> comm.startsWith(prefix, ignoreCase = true) }) {
            return true
        }
        return isSoftwareFfmpeg &&
            softwareOnlyIgnoredThreadPrefixes.any { prefix -> comm.startsWith(prefix, ignoreCase = true) }
    }

    companion object {
        private const val SOFTWARE_FAST_CHECK_INTERVAL_MS = 5_000L
        private const val SOFTWARE_FULL_SWEEP_TICK_MODULO = 3
        private const val LIVE_CPU_SAMPLE_INTERVAL_MS = 3_000L
        private const val EARLY_DISCOVERY_DELAY_MS = 650L
        private const val EARLY_SOFTWARE_SECOND_PASS_DELTA_MS = 1_150L
        private const val EARLY_SOFTWARE_THIRD_PASS_DELTA_MS = 2_700L
        private const val TURBO_TICKER_INTERVAL_MS = 8_000L
        private const val TURBO_PULSE_MIN_INTERVAL_MS = 8_000L
        private const val SESSION_REASSERT_INTERVAL_MS = 24_000L
        private const val ADPF_TARGET_DURATION_NS = 16_000_000L
        private const val ADPF_TURBO_ACTUAL_DURATION_NS = 17_000_000L

        internal fun parseQuickThreadStat(statText: String): QuickThreadStat? {
            val openParen = statText.indexOf('(')
            val closeParen = statText.lastIndexOf(')')
            if (openParen < 0 || closeParen <= openParen || closeParen + 2 >= statText.length) return null
            val comm = statText.substring(openParen + 1, closeParen)
            val fields = statText.substring(closeParen + 2).trim().split(' ')
            if (fields.size <= 36) return null
            val state = fields[0].firstOrNull() ?: '?'
            val processor = fields[36].toIntOrNull() ?: -1
            return QuickThreadStat(comm = comm, state = state, processor = processor)
        }

        private fun readThreadStatQuick(statPath: String): QuickThreadStat? = runCatching {
            parseQuickThreadStat(File(statPath).readText())
        }.getOrNull()

        internal fun resolveTotalPhysicalCpus(): Int {
            val topo = runCatching { CpuTopology.current().totalCores }.getOrDefault(0)
            val avail = Runtime.getRuntime().availableProcessors()
            return maxOf(topo, avail, 1)
        }

        internal fun formatCpuListCompact(cpuIds: IntArray): String {
            if (cpuIds.isEmpty()) return "?"
            val sorted = cpuIds.sorted().distinct()
            val sb = StringBuilder()
            var start = sorted[0]
            var prev = sorted[0]
            for (i in 1 until sorted.size) {
                val cur = sorted[i]
                if (cur == prev + 1) {
                    prev = cur
                } else {
                    if (sb.isNotEmpty()) sb.append(',')
                    if (start == prev) sb.append(start) else sb.append(start).append('-').append(prev)
                    start = cur
                    prev = cur
                }
            }
            if (sb.isNotEmpty()) sb.append(',')
            if (start == prev) sb.append(start) else sb.append(start).append('-').append(prev)
            return sb.toString()
        }

        internal fun readStatusCpusAllowedList(statusPath: String): String {
            return runCatching {
                File(statusPath).useLines { lines ->
                    lines.firstOrNull { it.startsWith("Cpus_allowed_list:") }
                        ?.substringAfter(':')
                        ?.trim()
                        ?.ifBlank { "?" }
                }
            }.getOrNull() ?: "?"
        }

        internal fun readCompactCgroup(cgroupPath: String): String {
            return runCatching {
                val entries = File(cgroupPath).readLines()
                    .mapNotNull { raw ->
                        val parts = raw.split(':', limit = 3)
                        if (parts.size < 3) return@mapNotNull null
                        val controller = parts[1].ifBlank { "v2" }
                        val path = parts[2].trim().ifBlank { "/" }
                        if (controller == "v2" || controller.contains("cpu") || controller.contains("sched") || controller.contains("stune")) {
                            "$controller=$path"
                        } else {
                            null
                        }
                    }
                    .distinct()
                entries.ifEmpty { listOf("unreadable") }.joinToString(",")
            }.getOrDefault("unreadable")
        }

        internal fun formatClusterFrequencies(entries: List<CpuFreqEntry>): String {
            if (entries.isEmpty()) return "sysfs:restricted"
            val parts = mutableListOf<String>()
            var idx = 0
            while (idx < entries.size) {
                val first = entries[idx]
                var endCpu = first.cpu
                var j = idx + 1
                while (
                    j < entries.size &&
                    entries[j].cpu == endCpu + 1 &&
                    entries[j].curMHz == first.curMHz &&
                    entries[j].scalingMaxMHz == first.scalingMaxMHz &&
                    entries[j].hwMaxMHz == first.hwMaxMHz
                ) {
                    endCpu = entries[j].cpu
                    j++
                }
                val cpuTag = if (first.cpu == endCpu) "c${first.cpu}" else "c${first.cpu}-$endCpu"
                val capTag = if (first.hwMaxMHz > 0L && first.scalingMaxMHz > 0L && first.hwMaxMHz - first.scalingMaxMHz >= 50L) {
                    "(hw${first.hwMaxMHz}!)"
                } else {
                    ""
                }
                parts.add("$cpuTag:${first.curMHz}/${first.scalingMaxMHz}$capTag")
                idx = j
            }
            return parts.joinToString(" ") + "MHz"
        }

        internal fun readClusterFrequenciesSummary(totalCpus: Int): String {
            val limit = totalCpus.coerceIn(1, 32)
            val entries = mutableListOf<CpuFreqEntry>()
            for (cpu in 0 until limit) {
                val base = "/sys/devices/system/cpu/cpu$cpu/cpufreq"
                val cur = runCatching { File("$base/scaling_cur_freq").readText().trim().toLongOrNull() }.getOrNull()
                val scalingMax = runCatching { File("$base/scaling_max_freq").readText().trim().toLongOrNull() }.getOrNull()
                val hwMax = runCatching { File("$base/cpuinfo_max_freq").readText().trim().toLongOrNull() }.getOrNull()
                val effMax = scalingMax ?: hwMax
                if (cur != null || effMax != null) {
                    entries.add(
                        CpuFreqEntry(
                            cpu = cpu,
                            curMHz = (cur ?: 0L) / 1000L,
                            scalingMaxMHz = (effMax ?: 0L) / 1000L,
                            hwMaxMHz = (hwMax ?: effMax ?: 0L) / 1000L
                        )
                    )
                }
            }
            return formatClusterFrequencies(entries)
        }

        internal fun thermalStatusName(status: Int): String = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE(0)"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT(1)"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE(2)"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE(3)"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL(4)"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY(5)"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN(6)"
            else -> "UNKNOWN($status)"
        }

        internal fun formatBenchmarkKernelDiagnostic(
            totalPhysicalCpus: Int,
            availProcessors: Int,
            procAllowedCpus: String,
            statusAllowedCpus: String,
            cgroupSummary: String,
            workerCount: Int,
            workerNiceMin: Int?,
            workerNiceMax: Int?,
            workerMaskCounts: Map<String, Int>,
            execThreadSummary: String?,
            freqSummary: String,
            thermalLabel: String,
            powerSave: Boolean?,
            batteryUnrestricted: Boolean?,
            scudoActive: Boolean,
            niceFixed: Int,
            affExpanded: Int,
            affClamped: Int,
            tag: String = "BenchDiag",
            uclampSummary: String? = null,
            onCpuSummary: String? = null,
            uclampFixed: Int = 0,
            uclampClamped: Int = 0
        ): String {
            val niceRange = if (workerNiceMin != null && workerNiceMax != null) {
                "$workerNiceMin..$workerNiceMax"
            } else {
                "?"
            }
            val masksText = if (workerMaskCounts.isEmpty()) {
                "none"
            } else {
                workerMaskCounts.entries.joinToString(",") { "${it.key}:${it.value}" }
            }
            val uclampPart = uclampSummary?.takeIf { it.isNotBlank() }?.let { " uclamp=$it" }.orEmpty()
            val onCpuPart = onCpuSummary?.takeIf { it.isNotBlank() }?.let { " onCpu={$it}" }.orEmpty()
            val execPart = execThreadSummary?.let { " · exec=$it" }.orEmpty()
            val uclampFixPart = if (uclampFixed > 0 || uclampClamped > 0) {
                ",uclampFix=$uclampFixed,uclampClamp=$uclampClamped"
            } else {
                ""
            }
            val line1 = "[$tag] cpus=$totalPhysicalCpus(avail=$availProcessors) proc_aff=$procAllowedCpus status_aff=$statusAllowedCpus · workers=$workerCount nice=$niceRange$uclampPart masks={$masksText}$onCpuPart$execPart"
            val line2 = "[$tag] cgroup=[$cgroupSummary] · freq=[$freqSummary] · thermal=$thermalLabel powerSave=${powerSave ?: "?"} battUnres=${batteryUnrestricted ?: "?"} scudo=${if (scudoActive) "on" else "off"} · normFix(nice=$niceFixed,affExp=$affExpanded,affClamp=$affClamped$uclampFixPart)"
            return "$line1\n$line2"
        }

        /**
         * Formats live active CPU core / thermal / frequency-cap status into a concise single-line
         * label for the ProcessingScreen subtle status footer.
         */
        fun formatLiveCpuSummary(
            status: LiveCpuStatus,
            strings: AppStrings = AppLanguageController.currentStrings()
        ): String {
            fun fmtGhz(mhz: Long): String = String.format(Locale.US, "%.2f GHz", mhz / 1000.0)
            return when {
                status.isCoreRestricted -> strings.cpuLiveRestricted(
                    status.activeCores,
                    status.totalCores,
                    status.allowedMask,
                    status.isThermalThrottled || status.isFreqCapped
                )
                status.isFreqCapped -> strings.cpuLiveThrottledWithFreq(
                    status.activeCores,
                    status.totalCores,
                    String.format(Locale.US, "%.2f", (status.topCurrentMaxMhz ?: 0L) / 1000.0),
                    fmtGhz(status.topHardwareMaxMhz ?: status.topCurrentMaxMhz ?: 0L)
                )
                status.isThermalThrottled -> strings.cpuLiveThermalThrottled(
                    status.activeCores,
                    status.totalCores
                )
                else -> {
                    val displayMhz = status.topCurrentMaxMhz ?: status.topHardwareMaxMhz
                    if (displayMhz != null && displayMhz > 0L) {
                        strings.cpuLiveActiveWithFreq(status.activeCores, status.totalCores, fmtGhz(displayMhz))
                    } else {
                        strings.cpuLiveActiveGeneric(status.activeCores, status.totalCores)
                    }
                }
            }
        }

        /**
         * Returns a concise hardware topology label (e.g., "8 çekirdek · Prime öncelikli").
         */
        fun describeCpuBoostSummary(
            strings: AppStrings = AppLanguageController.currentStrings()
        ): String {
            val topology = CpuTopology.current()
            val cores = topology.totalCores.coerceAtLeast(1)
            val maxFreqKhz = topology.maxFreqKhz

            return if (maxFreqKhz != null && maxFreqKhz > 0L) {
                val ghz = String.format(Locale.US, "%.2f GHz", maxFreqKhz / 1_000_000.0)
                strings.cpuBoostWithFreq(ghz, cores)
            } else {
                strings.cpuBoostGeneric(cores)
            }
        }
    }
}
