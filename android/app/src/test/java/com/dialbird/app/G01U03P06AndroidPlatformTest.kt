package com.dialbird.app

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.media3.common.C
import androidx.media3.common.Player
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastMediaIdentity
import com.dialbird.app.cast.CastRelativeSeekTracker
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.player.AndroidMpvLifecycleDelegate
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.DialbirdMediaSourceFactory
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.core.AndroidCastBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * Permanent asserting unit tests covering Android confirmed-vs-pending seek & ENDED guards (P06),
 * seekable-range resolution (T04), Cast session/media-bound relative seeking (U03-android), and
 * read-only SAF URI confinement (G01-platform).
 */
class G01U03P06AndroidPlatformTest {

    // -------------------------------------------------------------------------
    // P06 & T04: Android libmpv SeekRangeStateMachine & Media3 seek/range rules
    // -------------------------------------------------------------------------

    @Test
    fun p06_androidMpvSeekStateMachineSeparatesConfirmedClockFromPendingSeekAndGuardsEnded() {
        val sm = AndroidMpvPlaybackEngine.SeekRangeStateMachine(
            pendingTimeoutMs = 10_000L,
            rangePollIntervalMs = 1_000L,
        )
        sm.resetForOpen(newOpenGen = 1L)
        sm.onTimePosSample(currentOpenGen = 1L, timePosSec = 30.0, nowMs = 1_000L)
        assertEquals(30_000L, sm.confirmedPositionMs)
        assertEquals(30_000L, sm.currentPositionMs(currentOpenGen = 1L, nowMs = 1_000L))
        assertNull(sm.pendingSeekPositionMs(currentOpenGen = 1L, nowMs = 1_000L))

        // Optimistic seek updates pending target for responsive scrub UI without mutating confirmedPositionMs.
        val pending = sm.beginSeek(
            currentOpenGen = 1L,
            targetMs = 120_000L,
            status = SlotPlaybackStatus.READY,
            hasMediaItem = true,
            nowMs = 2_000L,
        )
        assertNotNull(pending)
        assertNull(sm.onPlaybackRestart(1L, liveTimePosSec = 1.0))
        assertNull(sm.onPlaybackRestart(1L, liveTimePosSec = null))
        assertFalse(sm.pendingSeek!!.restartObserved)
        sm.markSeekDispatched(currentOpenGen = 1L, seekSeq = pending!!.seekSeq)
        assertEquals(30_000L, sm.confirmedPositionMs)
        assertEquals(120_000L, sm.pendingSeekPositionMs(currentOpenGen = 1L, nowMs = 2_100L))
        assertEquals(120_000L, sm.currentPositionMs(currentOpenGen = 1L, nowMs = 2_100L))

        // Pre-seek stale time-pos samples before PLAYBACK_RESTART are ignored.
        assertNull(sm.onTimePosSample(currentOpenGen = 1L, timePosSec = 31.2, nowMs = 2_200L))
        assertEquals(30_000L, sm.confirmedPositionMs)
        assertEquals(120_000L, sm.pendingSeekPositionMs(currentOpenGen = 1L, nowMs = 2_200L))

        // PLAYBACK_RESTART settles pending seek and returns SeekCompleted with decoder-confirmed position.
        val completed = sm.onPlaybackRestart(currentOpenGen = 1L, liveTimePosSec = 119.5)
        assertNotNull(completed)
        assertEquals(119_500L, completed!!.confirmedPositionMs)
        assertEquals(119_500L, sm.confirmedPositionMs)
        assertNull(sm.pendingSeekPositionMs(currentOpenGen = 1L, nowMs = 2_300L))
        assertEquals(119_500L, sm.currentPositionMs(currentOpenGen = 1L, nowMs = 2_300L))

        // Rapid double seek: restart for superseded seek #1 must not prematurely complete seek #2.
        val seek1 = sm.beginSeek(1L, 200_000L, SlotPlaybackStatus.READY, true, 3_000L)!!
        sm.markSeekDispatched(1L, seek1.seekSeq)
        val seek2 = sm.beginSeek(1L, 300_000L, SlotPlaybackStatus.READY, true, 3_100L)!!
        assertNull(sm.onPlaybackRestart(1L, liveTimePosSec = 200.0))
        assertEquals(300_000L, sm.pendingSeekPositionMs(1L, 3_150L))
        sm.markSeekDispatched(1L, seek2.seekSeq)
        assertNull(sm.onPlaybackRestart(1L, 200.0, observedSeekSeq = seek1.seekSeq))
        assertEquals(seek2, sm.pendingSeek)
        // Restart without immediate liveTimePosSec waits for next time-pos sample.
        assertNull(sm.onPlaybackRestart(1L, liveTimePosSec = null))
        val settled2 = sm.onTimePosSample(1L, timePosSec = 299.8, nowMs = 3_250L)
        assertNotNull(settled2)
        assertEquals(299_800L, settled2!!.confirmedPositionMs)
        assertEquals(299_800L, sm.confirmedPositionMs)

        // ENDED / ERROR / IDLE / unloaded slots MUST reject seekTo without mutating confirmedPositionMs.
        assertNull(sm.beginSeek(1L, 50_000L, SlotPlaybackStatus.ENDED, hasMediaItem = true, nowMs = 4_000L))
        assertNull(sm.beginSeek(1L, 50_000L, SlotPlaybackStatus.ERROR, hasMediaItem = true, nowMs = 4_000L))
        assertNull(sm.beginSeek(1L, 50_000L, SlotPlaybackStatus.IDLE, hasMediaItem = true, nowMs = 4_000L))
        assertNull(sm.beginSeek(1L, 50_000L, SlotPlaybackStatus.READY, hasMediaItem = false, nowMs = 4_000L))
        assertEquals(299_800L, sm.confirmedPositionMs)
        assertNull(sm.pendingSeekPositionMs(1L, 4_000L))

        // Media3 ENDED / IDLE / empty guard
        assertFalse(IptvPlayerPool.isSeekAllowedForMedia3State(Player.STATE_ENDED, mediaItemCount = 1))
        assertFalse(IptvPlayerPool.isSeekAllowedForMedia3State(Player.STATE_IDLE, mediaItemCount = 1))
        assertFalse(IptvPlayerPool.isSeekAllowedForMedia3State(Player.STATE_READY, mediaItemCount = 0))
        assertTrue(IptvPlayerPool.isSeekAllowedForMedia3State(Player.STATE_READY, mediaItemCount = 1))
        assertTrue(IptvPlayerPool.isSeekAllowedForMedia3State(Player.STATE_BUFFERING, mediaItemCount = 1))
    }

    @Test
    fun t04_seekableRangeResolvesForLibMpvCacheStateAndMedia3DynamicProgressiveAndVodWindows() {
        val sm = AndroidMpvPlaybackEngine.SeekRangeStateMachine()
        sm.resetForOpen(1L)
        sm.updateSeekableRangeFromJson(
            cacheStateJson = """{"seekable-ranges":[{"start":12.5,"end":184.0}]}""",
            currentTimeSec = 100.0,
        )
        assertEquals(SeekableRangeMs(12_500L, 184_000L), sm.seekableRangeMs)

        sm.clearPendingAndRange()
        assertNull(sm.seekableRangeMs)

        // Dynamic live HLS/DASH window
        assertEquals(
            SeekableRangeMs(0L, 120_000L),
            IptvPlayerPool.computeMedia3SeekableRangeMs(
                isSeekable = true,
                isLiveStream = true,
                isDynamicWindow = true,
                windowDurationMs = 120_000L,
                playerDurationMs = C.TIME_UNSET,
                currentPositionMs = 90_000L,
                bufferedPositionMs = 115_000L,
                currentLiveOffsetMs = 30_000L,
                configuredBackBufferMs = 60_000L,
            ),
        )
        // Progressive live stream with RAM back-buffer
        assertEquals(
            SeekableRangeMs(40_000L, 115_000L),
            IptvPlayerPool.computeMedia3SeekableRangeMs(
                isSeekable = true,
                isLiveStream = true,
                isDynamicWindow = false,
                windowDurationMs = C.TIME_UNSET,
                playerDurationMs = C.TIME_UNSET,
                currentPositionMs = 100_000L,
                bufferedPositionMs = 115_000L,
                currentLiveOffsetMs = C.TIME_UNSET,
                configuredBackBufferMs = 60_000L,
            ),
        )
        // Non-live VOD
        assertEquals(
            SeekableRangeMs(0L, 5_400_000L),
            IptvPlayerPool.computeMedia3SeekableRangeMs(
                isSeekable = true,
                isLiveStream = false,
                isDynamicWindow = false,
                windowDurationMs = 5_400_000L,
                playerDurationMs = 5_400_000L,
                currentPositionMs = 600_000L,
                bufferedPositionMs = 660_000L,
                currentLiveOffsetMs = C.TIME_UNSET,
                configuredBackBufferMs = 0L,
            ),
        )
        // Unseekable live stream returns null
        assertNull(
            IptvPlayerPool.computeMedia3SeekableRangeMs(
                isSeekable = false,
                isLiveStream = true,
                isDynamicWindow = false,
                windowDurationMs = C.TIME_UNSET,
                playerDurationMs = C.TIME_UNSET,
                currentPositionMs = 10_000L,
                bufferedPositionMs = 15_000L,
                currentLiveOffsetMs = C.TIME_UNSET,
                configuredBackBufferMs = 0L,
            ),
        )
    }

    // -------------------------------------------------------------------------
    // U03-android: Cast session/media-bound relative seek tracker & bridge gate
    // -------------------------------------------------------------------------

    @Test
    fun u03_castRelativeSeekUsesReceiverClockClampsToDurationAndDiscardsOnSessionOrMediaChange() {
        val tracker = CastRelativeSeekTracker(ttlMs = 2_000L)
        val movieA = CastMediaIdentity(
            sessionId = "sess-1",
            mediaItemId = 10,
            contentId = "https://example.invalid/movies/a.mp4",
            loadGeneration = 1L,
        )
        val movieB = movieA.copy(mediaItemId = 11, contentId = "https://example.invalid/movies/b.mp4")
        val nextSession = movieA.copy(sessionId = "sess-2")

        // Receiver is at 35:00 (2_100_000 ms) of a 60:00 (3_600_000 ms) movie; +15s lands at 35:15.
        val first = tracker.computeNextTarget(
            identity = movieA,
            isLive = false,
            allowsSeeking = true,
            receiverPositionMs = 2_100_000L,
            receiverDurationMs = 3_600_000L,
            deltaMs = 15_000L,
            nowMs = 10_000L,
        )
        assertEquals(2_115_000L, first)

        // Rapid second +15s accumulates on the active receiver media identity -> 35:30.
        val second = tracker.computeNextTarget(
            identity = movieA,
            isLive = false,
            allowsSeeking = true,
            receiverPositionMs = 2_100_000L,
            receiverDurationMs = 3_600_000L,
            deltaMs = 15_000L,
            nowMs = 10_300L,
        )
        assertEquals(2_130_000L, second)

        // Clamp upper bound to receiver streamDuration.
        val clampedEnd = tracker.computeNextTarget(
            identity = movieA,
            isLive = false,
            allowsSeeking = true,
            receiverPositionMs = 3_595_000L,
            receiverDurationMs = 3_600_000L,
            deltaMs = 2_000_000L,
            nowMs = 10_400L,
        )
        assertEquals(3_600_000L, clampedEnd)

        // Receiver item change MUST discard pending relative seek immediately.
        tracker.onIdentityChanged(movieB)
        assertNull(tracker.currentPending())

        // Next seek on movieB starts fresh from movieB's receiver clock (not movieA's 3_600_000L).
        val movieBTarget = tracker.computeNextTarget(
            identity = movieB,
            isLive = false,
            allowsSeeking = true,
            receiverPositionMs = 60_000L,
            receiverDurationMs = 1_800_000L,
            deltaMs = 15_000L,
            nowMs = 10_500L,
        )
        assertEquals(75_000L, movieBTarget)

        // Session ID change MUST discard pending relative seek immediately.
        tracker.onIdentityChanged(nextSession)
        assertNull(tracker.currentPending())

        // Session disconnect (null identity) discards pending seek.
        tracker.computeNextTarget(nextSession, false, true, 120_000L, 1_800_000L, 10_000L, 11_000L)
        assertNotNull(tracker.currentPending())
        tracker.onIdentityChanged(null)
        assertNull(tracker.currentPending())

        // Live unseekable streams are ignored.
        assertNull(
            tracker.computeNextTarget(
                identity = movieA,
                isLive = true,
                allowsSeeking = false,
                receiverPositionMs = 60_000L,
                receiverDurationMs = 0L,
                deltaMs = 15_000L,
                nowMs = 12_000L,
            ),
        )

        // Bridge gate checks CastSessionUiState.allowsCastSeeking
        assertTrue(
            AndroidCastBridge.shouldForwardCastSeek(
                CastSessionUiState(
                    isSupported = true,
                    connectionState = CastConnectionState.CONNECTED,
                    hasActiveMedia = true,
                    isLive = false,
                    canSeek = true,
                ),
            ),
        )
        assertFalse(
            AndroidCastBridge.shouldForwardCastSeek(
                CastSessionUiState(
                    isSupported = true,
                    connectionState = CastConnectionState.CONNECTED,
                    hasActiveMedia = true,
                    isLive = true,
                    canSeek = false,
                ),
            ),
        )
        assertFalse(
            AndroidCastBridge.shouldForwardCastSeek(
                CastSessionUiState(
                    isSupported = true,
                    connectionState = CastConnectionState.DISCONNECTED,
                    hasActiveMedia = false,
                    isLive = false,
                    canSeek = false,
                ),
            ),
        )
    }

    // -------------------------------------------------------------------------
    // G01-platform: Read-only SAF picker flags & strict content:// URI confinement
    // -------------------------------------------------------------------------

    @Test
    fun g01_safConfinementEnforcesExactSingleFileMatchTreeContainmentAndReadOnlyFlags() {
        // Read-only Local Media SAF pickers must NEVER request WRITE_URI_PERMISSION.
        assertTrue(
            (DeepLinkAndSearchRouter.LOCAL_MEDIA_TREE_INTENT_FLAGS and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0,
        )
        assertTrue(
            (DeepLinkAndSearchRouter.LOCAL_MEDIA_TREE_INTENT_FLAGS and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0,
        )
        assertEquals(
            0,
            DeepLinkAndSearchRouter.LOCAL_MEDIA_TREE_INTENT_FLAGS and Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        assertTrue(
            (DeepLinkAndSearchRouter.LOCAL_MEDIA_FILE_INTENT_FLAGS and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0,
        )
        assertEquals(
            0,
            DeepLinkAndSearchRouter.LOCAL_MEDIA_FILE_INTENT_FLAGS and Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )

        val singleFileUri = "content://com.android.externalstorage.documents/document/primary%3AMovies%2Fclip1.mkv"
        val siblingFileUri = "content://com.android.externalstorage.documents/document/primary%3AMovies%2Fclip2.mkv"
        val singleFileGrants = listOf(
            MpvStreamSecurity.PersistedUriGrant(uriString = singleFileUri, isReadPermission = true),
        )

        // Exact single-file grant allows ONLY that file and NEVER confers sibling access.
        assertTrue(MpvStreamSecurity.isContentUriCoveredByPersistedGrants(singleFileUri, singleFileGrants))
        assertFalse(MpvStreamSecurity.isContentUriCoveredByPersistedGrants(siblingFileUri, singleFileGrants))
        assertFalse(MpvStreamSecurity.isContentUriCoveredByPersistedGrants(singleFileUri, emptyList()))

        // Write-only (non-read) grant must be rejected.
        assertFalse(
            MpvStreamSecurity.isContentUriCoveredByPersistedGrants(
                singleFileUri,
                listOf(MpvStreamSecurity.PersistedUriGrant(uriString = singleFileUri, isReadPermission = false)),
            ),
        )

        // Tree grant authorizes nested children inside that tree, rejecting traversal & escapes.
        val treeGrantUri = "content://com.android.externalstorage.documents/tree/primary%3AMovies"
        val treeGrants = listOf(
            MpvStreamSecurity.PersistedUriGrant(uriString = treeGrantUri, isReadPermission = true),
        )
        val validTreeChild =
            "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2FAction%2Fclip.mp4"
        val escapedSiblingDir =
            "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3ADocuments%2Fsecret.mp4"
        val escapedPrefixDir =
            "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMoviesPrivate%2Fsecret.mp4"
        val traversalChild =
            "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2F..%2FSecrets%2Fclip.mp4"
        val foreignAuthority =
            "content://com.other.provider/tree/primary%3AMovies/document/primary%3AMovies%2Fclip.mp4"

        assertTrue(MpvStreamSecurity.isContentUriCoveredByPersistedGrants(validTreeChild, treeGrants))
        assertFalse(MpvStreamSecurity.isContentUriCoveredByPersistedGrants(escapedSiblingDir, treeGrants))
        assertFalse(MpvStreamSecurity.isContentUriCoveredByPersistedGrants(escapedPrefixDir, treeGrants))
        assertFalse(MpvStreamSecurity.isContentUriCoveredByPersistedGrants(traversalChild, treeGrants))
        assertFalse(MpvStreamSecurity.isContentUriCoveredByPersistedGrants(foreignAuthority, treeGrants))

        // Confined ContentDataSource guard rejects ungranted foreign content:// URIs.
        val bareCtx = BareAppContext()
        try {
            DialbirdMediaSourceFactory.verifyConfinedContentUriTarget(
                context = bareCtx,
                expectedUriString = singleFileUri,
                requestedUrl = singleFileUri,
            )
            fail("Expected IOException for ungranted content:// URI")
        } catch (_: IOException) {
            // expected
        }
        assertEquals(
            "content://com.dialbird.app.fileprovider/rec.ts",
            DialbirdMediaSourceFactory.verifyConfinedContentUriTarget(
                context = bareCtx,
                expectedUriString = "content://com.dialbird.app.fileprovider/rec.ts",
                requestedUrl = "content://com.dialbird.app.fileprovider/rec.ts",
            ),
        )

        // Android libmpv SAF fdclose:// formatting validation
        assertEquals("fdclose://42", AndroidMpvLifecycleDelegate.formatSafFdCloseUrl(42))
        assertNull(AndroidMpvLifecycleDelegate.formatSafFdCloseUrl(-1))
        assertNull(AndroidMpvLifecycleDelegate.formatSafFdCloseUrl(0))
    }

    private class BareAppContext : Application() {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.dialbird.app"
    }
}
