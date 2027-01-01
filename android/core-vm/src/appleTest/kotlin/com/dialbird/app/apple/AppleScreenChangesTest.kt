package com.dialbird.app.apple

import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.MainUiState
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppleScreenChangesTest {
    @Test
    fun playbackClockDoesNotBuildHiddenProjections() {
        val state = MainUiState()
        repeat(500) { tick ->
            val next = state.copy(singlePlayer = state.singlePlayer.copy(confirmedPositionMs = tick.toLong()))
            val diff = AppleScreenChanges(state, next)
            assertFalse(diff.catalogProjection || diff.syncProjection || diff.settingsProjection)
            assertFalse(diff.plexProjection || diff.jellyfinProjection || diff.localMediaProjection)
        }
        assertTrue(AppleScreenChanges(state, state.copy(catalogRevision = 1L)).catalogProjection)
        assertTrue(AppleScreenChanges(state, state.copy(simpleTvMode = !state.simpleTvMode)).settingsProjection)
        assertTrue(AppleScreenChanges(state, state.copy(lastScoresRefreshEpochSec = 20.0)).shelfSports)
        assertFalse(AppleScreenChanges(state, state.copy(selectedLeague = "new")).shelfSports)
        assertFalse(AppleScreenChanges(state, state.copy(epgRevision = 1)).sideGuide)
        assertTrue(AppleScreenChanges(state, state.copy(unhealthyChannelIds = setOf("A"))).sideGuide)
    }

    @Test
    fun transportOffersTheEpisodePickerOnlyForQueuesWithAlternatives() {
        val state = MainUiState()
        fun hasChoices(vararg episodes: ActiveSeriesEpisodeOption) = AppleModelBuilders.hasEpisodeChoices(
            state.copy(singlePlayer = state.singlePlayer.copy(adjacentEpisodes = episodes.toList())),
        )
        val current = ActiveSeriesEpisodeOption("one", "Pilot", isCurrent = true)
        assertFalse(hasChoices())
        assertFalse(hasChoices(current))
        assertTrue(hasChoices(current, current.copy(episodeId = "two", isCurrent = false)))
    }

    @Test
    fun hiddenCatalogOperationsDoNotRefreshHome() {
        val state = MainUiState()
        val search = state.copy(plex = state.plex.copy(searchQuery = "sport"))
        assertFalse(AppleScreenChanges(state, search).homePlex)
        assertTrue(AppleScreenChanges(state, state.copy(plex = state.plex.copy(homeSessionLocked = true))).homePlex)
        assertTrue(AppleScreenChanges(state, state.copy(plex = state.plex.copy(sessionRevision = 1))).homePlex)
    }

    @Test
    fun recordingAccessAndProviderEditsRefreshTheirOwnScreens() {
        val state = MainUiState()
        val recording = AppleScreenChanges(state, state.copy(pendingOpenRecordingId = "1"))
        assertTrue(recording.recordings)
        assertFalse(recording.sourceSettings)
        val countries = AppleScreenChanges(state, state.copy(countryFilterIncludeUntagged = !state.countryFilterIncludeUntagged))
        assertTrue(countries.sourceSettings)
        assertFalse(countries.recordings)
        val profile = AppleScreenChanges(state, state.copy(activeProfile = state.activeProfile.copy(id = "other")))
        assertTrue(profile.sourceSettings)
        assertTrue(profile.recordings)
    }
}
