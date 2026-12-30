package com.dialbird.app

import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.store.findArchivedProgramme
import com.dialbird.app.vm.findSavedVodItem
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategoryPageResult
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArchiveAndSavedItemTest {
    @Test fun providerStartWinsOverAnAdjacentShiftedBroadcast() {
        val target = 100_000L
        fun show(start: Long) = EpgProgramEntity(
            sourceId = "s", tvgIdLower = "tv", title = "Show", startEpochSec = start, endEpochSec = start + 1800L,
        )
        for (offset in listOf(30, -30, 120, -120)) {
            val adjacent = show(target - offset * 60L).withDisplayOffset(offset)
            val selected = show(target).withDisplayOffset(offset)
            assertEquals(selected, listOf(adjacent, selected).findArchivedProgramme(target))
            assertEquals(adjacent, listOf(adjacent).findArchivedProgramme(target))
            assertNull(listOf(adjacent, adjacent).findArchivedProgramme(target))
        }
    }

    @Test fun replayCacheExpiresAtTheProviderDeadline() {
        val end = 200_000L
        val show = EpgProgramEntity(
            sourceId = "s", tvgIdLower = "tv", title = "Match", startEpochSec = end - 3600L, endEpochSec = end,
        ).withDisplayOffset(60)
        fun candidate(id: String, days: Int) = com.dialbird.app.sports.SportsChannelMatcher.MatchedFeedAttachment(
            emptyList(), id, id, show, null, com.dialbird.app.data.db.ChannelEntity(
                channelId = id, title = "TV", sourceId = "s", streamRef = "test", hasCatchup = true, catchupDays = days,
            ),
        )
        val options = listOf(candidate("day", 1), candidate("week", 7))
        fun select(now: Long) = options.firstOrNull { it.replayStillAvailable(now) }?.catchupChannelId
        assertEquals("day", select(end + 86_400L))
        assertEquals("week", select(end + 86_401L))
        assertNull(select(end + 7 * 86_400L + 1))
    }

    @Test fun cancelledPageLookupCannotPublishAStaleMatch() = runBlocking {
        var published: VodCatalogItem? = null
        val lookup = launch {
            published = findSavedVodItem("portal", "2", VodKind.MOVIE) {
                // A cached response may return normally despite cancellation during the lookup.
                cancel()
                val item = VodCatalogItem("2", "portal", VodKind.MOVIE, "Film", "*", "")
                VodCategoryPageResult(listOf(item), hasMore = false)
            }
        }
        lookup.join()
        assertNull(published)
    }

    @Test fun savedStalkerSearchFollowsPagesAndStopsOnRepeats() = runBlocking {
        fun movie(id: String) = VodCatalogItem(id, "portal", VodKind.MOVIE, "Same title", "*", "")
        val result = findSavedVodItem("portal", "2", VodKind.MOVIE) { page ->
            VodCategoryPageResult(listOf(movie(page.toString())), hasMore = page < 2)
        }
        assertEquals("2", result?.id)
        var requests = 0
        val missing = findSavedVodItem("portal", "2", VodKind.MOVIE) {
            requests++
            VodCategoryPageResult(listOf(movie("1")), hasMore = true)
        }
        assertNull(missing)
        assertEquals(2, requests)
    }
}
