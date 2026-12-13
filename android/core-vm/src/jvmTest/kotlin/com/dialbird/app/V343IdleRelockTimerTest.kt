package com.dialbird.app

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** D-20 review follow-up: the idle re-lock countdown under virtual time, and what counts as playing video. */
@OptIn(ExperimentalCoroutinesApi::class)
class V343IdleRelockTimerTest {

    private val timeoutMs = 10 * 60_000L

    private class Clock(var lastActivityMs: Long = 0L, var relocks: Int = 0)

    private fun TestScope.startTimer(clock: Clock, playing: Boolean, minutes: Int = 10, unlocked: Boolean = true) =
        launch {
            ParentalIdleRelockPolicy.runTimer(
                minutes = minutes,
                hasUnlockedState = unlocked,
                playbackActive = playing,
                nowMs = { testScheduler.currentTime },
                lastActivityMs = { clock.lastActivityMs },
                relock = { clock.relocks++ },
            )
        }

    @Test
    fun relocksOnceAfterTheTimeoutWithoutInput() = runTest {
        val clock = Clock()
        val job = startTimer(clock, playing = false)
        advanceTimeBy(timeoutMs - 1)
        runCurrent()
        assertEquals(0, clock.relocks)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, clock.relocks)
        assertTrue(job.isCompleted, "the countdown ends after re-locking")
    }

    @Test
    fun inputPushesTheTimeoutBack() = runTest {
        val clock = Clock()
        startTimer(clock, playing = false)
        advanceTimeBy(9 * 60_000L)
        clock.lastActivityMs = testScheduler.currentTime
        advanceTimeBy(9 * 60_000L)
        runCurrent()
        assertEquals(0, clock.relocks, "18 minutes in, but only 9 since the last input")
        advanceTimeBy(61_000L)
        runCurrent()
        assertEquals(1, clock.relocks)
    }

    @Test
    fun playingVideoOffOrNothingUnlockedRunsNoTimer() = runTest {
        val clock = Clock()
        val playing = startTimer(clock, playing = true)
        val off = startTimer(clock, playing = false, minutes = ParentalIdleRelockPolicy.OFF)
        val locked = startTimer(clock, playing = false, unlocked = false)
        runCurrent()
        assertTrue(playing.isCompleted && off.isCompleted && locked.isCompleted)
        advanceTimeBy(10 * timeoutMs)
        assertEquals(0, clock.relocks)
    }

    @Test
    fun pausedPlayerStillRelocksAfterTheTimeout() = runTest {
        val open = MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true))
        assertTrue(ParentalIdleRelockPolicy.isVideoPlaying(open))
        val paused = open.copy(singlePlayer = open.singlePlayer.copy(isPaused = true))
        assertFalse(ParentalIdleRelockPolicy.isVideoPlaying(paused))

        // The host restarts the countdown with the paused state, counting from the moment playback paused.
        val clock = Clock(lastActivityMs = testScheduler.currentTime)
        startTimer(clock, playing = ParentalIdleRelockPolicy.isVideoPlaying(paused))
        advanceTimeBy(timeoutMs + 1_000L)
        runCurrent()
        assertEquals(1, clock.relocks)
    }

    @Test
    fun onlyVideoThatIsPlayingCountsAsActivity() {
        val idle = MainUiState()
        assertFalse(ParentalIdleRelockPolicy.isVideoPlaying(idle))

        val player = ActivePlaybackState(isSinglePlayerOpen = true)
        fun single(p: ActivePlaybackState) = ParentalIdleRelockPolicy.isVideoPlaying(idle.copy(singlePlayer = p))
        assertTrue(single(player))
        assertTrue(single(player.copy(isBuffering = true)), "ordinary buffering is still playback")
        assertFalse(single(player.copy(errorMessage = "Stream unavailable")), "error screen")
        assertFalse(single(player.copy(isBuffering = true, stallDetected = true)), "stall screen")
        assertFalse(single(player.copy(isPaused = true)), "paused")

        val tiles = listOf(channel("a"), channel("b"))
        val multiView = idle.copy(activeSection = NavSection.MULTI_VIEW, multiView = MultiViewUiState(tileChannels = tiles))
        assertTrue(ParentalIdleRelockPolicy.isVideoPlaying(multiView))
        val oneFailed = multiView.copy(multiView = multiView.multiView.copy(tileErrors = mapOf(0 to "failed")))
        assertTrue(ParentalIdleRelockPolicy.isVideoPlaying(oneFailed), "one tile still playing")
        val allFailed = multiView.copy(multiView = multiView.multiView.copy(tileErrors = mapOf(0 to "failed", 1 to "failed")))
        assertFalse(ParentalIdleRelockPolicy.isVideoPlaying(allFailed), "every tile failed")
        assertFalse(
            ParentalIdleRelockPolicy.isVideoPlaying(multiView.copy(activeSection = NavSection.ALL_CHANNELS)),
            "Multi-View tiles are not playing once the user leaves the page",
        )
        assertFalse(
            ParentalIdleRelockPolicy.isVideoPlaying(multiView.copy(singlePlayer = player.copy(isPaused = true))),
            "a paused single player on top of Multi-View is not playback",
        )
    }

    private fun channel(id: String) = ChannelEntity(channelId = id, sourceId = "src", streamRef = id, title = id)
}
