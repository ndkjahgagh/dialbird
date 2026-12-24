package com.dialbird.app.tvhome

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DedupRow
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.mapping.CatalogSortPolicy
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.CountryFilterConfig

/** The launcher's cold path has no foreground catalog. Hydrate only the rows needed for grouping. */
internal class TvHomeFavoriteProjection(
    private val favoriteIds: List<String>,
    private val grouping: ChannelGrouping,
) {
    fun candidateIds(rows: List<DedupRow>): List<String> {
        if (grouping.isEmpty || favoriteIds.isEmpty()) return favoriteIds
        val favorites = favoriteIds.toHashSet()
        val affectedKeys = rows.asSequence()
            .filter { grouping.isManaged(it.channelId) && it.canonicalKey.isNotBlank() }
            .map { it.canonicalKey }.toSet()
        // A favorite may be an automatic standby in the original group of a moved winner.
        if (rows.none { it.channelId in favorites && (it.canonicalKey in affectedKeys || grouping.isManaged(it.channelId)) }) {
            return favoriteIds
        }
        return rows.asSequence()
            .filter { it.channelId in favorites || grouping.isManaged(it.channelId) || it.canonicalKey in affectedKeys }
            .map { it.channelId }.toList()
    }

    /** Only rows permitted by the active profile and external parental gate may participate. */
    fun visibleFavorites(
        permitted: List<ChannelEntity>,
        sources: List<PlaylistSourceEntity>,
        groupPrefs: Map<String, GroupPrefEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        countryFilter: CountryFilterConfig,
    ): List<ChannelEntity> {
        val (visible, _) = CatalogSortPolicy.filterAndSortVisible(
            allEnabled = grouping.project(permitted, sources),
            hiddenGroups = groupPrefs.values.filter { it.hidden }.map { it.groupKey }.toSet(),
            groupPrefs = groupPrefs,
            channelPrefs = channelPrefs,
            countryFilter = countryFilter,
            sourceTypeBySourceId = sources.associate { it.id to it.sourceType },
            sourcePriorityById = sources.associate { it.id to it.priority },
            favoriteChannelIds = favoriteIds.toSet(),
        )
        // A non-favorite can change the winner but must never become a launcher tile.
        val byId = visible.associateBy { it.channelId }
        return favoriteIds.mapNotNull { byId[it] }
    }
}
