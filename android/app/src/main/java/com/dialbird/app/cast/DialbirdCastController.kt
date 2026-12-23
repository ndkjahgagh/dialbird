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
import androidx.mediarouter.media.MediaRouter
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages the Google Cast SDK lifecycle strictly on handheld phones/tablets with working GMS.
 * Never initializes [CastContext] or [MediaRouter] on Android TV / Google TV / Fire TV devices.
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
    private var mediaRouter: MediaRouter? = null
    private var routeSelector: MediaRouteSelector? = null
    private var activeSession: CastSession? = null
    private var observedClient: RemoteMediaClient? = null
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

    private val progressListener = RemoteMediaClient.ProgressListener { progressMs, durationMs ->
        if (matchesCurrentLoad(observedClient?.mediaInfo)) {
            _progress.value = CastPlaybackProgress(
                positionMs = progressMs.coerceAtLeast(0L),
                durationMs = durationMs.coerceAtLeast(0L),
            )
        }
    }

    private val remoteMediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            syncRemoteMediaStatus(observedClient ?: return)
        }

        override fun onMetadataUpdated() {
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
            if (stoppedUntilNextLoad || errorReportedForCurrentLoad || (expectingLoadStart && !matchesCurrentLoad(observedClient?.mediaInfo))) return
            errorReportedForCurrentLoad = true
            expectingLoadStart = false
            val reason = classifyMediaError(error.detailedErrorCode)
            _state.update { it.copy(isBuffering = false, errorReason = reason) }
            onMediaError?.invoke(reason)
        }
    }

    internal fun matchesCurrentLoadForTest(info: MediaInfo?): Boolean = matchesCurrentLoad(info)

    internal fun dispatchProgressUpdatedForTest(progressMs: Long, durationMs: Long) {
        progressListener.onProgressUpdated(progressMs, durationMs)
    }

    internal fun dispatchMediaErrorForTest(detailedErrorCode: Int) {
        remoteMediaCallback.onMediaError(MediaError.Builder().setDetailedErrorCode(detailedErrorCode).build())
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
        val canSeekNow = !streamIsLive && durationMs > 0L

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
            when (idleReason) {
                MediaStatus.IDLE_REASON_FINISHED -> {
                    if (wasActive && !expectingLoadStart) {
                        onMediaEnded?.invoke()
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
                        _state.update { it.copy(isBuffering = false, errorReason = reason) }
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
            detachSession(notifyDisconnected = true)
        }

        override fun onSessionResuming(session: CastSession, sessionId: String) {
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
            detachSession(notifyDisconnected = true)
        }

        override fun onSessionSuspended(session: CastSession, reason: Int) {
            _state.update { it.copy(connectionState = CastConnectionState.CONNECTING) }
        }
    }

    private val routerCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
    }

    private val pendingOnInitialized = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /**
     * Lightweight capability check (`H09`) that determines whether the Cast button can be shown on
     * handhelds without initializing `CastContext` or `MediaRouter` on app startup.
     */
    fun checkSupportWithoutInit(isTvDevice: Boolean): Boolean {
        if (released || isTvDevice) {
            _state.update { it.copy(isSupported = false, hasRoutes = false) }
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
        if (onReady != null) {
            pendingOnInitialized.add(onReady)
        }
        val nowMs = monotonicElapsedMs()
        val prevFail = lastInitFailureElapsedMs
        if (prevFail != Long.MIN_VALUE && nowMs - prevFail < INIT_RETRY_COOLDOWN_MS) return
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
                    initInFlight.set(false)
                    if (released) {
                        pendingOnInitialized.clear()
                        return@addOnSuccessListener
                    }
                    castContext = ctx
                    initialized = true
                    lastInitFailureElapsedMs = Long.MIN_VALUE
                    val selector = ctx.mergedSelector ?: MediaRouteSelector.Builder()
                        .addControlCategory(
                            CastMediaControlIntent.categoryForCast(
                                CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID,
                            ),
                        )
                        .build()
                    routeSelector = selector
                    val router = MediaRouter.getInstance(appContext)
                    mediaRouter = router
                    router.addCallback(selector, routerCallback)
                    ctx.sessionManager.addSessionManagerListener(sessionManagerListener, CastSession::class.java)
                    _state.update { it.copy(isSupported = true) }
                    refreshRoutes()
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
                    _state.update { it.copy(isSupported = false, hasRoutes = false) }
                }
        }.onFailure {
            lastInitFailureElapsedMs = monotonicElapsedMs()
            initInFlight.set(false)
            pendingOnInitialized.clear()
            _state.update { it.copy(isSupported = false, hasRoutes = false) }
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

    private fun refreshRoutes() {
        val router = mediaRouter ?: return
        val selector = routeSelector ?: return
        val available = runCatching {
            router.isRouteAvailable(
                selector,
                MediaRouter.AVAILABILITY_FLAG_IGNORE_DEFAULT_ROUTE,
            )
        }.getOrDefault(false)
        _state.update { it.copy(hasRoutes = available) }
    }

    private fun attachSession(session: CastSession, isResume: Boolean) {
        detachObservedClient()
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
        client?.registerCallback(remoteMediaCallback)
        client?.addProgressListener(progressListener, 1_000L)
        if (awaitingResumeHydration) {
            runCatching { client?.requestStatus() }
        }

        val deviceName = session.castDevice?.friendlyName.orEmpty()
        val deviceId = session.castDevice?.deviceId?.trim().orEmpty()
        _state.update { cur ->
            cur.copy(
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
        observedClient?.let { client ->
            runCatching { client.unregisterCallback(remoteMediaCallback) }
            runCatching { client.removeProgressListener(progressListener) }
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
        if (session == null || !session.isConnected) return
        val rawVol = runCatching { session.volume }.getOrDefault(Double.NaN)
        val vol = sanitizeVolume(rawVol, fallback = _state.value.volume)
        val muted = runCatching { session.isMute }.getOrDefault(_state.value.isMuted)
        _state.update { it.copy(volume = vol, isMuted = muted) }
    }

    fun load(payload: CastMediaPayload): Boolean {
        val session = activeSession?.takeIf { it.isConnected } ?: return false
        val client = session.remoteMediaClient ?: return false
        if (observedClient !== client) {
            detachObservedClient()
            observedClient = client
            client.registerCallback(remoteMediaCallback)
            client.addProgressListener(progressListener, 1_000L)
        }
        val gen = ++loadGeneration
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
                activeTitle = payload.title,
                activeSubtitle = payload.subtitle,
                activeArtworkUrl = payload.artworkUrl,
                isLive = payload.isLive,
                isPaused = false,
                isBuffering = true,
                canSeek = !payload.isLive,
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
                _state.update { cur -> cur.copy(isBuffering = false, errorReason = CastErrorReason.LOAD_FAILED) }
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
                        _state.update { cur -> cur.copy(isBuffering = false, errorReason = reason) }
                        onMediaError?.invoke(reason)
                    }
                }
            }
        }
        return true
    }

    fun togglePlayPause() {
        val client = observedClient ?: return
        if (_state.value.isPaused) {
            runCatching { client.play() }
        } else {
            runCatching { client.pause() }
        }
    }

    fun seekRelative(deltaMs: Long) {
        if (observedClient == null) return
        val cur = _progress.value
        val dur = cur.durationMs
        if (dur <= 0L || _state.value.isLive) return
        val safeDelta = deltaMs.coerceIn(-dur, dur)
        val target = (cur.positionMs.coerceIn(0L, dur) + safeDelta).coerceIn(0L, dur)
        seekTo(target)
    }

    fun seekTo(positionMs: Long) {
        val client = observedClient ?: return
        val dur = _progress.value.durationMs
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        val opts = MediaSeekOptions.Builder()
            .setPosition(clamped)
            .build()
        runCatching { client.seek(opts) }.onSuccess {
            _progress.update { it.copy(positionMs = clamped) }
        }
    }

    fun setVolume(volume: Double) {
        val session = activeSession?.takeIf { it.isConnected } ?: return
        val clamped = sanitizeVolume(volume, fallback = _state.value.volume)
        runCatching {
            session.volume = clamped
            val unmuted = clamped > 0.0 && (_state.value.isMuted || session.isMute)
            if (unmuted) session.isMute = false
            unmuted
        }.onSuccess { unmuted ->
            _state.update { cur ->
                cur.copy(
                    volume = clamped,
                    isMuted = if (unmuted) false else cur.isMuted,
                )
            }
        }
    }

    fun adjustVolume(delta: Double) {
        val cur = sanitizeVolume(_state.value.volume, fallback = 1.0)
        setVolume(cur + delta)
    }

    fun toggleMute() {
        val session = activeSession?.takeIf { it.isConnected } ?: return
        val nextMuted = !_state.value.isMuted
        runCatching { session.isMute = nextMuted }.onSuccess {
            _state.update { it.copy(isMuted = nextMuted) }
        }
    }

    fun stopRemoteMedia() {
        loadGeneration++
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
            initializeIfAllowed(isTvDevice = false) {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    showRoutePicker(activity, isDarkPalette)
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
        return runCatching { GmsUnattendedCastSession(sessions, session, ref, onFinished) }.getOrNull()
    }

    fun release() {
        released = true
        detachObservedClient()
        activeSession?.let { runCatching { it.removeCastListener(castDeviceListener) } }
        activeSession = null
        castContext?.let { ctx ->
            runCatching {
                ctx.sessionManager.removeSessionManagerListener(sessionManagerListener, CastSession::class.java)
            }
        }
        mediaRouter?.let { router ->
            runCatching { router.removeCallback(routerCallback) }
        }
        mediaRouter = null
        castContext = null
        routeSelector = null
    }

    companion object {
        private const val TAG_CHOOSER_DIALOG = "dialbird_cast_chooser"
        private const val TAG_CONTROLLER_DIALOG = "dialbird_cast_controller"
        internal const val INIT_RETRY_COOLDOWN_MS = 15_000L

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
