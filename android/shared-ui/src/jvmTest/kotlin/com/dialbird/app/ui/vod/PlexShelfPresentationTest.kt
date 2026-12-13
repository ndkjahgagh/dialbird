package com.dialbird.app.ui.vod

import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PLEX_WATCH_HISTORY_HUB_ID
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlexShelfPresentationTest {
    private val episode = PlexMediaItem(
        ratingKey = "17",
        key = "/library/metadata/17",
        type = "episode",
        title = "A New Beginning",
        grandparentTitle = "Some Series",
        parentIndex = 2,
        index = 4,
        viewOffsetMs = 30_000,
        durationMs = 100_000,
    )
    private val history = PlexHub(PLEX_WATCH_HISTORY_HUB_ID, "Recently watched", items = listOf(episode))

    @Test
    fun landscapePrefersEpisodeStillsAndMovieBackdropsWithoutChangingPosters() {
        val scene = episode.copy(thumb = "/scene", art = "/backdrop", parentThumb = "/season")
        assertEquals("/scene", scene.shelfArtworkPath(true))
        assertEquals("/backdrop", scene.copy(thumb = "").shelfArtworkPath(true))
        assertEquals("/season", scene.copy(thumb = "", art = "").shelfArtworkPath(true))
        val movie = scene.copy(type = "movie", thumb = "/poster")
        assertEquals("/backdrop", movie.shelfArtworkPath(true))
        assertEquals("/poster", movie.shelfArtworkPath(false))
        assertEquals("/poster", movie.copy(art = "").shelfArtworkPath(true))
    }

    @Test
    fun onlyValidInProgressOffsetsShowTimeRemaining() {
        assertNull(remainingPlaybackMs(100L, 0L))
        assertNull(remainingPlaybackMs(0L, 10L))
        assertNull(remainingPlaybackMs(100L, 100L))
        assertNull(remainingPlaybackMs(100L, 110L))
        assertEquals(70_000L, remainingPlaybackMs(episode.durationMs, episode.viewOffsetMs))
    }

    @Test
    fun historyAloneCannotProduceAResumeOrRecentlyAddedRow() {
        val rows = plexHomeShelves(listOf(history)) { true }
        assertEquals(listOf(PlexShelfKind.HISTORY), rows.map { it.kind })
        assertTrue(plexHomeShelves(listOf(history)) { false }.isEmpty())
    }

    @Test
    fun sameEpisodeKeepsDistinctPlacementAndFocusOnEachShelf() {
        val continuing = history.copy(hubIdentifier = PLEX_CONTINUE_WATCHING_HUB_ID)
        val library = PlexHub("movie.recentlyAdded", "New", items = listOf(episode))
        val rows = plexHomeShelves(listOf(continuing, history, library)) { true }
        assertEquals(listOf(PlexShelfKind.CONTINUE, PlexShelfKind.HISTORY, PlexShelfKind.RECENT), rows.map { it.kind })
        assertEquals(3, rows.map { it.cardKey(episode) }.distinct().size)
        assertNotEquals(continuing.shelfKey(), history.shelfKey())
        assertEquals(history.shelfKey(), history.copy(title = "观看历史").shelfKey())
        assertNotEquals(PlexHub("a:b", "c").shelfKey(), PlexHub("a", "b:c").shelfKey())
    }

    @Test
    fun fallbackExcludesPersonalActivityAndAppliesAccessBeforeLimiting() {
        val generic = PlexHub(
            "library",
            "Library",
            items = listOf(episode) + (1..16).map { episode.copy(ratingKey = it.toString()) },
        )
        val rows = plexHomeShelves(listOf(history, generic)) { it.ratingKey.toInt() > 3 }
        assertEquals((4..15).map { it.toString() }, rows.last().items.map { it.ratingKey })
    }

    @Test
    fun episodeCaptionsPrioritizeSeriesAndCoordinatesEvenWhenMetadataIsIncomplete() {
        assertEquals(PlexEpisodeCaption("Some Series", "S2E4 · A New Beginning"), episode.episodeCaption())
        assertEquals("S0E4 · A New Beginning", episode.copy(parentIndex = 0).episodeCaption()?.subtitle)
        assertEquals(PlexEpisodeCaption(episode.title, "E4"), episode.copy(grandparentTitle = "", parentIndex = null).episodeCaption())
        assertNull(episode.copy(type = "movie").episodeCaption())
    }

    @Test
    fun resumeLabelHonorsMinimumOffsetAndConfiguredWatchedThreshold() {
        assertFalse(episode.copy(viewOffsetMs = 4_999).hasResumePosition(90))
        assertTrue(episode.copy(viewOffsetMs = 5_000).hasResumePosition(90))
        assertFalse(episode.copy(viewOffsetMs = 90_000).hasResumePosition(90))
        assertTrue(episode.copy(viewOffsetMs = 90_000).hasResumePosition(95))
        assertTrue(episode.copy(durationMs = 0).hasResumePosition(90))
        assertEquals(30_000L, episode.detailResumeMs(90) ?: -1L)
        assertNull(episode.detailResumeMs(90, startOver = true))
        assertNull(episode.copy(viewOffsetMs = 90_000).detailResumeMs(90))
    }

    @Test
    fun seasonPicksMostRecentlyPausedEpisodeBeforeOnDeckAndSkipsUnavailableFiles() {
        val season = episode.copy(type = "season", ratingKey = "12")
        val watched = episode.copy(ratingKey = "1", viewOffsetMs = 0, viewCount = 1)
        val paused = episode.copy(ratingKey = "2", viewOffsetMs = 1_080_000, durationMs = 2_400_000, lastViewedAt = 30)
        val earlier = episode.copy(ratingKey = "3", lastViewedAt = 20)
        val unavailable = episode.copy(
            ratingKey = "4", lastViewedAt = 50,
            media = listOf(PlexMediaVersion(parts = listOf(PlexMediaPart(1L, "/part", accessible = false)))),
        )
        val next = episode.copy(ratingKey = "5", parentRatingKey = "12", viewOffsetMs = 0)
        val visible = listOf(watched, earlier, paused, unavailable, next)
        assertEquals(paused, plexDetailTarget(season, visible, listOf(next), 90))
        assertEquals(next, plexDetailTarget(season, listOf(watched, unavailable, next), listOf(next), 90))
        assertNull(plexDetailTarget(season, listOf(unavailable), listOf(next), 90))
        assertNull(plexDetailTarget(unavailable, emptyList(), emptyList(), 90))
    }

    @Test
    fun preferOnDeckOnlyIfItBelongsToTheVisibleSelection() {
        val season = episode.copy(type = "season", ratingKey = "12")
        val credits = episode.copy(ratingKey = "1", viewOffsetMs = 90_000)
        val first = episode.copy(ratingKey = "2", viewOffsetMs = 4_000)
        val next = episode.copy(ratingKey = "3", parentRatingKey = "12", viewOffsetMs = 0)
        val visible = listOf(credits, first, next)
        assertEquals(next, plexDetailTarget(season, visible, listOf(next), 90))
        assertEquals(first, plexDetailTarget(season, visible, listOf(next.copy(parentRatingKey = "13")), 90))
        assertEquals(first, plexDetailTarget(season, listOf(credits, first), listOf(next), 90))
        assertEquals(credits, plexDetailTarget(season, visible, listOf(next), 95))
        assertEquals(credits, plexDetailTarget(season, listOf(credits), emptyList(), 90))
    }

    @Test
    fun showSuggestionRequiresBothTheShowAndAnAllowedSeason() {
        val show = episode.copy(type = "show", ratingKey = "10")
        val season = episode.copy(type = "season", ratingKey = "12")
        val playing = episode.copy(parentRatingKey = "12", grandparentRatingKey = "10")
        assertEquals(playing, plexDetailTarget(show, listOf(season), listOf(playing), 90))
        assertNull(plexDetailTarget(show, listOf(season), listOf(playing.copy(grandparentRatingKey = "11")), 90))
        assertNull(plexDetailTarget(show, listOf(season), listOf(playing.copy(parentRatingKey = "13")), 90))
        assertEquals(playing, plexDetailTarget(show, listOf(season), listOf(playing.copy(parentRatingKey = "13"), playing), 90))
        assertNull(plexDetailTarget(show.copy(type = "collection"), listOf(playing), listOf(playing), 90))
        assertEquals(episode, plexDetailTarget(episode, emptyList(), listOf(playing), 90))
    }

    @Test
    fun filteredPagesContinueOnlyWithAServerCursorAndABoundedRetryBudget() {
        assertTrue(shouldAdvancePlexGrid(0, true, 60, false, false, 0))
        assertTrue(shouldAdvancePlexGrid(0, true, 120, false, false, 1))
        assertFalse(shouldAdvancePlexGrid(0, true, 180, false, false, 2))
        assertFalse(shouldAdvancePlexGrid(1, true, 60, false, false, 0))
        assertFalse(shouldAdvancePlexGrid(0, true, 0, false, false, 0))
        assertFalse(shouldAdvancePlexGrid(0, false, 60, false, false, 0))
        assertFalse(shouldAdvancePlexGrid(0, true, 60, true, false, 0))
        assertFalse(shouldAdvancePlexGrid(0, true, 60, false, true, 0))
    }
}
