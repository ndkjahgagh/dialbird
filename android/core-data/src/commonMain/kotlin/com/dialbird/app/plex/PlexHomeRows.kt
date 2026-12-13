package com.dialbird.app.plex

const val PLEX_CONTINUE_WATCHING_HUB_ID = "dialbird.continueWatching"
const val PLEX_WATCH_HISTORY_HUB_ID = "dialbird.watchHistory"

/** Merge already-visible Plex home items. History can reorder recommendations, never create one. */
fun buildPlexHomeRows(hubs: List<PlexHub>, history: List<PlexMediaItem>): List<PlexHub> {
    val candidates = mutableListOf<PlexMediaItem>()
    val viewed = history.toMutableList()
    val other = linkedMapOf<String, PlexHub>()
    for (hub in hubs) {
        if (hub.items.isEmpty()) continue
        when (hub.homeRowId()) {
            PLEX_CONTINUE_WATCHING_HUB_ID -> candidates.addAll(hub.items)
            PLEX_WATCH_HISTORY_HUB_ID -> viewed.addAll(hub.items)
            else -> {
                val key = hub.hubIdentifier.ifBlank { hub.title }
                val previous = other[key]
                other[key] = if (previous == null) hub else previous.copy(
                    items = (previous.items + hub.items).distinctBy { it.ratingKey },
                )
            }
        }
    }

    // History represents individual titles/episodes, even for multiple episodes of a series.
    val watched = viewed.sortedByDescending { it.lastViewedAt }.distinctBy { it.ratingKey }
    val latest = mutableMapOf<String, Long>()
    for (item in watched) {
        latest.getOrPut(item.seriesOrItemKey()) { item.lastViewedAt }
    }

    // groupBy and stable sorting retain the first server position when timestamps tie.
    val continuing = candidates.groupBy { it.seriesOrItemKey() }.mapNotNull { (key, group) ->
        val best = group.filterNot { it.isWatched || (it.durationMs > 0 && it.viewOffsetMs >= it.durationMs) }
            .maxWithOrNull(compareBy<PlexMediaItem> { it.viewOffsetMs > 0 }.thenBy { it.lastViewedAt })
            ?: return@mapNotNull null
        val activity = maxOf(latest[key] ?: 0L, group.maxOf { it.lastViewedAt })
        best to activity
    }.sortedByDescending { it.second }.map { it.first }.distinctBy { it.ratingKey }

    return buildList {
        if (continuing.isNotEmpty()) {
            add(PlexHub(PLEX_CONTINUE_WATCHING_HUB_ID, "Continue Watching", type = "mixed", items = continuing))
        }
        if (watched.isNotEmpty()) {
            add(PlexHub(PLEX_WATCH_HISTORY_HUB_ID, "Watch History", type = "mixed", items = watched))
        }
        addAll(other.values)
    }
}

private val continueId = Regex(
    """(?:^|[.:/_-])(?:continue(?:[ ._-]?watching)?|on[ ._-]?deck|in[ ._-]?progress)(?:$|[.:/_-])""",
    RegexOption.IGNORE_CASE,
)
private val historyId = Regex(
    """(?:^|[.:/_-])(?:watch[ ._-]?history|recently[ ._-]?(?:watched|viewed))(?:$|[.:/_-])""",
    RegexOption.IGNORE_CASE,
)

private fun PlexHub.homeRowId(): String? = when {
    continueId.containsMatchIn(hubIdentifier) -> PLEX_CONTINUE_WATCHING_HUB_ID
    historyId.containsMatchIn(hubIdentifier) -> PLEX_WATCH_HISTORY_HUB_ID
    else -> when (title.trim().lowercase()) {
        "continue watching", "on deck", "in progress", "in-progress" -> PLEX_CONTINUE_WATCHING_HUB_ID
        "watch history", "recently watched", "recently viewed" -> PLEX_WATCH_HISTORY_HUB_ID
        else -> null
    }
}

private fun PlexMediaItem.seriesOrItemKey(): String {
    val id = when (type) {
        "episode" -> grandparentRatingKey
        "season" -> parentRatingKey
        "show" -> ratingKey
        else -> return "item:$ratingKey"
    }
    if (id.isNotBlank()) return "series:$id"
    val series = if (type == "episode") grandparentTitle else parentTitle
    if (series.isNotBlank()) return "series-title:$librarySectionId:${series.trim().lowercase()}"
    return "item:$ratingKey"
}
