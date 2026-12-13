package com.dialbird.app.vm

import com.dialbird.app.player.api.SlotErrorEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProviderReliabilityTest {
    private var now = 0L
    private val tracker = ProviderReliability { now }
    private val metrics get() = tracker.snapshots.value.getValue("test")

    @Test
    fun reconnectsAndRepeatedFramesDoNotInflateStarts() {
        tracker.begin(0, 10, "one", "test")
        now = 120
        tracker.begin(0, 10, "one", "test")
        now = 400
        repeat(3) { tracker.observe(0, 10, "one", "test", StreamOutcome.PICTURE) }
        assertEquals(400L, metrics.medianStartMs)
        assertEquals(1, metrics.pictures)
        tracker.observe(0, 10, "one", "test", StreamOutcome.STALLED)
        tracker.observe(0, 10, "one", "test", StreamOutcome.PICTURE)
        assertEquals(StreamOutcome.STALLED, metrics.samples.single().outcome)
        assertEquals(400L, metrics.medianStartMs)
    }

    @Test
    fun simultaneousTilesHaveIndependentAttemptsEvenWithIdenticalTimestamps() {
        for (slot in 0..3) tracker.observe(slot, 1, "tile-$slot", "test", StreamOutcome.PICTURE)
        for (slot in 1..2) tracker.observe(slot, 1, "tile-$slot", "test", StreamOutcome.INTERRUPTED)
        assertEquals(4, metrics.samples.size)
        assertEquals(50, metrics.reliability)
        assertEquals(1, tracker.penalty("test"))
        assertNull(metrics.medianStartMs)
    }

    @Test
    fun accountProbeCannotBiasRankingAndOldFailuresAgeOut() {
        tracker.check("test", ProviderCheck(ProviderCheckStatus.ACTIVE, 5))
        assertNull(metrics.reliability)
        repeat(2) { tracker.observe(0, it.toLong(), "one", "test", StreamOutcome.REFUSED) }
        assertEquals(0, tracker.penalty("test"))
        tracker.observe(0, 2, "one", "test", StreamOutcome.UNAVAILABLE)
        assertEquals(2, tracker.penalty("test"))
        repeat(40) { tracker.observe(0, it + 3L, "one", "test", StreamOutcome.PICTURE) }
        assertEquals(ProviderReliability.WINDOW, metrics.samples.size)
        assertEquals(100, metrics.reliability)
        assertEquals(0, tracker.penalty("test"))
        tracker.retainSources(setOf("other"))
        assertTrue(tracker.snapshots.value.isEmpty())
    }

    @Test
    fun onlyRemoteFailuresAffectStreamReliability() {
        val denied = SlotErrorEvent(httpStatusCode = 403)
        assertEquals(StreamOutcome.REFUSED, ProviderReliability.classify(denied))
        assertEquals(StreamOutcome.BUSY, ProviderReliability.classify(SlotErrorEvent(httpStatusCode = 429)))
        assertEquals(StreamOutcome.UNAVAILABLE, ProviderReliability.classify(SlotErrorEvent(httpStatusCode = 503)))
        assertNull(ProviderReliability.classify(denied.copy(isBlockedByNetworkPolicy = true)))
        assertNull(ProviderReliability.classify(denied.copy(isCodecResourceExhausted = true)))
        assertNull(ProviderReliability.classify(denied.copy(isDecoderFailure = true)))
        assertNull(ProviderReliability.classify(SlotErrorEvent()))
    }

    @Test
    fun samplesKeepOnlyMeasuredDataAndAllowlistedEngineNames() {
        tracker.observe(0, 1, "one", "test", StreamOutcome.PICTURE, "Media3", 1024)
        tracker.observe(0, 1, "one", "test", StreamOutcome.STALLED, "Media3", 4096)
        val recorded = metrics.samples.single()
        assertEquals("Media3", recorded.backend)
        assertEquals(4096L, recorded.bytesRead)
        tracker.observe(1, 2, "two", "test", StreamOutcome.PICTURE, "unknown backend text", -1)
        assertNull(metrics.samples.last().backend)
        assertNull(metrics.samples.last().bytesRead)
    }

    @Test
    fun historyRequiresTheCurrentUnlockedOwnerAndWritesOncePerSelection() {
        val gate = LiveHistoryGate()
        val locked = ProfileController.LOCKED_PROFILE_ID
        assertFalse(gate.confirm(1, "channel", locked, locked))
        assertFalse(gate.confirm(1, "channel", "parent", "child"))
        assertFalse(gate.confirm(1, "channel", null, "parent"))
        assertTrue(gate.confirm(1, "channel", "parent", "parent"))
        assertFalse(gate.confirm(1, "channel", "parent", "parent"))
        assertTrue(gate.confirm(2, "channel", "parent", "parent"))
    }
}
