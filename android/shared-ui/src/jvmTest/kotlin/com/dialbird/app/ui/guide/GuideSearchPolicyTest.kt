package com.dialbird.app.ui.guide

import com.dialbird.app.JellyfinUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ParentRules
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
            guideSearchHits { cancel(); listOf("stale") }
            published = true
        }
        job.join()
        assertFalse(published)
        val cancelled = launch {
            guideSearchHits<String> { throw CancellationException() }
            published = true
        }
        cancelled.join()
        assertFalse(published)
        assertTrue(guideSearchHits<String> { error("source unavailable") }.isEmpty())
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
