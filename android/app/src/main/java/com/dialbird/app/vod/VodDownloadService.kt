package com.dialbird.app.vod

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.dialbird.app.MainActivity
import com.dialbird.app.R
import com.dialbird.app.i18n.AppLocaleContext

import java.util.concurrent.CopyOnWriteArraySet

/**
 * Foreground data-sync service keeping active offline VOD downloads alive while in background
 * and displaying a low-priority progress notification when notifications are permitted.
 */
class VodDownloadService : Service() {

    fun interface TimeoutListener {
        fun onDownloadServiceTimeout(startId: Int, fgsType: Int)
    }

    private var lastStartId: Int = 0
    internal var lastStoppedStartIdForTest: Int? = null
        private set
    internal var lastTimeoutFgsTypeForTest: Int? = null
        private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = maxOf(lastStartId, startId)
        if (intent == null) {
            val stopNow = synchronized(stateLock) {
                if (pendingStartCount == 0) {
                    stopRequested = false
                    isRunning = false
                    true
                } else {
                    false
                }
            }
            if (stopNow) {
                stopForegroundAndSelf(lastStartId)
            }
            return START_NOT_STICKY
        }
        val activeCount = intent.getIntExtra(EXTRA_ACTIVE_COUNT, 0)
        val activeTitle = intent.getStringExtra(EXTRA_ACTIVE_TITLE).orEmpty()
        // Complete foreground promotion unconditionally for ACTION_START_OR_UPDATE (sent via
        // startForegroundService) before honouring any concurrent stop() or zero-count shutdown.
        val notification = buildNotification(maxOf(activeCount, 1), activeTitle)
        val promoted = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
            true
        }.getOrDefault(false)
        val shouldStopNow = synchronized(stateLock) {
            pendingStartCount = (pendingStartCount - 1).coerceAtLeast(0)
            if (pendingStartCount == 0) {
                val stopNow = stopRequested || activeCount <= 0 || !promoted
                stopRequested = false
                isRunning = !stopNow
                stopNow
            } else {
                isRunning = promoted
                false
            }
        }
        if (!promoted && !shouldStopNow) {
            removeNotification()
            runCatching { stopSelfResult(lastStartId) }
            return START_NOT_STICKY
        }
        if (shouldStopNow) {
            stopForegroundAndSelf(lastStartId)
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    /**
     * Android 15+ (API 35+) `dataSync` foreground-service timeout hook.
     * Immediately checkpoints/pauses active downloads via registered listeners and detaches the
     * foreground service notification + stops self so the OS never throws
     * `ForegroundServiceDidNotStopInTimeException`.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val effectiveStartId = maxOf(lastStartId, startId)
        lastTimeoutFgsTypeForTest = fgsType
        synchronized(stateLock) {
            if (pendingStartCount == 0) {
                stopRequested = false
                isRunning = false
            }
        }
        for (listener in timeoutListeners) {
            runCatching { listener.onDownloadServiceTimeout(effectiveStartId, fgsType) }
        }
        stopForegroundAndSelf(effectiveStartId)
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            isRunning = false
            if (pendingStartCount == 0) {
                stopRequested = false
            }
        }
        removeNotification()
        super.onDestroy()
    }

    internal fun stopForegroundAndSelf(startId: Int) {
        synchronized(stateLock) {
            if (pendingStartCount == 0) {
                stopRequested = false
                isRunning = false
            }
        }
        lastStoppedStartIdForTest = startId
        removeNotification()
        runCatching {
            stopSelfResult(startId)
        }
    }

    private fun removeNotification() {
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) }
    }

    private fun ensureNotificationChannel() {
        val localized = AppLocaleContext.wrap(this)
        localized.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                localized.getString(R.string.notif_vod_download_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
            },
        )
    }

    private fun buildNotification(activeCount: Int, activeTitle: String): Notification {
        ensureNotificationChannel()
        val localized = AppLocaleContext.wrap(this)
        val titleArg = activeTitle.ifBlank { localized.getString(R.string.app_name) }
        val contentIntent = PendingIntent.getActivity(
            this,
            REQ_OPEN,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(localized, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dialbird)
            .setContentTitle(localized.getString(R.string.notif_vod_download_title, titleArg))
            .setContentText(localized.getString(R.string.notif_vod_download_body, activeCount))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .setContentIntent(contentIntent)
            .build()
    }

    companion object {
        private const val ACTION_START_OR_UPDATE = "com.dialbird.app.action.VOD_DOWNLOAD_UPDATE"
        private const val EXTRA_ACTIVE_COUNT = "extra_active_count"
        private const val EXTRA_ACTIVE_TITLE = "extra_active_title"
        const val NOTIFICATION_CHANNEL_ID = "dialbird_vod_downloads"
        const val NOTIF_ID = 2830
        private const val REQ_OPEN = 2821

        private val stateLock = Any()
        private var pendingStartCount: Int = 0
        @Volatile
        private var stopRequested: Boolean = false

        @Volatile
        var isRunning: Boolean = false
            private set

        private val timeoutListeners = CopyOnWriteArraySet<TimeoutListener>()

        fun registerTimeoutListener(listener: TimeoutListener) {
            timeoutListeners.add(listener)
        }

        fun unregisterTimeoutListener(listener: TimeoutListener) {
            timeoutListeners.remove(listener)
        }

        internal fun setRunningForTest(running: Boolean) {
            synchronized(stateLock) {
                isRunning = running
                if (!running) {
                    pendingStartCount = 0
                    stopRequested = false
                }
            }
        }

        fun startOrUpdate(context: Context, activeCount: Int, activeTitle: String?) {
            if (activeCount <= 0) {
                stop(context)
                return
            }
            synchronized(stateLock) {
                stopRequested = false
                pendingStartCount++
            }
            val intent = Intent(context, VodDownloadService::class.java)
                .setAction(ACTION_START_OR_UPDATE)
                .putExtra(EXTRA_ACTIVE_COUNT, activeCount)
                .putExtra(EXTRA_ACTIVE_TITLE, activeTitle.orEmpty())
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                synchronized(stateLock) {
                    pendingStartCount = (pendingStartCount - 1).coerceAtLeast(0)
                    if (pendingStartCount == 0 && !isRunning) {
                        stopRequested = false
                    }
                }
            }
        }

        fun stop(context: Context) {
            val stopImmediately = synchronized(stateLock) {
                if (!isRunning && pendingStartCount == 0) return
                stopRequested = true
                if (pendingStartCount > 0) {
                    // Defer stopService until onStartCommand completes startForeground() promotion
                    // so Android 12+ never raises ForegroundServiceDidNotStartInTimeException.
                    false
                } else {
                    isRunning = false
                    true
                }
            }
            if (stopImmediately) {
                runCatching {
                    context.stopService(Intent(context, VodDownloadService::class.java))
                }
            }
        }
    }
}
