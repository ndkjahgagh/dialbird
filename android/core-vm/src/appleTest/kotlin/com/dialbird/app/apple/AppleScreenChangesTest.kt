package com.dialbird.app.apple

import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.db.DispatcharrPendingBookingEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.vm.dvr.AutoDvrRuleExplanation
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
        val booking = AppleScreenChanges(
            state,
            state.copy(
                pendingDispatcharrBookings = listOf(
                    DispatcharrPendingBookingEntity(
                        requestId = "req-1",
                        sourceId = "src-1",
                        channelId = 1,
                        programTitle = "Game",
                        rawStartEpochSec = 100L,
                        rawEndEpochSec = 200L,
                        paddedStartEpochSec = 90L,
                        paddedEndEpochSec = 210L,
                        submittedAtEpochMs = 1_000L,
                        status = DispatcharrPendingBookingEntity.STATUS_SUBMITTING,
                    ),
                ),
            ),
        )
        assertTrue(booking.recordings)
        assertTrue(booking.settingsProjection)
        val explanation = AppleScreenChanges(
            state,
            state.copy(
                autoDvrRuleExplanations = listOf(
                    AutoDvrRuleExplanation("rule-1", "ch-1", "Game", 100L, 200L, "SKIP", "CAPACITY_CONFLICT"),
                ),
            ),
        )
        assertTrue(explanation.recordings)
        assertTrue(explanation.settingsProjection)
        val guideHealth = AppleScreenChanges(
            state,
            state.copy(guideHealth = GuideHealthSummary(totalGuideProgramsKept = 42)),
        )
        assertTrue(guideHealth.sourceSettings)
        assertFalse(guideHealth.recordings)
        val countries = AppleScreenChanges(state, state.copy(countryFilterIncludeUntagged = !state.countryFilterIncludeUntagged))
        assertTrue(countries.sourceSettings)
        assertFalse(countries.recordings)
        val profile = AppleScreenChanges(state, state.copy(activeProfile = state.activeProfile.copy(id = "other")))
        assertTrue(profile.sourceSettings)
        assertTrue(profile.recordings)
    }

    @Test
    fun androidOnlySettingsAndProfileCountDoNotTriggerSettingsProjection() {
        val state = MainUiState()
        val androidOnly = state.copy(
            syncOnMetered = !state.syncOnMetered,
            startupCatalogCacheEnabled = !state.startupCatalogCacheEnabled,
            startupCacheStats = StartupCacheStats(exists = true, sizeBytes = 1024L),
            biometricParentalEnabled = !state.biometricParentalEnabled,
            profiles = listOf(UserProfileEntity(id = "p1", name = "Default"), UserProfileEntity(id = "p2", name = "Kids")),
        )
        val diff = AppleScreenChanges(state, androidOnly)
        assertFalse(diff.settingsProjection)
        assertTrue(diff.profilePicker)
    }
}
