package com.dialbird.app.recording

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

data class ProviderQuota(val account: String, val limit: Int) {
    companion object {
        const val DEVICE_LIMIT = 5
    }
}

/** Thread-safe lease tracker shared by recorders and player slots for per-account & device connection limits. */
class StreamCapacity {
    enum class RecordingAvailability { FREE, WOULD_PAUSE, FULL }

    private val lock = SynchronizedObject()

    /** Snapshot of the same lease decision used by record(). Never acquires or evicts a viewer. */
    fun recordingAvailability(quota: ProviderQuota): RecordingAvailability = synchronized(lock) {
        val affected = viewersToPauseLocked(quota) ?: return@synchronized RecordingAvailability.FULL
        if (affected.isEmpty()) RecordingAvailability.FREE else RecordingAvailability.WOULD_PAUSE
    }

    private data class Lease(
        val account: String,
        val pauseViewer: (() -> Unit)?,
        val isAudible: () -> Boolean = { false },
    )
    private val leases = LinkedHashMap<Any, Lease>()

    /** Returns the number of active viewer + recorder leases currently held for [account]. */
    fun accountUsage(account: String): Int = synchronized(lock) {
        leases.values.count { it.account == account }
    }

    /** Returns the total number of active viewer + recorder leases currently held across all accounts. */
    fun totalUsage(): Int = synchronized(lock) {
        leases.size
    }

    fun watch(owner: Any, quota: ProviderQuota, isAudible: () -> Boolean = { true }, pause: () -> Unit): Boolean =
        synchronized(lock) {
            if (quota.limit <= 0) return@synchronized false
            val prev = leases.remove(owner)
            if (leases.size >= ProviderQuota.DEVICE_LIMIT ||
                leases.values.count { it.account == quota.account } >= quota.limit
            ) {
                if (prev != null) leases[owner] = prev
                return@synchronized false
            }
            leases[owner] = Lease(quota.account, pause, isAudible)
            true
        }

    fun owns(owner: Any): Boolean = synchronized(lock) { owner in leases }

    fun willInterruptViewing(quota: ProviderQuota): Boolean = synchronized(lock) {
        viewersToPauseLocked(quota)?.isNotEmpty() == true
    }

    private fun viewersToPauseLocked(quota: ProviderQuota): List<Map.Entry<Any, Lease>>? {
        if (quota.limit <= 0) return null
        val same = leases.filterValues { it.account == quota.account }
        if (same.values.count { it.pauseViewer == null } >= quota.limit ||
            leases.values.count { it.pauseViewer == null } >= ProviderQuota.DEVICE_LIMIT
        ) return null
        val viewers = leases.entries.filter { it.value.pauseViewer != null }.sortedBy { it.value.isAudible() }
        val neededHere = (same.size + 1 - quota.limit).coerceAtLeast(0)
        val selected = viewers.filter { it.value.account == quota.account }.take(neededHere)
        if (selected.size < neededHere) return null
        val neededElsewhere = (leases.size + 1 - ProviderQuota.DEVICE_LIMIT - selected.size).coerceAtLeast(0)
        val extra = viewers.filterNot { it in selected }.take(neededElsewhere)
        if (extra.size < neededElsewhere) return null
        return selected + extra
    }

    private fun acquireRecorderLocked(owner: Any, quota: ProviderQuota): List<() -> Unit>? {
        if (quota.limit <= 0) return null
        val prev = leases[owner]
        if (prev != null && prev.account == quota.account && prev.pauseViewer == null) {
            return emptyList()
        }
        // Exclude owner's own prior lease so upgrading viewer->recorder or transferring doesn't double-count.
        if (prev != null) leases.remove(owner)
        val viewers = viewersToPauseLocked(quota)
        if (viewers == null) {
            if (prev != null) leases[owner] = prev
            return null
        }
        val callbacks = ArrayList<() -> Unit>(viewers.size)
        for ((key, lease) in viewers) {
            leases.remove(key)
            lease.pauseViewer?.let(callbacks::add)
        }
        leases[owner] = Lease(quota.account, null)
        return callbacks
    }

    private fun invokePauseCallbacks(callbacks: List<() -> Unit>) {
        for (cb in callbacks) {
            try {
                cb.invoke()
            } catch (_: Exception) {
                // Best-effort viewer handoff: never abort remaining callbacks or corrupt committed leases.
            }
        }
    }

    fun record(owner: Any, quota: ProviderQuota): Boolean {
        val callbacks = synchronized(lock) { acquireRecorderLocked(owner, quota) } ?: return false
        invokePauseCallbacks(callbacks)
        return true
    }

    /** Atomically transfers an active recording lease to [newQuota]; restores previous lease if unavailable. */
    fun transferRecording(owner: Any, newQuota: ProviderQuota): Boolean {
        val callbacks = synchronized(lock) { acquireRecorderLocked(owner, newQuota) } ?: return false
        invokePauseCallbacks(callbacks)
        return true
    }

    fun release(owner: Any) {
        synchronized(lock) {
            leases.remove(owner)
        }
    }

    companion object { val device = StreamCapacity() }
}
