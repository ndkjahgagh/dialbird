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
internal class UnattendedMediaTracker(private val expectedHash: String) {
    private var seenPlaying = false

    fun isOurs(playerState: Int, remoteHash: String): Boolean =
        playerState != MediaStatus.PLAYER_STATE_IDLE &&
            (expectedHash.isEmpty() || remoteHash.isEmpty() || remoteHash == expectedHash)

    /** A status from before our load arrived must not count as the end of it. */
    fun isFinished(playerState: Int, remoteHash: String): Boolean {
        if (playerState == MediaStatus.PLAYER_STATE_UNKNOWN) return false
        if (isOurs(playerState, remoteHash)) {
            seenPlaying = true
            return false
        }
        return seenPlaying
    }
}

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
) : UnattendedCastSession {
    private val tracker = UnattendedMediaTracker(ref.contentHash)
    private var client: RemoteMediaClient? = null

    private val mediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = checkStatus()
    }

    private val sessionListener = object : CastSessionEvents() {
        override fun onSessionEnded(session: CastSession, error: Int) = onFinished(true)
        override fun onSessionResumeFailed(session: CastSession, error: Int) = onFinished(true)
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = observe(session)
    }

    init {
        sessions.addSessionManagerListener(sessionListener, CastSession::class.java)
        observe(session)
    }

    private fun observe(session: CastSession) {
        client?.unregisterCallback(mediaCallback)
        client = session.remoteMediaClient?.also { it.registerCallback(mediaCallback) }
        client?.mediaStatus?.let { tracker.isFinished(it.playerState, it.contentHash()) }
    }

    private fun checkStatus() {
        val status = client?.mediaStatus ?: return
        if (tracker.isFinished(status.playerState, status.contentHash())) onFinished(false)
    }

    override fun end() = onMain { sessions.endCurrentSession(true) }

    override fun close() = onMain {
        sessions.removeSessionManagerListener(sessionListener, CastSession::class.java)
        client?.unregisterCallback(mediaCallback)
        client = null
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
        if (status != null && !UnattendedMediaTracker(ref.contentHash).isOurs(status.playerState, status.contentHash())) {
            return@runSuspendCatching null
        }
        val watcher: CastSessionWatcher = { onFinished ->
            runCatching { GmsUnattendedCastSession(sessions, session, ref, onFinished) }.getOrNull()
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
