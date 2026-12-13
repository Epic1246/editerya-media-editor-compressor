package com.editerya.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-overhead crash & native exit diagnostics:
 * - Installs a one-time [Thread.UncaughtExceptionHandler] wrapper in `onCreate` (0% CPU/RAM/I/O
 *   cost unless the process is actively terminating due to an uncaught exception).
 * - On next cold start (only while idle on IO thread), checks for a recorded uncaught stack trace
 *   or an Android 11+ [ApplicationExitInfo] (`REASON_CRASH` / `REASON_CRASH_NATIVE`) newer than
 *   the current APK `lastUpdateTime` so native `SIGSEGV`/`SIGABRT` tombstones are captured too.
 */
object CrashDiagnostics {

    private const val CRASH_FILE_NAME = "fflab_last_crash.txt"
    private const val PREFS_NAME = "fflab_crash_diag_prefs"
    private const val KEY_LAST_ACK_EXIT_TS = "last_ack_exit_ts_v1"

    private val handlerInstalled = AtomicBoolean(false)

    fun installUncaughtExceptionRecorder(context: Context) {
        if (!handlerInstalled.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())
                val report = buildString(2048) {
                    appendLine("=== Editerya Uncaught Crash Report ===")
                    appendLine("Time: $stamp")
                    appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT}, ${Build.DISPLAY})")
                    appendLine("Thread: ${thread.name} (id=${thread.id})")
                    appendLine()
                    appendLine(throwable.stackTraceToString())
                }
                File(appContext.filesDir, CRASH_FILE_NAME).writeText(report, Charsets.UTF_8)
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    /**
     * Reads and consumes any unseen crash report from the current APK version.
     * Must be called off the Main Thread (e.g. `Dispatchers.IO`) once when idle.
     */
    fun consumeLatestCrashReport(context: Context): String? {
        val appContext = context.applicationContext
        val prefs = runCatching {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()

        // 1) Prefer exact Kotlin/Java uncaught stack trace written by our handler
        val crashFile = File(appContext.filesDir, CRASH_FILE_NAME)
        if (crashFile.isFile) {
            val text = runCatching { crashFile.readText(Charsets.UTF_8).trim() }.getOrNull()
            runCatching { crashFile.delete() }
            prefs?.edit()?.putLong(KEY_LAST_ACK_EXIT_TS, System.currentTimeMillis())?.apply()
            if (!text.isNullOrEmpty()) {
                return text
            }
        }

        // 2) Fallback: Android 11+ (API 30+) ApplicationExitInfo for native SIGSEGV/SIGABRT crashes
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return runCatching {
                val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                    ?: return@runCatching null
                val pkgInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
                val minValidTs = maxOf(
                    pkgInfo.lastUpdateTime,
                    prefs?.getLong(KEY_LAST_ACK_EXIT_TS, 0L) ?: 0L
                )
                val exits = am.getHistoricalProcessExitReasons(appContext.packageName, 0, 5)
                val crashExit = exits.firstOrNull { info ->
                    info.timestamp > minValidTs &&
                        (info.reason == ApplicationExitInfo.REASON_CRASH ||
                            info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE)
                } ?: return@runCatching null

                prefs?.edit()?.putLong(KEY_LAST_ACK_EXIT_TS, crashExit.timestamp)?.apply()

                val reasonTag = if (crashExit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                    "REASON_CRASH_NATIVE (signal/status=${crashExit.status})"
                } else {
                    "REASON_CRASH (status=${crashExit.status})"
                }
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
                    .format(Date(crashExit.timestamp))
                val traceSnippet = runCatching {
                    crashExit.traceInputStream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                        val buf = CharArray(12_288)
                        val read = reader.read(buf)
                        if (read > 0) String(buf, 0, read) else ""
                    }.orEmpty()
                }.getOrDefault("")

                buildString(2048) {
                    appendLine("=== Editerya Process Exit Report ===")
                    appendLine("Time: $stamp")
                    appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT}, ${Build.DISPLAY})")
                    appendLine("Reason: $reasonTag")
                    if (!crashExit.description.isNullOrBlank()) {
                        appendLine("Description: ${crashExit.description}")
                    }
                    if (traceSnippet.isNotBlank()) {
                        appendLine()
                        appendLine(traceSnippet.trim())
                    }
                }.trim()
            }.getOrNull()
        }

        return null
    }
}
