package com.editerya.service

/**
 * Thin, crash-safe JNI bridge to Linux `sched_setaffinity` / `sched_getaffinity`.
 *
 * Gracefully degrades to a no-op (`isLoaded == false`) on JVM unit tests (Robolectric) or any
 * environment where the native library is unavailable.
 */
object NativeCpuAffinity {

    val isLoaded: Boolean = runCatching {
        System.loadLibrary("cpu_affinity")
        true
    }.getOrDefault(false)

    /**
     * Pins thread [tid] (0 = current thread) to the intersection of [cpuIds] and the process's
     * currently permitted cgroup CPU set.
     */
    fun pinThreadToCpus(tid: Int, cpuIds: IntArray): Boolean {
        if (!isLoaded || cpuIds.isEmpty()) return false
        return runCatching {
            nativeSetThreadAffinity(tid, cpuIds) == 0
        }.getOrDefault(false)
    }

    /**
     * Restores thread [tid]'s affinity across all [totalCpus] cores.
     */
    fun resetThreadAffinity(tid: Int, totalCpus: Int): Boolean {
        if (!isLoaded || totalCpus <= 0) return false
        return runCatching {
            nativeResetThreadAffinity(tid, totalCpus) == 0
        }.getOrDefault(false)
    }

    const val NORM_FLAG_NICE_RESTORED = 1
    const val NORM_FLAG_AFFINITY_EXPANDED = 2
    const val NORM_FLAG_AFFINITY_STILL_CLAMPED = 4
    const val NORM_FLAG_UCLAMP_RESTORED = 8
    const val NORM_FLAG_UCLAMP_STILL_CLAMPED = 16

    data class ExecNormCounters(
        val niceFixed: Int,
        val affExpanded: Int,
        val affClamped: Int,
        val uclampFixed: Int,
        val uclampClamped: Int
    )

    data class ThreadSchedInfo(
        val policy: Int,
        val nice: Int?,
        val uclampMin: Int?,
        val uclampMax: Int?
    )

    private val execNiceRestored = java.util.concurrent.atomic.AtomicInteger(0)
    private val execAffinityExpanded = java.util.concurrent.atomic.AtomicInteger(0)
    private val execAffinityClamped = java.util.concurrent.atomic.AtomicInteger(0)
    private val execUclampRestored = java.util.concurrent.atomic.AtomicInteger(0)
    private val execUclampClamped = java.util.concurrent.atomic.AtomicInteger(0)

    fun resetExecNormalizationCounters() {
        execNiceRestored.set(0)
        execAffinityExpanded.set(0)
        execAffinityClamped.set(0)
        execUclampRestored.set(0)
        execUclampClamped.set(0)
    }

    fun recordExecNormalizationFlags(flags: Int) {
        if ((flags and NORM_FLAG_NICE_RESTORED) != 0) execNiceRestored.incrementAndGet()
        if ((flags and NORM_FLAG_AFFINITY_EXPANDED) != 0) execAffinityExpanded.incrementAndGet()
        if ((flags and NORM_FLAG_AFFINITY_STILL_CLAMPED) != 0) execAffinityClamped.incrementAndGet()
        if ((flags and NORM_FLAG_UCLAMP_RESTORED) != 0) execUclampRestored.incrementAndGet()
        if ((flags and NORM_FLAG_UCLAMP_STILL_CLAMPED) != 0) execUclampClamped.incrementAndGet()
    }

    fun readExecNormalizationCounters(): ExecNormCounters = ExecNormCounters(
        niceFixed = execNiceRestored.get(),
        affExpanded = execAffinityExpanded.get(),
        affClamped = execAffinityClamped.get(),
        uclampFixed = execUclampRestored.get(),
        uclampClamped = execUclampClamped.get()
    )

    /**
     * Zero-allocation native check for whether [tid] has been demoted (`nice > 0`, narrowed
     * `sched_getaffinity`, `SCHED_BATCH`/`SCHED_IDLE`, or per-task `uclamp.max < 1024`).
     */
    fun needsComputeNormalization(tid: Int = 0, totalCpus: Int): Boolean {
        if (!isLoaded || tid < 0) return false
        return runCatching {
            nativeNeedsComputeNormalization(tid, totalCpus)
        }.getOrDefault(false)
    }

    /**
     * Queries Linux `SYS_sched_getattr` + `getpriority` for [tid] (used only by one-shot
     * `-benchmark` diagnostics).
     */
    fun getThreadSchedInfo(tid: Int = 0): ThreadSchedInfo? {
        if (!isLoaded || tid < 0) return null
        val arr = runCatching { nativeGetThreadSchedInfo(tid) }.getOrNull() ?: return null
        if (arr.size < 4) return null
        return ThreadSchedInfo(
            policy = arr[0],
            nice = arr[1].takeIf { it in -20..19 },
            uclampMin = arr[2].takeIf { it in 0..1024 },
            uclampMax = arr[3].takeIf { it in 0..1024 }
        )
    }

    /**
     * Returns the CPU IDs currently allowed for this process by the Android kernel / cgroup.
     */
    fun getAllowedCpus(): IntArray {
        if (!isLoaded) return IntArray(0)
        return runCatching {
            nativeGetProcessAllowedCpus()
        }.getOrDefault(IntArray(0))
    }

    /**
     * Returns the CPU IDs currently allowed for a specific thread [tid] (0 = calling thread).
     */
    fun getThreadAllowedCpus(tid: Int = 0): IntArray {
        if (!isLoaded || tid < 0) return IntArray(0)
        return runCatching {
            nativeGetThreadAllowedCpus(tid)
        }.getOrDefault(IntArray(0))
    }

    /**
     * Normalizes thread [tid] (0 = calling thread) for Termux-parity software compute in one
     * native call: restores `nice > 0` back to `0` and expands any narrowed `sched_getaffinity`
     * mask across all [totalCpus] cores. Returns a bitmask of `NORM_FLAG_*` bits.
     */
    fun normalizeThreadForCompute(tid: Int = 0, totalCpus: Int): Int {
        if (!isLoaded || tid < 0 || totalCpus <= 0) return 0
        return runCatching {
            nativeNormalizeThreadForCompute(tid, totalCpus)
        }.getOrDefault(0)
    }

    /**
     * Returns the AArch64 SIMD capability bitmask probed via `getauxval(AT_HWCAP / AT_HWCAP2)`,
     * or 0 on non-ARM64 / JVM test environments.
     */
    fun getArm64SimdMask(): Int {
        if (!isLoaded) return 0
        return runCatching {
            nativeGetArm64SimdMask()
        }.getOrDefault(0)
    }

    /**
     * Temporarily redirects native `stderr` into a non-blocking pipe to capture `libx265`
     * `using cpu capabilities:` output during the one-shot 1-frame SIMD probe.
     */
    fun beginStderrCapture(): Boolean {
        if (!isLoaded) return false
        return runCatching { nativeBeginStderrCapture() }.getOrDefault(false)
    }

    /**
     * Restores native `stderr` and returns captured text (empty string if unavailable).
     */
    fun endStderrCapture(): String {
        if (!isLoaded) return ""
        return runCatching { nativeEndStderrCapture().orEmpty() }.getOrDefault("")
    }

    /**
     * Configures Bionic/Scudo page decay for heavy native video frame churn:
     * - `active = true`: switches from Zygote's immediate `M_DECAY_TIME = 0` purge to lazy decay
     *   (`M_DECAY_TIME = 1`), preventing `madvise`/page-fault kernel `stime` storms on 1080p/4K frames.
     * - `active = false`: restores `M_DECAY_TIME = 0` and triggers `M_PURGE` to release native RAM.
     */
    fun setAllocatorEncodingMode(active: Boolean): Boolean {
        if (!isLoaded) return false
        return runCatching { nativeSetAllocatorEncodingMode(active) }.getOrDefault(false)
    }

    @JvmStatic
    private external fun nativeSetThreadAffinity(tid: Int, cpuIds: IntArray): Int

    @JvmStatic
    private external fun nativeResetThreadAffinity(tid: Int, cpuCount: Int): Int

    @JvmStatic
    private external fun nativeGetProcessAllowedCpus(): IntArray

    @JvmStatic
    private external fun nativeGetThreadAllowedCpus(tid: Int): IntArray

    @JvmStatic
    private external fun nativeNeedsComputeNormalization(tid: Int, cpuCount: Int): Boolean

    @JvmStatic
    private external fun nativeGetThreadSchedInfo(tid: Int): IntArray

    @JvmStatic
    private external fun nativeNormalizeThreadForCompute(tid: Int, cpuCount: Int): Int

    @JvmStatic
    private external fun nativeGetArm64SimdMask(): Int

    @JvmStatic
    private external fun nativeBeginStderrCapture(): Boolean

    @JvmStatic
    private external fun nativeEndStderrCapture(): String?

    @JvmStatic
    private external fun nativeSetAllocatorEncodingMode(encodingActive: Boolean): Boolean
}
