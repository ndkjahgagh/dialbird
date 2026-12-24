package com.dialbird.app.vod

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
)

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
)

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
