package com.dialbird.app.windows.agent

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MpegTsRingFanOutTest {
    @Test
    fun concurrentJoinSeesPacketExactlyOnceAcrossPrimeAndLiveBoundary() {
        val writer = Executors.newSingleThreadExecutor()
        val packet = ByteArray(188) { 42 }
        val barrier = CyclicBarrier(2)
        try {
            repeat(500) {
                val fanOut = MpegTsRingFanOut("join", 376, 376, 188)
                val written = writer.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    fanOut.write(packet)
                }
                barrier.await(5, TimeUnit.SECONDS)
                val reader = fanOut.subscribe()
                written.get(5, TimeUnit.SECONDS)
                fanOut.close()
                assertArrayEquals(packet, reader.pollNext())
                assertNull(reader.pollNext())
                assertEquals(0L, reader.droppedBytes.get())
            }
        } finally {
            writer.shutdownNow()
        }
    }

    @Test
    fun reusableInputSlicesAreStableAcrossRingWrapAndClose() {
        val fanOut = MpegTsRingFanOut("offsets", 3 * 188, 5 * 188, 3 * 188)
        val input = ByteArray(8 + 4 * 188) { (it / 7).toByte() }
        val block = input.copyOfRange(8, input.size)
        fanOut.write(input, 8, block.size)
        val first = fanOut.subscribe()
        assertArrayEquals(block.copyOfRange(188, block.size), first.pollNext())
        val second = fanOut.subscribe(includePrime = false)
        assertNull(second.pollNext())
        fanOut.write(input, 8, 2 * 188)
        fanOut.write(input, 8 + 2 * 188, 2 * 188)
        input.fill(0)
        val third = fanOut.subscribe()
        fanOut.close()
        assertArrayEquals(block.copyOfRange(188, block.size), third.pollNext())
        for (reader in listOf(first, second)) {
            assertArrayEquals(block.copyOfRange(0, 376), reader.pollNext())
            assertArrayEquals(block.copyOfRange(376, block.size), reader.pollNext())
            assertNull(reader.pollNext())
        }
        fanOut.acquireLease("late", "slot")
        assertEquals(0, fanOut.activeLeaseCount())
        assertEquals(0, fanOut.subscriberCount())
    }

    @Test
    fun fanOutPrimesNewSubscribersDropsOldestForSlowReadersAndTracksLeases() {
        val fanOut = MpegTsRingFanOut(
            streamKey = "ch1",
            ringCapacityBytes = 188 * 4,
            maxSubscriberQueueBytes = 188 * 2,
            primeBytes = 188 * 2,
        )
        val l1 = fanOut.acquireLease("ownerA", "slot1")
        val l1Dup = fanOut.acquireLease("ownerA", "slot1")
        assertEquals(l1, l1Dup)
        assertEquals(1, fanOut.activeLeaseCount())

        val pkt1 = ByteArray(188) { 1 }
        val pkt2 = ByteArray(188) { 2 }
        val pkt3 = ByteArray(188) { 3 }
        val pkt4 = ByteArray(188) { 4 }

        fanOut.write(pkt1)
        fanOut.write(pkt2)
        val slow = fanOut.subscribe(includePrime = true)
        val primed = slow.pollNext()
        assertArrayEquals(pkt1 + pkt2, primed)

        // Overwrite slow reader's 2-packet queue with 3 new packets -> pkt3 evicted (drop-oldest).
        fanOut.write(pkt3)
        fanOut.write(pkt4)
        fanOut.write(pkt1)
        assertTrue(slow.droppedBytes.get() >= 188L)

        val next1 = slow.pollNext()
        val next2 = slow.pollNext()
        assertArrayEquals(pkt4, next1)
        assertArrayEquals(pkt1, next2)
        assertNull(slow.pollNext())

        fanOut.releaseLease(l1)
        assertEquals(0, fanOut.activeLeaseCount())
        fanOut.close()
        assertEquals(0, fanOut.subscriberCount())
    }
}
