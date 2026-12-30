package com.dialbird.app.cast

import android.content.Context
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.fragment.app.FragmentActivity
import androidx.mediarouter.app.MediaRouteChooserDialog
import androidx.mediarouter.app.MediaRouteChooserDialogFragment
import androidx.mediarouter.app.MediaRouteControllerDialog
import androidx.mediarouter.app.MediaRouteControllerDialogFragment
import androidx.mediarouter.media.MediaRouteSelector
import com.dialbird.app.ui.PlayQualityPolicies
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.CastStatusCodes
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.images.WebImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

// Keep rapid hardware-key steps cumulative during a short round trip. This target is
// never published as receiver state, and a missing acknowledgement expires automatically.
internal data class PendingCastVolume(val target: Double, val sentAtMs: Long) {
    fun baseForStep(reported: Double, nowMs: Long): Double =
        if (nowMs - sentAtMs in 0L until 500L) target else reported
}

/**
 * U03: Session- and receiver-media-bound identity for pending relative Cast seeks.
 * Any Cast session disconnect/change or receiver media/queue item change immediately invalidates
 * an in-flight relative seek accumulator.
 */
internal data class CastMediaIdentity(
    val sessionId: String,
    val mediaItemId: Int,
    val contentId: String,
    val loadGeneration: Long,
)

internal data class PendingCastRelativeSeek(
    val identity: CastMediaIdentity,
    val targetPositionMs: Long,
    val updatedAtMs: Long,
)

internal class CastRelativeSeekTracker(
    private val ttlMs: Long = DEFAULT_TTL_MS,
) {
    @Volatile
    private var pending: PendingCastRelativeSeek? = null

    fun currentPending(): PendingCastRelativeSeek? = pending

    fun clear() {
        pending = null
    }

    fun onIdentityChanged(currentIdentity: CastMediaIdentity?) {
        val cur = pending ?: return
        if (currentIdentity == null || cur.identity != currentIdentity) {
            pending = null
        }
    }

    fun onReceiverProgress(
        identity: CastMediaIdentity?,
        reportedPositionMs: Long,
        toleranceMs: Long = SETTLE_TOLERANCE_MS,
    ) {
        val cur = pending ?: return
        if (identity == null || cur.identity != identity) {
            pending = null
            return
        }
        if (abs(cur.targetPositionMs - reportedPositionMs) <= toleranceMs) {
            pending = null
        }
    }

    fun computeNextTarget(
        identity: CastMediaIdentity?,
        isLive: Boolean,
        allowsSeeking: Boolean,
        receiverPositionMs: Long,
        receiverDurationMs: Long,
        deltaMs: Long,
        nowMs: Long,
    ): Long? {
        if (identity == null || isLive || !allowsSeeking || receiverDurationMs <= 0L) {
            pending = null
            return null
        }
        val existing = pending?.takeIf {
            it.identity == identity && (nowMs - it.updatedAtMs) in 0L until ttlMs
        }
        val basePosMs = (existing?.targetPositionMs ?: receiverPositionMs).coerceIn(0L, receiverDurationMs)
        val safeDelta = deltaMs.coerceIn(-receiverDurationMs, receiverDurationMs)
        val target = (basePosMs + safeDelta).coerceIn(0L, receiverDurationMs)
        pending = PendingCastRelativeSeek(
            identity = identity,
            targetPositionMs = target,
            updatedAtMs = nowMs,
        )
        return target
    }

    companion object {
        internal const val DEFAULT_TTL_MS = 2_000L
        internal const val SETTLE_TOLERANCE_MS = 1_500L
    }
}

/**
 * Manages the Google Cast SDK lifecycle strictly on handheld phones/tablets with working GMS.
 * Never initializes [CastContext] or `MediaRouter` on Android TV / Google TV / Fire TV devices.
 */
class DialbirdCastController(
    private val appContext: Context,
) {
    private val _state = MutableStateFlow(CastSessionUiState())
    val state: StateFlow<CastSessionUiState> = _state.asStateFlow()

    private val _progress = MutableStateFlow(CastPlaybackProgress())
    val progress: StateFlow<CastPlaybackProgress> = _progress.asStateFlow()

    var onSessionConnected: ((deviceName: String, isResume: Boolean) -> Unit)? = null
    var onSessionDisconnected: ((lastPositionMs: Long, lastDurationMs: Long) -> Unit)? = null
    var onMediaError: ((CastErrorReason) -> Unit)? = null
    var onMediaEnded: (() -> Unit)? = null
    var onMediaCanceled: ((lastPositionMs: Long, lastDurationMs: Long) -> Unit)? = null
    var onRemoteMediaHydrated: ((CastTargetRef?) -> Unit)? = null
    /** `M180`: Invoked when CastContext initializes with no active connected session (clears stale persisted refs). */
    var onInitializedWithoutConnectedSession: (() -> Unit)? = null

    private val initInFlight = AtomicBoolean(false)
    @Volatile private var initialized = false
    @Volatile private var lastInitFailureElapsedMs: Long = Long.MIN_VALUE
    @Volatile private var released = false
    private var castContext: CastContext? = null
    private var routeSelector: MediaRouteSelector? = null
    private var activeSession: CastSession? = null
    private var observedClient: RemoteMediaClient? = null
    private var pendingVolume: PendingCastVolume? = null
    private val relativeSeekTracker = CastRelativeSeekTracker()
    private var lastLoadedHadCustomHeaders: Boolean = false
    private var lastReportedPlayerState: Int = MediaStatus.PLAYER_STATE_UNKNOWN
    private var expectingLoadStart: Boolean = false
    private var errorReportedForCurrentLoad: Boolean = false
    private var cancelReportedForCurrentLoad: Boolean = false
    private var awaitingResumeHydration: Boolean = false
    private var loadGeneration: Long = 0L
    private var expectedLoadRef: CastTargetRef? = null
    @Volatile private var stoppedUntilNextLoad: Boolean = false

    private val castDeviceListener = object : Cast.Listener() {
        override fun onVolumeChanged() {
            syncVolumeFromSession(activeSession)
        }
    }

    // The SDK can deliver work already queued before unregisterCallback. Each registration
    // gets its own identity so neither progress nor errors leak into the next receiver.
    private var mediaObserver = MediaObserver()

    private inner class MediaObserver : RemoteMediaClient.Callback() {
        private val current: Boolean get() = !released && mediaObserver === this

        val progress = RemoteMediaClient.ProgressListener { progressMs, durationMs ->
            if (current && matchesCurrentLoad(observedClient?.mediaInfo)) {
                val safePos = progressMs.coerceAtLeast(0L)
                relativeSeekTracker.onReceiverProgress(currentMediaIdentity(), safePos)
                _progress.value = CastPlaybackProgress(
                    positionMs = safePos,
                    durationMs = durationMs.coerceAtLeast(0L),
                )
            }
        }

        override fun onStatusUpdated() {
            if (current) syncRemoteMediaStatus(observedClient ?: return)
        }

        override fun onMetadataUpdated() {
            if (!current) return
            val info = observedClient?.mediaInfo ?: return
            if (!matchesCurrentLoad(info)) return
            val meta = info.metadata ?: return
            _state.update { cur ->
                cur.copy(
                    activeTitle = meta.getString(MediaMetadata.KEY_TITLE).orEmpty().ifBlank { cur.activeTitle },
                    activeSubtitle = meta.getString(MediaMetadata.KEY_SUBTITLE).orEmpty().ifBlank { cur.activeSubtitle },
                )
            }
        }

        override fun onMediaError(error: MediaError) {
            if (!current || stoppedUntilNextLoad || errorReportedForCurrentLoad) return
            if (expectingLoadStart && !matchesCurrentLoad(observedClient?.mediaInfo)) return
            relativeSeekTracker.clear()
            errorReportedForCurrentLoad = true
            expectingLoadStart = false
            val reason = classifyMediaError(error.detailedErrorCode)
            _state.update { it.copy(hasActiveMedia = false, isBuffering = false, errorReason = reason) }
            onMediaError?.invoke(reason)
        }
    }

    internal fun matchesCurrentLoadForTest(info: MediaInfo?): Boolean = matchesCurrentLoad(info)

    internal fun progressListenerForTest(): RemoteMediaClient.ProgressListener = mediaObserver.progress

    internal fun dispatchProgressUpdatedForTest(progressMs: Long, durationMs: Long) {
        mediaObserver.progress.onProgressUpdated(progressMs, durationMs)
    }

    internal fun dispatchMediaErrorForTest(detailedErrorCode: Int) {
        mediaObserver.onMediaError(MediaError.Builder().setDetailedErrorCode(detailedErrorCode).build())
    }

    internal fun pendingOnInitializedCountForTest(): Int = pendingOnInitialized.size

    internal fun setInitInFlightForTest(inFlight: Boolean) {
        initInFlight.set(inFlight)
    }

    private fun classifyMediaError(detailedErrorCode: Int?): CastErrorReason {
        val code = detailedErrorCode ?: 0
        return when {
            code in 102..104 -> CastErrorReason.NETWORK_UNREACHABLE
            code in 100..199 || code in 300..399 -> CastErrorReason.UNSUPPORTED_FORMAT_OR_HEADERS
            lastLoadedHadCustomHeaders -> CastErrorReason.UNSUPPORTED_FORMAT_OR_HEADERS
            else -> CastErrorReason.LOAD_FAILED
        }
    }

    fun currentRemoteTargetRef(): CastTargetRef? =
        runCatching { CastTargetRef.fromJsonObject(observedClient?.mediaInfo?.customData) }.getOrNull()

    fun currentRemoteContentHash(): String? = runCatching {
        val info = observedClient?.mediaInfo ?: return@runCatching null
        val url = info.contentUrl?.takeIf { it.isNotBlank() } ?: info.contentId
        CastTargetRef.computeContentHash(url).takeIf { it.isNotEmpty() }
    }.getOrNull()

    fun isRemoteMediaIdle(): Boolean {
        val status = observedClient?.mediaStatus ?: return true
        val state = status.playerState
        return status.mediaInfo == null ||
            state == MediaStatus.PLAYER_STATE_IDLE ||
            state == MediaStatus.PLAYER_STATE_UNKNOWN
    }

    fun isAwaitingResumeHydration(): Boolean = awaitingResumeHydration

    fun currentSessionId(): String? =
        runCatching { activeSession?.sessionId }.getOrNull()?.takeIf { it.isNotBlank() }

    fun currentDeviceId(): String? =
        runCatching { activeSession?.castDevice?.deviceId }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    private fun currentMediaIdentity(client: RemoteMediaClient? = observedClient): CastMediaIdentity? {
        val sessionId = currentSessionId() ?: return null
        val status = client?.mediaStatus ?: return null
        val info = status.mediaInfo ?: return null
        val contentId = info.contentUrl?.takeIf { it.isNotBlank() }
            ?: info.contentId.takeIf { it.isNotBlank() }
            ?: return null
        return CastMediaIdentity(
            sessionId = sessionId,
            mediaItemId = status.currentItemId,
            contentId = contentId,
            loadGeneration = loadGeneration,
        )
    }

    private fun matchesCurrentLoad(info: MediaInfo?): Boolean {
        if (stoppedUntilNextLoad) return false
        val expected = expectedLoadRef ?: return true
        if (info == null) return false
        val url = info.contentUrl?.takeIf { it.isNotBlank() } ?: info.contentId
        return matchesLoadIdentity(expected, CastTargetRef.fromJsonObject(info.customData), CastTargetRef.computeContentHash(url))
    }

    private fun syncRemoteMediaStatus(client: RemoteMediaClient) {
        val status = client.mediaStatus
        val playerState = status?.playerState ?: MediaStatus.PLAYER_STATE_IDLE
        val idleReason = status?.idleReason ?: MediaStatus.IDLE_REASON_NONE
        val info = status?.mediaInfo
        if ((stoppedUntilNextLoad || info != null || expectingLoadStart) && !matchesCurrentLoad(info)) return
        val meta = info?.metadata
        val streamIsLive = info?.streamType == MediaInfo.STREAM_TYPE_LIVE
        val durationMs = info?.streamDuration?.takeIf { it > 0L } ?: 0L
        val canSeekNow = canSeekMedia(
            isLive = streamIsLive,
            durationMs = durationMs,
            active = playerState == MediaStatus.PLAYER_STATE_PLAYING ||
                playerState == MediaStatus.PLAYER_STATE_PAUSED ||
                playerState == MediaStatus.PLAYER_STATE_BUFFERING,
            supportsSeek = status?.isMediaCommandSupported(MediaStatus.COMMAND_SEEK) == true,
        )

        val reportedProgress = if (!streamIsLive && durationMs > 0L) {
            val posMs = runCatching { client.approximateStreamPosition }.getOrDefault(0L)
                .coerceIn(0L, durationMs)
            CastPlaybackProgress(positionMs = posMs, durationMs = durationMs)
        } else if (streamIsLive) {
            val posMs = runCatching { client.approximateStreamPosition }.getOrDefault(0L)
                .coerceAtLeast(0L)
            CastPlaybackProgress(positionMs = posMs, durationMs = 0L)
        } else {
            CastPlaybackProgress()
        }

        val wasActive = lastReportedPlayerState == MediaStatus.PLAYER_STATE_PLAYING ||
            lastReportedPlayerState == MediaStatus.PLAYER_STATE_BUFFERING ||
            lastReportedPlayerState == MediaStatus.PLAYER_STATE_PAUSED ||
            lastReportedPlayerState == MediaStatus.PLAYER_STATE_LOADING
        val preservePendingStart = (
            expectingLoadStart ||
                playerState == MediaStatus.PLAYER_STATE_LOADING ||
                playerState == MediaStatus.PLAYER_STATE_BUFFERING
            ) &&
            reportedProgress.durationMs <= 0L &&
            reportedProgress.positionMs == 0L &&
            _progress.value.positionMs > 0L
        if (!preservePendingStart) {
            _progress.value = selectStatusProgress(_progress.value, reportedProgress, wasActive && playerState == MediaStatus.PLAYER_STATE_IDLE)
        }
        val activeIdentity = if (canSeekNow && !streamIsLive) currentMediaIdentity(client) else null
        relativeSeekTracker.onIdentityChanged(activeIdentity)
        if (activeIdentity != null) {
            relativeSeekTracker.onReceiverProgress(activeIdentity, reportedProgress.positionMs)
        }
        lastReportedPlayerState = playerState

        val isTransientStopBeforeLoad = expectingLoadStart &&
            playerState == MediaStatus.PLAYER_STATE_IDLE &&
            (idleReason == MediaStatus.IDLE_REASON_NONE || idleReason == MediaStatus.IDLE_REASON_INTERRUPTED)

        if (playerState == MediaStatus.PLAYER_STATE_PLAYING ||
            playerState == MediaStatus.PLAYER_STATE_BUFFERING ||
            playerState == MediaStatus.PLAYER_STATE_PAUSED
        ) {
            expectingLoadStart = false
        }

        _state.update { cur ->
            cur.copy(
                hasActiveMedia = expectingLoadStart || playerState == MediaStatus.PLAYER_STATE_PLAYING ||
                    playerState == MediaStatus.PLAYER_STATE_PAUSED || playerState == MediaStatus.PLAYER_STATE_BUFFERING ||
                    playerState == MediaStatus.PLAYER_STATE_LOADING,
                activeTitle = meta?.getString(MediaMetadata.KEY_TITLE).orEmpty().ifBlank { cur.activeTitle },
                activeSubtitle = meta?.getString(MediaMetadata.KEY_SUBTITLE).orEmpty().ifBlank { cur.activeSubtitle },
                isLive = if (info != null) streamIsLive else cur.isLive,
                isPaused = playerState == MediaStatus.PLAYER_STATE_PAUSED,
                isBuffering = isTransientStopBeforeLoad ||
                    playerState == MediaStatus.PLAYER_STATE_BUFFERING ||
                    playerState == MediaStatus.PLAYER_STATE_LOADING,
                canSeek = canSeekNow,
                errorReason = if (playerState == MediaStatus.PLAYER_STATE_PLAYING) CastErrorReason.NONE else cur.errorReason,
            )
        }

        if (awaitingResumeHydration && playerState != MediaStatus.PLAYER_STATE_UNKNOWN) {
            awaitingResumeHydration = false
            val hydratedRef = if (playerState == MediaStatus.PLAYER_STATE_IDLE || info == null) {
                null
            } else {
                CastTargetRef.fromJsonObject(info.customData)
            }
            onRemoteMediaHydrated?.invoke(hydratedRef)
        }

        if (playerState == MediaStatus.PLAYER_STATE_IDLE) {
            relativeSeekTracker.clear()
            when (idleReason) {
                MediaStatus.IDLE_REASON_FINISHED -> {
                    if (!expectingLoadStart) {
                        // Save progress before retiring this load. A multi-part callback can
                        // synchronously start a new load on the same receiver.
                        val finishedGeneration = loadGeneration
                        if (wasActive) onMediaEnded?.invoke()
                        if (finishedGeneration == loadGeneration) {
                            loadGeneration++
                            stoppedUntilNextLoad = true
                            expectedLoadRef = null
                            _state.update { it.withoutFinishedMedia() }
                            _progress.value = CastPlaybackProgress()
                        }
                    }
                }
                MediaStatus.IDLE_REASON_ERROR -> {
                    if ((wasActive || expectingLoadStart) && !errorReportedForCurrentLoad) {
                        errorReportedForCurrentLoad = true
                        expectingLoadStart = false
                        val reason = if (lastLoadedHadCustomHeaders) {
                            CastErrorReason.UNSUPPORTED_FORMAT_OR_HEADERS
                        } else {
                            CastErrorReason.LOAD_FAILED
                        }
                        _state.update { it.copy(hasActiveMedia = false, isBuffering = false, errorReason = reason) }
                        onMediaError?.invoke(reason)
                    }
                }
                MediaStatus.IDLE_REASON_CANCELED,
                MediaStatus.IDLE_REASON_INTERRUPTED -> {
                    val isExternalStop = idleReason == MediaStatus.IDLE_REASON_CANCELED || !expectingLoadStart
                    if (isExternalStop && (wasActive || expectingLoadStart) && !cancelReportedForCurrentLoad) {
                        val lastProgress = _progress.value
                        cancelReportedForCurrentLoad = true
                        lastReportedPlayerState = MediaStatus.PLAYER_STATE_IDLE
                        expectingLoadStart = false
                        awaitingResumeHydration = false
                        _state.update { cur ->
                            cur.copy(
                                hasActiveMedia = false,
                                activeTitle = "",
                                activeSubtitle = "",
                                activeArtworkUrl = "",
                                isPaused = false,
                                isBuffering = false,
                                canSeek = false,
                                errorReason = CastErrorReason.NONE,
                            )
                        }
                        _progress.value = CastPlaybackProgress()
                        onMediaCanceled?.invoke(lastProgress.positionMs, lastProgress.durationMs)
                    }
                }
                MediaStatus.IDLE_REASON_NONE -> {
                    if (wasActive && !expectingLoadStart && info == null && !cancelReportedForCurrentLoad) {
                        val lastProgress = _progress.value
                        cancelReportedForCurrentLoad = true
                        lastReportedPlayerState = MediaStatus.PLAYER_STATE_IDLE
                        awaitingResumeHydration = false
                        _state.update { cur ->
                            cur.copy(
                                hasActiveMedia = false,
                                activeTitle = "",
                                activeSubtitle = "",
                                activeArtworkUrl = "",
                                isPaused = false,
                                isBuffering = false,
                                canSeek = false,
                                errorReason = CastErrorReason.NONE,
                            )
                        }
                        _progress.value = CastPlaybackProgress()
                        onMediaCanceled?.invoke(lastProgress.positionMs, lastProgress.durationMs)
                    }
                }
            }
        }
    }

    private val sessionManagerListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) {
            if (released) return
            _state.update {
                it.copy(
                    connectionState = CastConnectionState.CONNECTING,
                    deviceName = session.castDevice?.friendlyName.orEmpty(),
                    deviceId = session.castDevice?.deviceId?.trim().orEmpty(),
                    errorReason = CastErrorReason.NONE,
                )
            }
        }

        override fun onSessionStarted(session: CastSession, sessionId: String) {
            attachSession(session, isResume = false)
        }

        override fun onSessionStartFailed(session: CastSession, error: Int) {
            if (released || (activeSession != null && activeSession !== session)) return
            detachSession(notifyDisconnected = false)
            _state.update {
                it.copy(
                    connectionState = CastConnectionState.DISCONNECTED,
                    deviceName = "",
                    deviceId = "",
                    isBuffering = false,
                    errorReason = CastErrorReason.SESSION_START_FAILED,
                )
            }
            onMediaError?.invoke(CastErrorReason.SESSION_START_FAILED)
        }

        override fun onSessionEnding(session: CastSession) = Unit

        override fun onSessionEnded(session: CastSession, error: Int) {
            if (released || (activeSession != null && activeSession !== session)) return
            detachSession(notifyDisconnected = true)
        }

        override fun onSessionResuming(session: CastSession, sessionId: String) {
            if (released) return
            _state.update {
                it.copy(
                    connectionState = CastConnectionState.CONNECTING,
                    deviceName = session.castDevice?.friendlyName.orEmpty(),
                    deviceId = session.castDevice?.deviceId?.trim().orEmpty(),
                )
            }
        }

        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            attachSession(session, isResume = true)
        }

        override fun onSessionResumeFailed(session: CastSession, error: Int) {
            if (released || (activeSession != null && activeSession !== session)) return
            detachSession(notifyDisconnected = true)
        }

        override fun onSessionSuspended(session: CastSession, reason: Int) {
            if (released || activeSession !== session) return
            relativeSeekTracker.clear()
            _state.update { it.copy(connectionState = CastConnectionState.CONNECTING, canSeek = false) }
        }
    }

    private val pendingOnInitialized = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /**
     * Lightweight capability check (`H09`) that determines whether the Cast button can be shown on
     * handhelds without initializing `CastContext` or `MediaRouter` on app startup.
     */
    fun checkSupportWithoutInit(isTvDevice: Boolean): Boolean {
        if (released || isTvDevice) {
            _state.update { it.copy(isSupported = false) }
            return false
        }
        val hasGms = runCatching {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(appContext) == ConnectionResult.SUCCESS
        }.getOrDefault(false)
        val allowed = PlayQualityPolicies.isCastAllowedForDevice(isTvDevice = false, hasGooglePlayServices = hasGms)
        _state.update { it.copy(isSupported = allowed) }
        return allowed
    }

    /**
     * Initializes Google Cast asynchronously if and only if running on a handheld phone/tablet
     * with working Google Play Services. On TV devices, exits immediately without loading GMS.
     */
    fun initializeIfAllowed(isTvDevice: Boolean, onReady: (() -> Unit)? = null) {
        if (released || isTvDevice) return
        if (initialized) {
            onReady?.invoke()
            return
        }
        val nowMs = monotonicElapsedMs()
        val prevFail = lastInitFailureElapsedMs
        if (prevFail != Long.MIN_VALUE && nowMs - prevFail < INIT_RETRY_COOLDOWN_MS) return
        if (onReady != null) {
            pendingOnInitialized.add(onReady)
        }
        if (!initInFlight.compareAndSet(false, true)) return

        val hasGms = runCatching {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(appContext) == ConnectionResult.SUCCESS
        }.getOrDefault(false)
        if (!PlayQualityPolicies.isCastAllowedForDevice(isTvDevice = isTvDevice, hasGooglePlayServices = hasGms)) {
            lastInitFailureElapsedMs = monotonicElapsedMs()
            initInFlight.set(false)
            pendingOnInitialized.clear()
            return
        }

        runCatching {
            val mainExecutor = ContextCompat.getMainExecutor(appContext)
            CastContext.getSharedInstance(appContext, mainExecutor)
                .addOnSuccessListener(mainExecutor) { ctx ->
                    if (released) {
                        initInFlight.set(false)
                        pendingOnInitialized.clear()
                        return@addOnSuccessListener
                    }
                    castContext = ctx
                    initialized = true
                    lastInitFailureElapsedMs = Long.MIN_VALUE
                    initInFlight.set(false)
                    val selector = ctx.mergedSelector ?: MediaRouteSelector.Builder()
                        .addControlCategory(
                            CastMediaControlIntent.categoryForCast(
                                CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID,
                            ),
                        )
                        .build()
                    routeSelector = selector
                    ctx.sessionManager.addSessionManagerListener(sessionManagerListener, CastSession::class.java)
                    _state.update { it.copy(isSupported = true) }
                    val connectedSession = ctx.sessionManager.currentCastSession?.takeIf { it.isConnected }
                    if (connectedSession != null) {
                        attachSession(connectedSession, isResume = true)
                    } else {
                        onInitializedWithoutConnectedSession?.invoke()
                    }
                    val callbacks = ArrayList(pendingOnInitialized)
                    pendingOnInitialized.clear()
                    callbacks.forEach { cb -> runCatching { cb() } }
                }
                .addOnFailureListener(mainExecutor) {
                    lastInitFailureElapsedMs = monotonicElapsedMs()
                    initInFlight.set(false)
                    pendingOnInitialized.clear()
                    _state.update { it.copy(isSupported = false) }
                }
        }.onFailure {
            lastInitFailureElapsedMs = monotonicElapsedMs()
            initInFlight.set(false)
            pendingOnInitialized.clear()
            _state.update { it.copy(isSupported = false) }
        }
    }

    private fun monotonicElapsedMs(): Long = runCatching {
        android.os.SystemClock.elapsedRealtime()
    }.getOrElse {
        System.nanoTime() / 1_000_000L
    }

    fun hasActiveRemoteMedia(): Boolean {
        val client = observedClient ?: return false
        val playerState = client.mediaStatus?.playerState ?: MediaStatus.PLAYER_STATE_IDLE
        return client.hasMediaSession() && playerState != MediaStatus.PLAYER_STATE_IDLE
    }

    private fun attachSession(session: CastSession, isResume: Boolean) {
        if (released) return
        val sameReceiver = isResume && activeSession === session
        detachObservedClient()
        if (!sameReceiver) {
            expectedLoadRef = null
            lastLoadedHadCustomHeaders = false
            _progress.value = CastPlaybackProgress()
        }
        activeSession?.let { prev -> runCatching { prev.removeCastListener(castDeviceListener) } }
        activeSession = session
        runCatching { session.addCastListener(castDeviceListener) }

        val client = session.remoteMediaClient
        observedClient = client
        loadGeneration++
        stoppedUntilNextLoad = false
        lastReportedPlayerState = MediaStatus.PLAYER_STATE_UNKNOWN
        expectingLoadStart = false
        errorReportedForCurrentLoad = false
        cancelReportedForCurrentLoad = false
        val hasStatus = client?.mediaStatus != null
        awaitingResumeHydration = isResume && client != null && !client.hasMediaSession() && !hasStatus
        client?.registerCallback(mediaObserver)
        client?.addProgressListener(mediaObserver.progress, 1_000L)
        if (awaitingResumeHydration) {
            runCatching { client?.requestStatus() }
        }

        val deviceName = session.castDevice?.friendlyName.orEmpty()
        val deviceId = session.castDevice?.deviceId?.trim().orEmpty()
        _state.update { cur ->
            val base = if (sameReceiver) cur else CastSessionUiState(isSupported = cur.isSupported)
            base.copy(
                canSeek = false,
                connectionState = CastConnectionState.CONNECTED,
                deviceName = deviceName,
                deviceId = deviceId,
                errorReason = CastErrorReason.NONE,
            )
        }
        syncVolumeFromSession(session)
        if (client != null && client.hasMediaSession()) {
            syncRemoteMediaStatus(client)
        }
        onSessionConnected?.invoke(deviceName, isResume)
    }

    private fun detachObservedClient() {
        pendingVolume = null
        relativeSeekTracker.clear()
        val previous = mediaObserver
        mediaObserver = MediaObserver()
        observedClient?.let { client ->
            runCatching { client.unregisterCallback(previous) }
            runCatching { client.removeProgressListener(previous.progress) }
        }
        observedClient = null
    }

    private fun detachSession(notifyDisconnected: Boolean) {
        val lastProgress = _progress.value
        val wasConnected = activeSession != null || _state.value.isConnected
        detachObservedClient()
        activeSession?.let { s -> runCatching { s.removeCastListener(castDeviceListener) } }
        activeSession = null
        loadGeneration++
        expectedLoadRef = null
        stoppedUntilNextLoad = false
        lastLoadedHadCustomHeaders = false
        lastReportedPlayerState = MediaStatus.PLAYER_STATE_UNKNOWN
        expectingLoadStart = false
        errorReportedForCurrentLoad = false
        cancelReportedForCurrentLoad = false
        awaitingResumeHydration = false
        _progress.value = CastPlaybackProgress()
        _state.update { cur ->
            cur.copy(
                connectionState = CastConnectionState.DISCONNECTED,
                deviceName = "",
                deviceId = "",
                hasActiveMedia = false,
                activeTitle = "",
                activeSubtitle = "",
                activeArtworkUrl = "",
                isPaused = false,
                isBuffering = false,
                canSeek = false,
                errorReason = CastErrorReason.NONE,
            )
        }
        if (notifyDisconnected && wasConnected) {
            onSessionDisconnected?.invoke(lastProgress.positionMs, lastProgress.durationMs)
        }
    }

    private fun syncVolumeFromSession(session: CastSession?) {
        if (released || session == null || session !== activeSession || !session.isConnected) return
        val rawVol = runCatching { session.volume }.getOrDefault(Double.NaN)
        val vol = sanitizeVolume(rawVol, fallback = _state.value.volume)
        val muted = runCatching { session.isMute }.getOrDefault(_state.value.isMuted)
        if (pendingVolume?.let { abs(it.target - rawVol) <= 0.005 } == true) pendingVolume = null
        _state.update { it.copy(volume = vol, isMuted = muted) }
    }

    fun load(payload: CastMediaPayload): Boolean {
        val session = activeSession?.takeIf { it.isConnected } ?: return false
        val client = session.remoteMediaClient ?: return false
        if (observedClient !== client) {
            detachObservedClient()
            observedClient = client
            client.registerCallback(mediaObserver)
            client.addProgressListener(mediaObserver.progress, 1_000L)
        }
        val gen = ++loadGeneration
        relativeSeekTracker.clear()
        stoppedUntilNextLoad = false
        expectedLoadRef = payload.targetRef?.takeIf { it.loadNonce.isNotEmpty() && it.contentHash.isNotEmpty() }
        lastLoadedHadCustomHeaders = payload.hasCustomHeaders
        lastReportedPlayerState = MediaStatus.PLAYER_STATE_LOADING
        expectingLoadStart = true
        errorReportedForCurrentLoad = false
        cancelReportedForCurrentLoad = false
        awaitingResumeHydration = false

        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, payload.title)
            if (payload.subtitle.isNotBlank()) {
                putString(MediaMetadata.KEY_SUBTITLE, payload.subtitle)
            }
            if (payload.artworkUrl.isNotBlank()) {
                runCatching { addImage(WebImage(payload.artworkUrl.toUri())) }
            }
        }
        val mediaInfo = MediaInfo.Builder(payload.url)
            .setStreamType(if (payload.isLive) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(payload.contentType)
            .setMetadata(metadata)
            .apply {
                payload.targetRef?.toJsonObject()?.let { setCustomData(it) }
            }
            .build()
        val request = MediaLoadRequestData.Builder()
            .setMediaInfo(mediaInfo)
            .setAutoplay(true)
            .apply {
                if (!payload.isLive && payload.startPositionMs > 0L) {
                    setCurrentTime(payload.startPositionMs)
                }
            }
            .build()

        _state.update { cur ->
            cur.copy(
                hasActiveMedia = true,
                activeTitle = payload.title,
                activeSubtitle = payload.subtitle,
                activeArtworkUrl = payload.artworkUrl,
                isLive = payload.isLive,
                isPaused = false,
                isBuffering = true,
                // Do not expose seek until the receiver reports its capabilities.
                canSeek = false,
                errorReason = CastErrorReason.NONE,
            )
        }
        _progress.value = CastPlaybackProgress(
            positionMs = if (payload.isLive) 0L else payload.startPositionMs,
            durationMs = 0L,
        )
        val pending = runCatching { client.load(request) }
            .getOrElse {
                expectingLoadStart = false
                errorReportedForCurrentLoad = true
                _state.update { cur -> cur.copy(hasActiveMedia = false, isBuffering = false, errorReason = CastErrorReason.LOAD_FAILED) }
                onMediaError?.invoke(CastErrorReason.LOAD_FAILED)
                return false
            }
        runCatching {
            pending.setResultCallback { result ->
                if (released || gen != loadGeneration) return@setResultCallback
                if (!result.status.isSuccess) {
                    val code = result.status.statusCode
                    if (code == CastStatusCodes.CANCELED || code == CastStatusCodes.REPLACED) {
                        if (!cancelReportedForCurrentLoad) {
                            val lastProgress = _progress.value
                            cancelReportedForCurrentLoad = true
                            lastReportedPlayerState = MediaStatus.PLAYER_STATE_IDLE
                            expectingLoadStart = false
                            _state.update { cur ->
                                cur.copy(
                                    hasActiveMedia = false,
                                    activeTitle = "",
                                    activeSubtitle = "",
                                    activeArtworkUrl = "",
                                    isPaused = false,
                                    isBuffering = false,
                                    canSeek = false,
                                    errorReason = CastErrorReason.NONE,
                                )
                            }
                            _progress.value = CastPlaybackProgress()
                            onMediaCanceled?.invoke(lastProgress.positionMs, lastProgress.durationMs)
                        }
                    } else if (!errorReportedForCurrentLoad) {
                        errorReportedForCurrentLoad = true
                        expectingLoadStart = false
                        val reason = classifyMediaError(result.mediaError?.detailedErrorCode)
                        _state.update { cur -> cur.copy(hasActiveMedia = false, isBuffering = false, errorReason = reason) }
                        onMediaError?.invoke(reason)
                    }
                }
            }
        }
        return true
    }

    fun togglePlayPause() {
        if (!_state.value.hasActiveMedia) return
        val client = observedClient ?: return
        if (_state.value.isPaused) {
            runCatching { client.play() }
        } else {
            runCatching { client.pause() }
        }
    }

    fun seekRelative(deltaMs: Long) {
        val client = observedClient ?: run {
            relativeSeekTracker.clear()
            return
        }
        val uiState = _state.value
        val status = client.mediaStatus
        val info = status?.mediaInfo
        val streamIsLive = info?.streamType == MediaInfo.STREAM_TYPE_LIVE || uiState.isLive
        val receiverDurationMs = info?.streamDuration?.takeIf { it > 0L } ?: _progress.value.durationMs
        val supportsSeek = status?.isMediaCommandSupported(MediaStatus.COMMAND_SEEK) == true
        val allowsSeeking = uiState.allowsCastSeeking && supportsSeek && !streamIsLive && receiverDurationMs > 0L
        val identity = currentMediaIdentity(client)
        val receiverPosMs = runCatching { client.approximateStreamPosition }
            .getOrDefault(_progress.value.positionMs)
            .coerceAtLeast(0L)
        val target = relativeSeekTracker.computeNextTarget(
            identity = identity,
            isLive = streamIsLive,
            allowsSeeking = allowsSeeking,
            receiverPositionMs = receiverPosMs,
            receiverDurationMs = receiverDurationMs,
            deltaMs = deltaMs,
            nowMs = monotonicElapsedMs(),
        ) ?: return
        if (currentMediaIdentity(client) != identity) {
            relativeSeekTracker.clear()
            return
        }
        seekTo(target, clearPendingRelative = false)
    }

    fun seekTo(positionMs: Long) = seekTo(positionMs, clearPendingRelative = true)

    private fun seekTo(positionMs: Long, clearPendingRelative: Boolean) {
        val client = observedClient ?: run {
            relativeSeekTracker.clear()
            return
        }
        if (clearPendingRelative) {
            relativeSeekTracker.clear()
        }
        val info = client.mediaStatus?.mediaInfo
        val streamIsLive = info?.streamType == MediaInfo.STREAM_TYPE_LIVE || _state.value.isLive
        val dur = info?.streamDuration?.takeIf { it > 0L } ?: _progress.value.durationMs
        if (streamIsLive || dur <= 0L || !_state.value.allowsCastSeeking) {
            relativeSeekTracker.clear()
            return
        }
        val clamped = positionMs.coerceIn(0L, dur)
        val opts = MediaSeekOptions.Builder()
            .setPosition(clamped)
            .build()
        // Progress callbacks, including failed or clamped seeks, remain authoritative.
        runCatching { client.seek(opts) }.onFailure { relativeSeekTracker.clear() }
    }

    fun setVolume(volume: Double) {
        val session = activeSession?.takeIf { it.isConnected } ?: return
        val clamped = sanitizeVolume(volume, fallback = _state.value.volume)
        // Setting a Cast property submits a command. Only an SDK read or volume callback
        // should acknowledge it, otherwise a rejected command defeats the slider timeout.
        pendingVolume = PendingCastVolume(clamped, monotonicElapsedMs())
        runCatching {
            session.volume = clamped
            if (clamped > 0.0 && (_state.value.isMuted || session.isMute)) session.isMute = false
        }.onFailure { pendingVolume = null }
        syncVolumeFromSession(session)
    }

    fun adjustVolume(delta: Double) {
        val cur = sanitizeVolume(_state.value.volume, fallback = 1.0)
        val base = pendingVolume?.baseForStep(cur, monotonicElapsedMs()) ?: cur
        setVolume(base + delta)
    }

    fun toggleMute() {
        val session = activeSession?.takeIf { it.isConnected } ?: return
        runCatching { session.isMute = !session.isMute }
        syncVolumeFromSession(session)
    }

    fun stopRemoteMedia() {
        loadGeneration++
        relativeSeekTracker.clear()
        stoppedUntilNextLoad = true
        runCatching { observedClient?.stop() }
        expectedLoadRef = null
        lastLoadedHadCustomHeaders = false
        lastReportedPlayerState = MediaStatus.PLAYER_STATE_IDLE
        expectingLoadStart = false
        errorReportedForCurrentLoad = false
        cancelReportedForCurrentLoad = false
        awaitingResumeHydration = false
        _state.update {
            it.copy(
                hasActiveMedia = false,
                activeTitle = "",
                activeSubtitle = "",
                activeArtworkUrl = "",
                isPaused = false,
                isBuffering = false,
                canSeek = false,
                errorReason = CastErrorReason.NONE,
            )
        }
        _progress.value = CastPlaybackProgress()
    }

    fun disconnect(stopCasting: Boolean = true, notifyDisconnected: Boolean = false) {
        val sm = castContext?.sessionManager
        // Detach synchronously BEFORE endCurrentSession so callers (e.g. Cast->Local handoff or
        // warning cancellation) immediately observe DISCONNECTED without an async onSessionEnded race.
        detachSession(notifyDisconnected = notifyDisconnected)
        if (sm != null) {
            runCatching { sm.endCurrentSession(stopCasting) }
        }
    }

    fun handleVolumeKeyEvent(event: KeyEvent): Boolean {
        if (!_state.value.isConnected) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (event.action == KeyEvent.ACTION_DOWN) adjustVolume(0.05)
                true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN) adjustVolume(-0.05)
                true
            }
            KeyEvent.KEYCODE_VOLUME_MUTE -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) toggleMute()
                true
            }
            else -> false
        }
    }

    fun showRoutePicker(activity: FragmentActivity, isDarkPalette: Boolean) {
        if (!_state.value.isSupported) return
        if (!initialized || routeSelector == null) {
            // H09: lazy-initialize Cast SDK on explicit user Cast tap and open picker once ready.
            val activityRef = WeakReference(activity)
            initializeIfAllowed(isTvDevice = false) {
                val targetActivity = activityRef.get() ?: return@initializeIfAllowed
                if (!targetActivity.isFinishing && !targetActivity.isDestroyed) {
                    showRoutePicker(targetActivity, isDarkPalette)
                }
            }
            return
        }
        val selector = routeSelector ?: return
        val fm = activity.supportFragmentManager
        if (fm.isStateSaved) return
        runCatching { fm.executePendingTransactions() }

        val connected = _state.value.isConnectingOrConnected
        if (connected) {
            (fm.findFragmentByTag(TAG_CHOOSER_DIALOG) as? DialbirdRouteChooserDialogFragment)?.dismissAllowingStateLoss()
            if (fm.findFragmentByTag(TAG_CONTROLLER_DIALOG) != null) return
            DialbirdRouteControllerDialogFragment.newInstance(isDarkPalette)
                .show(fm, TAG_CONTROLLER_DIALOG)
        } else {
            (fm.findFragmentByTag(TAG_CONTROLLER_DIALOG) as? DialbirdRouteControllerDialogFragment)?.dismissAllowingStateLoss()
            if (fm.findFragmentByTag(TAG_CHOOSER_DIALOG) != null) return
            DialbirdRouteChooserDialogFragment.newInstance(isDarkPalette).apply {
                routeSelector = selector
            }.show(fm, TAG_CHOOSER_DIALOG)
        }
    }

    fun watchUnattended(ref: CastTargetRef, onFinished: (sessionEnded: Boolean) -> Unit): UnattendedCastSession? {
        val sessions = castContext?.sessionManager ?: return null
        val session = activeSession ?: return null
        return runCatching {
            GmsUnattendedCastSession(sessions, session, ref, onFinished, alreadyLoaded = !expectingLoadStart)
        }.getOrNull()
    }

    fun release() {
        released = true
        pendingOnInitialized.clear()
        detachSession(notifyDisconnected = false)
        castContext?.let { ctx ->
            runCatching {
                ctx.sessionManager.removeSessionManagerListener(sessionManagerListener, CastSession::class.java)
            }
        }
        castContext = null
        routeSelector = null
    }

    companion object {
        private const val TAG_CHOOSER_DIALOG = "dialbird_cast_chooser"
        private const val TAG_CONTROLLER_DIALOG = "dialbird_cast_controller"
        internal const val INIT_RETRY_COOLDOWN_MS = 15_000L

        internal fun canSeekMedia(
            isLive: Boolean,
            durationMs: Long,
            active: Boolean,
            supportsSeek: Boolean,
        ): Boolean = !isLive && durationMs > 0L && active && supportsSeek

        internal fun selectStatusProgress(
            previous: CastPlaybackProgress,
            reported: CastPlaybackProgress,
            becameIdle: Boolean,
        ): CastPlaybackProgress =
            if (becameIdle && reported.positionMs == 0L && previous.positionMs > 0L) previous else reported

        internal fun matchesLoadIdentity(expected: CastTargetRef, actual: CastTargetRef?, remoteContentHash: String): Boolean =
            actual != null && expected.loadNonce == actual.loadNonce &&
                expected.contentHash == actual.contentHash && expected.contentHash == remoteContentHash

        internal fun sanitizeVolume(raw: Double, fallback: Double = 1.0): Double {
            if (raw.isFinite()) return raw.coerceIn(0.0, 1.0)
            return if (fallback.isFinite()) fallback.coerceIn(0.0, 1.0) else 1.0
        }
    }
}

class DialbirdRouteChooserDialogFragment : MediaRouteChooserDialogFragment() {
    override fun onCreateChooserDialog(context: Context, savedInstanceState: Bundle?): MediaRouteChooserDialog {
        val dark = arguments?.getBoolean(ARG_DARK_PALETTE, true) ?: true
        val themeRes = if (dark) {
            androidx.appcompat.R.style.Theme_AppCompat_Dialog
        } else {
            androidx.appcompat.R.style.Theme_AppCompat_Light_Dialog
        }
        return MediaRouteChooserDialog(ContextThemeWrapper(context, themeRes))
    }

    companion object {
        private const val ARG_DARK_PALETTE = "dark_palette"
        fun newInstance(isDarkPalette: Boolean): DialbirdRouteChooserDialogFragment =
            DialbirdRouteChooserDialogFragment().apply {
                arguments = Bundle().apply { putBoolean(ARG_DARK_PALETTE, isDarkPalette) }
            }
    }
}

class DialbirdRouteControllerDialogFragment : MediaRouteControllerDialogFragment() {
    override fun onCreateControllerDialog(context: Context, savedInstanceState: Bundle?): MediaRouteControllerDialog {
        val dark = arguments?.getBoolean(ARG_DARK_PALETTE, true) ?: true
        val themeRes = if (dark) {
            androidx.appcompat.R.style.Theme_AppCompat_Dialog
        } else {
            androidx.appcompat.R.style.Theme_AppCompat_Light_Dialog
        }
        return MediaRouteControllerDialog(ContextThemeWrapper(context, themeRes))
    }

    companion object {
        private const val ARG_DARK_PALETTE = "dark_palette"
        fun newInstance(isDarkPalette: Boolean): DialbirdRouteControllerDialogFragment =
            DialbirdRouteControllerDialogFragment().apply {
                arguments = Bundle().apply { putBoolean(ARG_DARK_PALETTE, isDarkPalette) }
            }
    }
}

internal fun CastSessionUiState.withoutFinishedMedia(): CastSessionUiState = copy(
    hasActiveMedia = false, activeTitle = "", activeSubtitle = "", activeArtworkUrl = "",
    isLive = false, isPaused = false, isBuffering = false, canSeek = false, errorReason = CastErrorReason.NONE,
)
