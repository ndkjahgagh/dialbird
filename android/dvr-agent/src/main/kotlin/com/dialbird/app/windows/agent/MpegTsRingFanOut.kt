package com.dialbird.app.windows.agent

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Bounded MPEG-TS ring buffer fan-out allowing live playback, DVR recording, Multi-View, and
 * Apple Companion clients to share one upstream stream without a slow reader stalling DVR.
 *
 * - Writes are framed in 188-byte MPEG-TS packet multiples when possible (arbitrary byte arrays
 *   accepted and appended preserving insertion order).
 * - New subscribers receive up to [primeBytes] of recent ring history for instant GOP start.
 * - Slow subscribers use a leaky-bucket drop-oldest queue ([maxSubscriberQueueBytes]).
 * - Upstream leases are idempotent on `(streamKey, owner, slotId)`.
 */
class MpegTsRingFanOut(
    private val streamKey: String,
    private val ringCapacityBytes: Int = DEFAULT_RING_CAPACITY_BYTES,
    private val maxSubscriberQueueBytes: Int = DEFAULT_SUBSCRIBER_QUEUE_BYTES,
    private val primeBytes: Int = DEFAULT_PRIME_BYTES,
) {
    init {
        require(streamKey.isNotBlank()) { "streamKey must not be blank" }
        require(ringCapacityBytes >= TS_PACKET_BYTES) { "ringCapacityBytes must hold at least one 188-byte TS packet" }
        require(maxSubscriberQueueBytes >= TS_PACKET_BYTES) { "maxSubscriberQueueBytes must hold at least one 188-byte TS packet" }
    }

    data class LeaseKey(
        val streamKey: String,
        val owner: String,
        val slotId: String,
    )

    class Subscriber internal constructor(
        private val fanOut: MpegTsRingFanOut,
        val id: String,
        private val maxQueueBytes: Int,
        initialChunks: List<ByteArray>,
    ) {
        private val lock = ReentrantLock()
        private val notEmpty = lock.newCondition()
        private val queue = ArrayDeque<ByteArray>()
        private var queuedBytes = 0
        private val closed = AtomicBoolean(false)
        val droppedBytes = AtomicLong(0L)

        init {
            lock.withLock {
                for (chunk in initialChunks) {
                    if (chunk.isNotEmpty()) enqueueLocked(chunk)
                }
            }
        }

        private fun enqueueLocked(chunk: ByteArray) {
            if (closed.get()) return
            while (queuedBytes + chunk.size > maxQueueBytes && queue.isNotEmpty()) {
                val evicted = queue.removeFirst()
                queuedBytes -= evicted.size
                droppedBytes.addAndGet(evicted.size.toLong())
            }
            if (chunk.size > maxQueueBytes) {
                // Keep trailing TS-aligned slice if a single chunk exceeds queue budget.
                val alignedKeep = (maxQueueBytes / TS_PACKET_BYTES) * TS_PACKET_BYTES
                val keep = if (alignedKeep > 0) alignedKeep else maxQueueBytes
                val dropped = chunk.size - keep
                val slice = chunk.copyOfRange(dropped, chunk.size)
                droppedBytes.addAndGet(dropped.toLong())
                queue.addLast(slice)
                queuedBytes += slice.size
            } else {
                queue.addLast(chunk)
                queuedBytes += chunk.size
            }
            notEmpty.signalAll()
        }

        internal fun offer(chunk: ByteArray) {
            if (closed.get() || chunk.isEmpty()) return
            lock.withLock { enqueueLocked(chunk) }
        }

        internal fun signalEnd() {
            closed.set(true)
            lock.withLock { notEmpty.signalAll() }
        }

        fun isClosedAndDrained(): Boolean = lock.withLock { closed.get() && queue.isEmpty() }

        /** Returns null on timeout or after the producer closes and the queue drains. */
        fun pollNext(timeoutMs: Long = 0L): ByteArray? = lock.withLock {
            if (queue.isEmpty() && !closed.get() && timeoutMs > 0L) {
                var remainingNs = timeoutMs * 1_000_000L
                while (queue.isEmpty() && !closed.get() && remainingNs > 0L) {
                    remainingNs = notEmpty.awaitNanos(remainingNs)
                }
            }
            val next = queue.pollFirst() ?: return null
            queuedBytes -= next.size
            next
        }

        fun close() {
            if (closed.compareAndSet(false, true)) {
                lock.withLock {
                    queue.clear()
                    queuedBytes = 0
                    notEmpty.signalAll()
                }
                // Never acquire the ring lock while holding the queue lock.
                fanOut.ringLock.withLock { fanOut.subscribers.remove(this) }
            }
        }
    }

    private val ringLock = ReentrantLock()
    private val ring = ByteArray(ringCapacityBytes)
    private var ringWritePos = 0
    private var ringSize = 0
    private var closed = false
    private val subscribers = mutableSetOf<Subscriber>()
    private val leases = mutableSetOf<LeaseKey>()
    private var subscriberSeq = 0L

    fun acquireLease(owner: String, slotId: String): LeaseKey {
        val key = LeaseKey(streamKey = streamKey, owner = owner.trim(), slotId = slotId.trim())
        ringLock.withLock { if (!closed) leases.add(key) }
        return key
    }

    fun releaseLease(key: LeaseKey): Boolean = ringLock.withLock { leases.remove(key) }

    fun activeLeaseCount(): Int = ringLock.withLock { leases.size }

    fun subscriberCount(): Int = ringLock.withLock { subscribers.size }

    fun write(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        if (length <= 0) return
        ringLock.withLock {
            if (closed) return
            require(offset >= 0 && offset <= data.size - length) { "Invalid TS chunk range" }
            if (length >= ringCapacityBytes) {
                val start = offset + length - ringCapacityBytes
                System.arraycopy(data, start, ring, 0, ringCapacityBytes)
                ringWritePos = 0
                ringSize = ringCapacityBytes
            } else {
                val first = minOf(length, ringCapacityBytes - ringWritePos)
                System.arraycopy(data, offset, ring, ringWritePos, first)
                val rem = length - first
                if (rem > 0) {
                    System.arraycopy(data, offset + first, ring, 0, rem)
                }
                ringWritePos = (ringWritePos + length) % ringCapacityBytes
                ringSize = minOf(ringCapacityBytes, ringSize + length)
            }
            // Snapshot and registration share this lock with dispatch. A joining reader
            // gets each packet from the history or the live queue exactly once. offer
            // only appends to a bounded queue and never waits for downstream I/O.
            if (subscribers.isNotEmpty()) {
                val chunk = data.copyOfRange(offset, offset + length)
                for (sub in subscribers) sub.offer(chunk)
            }
        }
    }

    fun subscribe(includePrime: Boolean = true): Subscriber = ringLock.withLock {
        val primed = if (includePrime && primeBytes > 0) {
            snapshotTailLocked(primeBytes)
        } else {
            emptyList()
        }
        val id = "sub-${++subscriberSeq}"
        val sub = Subscriber(
            fanOut = this,
            id = id,
            maxQueueBytes = maxSubscriberQueueBytes,
            initialChunks = primed,
        )
        if (closed) sub.signalEnd() else subscribers.add(sub)
        sub
    }

    fun close() = ringLock.withLock {
        if (closed) return@withLock
        closed = true
        leases.clear()
        subscribers.forEach { it.signalEnd() }
        subscribers.clear()
    }

    private fun snapshotTailLocked(requestedBytes: Int): List<ByteArray> {
        if (ringSize == 0) return emptyList()
        val rawWant = minOf(ringSize, requestedBytes)
        val aligned = (rawWant / TS_PACKET_BYTES) * TS_PACKET_BYTES
        val take = if (aligned > 0 && rawWant >= TS_PACKET_BYTES) aligned else rawWant
        val out = ByteArray(take)
        val startPos = (ringWritePos - take + ringCapacityBytes) % ringCapacityBytes
        val first = minOf(take, ringCapacityBytes - startPos)
        System.arraycopy(ring, startPos, out, 0, first)
        val rem = take - first
        if (rem > 0) {
            System.arraycopy(ring, 0, out, first, rem)
        }
        return listOf(out)
    }

    companion object {
        const val TS_PACKET_BYTES = 188
        const val DEFAULT_RING_CAPACITY_BYTES = 4 * 1024 * 1024
        const val DEFAULT_SUBSCRIBER_QUEUE_BYTES = 2 * 1024 * 1024
        const val DEFAULT_PRIME_BYTES = 512 * 1024
    }
}
