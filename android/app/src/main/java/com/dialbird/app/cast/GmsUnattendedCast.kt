package com.dialbird.app.cast

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.dialbird.app.data.config.runSuspendCatching
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManager
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Decides when the receiver stopped playing the media we loaded. */
internal class UnattendedMediaTracker(
    private val expectedHash: String,
    private val expectedNonce: String = "",
    alreadyLoaded: Boolean = false,
    private val initialLoadGraceMs: Long = DEFAULT_INITIAL_LOAD_GRACE_MS,
    private val clockMs: () -> Long = defaultClockMs,
) {
    private var seenPlaying = alreadyLoaded
    private val startedAtMs = clockMs()

    fun isOurs(playerState: Int, remoteHash: String, remoteNonce: String = ""): Boolean =
        playerState != MediaStatus.PLAYER_STATE_IDLE &&
            (expectedHash.isEmpty() || remoteHash.isEmpty() || remoteHash == expectedHash) &&
            (expectedNonce.isEmpty() || remoteNonce.isEmpty() || remoteNonce == expectedNonce)

    /**
     * A brief pre-load status from before our load arrived must not count as the end of it,
     * unless the media was already loaded before observation started or the initial grace window elapsed.
     */
    fun isFinished(playerState: Int, remoteHash: String, remoteNonce: String = ""): Boolean {
        if (playerState == MediaStatus.PLAYER_STATE_UNKNOWN) return false
        if (isOurs(playerState, remoteHash, remoteNonce)) {
            seenPlaying = true
            return false
        }
        if (seenPlaying) return true
        return initialLoadGraceMs <= 0L || (clockMs() - startedAtMs) >= initialLoadGraceMs
    }

    /** Remaining ms in the initial load grace window before a non-matching status counts as finished. */
    fun remainingGraceMs(): Long {
        if (seenPlaying) return 0L
        return (initialLoadGraceMs - (clockMs() - startedAtMs)).coerceAtLeast(0L)
    }

    companion object {
        internal const val DEFAULT_INITIAL_LOAD_GRACE_MS = 10_000L
        private val defaultClockMs: () -> Long = {
            runCatching { android.os.SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
        }
    }
}

internal fun matchesUnattendedSession(expectedId: String?, currentId: String?, sameInstance: Boolean): Boolean =
    if (expectedId.isNullOrBlank() || currentId.isNullOrBlank()) sameInstance else expectedId == currentId

private fun MediaStatus.loadNonce(): String =
    mediaInfo?.customData?.optString("loadNonce").orEmpty()

private fun MediaStatus.contentHash(): String {
    val info = mediaInfo ?: return ""
    return CastTargetRef.computeContentHash(info.contentUrl?.takeIf { it.isNotBlank() } ?: info.contentId)
}

/** Create on the main thread, like every other Cast SDK call. */
internal class GmsUnattendedCastSession(
    private val sessions: SessionManager,
    session: CastSession,
    ref: CastTargetRef,
    private val onFinished: (sessionEnded: Boolean) -> Unit,
    alreadyLoaded: Boolean = false,
) : UnattendedCastSession {
    private val tracker = UnattendedMediaTracker(ref.contentHash, ref.loadNonce, alreadyLoaded = alreadyLoaded)
    private val sessionId = session.sessionId
    private var observedSession: CastSession? = session
    private var closed = false
    private var client: RemoteMediaClient? = null
    private var mainHandler: Handler? = null
    private var graceCheckScheduled = false
    private val graceCheckRunnable = Runnable {
        graceCheckScheduled = false
        checkStatus()
    }

    private val mediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = checkStatus()
    }

    private fun owns(session: CastSession): Boolean =
        !closed && matchesUnattendedSession(sessionId, session.sessionId, session === observedSession)

    private val sessionListener = object : CastSessionEvents() {
        override fun onSessionEnded(session: CastSession, error: Int) {
            if (owns(session)) onFinished(true)
        }

        override fun onSessionResumeFailed(session: CastSession, error: Int) {
            if (owns(session)) onFinished(true)
        }

        override fun onSessionStarted(session: CastSession, sessionId: String) {
            if (!closed && !owns(session)) onFinished(true)
        }

        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            if (closed) return
            if (owns(session)) observe(session) else onFinished(true)
        }
    }

    init {
        val main = Looper.getMainLooper()
        if (main == null || Looper.myLooper() == main) {
            try {
                sessions.addSessionManagerListener(sessionListener, CastSession::class.java)
                observe(session)
            } catch (failure: Exception) {
                close()
                throw failure
            }
        } else {
            Handler(main).post {
                if (closed) return@post
                runCatching {
                    sessions.addSessionManagerListener(sessionListener, CastSession::class.java)
                    observe(session)
                }.onFailure {
                    close()
                    onFinished(false)
                }
            }
        }
    }

    private fun observe(session: CastSession) {
        client?.unregisterCallback(mediaCallback)
        observedSession = session
        client = session.remoteMediaClient
        client?.registerCallback(mediaCallback)
        checkStatus()
    }

    private fun checkStatus() {
        if (closed) return
        val status = client?.mediaStatus ?: return
        val hash = status.contentHash()
        val nonce = status.loadNonce()
        if (tracker.isFinished(status.playerState, hash, nonce)) {
            cancelGraceCheck()
            onFinished(false)
        } else if (status.playerState != MediaStatus.PLAYER_STATE_UNKNOWN &&
            !tracker.isOurs(status.playerState, hash, nonce)
        ) {
            scheduleGraceCheckIfNeeded()
        } else {
            cancelGraceCheck()
        }
    }

    private fun scheduleGraceCheckIfNeeded() {
        if (closed || graceCheckScheduled) return
        val remaining = tracker.remainingGraceMs()
        if (remaining <= 0L) return
        val handler = mainHandler ?: Looper.getMainLooper()?.let(::Handler)?.also { mainHandler = it } ?: return
        graceCheckScheduled = true
        handler.postDelayed(graceCheckRunnable, remaining)
    }

    private fun cancelGraceCheck() {
        if (!graceCheckScheduled) return
        graceCheckScheduled = false
        mainHandler?.removeCallbacks(graceCheckRunnable)
    }

    override fun end() = onMain {
        // A recording can enqueue this from another thread while the user switches routes.
        // endCurrentSession acts on the manager's current route, so check ownership here.
        val active = sessions.currentCastSession ?: return@onMain
        if (!owns(active)) return@onMain
        val status = active.remoteMediaClient?.mediaStatus
        if (status == null || tracker.isOurs(status.playerState, status.contentHash(), status.loadNonce())) {
            sessions.endCurrentSession(true)
        }
    }

    override fun close() = onMain {
        if (closed) return@onMain
        closed = true
        cancelGraceCheck()
        runCatching { sessions.removeSessionManagerListener(sessionListener, CastSession::class.java) }
        runCatching { client?.unregisterCallback(mediaCallback) }
        client = null
        observedSession = null
    }

    private fun onMain(action: () -> Unit) {
        val main = Looper.getMainLooper()
        if (Looper.myLooper() == main) runCatching(action) else Handler(main).post { runCatching(action) }
    }
}

private const val SESSION_RESUME_TIMEOUT_MS = 5_000L
private const val MEDIA_STATUS_TIMEOUT_MS = 1_500L

/** Reconnects to the session a previous process left running. Null if it is gone or plays other media. */
internal suspend fun connectPersistedCastSession(
    context: Context,
    sessionId: String,
    ref: CastTargetRef,
): CastSessionWatcher? = withContext(Dispatchers.Main) {
    runSuspendCatching {
        val connected = withTimeoutOrNull(SESSION_RESUME_TIMEOUT_MS) {
            val sessions = awaitCastContext(context.applicationContext)?.sessionManager
                ?: return@withTimeoutOrNull null
            awaitResumedSession(sessions)?.let { sessions to it }
        } ?: return@runSuspendCatching null
        val (sessions, session) = connected
        if (session.sessionId != sessionId) return@runSuspendCatching null
        val client = session.remoteMediaClient
        if (client != null && client.mediaStatus == null) {
            client.requestStatus()
            withTimeoutOrNull(MEDIA_STATUS_TIMEOUT_MS) { while (client.mediaStatus == null) delay(50) }
        }
        val status = client?.mediaStatus
        // Without a status the matching session ID is the best evidence that our stream still runs.
        val tracker = UnattendedMediaTracker(ref.contentHash, ref.loadNonce)
        if (status != null && !tracker.isOurs(status.playerState, status.contentHash(), status.loadNonce())) {
            return@runSuspendCatching null
        }
        val watcher: CastSessionWatcher = { onFinished ->
            runCatching {
                GmsUnattendedCastSession(sessions, session, ref, onFinished, alreadyLoaded = true)
            }.getOrNull()
        }
        watcher
    }.getOrNull()
}

private suspend fun awaitCastContext(appContext: Context): CastContext? {
    val ready = CompletableDeferred<CastContext?>()
    val executor = ContextCompat.getMainExecutor(appContext)
    CastContext.getSharedInstance(appContext, executor)
        .addOnSuccessListener(executor) { ready.complete(it) }
        .addOnFailureListener(executor) { ready.complete(null) }
    return ready.await()
}

private suspend fun awaitResumedSession(sessions: SessionManager): CastSession? {
    val resumed = CompletableDeferred<CastSession?>()
    val listener = object : CastSessionEvents() {
        override fun onSessionStarted(session: CastSession, sessionId: String) { resumed.complete(session) }
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) { resumed.complete(session) }
        override fun onSessionResumeFailed(session: CastSession, error: Int) { resumed.complete(null) }
        override fun onSessionEnded(session: CastSession, error: Int) { resumed.complete(null) }
    }
    sessions.addSessionManagerListener(listener, CastSession::class.java)
    return try {
        sessions.currentCastSession?.takeIf { it.isConnected } ?: resumed.await()
    } finally {
        sessions.removeSessionManagerListener(listener, CastSession::class.java)
    }
}

private abstract class CastSessionEvents : SessionManagerListener<CastSession> {
    override fun onSessionStarting(session: CastSession) = Unit
    override fun onSessionStarted(session: CastSession, sessionId: String) = Unit
    override fun onSessionStartFailed(session: CastSession, error: Int) = Unit
    override fun onSessionEnding(session: CastSession) = Unit
    override fun onSessionEnded(session: CastSession, error: Int) = Unit
    override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
    override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = Unit
    override fun onSessionResumeFailed(session: CastSession, error: Int) = Unit
    override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
}
