package com.dialbird.app.jellyfin

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class JellyfinPublicSystemInfo(
    @SerialName("ServerName") val serverName: String = "",
    @SerialName("Id") val id: String = "",
    @SerialName("Version") val version: String = "",
)

@Serializable
data class JellyfinAuthUser(
    @SerialName("Id") val id: String = "",
    @SerialName("Name") val name: String = "",
)

@Serializable
data class JellyfinAuthResult(
    @SerialName("User") val user: JellyfinAuthUser = JellyfinAuthUser(),
    @SerialName("AccessToken") val accessToken: String = "",
    @SerialName("ServerId") val serverId: String = "",
)

@Serializable
data class JellyfinQuickConnectState(
    @SerialName("Secret") val secret: String = "",
    @SerialName("Code") val code: String = "",
    @SerialName("Authenticated") val authenticated: Boolean = false,
)

data class JellyfinLibraryView(
    val id: String,
    val name: String,
    val collectionType: String = "",
    val imageTag: String = "",
)

data class JellyfinItem(
    val id: String,
    val name: String,
    val type: String, // "Movie", "Series", "Season", "Episode"
    val overview: String = "",
    val productionYear: Int? = null,
    val communityRating: Float? = null,
    val officialRating: String = "",
    val runTimeTicks: Long = 0L,
    val playbackPositionTicks: Long = 0L,
    val played: Boolean = false,
    val primaryImageTag: String = "",
    val primaryImageItemId: String = "",
    val primaryImageType: String = "Primary",
    val backdropImageTag: String = "",
    val seriesId: String = "",
    val seriesName: String = "",
    val seasonId: String = "",
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val genres: List<String> = emptyList(),
    val libraryViewName: String = "",
) {
    val durationMs: Long get() = if (runTimeTicks > 0L) runTimeTicks / 10_000L else 0L
    val resumePositionMs: Long get() = if (playbackPositionTicks > 0L) playbackPositionTicks / 10_000L else 0L
}

data class JellyfinExternalSubtitle(
    val index: Int,
    val language: String = "",
    val displayTitle: String = "",
    val codec: String = "",
    val mimeType: String = "",
    val deliveryUrl: String = "",
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
)

data class JellyfinPlaybackPlan(
    val itemId: String,
    val mediaSourceId: String,
    val playSessionId: String,
    val directPlayUrl: String,
    val transcodeHlsUrl: String? = null,
    val externalSubtitles: List<JellyfinExternalSubtitle> = emptyList(),
    val supportsDirectPlay: Boolean = true,
    val container: String = "",
    val bitrateBps: Int = 0,
    val allowPrivateLan: Boolean = false,
    val authHeaderValue: String = "",
)

data class JellyfinItemsPage(
    val items: List<JellyfinItem>,
    val rawRowCount: Int,
    val totalRecordCount: Int,
)

data class JellyfinHomeFeed(
    val views: List<JellyfinLibraryView> = emptyList(),
    val resumeItems: List<JellyfinItem> = emptyList(),
    val nextUpItems: List<JellyfinItem> = emptyList(),
    val latestItems: List<JellyfinItem> = emptyList(),
)
