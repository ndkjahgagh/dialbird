package com.dialbird.app.windows.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake the Win32 packet boundary. These tests never create a DXGI factory or change a display. */
class WindowsHdrColorModeTest {
    private class Display {
        var modernResult = 0
        var flags = 0
        var mode = 0
        var white = 2_500
        var dxgi: Int? = null
        var setResult = 0
        val reads = mutableListOf<Int>()
        val writes = mutableListOf<Pair<Int, Int>>()
        val device = WindowsHdrDeviceInfo(
            adapterLow = 41,
            adapterHigh = -2,
            targetId = 19,
            read = { packet ->
                val type = packet.getInt(0)
                reads += type
                assertEquals(41, packet.getInt(8))
                assertEquals(-2, packet.getInt(12))
                assertEquals(19, packet.getInt(16))
                when (type) {
                    15, 9 -> {
                        assertEquals(if (type == 15) 36 else 32, packet.getInt(4))
                        packet.setInt(20, flags)
                        packet.setInt(24, 1)
                        packet.setInt(28, 10)
                        if (type == 15) {
                            packet.setInt(32, mode)
                            modernResult
                        } else 0
                    }
                    11 -> {
                        assertEquals(24, packet.getInt(4))
                        packet.setInt(20, white)
                        0
                    }
                    else -> error("Unexpected query $type")
                }
            },
            write = { packet ->
                assertEquals(24, packet.getInt(4))
                assertEquals(41, packet.getInt(8))
                assertEquals(-2, packet.getInt(12))
                assertEquals(19, packet.getInt(16))
                writes += packet.getInt(0) to packet.getInt(20)
                setResult
            },
            dxgiColorSpace = { dxgi },
        )

        fun query() = requireNotNull(device.query())
    }

    @Test
    fun wideColorSdrDoesNotClaimHdrAndOnlyHdrSpecificRequestsAreSent() {
        val d = Display()
        d.mode = 1
        d.flags = 0xC3 // active advanced color and WCG, without HDR support
        val wcgOnly = d.query()
        assertFalse(wcgOnly.currentlyEnabled)
        assertTrue(wcgOnly.wideColorActive)
        assertFalse(wcgOnly.canAutoEnableHdr)
        assertFalse(d.device.setHdr(wcgOnly, true))
        assertTrue(d.device.setHdr(wcgOnly, false))
        assertTrue(d.writes.isEmpty())
        d.flags = d.flags or 0x10
        val capable = d.query()
        assertTrue(capable.canAutoEnableHdr)
        assertTrue(d.device.setHdr(capable, true))
        assertEquals(listOf(16 to 1), d.writes)
        assertEquals(200f, requireNotNull(capable.sdrWhiteNits), 0.001f)
    }

    @Test
    fun activeHdrAndUserPreferenceAreIndependentAndAnExistingPreferenceIsNeverAcquired() {
        val d = Display()
        d.flags = 0x31
        val pending = d.query()
        assertFalse(pending.currentlyEnabled)
        assertFalse(pending.canAutoEnableHdr)
        assertFalse(d.device.setHdr(pending, true))
        d.mode = 2
        d.flags = 0x33
        val hdr = d.query()
        assertTrue(hdr.currentlyEnabled)
        assertFalse(hdr.canAutoEnableHdr)
        assertEquals(10, hdr.bitsPerColorChannel)
        assertTrue(d.device.setHdr(hdr, false))
        assertEquals(listOf(16 to 0), d.writes)
        d.mode = 1
        d.flags = 0xD3
        assertTrue(d.device.setHdr(d.query(), false))
        assertEquals(1, d.writes.size)
    }

    @Test
    fun policyUnknownModesAndTransientErrorsNeverFallThroughToLegacy() {
        val d = Display()
        d.flags = 0x19
        assertFalse(d.query().canAutoEnableHdr)
        d.mode = 4
        assertNull(d.device.query())
        d.modernResult = 5
        assertNull(d.device.query())
        assertFalse(9 in d.reads)
        assertTrue(d.writes.isEmpty())
    }

    @Test
    fun failedHdrSpecificSetterDoesNotRetryWithBroadAdvancedColorSetter() {
        val d = Display()
        d.flags = 0x11
        d.setResult = 87
        assertFalse(d.device.setHdr(d.query(), true))
        assertEquals(listOf(16 to 1), d.writes)
    }

    @Test
    fun unsupportedInfo2PreservesLegacyHdrWithoutTurningOffWideGamutSdr() {
        val d = Display()
        d.modernResult = 87
        d.flags = 1
        d.white = 0
        val sdr = d.query()
        assertNull(sdr.sdrWhiteNits)
        assertTrue(d.device.setHdr(sdr, true))
        d.flags = 3
        d.dxgi = 12
        assertTrue(d.query().currentlyEnabled)
        assertTrue(d.device.setHdr(d.query(), false))
        d.dxgi = 0
        val acm = d.query()
        assertFalse(acm.currentlyEnabled)
        assertFalse(acm.canAutoEnableHdr)
        assertTrue(d.device.setHdr(acm, false))
        d.dxgi = null
        assertTrue(d.query().currentlyEnabled)
        d.flags = 7
        assertFalse(d.query().currentlyEnabled)
        assertEquals(listOf(10 to 1, 10 to 0), d.writes)
    }

    @Test
    fun asynchronousRestoreWaitsForUserPreferenceAndActiveModeToClear() {
        val d = Display()
        d.flags = 0x33
        d.mode = 2
        val confirmed = listOf(
            d.query(),
            null,
            d.apply { mode = 1 }.query(),
            d.apply { flags = 0xD3 }.query(),
        ).iterator()
        val sleeps = mutableListOf<Long>()
        assertTrue(WindowsDisplayHdrController.awaitSdr(wait = { sleeps += it }) {
            confirmed.next()?.hdrStillRequestedOrActive
        })
        assertEquals(listOf(25L, 50L, 100L), sleeps)
    }
}
