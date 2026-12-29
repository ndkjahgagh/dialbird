package com.dialbird.app.player

import com.dialbird.app.player.AndroidMpvPlaybackEngine.AudioPassthroughStage

/**
 * Provider connection held by one libmpv slot holder. [begin] must run before the holder's
 * `StreamCapacity` lease is released, so whoever takes over the account waits for mpv to close.
 * Safe to call from any thread; every transition is idempotent.
 */
internal class MpvProviderDrain {
    private var account: String? = null
    private var pending: ViewerTransport.Companion.ExternalDrainHandle? = null

    @Synchronized
    fun onLeaseAcquired(account: String) {
        this.account = account
    }

    @Synchronized
    fun begin() {
        val closing = account ?: return
        account = null
        pending = ViewerTransport.beginExternalDrain(closing)
    }

    @Synchronized
    fun complete() {
        pending?.complete()
        pending = null
    }

    /**
     * Registers the drain, then queues the native [stop]. When disposal overtakes the queued stop,
     * the executor skips it and the holder's destroy step must call [complete] instead.
     */
    fun stopNative(executor: MpvSerialExecutor, stop: () -> Unit) {
        begin()
        val queued = executor.submit {
            try {
                stop()
            } finally {
                complete()
            }
        }
        if (!queued) complete()
    }
}

/**
 * Shared across holder reuse. A view may disappear while its native attach is queued, and
 * dispose skips queued operations. Keep retired leases until detach or final quiescence.
 */
internal class MpvNativeSurfaceState {
    @Volatile
    var attached: Boolean = false

    @Volatile
    private var current: Lease? = null
    private var disposed: Boolean = false
    private val pending = mutableSetOf<Lease>()

    class Lease(private val onReleased: (Lease) -> Unit) {
        private val released = java.util.concurrent.CountDownLatch(1)

        fun signalRelease() {
            released.countDown()
            onReleased(this)
        }

        fun awaitRelease(timeoutMs: Long = MpvSerialExecutor.DEFAULT_SURFACE_DETACH_TIMEOUT_MS): Boolean =
            try {
                released.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
    }

    @Synchronized
    fun acquire(onReleased: (Lease) -> Unit): Lease =
        current ?: Lease(onReleased).also { pending.add(it); current = it }

    /** Acquires the active lease unless disposal has already finished, returning `(lease, isNew)`. */
    @Synchronized
    fun acquireIfActive(onReleased: (Lease) -> Unit): Pair<Lease, Boolean>? {
        if (disposed) return null
        val existing = current
        if (existing != null) return existing to false
        val created = Lease(onReleased)
        pending.add(created)
        current = created
        return created to true
    }

    /** Releases a freshly acquired lease whose native attach submission was rejected. */
    fun abortAcquire(lease: Lease) {
        val removed = synchronized(this) {
            if (current === lease) current = null
            pending.remove(lease)
        }
        if (removed) lease.signalRelease()
    }

    @Synchronized
    fun retire(): Lease? = current.also { current = null }

    // Only the native executor reads and changes the attachment flag in production.
    fun attachOrResize(
        lease: Lease,
        isValid: () -> Boolean,
        attach: () -> Unit,
        resize: () -> Unit,
        restoreOutput: () -> Unit,
    ) {
        if (current !== lease || !isValid()) return
        val firstAttach = !attached
        if (firstAttach) {
            attach()
            attached = true
        }
        if (current !== lease) return
        resize()
        if (firstAttach && current === lease) restoreOutput()
    }

    fun finishDetach(lease: Lease?) {
        if (lease != null && synchronized(this) { pending.remove(lease) }) lease.signalRelease()
    }

    fun finishDisposal() {
        val remaining = synchronized(this) {
            disposed = true
            current = null
            pending.toList().also { pending.clear() }
        }
        remaining.forEach { it.signalRelease() }
    }
}

/**
 * Limits audio passthrough fallback to one stage per output attempt. mpv logs several error lines
 * for a single failed open. Callers serialize [nextStage] with their own stage field.
 */
internal class MpvAudioFallbackGate {
    private var attempt = 0
    private var queuedReloads = 0
    private var fallbacks = 0

    /** Attempt a log line belongs to; capture it when the line arrives, before switching threads. */
    @Synchronized
    fun currentAttempt(): Int = attempt

    /** Returns the stage to reload with, or `null` when this failure must not advance the stage. */
    @Synchronized
    fun nextStage(
        failedAttempt: Int,
        current: AudioPassthroughStage,
        bluetoothAudioActive: Boolean,
    ): AudioPassthroughStage? {
        if (failedAttempt != attempt || queuedReloads > 0 || fallbacks >= MAX_FALLBACKS) return null
        val next = when {
            !bluetoothAudioActive -> current.nextFallback()
            current == AudioPassthroughStage.LPCM_7_1_FALLBACK -> null
            else -> AudioPassthroughStage.LPCM_7_1_FALLBACK
        }
        if (next == null) return null
        fallbacks++
        queuedReloads++
        return next
    }

    /** A settings change queued its own reload and restarts the fallback sequence. */
    @Synchronized
    fun onRoutingReloadQueued() {
        fallbacks = 0
        queuedReloads++
    }

    /** Call on the native executor immediately before `ao-reload`. */
    @Synchronized
    fun onReloadStarting() {
        attempt++
        queuedReloads--
    }

    private companion object {
        const val MAX_FALLBACKS = 2
    }
}

internal data class MpvCacheLimits(
    val maxBytes: String,
    val maxBackBytes: String,
    val cacheSecs: Int,
) {
    companion object {
        fun fromOptions(options: Map<String, String>): MpvCacheLimits = MpvCacheLimits(
            maxBytes = options.getValue("demuxer-max-bytes"),
            maxBackBytes = options.getValue("demuxer-max-back-bytes"),
            cacheSecs = options.getValue("cache-secs").toInt(),
        )
    }
}

internal interface MpvCacheTarget {
    /** Limits the native handle was opened with. */
    val cacheLimits: MpvCacheLimits
    var cacheShed: Boolean
    fun isDisposedOrDestroying(): Boolean
    fun applyCacheLimits(limits: MpvCacheLimits)
}

/**
 * Sheds libmpv demuxer caches on memory pressure and restores each stream's own limits after
 * [RESTORE_DELAY_MS] or when the host returns to the foreground. Confined to the main thread.
 */
internal class MpvCachePressureController(
    private val postDelayed: (Runnable, Long) -> Unit,
    private val removeCallbacks: (Runnable) -> Unit,
    private val targets: () -> List<MpvCacheTarget>,
) {
    private val restoreRunnable = Runnable { restore() }

    fun shed(critical: Boolean) {
        val active = targets().filterNot { it.isDisposedOrDestroying() }
        if (active.isEmpty()) return
        val limits = if (critical) CRITICAL_LIMITS else LOW_LIMITS
        for (target in active) {
            target.cacheShed = true
            target.applyCacheLimits(limits)
        }
        removeCallbacks(restoreRunnable)
        postDelayed(restoreRunnable, RESTORE_DELAY_MS)
    }

    fun restore() {
        removeCallbacks(restoreRunnable)
        for (target in targets()) {
            if (!target.cacheShed || target.isDisposedOrDestroying()) continue
            target.cacheShed = false
            target.applyCacheLimits(target.cacheLimits)
        }
    }

    fun cancel() = removeCallbacks(restoreRunnable)

    companion object {
        const val RESTORE_DELAY_MS = 60_000L
        val LOW_LIMITS = MpvCacheLimits(maxBytes = "8MiB", maxBackBytes = "4MiB", cacheSecs = 5)
        val CRITICAL_LIMITS = MpvCacheLimits(maxBytes = "4MiB", maxBackBytes = "2MiB", cacheSecs = 3)
    }
}
