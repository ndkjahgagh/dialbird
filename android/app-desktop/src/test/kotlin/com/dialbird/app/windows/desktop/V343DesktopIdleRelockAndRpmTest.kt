package com.dialbird.app.windows.desktop

import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioral regression suite replacing source-grep tests for Desktop idle re-lock,
 * Win32 media-key deduplication, AFR visibility gating, and native WID overlay suppression.
 */
class V343DesktopIdleRelockAndRpmTest {

    @Test
    fun idleRelockTimerRelocksWhenIdleAndPausesCountdownOnlyDuringActiveVideo() = runTest {
        var now = 10_000L
        var lastActivity = 10_000L
        var relocked = 0

        val job = launch {
            ParentalIdleRelockPolicy.runTimer(
                minutes = 5,
                hasUnlockedState = true,
                playbackActive = false,
                nowMs = { now },
                lastActivityMs = { lastActivity },
                relock = { relocked++ },
            )
        }
        runCurrent()
        assertEquals(0, relocked)

        // User activity at 120s extends the 5-minute (300s) window.
        now += 120_000L
        lastActivity = now
        advanceTimeBy(120_000L)
        runCurrent()
        assertEquals(0, relocked)

        // 5 minutes of inactivity triggers re-lock once.
        now += 301_000L
        advanceTimeBy(301_000L)
        runCurrent()
        assertEquals(1, relocked)
        job.cancel()

        // Active playback pauses the idle timer.
        var activeRelocked = 0
        val activeJob = launch {
            ParentalIdleRelockPolicy.runTimer(
                minutes = 5,
                hasUnlockedState = true,
                playbackActive = true,
                nowMs = { now },
                lastActivityMs = { lastActivity },
                relock = { activeRelocked++ },
            )
        }
        now += 360_000L
        advanceTimeBy(360_000L)
        runCurrent()
        assertEquals("actively playing video holds the idle relock timer off", 0, activeRelocked)
        activeJob.cancel()

        // Paused or failed single player must NOT count as active video.
        assertFalse(
            ParentalIdleRelockPolicy.isVideoPlaying(
                MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true, isPaused = true)),
            ),
        )
        assertFalse(
            ParentalIdleRelockPolicy.isVideoPlaying(
                MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true, errorMessage = "stream failed")),
            ),
        )
    }

    @Test
    fun monotonicClockNeverGoesBackwards() {
        val first = monotonicNowMs()
        val second = monotonicNowMs()
        assertTrue("monotonic clock must not go backwards ($first -> $second)", second >= first)
    }

    @Test
    fun win32MediaKeyHookDeduplicatesAgainstActiveSmtcAndGuardsClosedState() {
        assertEquals(
            Win32MediaKeyHook.KeyHookDecision.DISPATCH_AND_CONSUME,
            Win32MediaKeyHook.evaluateMediaKeyAction(
                vk = DesktopMediaKeys.VK_MEDIA_PLAY_PAUSE,
                isKeyDown = true,
                wasUp = true,
                closed = false,
                smtcHandlingActive = false,
            ),
        )
        assertEquals(
            "when SMTC is actively handling media buttons, hook skips dispatch to prevent double-toggle",
            Win32MediaKeyHook.KeyHookDecision.PASS_THROUGH,
            Win32MediaKeyHook.evaluateMediaKeyAction(
                vk = DesktopMediaKeys.VK_MEDIA_PLAY_PAUSE,
                isKeyDown = true,
                wasUp = true,
                closed = false,
                smtcHandlingActive = true,
            ),
        )
        assertEquals(
            "closed hook never dispatches",
            Win32MediaKeyHook.KeyHookDecision.PASS_THROUGH,
            Win32MediaKeyHook.evaluateMediaKeyAction(
                vk = DesktopMediaKeys.VK_MEDIA_NEXT_TRACK,
                isKeyDown = true,
                wasUp = true,
                closed = true,
                smtcHandlingActive = false,
            ),
        )
        assertEquals(
            "non-media keys always pass through",
            Win32MediaKeyHook.KeyHookDecision.PASS_THROUGH,
            Win32MediaKeyHook.evaluateMediaKeyAction(
                vk = 0x41,
                isKeyDown = true,
                wasUp = true,
                closed = false,
                smtcHandlingActive = false,
            ),
        )
    }

    @Test
    fun afrVideoActiveRequiresVisibleUnminimizedWindowAndNativeWidSuppressesForOverlays() {
        val playingState = MainUiState(
            singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true, title = "Movie"),
        )
        assertTrue(DesktopMainWindowPolicies.isAfrVideoActive(windowVisible = true, windowMinimized = false, state = playingState))
        assertFalse(
            "hiding to tray must release cinema refresh rate",
            DesktopMainWindowPolicies.isAfrVideoActive(windowVisible = false, windowMinimized = false, state = playingState),
        )
        assertFalse(
            "minimized window must release cinema refresh rate",
            DesktopMainWindowPolicies.isAfrVideoActive(windowVisible = true, windowMinimized = true, state = playingState),
        )

        // VP1-DSK-16: heavyweight wid detaches when modal dialogs or volume OSD are visible.
        assertFalse(DesktopMainWindowPolicies.shouldSuppressNativeWidForOverlay(playingState, volumeOsdPercent = null))
        assertTrue(DesktopMainWindowPolicies.shouldSuppressNativeWidForOverlay(playingState, volumeOsdPercent = 65))
        assertTrue(DesktopMainWindowPolicies.shouldSuppressNativeWidForOverlay(playingState, volumeOsdPercent = null, pairingResetOpen = true))
        assertTrue(DesktopMainWindowPolicies.shouldSuppressNativeWidForOverlay(playingState.copy(showProfilePicker = true), volumeOsdPercent = null))
        assertTrue(DesktopMainWindowPolicies.shouldSuppressNativeWidForOverlay(playingState.copy(activeSection = NavSection.SETTINGS), volumeOsdPercent = null))
    }

    @Test
    fun smtcClearsMetadataAndDisablesPlaybackOnSessionLock() {
        val playing = MainUiState(
            enabledModules = EnabledAppModules(dvrRecordings = true),
            activeProfile = UserProfileEntity(id = "adult", name = "Adult", isKidsProfile = false),
            parent = ParentRules(enabled = false),
            singlePlayer = ActivePlaybackState(
                isSinglePlayerOpen = true,
                title = "Late Night Movie",
                currentProgramTitle = "Mature Film",
                isLiveStream = true,
            ),
        )
        val unlockedMedia = DesktopMainWindowPolicies.buildMediaSessionState(
            state = playing,
            slot0ActivelyPlaying = true,
            sessionLocked = false,
        )
        assertTrue(unlockedMedia.active)
        assertEquals("Late Night Movie", unlockedMedia.title)
        assertEquals("Mature Film", unlockedMedia.subtitle)

        val lockedMedia = DesktopMainWindowPolicies.buildMediaSessionState(
            state = playing,
            slot0ActivelyPlaying = true,
            sessionLocked = true,
        )
        assertFalse("SMTC must be cleared when Windows/OS session locks", lockedMedia.active)
        assertEquals("", lockedMedia.title)
        assertEquals("", lockedMedia.subtitle)
        assertFalse(lockedMedia.isPlaying)
    }
}
