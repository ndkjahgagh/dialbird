package com.dialbird.app.tvhome

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DedupRow
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.CountryFilterConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class TvHomeFavoriteProjectionTest {
    private val sources = listOf("a", "b", "c", "d").mapIndexed { index, id ->
        PlaylistSourceEntity(id, id, "M3U_PLAYLIST", "RAW_PROVIDER_SMART_FILTER", index)
    }
    private val primary = ChannelEntity("a", "a", "one", title = "City", canonicalKey = "east")
    private val peer = primary.copy(channelId = "b", sourceId = "b", canonicalKey = "west")
    private val standby = peer.copy(channelId = "c", sourceId = "c", visibility = "standby")
    private val unrelated = primary.copy(channelId = "d", sourceId = "d", canonicalKey = "other")
    private val rows = listOf(primary, peer, standby, unrelated)
    private val light = rows.map {
        DedupRow(it.channelId, it.sourceId, it.canonicalKey, it.visibility, it.bucket,
            it.fpsTier, it.heightPx, it.channelNumber, it.title)
    }
    private fun projection(favorites: List<String>, edit: ChannelGrouping.Edit): TvHomeFavoriteProjection {
        val grouping = requireNotNull(ChannelGrouping.EMPTY.edited(
            edit, rows.associateBy { it.channelId }, ChannelGrouping.eligibleSources(sources),
        ))
        return TvHomeFavoriteProjection(favorites, grouping)
    }

    private fun TvHomeFavoriteProjection.ids(
        excluded: Set<String> = emptySet(),
        prefs: Map<String, ChannelPrefEntity> = emptyMap(),
    ): List<String> {
        val candidates = candidateIds(light)
        val permitted = rows.filter { it.channelId in candidates && it.channelId !in excluded }
        return visibleFavorites(permitted, sources, emptyMap(), prefs, CountryFilterConfig()).map { it.channelId }
    }

    @Test
    fun nonFavoritePrimaryParticipatesWithoutLeakingOntoTheLauncher() {
        val p = projection(listOf("b"), ChannelGrouping.Edit.Merge("a", "b"))
        assertEquals(listOf("a", "b", "c"), p.candidateIds(light))
        assertEquals(emptyList<String>(), p.ids())
        assertEquals(listOf("b"), p.ids(excluded = setOf("a")))
        assertEquals(listOf("b"), p.ids(prefs = mapOf("a" to ChannelPrefEntity("a", hidden = true))))
    }

    @Test
    fun promotedStandbySurvivesEvenWhenNeitherEditedFeedIsAFavorite() {
        val p = projection(listOf("c"), ChannelGrouping.Edit.Merge("a", "b"))
        assertEquals(listOf("c"), p.ids())
        assertEquals(emptyList<String>(), p.ids(prefs = mapOf("c" to ChannelPrefEntity("c", hidden = true))))
    }

    @Test
    fun splitRestoresFavoriteInUserOrderAndStillRespectsProfileExclusions() {
        val p = projection(listOf("c", "d", "b"), ChannelGrouping.Edit.Split("b", "c"))
        assertEquals(listOf("c", "d", "b"), p.ids())
        assertEquals(listOf("d", "b"), p.ids(excluded = setOf("c")))
    }

    @Test
    fun unrelatedFavoritesNeedNoAdditionalChannelEntities() {
        val p = projection(listOf("d"), ChannelGrouping.Edit.Merge("a", "b"))
        assertEquals(listOf("d"), p.candidateIds(light))
        assertEquals(listOf("d"), p.ids())
    }
}
