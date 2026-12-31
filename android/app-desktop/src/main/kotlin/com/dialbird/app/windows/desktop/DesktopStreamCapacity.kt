package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.i18n.ComposeResourceStrings
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.TuneTimingBreakdown
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.SlotLeaseState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingOrigin
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.err_provider_conn_limit
import com.dialbird.shared.ui.generated.resources.err_recording_handoff
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString

/**
 * D-06: Desktop live/multi-view player slots hold [StreamCapacity] watch leases, like Android's player pool, so
 * provider connection limits are enforced between live viewing and DVR captures and
 * `DialbirdStore.recordingWillInterruptViewing` sees the viewers.
 *
 * Although [StreamCapacity] itself is thread-safe (internally synchronized), lease mutations and preemption
 * callbacks are still funneled through [ownerDispatcher] (the Swing EDT on Desktop) to keep slot-lifecycle
 * transitions ordered with the store and multi-view controller UI callbacks.
 */
class DesktopViewerCapacityLeases(
    private val capacity: StreamCapacity = StreamCapacity.device,
    private val ownerDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    /**
     * Stable per-slot owner token, exposed through [capacityOwner] so the shared multi-view controller can tell
     * whether a tile still holds its lease (Android uses the pooled slot object the same way).
     */
    private class ViewerLease(val slotId: Int) {
        override fun toString(): String = "DesktopViewerLease(slot=$slotId)"
    }

    /** Outcome of [acquire]. */
    enum class AcquireResult {
        /** The slot now holds a watch lease for this open. */
        ACQUIRED,

        /** The provider (or device) connection limit is already used by recordings or other viewers. */
        LIMIT_REACHED,

        /** A stop/release/forget or a newer open on this slot happened while the acquire waited for the owner thread. */
        SUPERSEDED,
    }

    private val tokens = ConcurrentHashMap<Int, ViewerLease>()
    private val held = ConcurrentHashMap.newKeySet<Int>()
    private val leaseRequired = ConcurrentHashMap.newKeySet<Int>()
    private val pendingReleases = ConcurrentLinkedQueue<ViewerLease>()
    private val generationCounter = AtomicLong(0L)
    private val slotGenerations = ConcurrentHashMap<Int, Long>()

    /** Test seam: runs on the owner thread right after [acquire]'s generation check, before the slot is marked held. */
    internal var afterGenerationCheckForTest: (() -> Unit)? = null

    fun capacityOwner(slotId: Int): Any = tokens.computeIfAbsent(slotId) { ViewerLease(it) }

    /**
     * Starts a lease-bound open on [slotId] and returns its generation. Call it on the caller's thread *before*
     * [acquire] so a stop/release/forget issued while the acquire waits for the owner thread supersedes it.
     */
    fun beginOpen(slotId: Int): Long = bumpGeneration(slotId)

    private fun bumpGeneration(slotId: Int): Long =
        synchronized(slotGenerations) { generationCounter.incrementAndGet().also { slotGenerations[slotId] = it } }

    internal suspend fun failIfCurrent(slotId: Int, generation: Long, fail: () -> Unit) {
        withContext(ownerDispatcher) {
            synchronized(slotGenerations) {
                if (isCurrent(slotId, generation) && !ownsLease(slotId)) fail()
            }
        }
    }

    internal fun isCurrent(slotId: Int, generation: Long): Boolean = slotGenerations[slotId] == generation

    /**
     * Takes a watch lease for [slotId] against [quota] for the open started by [beginOpen] ([generation]).
     * [onPreempted] runs on the owner thread when a starting recording takes this viewer's connection.
     */
    suspend fun acquire(
        slotId: Int,
        generation: Long,
        quota: ProviderQuota,
        isAudible: () -> Boolean,
        onPreempted: () -> Unit,
    ): AcquireResult = withContext(ownerDispatcher) {
        // Releases requested from other threads (stop/release off the EDT) must land before this watch is counted.
        drainPendingReleases()
        // A forget/stop/newer open since beginOpen(): never resurrect a lease for a slot that was let go.
        if (!isCurrent(slotId, generation)) return@withContext AcquireResult.SUPERSEDED
        afterGenerationCheckForTest?.invoke()
        val newlyRequired = leaseRequired.add(slotId)
        val token = capacityOwner(slotId) as ViewerLease
        held.add(slotId)
        // watch() restores the previous lease on rejection. A failed desktop open stops this
        // slot, so release that restored lease before losing track of its owner.
        val acquired = capacity.watch(token, quota, isAudible) {
            if (held.remove(slotId)) onPreempted()
        }
        if (!acquired) {
            held.remove(slotId)
            capacity.release(token)
        }
        // A forget/stop/newer open from another thread may have landed between the check above and the watch (its
        // held.remove() found nothing to release yet): it wins, so undo the lease this open just took.
        if (!isCurrent(slotId, generation)) {
            if (acquired) {
                held.remove(slotId)
                capacity.release(token)
            }
            // Same state as the early SUPERSEDED return: a newer open's own acquire re-registers the requirement.
            if (newlyRequired) leaseRequired.remove(slotId)
            return@withContext AcquireResult.SUPERSEDED
        }
        if (acquired) AcquireResult.ACQUIRED else AcquireResult.LIMIT_REACHED
    }

    /**
     * Drops the lease taken for the open [generation] when that open failed or was cancelled. A newer open on the
     * same slot keeps its own lease.
     */
    fun releaseIfCurrent(slotId: Int, generation: Long) {
        // Atomic compare-and-bump: a newer beginOpen() racing this call either wins (and keeps its generation, so
        // nothing is released) or happens after it (and its acquire is not superseded by this release).
        val next = generationCounter.incrementAndGet()
        if (synchronized(slotGenerations) { slotGenerations.replace(slotId, generation, next) }) releaseHeld(slotId)
    }

    /**
     * The slot's current open needs no provider connection (local file, Plex/Jellyfin, recording playback) or the
     * slot is being stopped/released: drop its lease and requirement.
     */
    fun forget(slotId: Int) {
        leaseRequired.remove(slotId)
        release(slotId)
    }

    fun release(slotId: Int) {
        // Supersede any acquire still waiting for the owner thread, even when no lease is held yet.
        bumpGeneration(slotId)
        releaseHeld(slotId)
    }

    private fun releaseHeld(slotId: Int) {
        if (!held.remove(slotId)) return
        pendingReleases.add(capacityOwner(slotId) as ViewerLease)
        runOnOwner(::drainPendingReleases)
    }

    private fun drainPendingReleases() {
        while (true) {
            val token = pendingReleases.poll() ?: return
            // A newer acquire on this slot already re-registered the token; keep that lease.
            if (token.slotId in held) continue
            runCatching { capacity.release(token) }
        }
    }

    fun releaseAll() {
        leaseRequired.clear()
        // Supersede every open still waiting for the owner thread too, not only the slots that already hold a lease.
        for (slotId in slotGenerations.keys) {
            bumpGeneration(slotId)
        }
        for (slotId in held) {
            release(slotId)
        }
    }

    /** Mirrors Android's `ownsCapacityLease`: true when the current open holds its lease or never needed one. */
    fun ownsLease(slotId: Int): Boolean = slotId !in leaseRequired || slotId in held

    /** Tri-state capacity lease status separating unmetered playback from a held or lost quota lease (T05). */
    fun leaseState(slotId: Int): SlotLeaseState = when {
        slotId !in leaseRequired -> SlotLeaseState.UNMETERED
        slotId in held -> SlotLeaseState.HELD
        else -> SlotLeaseState.LOST
    }

    private fun runOnOwner(block: () -> Unit) {
        if (ownerDispatcher.isDispatchNeeded(EmptyCoroutineContext)) {
            ownerDispatcher.dispatch(EmptyCoroutineContext, Runnable { runCatching(block) })
        } else {
            runCatching(block)
        }
    }
}

/**
 * D-06: [PlayerSlotHandle] decorator that takes a provider watch lease before a quota-bound stream opens, refuses the
 * open with a localized "connection limit" error when the account's connections are all in use, and stops the slot
 * with RECORDING_HANDOFF when a starting DVR capture pre-empts it (Android `failActiveHolder` parity).
 */
internal class CapacityLeasedSlotHandle(
    private val slotId: Int,
    private val inner: PlayerSlotHandle,
    private val engine: LibMpvPlaybackEngine,
    private val leases: DesktopViewerCapacityLeases,
    private val messages: () -> DesktopCapacityMessages,
    private val failureScope: CoroutineScope,
) : PlayerSlotHandle by inner {
    override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
        val quota = request.quota
        if (quota == null || !engine.hasSlot(slotId)) {
            leases.forget(slotId)
            inner.open(request, config)
            return
        }
        val channelId = config.channelId
        val generation = leases.beginOpen(slotId)
        var opened = false
        try {
            val result = leases.acquire(
                slotId = slotId,
                generation = generation,
                quota = quota,
                isAudible = {
                    // Muted, zero-volume and non-focused multi-view tiles are silent (Android `volume > 0` parity).
                    engine.slots.value[slotId]?.playWhenReady == true && engine.isSlotEffectivelyAudible(slotId)
                },
                onPreempted = {
                    failureScope.launch {
                        // A newer open or stop() on this slot since the hand-off owns the slot now; leave it alone.
                        if (!leases.isCurrent(slotId, generation) || leases.ownsLease(slotId)) return@launch
                        val message = messages().recordingHandoff()
                        leases.failIfCurrent(slotId, generation) {
                            engine.failSlot(slotId, channelId, PlaybackErrorCode.RECORDING_HANDOFF, message, inner)
                        }
                    }
                },
            )
            when (result) {
                // The slot was stopped/released or re-opened while this open waited: the newer action owns it.
                DesktopViewerCapacityLeases.AcquireResult.SUPERSEDED -> return
                DesktopViewerCapacityLeases.AcquireResult.LIMIT_REACHED -> {
                    val message = withContext(Dispatchers.IO) { messages().providerConnectionLimit() }
                    leases.failIfCurrent(slotId, generation) {
                        engine.failSlot(slotId, channelId, PlaybackErrorCode.UNAVAILABLE, message, inner)
                    }
                    return
                }
                DesktopViewerCapacityLeases.AcquireResult.ACQUIRED -> Unit
            }
            inner.open(request, config)
            opened = true
        } finally {
            // A failed or cancelled open (including a lease granted just before the caller was cancelled) never keeps
            // the provider connection it reserved; the exception, CancellationException included, still propagates.
            if (!opened) leases.releaseIfCurrent(slotId, generation)
        }
    }

    override fun stop() {
        leases.forget(slotId)
        inner.stop()
    }

    override fun stop(clearItems: Boolean) {
        leases.forget(slotId)
        inner.stop(clearItems)
    }

    override fun ownsCapacityLease(): Boolean = leases.ownsLease(slotId)

    override fun capacityLeaseState(): SlotLeaseState = leases.leaseState(slotId)

    override fun tuneTimingBreakdown(): TuneTimingBreakdown? = inner.tuneTimingBreakdown()
}

/**
 * D-06: the DVR agent captures in its own process, so its connections are invisible to this process's
 * [StreamCapacity]. This mirror registers a recorder lease for every capture that is running (ACTIVE) or about to
 * start (SCHEDULED within [startLeadMs]), exactly like Android's `RecordingService` calls `StreamCapacity.record`:
 * contended live viewers of that provider account are paused (RECORDING_HANDOFF) before the agent connects, new
 * viewers are refused while the capture uses the last connection, and `recordingWillInterruptViewing` counts the
 * running captures. Call [sync] only on the [StreamCapacity] owner thread.
 */
class DesktopRecordingCapacityMirror(
    private val capacity: StreamCapacity = StreamCapacity.device,
    private val startLeadMs: Long = START_LEAD_MS,
    private val scheduledGraceMs: Long = SCHEDULED_GRACE_MS,
    private val activeGraceMs: Long = ACTIVE_GRACE_MS,
) {
    private class RecorderLease(val recordingId: String)

    private val held = LinkedHashMap<String, RecorderLease>()

    /**
     * Reconciles recorder leases with [recordings] at [nowMs]. Returns the epoch time of the next schedule boundary
     * that needs another [sync] (a capture becoming due or expiring), or null when nothing is pending.
     * Returning null from [quotaFor] exempts a recording (e.g., server-managed Dispatcharr captures) from local
     * device/provider lease tracking.
     */
    fun sync(recordings: List<Recording>, nowMs: Long, quotaFor: (sourceId: String) -> ProviderQuota?): Long? =
        syncRecordings(recordings, nowMs) { rec -> quotaFor(rec.sourceId) }

    /**
     * Recording-aware overload allowing [quotaForRecording] to inspect full recording metadata (such as origin)
     * and return null for server-managed captures that do not consume a local stream slot.
     */
    fun syncRecordings(
        recordings: List<Recording>,
        nowMs: Long,
        quotaForRecording: (Recording) -> ProviderQuota?,
    ): Long? {
        val dueWithQuota = LinkedHashMap<String, Pair<Recording, ProviderQuota>>()
        for (rec in recordings) {
            if (!isDue(rec, nowMs)) continue
            val quota = quotaForRecording(rec) ?: continue
            dueWithQuota[rec.id] = rec to quota
        }
        held.keys.filter { it !in dueWithQuota }.forEach { id -> held.remove(id)?.let(capacity::release) }
        for ((id, pair) in dueWithQuota) {
            val (_, quota) = pair
            val owner = held[id] ?: RecorderLease(id)
            if (capacity.record(owner, quota)) {
                held[id] = owner
            } else if (!capacity.owns(owner)) {
                // Every connection of this account is already used by other captures: nothing to pre-empt.
                held.remove(id)
            }
        }
        return recordings.asSequence()
            .filter { !isExemptRecording(it) && quotaForRecording(it) != null }
            .flatMap { rec ->
                when (rec.status) {
                    Recording.SCHEDULED -> sequenceOf(
                        rec.startMs - startLeadMs,
                        minOf(rec.endMs, rec.startMs + scheduledGraceMs),
                    )
                    Recording.ACTIVE -> sequenceOf(rec.endMs + activeGraceMs)
                    else -> emptySequence()
                }
            }
            .filter { it > nowMs }
            .minOrNull()
    }

    fun heldRecordingIds(): Set<String> = LinkedHashSet(held.keys)

    fun releaseAll() {
        held.values.forEach(capacity::release)
        held.clear()
    }

    private fun isExemptRecording(rec: Recording): Boolean =
        rec.sourceId == Recording.NAS_SHARED_SOURCE_ID ||
            rec.origin == RecordingOrigin.DISPATCHARR_SERVER ||
            rec.originDevice?.contains("dispatcharr", ignoreCase = true) == true

    private fun isDue(rec: Recording, nowMs: Long): Boolean {
        if (isExemptRecording(rec)) return false
        return when (rec.status) {
            Recording.ACTIVE -> nowMs < rec.endMs + activeGraceMs
            // A SCHEDULED row that never turned ACTIVE shortly after its start means the agent did not run;
            // stop holding the connection so live viewing is not blocked by a capture that is not happening.
            Recording.SCHEDULED -> nowMs >= rec.startMs - startLeadMs &&
                nowMs < minOf(rec.endMs, rec.startMs + scheduledGraceMs)
            else -> false
        }
    }

    companion object {
        /** Pre-empt the contended viewer just before the agent opens its connection. */
        const val START_LEAD_MS = 3_000L
        const val SCHEDULED_GRACE_MS = 2 * 60_000L
        const val ACTIVE_GRACE_MS = 2 * 60_000L
    }
}

/** Localized player messages for provider-capacity outcomes on Desktop. */
interface DesktopCapacityMessages {
    fun recordingHandoff(): String
    fun providerConnectionLimit(): String

    companion object {
        /** Resolves the shared Compose resources in the app language, falling back to English. */
        fun forLanguage(languageTagProvider: () -> String): DesktopCapacityMessages = object : DesktopCapacityMessages {
            override fun recordingHandoff(): String =
                resolve(languageTagProvider(), true) ?: English.recordingHandoff()

            override fun providerConnectionLimit(): String =
                resolve(languageTagProvider(), false) ?: English.providerConnectionLimit()
        }

        val English: DesktopCapacityMessages = object : DesktopCapacityMessages {
            override fun recordingHandoff(): String =
                "Watching paused for recording. You can watch again when a connection is free."

            override fun providerConnectionLimit(): String =
                "Provider connection limit reached. Stop another stream or recording to watch."
        }

        private fun resolve(languageTag: String, handoff: Boolean): String? = runCatching {
            val tag = DialbirdLocales.resolveSupportedLocale(
                languageTag.ifBlank { Locale.getDefault().toLanguageTag() },
            ).tag
            val env = ComposeResourceStrings.environmentForTag(tag)
            runBlocking {
                getString(env, if (handoff) Res.string.err_recording_handoff else Res.string.err_provider_conn_limit)
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}
