package com.dialbird.app.vm.core

import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.vm.PeriodicRefreshOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.concurrent.Volatile

/**
 * In-process replacement for Android's WorkManager periodic refresh, for hosts whose process keeps running for days
 * (Desktop: close-to-tray plus the single-instance lock). While [configure]d as enabled it checks every
 * [checkIntervalMs] (and immediately on [nudge], e.g. window restore or resume from sleep) whether the playlists/EPG
 * are older than the refresh interval, via [refresh].
 *
 * A due refresh that is blocked by playback or a recording ([PeriodicRefreshOutcome.DEFERRED_BUSY]) is deferred and
 * retried on every check rather than skipped; once it has been deferred for [maxDeferralMs] the next check passes
 * `allowWhileBusy = true` so the guide cannot go stale during very long viewing or recording sessions.
 */
class InProcessPeriodicSyncScheduler(
    private val scope: CoroutineScope,
    private val refresh: suspend (allowWhileBusy: Boolean) -> PeriodicRefreshOutcome,
    private val nowMs: () -> Long = { vmCurrentTimeMs() },
    private val initialDelayMs: Long = DEFAULT_INITIAL_DELAY_MS,
    private val checkIntervalMs: Long = DEFAULT_CHECK_INTERVAL_MS,
    private val maxDeferralMs: Long = DEFAULT_MAX_DEFERRAL_MS,
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val lock = SynchronizedObject()
    @Volatile private var loopJob: Job? = null

    @Volatile var intervalHours: Int = BackgroundSyncPolicy.clampIntervalHours(12)
        private set

    @Volatile var enabled: Boolean = false
        private set

    /** Wall-clock time the current due refresh was first deferred because the app was busy, or null. */
    @Volatile var deferredSinceMs: Long? = null
        private set

    @Volatile var lastOutcome: PeriodicRefreshOutcome? = null
        private set

    val isRunning: Boolean
        get() = synchronized(lock) { loopJob?.isActive == true }

    /** Mirrors [SourceSyncPlatform.schedulePeriodicSync]; [forceUpdate] re-checks staleness right away. */
    fun configure(intervalHours: Int, enabled: Boolean, forceUpdate: Boolean = false) {
        val clampedHours = BackgroundSyncPolicy.clampIntervalHours(intervalHours)
        synchronized(lock) {
            this.intervalHours = clampedHours
            this.enabled = enabled
            if (!enabled) {
                loopJob?.cancel()
                loopJob = null
                deferredSinceMs = null
                drainWakeLocked()
                return
            }
            if (loopJob?.isActive == true) {
                if (forceUpdate) wake.trySend(Unit)
                return
            }
            drainWakeLocked()
            loopJob = scope.launch { runLoop(immediate = forceUpdate) }
        }
    }

    /** Re-check now (window restored, focus regained, system resumed from sleep). */
    fun nudge() {
        synchronized(lock) {
            if (enabled) wake.trySend(Unit)
        }
    }

    fun stop() {
        synchronized(lock) {
            enabled = false
            loopJob?.cancel()
            loopJob = null
            deferredSinceMs = null
            drainWakeLocked()
        }
    }

    private fun drainWakeLocked() {
        while (wake.tryReceive().isSuccess) {
            // Drain any stale conflated wake token across stop/restart boundaries.
        }
    }

    /** One check; exposed for tests. Returns the refresh outcome (null when disabled). */
    suspend fun checkOnce(): PeriodicRefreshOutcome? {
        if (!enabled) return null
        val since = deferredSinceMs
        val allowWhileBusy = since != null && nowMs() - since >= maxDeferralMs
        val outcome = try {
            refresh(allowWhileBusy)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            PeriodicRefreshOutcome.OFFLINE
        }
        lastOutcome = outcome
        deferredSinceMs = when (outcome) {
            PeriodicRefreshOutcome.DEFERRED_BUSY -> since ?: nowMs()
            PeriodicRefreshOutcome.OFFLINE,
            PeriodicRefreshOutcome.ALREADY_SYNCING -> since
            PeriodicRefreshOutcome.DISABLED,
            PeriodicRefreshOutcome.NOT_DUE,
            PeriodicRefreshOutcome.STARTED -> null
        }
        return outcome
    }

    private suspend fun runLoop(immediate: Boolean = false) {
        if (!immediate) {
            waitForNextCheck(initialDelayMs)
        }
        while (enabled) {
            checkOnce()
            if (!enabled) break
            waitForNextCheck(checkIntervalMs)
        }
    }

    private suspend fun waitForNextCheck(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) { wake.receive() }
    }

    companion object {
        const val DEFAULT_INITIAL_DELAY_MS = 2L * 60_000L
        const val DEFAULT_CHECK_INTERVAL_MS = 15L * 60_000L
        const val DEFAULT_MAX_DEFERRAL_MS = 2L * 60L * 60_000L
    }
}
