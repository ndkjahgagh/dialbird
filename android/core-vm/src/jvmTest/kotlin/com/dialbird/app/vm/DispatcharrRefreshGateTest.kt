package com.dialbird.app.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatcharrRefreshGateTest {
    @Test
    fun overlappingMutationsTriggerOneFreshRead() {
        val gate = DispatcharrRefreshGate()
        assertTrue(gate.startOrQueue(silent = true))
        repeat(10) { assertFalse(gate.startOrQueue(silent = true)) }
        assertEquals(true, gate.finish())
        assertNull(gate.finish())
        assertTrue(gate.startOrQueue(silent = true))
    }

    @Test
    fun manualRefreshIsNeverSilencedByBackgroundWork() {
        val gate = DispatcharrRefreshGate()
        assertTrue(gate.startOrQueue(silent = true))
        assertFalse(gate.startOrQueue(silent = false))
        assertFalse(gate.startOrQueue(silent = true))
        assertEquals(false, gate.finish())
        assertFalse(gate.startOrQueue(silent = true))
        assertEquals(true, gate.finish())
        assertNull(gate.finish())
    }
}
