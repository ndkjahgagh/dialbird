package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.NativeScreenDiff
import com.dialbird.app.sports.GameEventItem
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeScreenDiffTest {
    @Test
    fun unrelatedEpgUpdatesDoNotInvalidateTheseFourScreens() {
        val old = MainUiState()
        val next = old.copy(epgRevision = old.epgRevision + 1)
        assertFalse(NativeScreenDiff.onboarding(old, next))
        assertFalse(NativeScreenDiff.profilePicker(old, next))
        assertFalse(NativeScreenDiff.sports(old, next))
        assertFalse(NativeScreenDiff.multiView(old, next))
    }

    @Test
    fun sameSizeEditsStillInvalidateTheirConsumers() {
        val game = GameEventItem(gameId = "match", statusDetail = "Halftime")
        val old = MainUiState(games = listOf(game), availableRegions = listOf("US"))
        val score = old.copy(games = listOf(game.copy(statusDetail = "Final")))
        assertTrue(NativeScreenDiff.sports(old, score))
        assertTrue(NativeScreenDiff.multiView(old, score))
        assertFalse(NativeScreenDiff.profilePicker(old, score))
        assertFalse(NativeScreenDiff.onboarding(old, score))
        val rename = old.copy(profiles = listOf(old.activeProfile.copy(name = "Renamed")))
        assertTrue(NativeScreenDiff.profilePicker(old, rename))
        assertTrue(NativeScreenDiff.onboarding(old, old.copy(availableRegions = listOf("BR"))))
        assertTrue(NativeScreenDiff.multiView(old, old.copy(multiView = old.multiView.copy(focusedTileIndex = 1))))
    }

    @Test
    fun activeProfileAndLanguageChangesReachEveryScreen() {
        val old = MainUiState()
        val kids = old.copy(activeProfile = old.activeProfile.copy(id = "child", isKidsProfile = true))
        for (next in listOf(kids, old.copy(appLanguageTag = "ar"))) {
            assertTrue(NativeScreenDiff.profilePicker(old, next))
            assertTrue(NativeScreenDiff.onboarding(old, next))
            assertTrue(NativeScreenDiff.sports(old, next))
            assertTrue(NativeScreenDiff.multiView(old, next))
        }
    }
}
