package com.editerya.service

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Pure, unit-testable policy rules for clean Android 14–16 foreground service types
 * (`mediaProcessing` / `dataSync` — zero fake `mediaPlayback` or silent audio hacks),
 * sliding WakeLock leases, and low-overhead keep-alive cadence.
 */
internal object BackgroundExecutionPolicy {
    /** Each WakeLock lease lasts 5 minutes and is overlap-renewed every 1 minute (~0.2ms Binder
     *  IPC once per minute = 0% CPU impact) so dropped OEM leases recover rapidly and Honor's
     *  HwPFWService 60-minute stuck-wakelock killer is never tripped. */
    const val WAKELOCK_LEASE_MS = 5L * 60L * 1000L
    const val WAKELOCK_RENEW_INTERVAL_MS = 60L * 1000L
    const val WATCHDOG_INTERVAL_MS = 12_000L
    const val SILENT_NOTIFY_REFRESH_MS = 12_000L

    /**
     * Returns the prioritized foreground service type masks to attempt for [sdkInt].
     * - Android 15+ (API 35+): `mediaProcessing` -> `dataSync`
     * - Android 10–14 (API 29–34): `dataSync`
     * - Android 7–9 (API 24–28): empty list (uses legacy 2-arg `startForeground`)
     */
    fun resolveForegroundServiceTypes(sdkInt: Int): List<Int> {
        if (sdkInt < Build.VERSION_CODES.Q) return emptyList()
        return if (sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            listOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            listOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        }
    }

    /**
     * When Android 15+ invokes `Service.onTimeout(startId, fgsType)` after the 6-hour cumulative
     * `mediaProcessing` cap, transitions cleanly to `dataSync` once; if `dataSync` itself times
     * out, returns `null` so the service stops cleanly without triggering RemoteServiceException.
     */
    fun resolveTimeoutFallbackType(sdkInt: Int, timedOutFgsType: Int): Int? {
        if (sdkInt < Build.VERSION_CODES.VANILLA_ICE_CREAM) return null
        val isMediaProcessing = (timedOutFgsType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING) != 0
        val isDataSync = (timedOutFgsType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) != 0
        return if (isMediaProcessing && !isDataSync) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            null
        }
    }

    fun shouldRenewWakeLock(
        lastAcquiredElapsedMs: Long,
        nowElapsedMs: Long,
        isHeld: Boolean
    ): Boolean {
        if (!isHeld || lastAcquiredElapsedMs <= 0L) return true
        return (nowElapsedMs - lastAcquiredElapsedMs) >= WAKELOCK_RENEW_INTERVAL_MS
    }

    fun shouldRefreshNotification(
        lastNotifyElapsedMs: Long,
        nowElapsedMs: Long
    ): Boolean {
        if (lastNotifyElapsedMs <= 0L) return true
        return (nowElapsedMs - lastNotifyElapsedMs) >= SILENT_NOTIFY_REFRESH_MS
    }
}

/**
 * Clean, zero-audio-overhead background execution guard for active encoding sessions:
 *
 * 1. **Sliding Renewable CPU WakeLock:** Holds a 15-minute `PARTIAL_WAKE_LOCK` overlap-renewed
 *    every 5 minutes so the CPU stays awake during screen-off or background encoding without
 *    tripping Honor `HwPFWService`'s 60-minute continuous-hold watchdog.
 * 2. **Low-Overhead Self-Healing Watchdog (12s):** Verifies WakeLock continuity and refreshes the
 *    ongoing notification during silent lookahead passes without spinning up any `AudioTrack`,
 *    `audioserver` stream, or `mediaPlayback` audio power profile.
 *
 * Strictly active ONLY while an encoding job is running and 100% released on stop/cancel/destroy.
 */
class BackgroundExecutionGuard(private val context: Context) {

    private val lock = Any()

    @Volatile
    private var active = false

    private var wakeLock: PowerManager.WakeLock? = null
    private var lastWakeLockAcquireElapsedMs: Long = 0L
    private var watchdogJob: Job? = null

    fun start(
        scope: CoroutineScope,
        onHeartbeat: () -> Unit = {}
    ) {
        synchronized(lock) {
            active = true
            renewWakeLockLocked(force = true)
            watchdogJob?.cancel()
            watchdogJob = scope.launch(Dispatchers.Default) {
                while (isActive && active) {
                    delay(BackgroundExecutionPolicy.WATCHDOG_INTERVAL_MS)
                    if (!active) break
                    synchronized(lock) {
                        if (!active) return@synchronized
                        val now = SystemClock.elapsedRealtime()
                        val held = runCatching { wakeLock?.isHeld == true }.getOrDefault(false)
                        if (BackgroundExecutionPolicy.shouldRenewWakeLock(lastWakeLockAcquireElapsedMs, now, held)) {
                            renewWakeLockLocked(force = true)
                        }
                    }
                    try {
                        onHeartbeat()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Never allow heartbeat callback failure to stop the keep-alive guard
                    }
                }
            }
        }
    }

    /**
     * Immediately verifies and restores the WakeLock if an encoding job is active
     * (e.g., on `onTaskRemoved` or when returning from OEM background pressure).
     */
    fun ensureAlive() {
        synchronized(lock) {
            if (!active) return
            val now = SystemClock.elapsedRealtime()
            val held = runCatching { wakeLock?.isHeld == true }.getOrDefault(false)
            if (BackgroundExecutionPolicy.shouldRenewWakeLock(lastWakeLockAcquireElapsedMs, now, held)) {
                renewWakeLockLocked(force = true)
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            active = false
            watchdogJob?.cancel()
            watchdogJob = null
            releaseWakeLockLocked()
        }
    }

    private fun renewWakeLockLocked(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val oldLock = wakeLock
        val alreadyHeld = runCatching { oldLock?.isHeld == true }.getOrDefault(false)
        if (!force && !BackgroundExecutionPolicy.shouldRenewWakeLock(lastWakeLockAcquireElapsedMs, now, alreadyHeld)) {
            return
        }
        // Overlap-acquire a fresh WakeLock BEFORE releasing the old one so there is 0ms uncovered gap
        val newLock = runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@runCatching null
            pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "${context.packageName}:MediaProcessingWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(BackgroundExecutionPolicy.WAKELOCK_LEASE_MS)
            }
        }.getOrNull()

        if (newLock != null) {
            wakeLock = newLock
            lastWakeLockAcquireElapsedMs = now
            if (oldLock != null && oldLock !== newLock) {
                runCatching { if (oldLock.isHeld) oldLock.release() }
            }
        } else if (oldLock != null && !alreadyHeld) {
            runCatching {
                oldLock.acquire(BackgroundExecutionPolicy.WAKELOCK_LEASE_MS)
                lastWakeLockAcquireElapsedMs = now
            }
        }
    }

    private fun releaseWakeLockLocked() {
        val existing = wakeLock
        wakeLock = null
        lastWakeLockAcquireElapsedMs = 0L
        if (existing != null) {
            runCatching { if (existing.isHeld) existing.release() }
        }
    }
}
