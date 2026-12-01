package com.dialbird.app.player

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Decisions behind the Media3 MediaSessionService that keeps handheld live audio alive in background. */
class BackgroundPlaybackPolicyTest {

    private val eligible = BackgroundPlaybackPolicy.Inputs(
        isTvDevice = false,
        backgroundAudioEnabled = true,
        castActive = false,
        parentalUnlocked = false,
        singlePlayerOpen = true,
        isLiveStream = true,
        isPaused = false,
        hasError = false,
        contentAllowedWhileLocked = true,
        hasLocalPlayer = true,
        hasMediaSession = true,
        playWhenReady = true,
        playbackEnded = false,
    )

    @Test
    fun eligibleHandheldLivePlaybackContinues() {
        assertTrue(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible))
    }

    @Test
    fun tvNeverRunsBackgroundAudio() {
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(isTvDevice = true)))
    }

    @Test
    fun featureIsOptIn() {
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(backgroundAudioEnabled = false)))
    }

    @Test
    fun castingHasNoLocalSessionToKeepAlive() {
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(castActive = true)))
    }

    @Test
    fun parentalRestrictionsBlockBackgroundAudio() {
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(parentalUnlocked = true)))
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(contentAllowedWhileLocked = false)))
    }

    @Test
    fun onlyActiveLivePlaybackContinues() {
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(singlePlayerOpen = false)))
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(isLiveStream = false)))
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(isPaused = true)))
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(hasError = true)))
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(playWhenReady = false)))
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(playbackEnded = true)))
    }

    @Test
    fun requiresLocalPlayerWithAdoptableSession() {
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(hasLocalPlayer = false)))
        assertFalse(BackgroundPlaybackPolicy.shouldContinueInBackground(eligible.copy(hasMediaSession = false)))
    }

    @Test
    fun serviceStartGuards() {
        assertEquals(
            BackgroundPlaybackPolicy.StartDecision.START,
            BackgroundPlaybackPolicy.startDecision(startRequested = true, isTelevision = false, hasSession = true),
        )
        assertEquals(
            BackgroundPlaybackPolicy.StartDecision.REFUSE_NOT_REQUESTED,
            BackgroundPlaybackPolicy.startDecision(startRequested = false, isTelevision = false, hasSession = true),
        )
        assertEquals(
            BackgroundPlaybackPolicy.StartDecision.REFUSE_TELEVISION,
            BackgroundPlaybackPolicy.startDecision(startRequested = true, isTelevision = true, hasSession = true),
        )
        assertEquals(
            BackgroundPlaybackPolicy.StartDecision.REFUSE_NO_SESSION,
            BackgroundPlaybackPolicy.startDecision(startRequested = true, isTelevision = false, hasSession = false),
        )
    }

    @Test
    fun televisionHeuristicMatchesActivity() {
        assertTrue(BackgroundPlaybackPolicy.isTelevisionLike(true, false, false, true, false))
        assertTrue(BackgroundPlaybackPolicy.isTelevisionLike(false, true, false, true, false))
        assertTrue(BackgroundPlaybackPolicy.isTelevisionLike(false, false, true, true, false))
        assertTrue(BackgroundPlaybackPolicy.isTelevisionLike(false, false, false, false, true))
        assertFalse(BackgroundPlaybackPolicy.isTelevisionLike(false, false, false, true, true))
        assertFalse(BackgroundPlaybackPolicy.isTelevisionLike(false, false, false, true, false))
    }

    @Test
    fun sessionExposedOnlyWhileServiceActive() {
        assertTrue(BackgroundPlaybackPolicy.shouldExposeSession(serviceActive = true, hasSession = true))
        assertFalse(BackgroundPlaybackPolicy.shouldExposeSession(serviceActive = false, hasSession = true))
        assertFalse(BackgroundPlaybackPolicy.shouldExposeSession(serviceActive = true, hasSession = false))
    }

    @Test
    fun serviceStopsWhenPlaybackStops() {
        assertNull(BackgroundPlaybackPolicy.serviceStopDelayMs(true, Player.STATE_READY, false))
        assertNull(BackgroundPlaybackPolicy.serviceStopDelayMs(true, Player.STATE_BUFFERING, false))
        assertEquals(
            BackgroundPlaybackPolicy.IDLE_STOP_GRACE_MS,
            BackgroundPlaybackPolicy.serviceStopDelayMs(true, Player.STATE_IDLE, false),
        )
        assertEquals(
            BackgroundPlaybackPolicy.IDLE_STOP_GRACE_MS,
            BackgroundPlaybackPolicy.serviceStopDelayMs(true, Player.STATE_ENDED, false),
        )
        assertEquals(
            BackgroundPlaybackPolicy.ERROR_STOP_GRACE_MS,
            BackgroundPlaybackPolicy.serviceStopDelayMs(true, Player.STATE_IDLE, true),
        )
        assertEquals(
            BackgroundPlaybackPolicy.MISSING_SESSION_STOP_GRACE_MS,
            BackgroundPlaybackPolicy.serviceStopDelayMs(false, Player.STATE_READY, false),
        )
    }

    @Test
    fun missingSessionGraceCoversSlotRebuildButIsShort() {
        assertTrue(BackgroundPlaybackPolicy.MISSING_SESSION_STOP_GRACE_MS in 1_000L..30_000L)
        assertTrue(BackgroundPlaybackPolicy.ERROR_STOP_GRACE_MS > BackgroundPlaybackPolicy.IDLE_STOP_GRACE_MS)
    }

    @Test
    fun liveSessionHidesPlaylistNavigation() {
        val blocked = BackgroundPlaybackPolicy.SESSION_BLOCKED_PLAYER_COMMANDS.toSet()
        assertTrue(Player.COMMAND_SEEK_TO_NEXT in blocked)
        assertTrue(Player.COMMAND_SEEK_TO_PREVIOUS in blocked)
        assertFalse(Player.COMMAND_PLAY_PAUSE in blocked)
        assertFalse(Player.COMMAND_STOP in blocked)
    }
}
