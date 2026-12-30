package com.dialbird.app.vod

// Watchlist, downloads and resume keys predate the playlist ownership tag.
// Only remove the tag from the exact M3U format, never from a provider ID.
private val taggedM3uId = Regex("""m3u_(?:vod|ep)_[0-9a-fA-F]{16}:[0-9a-fA-F]{16}""")

fun savedVodItemId(id: String): String =
    if (id.startsWith("m3u_") && taggedM3uId.matches(id)) id.substringBefore(':') else id

enum class VodKind {
    MOVIE,
    SERIES,
}

data class VodCategory(
    val id: String,
    val name: String,
    val kind: VodKind,
    val isAdult: Boolean = false,
)

data class VodCatalogItem(
    val id: String,
    val sourceId: String,
    val kind: VodKind,
    val title: String,
    val categoryId: String,
    val categoryName: String,
    val posterUrl: String = "",
    val rating: String = "",
    val year: String = "",
    val addedEpochSec: Long = 0L,
    val streamRef: String = "",
    val containerExt: String = "mp4",
    val streamUserAgent: String = "",
    val streamReferer: String = "",
    val stalkerCmd: String = "",
    val providerItemId: String = "",
    /** M3U per-entry request headers (`Cookie`, `Origin`) in `StoredStreamHeaders` form (in-memory only, like `streamReferer`). */
    val streamHeadersRef: String = "",
    /** Provider-declared adult flag (e.g. Xtream `is_adult=1`), enforced by Parental Controls independently of category/title keywords. */
    val isAdult: Boolean = false,
) {
    val savedItemId: String get() = savedVodItemId(id)

    override fun toString(): String =
        "VodCatalogItem(id=$id, sourceId=$sourceId, kind=$kind, title=$title, categoryId=$categoryId, " +
            "categoryName=$categoryName, posterUrl=$posterUrl, rating=$rating, year=$year, " +
            "addedEpochSec=$addedEpochSec, streamRef=${if (streamRef.isNotEmpty()) "[redacted]" else ""}, " +
            "containerExt=$containerExt, streamUserAgent=$streamUserAgent, " +
            "streamReferer=${if (streamReferer.isNotEmpty()) "[redacted]" else ""}, " +
            "stalkerCmd=${if (stalkerCmd.isNotEmpty()) "[redacted]" else ""}, " +
            "providerItemId=$providerItemId, " +
            "streamHeadersRef=${if (streamHeadersRef.isNotEmpty()) "[redacted]" else ""}, " +
            "isAdult=$isAdult)"
}

data class VodEpisodeItem(
    val id: String,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val title: String,
    val overview: String = "",
    val durationSec: Int = 0,
    val posterUrl: String = "",
    val streamRef: String = "",
    val containerExt: String = "mp4",
    val streamUserAgent: String = "",
    val streamReferer: String = "",
    val stalkerCmd: String = "",
    val stalkerSeriesNum: String = "",
    /** M3U per-entry request headers (`Cookie`, `Origin`) in `StoredStreamHeaders` form (in-memory only, like `streamReferer`). */
    val streamHeadersRef: String = "",
) {
    val savedItemId: String get() = savedVodItemId(id)

    override fun toString(): String =
        "VodEpisodeItem(id=$id, seasonNumber=$seasonNumber, episodeNumber=$episodeNumber, title=$title, " +
            "overview=$overview, durationSec=$durationSec, posterUrl=$posterUrl, " +
            "streamRef=${if (streamRef.isNotEmpty()) "[redacted]" else ""}, " +
            "containerExt=$containerExt, streamUserAgent=$streamUserAgent, " +
            "streamReferer=${if (streamReferer.isNotEmpty()) "[redacted]" else ""}, " +
            "stalkerCmd=${if (stalkerCmd.isNotEmpty()) "[redacted]" else ""}, " +
            "stalkerSeriesNum=$stalkerSeriesNum, " +
            "streamHeadersRef=${if (streamHeadersRef.isNotEmpty()) "[redacted]" else ""})"
}

data class VodDetailInfo(
    val item: VodCatalogItem,
    val plot: String = "",
    val genre: String = "",
    val director: String = "",
    val cast: String = "",
    val durationSec: Int = 0,
    val backdropUrl: String = "",
    val seasons: Map<Int, List<VodEpisodeItem>> = emptyMap(),
)

data class VodCategoryPageResult(
    val items: List<VodCatalogItem>,
    val hasMore: Boolean = false,
    val truncated: Boolean = false,
    val rowsConsumed: Long = 0,
    val firstProviderId: String = "",
)

data class M3uVodCatalog(
    val movieCategories: List<VodCategory>,
    val seriesCategories: List<VodCategory>,
    val moviesByCategory: Map<String, List<VodCatalogItem>>,
    val seriesByCategory: Map<String, List<VodCatalogItem>>,
    val seriesEpisodesById: Map<String, Map<Int, List<VodEpisodeItem>>>,
    val totalItemCount: Int,
    val truncated: Boolean,
)
