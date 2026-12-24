package com.dialbird.app.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClubhouseTextFieldEchoQueueTest {
    @Test
    fun asyncMultiCharBurstConsumesEchoesInFifoOrder() {
        val queue = PendingEchoQueue()
        queue.recordEmit("a")
        queue.recordEmit("ab")
        queue.recordEmit("abc")

        assertTrue(queue.consumeEcho("a"))
        assertEquals(2, queue.size)
        assertTrue(queue.consumeEcho("ab"))
        assertEquals(1, queue.size)
        assertTrue(queue.consumeEcho("abc"))
        assertEquals(0, queue.size)
        assertFalse(queue.consumeEcho("a"))
    }

    @Test
    fun coalescedEchoDiscardsSkippedEntriesAndExternalUpdateMisses() {
        val queue = PendingEchoQueue()
        queue.recordEmit("a")
        queue.recordEmit("ab")
        queue.recordEmit("abc")

        assertTrue(queue.consumeEcho("ab"))
        assertEquals(1, queue.size)
        assertFalse(queue.consumeEcho("a"))
        assertFalse(queue.consumeEcho("external"))
    }

    @Test
    fun queueIsBoundedAndClearDropsAllPendingEchoes() {
        val queue = PendingEchoQueue(maxSize = 64)
        for (i in 1..80) {
            queue.recordEmit("v$i")
        }
        assertEquals(64, queue.size)
        assertFalse(queue.consumeEcho("v1"))
        assertFalse(queue.consumeEcho("v16"))
        assertTrue(queue.consumeEcho("v17"))

        queue.clear()
        assertEquals(0, queue.size)
        assertFalse(queue.consumeEcho("v80"))
    }
}
