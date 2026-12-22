package com.dialbird.app.plex

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

private const val HISTORY_LIMIT = 24
private const val MAX_PARALLEL_SECTIONS = 3
private const val HISTORY_TIMEOUT_MS = 4_000L

/**
 * Recent distinct titles for the active Plex Home user. Query only that user's
 * permitted libraries. The server-wide session log can include other viewers.
 * A slow or unavailable library must not hide results from the other sections.
 */
suspend fun PlexClient.fetchWatchHistory(
    baseUrl: String,
    token: String,
    clientIdentifier: String,
    sections: List<PlexLibrarySection>,
): List<PlexMediaItem> {
    val base = PlexClient.normalizeServerBaseUrl(baseUrl)
    return collectWatchHistory(sections) { section ->
        fetchSectionPage(
            base, token, clientIdentifier, section.key,
            start = 0, size = HISTORY_LIMIT, sort = "lastViewedAt:desc",
            typeFilter = if (section.type == "movie") 1 else 4,
        )
    }
}

internal suspend fun collectWatchHistory(
    sections: List<PlexLibrarySection>,
    fetch: suspend (PlexLibrarySection) -> List<PlexMediaItem>,
): List<PlexMediaItem> = coroutineScope {
    val permits = Semaphore(MAX_PARALLEL_SECTIONS)
    sections.filter { it.key.isNotBlank() && it.type in setOf("movie", "show") }
        .distinctBy { it.key }
        .map { section ->
            async {
                permits.withPermit {
                    withTimeoutOrNull(HISTORY_TIMEOUT_MS) {
                        val movies = section.type == "movie"
                        val items = try {
                            fetch(section)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Exception) {
                            return@withTimeoutOrNull emptyList()
                        }
                        val expected = if (movies) "movie" else "episode"
                        items.mapNotNull { item ->
                            if (item.type != expected || item.viewCount <= 0 || item.lastViewedAt <= 0L) return@mapNotNull null
                            if (item.librarySectionId.isNotBlank() && item.librarySectionId != section.key) return@mapNotNull null
                            item.copy(librarySectionId = section.key, librarySectionTitle = section.title)
                        }
                    }.orEmpty()
                }
            }
        }.awaitAll().flatten()
        .sortedByDescending { it.lastViewedAt }
        .distinctBy { it.ratingKey }
        .take(HISTORY_LIMIT)
}
