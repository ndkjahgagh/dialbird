package com.dialbird.app

import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.StreamConsumerKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave0CoreModelContractsTest {

    @Test
    fun castSessionAllowsCastSeekingRequiresConnectedNonLiveActiveSeekableMedia() {
        assertFalse(CastSessionUiState().allowsCastSeeking)
        assertFalse(
            CastSessionUiState(
                connectionState = CastConnectionState.CONNECTING,
                hasActiveMedia = true,
                isLive = false,
                canSeek = true,
            ).allowsCastSeeking,
        )
        assertFalse(
            CastSessionUiState(
                connectionState = CastConnectionState.CONNECTED,
                hasActiveMedia = false,
                isLive = false,
                canSeek = true,
            ).allowsCastSeeking,
        )
        assertFalse(
            CastSessionUiState(
                connectionState = CastConnectionState.CONNECTED,
                hasActiveMedia = true,
                isLive = true,
                canSeek = true,
            ).allowsCastSeeking,
        )
        assertFalse(
            CastSessionUiState(
                connectionState = CastConnectionState.CONNECTED,
                hasActiveMedia = true,
                isLive = false,
                canSeek = false,
            ).allowsCastSeeking,
        )
        assertTrue(
            CastSessionUiState(
                connectionState = CastConnectionState.CONNECTED,
                hasActiveMedia = true,
                isLive = false,
                canSeek = true,
            ).allowsCastSeeking,
        )
    }

    @Test
    fun enabledAppModulesSupportsSignedOutLocalMediaOnlySelection() {
        val localOnly = EnabledAppModules(
            iptvLive = false,
            sportsHub = false,
            dvrRecordings = false,
            iptvVod = false,
            plex = false,
            jellyfin = false,
            localMedia = true,
        )
        assertTrue(localOnly.hasAnyPrimaryModule)
        assertTrue(localOnly.isLocalMediaOnly)
        assertFalse(localOnly.hasAnyVod)
        assertFalse(localOnly.isPlexOnly)
        assertEquals(localOnly, localOnly.ensureValidSelection())

        val noneSelected = EnabledAppModules(iptvLive = false, localMedia = false)
        assertFalse(noneSelected.hasAnyPrimaryModule)
        assertTrue(noneSelected.ensureValidSelection().iptvLive)

        val plexAndLocal = EnabledAppModules(iptvLive = false, plex = true, localMedia = true)
        assertFalse(plexAndLocal.isPlexOnly)
        assertFalse(plexAndLocal.isLocalMediaOnly)
        assertTrue(plexAndLocal.hasAnyPrimaryModule)

        assertTrue(NavSection.LOCAL_LIBRARY in NavSection.entries)
        assertEquals("req-42", DispatcharrServerRecording(id = 1L, channelId = 7, clientRequestId = "req-42").clientRequestId)
    }

    @Test
    fun streamCapacityEnforcesConsumerPriorityAndExposesActiveLeaseSnapshots() {
        var nowMs = 1_000L
        val capacity = StreamCapacity(clockMs = { nowMs })
        val oneConn = ProviderQuota("acct-1", limit = 1)

        var viewerPaused = false
        var downloadPaused = false

        // Live viewer holds the only connection; background download MUST NOT displace it.
        assertTrue(capacity.watch("viewer-1", oneConn, StreamConsumerKind.LIVE_VIEWER, { true }) { viewerPaused = true })
        nowMs = 2_000L
        assertFalse(capacity.watch("dl-1", oneConn, StreamConsumerKind.BACKGROUND_DOWNLOAD) { downloadPaused = true })
        assertFalse(viewerPaused)
        assertFalse(downloadPaused)
        assertTrue(capacity.owns("viewer-1"))
        assertFalse(capacity.owns("dl-1"))

        val viewerSnap = capacity.activeLeases().single()
        assertEquals("acct-1", viewerSnap.account)
        assertEquals("viewer-1", viewerSnap.ownerId)
        assertEquals(StreamConsumerKind.LIVE_VIEWER, viewerSnap.consumerKind)
        assertTrue(viewerSnap.isAudible)
        assertEquals(1_000L, viewerSnap.acquiredAtMs)
        assertTrue(viewerSnap.generation > 0L)

        // Release viewer; background download acquires the single connection.
        capacity.release("viewer-1")
        assertTrue(capacity.activeLeases().isEmpty())

        nowMs = 3_000L
        assertTrue(capacity.watch("dl-1", oneConn, StreamConsumerKind.BACKGROUND_DOWNLOAD) { downloadPaused = true })
        assertFalse(capacity.willInterruptViewing(oneConn))
        assertEquals(StreamConsumerKind.BACKGROUND_DOWNLOAD, capacity.activeLeases().single().consumerKind)
        assertFalse(capacity.activeLeases().single().isAudible)

        // A live viewer preempts a background download on a 1-connection plan cleanly.
        nowMs = 4_000L
        assertTrue(capacity.watch("viewer-2", oneConn, StreamConsumerKind.LIVE_VIEWER, { true }) { viewerPaused = true })
        assertTrue(downloadPaused)
        assertFalse(capacity.owns("dl-1"))
        assertTrue(capacity.owns("viewer-2"))
        assertTrue(capacity.activeLeases().single().generation > viewerSnap.generation)

        // Another live viewer CANNOT preempt an existing live viewer.
        assertFalse(capacity.watch("viewer-3", oneConn) {})
        assertTrue(capacity.owns("viewer-2"))
        assertFalse(viewerPaused)

        // A DVR recording CAN preempt the live viewer; once recording, neither download nor viewer can preempt it.
        nowMs = 5_000L
        assertTrue(capacity.willInterruptViewing(oneConn))
        assertTrue(capacity.record("rec-1", oneConn))
        assertTrue(viewerPaused)
        assertFalse(capacity.owns("viewer-2"))
        assertEquals(StreamConsumerKind.DVR_RECORDING, capacity.activeLeases().single().consumerKind)
        assertFalse(capacity.watch("dl-2", oneConn, StreamConsumerKind.BACKGROUND_DOWNLOAD) {})
        assertFalse(capacity.watch("viewer-4", oneConn) {})

        capacity.release("rec-1")
        assertTrue(capacity.activeLeases().isEmpty())
    }

    @Test
    fun dvrRecordingPreemptsBackgroundDownloadBeforeMutedOrAudibleLiveViewer() {
        val capacity = StreamCapacity(clockMs = { 10_000L })
        val twoConn = ProviderQuota("acct-2", limit = 2)

        var audiblePaused = false
        var downloadPaused = false
        assertTrue(capacity.watch("viewer-audible", twoConn, StreamConsumerKind.LIVE_VIEWER, { true }) { audiblePaused = true })
        assertTrue(capacity.watch("dl-bg", twoConn, StreamConsumerKind.BACKGROUND_DOWNLOAD) { downloadPaused = true })

        // Recording needs 1 slot: must preempt BACKGROUND_DOWNLOAD first, keeping audible viewer alive.
        assertFalse(capacity.willInterruptViewing(twoConn))
        assertTrue(capacity.record("rec-1", twoConn))
        assertTrue(downloadPaused)
        assertFalse(audiblePaused)
        assertTrue(capacity.owns("viewer-audible"))
        assertTrue(capacity.owns("rec-1"))
        assertFalse(capacity.owns("dl-bg"))
    }
}
