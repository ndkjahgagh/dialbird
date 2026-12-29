package com.dialbird.app.windows.desktop

import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.UserProfileEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopMediaInputTest {
    private var state = MainUiState(
        activeProfile = UserProfileEntity(id = "adult", name = "Adult", isKidsProfile = false),
        singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true, activeChannelId = "sports"),
    )
    private val pending = mutableListOf<() -> Unit>()
    private var reachable = true
    private var invocations = 0
    private val input = DesktopMediaInput({ state }, { reachable }) { pending.add(it) }

    @Test
    fun lockImmediatelyReleasesKeysAndInvalidatesQueuedWorkEvenAfterUnlock() {
        assertTrue(input.submit { invocations++ })
        input.lock()
        assertFalse(input.submit { invocations++ })
        assertFalse(input.submit(fromTray = true) { invocations++ })
        input.unlock()
        pending.removeAt(0).invoke()
        assertEquals(0, invocations)
        assertTrue(input.submit { invocations++ })
        pending.removeAt(0).invoke()
        assertEquals(1, invocations)
    }

    @Test
    fun profileSelectionClearsMetadataAndBlocksAllRoutes() {
        state = state.copy(showProfilePicker = true)
        assertFalse(input.submit { invocations++ })
        assertFalse(input.submit(fromTray = true) { invocations++ })
        assertFalse(DesktopMainWindowPolicies.buildMediaSessionState(state, true, false).active)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun queuedInputNeverTransfersToAnotherProfileOrChannel() {
        assertTrue(input.submit { invocations++ })
        state = state.copy(activeProfile = UserProfileEntity(id = "next", name = "Next", isKidsProfile = false))
        pending.removeAt(0).invoke()
        assertTrue(input.submit { invocations++ })
        state = state.copy(singlePlayer = state.singlePlayer.copy(activeChannelId = "news"))
        pending.removeAt(0).invoke()
        assertEquals(0, invocations)
    }

    @Test
    fun mprisRaiseCanRestoreAnIdleWindowButCannotCrossSessionLocks() {
        reachable = false
        state = state.copy(singlePlayer = ActivePlaybackState())
        assertTrue(input.submitRaise { invocations++ })
        input.lock()
        assertFalse(input.submitRaise { invocations++ })
        input.unlock()
        pending.removeAt(0).invoke()
        assertEquals(0, invocations)
        assertTrue(input.submitRaise { invocations++ })
        pending.removeAt(0).invoke()
        assertEquals(1, invocations)
    }

    @Test
    fun hiddenInactivePlayerAndDetachedGridDoNotConsumeAnUnrelatedMediaKey() {
        reachable = false
        assertFalse(input.submit { invocations++ })
        assertTrue(input.submit(fromTray = true) { invocations++ })
        pending.removeAt(0).invoke()
        assertEquals(1, invocations)
        reachable = true
        state = state.copy(singlePlayer = ActivePlaybackState())
        assertFalse(input.submit { invocations++ })
        assertTrue(pending.isEmpty())
    }
}
