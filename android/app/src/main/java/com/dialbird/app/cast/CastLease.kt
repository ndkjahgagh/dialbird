package com.dialbird.app.cast

import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.vm.core.CastPrefs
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
            unattended.also { unattended = null }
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
            unattended.also { unattended = null }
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
        val kept = quota != null && hold(quota, onSessionEnded, watch)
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
        connect: suspend (sessionId: String, ref: CastTargetRef) -> CastSessionWatcher?,
    ) {
        if (isHeld()) return
        val sessionId = prefs.lastCastSessionId()?.takeIf { it.isNotBlank() } ?: return
        val ref = prefs.lastCastRefJson()?.let { raw ->
            runCatching { refJson.decodeFromString(CastTargetRef.serializer(), raw) }.getOrNull()
        } ?: return
        val quota = quotaFor(ref.sourceId)
        if (quota.account != recording.account) return
        if (capacity.accountUsage(quota.account) + 2 <= recording.limit &&
            capacity.totalUsage() + 2 <= ProviderQuota.DEVICE_LIMIT
        ) return
        if (prefs.unreachableCastSessionId() == sessionId) return
        val watch = connect(sessionId, ref)
        if (watch == null) {
            // A controller that took over meanwhile has reached the session itself.
            if (!isHeld()) prefs.markCastSessionUnreachable(sessionId)
            return
        }
        if (isHeld()) return
        if (hold(quota, prefs::clearLastCastRef, watch)) PlaybackActivityGate.setCastPlaybackActive(true)
    }

    private fun isHeld(): Boolean = synchronized(lock) { holder != null || unattended != null }

    private fun hold(quota: ProviderQuota, onSessionEnded: () -> Unit, watch: CastSessionWatcher): Boolean {
        val entry = Unattended(quota, onSessionEnded)
        val session = watch { sessionEnded -> finish(entry, sessionEnded) } ?: return false
        entry.session = session
        val held = synchronized(lock) {
            capacity.watch(owner = owner, quota = quota, isAudible = { true }) { preempt(entry) }.also { acquired ->
                if (acquired) {
                    holder = null
                    holderQuota = null
                    unattended = entry
                }
            }
        }
        if (!held) session.close()
        return held
    }

    private fun preempt(entry: Unattended) {
        // The recorder waits for this settle window right after its lease is granted.
        ViewerTransport.remoteCastClosed(entry.quota.account)
        entry.session?.end()
        finish(entry, sessionEnded = true)
    }

    private fun finish(entry: Unattended, sessionEnded: Boolean) {
        val unobserved = synchronized(lock) {
            if (unattended !== entry) return
            unattended = null
            capacity.release(owner)
            attached == null
        }
        entry.session?.close()
        if (sessionEnded) entry.onSessionEnded()
        if (unobserved) PlaybackActivityGate.setCastPlaybackActive(false)
    }

    companion object {
        val device = CastLease(StreamCapacity.device)
        private val refJson = Json { ignoreUnknownKeys = true }
    }
}
