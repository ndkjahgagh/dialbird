package com.dialbird.app.player

import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Per-holder single-thread native lifecycle executor for `MPVLib`.
 *
 * All native `MPVLib` command/property/observer/surface/destroy operations for a given slot
 * holder are serialized onto a single dedicated thread. During teardown, [dispose] atomically
 * transitions the holder state (`ACTIVE -> DESTROYING -> DESTROYED`) so no new or pending
 * normal operations execute after disposal starts, quiesces observers and surfaces cleanly,
 * drains the queue, and only then invokes native `destroy()`.
 */
internal class MpvSerialExecutor(
    slotId: Int,
    prepGen: Long,
    executorOverride: ExecutorService? = null,
) {
    private val state = AtomicInteger(STATE_ACTIVE)
    private val executorThreadId = AtomicLong(-1L)
    private val quiesceLatch = CountDownLatch(1)
    private val destroyLatch = CountDownLatch(1)

    private val executor: ExecutorService = executorOverride ?: Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dialbird-mpv-$slotId-$prepGen").apply {
            isDaemon = true
        }
    }

    val isDisposedOrDestroying: Boolean
        get() = state.get() != STATE_ACTIVE

    val isDestroyed: Boolean
        get() = state.get() == STATE_DESTROYED

    fun isOnExecutorThread(): Boolean {
        val tid = executorThreadId.get()
        return tid != -1L && Thread.currentThread().id == tid
    }

    /**
     * Submits a non-blocking native operation onto the holder's single-thread executor.
     * Returns `false` immediately if the holder is already destroying or destroyed.
     */
    fun submit(block: () -> Unit): Boolean {
        if (state.get() != STATE_ACTIVE) return false
        return try {
            executor.execute {
                recordExecutorThread()
                if (state.get() != STATE_ACTIVE) return@execute
                runCatching { block() }
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    /**
     * Suspends until [block] executes on the single-thread executor, or returns `null` if
     * the holder is destroying/destroyed or the coroutine is cancelled.
     *
     * If [block] produces a non-null result after cancellation or disposal (or cancellation occurs
     * before resumption), [onDropped] is invoked on the executor thread so native resources never leak.
     */
    suspend fun <T> executeSuspend(
        onDropped: ((T) -> Unit)? = null,
        block: () -> T,
    ): T? {
        if (state.get() != STATE_ACTIVE) return null
        return suspendCancellableCoroutine { cont ->
            val future = try {
                executor.submit {
                    recordExecutorThread()
                    if (state.get() != STATE_ACTIVE || !cont.isActive) {
                        if (cont.isActive) cont.resume(null)
                        return@submit
                    }
                    val result = runCatching { block() }.getOrNull()
                    if (result == null) {
                        if (cont.isActive) cont.resume(null)
                        return@submit
                    }
                    if (state.get() != STATE_ACTIVE || !cont.isActive) {
                        if (cont.isActive) cont.resume(null)
                        onDropped?.let { drop -> runCatching { drop(result) } }
                        return@submit
                    }
                    cont.resume(result) { _, value, _ ->
                        onDropped?.let { drop ->
                            if (isOnExecutorThread()) {
                                runCatching { drop(value) }
                            } else {
                                val dispatched = runCatching {
                                    executor.execute {
                                        recordExecutorThread()
                                        runCatching { drop(value) }
                                    }
                                }.isSuccess
                                if (!dispatched) {
                                    Thread { runCatching { drop(value) } }.apply {
                                        name = "dialbird-mpv-drop"
                                        isDaemon = true
                                    }.start()
                                }
                            }
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                if (cont.isActive) cont.resume(null)
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation {
                future.cancel(false)
            }
        }
    }

    /**
     * Executes a fast bounded property read on the holder's single-thread executor.
     * Returns `null` if the holder is destroying/destroyed or the read times out.
     */
    fun <T> querySync(timeoutMs: Long = DEFAULT_QUERY_TIMEOUT_MS, block: () -> T): T? {
        if (state.get() != STATE_ACTIVE) return null
        if (isOnExecutorThread()) {
            return if (state.get() == STATE_ACTIVE) runCatching { block() }.getOrNull() else null
        }
        val future = try {
            executor.submit(
                Callable<T?> {
                    recordExecutorThread()
                    if (state.get() != STATE_ACTIVE) null else runCatching { block() }.getOrNull()
                },
            )
        } catch (_: RejectedExecutionException) {
            return null
        }
        return try {
            future.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(false)
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            future.cancel(false)
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Submits a native operation (such as `detachSurface` from `surfaceDestroyed`) and waits
     * up to a bounded [timeoutMs] for it to finish cleanly before Android reclaims the surface.
     */
    fun submitAndAwaitQuietly(timeoutMs: Long = DEFAULT_SURFACE_DETACH_TIMEOUT_MS, block: () -> Unit): Boolean {
        if (state.get() != STATE_ACTIVE) return false
        if (isOnExecutorThread()) {
            if (state.get() != STATE_ACTIVE) return false
            runCatching { block() }
            return true
        }
        val future = try {
            executor.submit(
                Callable<Boolean> {
                    recordExecutorThread()
                    if (state.get() != STATE_ACTIVE) {
                        false
                    } else {
                        runCatching { block() }
                        true
                    }
                },
            )
        } catch (_: RejectedExecutionException) {
            return false
        }
        val boundedTimeoutMs = timeoutMs.coerceIn(1L, MAX_SURFACE_DETACH_TIMEOUT_MS)
        return try {
            future.get(boundedTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Atomically transitions the holder to `DESTROYING`, lets any in-flight native call complete
     * while skipping queued non-teardown ops, runs [quiesce] (observers/stop/surface detach),
     * sets `DESTROYED`, runs [destroy], and shuts down the executor.
     */
    fun dispose(quiesce: () -> Unit, destroy: () -> Unit): Boolean {
        if (!state.compareAndSet(STATE_ACTIVE, STATE_DESTROYING)) {
            return false
        }
        val teardownTask = Runnable {
            recordExecutorThread()
            try {
                runCatching { quiesce() }
            } finally {
                quiesceLatch.countDown()
                state.set(STATE_DESTROYED)
                try {
                    runCatching { destroy() }
                } finally {
                    destroyLatch.countDown()
                }
            }
        }
        if (isOnExecutorThread()) {
            teardownTask.run()
            executor.shutdown()
            return true
        }
        try {
            executor.execute(teardownTask)
        } catch (_: RejectedExecutionException) {
            try {
                runCatching { quiesce() }
            } finally {
                quiesceLatch.countDown()
                state.set(STATE_DESTROYED)
                try {
                    runCatching { destroy() }
                } finally {
                    destroyLatch.countDown()
                }
            }
        } finally {
            executor.shutdown()
        }
        return true
    }

    fun awaitQuiesce(timeoutMs: Long = 500L): Boolean =
        runCatching { quiesceLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)

    fun awaitDestroy(timeoutMs: Long = 2_000L): Boolean =
        runCatching { destroyLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)

    private fun recordExecutorThread() {
        executorThreadId.compareAndSet(-1L, Thread.currentThread().id)
    }

    companion object {
        private const val STATE_ACTIVE = 0
        private const val STATE_DESTROYING = 1
        private const val STATE_DESTROYED = 2
        const val DEFAULT_QUERY_TIMEOUT_MS = 100L
        const val DEFAULT_SURFACE_DETACH_TIMEOUT_MS = 250L
        const val MAX_SURFACE_DETACH_TIMEOUT_MS = 500L
    }
}
