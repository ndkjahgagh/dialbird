package com.dialbird.app.vm.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostConnectivityGateTest {
    @Test
    fun reportsARestoreOnlyWhenTheDeviceComesBackOnline() {
        val gate = HostConnectivityGate()
        assertTrue(gate.isOnline, "online until told otherwise")
        assertFalse(gate.update(true), "the first online report is not a restore")
        assertFalse(gate.update(false))
        assertFalse(gate.isOnline)
        assertFalse(gate.update(false))
        assertTrue(gate.update(true))
        assertTrue(gate.isOnline)
        assertFalse(gate.update(true))
    }

    @Test
    fun badGatewayIsNotBlamedOnTheProviderWhileOffline() {
        val gate = HostConnectivityGate()
        assertEquals(502, gate.providerHttpStatus(502))
        gate.update(false)
        assertNull(gate.providerHttpStatus(502))
        assertNull(gate.providerHttpStatus(null))
        assertEquals(403, gate.providerHttpStatus(403))
        gate.update(true)
        assertEquals(502, gate.providerHttpStatus(502))
    }
}
