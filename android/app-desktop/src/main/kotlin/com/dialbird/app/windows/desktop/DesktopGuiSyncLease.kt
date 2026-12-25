package com.dialbird.app.windows.desktop

import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.windows.agent.EpgRefreshLease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.io.Closeable
import java.io.File

/**
 * GUI side of the cross-process [EpgRefreshLease]. The GUI owns the lease for its whole lifetime (it refreshes
 * in-process on the Settings interval, so the DVR agent daemon must not), which also makes the daemon's
 * `DaemonEpgRefresher` skip while the GUI runs.
 *
 * When the GUI starts while a daemon guide refresh is in flight, the lease is busy: [start] then takes the in-process
 * [SyncRepository.globalSyncMutex] synchronously (before the store exists, so before anything can sync), which queues
 * every GUI sync, source edit and launch sync behind the daemon's refresh instead of running it concurrently on the
 * shared database. The mutex is released as soon as the lease is acquired, or after [waitTimeoutMs] if the daemon is
 * stuck, so the GUI can never be blocked forever; in that case it keeps trying to take the lease in the background.
 *
 * Only a busy lease ([EpgRefreshLease.Attempt.Busy]) gates syncs. When the lease cannot work at all
 * ([EpgRefreshLease.Attempt.Unavailable]: locks dir not creatable, byte-range locks unsupported on a redirected
 * profile, ...) no daemon can be refreshing under it either, so the GUI syncs ungated and keeps retrying in the
 * background instead of holding every sync back for [waitTimeoutMs] on each launch.
 */
internal class DesktopGuiSyncLease(
    private val tryAcquire: () -> EpgRefreshLease.Attempt,
    private val syncMutex: Mutex = SyncRepository.globalSyncMutex,
    private val waitTimeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
    private val pollMs: Long = EpgRefreshLease.DEFAULT_POLL_MS,
    private val retryMs: Long = DEFAULT_RETRY_MS,
) : Closeable {
    constructor(rootDir: File) : this(tryAcquire = { EpgRefreshLease.tryAcquireDetailed(rootDir) })

    private val stateLock = Any()
    private var held: Closeable? = null
    private var activeJob: Job? = null
    private var activeReleaseGate: (() -> Unit)? = null
    private var closed = false

    val isHeld: Boolean
        get() = synchronized(stateLock) { held != null }

    /**
     * Takes the lease now when it is free (returns null). When it is busy, gates GUI syncs and returns the job that waits
     * for the daemon to release it; when it is unavailable, syncs stay ungated and the returned job keeps retrying.
     * Call once, before the GUI can start any sync.
     */
    fun start(scope: CoroutineScope, ioDispatcher: CoroutineDispatcher = Dispatchers.IO): Job? {
        if (isClosed()) return null
        when (val first = tryAcquire()) {
            is EpgRefreshLease.Attempt.Acquired -> {
                adopt(first.lease)
                return null
            }
            is EpgRefreshLease.Attempt.Unavailable -> {
                reportUnavailable(first)
                val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) { retryInBackground() }
                trackJob(job)
                return job
            }
            EpgRefreshLease.Attempt.Busy -> Unit
        }
        val gated = syncMutex.tryLock(this)
        System.err.println("DialbirdDesktop: a DVR agent guide refresh is in progress; syncs wait until it finishes.")
        val gateLock = Any()
        var gateHeld = gated
        val releaseGate: () -> Unit = {
            synchronized(gateLock) {
                if (gateHeld) {
                    gateHeld = false
                    syncMutex.unlock(this)
                }
            }
        }
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            val outcome = try {
                pollForLease(waitTimeoutMs)
            } finally {
                releaseGate()
            }
            when (outcome) {
                is EpgRefreshLease.Attempt.Acquired -> {
                    adopt(outcome.lease)
                    checkNotClosed()
                    return@launch
                }
                is EpgRefreshLease.Attempt.Unavailable -> {
                    checkNotClosed()
                    reportUnavailable(outcome)
                }
                EpgRefreshLease.Attempt.Busy -> {
                    checkNotClosed()
                    System.err.println(
                        "DialbirdDesktop: the DVR agent still holds the guide refresh lease after ${waitTimeoutMs / 1000L}s; syncing without it.",
                    )
                }
            }
            retryInBackground()
        }
        // Also runs when the scope is cancelled before the job ever started: the gate must never stay locked.
        job.invokeOnCompletion { releaseGate() }
        trackJob(job, releaseGate)
        return job
    }

    private fun trackJob(job: Job, releaseGate: (() -> Unit)? = null) {
        val shouldCancel: Boolean
        val previous: Job?
        val previousReleaseGate: (() -> Unit)?
        synchronized(stateLock) {
            if (closed) {
                shouldCancel = true
                previous = null
                previousReleaseGate = null
            } else {
                shouldCancel = false
                previous = activeJob
                previousReleaseGate = activeReleaseGate
                activeJob = job
                activeReleaseGate = releaseGate
            }
        }
        previous?.cancel()
        previousReleaseGate?.invoke()
        if (shouldCancel) {
            job.cancel()
            releaseGate?.invoke()
            return
        }
        job.invokeOnCompletion {
            synchronized(stateLock) {
                if (activeJob === job) {
                    activeJob = null
                    activeReleaseGate = null
                }
            }
        }
        job.start()
        if (isClosed()) {
            job.cancel()
            releaseGate?.invoke()
        }
    }

    private fun reportUnavailable(attempt: EpgRefreshLease.Attempt.Unavailable) {
        // Class name only: an I/O message carries the profile path.
        System.err.println(
            "DialbirdDesktop: guide refresh lease unavailable (${attempt.error.javaClass.simpleName}); syncing without it.",
        )
    }

    private suspend fun checkNotClosed() {
        currentCoroutineContext().ensureActive()
        if (isClosed()) throw CancellationException("DesktopGuiSyncLease closed")
    }

    private suspend fun retryInBackground() {
        while (true) {
            checkNotClosed()
            delay(retryMs)
            checkNotClosed()
            (tryAcquire() as? EpgRefreshLease.Attempt.Acquired)?.let {
                adopt(it.lease)
                checkNotClosed()
                return
            }
        }
    }

    /** [EpgRefreshLease.Attempt.Busy] when [timeoutMs] elapsed (or the lease was closed) while the lease stayed busy. */
    private suspend fun pollForLease(timeoutMs: Long): EpgRefreshLease.Attempt {
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (true) {
            checkNotClosed()
            val attempt = tryAcquire()
            if (attempt !is EpgRefreshLease.Attempt.Busy) return attempt
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) return attempt
            delay(pollMs.coerceIn(1L, remainingMs))
        }
    }

    private fun isClosed(): Boolean = synchronized(stateLock) { closed }

    private fun adopt(lease: Closeable) {
        val reject = synchronized(stateLock) {
            if (closed || held != null) {
                true
            } else {
                held = lease
                false
            }
        }
        if (reject) runCatching { lease.close() }
    }

    override fun close() {
        val lease: Closeable?
        val jobToCancel: Job?
        val gateToRelease: (() -> Unit)?
        synchronized(stateLock) {
            closed = true
            lease = held.also { held = null }
            jobToCancel = activeJob.also { activeJob = null }
            gateToRelease = activeReleaseGate.also { activeReleaseGate = null }
        }
        runCatching { jobToCancel?.cancel() }
        runCatching { gateToRelease?.invoke() }
        runCatching { lease?.close() }
    }

    companion object {
        /** A daemon guide refresh normally takes seconds to a few minutes; never hold GUI syncs back longer than this. */
        const val DEFAULT_WAIT_TIMEOUT_MS = 15L * 60_000L
        const val DEFAULT_RETRY_MS = 60_000L
    }
}
