package com.editerya.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.editerya.MainActivity
import com.editerya.R
import com.editerya.ai.AiModelManager
import com.editerya.domain.AiModelDownloadState
import com.editerya.domain.AiSubtitlePlanner
import com.editerya.domain.AppLanguageController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared reactive controller for background AI model downloads so UI state survives Activity
 * backgrounding, screen-off, and configuration changes seamlessly.
 */
object AiModelDownloadController {

    private val _state = MutableStateFlow(AiModelDownloadState())
    val state: StateFlow<AiModelDownloadState> = _state.asStateFlow()

    private val _refreshGeneration = MutableStateFlow(0L)
    val refreshGeneration: StateFlow<Long> = _refreshGeneration.asStateFlow()

    private val genCounter = AtomicLong(0L)

    internal fun updateState(newState: AiModelDownloadState) {
        _state.value = newState
    }

    internal fun clearErrorIfIdle() {
        val cur = _state.value
        if (!cur.isDownloading && !cur.errorMessage.isNullOrBlank()) {
            _state.value = AiModelDownloadState()
        }
    }

    internal fun notifyModelsChanged() {
        _refreshGeneration.value = genCounter.incrementAndGet()
    }
}

/**
 * Dedicated `dataSync` foreground service that downloads missing AI subtitle models in the
 * background with sliding partial WakeLock protection, HTTP Range resume, live progress
 * notification, and one-tap cancellation from both UI and the notification shade.
 */
class AiModelDownloadService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var bgGuard: BackgroundExecutionGuard
    private var downloadJob: Job? = null
    private val activeSessionToken = AtomicLong(0L)
    private val cancelRequested = AtomicBoolean(false)
    private var lastNotifyMs = 0L
    private var lastNotifyPct = -1

    override fun onCreate() {
        super.onCreate()
        AppLanguageController.init(applicationContext)
        bgGuard = BackgroundExecutionGuard(applicationContext)
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppLanguageController.init(applicationContext)
        when (intent?.action) {
            ACTION_CANCEL_DOWNLOAD -> {
                activeSessionToken.incrementAndGet()
                cancelRequested.set(true)
                downloadJob?.cancel()
                downloadJob = null
                bgGuard.stop()
                AiModelDownloadController.updateState(AiModelDownloadState())
                AiModelDownloadController.notifyModelsChanged()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_DOWNLOAD -> {
                if (downloadJob?.isActive == true) {
                    return START_NOT_STICKY
                }
                val sessionToken = activeSessionToken.incrementAndGet()
                cancelRequested.set(false)
                lastNotifyMs = 0L
                lastNotifyPct = -1

                val initialState = AiModelDownloadState(isDownloading = true)
                AiModelDownloadController.updateState(initialState)
                startForegroundCompat(buildNotification(initialState))
                bgGuard.start(serviceScope)
                launchDownload(sessionToken, startId)
                return START_NOT_STICKY
            }
            else -> {
                if (downloadJob?.isActive != true) {
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        activeSessionToken.incrementAndGet()
        cancelRequested.set(true)
        downloadJob?.cancel()
        downloadJob = null
        bgGuard.stop()
        AiModelDownloadController.updateState(AiModelDownloadState())
        AiModelDownloadController.notifyModelsChanged()
        stopForegroundCompat()
        stopSelf(startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep background download alive even when user swipes app from recents
        bgGuard.ensureAlive()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        downloadJob?.cancel()
        downloadJob = null
        runCatching { bgGuard.stop() }
        runCatching { serviceScope.cancel() }
        super.onDestroy()
    }

    private fun launchDownload(
        sessionToken: Long,
        startId: Int
    ) {
        downloadJob = serviceScope.launch {
            try {
                val missing = AiModelManager.missingModelsForFullSuite(applicationContext)
                if (missing.isEmpty()) {
                    if (activeSessionToken.get() == sessionToken) {
                        AiModelDownloadController.updateState(AiModelDownloadState())
                        AiModelDownloadController.notifyModelsChanged()
                    }
                    return@launch
                }

                AiModelManager.downloadModels(
                    context = applicationContext,
                    models = missing,
                    onModelCompleted = {
                        AiModelDownloadController.notifyModelsChanged()
                    },
                    onProgress = { dl ->
                        if (cancelRequested.get() || activeSessionToken.get() != sessionToken) {
                            return@downloadModels
                        }
                        AiModelDownloadController.updateState(dl)
                        updateNotificationThrottled(dl)
                    }
                )

                if (activeSessionToken.get() == sessionToken) {
                    AiModelDownloadController.updateState(AiModelDownloadState())
                    AiModelDownloadController.notifyModelsChanged()
                }
            } catch (ce: CancellationException) {
                if (activeSessionToken.get() == sessionToken) {
                    AiModelDownloadController.updateState(AiModelDownloadState())
                    AiModelDownloadController.notifyModelsChanged()
                }
                throw ce
            } catch (t: Throwable) {
                if (activeSessionToken.get() == sessionToken) {
                    if (cancelRequested.get()) {
                        AiModelDownloadController.updateState(AiModelDownloadState())
                    } else {
                        val curS = AppLanguageController.currentStrings()
                        AiModelDownloadController.updateState(
                            AiModelDownloadState(
                                errorMessage = curS.aiSubErrDownloadFailed(t.message ?: curS.errUnknown)
                            )
                        )
                    }
                    AiModelDownloadController.notifyModelsChanged()
                }
            } finally {
                if (activeSessionToken.get() == sessionToken) {
                    bgGuard.stop()
                    stopForegroundCompat()
                    stopSelf(startId)
                }
            }
        }
    }

    private fun updateNotificationThrottled(dl: AiModelDownloadState) {
        val now = SystemClock.elapsedRealtime()
        val pct = dl.percent
        val boundary = lastNotifyMs == 0L || pct == 100 || (pct == 0 && lastNotifyPct != 0)
        if (!boundary && pct == lastNotifyPct && (now - lastNotifyMs) < 900L) return
        if (!boundary && (now - lastNotifyMs) < 550L) return
        lastNotifyMs = now
        lastNotifyPct = pct
        val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(dl)) }
    }

    private fun buildNotification(dl: AiModelDownloadState): Notification {
        val s = AppLanguageController.currentStrings()
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            3001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = Intent(this, AiModelDownloadService::class.java).apply {
            action = ACTION_CANCEL_DOWNLOAD
        }
        val cancelPending = PendingIntent.getService(
            this,
            3002,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (dl.totalModelsInBatch > 0) {
            s.aiSubDownloadingParallel(
                dl.activeModelIndex.coerceAtLeast(0),
                dl.totalModelsInBatch.coerceAtLeast(1)
            )
        } else {
            s.aiSubDownloadNotifTitle
        }

        val speedMb = dl.speedBytesPerSec / (1024.0 * 1024.0)
        val speedPart = if (speedMb >= 0.05) String.format(Locale.US, " · %.1f MB/s", speedMb) else ""
        val contentText = if (dl.totalBytes > 0L) {
            "${AiSubtitlePlanner.formatModelSize(dl.downloadedBytes)} / " +
                "${AiSubtitlePlanner.formatModelSize(dl.totalBytes)} (${dl.percent}%)$speedPart"
        } else {
            s.aiSubDownloadNotifTitle
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_ffmpeg)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setProgress(100, dl.percent, dl.totalBytes <= 0L)
            .addAction(0, s.aiSubActionCancel, cancelPending)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val s = AppLanguageController.currentStrings()
        val channel = NotificationChannel(
            CHANNEL_ID,
            s.aiSubDownloadNotifChannel,
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            }.onFailure {
                runCatching { startForeground(NOTIFICATION_ID, notification) }
            }
        } else {
            runCatching { startForeground(NOTIFICATION_ID, notification) }
        }
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    companion object {
        private const val CHANNEL_ID = "editerya_ai_model_downloads"
        private const val NOTIFICATION_ID = 4102

        const val ACTION_START_DOWNLOAD = "com.editerya.action.START_AI_MODEL_DOWNLOAD"
        const val ACTION_CANCEL_DOWNLOAD = "com.editerya.action.CANCEL_AI_MODEL_DOWNLOAD"

        fun startDownload(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, AiModelDownloadService::class.java).apply {
                action = ACTION_START_DOWNLOAD
            }
            ContextCompat.startForegroundService(appCtx, intent)
        }

        fun cancelDownload(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, AiModelDownloadService::class.java).apply {
                action = ACTION_CANCEL_DOWNLOAD
            }
            runCatching { appCtx.startService(intent) }
        }
    }
}
