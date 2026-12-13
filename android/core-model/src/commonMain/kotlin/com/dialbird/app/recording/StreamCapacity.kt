package com.dialbird.app.recording

data class ProviderQuota(val account: String, val limit: Int) {
    companion object {
        const val DEVICE_LIMIT = 5
    }
}

/** Owned on the main thread. Recorder and all player slots share a subscription's limit. */
class StreamCapacity {
    enum class RecordingAvailability { FREE, WOULD_PAUSE, FULL }

    /** Snapshot of the same lease decision used by record(). Never acquires or evicts a viewer. */
    fun recordingAvailability(quota: ProviderQuota): RecordingAvailability {
        val affected = viewersToPause(quota) ?: return RecordingAvailability.FULL
        return if (affected.isEmpty()) RecordingAvailability.FREE else RecordingAvailability.WOULD_PAUSE
    }

    private data class Lease(
        val account: String,
        val pauseViewer: (() -> Unit)?,
        val isAudible: () -> Boolean = { false },
    )
    private val leases = LinkedHashMap<Any, Lease>()

    fun watch(owner: Any, quota: ProviderQuota, isAudible: () -> Boolean = { true }, pause: () -> Unit): Boolean {
        release(owner)
        if (leases.size >= ProviderQuota.DEVICE_LIMIT || leases.values.count { it.account == quota.account } >= quota.limit) return false
        leases[owner] = Lease(quota.account, pause, isAudible)
        return true
    }

    fun owns(owner: Any): Boolean = owner in leases

    fun willInterruptViewing(quota: ProviderQuota): Boolean {
        return viewersToPause(quota)?.isNotEmpty() == true
    }

    private fun viewersToPause(quota: ProviderQuota): List<Map.Entry<Any, Lease>>? {
        val same = leases.filterValues { it.account == quota.account }
        if (same.values.count { it.pauseViewer == null } >= quota.limit ||
            leases.values.count { it.pauseViewer == null } >= ProviderQuota.DEVICE_LIMIT) return null
        val viewers = leases.entries.filter { it.value.pauseViewer != null }.sortedBy { it.value.isAudible() }
        val neededHere = (same.size + 1 - quota.limit).coerceAtLeast(0)
        val selected = viewers.filter { it.value.account == quota.account }.take(neededHere)
        val neededElsewhere = (leases.size + 1 - ProviderQuota.DEVICE_LIMIT - selected.size).coerceAtLeast(0)
        return selected + viewers.filterNot { it in selected }.take(neededElsewhere)
    }

    fun record(owner: Any, quota: ProviderQuota): Boolean {
        val prev = leases[owner]
        if (prev != null && prev.account == quota.account && prev.pauseViewer == null) return true
        // Exclude owner's own prior watch lease so upgrading viewer->recorder doesn't double-count against quota.
        if (prev != null) leases.remove(owner)
        val viewers = viewersToPause(quota)
        if (viewers == null) {
            if (prev != null) leases[owner] = prev
            return false
        }
        viewers.forEach { (key, lease) ->
            leases.remove(key)
            lease.pauseViewer?.invoke()
        }
        leases[owner] = Lease(quota.account, null)
        return true
    }

    /** Atomically transfers an active recording lease to [newQuota]; restores previous lease if unavailable. */
    fun transferRecording(owner: Any, newQuota: ProviderQuota): Boolean {
        val prev = leases[owner]
        if (prev != null && prev.account == newQuota.account && prev.pauseViewer == null) return true
        if (prev != null) leases.remove(owner)
        val ok = record(owner, newQuota)
        if (!ok && prev != null) {
            leases[owner] = prev
        }
        return ok
    }

    fun release(owner: Any) { leases.remove(owner) }

    companion object { val device = StreamCapacity() }
}
