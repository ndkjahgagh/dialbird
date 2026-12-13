package com.dialbird.app.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioStallRecoveryTest {
    @Test
    fun delayedStallCannotRestartANewChannelOrSpendItsRecovery() {
        val recovery = AudioStallRecovery()
        val track = Any()
        assertFalse(recovery.tryClaim(track, 8L, track, 9L))
        assertTrue(recovery.tryClaim(track, 9L, track, 9L))
    }

    @Test
    fun replacedOrReleasedTrackIsIgnoredEvenWithinTheSameGeneration() {
        data class Track(val session: Int)
        val oldTrack = Track(1)
        val activeTrack = Track(1)
        val recovery = AudioStallRecovery()
        assertFalse(recovery.tryClaim(oldTrack, 7L, null, 7L))
        assertFalse(recovery.tryClaim(oldTrack, 7L, activeTrack, 7L))
        assertTrue(recovery.tryClaim(activeTrack, 7L, activeTrack, 7L))
    }

    @Test
    fun firstRecoveryIsAllowedButNeitherFlushNorAutomaticReplayRenewsTheBudget() {
        val recovery = AudioStallRecovery()
        val first = Any()
        val replacement = Any()
        assertTrue(recovery.tryClaim(first, 1L, first, 1L))
        assertFalse(recovery.tryClaim(first, 1L, first, 1L))
        assertFalse(recovery.tryClaim(replacement, 1L, replacement, 1L))
        assertFalse(recovery.tryClaim(replacement, 2L, replacement, 2L))

        // An explicit retry or a new channel creates a fresh budget.
        assertTrue(AudioStallRecovery().tryClaim(replacement, 3L, replacement, 3L))
    }
}
