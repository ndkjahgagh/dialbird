package com.dialbird.app.ui.guide

import com.dialbird.app.EpgSearchResult
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.LiveNowSearchHit
import com.dialbird.app.LiveSearchMatchKind
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.plex.PlexMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideSearchPolicyTest {
    @Test
    fun eachTabRetainsItsAnchorAndPagingClampsAtBothEnds() {
        val positions = GuideSearchPositions()
        val keys = (0..20).map { "hit-$it" }
        GuideSearchTab.entries.forEachIndexed { index, tab -> positions.focused(tab, keys, keys[index + 2]) }
        assertEquals(2, positions.target(GuideSearchTab.CHANNELS, keys))
        assertEquals(3, positions.target(GuideSearchTab.PROGRAMS, keys))
        assertEquals(4, positions.target(GuideSearchTab.LIBRARY, keys))
        assertEquals(10, positions.target(GuideSearchTab.LIBRARY, keys, 6))
        assertEquals(0, positions.target(GuideSearchTab.PROGRAMS, keys, -6))
        assertEquals(20, positions.target(GuideSearchTab.CHANNELS, keys, 30))
        assertNull(positions.target(GuideSearchTab.CHANNELS, emptyList()))
    }

    @Test
    fun reorderedOrRemovedHitsUseTheStableIdThenNearestRow() {
        val positions = GuideSearchPositions()
        val tab = GuideSearchTab.PROGRAMS
        positions.focused(tab, listOf("one", "two", "three"), "three")
        assertEquals(0, positions.target(tab, listOf("three", "four")))
        assertEquals(1, positions.target(tab, listOf("one", "two")))
        assertEquals(0, GuideSearchPositions().target(tab, listOf("one", "two")))
    }

    @Test
    fun cancellationCannotPublishAnOldResponseEvenIfTheLoaderReturnsNormally() = runBlocking {
        var published = false
        val job = launch {
            guideSearchOutcome { cancel(); listOf("stale") }
            published = true
        }
        job.join()
        assertFalse(published)
        val cancelled = launch {
            guideSearchOutcome<String> { throw CancellationException() }
            published = true
        }
        cancelled.join()
        assertFalse(published)
        val err = guideSearchOutcome<String> { error("timeout") }
        assertTrue(err is GuideSearchOutcome.Error)
        assertEquals("timeout", (err as GuideSearchOutcome.Error).message)
        val ok = guideSearchOutcome { listOf("News") }
        assertEquals(GuideSearchOutcome.Success(listOf("News")), ok)
    }

    @Test
    fun filteredProgramSearchExcludesChannelOnlyMatchesAndDeduplicatesAirings() {
        val ch1 = ChannelEntity(channelId = "ch-1", sourceId = "src", streamRef = "https://x/1", title = "Unique Station")
        val ch2 = ChannelEntity(channelId = "ch-2", sourceId = "src", streamRef = "https://x/2", title = "Sports HD")
        val liveProg = EpgProgramEntity(sourceId = "src", tvgIdLower = "ch2", startEpochSec = 1000L, endEpochSec = 4600L, title = "Match")
        val laterProg = EpgProgramEntity(sourceId = "src", tvgIdLower = "ch2", startEpochSec = 4600L, endEpochSec = 8200L, title = "Postgame")
        val liveHits = listOf(
            LiveNowSearchHit(channel = ch1, program = null, matchKind = LiveSearchMatchKind.CHANNEL_NAME),
            LiveNowSearchHit(channel = ch2, program = liveProg, matchKind = LiveSearchMatchKind.EPG_LIVE),
        )
        val programHits = listOf(
            EpgSearchResult(channel = ch2, program = liveProg),
            EpgSearchResult(channel = ch2, program = laterProg),
            EpgSearchResult(channel = ch2, program = laterProg),
        )
        val filtered = buildFilteredGuideProgramSearch(
            isSavedPreset = false,
            programHits = programHits,
            liveNowHits = liveHits,
        )
        assertEquals(1, filtered.liveNowResults.size)
        assertEquals("ch-2", filtered.liveNowResults.single().channel.channelId)
        assertEquals(listOf(4600L), filtered.upcomingResults.map { it.program.startEpochSec })
        assertEquals(2, filtered.totalCount)

        // Unique station with no EPG produces zero Programs count and stays strictly in Channels.
        val channelOnly = buildFilteredGuideProgramSearch(
            isSavedPreset = false,
            programHits = emptyList(),
            liveNowHits = listOf(LiveNowSearchHit(channel = ch1, program = null, matchKind = LiveSearchMatchKind.CHANNEL_NAME)),
        )
        assertEquals(0, channelOnly.totalCount)
        assertTrue(channelOnly.isEmpty)
    }

    @Test
    fun flaggedAdultItemIsBlockedEvenUnderAnInnocentCategory() = runBlocking {
        val item = com.dialbird.app.vod.VodCatalogItem(
            "id", "src", com.dialbird.app.vod.VodKind.MOVIE, "City Lights", "cat", "Family", rating = "PG",
        )
        val state = MainUiState(
            parent = ParentRules(enabled = true, blockAdult = true),
            enabledModules = EnabledAppModules(iptvVod = true),
            iptvVodEnabled = true,
            sources = listOf(com.dialbird.app.data.db.PlaylistSourceEntity(
                id = "src", name = "Source", sourceType = "XTREAM", classificationMode = "RAW_PROVIDER_SMART_FILTER", enabled = true,
            )),
            iptvVod = com.dialbird.app.IptvVodUiState(
                selectedSourceId = "src", items = listOf(item, item.copy(id = "adult", isAdult = true)),
            ),
        )
        assertEquals(listOf("iptv:src:MOVIE:id"), searchGuideLibrary(state, "city").map { it.key })
    }

    @Test
    fun librarySearchDeduplicatesWithinSourceAndExcludesLockedSessionsAndCategories() = runBlocking {
        val item = JellyfinItem("1", "City Lights", "Movie", libraryViewName = "Movies", officialRating = "PG")
        val plex = PlexMediaItem("1", "key", type = "movie", title = "City Lights",
            librarySectionTitle = "Cinema", contentRating = "PG")
        val state = MainUiState(
            enabledModules = EnabledAppModules(plex = true, jellyfin = true),
            jellyfin = JellyfinUiState(enabled = true, isConfigured = true,
                browseItems = listOf(item), resumeItems = listOf(item)),
            plex = PlexUiState(isConfigured = true, sectionItems = listOf(plex), searchResults = listOf(plex)),
        )
        assertEquals(listOf("Plex", "Jellyfin"), searchGuideLibrary(state, "LIGHTS city").map { it.provider })
        val locked = state.copy(plex = state.plex.copy(homeSessionLocked = true))
        assertEquals(listOf("Jellyfin"), searchGuideLibrary(locked, "city").map { it.provider })
        val filtered = locked.copy(parent = ParentRules(enabled = true, groups = setOf("Movies")))
        assertTrue(searchGuideLibrary(filtered, "city").isEmpty())
        val blocked = state.copy(parent = ParentRules(enabled = true, lockReplays = true))
        assertTrue(searchGuideLibrary(blocked, "city").isEmpty())
        val bound = state.copy(activeProfile = state.activeProfile.copy(plexHomeUserUuid = "other"))
        assertEquals(listOf("Jellyfin"), searchGuideLibrary(bound, "city").map { it.provider })
    }
}
