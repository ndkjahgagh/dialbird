package com.dialbird.app.windows.desktop

import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/** Serializes disk writes from desktop controls and coalesces repeated changes to the same key. */
internal class DesktopPreferenceWriter : AutoCloseable {
    private data class PendingWrite(
        val future: ScheduledFuture<*>,
        val action: () -> Unit,
        val claimed: AtomicBoolean = AtomicBoolean(false),
    )

    private val executor = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "dialbird-desktop-preferences").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
        setKeepAliveTime(30, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    private val pending = LinkedHashMap<String, PendingWrite>()
    private var closed = false

    @Synchronized
    fun queue(key: String, delayMs: Long = 0, write: () -> Unit) {
        if (closed || executor.isShutdown) return
        pending.remove(key)?.let { previous ->
            previous.claimed.set(true)
            previous.future.cancel(false)
        }
        val claimed = AtomicBoolean(false)
        lateinit var entry: PendingWrite
        val future = executor.schedule({
            val shouldRun = synchronized(this@DesktopPreferenceWriter) {
                if (pending[key] === entry) {
                    pending.remove(key)
                }
                claimed.compareAndSet(false, true)
            }
            if (shouldRun) {
                executeWriteSafely(write)
            }
        }, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        entry = PendingWrite(future, write, claimed)
        pending[key] = entry
    }

    /**
     * Called off the event thread during shutdown. Cancels any pending debounce timers and flushes
     * queued writes immediately in order instead of waiting for their scheduled delays to elapse.
     */
    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            val toFlush = pending.values.mapNotNull { entry ->
                // Only flush entries whose scheduled timer has not already started; any in-flight
                // task still claims its AtomicBoolean and runs before awaitTermination returns.
                if (entry.future.cancel(false) && entry.claimed.compareAndSet(false, true)) {
                    entry.action
                } else {
                    null
                }
            }
            pending.clear()
            for (action in toFlush) {
                executor.execute { executeWriteSafely(action) }
            }
            executor.shutdown()
        }
        try {
            executor.awaitTermination(10, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun executeWriteSafely(write: () -> Unit) {
        try {
            write()
        } catch (e: Exception) {
            Logger.getLogger(javaClass.name).log(Level.WARNING, "Desktop preference write failed", e)
        }
    }
}
