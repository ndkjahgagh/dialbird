package com.dialbird.app.data.smb

import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.platformElapsedRealtimeMs
import com.dialbird.app.recording.SmbRecordingStorage
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sequential 1 MiB read-ahead buffer with seek-aware window reuse so high-bitrate (100+ Mbps)
 * 4K Blu-ray remuxes over LAN SMB2/SMB3 avoid per-read round-trip stalls, while respecting
 * bounded Range-request fetch caps so small probes never trigger full-buffer read amplification.
 */
class SmbReadAheadBuffer(
    val capacityBytes: Int = DEFAULT_READ_AHEAD_BYTES,
) {
    init {
        require(capacityBytes > 0) { "capacityBytes must be positive" }
    }

    private val buffer = ByteArray(capacityBytes)

    var bufferStartOffset: Long = -1L
        private set

    var bufferValidLength: Int = 0
        private set

    fun reset() {
        bufferStartOffset = -1L
        bufferValidLength = 0
    }

    /** Returns how many contiguous buffered bytes are immediately readable at [fileOffset]. */
    fun availableAt(fileOffset: Long): Int {
        if (bufferValidLength <= 0 || bufferStartOffset < 0L) return 0
        if (fileOffset < bufferStartOffset) return 0
        val delta = fileOffset - bufferStartOffset
        if (delta >= bufferValidLength.toLong()) return 0
        return bufferValidLength - delta.toInt()
    }

    /**
     * Reads up to [length] bytes at [fileOffset] into [dst] starting at [dstOffset].
     * Serves directly from the buffered window on sequential hits or intra-window seeks;
     * on miss, refills up to [capacityBytes] (when [refillToCapacity] is true) or up to
     * `minOf(length, capacityBytes)` (when [refillToCapacity] is false) via [sourceReader].
     * Returns bytes read (`> 0`), `0` if `length == 0`, or `-1` on EOF.
     */
    fun read(
        fileOffset: Long,
        dst: ByteArray,
        dstOffset: Int,
        length: Int,
        refillToCapacity: Boolean = true,
        sourceReader: (offset: Long, target: ByteArray, targetOffset: Int, maxLen: Int) -> Int,
    ): Int = read(
        fileOffset = fileOffset,
        dst = dst,
        dstOffset = dstOffset,
        length = length,
        refillToCapacity = refillToCapacity,
        maxFetchBytes = capacityBytes,
        sourceReader = sourceReader,
    )

    /**
     * Bounded variant of [read] capping each upstream [sourceReader] refill to at most
     * [maxFetchBytes] (clamped to `1..capacityBytes`) so Range requests never over-read past
     * their remaining byte window.
     */
    fun read(
        fileOffset: Long,
        dst: ByteArray,
        dstOffset: Int,
        length: Int,
        refillToCapacity: Boolean,
        maxFetchBytes: Int,
        allowShortFill: Boolean = false,
        sourceReader: (offset: Long, target: ByteArray, targetOffset: Int, maxLen: Int) -> Int,
    ): Int {
        if (length <= 0) return 0
        val cached = availableAt(fileOffset)
        if (cached > 0) {
            val relPos = (fileOffset - bufferStartOffset).toInt()
            val toCopy = minOf(length, cached)
            System.arraycopy(buffer, relPos, dst, dstOffset, toCopy)
            return toCopy
        }

        reset()
        val boundedFetch = maxFetchBytes.coerceIn(1, capacityBytes)
        val targetFill = if (refillToCapacity) boundedFetch else minOf(length, boundedFetch)
        var filled = 0
        var readPos = fileOffset
        while (filled < targetFill) {
            val n = sourceReader(readPos, buffer, filled, targetFill - filled)
            if (n <= 0) break
            filled += n
            readPos += n.toLong()
            if (allowShortFill) break
        }

        if (filled <= 0) {
            reset()
            return -1
        }

        bufferStartOffset = fileOffset
        bufferValidLength = filled
        val toCopy = minOf(length, filled)
        System.arraycopy(buffer, 0, dst, dstOffset, toCopy)
        return toCopy
    }

    companion object {
        const val DEFAULT_READ_AHEAD_BYTES: Int = 1024 * 1024 // 1 MiB
    }
}

/**
 * Lightweight read-only SMB session handle used by [SmbSessionPool], [SmbLoopbackHttpProxy],
 * and platform Media3/libmpv SMB transports so SMB I/O can be pooled, bounded, and unit-tested cleanly.
 */
interface SmbReadSession : Closeable {
    val fileLength: Long
    /** `P57`: Re-queries the remote file length on reused pooled sessions for growing captures. */
    fun refreshFileLength(): Long = fileLength
    fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int
}

fun openDefaultSmbReadSession(config: SmbDvrConfig, relativePath: String): SmbReadSession {
    val handle = SmbRecordingStorage.openReadSession(config, relativePath)
    return object : SmbReadSession {
        override val fileLength: Long
            get() = handle.fileLength

        override fun refreshFileLength(): Long = try {
            handle.file.fileInformation.standardInformation.endOfFile
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("SMB file length refresh failed", e)
        }

        override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int =
            try {
                handle.file.read(dst, offset, dstOffset, length)
            } catch (e: SMBApiException) {
                if (e.status == NtStatus.STATUS_END_OF_FILE) 0 else throw IOException("SMB read error", e)
            }

        override fun close() = handle.close()
    }
}

/**
 * Thread-safe bounded pool of read-only [SmbReadSession] handles keyed by route with idle TTL
 * expiration, error eviction, and immediate in-flight session cancellation on route eviction or close.
 */
class SmbSessionPool(
    private val sessionOpener: (SmbDvrConfig, String) -> SmbReadSession = ::openDefaultSmbReadSession,
    private val idleTtlMs: Long = DEFAULT_IDLE_TTL_MS,
    private val maxIdlePerRoute: Int = DEFAULT_MAX_IDLE_PER_ROUTE,
    private val maxTotalIdle: Int = DEFAULT_MAX_TOTAL_IDLE,
    private val clockMs: () -> Long = ::platformElapsedRealtimeMs,
    private val enableBackgroundReaper: Boolean = true,
    private val closeExecutor: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() },
) : Closeable {

    init {
        require(idleTtlMs >= 0L) { "idleTtlMs must be non-negative" }
        require(maxIdlePerRoute >= 0) { "maxIdlePerRoute must be non-negative" }
        require(maxTotalIdle >= 0) { "maxTotalIdle must be non-negative" }
    }

    private data class IdleEntry(
        val routeKey: String,
        val session: SmbReadSession,
        val returnedAtMs: Long,
        val config: SmbDvrConfig,
        val path: String,
    )

    inner class Lease internal constructor(
        val routeKey: String,
        val session: SmbReadSession,
        val reused: Boolean,
        internal val config: SmbDvrConfig,
        internal val path: String,
    ) : Closeable {
        private val broken = AtomicBoolean(false)
        private val released = AtomicBoolean(false)

        fun markBroken() {
            broken.set(true)
        }

        fun isBroken(): Boolean = broken.get()

        override fun close() {
            if (!released.compareAndSet(false, true)) return
            releaseLease(this)
        }
    }

    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private val idleByRoute = LinkedHashMap<String, ArrayDeque<IdleEntry>>()
    private val inFlightByRoute = HashMap<String, MutableSet<Lease>>()
    // Only outstanding opens require invalidation tickets. Eviction marks active
    // leases broken and removes idle sessions directly.
    private val opening = HashMap<String, MutableSet<Any>>()

    private fun finishOpening(key: String, ticket: Any): Boolean {
        val tickets = opening[key] ?: return false
        val current = tickets.remove(ticket)
        if (tickets.isEmpty()) opening.remove(key)
        return current
    }

    private fun retire(sessions: List<SmbReadSession>) {
        if (sessions.isEmpty()) return
        closeExecutor.execute { sessions.forEach { runCatching { it.close() } } }
    }
    private var totalIdleCount: Int = 0
    @Volatile
    private var reaper: ScheduledExecutorService? = null

    fun acquire(routeKey: String, config: SmbDvrConfig, relativePath: String, valid: () -> Boolean = { true }): Lease {
        if (closed.get()) throw IOException("SMB session pool is closed")
        val expiredToClose = ArrayList<SmbReadSession>()
        val reaperToStop: ScheduledExecutorService?
        var reusedEntry: IdleEntry? = null
        var reusedLease: Lease? = null
        synchronized(lock) {
            if (closed.get()) throw IOException("SMB session pool is closed")
            val now = clockMs()
            if (!valid()) throw IOException("SMB route revoked")
            val deque = idleByRoute[routeKey]
            while (deque != null && deque.isNotEmpty()) {
                val candidate = deque.removeLast()
                totalIdleCount--
                if (idleTtlMs == 0L || (now - candidate.returnedAtMs) >= idleTtlMs ||
                    candidate.config != config || candidate.path != relativePath) {
                    expiredToClose.add(candidate.session)
                } else {
                    reusedEntry = candidate
                    break
                }
            }
            if (deque != null && deque.isEmpty()) {
                idleByRoute.remove(routeKey)
            }
            reusedEntry?.let { entry ->
                val lease = Lease(routeKey, entry.session, reused = true, config = config, path = relativePath)
                inFlightByRoute.getOrPut(routeKey) { HashSet() }.add(lease)
                reusedLease = lease
            }
            reaperToStop = stopReaperIfIdleLocked()
        }
        runCatching { reaperToStop?.shutdown() }
        expiredToClose.forEach { runCatching { it.close() } }
        reusedLease?.let { return it }
        return acquireFresh(routeKey, config, relativePath, valid)
    }

    fun acquireFresh(routeKey: String, config: SmbDvrConfig, relativePath: String, valid: () -> Boolean = { true }): Lease {
        val ticket = Any()
        synchronized(lock) {
            if (closed.get() || !valid()) throw IOException("SMB route closed")
            opening.getOrPut(routeKey) { HashSet() }.add(ticket)
        }
        val opened = try {
            sessionOpener(config, relativePath)
        } catch (failure: Throwable) {
            synchronized(lock) { finishOpening(routeKey, ticket) }
            throw failure
        }
        val lease = synchronized(lock) {
            if (!finishOpening(routeKey, ticket) || closed.get() || !valid()) {
                null
            } else {
                Lease(routeKey, opened, reused = false, config = config, path = relativePath).also {
                    inFlightByRoute.getOrPut(routeKey) { HashSet() }.add(it)
                }
            }
        }
        if (lease == null) {
            runCatching { opened.close() }
            throw IOException("SMB route closed while opening session")
        }
        return lease
    }

    private fun releaseLease(lease: Lease) {
        val toClose = ArrayList<SmbReadSession>()
        var shouldStartReaper = false
        synchronized(lock) {
            val activeSet = inFlightByRoute[lease.routeKey]
            if (activeSet?.remove(lease) != true) return // Already detached by evictRoute/close.
            if (activeSet.isEmpty()) {
                inFlightByRoute.remove(lease.routeKey)
            }
            val canPool = !closed.get() &&
                !lease.isBroken() &&
                idleTtlMs > 0L &&
                maxIdlePerRoute > 0 &&
                maxTotalIdle > 0
            if (!canPool) {
                toClose.add(lease.session)
            } else {
                collectExpiredLocked(clockMs(), toClose)
                val deque = idleByRoute[lease.routeKey]
                while (deque != null && deque.size >= maxIdlePerRoute) {
                    toClose.add(deque.removeFirst().session)
                    totalIdleCount--
                }
                while (totalIdleCount >= maxTotalIdle) {
                    val eldest = evictOldestIdleLocked() ?: break
                    toClose.add(eldest)
                }
                idleByRoute.getOrPut(lease.routeKey) { ArrayDeque() }.addLast(
                    IdleEntry(
                        routeKey = lease.routeKey,
                        session = lease.session,
                        returnedAtMs = clockMs(),
                        config = lease.config,
                        path = lease.path,
                    ),
                )
                totalIdleCount++
                if (enableBackgroundReaper && reaper == null) {
                    shouldStartReaper = true
                }
            }
        }
        toClose.forEach { runCatching { it.close() } }
        if (shouldStartReaper) {
            ensureReaperStarted()
        }
    }

    private fun ensureReaperStarted() {
        if (closed.get() || !enableBackgroundReaper || idleTtlMs <= 0L) return
        synchronized(lock) {
            if (closed.get() || reaper != null) return
            val periodMs = maxOf(idleTtlMs / 2L, MIN_REAPER_INTERVAL_MS)
            val exec = ScheduledThreadPoolExecutor(1) { r ->
                Thread(r, "dialbird-smb-pool-reaper-${reaperCounter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }.apply {
                removeOnCancelPolicy = true
            }
            reaper = exec
            exec.scheduleWithFixedDelay(
                { runCatching { evictExpired() } },
                periodMs,
                periodMs,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun evictOldestIdleLocked(): SmbReadSession? {
        var oldestRoute: String? = null
        var oldestTime = Long.MAX_VALUE
        for ((route, deque) in idleByRoute) {
            val head = deque.firstOrNull() ?: continue
            if (head.returnedAtMs < oldestTime) {
                oldestTime = head.returnedAtMs
                oldestRoute = route
            }
        }
        val targetRoute = oldestRoute ?: return null
        val deque = idleByRoute[targetRoute] ?: return null
        val removed = deque.removeFirst()
        totalIdleCount--
        if (deque.isEmpty()) idleByRoute.remove(targetRoute)
        return removed.session
    }

    private fun collectExpiredLocked(nowMs: Long, out: MutableList<SmbReadSession>) {
        if (idleByRoute.isEmpty()) return
        val iter = idleByRoute.entries.iterator()
        while (iter.hasNext()) {
            val (_, deque) = iter.next()
            while (deque.isNotEmpty()) {
                val head = deque.first()
                if (idleTtlMs == 0L || (nowMs - head.returnedAtMs) >= idleTtlMs) {
                    deque.removeFirst()
                    totalIdleCount--
                    out.add(head.session)
                } else {
                    break
                }
            }
            if (deque.isEmpty()) iter.remove()
        }
    }

    private fun stopReaperIfIdleLocked(): ScheduledExecutorService? {
        if (totalIdleCount > 0) return null
        val activeReaper = reaper ?: return null
        reaper = null
        return activeReaper
    }

    fun evictExpired(): Int {
        val expired = ArrayList<SmbReadSession>()
        val reaperToStop: ScheduledExecutorService?
        synchronized(lock) {
            collectExpiredLocked(clockMs(), expired)
            reaperToStop = stopReaperIfIdleLocked()
        }
        runCatching { reaperToStop?.shutdown() }
        expired.forEach { runCatching { it.close() } }
        return expired.size
    }

    fun evictRoute(routeKey: String) {
        val toClose = ArrayList<SmbReadSession>()
        val reaperToStop: ScheduledExecutorService?
        synchronized(lock) {
            opening.remove(routeKey)
            idleByRoute.remove(routeKey)?.let { deque ->
                while (deque.isNotEmpty()) {
                    toClose.add(deque.removeFirst().session)
                    totalIdleCount--
                }
            }
            inFlightByRoute.remove(routeKey)?.forEach { lease ->
                lease.markBroken()
                toClose.add(lease.session)
            }
            reaperToStop = stopReaperIfIdleLocked()
        }
        runCatching { reaperToStop?.shutdown() }
        retire(toClose)
    }

    fun idleSessionCount(): Int = synchronized(lock) { totalIdleCount }

    fun activeLeaseCount(): Int = synchronized(lock) {
        inFlightByRoute.values.sumOf { it.size }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val toClose = ArrayList<SmbReadSession>()
        val reaperToStop: ScheduledExecutorService?
        synchronized(lock) {
            reaperToStop = reaper
            reaper = null
            for (deque in idleByRoute.values) {
                while (deque.isNotEmpty()) {
                    toClose.add(deque.removeFirst().session)
                }
            }
            idleByRoute.clear()
            totalIdleCount = 0
            for (leases in inFlightByRoute.values) {
                for (lease in leases) {
                    lease.markBroken()
                    toClose.add(lease.session)
                }
            }
            inFlightByRoute.clear()
            opening.clear()
        }
        runCatching { reaperToStop?.shutdownNow() }
        retire(toClose)
    }

    companion object {
        const val DEFAULT_IDLE_TTL_MS: Long = 30_000L
        const val DEFAULT_MAX_IDLE_PER_ROUTE: Int = 2
        const val DEFAULT_MAX_TOTAL_IDLE: Int = 8
        private const val MIN_REAPER_INTERVAL_MS: Long = 1_000L
        private val reaperCounter = AtomicInteger(1)
    }
}
