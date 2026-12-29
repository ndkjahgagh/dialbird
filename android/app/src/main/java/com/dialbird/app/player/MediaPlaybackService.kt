package com.dialbird.app.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.MediaStyleNotificationHelper
import com.dialbird.app.MainActivity
import com.dialbird.app.R
import com.dialbird.app.i18n.AppLocaleContext
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Pure decisions for opt-in handheld background live audio. Kept free of Android types so they can
 * be unit tested; pure KMP rules delegate to [BackgroundAudioPolicy] in `:core-player-api`.
 */
object BackgroundPlaybackPolicy {

    data class Inputs(
        val isTvDevice: Boolean,
        val backgroundAudioEnabled: Boolean,
        val castActive: Boolean,
        val parentalUnlocked: Boolean,
        val singlePlayerOpen: Boolean,
        val isLiveStream: Boolean,
        val isPaused: Boolean,
        val hasError: Boolean,
        val contentAllowedWhileLocked: Boolean,
        val hasLocalPlayer: Boolean,
        val hasMediaSession: Boolean,
        val playWhenReady: Boolean,
        val playbackEnded: Boolean,
    )

    fun shouldContinueInBackground(i: Inputs): Boolean =
        BackgroundAudioPolicy.shouldContinueInBackground(
            BackgroundAudioPolicy.Inputs(
                isTvDevice = i.isTvDevice,
                backgroundAudioEnabled = i.backgroundAudioEnabled,
                castActive = i.castActive,
                parentalUnlocked = i.parentalUnlocked,
                singlePlayerOpen = i.singlePlayerOpen,
                isLiveStream = i.isLiveStream,
                isPaused = i.isPaused,
                hasError = i.hasError,
                contentAllowedWhileLocked = i.contentAllowedWhileLocked,
                hasLocalPlayer = i.hasLocalPlayer,
                hasMediaSession = i.hasMediaSession,
                playWhenReady = i.playWhenReady,
                playbackEnded = i.playbackEnded,
            )
        )

    enum class StartDecision { START, REFUSE_NOT_REQUESTED, REFUSE_TELEVISION, REFUSE_NO_SESSION }

    fun startDecision(startRequested: Boolean, isTelevision: Boolean, hasSession: Boolean): StartDecision =
        when (BackgroundAudioPolicy.startDecision(startRequested, isTelevision, hasSession)) {
            BackgroundAudioPolicy.StartDecision.START -> StartDecision.START
            BackgroundAudioPolicy.StartDecision.REFUSE_NOT_REQUESTED -> StartDecision.REFUSE_NOT_REQUESTED
            BackgroundAudioPolicy.StartDecision.REFUSE_TELEVISION -> StartDecision.REFUSE_TELEVISION
            BackgroundAudioPolicy.StartDecision.REFUSE_NO_SESSION -> StartDecision.REFUSE_NO_SESSION
        }

    fun isTelevisionLike(
        uiModeTelevision: Boolean,
        hasLeanback: Boolean,
        hasLegacyTelevision: Boolean,
        hasTouchscreen: Boolean,
        dpadNavigation: Boolean,
    ): Boolean = BackgroundAudioPolicy.isTelevisionLike(
        uiModeTelevision = uiModeTelevision,
        hasLeanback = hasLeanback,
        hasLegacyTelevision = hasLegacyTelevision,
        hasTouchscreen = hasTouchscreen,
        dpadNavigation = dpadNavigation,
    )

    fun shouldFallbackOnPromotionFailure(
        failedAttemptId: Long,
        activeAttemptId: Long,
        isHostForeground: Boolean,
        backgroundLiveAudioActive: Boolean,
    ): Boolean = BackgroundAudioPolicy.shouldFallbackOnPromotionFailure(
        failedAttemptId = failedAttemptId,
        activeAttemptId = activeAttemptId,
        isHostForeground = isHostForeground,
        backgroundLiveAudioActive = backgroundLiveAudioActive,
    )

    fun shouldExposeSession(serviceActive: Boolean, hasSession: Boolean): Boolean =
        BackgroundAudioPolicy.shouldExposeSession(serviceActive, hasSession)

    const val MISSING_SESSION_STOP_GRACE_MS = BackgroundAudioPolicy.MISSING_SESSION_STOP_GRACE_MS
    const val IDLE_STOP_GRACE_MS = BackgroundAudioPolicy.IDLE_STOP_GRACE_MS
    const val ERROR_STOP_GRACE_MS = BackgroundAudioPolicy.ERROR_STOP_GRACE_MS

    fun serviceStopDelayMs(hasSession: Boolean, playbackState: Int, hasPlayerError: Boolean): Long? = when {
        !hasSession -> MISSING_SESSION_STOP_GRACE_MS
        playbackState == Player.STATE_IDLE && hasPlayerError -> ERROR_STOP_GRACE_MS
        playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED -> IDLE_STOP_GRACE_MS
        else -> null
    }

    /** Live IPTV has no playlist; previous/next would only seek inside the live window. */
    val SESSION_BLOCKED_PLAYER_COMMANDS: IntArray = intArrayOf(
        Player.COMMAND_SEEK_TO_PREVIOUS,
        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_NEXT,
        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
    )
}

/**
 * Process-wide hand-off of the single Media3 [MediaSession] owned by [IptvPlayerPool] (slot 0,
 * single view) to [MediaPlaybackService]. The service never builds its own session, so there is
 * never a second session for the same player (duplicate session ids crash Media3).
 */
object BackgroundSessionRegistry {

    /** Implemented by the pool's session player so the service can set notification title/subtitle. */
    interface DisplayMetadataSink {
        fun setDisplayMetadata(title: String, subtitle: String)
    }

    interface Observer {
        fun onSessionPublished(session: MediaSession)
        fun onSessionWithdrawn(session: MediaSession)
    }

    @Volatile
    var current: MediaSession? = null
        private set

    private val observers = CopyOnWriteArraySet<Observer>()

    fun publish(session: MediaSession) {
        current = session
        observers.forEach { runCatching { it.onSessionPublished(session) } }
    }

    /** Must be called before [MediaSession.release]; observers detach synchronously on the main thread. */
    fun withdraw(session: MediaSession) {
        if (current === session) current = null
        observers.forEach { runCatching { it.onSessionWithdrawn(session) } }
    }

    internal fun addObserver(observer: Observer) {
        observers.add(observer)
    }

    internal fun removeObserver(observer: Observer) {
        observers.remove(observer)
    }
}

/**
 * Opt-in Media3 [MediaSessionService] that keeps handheld Live TV audio alive when the app is
 * backgrounded. It adopts the session owned by [IptvPlayerPool] (published via
 * [BackgroundSessionRegistry]); the foreground notification is the Media3 media notification
 * ([DefaultMediaNotificationProvider], MediaStyle, session token, system media controls / lockscreen
 * / Android 13+ media carousel). It stays completely stopped with zero overhead unless explicitly
 * started by the mobile background-audio flow (never on TV, never while casting, never while a
 * parental session is unlocked; see [BackgroundPlaybackPolicy.shouldContinueInBackground]).
 *
 * Not exported and declares no MediaSessionService intent filter: only in-process code (the media
 * notification's own controller) connects, and live TV has no playback resumption.
 */
@OptIn(UnstableApi::class)
class MediaPlaybackService : MediaSessionService() {

    private var currentTitle: String = ""
    private var currentSubtitle: String = ""
    private var foregroundActive: Boolean = false
    private var attachedSession: MediaSession? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val stopCheckRunnable = Runnable { onStopGraceElapsed() }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_PLAYER_ERROR)) {
                scheduleStopCheck()
            }
        }
    }

    private val registryObserver = object : BackgroundSessionRegistry.Observer {
        override fun onSessionPublished(session: MediaSession) {
            runOnMain { if (foregroundActive) attach(session) }
        }

        override fun onSessionWithdrawn(session: MediaSession) {
            runOnMain {
                if (attachedSession === session) {
                    detach()
                    scheduleStopCheck()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        val provider = DefaultMediaNotificationProvider.Builder(AppLocaleContext.wrap(this))
            .setNotificationId(NOTIF_ID)
            .setChannelId(NOTIFICATION_CHANNEL_ID)
            .setChannelName(R.string.notif_bg_audio_channel_name)
            .build()
        provider.setSmallIcon(R.drawable.ic_stat_dialbird)
        setMediaNotificationProvider(provider)
        BackgroundSessionRegistry.addObserver(registryObserver)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        val session = attachedSession
        return if (BackgroundPlaybackPolicy.shouldExposeSession(foregroundActive, session != null)) session else null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // Sticky restart after process death: the pool (and its session) are gone.
            val stopNow = synchronized(stateLock) { !foregroundActive && pendingStartCount == 0 }
            if (stopNow) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_START -> handleStart(intent, startId)
            ACTION_UPDATE -> {
                if (!foregroundActive) {
                    if (synchronized(stateLock) { pendingStartCount == 0 }) {
                        stopSelfResult(startId)
                    }
                    return START_NOT_STICKY
                }
                currentTitle = intent.getStringExtra(EXTRA_TITLE) ?: currentTitle
                currentSubtitle = intent.getStringExtra(EXTRA_SUBTITLE) ?: currentSubtitle
                applyDisplayMetadata()
            }
            ACTION_TOGGLE_PAUSE -> {
                // Legacy action (pre-Media3 notification); play/pause now goes through the session.
                sendBroadcast(Intent(ACTION_TOGGLE_PAUSE).setPackage(packageName))
                if (!foregroundActive && synchronized(stateLock) { pendingStartCount == 0 }) {
                    stopSelfResult(startId)
                }
            }
            ACTION_STOP -> {
                sendBroadcast(Intent(ACTION_STOP).setPackage(packageName))
                stopForegroundAndExit()
            }
            else -> {
                // Media3 notification actions / media buttons and Media3's own start-self intent.
                // Only forwarded during an active run: a stale notification action must never drive
                // the pool's player (MediaSession.getSession(uri) would still find it) after a stop.
                if (foregroundActive) {
                    super.onStartCommand(intent, flags, startId)
                } else {
                    // A stale PendingIntent may have used startForegroundService(); satisfy the
                    // foreground contract before stopping so the platform never crashes the app.
                    promoteThenExit()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent, startId: Int) {
        val attemptId = intent.getLongExtra(EXTRA_ATTEMPT_ID, 0L)
        currentTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        currentSubtitle = intent.getStringExtra(EXTRA_SUBTITLE).orEmpty()
        val session = BackgroundSessionRegistry.current
        val requested = synchronized(stateLock) { startRequested && !stopRequested }
        val decision = BackgroundPlaybackPolicy.startDecision(
            startRequested = requested,
            isTelevision = isTelevision(this),
            hasSession = session != null,
        )
        if (decision != BackgroundPlaybackPolicy.StartDecision.START || session == null) {
            promoteForContractAndDrain(attemptId)
            return
        }
        try {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                buildProvisionalNotification(session),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } catch (_: RuntimeException) {
            synchronized(stateLock) {
                pendingStartCount = 0
                stopRequested = false
                isRunning = false
                startRequested = false
            }
            foregroundActive = false
            if (attemptId > 0L) reportPromotionFailure(attemptId)
            stopSelfResult(startId)
            return
        }
        val shouldStopNow = synchronized(stateLock) {
            pendingStartCount = (pendingStartCount - 1).coerceAtLeast(0)
            if (pendingStartCount == 0 && (stopRequested || !startRequested)) {
                stopRequested = false
                startRequested = false
                isRunning = false
                true
            } else {
                isRunning = true
                false
            }
        }
        if (shouldStopNow) {
            stopForegroundAndExit()
            return
        }
        val alreadyAttached = foregroundActive && attachedSession === session
        foregroundActive = true
        // Media3 now owns the notification (same id/channel): it replaces the provisional one with the
        // MediaStyle notification and manages foreground state from the player's state.
        attach(session)
        if (alreadyAttached) {
            // A repeated START just re-posted the provisional notification over Media3's; Media3 only
            // re-posts on the next player event, so request the media notification again now.
            runCatching { onUpdateNotification(session, session.player.playWhenReady) }
        }
    }

    private fun promoteForContractAndDrain(attemptId: Long) {
        runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                buildProvisionalNotification(null),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        }
        val shouldExit = synchronized(stateLock) {
            pendingStartCount = (pendingStartCount - 1).coerceAtLeast(0)
            if (pendingStartCount == 0) {
                stopRequested = false
                startRequested = false
                isRunning = false
                true
            } else {
                false
            }
        }
        if (shouldExit) {
            stopForegroundAndExit()
        }
        if (attemptId > 0L) reportPromotionFailure(attemptId)
    }

    private fun attach(session: MediaSession) {
        if (attachedSession === session) {
            applyDisplayMetadata()
            scheduleStopCheck()
            return
        }
        detach()
        attachedSession = session
        applyDisplayMetadata()
        runCatching { session.player.addListener(playerListener) }
        if (!isSessionAdded(session)) addSession(session)
        scheduleStopCheck()
    }

    private fun detach() {
        val session = attachedSession ?: return
        attachedSession = null
        runCatching { session.player.removeListener(playerListener) }
        runCatching { if (isSessionAdded(session)) removeSession(session) }
    }

    private fun applyDisplayMetadata() {
        val sink = attachedSession?.player as? BackgroundSessionRegistry.DisplayMetadataSink ?: return
        val appName = AppLocaleContext.wrap(this).getString(R.string.app_name)
        sink.setDisplayMetadata(currentTitle.ifBlank { appName }, currentSubtitle)
    }

    private fun scheduleStopCheck() {
        mainHandler.removeCallbacks(stopCheckRunnable)
        if (!foregroundActive) return
        val delay = currentStopDelayMs() ?: return
        mainHandler.postDelayed(stopCheckRunnable, delay)
    }

    private fun currentStopDelayMs(): Long? {
        val player = attachedSession?.player
        return BackgroundPlaybackPolicy.serviceStopDelayMs(
            hasSession = player != null,
            playbackState = player?.playbackState ?: Player.STATE_IDLE,
            hasPlayerError = player?.playerError != null,
        )
    }

    private fun onStopGraceElapsed() {
        if (!foregroundActive || currentStopDelayMs() == null) return
        // Playback has stopped for good: tell the app to close the background player, then exit.
        sendBroadcast(Intent(ACTION_STOP).setPackage(packageName))
        stopForegroundAndExit()
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        // Only the adopted session of an active background run may post or promote a notification.
        if (!foregroundActive || session !== attachedSession) return
        super.onUpdateNotification(session, startInForegroundRequired)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        sendBroadcast(Intent(ACTION_STOP).setPackage(packageName))
        stopForegroundAndExit()
        // No session is attached any more, so Media3's default just stops the service.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        BackgroundSessionRegistry.removeObserver(registryObserver)
        mainHandler.removeCallbacks(stopCheckRunnable)
        foregroundActive = false
        synchronized(stateLock) {
            pendingStartCount = 0
            stopRequested = false
            isRunning = false
            startRequested = false
        }
        detach()
        // Never leave a session attached to a dead service (it would keep a listener to it).
        getSessions().forEach { runCatching { removeSession(it) } }
        removeNotification()
        super.onDestroy()
    }

    private fun promoteThenExit() {
        runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                buildProvisionalNotification(null),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        }
        stopForegroundAndExit()
    }

    private fun stopForegroundAndExit() {
        mainHandler.removeCallbacks(stopCheckRunnable)
        foregroundActive = false
        val canStopNow = synchronized(stateLock) {
            if (pendingStartCount == 0) {
                isRunning = false
                startRequested = false
                stopRequested = false
                true
            } else {
                // Another startForegroundService() is still in flight; keep stopRequested=true
                // so the arriving handleStart() promotes and exits cleanly.
                stopRequested = true
                startRequested = false
                isRunning = false
                false
            }
        }
        detach()
        if (!canStopNow) return
        removeNotification()
        stopSelf()
    }

    private fun removeNotification() {
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        // Media3 detaches (not removes) the notification while paused; make sure it goes away.
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post { block() }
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

    /**
     * Shown for the instant between startForeground() and Media3's first notification update (same
     * id/channel, so Media3 replaces it). Already MediaStyle with the session token when available.
     */
    private fun buildProvisionalNotification(session: MediaSession?): Notification {
        val localized = AppLocaleContext.wrap(this)
        val appName = localized.getString(R.string.app_name)
        return NotificationCompat.Builder(localized, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dialbird)
            .setContentTitle(currentTitle.ifBlank { appName })
            .setContentText(currentSubtitle.ifBlank { localized.getString(R.string.notif_bg_audio_playing) })
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPlayerPendingIntent(this))
            .apply { if (session != null) setStyle(MediaStyleNotificationHelper.MediaStyle(session)) }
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
        const val EXTRA_ATTEMPT_ID = "extra_attempt_id"

        const val NOTIFICATION_CHANNEL_ID = "dialbird_background_live_audio"
        const val NOTIF_ID = 2810

        private const val REQ_OPEN = 2811

        private val nextAttemptSeq = java.util.concurrent.atomic.AtomicLong(0L)
        // Activity stop and service promotion both run on the main looper. If promotion
        // fails first, the host has no active attempt yet. Latch that failure for stop.
        private val rejectedAttempt = java.util.concurrent.atomic.AtomicLong(0L)

        internal fun usableAttempt(id: Long): Long = if (rejectedAttempt.get() == id) 0L else id

        internal fun reportPromotionFailure(attemptId: Long) {
            rejectedAttempt.set(attemptId)
            onStartPromotionFailed?.invoke(attemptId)
        }

        @Volatile
        var onStartPromotionFailed: ((Long) -> Unit)? = null

        private val stateLock = Any()

        internal var pendingStartCount: Int = 0
            private set

        @Volatile
        internal var stopRequested: Boolean = false
            private set

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var startRequested: Boolean = false

        internal fun resetStateForTest() {
            rejectedAttempt.set(0L)
            synchronized(stateLock) {
                pendingStartCount = 0
                stopRequested = false
                isRunning = false
                startRequested = false
            }
        }

        internal fun setStateForTest(
            running: Boolean,
            pendingStarts: Int = 0,
            startRequested: Boolean = running || pendingStarts > 0,
            stopRequested: Boolean = false,
        ) {
            synchronized(stateLock) {
                this.isRunning = running
                this.pendingStartCount = pendingStarts.coerceAtLeast(0)
                this.startRequested = startRequested
                this.stopRequested = stopRequested
            }
        }

        /** Session activity / notification content intent: brings the app back to the player. */
        fun openPlayerPendingIntent(context: Context): PendingIntent {
            val openIntent = Intent(context, MainActivity::class.java)
                .setAction(ACTION_OPEN_PLAYER)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            return PendingIntent.getActivity(
                context,
                REQ_OPEN,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        fun isTelevision(context: Context): Boolean {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            val legacyTv = pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
            return BackgroundPlaybackPolicy.isTelevisionLike(
                uiModeTelevision = context.getSystemService(UiModeManager::class.java)?.currentModeType ==
                    Configuration.UI_MODE_TYPE_TELEVISION,
                hasLeanback = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK),
                hasLegacyTelevision = legacyTv,
                hasTouchscreen = pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN),
                dpadNavigation = context.resources.configuration.navigation == Configuration.NAVIGATION_DPAD,
            )
        }

        /** Starts foreground handoff and returns a non-zero attempt token, or 0L if refused immediately. */
        fun startTracked(
            context: Context,
            title: String,
            subtitle: String = "",
        ): Long {
            // No session to adopt (e.g. casting released slot 0) means no media notification: refuse
            // up front instead of starting a foreground service that would immediately exit.
            if (BackgroundSessionRegistry.current == null) return 0L
            val attemptId = nextAttemptSeq.incrementAndGet()
            synchronized(stateLock) {
                startRequested = true
                stopRequested = false
                pendingStartCount++
            }
            val intent = Intent(context, MediaPlaybackService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_SUBTITLE, subtitle)
                .putExtra(EXTRA_ATTEMPT_ID, attemptId)
            val started = runCatching {
                ContextCompat.startForegroundService(context, intent)
                true
            }.getOrDefault(false)
            if (!started) {
                synchronized(stateLock) {
                    pendingStartCount = (pendingStartCount - 1).coerceAtLeast(0)
                    if (pendingStartCount == 0 && !isRunning) {
                        startRequested = false
                        stopRequested = false
                    }
                }
                return 0L
            }
            return attemptId
        }

        fun update(
            context: Context,
            title: String,
            subtitle: String = "",
        ) {
            if (!isRunning) return
            val intent = Intent(context, MediaPlaybackService::class.java)
                .setAction(ACTION_UPDATE)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_SUBTITLE, subtitle)
            runCatching { context.startService(intent) }
        }

        internal fun requestStop(): Boolean = synchronized(stateLock) {
            if (!isRunning && !startRequested && pendingStartCount == 0) return false
            startRequested = false
            stopRequested = true
            if (pendingStartCount > 0) {
                // Defer stopService until handleStart() completes startForeground() promotion
                // so Android 12+ never raises ForegroundServiceDidNotStartInTimeException.
                false
            } else {
                isRunning = false
                stopRequested = false
                true
            }
        }

        fun stop(context: Context) {
            if (requestStop()) {
                runCatching {
                    context.stopService(Intent(context, MediaPlaybackService::class.java))
                }
            }
        }
    }
}
