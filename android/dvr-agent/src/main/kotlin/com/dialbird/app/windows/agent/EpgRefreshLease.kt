package com.dialbird.app.windows.agent

import kotlinx.coroutines.delay
import java.io.Closeable
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Cross-process lease (`<dataDir>/locks/epg-refresh.lock`) serialising guide/catalog syncs between the desktop GUI
 * and the DVR agent daemon, which share one Room database and guide caches.
 *
 * [DaemonEpgRefresher] checks that the GUI is closed and then refreshes for minutes; without a lease a GUI started in
 * between would run its launch sync concurrently with the daemon's (time-of-check/time-of-use). The daemon now holds
 * this lease for the whole refresh and skips the pass when it cannot take it; the GUI takes it for its lifetime and,
 * while a daemon refresh is in flight, queues its own syncs until the daemon releases it (`DesktopGuiSyncLease`).
 *
 * The OS releases the lock when a process dies, so a crash can never leave a stale lease.
 */
object EpgRefreshLease {
    const val LOCK_DIR_NAME = "locks"
    const val LOCK_FILE_NAME = "epg-refresh.lock"

    /**
     * Lock files held by this JVM. A second channel on a file this JVM already locks must never be opened and then
     * closed: on POSIX, closing any descriptor of a file drops every lock the process holds on it.
     */
    private val heldInProcess = ConcurrentHashMap.newKeySet<String>()

    fun lockFile(rootDir: File): File = File(File(rootDir, LOCK_DIR_NAME), LOCK_FILE_NAME)

    /** Outcome of one non-blocking attempt to take the lease. */
    sealed interface Attempt {
        /** The lease is now held by the caller, which must close [lease]. */
        class Acquired(val lease: Closeable) : Attempt

        /** Another process (or holder in this JVM) has the lease: a guide refresh is in flight. */
        data object Busy : Attempt

        /**
         * The lease could not be evaluated at all (locks directory not creatable, byte-range locks unsupported on an
         * NFS/SMB-redirected profile, ...). Nobody can hold it either, so this is not a refresh in flight.
         */
        class Unavailable(val error: Throwable) : Attempt
    }

    /** Takes the lease without waiting; null while another process (or holder in this JVM) has it, or on I/O errors. */
    fun tryAcquire(rootDir: File): Closeable? = (tryAcquireDetailed(rootDir) as? Attempt.Acquired)?.lease

    /** As [tryAcquire], but tells a busy lease ([Attempt.Busy]) apart from a lock that cannot work ([Attempt.Unavailable]). */
    fun tryAcquireDetailed(rootDir: File): Attempt {
        val file = lockFile(rootDir)
        val key = try {
            file.canonicalPath
        } catch (t: Throwable) {
            return Attempt.Unavailable(t)
        }
        if (!heldInProcess.add(key)) return Attempt.Busy
        var channel: FileChannel? = null
        try {
            file.parentFile?.mkdirs()
            channel = FileChannel.open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val lock: FileLock? = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (lock == null) {
                runCatching { channel.close() }
                heldInProcess.remove(key)
                return Attempt.Busy
            }
            return Attempt.Acquired(Lease(channel, lock, key))
        } catch (t: Throwable) {
            runCatching { channel?.close() }
            heldInProcess.remove(key)
            return Attempt.Unavailable(t)
        }
    }

    /** Polls [tryAcquire] until it succeeds or [timeoutMs] elapses (null). Cancellable between polls. */
    suspend fun acquire(rootDir: File, timeoutMs: Long, pollMs: Long = DEFAULT_POLL_MS): Closeable? {
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (true) {
            tryAcquire(rootDir)?.let { return it }
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) return null
            delay(pollMs.coerceIn(1L, remainingMs))
        }
    }

    /** True while some process holds the lease (diagnostics/tests; never use it as a check-then-act guard). */
    fun isHeld(rootDir: File): Boolean = tryAcquire(rootDir)?.let { it.close(); false } ?: true

    const val DEFAULT_POLL_MS = 500L

    private class Lease(
        private val channel: FileChannel,
        private val lock: FileLock,
        private val key: String,
    ) : Closeable {
        @Volatile
        private var closed = false

        override fun close() {
            synchronized(this) {
                if (closed) return
                closed = true
            }
            try {
                runCatching { lock.release() }
                runCatching { channel.close() }
            } finally {
                heldInProcess.remove(key)
            }
        }
    }
}
