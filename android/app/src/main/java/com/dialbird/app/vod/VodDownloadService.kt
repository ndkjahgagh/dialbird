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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.dialbird.app.MainActivity
import com.dialbird.app.R
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.recording.TransferWifiLock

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
    private val wakeLockLock = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    internal var wifiLock = TransferWifiLock.forContext("Dialbird:VodDownload") { this }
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
                if (pendingStartCount == 0 || timedOut) {
                    pendingStartCount = 0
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
        val intentGen = intent.getLongExtra(EXTRA_SESSION_GENERATION, sessionGeneration)

        // Android 15+ dataSync quota already expired for this session generation: refuse to
        // re-promote via startForeground() and immediately stop self (APP-P1-7).
        val blockedByTimeout = synchronized(stateLock) {
            if (timedOut && intentGen <= timedOutGeneration) {
                pendingStartCount = 0
                stopRequested = false
                isRunning = false
                true
            } else {
                false
            }
        }
        if (blockedByTimeout) {
            stopForegroundAndSelf(lastStartId)
            return START_NOT_STICKY
        }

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
            if (timedOut && intentGen <= timedOutGeneration) {
                pendingStartCount = 0
                stopRequested = false
                isRunning = false
                true
            } else if (!promoted) {
                // Fatal foreground promotion failure: clear pendingStartCount atomically so
                // VodDownloadService.stop() is never permanently wedged waiting on leaked counts.
                pendingStartCount = 0
                stopRequested = false
                isRunning = false
                true
            } else {
                pendingStartCount = (pendingStartCount - 1).coerceAtLeast(0)
                if (pendingStartCount == 0) {
                    val stopNow = stopRequested || activeCount <= 0
                    stopRequested = false
                    isRunning = !stopNow
                    stopNow
                } else {
                    isRunning = true
                    false
                }
            }
        }
        if (shouldStopNow) {
            stopForegroundAndSelf(lastStartId)
            return START_NOT_STICKY
        }
        // M170: Hold a bounded non-reference-counted PARTIAL_WAKE_LOCK while active downloads run
        // so the CPU does not suspend mid-transfer when the screen turns off, with a Wi-Fi lock so
        // the radio does not drop into power save.
        acquireTransferLocks()
        return START_NOT_STICKY
    }

    /**
     * Android 15+ (API 35+) `dataSync` foreground-service timeout hook.
     * Immediately checkpoints/pauses active downloads via registered listeners, latches
     * [timedOut] for the current generation so queued intents cannot re-promote after quota expiry,
     * and detaches the foreground service notification + stops self.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val effectiveStartId = maxOf(lastStartId, startId)
        lastTimeoutFgsTypeForTest = fgsType
        synchronized(stateLock) {
            timedOut = true
            timedOutGeneration = sessionGeneration
            pendingStartCount = 0
            stopRequested = false
            isRunning = false
        }
        for (listener in timeoutListeners) {
            runCatching { listener.onDownloadServiceTimeout(effectiveStartId, fgsType) }
        }
        stopForegroundAndSelf(effectiveStartId)
    }

    override fun onDestroy() {
        releaseTransferLocks()
        synchronized(stateLock) {
            isRunning = false
            pendingStartCount = 0
            stopRequested = false
        }
        removeNotification()
        super.onDestroy()
    }

    internal fun stopForegroundAndSelf(startId: Int) {
        releaseTransferLocks()
        synchronized(stateLock) {
            if (pendingStartCount == 0 || timedOut) {
                pendingStartCount = 0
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

    internal fun acquireTransferLocks() {
        synchronized(wakeLockLock) {
            runCatching {
                val wl = wakeLock ?: getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dialbird:VodDownload")
                    ?.apply { setReferenceCounted(false) }
                    ?.also { wakeLock = it }
                wl?.acquire(WAKE_LOCK_TIMEOUT_MS)
            }
            wifiLock.acquire()
        }
    }

    private fun releaseTransferLocks() {
        synchronized(wakeLockLock) {
            runCatching {
                val wl = wakeLock
                if (wl != null && wl.isHeld) {
                    wl.release()
                }
            }
            wifiLock.release()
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
        private const val WAKE_LOCK_TIMEOUT_MS = 6L * 60L * 60L * 1_000L
        private const val ACTION_START_OR_UPDATE = "com.dialbird.app.action.VOD_DOWNLOAD_UPDATE"
        private const val EXTRA_ACTIVE_COUNT = "extra_active_count"
        private const val EXTRA_ACTIVE_TITLE = "extra_active_title"
        private const val EXTRA_SESSION_GENERATION = "extra_session_generation"
        const val NOTIFICATION_CHANNEL_ID = "dialbird_vod_downloads"
        const val NOTIF_ID = 2830
        private const val REQ_OPEN = 2821

        private val stateLock = Any()
        internal var pendingStartCount: Int = 0
            private set
        @Volatile
        private var stopRequested: Boolean = false
        @Volatile
        internal var timedOut: Boolean = false
            private set
        private var sessionGeneration: Long = 0L
        private var timedOutGeneration: Long = -1L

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

        fun resetSessionTimeoutForNewUserDownload() {
            synchronized(stateLock) {
                if (timedOut) {
                    timedOut = false
                    sessionGeneration++
                }
            }
        }

        internal fun setRunningForTest(running: Boolean) {
            synchronized(stateLock) {
                isRunning = running
                if (!running) {
                    pendingStartCount = 0
                    stopRequested = false
                    timedOut = false
                    timedOutGeneration = -1L
                }
            }
        }

        internal fun setPendingStartCountForTest(count: Int) {
            synchronized(stateLock) {
                pendingStartCount = count.coerceAtLeast(0)
            }
        }

        fun startOrUpdate(context: Context, activeCount: Int, activeTitle: String?) {
            if (activeCount <= 0) {
                stop(context)
                return
            }
            val gen = synchronized(stateLock) {
                if (timedOut) return
                if (!isRunning && pendingStartCount == 0) {
                    sessionGeneration++
                }
                stopRequested = false
                pendingStartCount++
                sessionGeneration
            }
            val intent = Intent(context, VodDownloadService::class.java)
                .setAction(ACTION_START_OR_UPDATE)
                .putExtra(EXTRA_ACTIVE_COUNT, activeCount)
                .putExtra(EXTRA_ACTIVE_TITLE, activeTitle.orEmpty())
                .putExtra(EXTRA_SESSION_GENERATION, gen)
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
