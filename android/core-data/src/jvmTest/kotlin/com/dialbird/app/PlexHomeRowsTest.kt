package com.dialbird.app

import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PLEX_WATCH_HISTORY_HUB_ID
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.buildPlexHomeRows
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class PlexHomeRowsTest {
    private fun title(id: String, series: String? = null, at: Long = 0, offset: Long = 0) = PlexMediaItem(
        ratingKey = id, key = "/library/metadata/$id", title = "Title $id",
        type = if (series == null) "movie" else "episode", grandparentRatingKey = series.orEmpty(),
        durationMs = 60_000, viewOffsetMs = offset, lastViewedAt = at,
    )

    private fun row(id: String, vararg items: PlexMediaItem) =
        PlexHub(id, title = "Personalisiert", items = items.toList())

    @Test
    fun plexHomeContinueAndOndeckMergeButTelevisionRecentRemainsSeparate() {
        val movie = title("m", at = 500, offset = 4_000)
        val next = title("s3e11", "sitcom")
        val prior = title("s3e10", "sitcom", at = 600).copy(viewCount = 1)
        val recent = row("home.television.recent", title("new", "other", at = 700))
        val rows = buildPlexHomeRows(
            listOf(row("home.continue", movie), recent, row("home.ondeck", next, movie)),
            listOf(prior),
        )
        assertEquals(listOf("dialbird.continueWatching", "dialbird.watchHistory", "home.television.recent"),
            rows.map { it.hubIdentifier })
        assertEquals(listOf(next, movie), rows.first().items)
        assertEquals(recent, rows.last())
    }

    @Test
    fun localizedHubsCombineByIdAndPreferResumableEpisodesAndMovieCopies() {
        val next = title("next", "show", at = 300)
        val paused = title("paused", "show", at = 100, offset = 5_000)
        val movie = title("movie", at = 200)
        val resumedMovie = movie.copy(viewOffsetMs = 1_000)
        val hubs = listOf(
            row("home.tv.onDeck.2", next),
            row("home.continueWatching", movie, next),
            row("home.movies.in_progress.1", resumedMovie, paused),
        )
        val result = buildPlexHomeRows(hubs, emptyList()).single()
        assertEquals("dialbird.continueWatching", result.hubIdentifier)
        assertEquals(listOf(paused, resumedMovie), result.items)
    }

    @Test
    fun priorEpisodePromotesTheNextEpisodeWithoutInventingRecommendations() {
        val prior = title("one", "series", at = 900).copy(viewCount = 1)
        val next = title("two", "series")
        val other = title("movie", at = 500, offset = 2_000)
        val historyOnly = title("history-only", at = 1_000, offset = 7_000)
        val history = listOf(prior, historyOnly, prior.copy(lastViewedAt = 200))
        val result = buildPlexHomeRows(listOf(row("home.continue", other, next)), history)
        assertEquals(listOf(PLEX_CONTINUE_WATCHING_HUB_ID, PLEX_WATCH_HISTORY_HUB_ID), result.map { it.hubIdentifier })
        assertEquals(listOf(next, other), result.first().items)
        assertEquals(listOf(historyOnly, prior), result.last().items)
        assertEquals(0L, next.lastViewedAt)
    }

    @Test
    fun equalActivityRetainsServerPositionEvenWhenABetterCopyAppearsLater() {
        val first = title("one", "series", at = 123)
        val second = title("two", at = 123)
        val preferred = title("three", "series", at = 123, offset = 100)
        val result = buildPlexHomeRows(
            listOf(row("home.onDeck", first, second), row("home.inProgress", preferred)),
            emptyList(),
        )
        assertEquals(listOf(preferred, second), result.single().items)
    }

    @Test
    fun exactTitleFallbacksKeepStableRowIdsAndDoNotCollapseUnrelatedLibraries() {
        val first = title("a", "").copy(grandparentTitle = "Same", librarySectionId = "1")
        val paused = first.copy(ratingKey = "b", viewOffsetMs = 1_000, grandparentTitle = " same ")
        val different = first.copy(ratingKey = "c", librarySectionId = "2")
        val other = row("collection", first).copy(title = "On Deck Highlights")
        val rows = buildPlexHomeRows(
            listOf(
                other, row("", first).copy(title = "ON DECK"),
                row("custom", paused).copy(title = "In Progress"),
                row("custom2", different).copy(title = "Continue Watching"),
            ),
            emptyList(),
        )
        assertEquals(listOf(paused, different), rows.first().items)
        assertEquals(other, rows.last())
        assertEquals(rows, buildPlexHomeRows(rows, emptyList()))
    }

    @Test
    fun separateHistoryKeepsDistinctEpisodesAndMergesExistingHistoryWithoutDuplicateRows() {
        val previous = title("one", "series", at = 10).copy(viewCount = 1)
        val current = title("two", "series", at = 20).copy(viewCount = 1)
        val library = row("home.recentlyAdded", current)
        val popular = row("home.popular", previous)
        val rows = buildPlexHomeRows(
            listOf(
                library, row("home.watchHistory", previous), popular, library,
                row("custom", current).copy(title = "Watch History"), row("empty"),
            ),
            listOf(current),
        )
        assertEquals(listOf("dialbird.watchHistory", "home.recentlyAdded", "home.popular"), rows.map { it.hubIdentifier })
        assertEquals(listOf(current, previous), rows.first().items)
        assertEquals(listOf(library, popular), rows.drop(1))
    }

    @Test
    fun completedAndEmptyInputsDoNotProduceAContinueRow() {
        val watched = title("watched").copy(viewCount = 1)
        val finished = title("finished", offset = 60_000)
        assertTrue(buildPlexHomeRows(listOf(row("home.continue", watched, finished)), emptyList()).isEmpty())
        assertTrue(buildPlexHomeRows(emptyList(), emptyList()).isEmpty())
    }
}
