package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlin.test.Test
import kotlin.test.assertEquals

class IptvSeasonSelectionTest {
    private fun episode(season: Int, number: Int) = VodEpisodeItem("s${season}e$number", season, number, "Episode")

    private val detail = VodDetailInfo(
        item = VodCatalogItem(
            id = "series", sourceId = "src", kind = VodKind.SERIES, title = "Series", categoryId = "", categoryName = "",
        ),
        seasons = mapOf(3 to listOf(episode(3, 1)), 1 to listOf(episode(1, 1), episode(1, 2)), 2 to listOf(episode(2, 1))),
    )

    private fun state(vararg watched: Triple<String, String, Long>) = MainUiState(
        progressByKey = watched.associate { (type, id, updatedAt) ->
            PlaybackProgressEntity.buildKey(type, id) to PlaybackProgressEntity(
                itemKey = PlaybackProgressEntity.buildKey(type, id), itemType = type, itemId = id, title = "",
                positionMs = 1L, durationMs = 10L, updatedAtEpochMs = updatedAt,
            )
        },
    )

    @Test
    fun opensAtTheMostRecentlyWatchedSeason() {
        val watched = state(
            Triple("iptv_vod", "s1e2", 100L),
            Triple("vod", "s2e1", 300L),
            Triple("iptv_vod", "s3e1", 200L),
            Triple("iptv_vod", "other-series", 900L),
        )
        assertEquals(2, IptvSeasonSelection.initialSeason(watched, detail))
    }

    @Test
    fun opensAtTheFirstSeasonWhenNothingWasWatched() {
        assertEquals(1, IptvSeasonSelection.initialSeason(state(), detail))
        assertEquals(1, IptvSeasonSelection.initialSeason(state(), detail.copy(seasons = emptyMap())))
    }
}
