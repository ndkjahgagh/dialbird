package com.dialbird.app.vm

import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatcharrRefreshGateTest {
    @Test
    fun finishAfterDisableCannotReleaseNewRefresh() {
        val gate = DispatcharrRefreshGate()
        val stale = requireNotNull(gate.claim(true))
        assertNull(gate.claim(false))
        gate.reset()
        val current = requireNotNull(gate.claim(true))
        assertNull(gate.finish(stale))
        assertNull(gate.claim(false))
        assertEquals(false, gate.finish(current))
        assertNull(gate.finish(current, enabled = false))
        assertNotNull(gate.claim(true))
    }

    @Test
    fun refreshedPlaybackUsesOnlyItsOwnTerminalStateAndKeepsAuthorization() {
        val current = DispatcharrServerRecording(
            id = 17L, channelId = 8, sourceId = "source", startEpochSec = 1_000L,
            status = DispatcharrRecordingStatus.RECORDING, fileUrl = "https://fixture.invalid/current.ts",
        )
        val session = DispatcharrPlayback(current, Triple(current.fileUrl, emptyMap(), "https://fixture.invalid"),
            "profile", "progress", 0L, false)
        val completed = current.copy(
            status = DispatcharrRecordingStatus.COMPLETED, endEpochSec = 4_600L,
            fileUrl = "https://fixture.invalid/list-only.ts",
        )
        val wrongIdentity = listOf(
            completed.copy(channelId = 9), completed.copy(sourceId = "other"),
            completed.copy(id = 18L), completed.copy(startEpochSec = 10_000L),
        )
        assertEquals(current, session.latestRecording(wrongIdentity))
        val refreshed = session.latestRecording(wrongIdentity + completed)
        assertEquals(DispatcharrRecordingStatus.COMPLETED, refreshed.status)
        assertEquals(current.fileUrl, refreshed.fileUrl)
        assertEquals(4_600L, refreshed.endEpochSec)
        assertTrue(DispatcharrProgress.finished(refreshed.status, true, 9_990L, 10_000L))
        assertFalse(DispatcharrProgress.finished(current.status, true, 9_990L, 10_000L))
    }

    @Test
    fun overlappingMutationsTriggerOneFreshRead() {
        val gate = DispatcharrRefreshGate()
        assertNotNull(gate.claim(silent = true))
        repeat(10) { assertNull(gate.claim(silent = true)) }
        assertEquals(true, gate.finish())
        assertNull(gate.finish())
        assertNotNull(gate.claim(silent = true))
    }

    @Test
    fun manualRefreshIsNeverSilencedByBackgroundWork() {
        val gate = DispatcharrRefreshGate()
        assertNotNull(gate.claim(silent = true))
        assertNull(gate.claim(silent = false))
        assertNull(gate.claim(silent = true))
        assertEquals(false, gate.finish())
        assertNull(gate.claim(silent = true))
        assertEquals(true, gate.finish())
        assertNull(gate.finish())
    }
}
