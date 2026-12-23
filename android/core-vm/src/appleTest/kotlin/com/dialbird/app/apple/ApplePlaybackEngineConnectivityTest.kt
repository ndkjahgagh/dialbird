package com.dialbird.app.apple

import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.vm.core.HostConnectivityGate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ApplePlaybackEngineConnectivityTest {
    private class Engine : ApplePlaybackEngineBase() {
        override fun acquireSlot(slotId: Int): PlayerSlotHandle = error("No slot is opened here")
        override fun releaseSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = true
        override fun recommendedMaxMultiViewSlots(): Int = 1
    }

    @Test
    fun frozenPictureEndsOnlyStreamsThatCanBeReopened() {
        for ((url, reported) in mapOf("https://media.example.com/film.mkv" to 1, "file:///downloads/film.mkv" to 0)) {
            val engine = Engine()
            var errors = 0
            engine.addListener(object : PlaybackEngineListener {
                override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                    errors++
                }
            })
            engine.beginOrUpdateSlotOpening(0, SlotPlaybackConfig(channelId = "film", isLive = false), url)
            engine.reportVideoStall(0)
            assertEquals(reported, errors)
        }
    }

    @Test
    fun localProxyFailureIsReportedAsANetworkErrorWhileOffline() {
        val engine = Engine()
        val gate = HostConnectivityGate()
        val events = mutableListOf<SlotErrorEvent>()
        engine.addListener(object : PlaybackEngineListener {
            override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                events += event
            }
        })
        fun fail(status: Int): SlotErrorEvent {
            engine.emitSlotError(
                slotId = 0,
                errorCode = PlaybackErrorCode.UNAVAILABLE,
                localizedMessage = null,
                httpStatusCode = status,
                transportErrorMessage = null,
            )
            return events.last()
        }

        assertEquals(502, fail(502).httpStatusCode)
        engine.setConnectivityGate(gate)
        assertEquals(502, fail(502).httpStatusCode)
        gate.update(false)
        assertNull(fail(502).httpStatusCode)
        assertEquals(404, fail(404).httpStatusCode)
        gate.update(true)
        assertEquals(502, fail(502).httpStatusCode)
    }
}
