package com.dialbird.app.player

import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZapDecoderRetentionTest {
    private val liveZap = ZapDecoderConditions(
        isNewChannel = true,
        wasLive = true,
        isLive = true,
        playing = true,
        renderedFrame = true,
    )

    @Test
    fun onlyAHealthySingleViewLiveZapKeepsDecoders() {
        val retention = ZapDecoderRetention { }
        assertTrue(retention.canRetain(liveZap))
        val refused = mapOf(
            "retry of the same channel" to liveZap.copy(isNewChannel = false),
            "from on-demand" to liveZap.copy(wasLive = false),
            "to on-demand" to liveZap.copy(isLive = false),
            "multi-view" to liveZap.copy(isMultiView = true),
            "tunneling" to liveZap.copy(tunneling = true),
            "background audio" to liveZap.copy(backgroundAudioOnly = true),
            "HDR" to liveZap.copy(hdr = true),
            "DRM" to liveZap.copy(drm = true),
            "failed playback" to liveZap.copy(playbackFailed = true),
            "decoder trouble" to liveZap.copy(decoderTrouble = true),
            "memory pressure" to liveZap.copy(memoryPressure = true),
            "stopped player" to liveZap.copy(playing = false),
            "no frame yet" to liveZap.copy(renderedFrame = false),
        )
        refused.forEach { (reason, conditions) -> assertFalse(reason, retention.canRetain(conditions)) }
    }

    @Test
    fun foregroundModeSpansTheZapAndEndsExactlyOnce() {
        val modes = mutableListOf<Boolean>()
        lateinit var retention: ZapDecoderRetention
        var releasingDuringEnd = false
        retention = ZapDecoderRetention { on ->
            modes += on
            if (!on) releasingDuringEnd = retention.releasing
        }
        retention.end()
        assertEquals("An ordinary stop must not wait for the playback thread", emptyList<Boolean>(), modes)
        retention.begin(renderedFrame = true)
        retention.begin(renderedFrame = false)
        assertEquals(listOf(true), modes)
        assertTrue(retention.active)
        retention.end()
        retention.end()
        assertEquals(listOf(true, false), modes)
        assertTrue(releasingDuringEnd)
        assertFalse(retention.active)
        assertFalse(retention.releasing)
    }

    @Test
    fun aTuneRefusedForCapacityReleasesKeptDecodersBeforeAnyoneIsTold() {
        val modes = mutableListOf<Boolean>()
        val retention = ZapDecoderRetention { modes += it }
        val capacity = StreamCapacity()
        val quota = ProviderQuota("full", 1)
        val viewer = Any()
        assertTrue(capacity.record(Any(), quota))
        retention.begin(renderedFrame = true)
        assertFalse(capacity.watch(viewer, quota) {})
        var reported = false
        retention.abandonTune(viewer, capacity) {
            reported = true
            assertEquals(listOf(true, false), modes)
            assertFalse(retention.active)
        }
        assertTrue(reported)
    }

    @Test
    fun anAbandonedTuneFreesItsLeaseAndDoesNotUndoATuneStartedByTheReport() {
        val retention = ZapDecoderRetention { }
        val capacity = StreamCapacity()
        val quota = ProviderQuota("single", 1)
        val viewer = Any()
        assertTrue(capacity.watch(viewer, quota) {})
        retention.begin(renderedFrame = true)
        retention.abandonTune(viewer, capacity) {
            assertFalse(capacity.owns(viewer))
            assertTrue(capacity.watch(viewer, quota) {})
            retention.begin(renderedFrame = true)
        }
        assertTrue(retention.active)
        assertTrue(capacity.owns(viewer))
    }

    @Test
    fun surfingWithoutAnyFrameEventuallyDemandsAFreshDecoder() {
        val retention = ZapDecoderRetention { }
        retention.begin(renderedFrame = true)
        val surfing = liveZap.copy(playing = false, renderedFrame = false)
        repeat(ZapDecoderRetention.MAX_ZAPS_WITHOUT_FRAME) {
            assertTrue("zap $it", retention.canRetain(surfing))
            retention.begin(renderedFrame = false)
        }
        assertFalse(retention.canRetain(surfing))
        assertFalse(retention.canRetain(surfing.copy(playbackFailed = true)))
        // A frame proves the decoder works and restores the allowance.
        assertTrue(retention.canRetain(liveZap))
        retention.begin(renderedFrame = true)
        assertTrue(retention.canRetain(surfing))
    }

    @Test
    fun aKeptDecoderIsReplacedWhenItsFixedSettingsDoNotSuitTheNextStream() {
        fun fresh(low: Boolean, wantsLow: Boolean, rate: Boolean, wantsRate: Boolean, zap: Boolean = true, sameSize: Boolean = true) =
            ZapDecoderRetention.needsFreshConfiguration(low, wantsLow, rate, wantsRate, zap, sameSize)
        assertFalse(fresh(low = false, wantsLow = false, rate = false, wantsRate = false))
        assertFalse(fresh(low = true, wantsLow = true, rate = true, wantsRate = true))
        assertTrue(fresh(low = false, wantsLow = true, rate = false, wantsRate = false))
        assertTrue(fresh(low = true, wantsLow = false, rate = false, wantsRate = false))
        assertTrue(fresh(low = false, wantsLow = false, rate = false, wantsRate = true))
        assertFalse(fresh(low = false, wantsLow = false, rate = true, wantsRate = false))
        assertTrue(fresh(low = false, wantsLow = false, rate = false, wantsRate = false, sameSize = false))
        // Within one channel an adaptive stream may still change size without a new decoder.
        assertFalse(fresh(low = false, wantsLow = false, rate = false, wantsRate = false, zap = false, sameSize = false))
    }
}
