package com.dialbird.app.recording

import kotlin.time.Clock
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

data class ProviderQuota(val account: String, val limit: Int) {
    companion object {
        const val DEVICE_LIMIT = 5
    }
}

/**
 * Priority class for a network connection lease tracked by [StreamCapacity] (T05).
 * Priority order: [DVR_RECORDING] > [LIVE_VIEWER] > [BACKGROUND_DOWNLOAD].
 */
enum class StreamConsumerKind {
    LIVE_VIEWER,
    DVR_RECORDING,
    BACKGROUND_DOWNLOAD,
}

/**
 * Immutable inspection snapshot of one active [StreamCapacity] lease (T05).
 */
data class StreamLeaseSnapshot(
    val account: String,
    val ownerId: String,
    val consumerKind: StreamConsumerKind,
    val generation: Long,
    val isAudible: Boolean,
    val acquiredAtMs: Long,
)

/** Thread-safe lease tracker shared by recorders, player slots, and downloads for per-account & device connection limits. */
class StreamCapacity(
    private val clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    enum class RecordingAvailability { FREE, WOULD_PAUSE, FULL }

    private val lock = SynchronizedObject()
    private var nextGeneration: Long = 0L

    /** Snapshot of the same lease decision used by record(). Never acquires or evicts a viewer. */
    fun recordingAvailability(quota: ProviderQuota): RecordingAvailability = synchronized(lock) {
        val affected = viewersToPauseLocked(quota) ?: return@synchronized RecordingAvailability.FULL
        if (affected.isEmpty()) RecordingAvailability.FREE else RecordingAvailability.WOULD_PAUSE
    }

    private data class Lease(
        val account: String,
        val ownerId: String,
        val consumerKind: StreamConsumerKind,
        val generation: Long,
        val acquiredAtMs: Long,
        val pauseViewer: (() -> Unit)?,
        val isAudible: () -> Boolean = { false },
    )

    private val leases = LinkedHashMap<Any, Lease>()

    private fun defaultOwnerId(owner: Any): String =
        (owner as? String)?.ifBlank { null }
            ?: "${owner::class.simpleName ?: "owner"}#${owner.hashCode().toUInt().toString(16)}"

    /** Returns an immutable snapshot of all active leases across accounts and consumers (T05). */
    fun activeLeases(): List<StreamLeaseSnapshot> = synchronized(lock) {
        leases.values.map { lease ->
            StreamLeaseSnapshot(
                account = lease.account,
                ownerId = lease.ownerId,
                consumerKind = lease.consumerKind,
                generation = lease.generation,
                isAudible = lease.consumerKind == StreamConsumerKind.LIVE_VIEWER && lease.isAudible(),
                acquiredAtMs = lease.acquiredAtMs,
            )
        }
    }

    /** Returns the number of active viewer + recorder + download leases currently held for [account]. */
    fun accountUsage(account: String): Int = synchronized(lock) {
        leases.values.count { it.account == account }
    }

    /** Returns the total number of active leases currently held across all accounts. */
    fun totalUsage(): Int = synchronized(lock) {
        leases.size
    }

    fun watch(
        owner: Any,
        quota: ProviderQuota,
        isAudible: () -> Boolean = { true },
        pause: () -> Unit,
    ): Boolean = watch(
        owner = owner,
        quota = quota,
        consumerKind = StreamConsumerKind.LIVE_VIEWER,
        isAudible = isAudible,
        pause = pause,
    )

    /**
     * Acquires a preemptible lease for [consumerKind] (typically [StreamConsumerKind.LIVE_VIEWER] or
     * [StreamConsumerKind.BACKGROUND_DOWNLOAD]).
     *
     * Preemption rules (T05):
     * - [StreamConsumerKind.BACKGROUND_DOWNLOAD] NEVER displaces any active consumer.
     * - [StreamConsumerKind.LIVE_VIEWER] may preempt [StreamConsumerKind.BACKGROUND_DOWNLOAD] leases when
     *   capacity is full, but NEVER displaces another [StreamConsumerKind.LIVE_VIEWER] or [StreamConsumerKind.DVR_RECORDING].
     * - [StreamConsumerKind.DVR_RECORDING] passed here behaves like [record] if called directly.
     */
    fun watch(
        owner: Any,
        quota: ProviderQuota,
        consumerKind: StreamConsumerKind,
        isAudible: () -> Boolean = { consumerKind == StreamConsumerKind.LIVE_VIEWER },
        pause: () -> Unit,
    ): Boolean {
        if (consumerKind == StreamConsumerKind.DVR_RECORDING) {
            return record(owner, quota)
        }
        val callbacks: List<() -> Unit> = synchronized(lock) {
            if (quota.limit <= 0) return false
            val prev = leases.remove(owner)
            val preempted: List<Map.Entry<Any, Lease>>? = when (consumerKind) {
                StreamConsumerKind.BACKGROUND_DOWNLOAD -> {
                    val accountFull = leases.values.count { it.account == quota.account } >= quota.limit
                    val deviceFull = leases.size >= ProviderQuota.DEVICE_LIMIT
                    if (accountFull || deviceFull) null else emptyList()
                }
                StreamConsumerKind.LIVE_VIEWER -> {
                    downloadsToPreemptLocked(quota)
                }
                StreamConsumerKind.DVR_RECORDING -> null
            }
            if (preempted == null) {
                if (prev != null) leases[owner] = prev
                return false
            }
            val pauseCallbacks = ArrayList<() -> Unit>(preempted.size)
            for ((key, lease) in preempted) {
                leases.remove(key)
                lease.pauseViewer?.let(pauseCallbacks::add)
            }
            val effectiveAudible: () -> Boolean =
                if (consumerKind == StreamConsumerKind.BACKGROUND_DOWNLOAD) ({ false }) else isAudible
            leases[owner] = Lease(
                account = quota.account,
                ownerId = defaultOwnerId(owner),
                consumerKind = consumerKind,
                generation = ++nextGeneration,
                acquiredAtMs = clockMs(),
                pauseViewer = pause,
                isAudible = effectiveAudible,
            )
            pauseCallbacks
        }
        invokePauseCallbacks(callbacks)
        return true
    }

    fun owns(owner: Any): Boolean = synchronized(lock) { owner in leases }

    fun willInterruptViewing(quota: ProviderQuota): Boolean = synchronized(lock) {
        viewersToPauseLocked(quota)?.any { it.value.consumerKind == StreamConsumerKind.LIVE_VIEWER } == true
    }

    private fun downloadsToPreemptLocked(quota: ProviderQuota): List<Map.Entry<Any, Lease>>? {
        if (quota.limit <= 0) return null
        val same = leases.filterValues { it.account == quota.account }
        val nonDownloadSame = same.values.count { it.consumerKind != StreamConsumerKind.BACKGROUND_DOWNLOAD }
        val nonDownloadTotal = leases.values.count { it.consumerKind != StreamConsumerKind.BACKGROUND_DOWNLOAD }
        if (nonDownloadSame >= quota.limit || nonDownloadTotal >= ProviderQuota.DEVICE_LIMIT) return null
        val downloads = leases.entries.filter { it.value.consumerKind == StreamConsumerKind.BACKGROUND_DOWNLOAD }
        val neededHere = (same.size + 1 - quota.limit).coerceAtLeast(0)
        val selected = downloads.filter { it.value.account == quota.account }.take(neededHere)
        if (selected.size < neededHere) return null
        val neededElsewhere = (leases.size + 1 - ProviderQuota.DEVICE_LIMIT - selected.size).coerceAtLeast(0)
        val extra = downloads.filterNot { it in selected }.take(neededElsewhere)
        if (extra.size < neededElsewhere) return null
        return selected + extra
    }

    private fun preemptionRank(lease: Lease): Int = when {
        lease.consumerKind == StreamConsumerKind.BACKGROUND_DOWNLOAD -> 0
        !lease.isAudible() -> 1
        else -> 2
    }

    private fun viewersToPauseLocked(quota: ProviderQuota): List<Map.Entry<Any, Lease>>? {
        if (quota.limit <= 0) return null
        val same = leases.filterValues { it.account == quota.account }
        if (same.values.count { it.pauseViewer == null } >= quota.limit ||
            leases.values.count { it.pauseViewer == null } >= ProviderQuota.DEVICE_LIMIT
        ) return null
        val preemptible = leases.entries
            .filter { it.value.pauseViewer != null }
            .sortedBy { preemptionRank(it.value) }
        val neededHere = (same.size + 1 - quota.limit).coerceAtLeast(0)
        val selected = preemptible.filter { it.value.account == quota.account }.take(neededHere)
        if (selected.size < neededHere) return null
        val neededElsewhere = (leases.size + 1 - ProviderQuota.DEVICE_LIMIT - selected.size).coerceAtLeast(0)
        val extra = preemptible.filterNot { it in selected }.take(neededElsewhere)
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
        leases[owner] = Lease(
            account = quota.account,
            ownerId = defaultOwnerId(owner),
            consumerKind = StreamConsumerKind.DVR_RECORDING,
            generation = ++nextGeneration,
            acquiredAtMs = clockMs(),
            pauseViewer = null,
        )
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
