package com.dialbird.app.player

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
import androidx.core.content.ContextCompat
import com.dialbird.app.MainActivity
import com.dialbird.app.R
import com.dialbird.app.i18n.AppLocaleContext

/**
 * Opt-in foreground service that keeps handheld Live TV audio alive when the app is backgrounded.
 * Stays completely stopped with zero overhead unless explicitly started by the mobile playback flow.
 */
class MediaPlaybackService : Service() {

    private var currentTitle: String = ""
    private var currentSubtitle: String = ""
    private var currentIsPlaying: Boolean = true
    private var foregroundActive: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                currentTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                currentSubtitle = intent.getStringExtra(EXTRA_SUBTITLE).orEmpty()
                currentIsPlaying = intent.getBooleanExtra(EXTRA_IS_PLAYING, true)
                try {
                    startForeground(
                        NOTIF_ID,
                        buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    )
                    if (!startRequested) {
                        stopForegroundAndExit()
                        return START_NOT_STICKY
                    }
                    foregroundActive = true
                    isRunning = true
                } catch (_: RuntimeException) {
                    foregroundActive = false
                    isRunning = false
                    startRequested = false
                    stopSelfResult(startId)
                }
            }
            ACTION_UPDATE -> {
                if (!foregroundActive) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                currentTitle = intent.getStringExtra(EXTRA_TITLE) ?: currentTitle
                currentSubtitle = intent.getStringExtra(EXTRA_SUBTITLE) ?: currentSubtitle
                currentIsPlaying = intent.getBooleanExtra(EXTRA_IS_PLAYING, currentIsPlaying)
                refreshNotification()
            }
            ACTION_TOGGLE_PAUSE -> {
                sendBroadcast(Intent(ACTION_TOGGLE_PAUSE).setPackage(packageName))
                if (!foregroundActive) stopSelfResult(startId)
            }
            ACTION_STOP -> {
                sendBroadcast(Intent(ACTION_STOP).setPackage(packageName))
                stopForegroundAndExit()
            }
            else -> {
                if (!foregroundActive) stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        sendBroadcast(Intent(ACTION_STOP).setPackage(packageName))
        stopForegroundAndExit()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        foregroundActive = false
        isRunning = false
        startRequested = false
        super.onDestroy()
    }

    private fun stopForegroundAndExit() {
        foregroundActive = false
        isRunning = false
        startRequested = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun ensureNotificationChannel() {
        val localized = AppLocaleContext.wrap(this)
        localized.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                localized.getString(R.string.notif_bg_audio_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = localized.getString(R.string.notif_bg_audio_channel_desc)
                setShowBadge(false)
            }
        )
    }

    private fun refreshNotification() {
        getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val localized = AppLocaleContext.wrap(this)
        val appName = localized.getString(R.string.app_name)
        val openIntent = Intent(this, MainActivity::class.java)
            .setAction(ACTION_OPEN_PLAYER)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val openPendingIntent = PendingIntent.getActivity(
            this,
            REQ_OPEN,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val togglePendingIntent = PendingIntent.getService(
            this,
            REQ_TOGGLE_PAUSE,
            Intent(this, MediaPlaybackService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQ_STOP,
            Intent(this, MediaPlaybackService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val toggleIcon = if (currentIsPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val toggleLabel = localized.getString(if (currentIsPlaying) R.string.common_pause else R.string.common_resume)

        return NotificationCompat.Builder(localized, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dialbird)
            .setContentTitle(currentTitle.ifBlank { appName })
            .setContentText(currentSubtitle.ifBlank { localized.getString(R.string.notif_bg_audio_playing) })
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(currentIsPlaying)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPendingIntent)
            .addAction(toggleIcon, toggleLabel, togglePendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, localized.getString(R.string.common_stop), stopPendingIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "com.dialbird.app.action.BG_AUDIO_START"
        const val ACTION_UPDATE = "com.dialbird.app.action.BG_AUDIO_UPDATE"
        const val ACTION_TOGGLE_PAUSE = "com.dialbird.app.action.BG_AUDIO_TOGGLE_PAUSE"
        const val ACTION_STOP = "com.dialbird.app.action.BG_AUDIO_STOP"
        const val ACTION_OPEN_PLAYER = "com.dialbird.app.action.BG_AUDIO_OPEN_PLAYER"

        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_SUBTITLE = "extra_subtitle"
        const val EXTRA_IS_PLAYING = "extra_is_playing"

        const val NOTIFICATION_CHANNEL_ID = "dialbird_background_live_audio"
        const val NOTIF_ID = 2810

        private const val REQ_OPEN = 2811
        private const val REQ_TOGGLE_PAUSE = 2812
        private const val REQ_STOP = 2813

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var startRequested: Boolean = false

        fun start(
            context: Context,
            title: String,
            subtitle: String = "",
            isPlaying: Boolean = true,
        ): Boolean {
            startRequested = true
            val intent = Intent(context, MediaPlaybackService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_SUBTITLE, subtitle)
                .putExtra(EXTRA_IS_PLAYING, isPlaying)
            val started = runCatching {
                ContextCompat.startForegroundService(context, intent)
                true
            }.getOrDefault(false)
            if (!started) startRequested = false
            return started
        }

        fun update(
            context: Context,
            title: String,
            subtitle: String = "",
            isPlaying: Boolean = true,
        ) {
            if (!isRunning) return
            val intent = Intent(context, MediaPlaybackService::class.java)
                .setAction(ACTION_UPDATE)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_SUBTITLE, subtitle)
                .putExtra(EXTRA_IS_PLAYING, isPlaying)
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            if (!isRunning && !startRequested) return
            isRunning = false
            startRequested = false
            runCatching {
                context.stopService(Intent(context, MediaPlaybackService::class.java))
            }
        }
    }
}
