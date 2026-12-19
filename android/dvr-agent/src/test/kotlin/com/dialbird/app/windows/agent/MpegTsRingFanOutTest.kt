package com.dialbird.app.windows.agent

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MpegTsRingFanOutTest {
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
