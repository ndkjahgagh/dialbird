package com.dialbird.app.ui

import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ux.WorkCopyGroupingService
import com.dialbird.app.vod.VodDetailInfo
import java.security.MessageDigest

// Compare immutable snapshots by identity. No catalog walks on the UI thread.
private class FeedSnapshot(private val value: Any?) {
    override fun equals(other: Any?) = other is FeedSnapshot && other.value === value
    override fun hashCode() = System.identityHashCode(value)
}

internal fun episodeScope(state: MainUiState): List<Any?> = with(state) {
    listOf(
        activeProfile, effectiveParentRules, enabledModules, isProfileSelectionRequired, showOnDemandTab,
        plex.sessionRevision, plex.accountScope, plex.serverMachineId, plex.activeHomeUserUuid,
        plex.homeSessionLocked, plex.isConfigured, jellyfin.sessionRevision, jellyfin.serverId,
        jellyfin.serverUrl, jellyfin.userId, jellyfin.enabled, jellyfin.isConfigured,
        iptvVodEnabled, FeedSnapshot(sources), catalogRevision, singlePlayer.isSinglePlayerOpen,
        plex.isLoadingHome, FeedSnapshot(plex.hubs), FeedSnapshot(plex.detailChildren),
        jellyfin.isLoadingHome, FeedSnapshot(jellyfin.latestItems), FeedSnapshot(jellyfin.resumeItems),
        FeedSnapshot(jellyfin.nextUpItems), FeedSnapshot(jellyfin.detailEpisodes),
        FeedSnapshot(iptvVod.selectedDetail), FeedSnapshot(progressByKey),
    )
}

/** An exact provider item is kept only for the lifetime of this Home feed. */
internal class HomeEpisode(
    val series: String,
    val title: String,
    val source: String,
    val season: Int,
    val number: Int,
    val watchedAt: Long,
    val externalIds: Map<String, String>,
    val nextUpCreatedAt: Long? = null,
    val play: (DialbirdStore) -> Unit,
) {
    val position: Long = (season.toLong() shl 32) or number.toLong()
    val key: String get() = "$series:$position"
}

/**
 * Local snapshots only. A series must have both evidence of viewing and an observed
 * catalog before we can label a later episode new. Do not interpret Next Up advancing,
 * an episode being renumbered downwards, or a provider sorting its feed as an addition.
 */
internal object NewEpisodeDiscovery {
    private const val MAX_ROWS = 512
    private const val MAX_SERIES = 64
    private const val MAX_PENDING = 12

    private fun digest(vararg parts: String): String =
        MessageDigest.getInstance("SHA-256").digest(parts.joinToString("\u0000").toByteArray()).toHexString()

    // No media names, server URLs, session tokens or playable stream data in preferences.
    private data class Baseline(val highest: Long, val watchedAt: Long, val observedAt: Long, val pending: List<Long>) {
        fun encode() = (listOf(highest, watchedAt, observedAt) + pending).joinToString(",")
    }

    private fun read(raw: String): Map<String, Baseline> = buildMap {
        for (line in raw.lineSequence().take(MAX_SERIES)) {
            val fields = line.substringAfter(':').split(',').mapNotNull { it.toLongOrNull() }
            if (fields.size >= 3 && fields[0] > 0 && fields[1] > 0 && fields[2] > 0) {
                put(line.substringBefore(':'), Baseline(fields[0], fields[1], fields[2], fields.drop(3).take(MAX_PENDING)))
            }
        }
    }

    @Synchronized
    fun scan(
        state: MainUiState, prefs: PreferencesStore, cached: List<VodDetailInfo> = emptyList(),
        current: () -> Boolean = { true },
    ): List<HomeEpisode> {
        if (!current() || state.isProfileSelectionRequired || !DialbirdNavPolicy.canShowVodLibrary(state)) return emptyList()
        val prefKey = "home_episodes_v1_" + digest(state.activeProfile.id)
        val raw = prefs.getString(prefKey).orEmpty()
        val known = read(raw).toMutableMap()
        val cards = mutableListOf<HomeEpisode>()
        val now = System.currentTimeMillis()
        val rows = collect(state, cached)
        val watchedCopies = rows.filter { it.watchedAt > 0 }.flatMapTo(mutableSetOf()) { it.copyKeys() }
        for ((series, group) in rows.groupBy { it.series }) {
            val previous = known[series]
            val lastWatch = maxOf(previous?.watchedAt ?: 0L, group.maxOf { it.watchedAt })
            if (lastWatch <= 0) continue
            val highest = maxOf(previous?.highest ?: 0L, group.maxOf { it.position })
            val started = group.filter { it.watchedAt > 0 || it.copyKeys().any(watchedCopies::contains) }
                .mapTo(mutableSetOf()) { it.position }
            val pending = previous?.pending.orEmpty().toMutableSet()
            if (previous != null) {
                for (item in group) {
                    if (item.position <= previous.highest) continue
                    // Next Up can advance through a long back catalog. Require a library
                    // addition after our first observation, even when its episode number rises.
                    if (item.nextUpCreatedAt != null && item.nextUpCreatedAt <= previous.observedAt) continue
                    pending.add(item.position)
                }
            }
            pending.removeAll(started)
            val retained = pending.sortedDescending().take(MAX_PENDING)
            known[series] = Baseline(highest, lastWatch, previous?.observedAt ?: now, retained)
            // Keep a single playable card for each new coordinate, even if several hubs mention it.
            cards += group.distinctBy { it.position }.filter { it.position in retained }
        }
        val recent = known.entries.sortedWith(compareByDescending<Map.Entry<String, Baseline>> { it.value.watchedAt }
            .thenBy { it.key }).take(MAX_SERIES)
        val encoded = recent.joinToString("\n") { it.key + ":" + it.value.encode() }
        if (!current()) return emptyList()
        if (encoded != raw) prefs.edit { putString(prefKey, encoded) }
        val displayed = mutableSetOf<String>()
        return cards.sortedWith(compareByDescending<HomeEpisode> { known[it.series]?.watchedAt }
            .thenBy { it.series }.thenBy { it.position })
            .filter {
                val ids = it.copyKeys()
                if (ids.any(displayed::contains)) false else {
                    displayed.addAll(ids)
                    true
                }
            }.take(MAX_PENDING)
    }

    private fun HomeEpisode.copyKeys() = externalIds.map { (key, id) -> "$key:$id:$position" }

    private fun collect(state: MainUiState, cached: List<VodDetailInfo>): List<HomeEpisode> = buildList {
        val profile = state.activeProfile
        val rules = state.effectiveParentRules
        fun allowed(title: String, category: String, rating: String, adult: Boolean = false): Boolean =
            title.isNotBlank() && ParentalGate.allowsVodItem(category, rules, rating, adult) &&
                ProfileController.allowsVodCategory(category, profile) &&
                !(rules.restricted && rules.blockAdult && ParentalGate.isAdultCategory(title))

        val px = state.plex
        if (state.enabledModules.plex && px.isConfigured && !px.homeSessionLocked && !px.isLoadingHome &&
            px.serverMachineId.isNotBlank() && (profile.plexHomeUserUuid.isNullOrBlank() ||
                profile.plexHomeUserUuid.equals(px.activeHomeUserUuid, ignoreCase = true))) {
            val owner = digest("plex", px.serverMachineId, px.accountScope.orEmpty(), px.activeHomeUserUuid)
            val items = px.hubs.asSequence().take(32).flatMap { it.items.asSequence() }.take(MAX_ROWS) +
                px.detailChildren.asSequence().take(MAX_ROWS)
            for (item in items) {
                if (!item.type.equals("episode", true) || item.grandparentRatingKey.isBlank() || item.ratingKey.isBlank()) continue
                val season = item.parentIndex?.takeIf { it > 0 } ?: continue
                val number = item.index?.takeIf { it > 0 } ?: continue
                if (!allowed(item.grandparentTitle, item.librarySectionTitle, item.contentRating)) continue
                val watched = if (item.viewCount > 0 || item.viewOffsetMs > 0 || item.lastViewedAt > 0)
                    (item.lastViewedAt * 1000L).coerceAtLeast(1L) else 0L
                add(HomeEpisode(digest(owner, item.grandparentRatingKey), item.grandparentTitle, "Plex",
                    season, number, watched, WorkCopyGroupingService.extractReliableExternalIds(item.guid)) {
                    it.openPlexPlayback(item)
                })
            }
        }

        val jf = state.jellyfin
        if (state.enabledModules.jellyfin && jf.enabled && jf.isConfigured && !jf.isLoadingHome &&
            jf.userId.isNotBlank() && (jf.serverId.isNotBlank() || jf.serverUrl.isNotBlank())) {
            val owner = digest("jellyfin", jf.serverId.ifBlank { jf.serverUrl }, jf.userId)
            val nextUp = jf.nextUpItems.take(64).associateBy { it.id }
            val items = jf.resumeItems.asSequence().take(64) + jf.latestItems.asSequence().take(MAX_ROWS) +
                jf.detailEpisodes.asSequence().take(MAX_ROWS) + nextUp.values.asSequence()
            for (item in items) {
                if (!item.type.equals("Episode", true) || item.seriesId.isBlank() || item.id.isBlank()) continue
                val season = item.seasonNumber?.takeIf { it > 0 } ?: continue
                val number = item.episodeNumber?.takeIf { it > 0 } ?: continue
                if (!allowed(item.seriesName, item.libraryViewName, item.officialRating)) continue
                val watched = if (item.played || item.resumePositionMs > 0 || item.lastPlayedEpochMs > 0)
                    item.lastPlayedEpochMs.coerceAtLeast(1L) else 0L
                add(HomeEpisode(digest(owner, item.seriesId), item.seriesName, "Jellyfin", season, number,
                    watched, WorkCopyGroupingService.normalizeReliableExternalIds(item.providerIds),
                    nextUpCreatedAt = nextUp[item.id]?.dateCreatedEpochMs) {
                    it.openJellyfinPlayback(item)
                })
            }
        }

        if (state.enabledModules.iptvVod && state.iptvVodEnabled) {
            val sources = state.vodCapableSources.associateBy { it.id }
            val details = listOfNotNull(state.iptvVod.selectedDetail) + cached.take(16)
            for (detail in details.distinctBy { it.item.sourceId to it.item.id }) {
                val item = detail.item
                val source = sources[item.sourceId] ?: continue
                if (item.id.isBlank() || !allowed(item.title, item.categoryName, item.rating, item.isAdult)) continue
                val series = digest("iptv", source.id, item.providerItemId.ifBlank { item.savedItemId })
                // Ignore oversized partial samples. A reordered page must not appear to extend the series.
                if (detail.seasons.size > 100 || detail.seasons.values.sumOf { it.size.toLong() } > MAX_ROWS) continue
                for (episode in detail.seasons.values.asSequence().flatten()) {
                    if (episode.seasonNumber <= 0 || episode.episodeNumber <= 0 || episode.id.isBlank()) continue
                    val key = PlaybackProgressEntity.buildKey("iptv_vod", episode.id)
                    val watched = state.progressByKey[key]?.takeIf { it.profileId == profile.id && it.positionMs > 0 }
                    add(HomeEpisode(series, item.title, source.name, episode.seasonNumber, episode.episodeNumber,
                        watched?.updatedAtEpochMs ?: 0L, emptyMap()) { it.openIptvVodPlayback(item, episode) })
                }
            }
        }
    }
}
