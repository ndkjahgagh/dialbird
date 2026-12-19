package com.dialbird.app.ui.guide

import com.dialbird.app.DialbirdStore
import com.dialbird.app.EpgSearchResult
import com.dialbird.app.LiveNowSearchHit
import com.dialbird.app.LiveSearchMatchKind
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class GuideSearchTab { CHANNELS, PROGRAMS, LIBRARY }

/** Explicit search lifecycle state so provider/DB errors never masquerade as loading or empty results (S01). */
internal sealed interface GuideSearchOutcome<out T> {
    data object Loading : GuideSearchOutcome<Nothing>
    data class Success<T>(val items: List<T>) : GuideSearchOutcome<T>
    data class Error(val message: String? = null) : GuideSearchOutcome<Nothing>
}

internal val <T> GuideSearchOutcome<T>.itemsOrNull: List<T>?
    get() = (this as? GuideSearchOutcome.Success<T>)?.items

/** Single filtered, deduplicated program result set driving tab counts, auto-tab selection, and rows (S02). */
internal data class FilteredGuideProgramSearch(
    val liveNowResults: List<LiveNowSearchHit>,
    val upcomingResults: List<EpgSearchResult>,
) {
    val totalCount: Int get() = liveNowResults.size + upcomingResults.size
    val isEmpty: Boolean get() = totalCount == 0
}

internal fun buildFilteredGuideProgramSearch(
    isSavedPreset: Boolean,
    programHits: List<EpgSearchResult>,
    liveNowHits: List<LiveNowSearchHit>,
): FilteredGuideProgramSearch {
    val liveFiltered = if (isSavedPreset) {
        emptyList()
    } else {
        liveNowHits
            .asSequence()
            .filter { it.matchKind != LiveSearchMatchKind.CHANNEL_NAME }
            .distinctBy { hit -> hit.channel.channelId to hit.program?.startEpochSec }
            .toList()
    }
    val liveAirings = liveFiltered
        .mapNotNull { hit -> hit.program?.let { hit.channel.channelId to it.startEpochSec } }
        .toHashSet()
    val upcomingFiltered = programHits
        .asSequence()
        .distinctBy { hit -> hit.channel.channelId to hit.program.startEpochSec }
        .filterNot { hit -> (hit.channel.channelId to hit.program.startEpochSec) in liveAirings }
        .toList()
    return FilteredGuideProgramSearch(
        liveNowResults = liveFiltered,
        upcomingResults = upcomingFiltered,
    )
}

/** Stable IDs survive a reorder. Missing items fall back to the nearest surviving row. */
internal class GuideSearchPositions {
    private val anchors = mutableMapOf<GuideSearchTab, Pair<String, Int>>()

    fun focused(tab: GuideSearchTab, keys: List<String>, key: String) {
        val index = keys.indexOf(key)
        if (index >= 0) anchors[tab] = key to index
    }

    fun target(tab: GuideSearchTab, keys: List<String>, delta: Int = 0): Int? {
        if (keys.isEmpty()) return null
        val anchor = anchors[tab]
        val current = if (anchor == null) 0 else keys.indexOf(anchor.first).takeIf { it >= 0 }
            ?: anchor.second.coerceAtMost(keys.lastIndex)
        return (current + delta).coerceIn(0, keys.lastIndex)
    }
}

internal suspend fun <T> guideSearchOutcome(search: suspend () -> List<T>): GuideSearchOutcome<T> {
    val outcome = try {
        GuideSearchOutcome.Success(search())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        GuideSearchOutcome.Error(e.message)
    }
    currentCoroutineContext().ensureActive()
    return outcome
}

internal suspend fun <T> guideSearchHits(search: suspend () -> List<T>): List<T> =
    when (val outcome = guideSearchOutcome(search)) {
        is GuideSearchOutcome.Success -> outcome.items
        is GuideSearchOutcome.Error -> emptyList()
        GuideSearchOutcome.Loading -> emptyList()
    }

internal class GuideLibraryHit(
    val key: String,
    val title: String,
    val provider: String,
    val open: (DialbirdStore) -> Unit,
)

/** No provider requests or changes to the user's current library query. */
internal suspend fun searchGuideLibrary(state: MainUiState, query: String): List<GuideLibraryHit> =
    withContext(Dispatchers.Default) {
        val rules = state.effectiveParentRules
        val profile = state.activeProfile
        if (!state.showOnDemandTab || state.isProfilePickerVisible || state.isProfileSelectionRequired ||
            query.isBlank() || (rules.restricted && rules.lockReplays)
        ) return@withContext emptyList()
        val words = query.trim().split(Regex("\\s+"))
        val hits = linkedMapOf<String, GuideLibraryHit>()
        fun matches(title: String, category: String, rating: String): Boolean {
            ensureActive()
            if (words.any { !title.contains(it, ignoreCase = true) }) return false
            // The guide cannot fetch missing parent metadata to authorize an episode.
            if (rules.restricted && (category.isBlank() || rating.isBlank())) return false
            return ParentalGate.allowsVodCategory(category, rules, rating) &&
                ProfileController.allowsVodCategory(category, profile)
        }

        val iptv = state.iptvVod
        if (state.enabledModules.iptvVod && state.iptvVodEnabled &&
            state.vodCapableSources.any { it.id == iptv.selectedSourceId }
        ) {
            for (item in iptv.items) {
                if (item.sourceId != iptv.selectedSourceId || item.id.isBlank() ||
                    !matches(item.title, item.categoryName, item.rating)
                ) continue
                val key = "iptv:${item.sourceId}:${item.kind}:${item.id}"
                hits[key] = GuideLibraryHit(key, item.title, "IPTV") { store ->
                    if (store.uiState.value.selectedOnDemandSourceKey != item.sourceId) store.selectOnDemandSource(item.sourceId)
                    store.selectSection(NavSection.VOD_LIBRARY)
                    store.openIptvVodDetail(item)
                }
            }
        }
        val plex = state.plex
        val bound = profile.plexHomeUserUuid?.trim().orEmpty()
        if (state.enabledModules.plex && plex.isConfigured && !plex.homeSessionLocked &&
            (bound.isEmpty() || plex.activeHomeUserUuid.equals(bound, ignoreCase = true))
        ) {
            val titles = plex.sectionItems.asSequence() + plex.searchResults.asSequence() +
                plex.hubs.asSequence().flatMap { it.items.asSequence() }
            for (item in titles) {
                if (item.ratingKey.isBlank() || !matches(item.title, item.librarySectionTitle, item.contentRating)) continue
                val key = "plex:${item.ratingKey}"
                hits[key] = GuideLibraryHit(key, item.title, "Plex") { store ->
                    store.selectOnDemandSource("plex")
                    store.selectSection(NavSection.VOD_LIBRARY)
                    store.openPlexItemDetail(item)
                }
            }
        }
        val jf = state.jellyfin
        if (state.enabledModules.jellyfin && jf.enabled && jf.isConfigured) {
            val titles = jf.browseItems.asSequence() + jf.latestItems.asSequence() +
                jf.resumeItems.asSequence() + jf.nextUpItems.asSequence()
            for (item in titles) {
                if (item.id.isBlank() || !matches(item.name, item.libraryViewName, item.officialRating)) continue
                val key = "jf:${item.id}"
                hits[key] = GuideLibraryHit(key, item.name, "Jellyfin") { store ->
                    store.selectOnDemandSource("jellyfin")
                    store.selectSection(NavSection.VOD_LIBRARY)
                    store.openJellyfinDetail(item)
                }
            }
        }
        hits.values.toList()
    }
