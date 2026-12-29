package com.dialbird.app.cast

import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.vm.core.CastPrefs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** A running Cast session that is observed without a view model. */
interface UnattendedCastSession {
    /** Ends the session and stops the receiver. May be called from any thread. */
    fun end()

    /** Stops observing. The session keeps running. May be called from any thread. */
    fun close()
}

/**
 * Starts observing a running session, or returns null when there is none. The callback reports
 * that our media stopped; its argument is true when the whole session ended.
 */
typealias CastSessionWatcher = (onFinished: (sessionEnded: Boolean) -> Unit) -> UnattendedCastSession?

/**
 * The process's single Cast viewer lease. A receiver pulls the provider stream by itself, so the
 * lease must outlive the view model that started the cast. While no view model holds it, a recorder
 * that needs the connection ends the session directly.
 */
class CastLease(private val capacity: StreamCapacity) {
    private class Unattended(val quota: ProviderQuota, val onSessionEnded: () -> Unit) {
        @Volatile var session: UnattendedCastSession? = null
        var closed: Boolean = false
        var preempted: Boolean = false
    }

    private val lock = Any()
    private var attached: Any? = null
    private var holder: Any? = null
    private var holderQuota: ProviderQuota? = null
    private var unattended: Unattended? = null

    /** Stable across view models, so a new one replaces the lease instead of competing with it. */
    val owner: Any = Any()

    /** Marks [controller] as the one that reports Cast activity to [PlaybackActivityGate]. */
    fun attach(controller: Any) {
        synchronized(lock) { attached = controller }
    }

    /** Takes the lease for [controller], including from an unattended session. */
    fun acquire(controller: Any, quota: ProviderQuota, pause: () -> Unit): Boolean {
        val previous = synchronized(lock) {
            if (!capacity.watch(owner = owner, quota = quota, isAudible = { true }, pause = pause)) return false
            holder = controller
            holderQuota = quota
            unattended?.also {
                it.closed = true
                unattended = null
            }
        }
        previous?.session?.close()
        return true
    }

    /** Drops the lease unless a newer controller holds it. */
    fun release(controller: Any) {
        val previous = synchronized(lock) {
            if (holder != null && holder !== controller) return
            holder = null
            holderQuota = null
            capacity.release(owner)
            unattended?.also {
                it.closed = true
                unattended = null
            }
        }
        previous?.session?.close()
    }

    /**
     * Called when [controller] is destroyed. Keeps the lease if [watch] finds the cast still running.
     * [fallbackQuota] covers a resumed cast whose target was not resolved before the controller went away.
     */
    fun detach(
        controller: Any,
        fallbackQuota: ProviderQuota?,
        onSessionEnded: () -> Unit,
        watch: CastSessionWatcher,
    ) {
        val (held, quota) = synchronized(lock) {
            val ownsLease = holder === controller
            ownsLease to when {
                ownsLease -> holderQuota
                holder == null && unattended == null -> fallbackQuota
                else -> null
            }
        }
        val expectedHolder = if (held) controller else null
        val kept = quota != null && hold(expectedHolder, quota, onSessionEnded, watch)
        if (held && !kept) release(controller)
        val stillCasting = synchronized(lock) {
            if (attached !== controller) return
            attached = null
            unattended != null
        }
        PlaybackActivityGate.setCastPlaybackActive(stillCasting)
    }

    /**
     * Restores the lease of a cast that outlived the process, so [recording] can pre-empt it.
     * [connect] is only called when that cast would leave no connection for the recording. It can take
     * seconds, so a session it could not reach is not tried again until the app saves a new reference.
     */
    suspend fun reclaim(
        prefs: CastPrefs,
        recording: ProviderQuota,
        quotaFor: (sourceId: String) -> ProviderQuota,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        watchDispatcher: CoroutineDispatcher? = null,
        connect: suspend (sessionId: String, ref: CastTargetRef) -> CastSessionWatcher?,
    ) {
        if (isHeld()) return
        val persisted = withContext(ioDispatcher) {
            val sid = prefs.lastCastSessionId()?.takeIf { it.isNotBlank() } ?: return@withContext null
            val raw = prefs.lastCastRefJson() ?: return@withContext null
            val decoded = runCatching { refJson.decodeFromString(CastTargetRef.serializer(), raw) }.getOrNull()
                ?: return@withContext null
            Triple(sid, decoded, prefs.unreachableCastSessionId())
        } ?: return
        val (sessionId, ref, unreachableSid) = persisted
        val quota = quotaFor(ref.sourceId)
        if (quota.account != recording.account) return
        if (capacity.accountUsage(quota.account) + 2 <= recording.limit &&
            capacity.totalUsage() + 2 <= ProviderQuota.DEVICE_LIMIT
        ) return
        if (unreachableSid == sessionId) return
        val watch = connect(sessionId, ref)
        if (watch == null) {
            // A controller that took over meanwhile has reached the session itself.
            if (!isHeld()) {
                withContext(ioDispatcher) { prefs.markCastSessionUnreachable(sessionId) }
            }
            return
        }
        if (isHeld()) return
        val held = if (watchDispatcher != null) {
            withContext(watchDispatcher) {
                hold(expectedHolder = null, quota = quota, onSessionEnded = prefs::clearLastCastRef, watch = watch)
            }
        } else {
            hold(expectedHolder = null, quota = quota, onSessionEnded = prefs::clearLastCastRef, watch = watch)
        }
        if (held && synchronized(lock) { unattended != null || attached != null }) {
            PlaybackActivityGate.setCastPlaybackActive(true)
        }
    }

    private fun isHeld(): Boolean = synchronized(lock) { holder != null || unattended != null }

    private fun hold(
        expectedHolder: Any?,
        quota: ProviderQuota,
        onSessionEnded: () -> Unit,
        watch: CastSessionWatcher,
    ): Boolean {
        val entry = Unattended(quota, onSessionEnded)
        val claimed = synchronized(lock) {
            val ownerMatches = if (expectedHolder != null) {
                holder === expectedHolder && unattended == null
            } else {
                holder == null && unattended == null
            }
            if (!ownerMatches) return@synchronized false
            capacity.watch(owner = owner, quota = quota, isAudible = { true }) { preempt(entry) }.also { acquired ->
                if (acquired) {
                    holder = null
                    holderQuota = null
                    unattended = entry
                }
            }
        }
        if (!claimed) return false

        val session = try {
            watch { sessionEnded -> finish(entry, sessionEnded) }
        } catch (t: Throwable) {
            synchronized(lock) {
                if (unattended === entry) {
                    entry.closed = true
                    unattended = null
                    capacity.release(owner)
                }
            }
            throw t
        }
        if (session == null) {
            synchronized(lock) {
                if (unattended === entry) {
                    entry.closed = true
                    unattended = null
                    capacity.release(owner)
                }
            }
            return false
        }

        var endAfterLock = false
        var closeAfterLock = false
        val stillActive = synchronized(lock) {
            if (unattended === entry && !entry.closed) {
                entry.session = session
                true
            } else {
                endAfterLock = entry.preempted
                closeAfterLock = true
                false
            }
        }
        if (endAfterLock) runCatching { session.end() }
        if (closeAfterLock) runCatching { session.close() }
        return stillActive
    }

    private fun preempt(entry: Unattended) {
        val (session, unobserved) = synchronized(lock) {
            if (unattended !== entry) return
            entry.preempted = true
            entry.closed = true
            unattended = null
            capacity.release(owner)
            entry.session to (attached == null)
        }
        // The recorder waits for this settle window right after its lease is granted.
        ViewerTransport.remoteCastClosed(entry.quota.account)
        session?.end()
        session?.close()
        entry.onSessionEnded()
        if (unobserved) PlaybackActivityGate.setCastPlaybackActive(false)
    }

    private fun finish(entry: Unattended, sessionEnded: Boolean) {
        val (session, unobserved) = synchronized(lock) {
            if (unattended !== entry) return
            entry.closed = true
            unattended = null
            capacity.release(owner)
            entry.session to (attached == null)
        }
        session?.close()
        if (sessionEnded) entry.onSessionEnded()
        if (unobserved) PlaybackActivityGate.setCastPlaybackActive(false)
    }

    companion object {
        val device = CastLease(StreamCapacity.device)
        private val refJson = Json { ignoreUnknownKeys = true }
    }
}
