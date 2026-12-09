package com.dialbird.app.windows.desktop

import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger

/** Serializes disk writes from desktop controls and coalesces repeated changes to the same key. */
internal class DesktopPreferenceWriter : AutoCloseable {
    private val executor = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "dialbird-desktop-preferences").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val pending = mutableMapOf<String, ScheduledFuture<*>>()

    @Synchronized
    fun queue(key: String, delayMs: Long = 0, write: () -> Unit) {
        if (executor.isShutdown) return
        pending.remove(key)?.cancel(false)
        lateinit var scheduled: ScheduledFuture<*>
        scheduled = executor.schedule({
            try {
                write()
            } catch (e: Exception) {
                Logger.getLogger(javaClass.name).log(Level.WARNING, "Desktop preference write failed", e)
            } finally {
                synchronized(this@DesktopPreferenceWriter) {
                    if (pending[key] === scheduled) {
                        pending.remove(key)
                    }
                }
            }
        }, delayMs, TimeUnit.MILLISECONDS)
        pending[key] = scheduled
    }

    /** Called off the event thread during shutdown. Already scheduled writes finish in order. */
    override fun close() {
        synchronized(this) {
            executor.shutdown()
            pending.clear()
        }
        try {
            executor.awaitTermination(10, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
