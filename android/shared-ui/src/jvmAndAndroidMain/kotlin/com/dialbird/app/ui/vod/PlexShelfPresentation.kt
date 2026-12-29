package com.dialbird.app.ui.vod

import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PLEX_WATCH_HISTORY_HUB_ID
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.vm.UxPersonalizationAndDiagnosticsController

internal enum class PlexShelfKind(val key: String) {
    CONTINUE("plex_cw"),
    HISTORY("plex_history"),
    RECENT("plex_rec"),
}

internal data class PlexHomeShelf(val kind: PlexShelfKind, val items: List<PlexMediaItem>) {
    fun cardKey(item: PlexMediaItem): String = "${kind.key}:${item.ratingKey}"
}

/** The merged rows are authoritative. A history entry with an offset is not a resume suggestion. */
internal fun plexHomeShelves(
    hubs: List<PlexHub>,
    allowed: (PlexMediaItem) -> Boolean,
): List<PlexHomeShelf> {
    val continuing = hubs.firstOrNull { it.hubIdentifier == PLEX_CONTINUE_WATCHING_HUB_ID }?.items.orEmpty()
    val history = hubs.firstOrNull { it.hubIdentifier == PLEX_WATCH_HISTORY_HUB_ID }?.items.orEmpty()
    val library = hubs.filterNot { it.isViewingActivity() }
    val recent = library.filter {
        it.hubIdentifier.contains("recent", true) || it.hubIdentifier.contains("added", true) ||
            it.title.contains("recent", true)
    }.flatMap { it.items }.ifEmpty {
        // Some servers expose only generic library rows. Never source these from personal activity.
        val activityKeys = (continuing + history).mapTo(HashSet()) { it.ratingKey }
        library.flatMap { it.items }.filterNot { it.ratingKey in activityKeys }
    }
    return buildList {
        fun addShelf(kind: PlexShelfKind, items: List<PlexMediaItem>) {
            val visible = items.asSequence().filter(allowed).distinctBy { it.ratingKey }.take(12).toList()
            if (visible.isNotEmpty()) add(PlexHomeShelf(kind, visible))
        }
        addShelf(PlexShelfKind.CONTINUE, continuing)
        addShelf(PlexShelfKind.HISTORY, history)
        addShelf(PlexShelfKind.RECENT, recent)
    }
}

internal fun PlexHub.isViewingActivity(): Boolean =
    hubIdentifier == PLEX_CONTINUE_WATCHING_HUB_ID || hubIdentifier == PLEX_WATCH_HISTORY_HUB_ID

internal fun PlexMediaItem.shelfArtworkPath(landscape: Boolean): String {
    val poster = thumb.ifBlank { parentThumb }.ifBlank { grandparentThumb }
    if (!landscape) return poster
    // An episode thumb is the scene still. Movie thumbs are typically portrait posters.
    return if (type.equals("episode", true)) thumb.ifBlank { art }.ifBlank { poster }
    else art.ifBlank { poster }
}

internal fun PlexHub.shelfKey(): String = when {
    isViewingActivity() -> hubIdentifier
    else -> "library:${hubIdentifier.length}:$hubIdentifier:$title"
}

internal data class PlexEpisodeCaption(val title: String, val subtitle: String)

internal fun PlexMediaItem.hasResumePosition(thresholdPercent: Int): Boolean =
    viewOffsetMs >= 5_000L &&
        !UxPersonalizationAndDiagnosticsController.hasReachedWatchedThreshold(viewOffsetMs, durationMs, thresholdPercent)

internal fun PlexMediaItem.detailResumeMs(thresholdPercent: Int, startOver: Boolean = false): Long? =
    viewOffsetMs.takeIf { !startOver && hasResumePosition(thresholdPercent) }

internal const val PLEX_SUBTITLES_OFF = 0L

/** A lightweight listing can omit Media entirely. Only reject explicitly unavailable files. */
internal fun PlexMediaItem.isPlayableEpisode(): Boolean =
    type.equals("episode", true) && primaryPart?.let { it.accessible && it.exists } != false

/** Both lists come from the current profile's filtered Plex state. Never fetch an entire series here. */
internal fun plexDetailTarget(
    item: PlexMediaItem,
    children: List<PlexMediaItem>,
    continuing: List<PlexMediaItem>,
    threshold: Int,
): PlexMediaItem? {
    val isShow = item.type.equals("show", true)
    if (!isShow && !item.type.equals("season", true)) {
        return item.takeIf { it.type.equals("movie", true) || it.isPlayableEpisode() }
    }
    val episodes = children.filter { it.isPlayableEpisode() }
    fun unfinished(ep: PlexMediaItem): Boolean =
        !ep.isWatched && !UxPersonalizationAndDiagnosticsController.hasReachedWatchedThreshold(
            ep.viewOffsetMs, ep.durationMs, threshold,
        )
    val suggestions = continuing.asSequence().filter {
        it.isPlayableEpisode() && item.ratingKey.isNotBlank() &&
            (if (isShow) it.grandparentRatingKey else it.parentRatingKey) == item.ratingKey
    }
    if (episodes.isEmpty()) {
        // A show normally lists seasons. Only trust a suggestion from a visible season.
        return suggestions.firstOrNull { ep ->
            isShow && unfinished(ep) && children.any {
                it.type.equals("season", true) && it.ratingKey == ep.parentRatingKey
            }
        }
    }
    return episodes.filter { it.hasResumePosition(threshold) }.maxByOrNull { it.lastViewedAt }
        ?: suggestions.firstNotNullOfOrNull { suggested ->
            episodes.firstOrNull { it.ratingKey == suggested.ratingKey && unfinished(it) }
        }
        ?: episodes.firstOrNull(::unfinished)
        ?: episodes.first()
}

/** Null requests the next page. A negative position means an exhausted empty index. */
internal fun plexCollectionRestorePosition(
    visible: List<PlexMediaItem>,
    ratingKey: String,
    hasMore: Boolean,
    nextOffset: Int,
    lastRequestedOffset: Int,
): Int? {
    val position = visible.indexOfFirst { it.ratingKey == ratingKey }
    if (position >= 0) return position
    if (hasMore && nextOffset > lastRequestedOffset) return null
    return if (visible.isEmpty()) -1 else 0
}

/** Skip at most two filtered pages automatically. Further pages stay reachable by explicit action. */
internal fun shouldAdvancePlexGrid(
    visibleCount: Int,
    hasMore: Boolean,
    nextOffset: Int,
    loading: Boolean,
    failed: Boolean,
    autoPages: Int,
): Boolean = visibleCount == 0 && hasMore && nextOffset > 0 && !loading && !failed && autoPages < 2

/** Put the coordinates before the episode name so they survive single-line truncation. */
internal fun PlexMediaItem.episodeCaption(isRtl: Boolean = false): PlexEpisodeCaption? {
    if (!type.equals("episode", ignoreCase = true)) return null
    val series = grandparentTitle.trim()
    val rawLabel = buildString {
        parentIndex?.let { append('S').append(it) }
        index?.let { append('E').append(it) }
    }
    val label = LocaleFormatters.isolateLtr(rawLabel, isRtl)
    val episode = title.takeIf { series.isNotEmpty() && it.isNotBlank() && it != series }
    return PlexEpisodeCaption(
        title = series.ifBlank { title },
        subtitle = listOfNotNull(label.takeIf { it.isNotEmpty() }, episode).joinToString(" · "),
    )
}
