package com.dialbird.app.jellyfin

import com.dialbird.app.player.ConversionEvidence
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
    /** F2: Owning item ID of [backdropImageTag] (own ID when present, else parent/series ID). */
    val backdropImageItemId: String = "",
    /** F2: Episode's own still image tag (`ImageTags.Primary` on an Episode) for wide cards and episode lists. */
    val episodeStillImageTag: String = "",
    /** F4: Unwatched child count reported by Jellyfin UserData for shows/seasons. */
    val unwatchedItemCount: Int? = null,
    val childCount: Int? = null,
    val seriesId: String = "",
    val seriesName: String = "",
    val seasonId: String = "",
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val genres: List<String> = emptyList(),
    val libraryViewName: String = "",
    val lastPlayedEpochMs: Long = 0L,
    val dateCreatedEpochMs: Long = 0L,
    val primaryMediaSourceId: String = "",
    /** G02: Normalized lowercase external provider IDs (e.g. "imdb", "tmdb", "tvdb"). */
    val providerIds: Map<String, String> = emptyMap(),
) {
    val durationMs: Long get() = if (runTimeTicks > 0L) runTimeTicks / 10_000L else 0L
    val resumePositionMs: Long get() = if (playbackPositionTicks > 0L) playbackPositionTicks / 10_000L else 0L

    fun posterImage(hideSpoilers: Boolean): JellyfinPosterImage? {
        val episode = type.equals("Episode", ignoreCase = true)
        fun String.isParent() = isNotBlank() && !equals(id, ignoreCase = true)
        if (hideSpoilers && episode && !played && resumePositionMs <= 0L && !primaryImageItemId.isParent()) {
            return seriesId.takeIf { it.isParent() }?.let { JellyfinPosterImage(it, "Primary", "") }
        }
        val owner = primaryImageItemId.ifBlank {
            if (episode && primaryImageTag.isBlank() && seriesId.isNotBlank()) seriesId else id
        }
        return JellyfinPosterImage(owner, primaryImageType.ifBlank { "Primary" }, primaryImageTag)
    }
}

/** Resolved image owner, tag and endpoint shared by Apple and Compose poster cards. */
data class JellyfinPosterImage(val itemId: String, val imageType: String, val tag: String)

data class JellyfinExternalSubtitle(
    val index: Int,
    val language: String = "",
    val displayTitle: String = "",
    val codec: String = "",
    val mimeType: String = "",
    val deliveryUrl: String = "",
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isAvailableForDownload: Boolean = deliveryUrl.isNotBlank(),
    val unavailableReason: String = "",
)

enum class JellyfinPlayMethod(val wireValue: String) {
    DIRECT_PLAY("DirectPlay"),
    DIRECT_STREAM("DirectStream"),
    TRANSCODE("Transcode"),
}

data class JellyfinMediaStream(
    val index: Int,
    val type: String,
    val codec: String = "",
    val language: String = "",
    val displayTitle: String = "",
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isExternal: Boolean = false,
    val channels: Int = 0,
    val videoRangeType: String = "",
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
    val supportsDirectStream: Boolean = false,
    val directStreamUrl: String? = null,
    val playMethod: JellyfinPlayMethod = JellyfinPlayMethod.DIRECT_PLAY,
    val selectedAudioStreamIndex: Int? = null,
    val selectedSubtitleStreamIndex: Int? = null,
    val mediaStreams: List<JellyfinMediaStream> = emptyList(),
    val videoCodecCopied: Boolean = false,
    val confirmedVideoTranscode: Boolean = false,
    val conversionEvidence: ConversionEvidence = ConversionEvidence.UNKNOWN,
) {
    fun effectiveStreamUrl(forceTranscode: Boolean = false): String = when {
        forceTranscode || playMethod == JellyfinPlayMethod.TRANSCODE ->
            transcodeHlsUrl ?: directStreamUrl ?: directPlayUrl
        playMethod == JellyfinPlayMethod.DIRECT_STREAM ->
            directStreamUrl ?: transcodeHlsUrl ?: directPlayUrl
        else -> directPlayUrl
    }
}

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

enum class MediaSegmentType {
    INTRO,
    OUTRO,
    COMMERCIAL,
    PREVIEW,
    RECAP,
    UNKNOWN,
    ;

    val isSkippable: Boolean
        get() = this != UNKNOWN

    companion object {
        fun fromString(raw: String?): MediaSegmentType =
            when (raw?.trim()?.lowercase()) {
                "intro", "introduction" -> INTRO
                "outro", "credits", "credit" -> OUTRO
                "commercial", "commercials", "ad", "ads" -> COMMERCIAL
                "preview", "previews", "trailer" -> PREVIEW
                "recap", "recaps" -> RECAP
                else -> UNKNOWN
            }
    }
}

data class JellyfinMediaSegment(
    val id: String,
    val type: MediaSegmentType,
    val startMs: Long,
    val endMs: Long,
)

data class JellyfinChapter(
    val name: String,
    val startMs: Long,
    val imageTag: String = "",
)

/** One resolution of the seek thumbnail sheets Jellyfin generated for a media source. */
data class JellyfinTrickplayManifest(
    val mediaSourceId: String,
    val width: Int,
    val height: Int,
    val tileWidth: Int,
    val tileHeight: Int,
    val thumbnailCount: Int,
    val intervalMs: Long,
)

data class JellyfinSeekMetadata(
    val chapters: List<JellyfinChapter> = emptyList(),
    val trickplay: JellyfinTrickplayManifest? = null,
)

/** An unauthenticated LAN reply. Show it to the user; never connect to it or send credentials on its word. */
@Serializable
data class JellyfinDiscoveredServer(
    @SerialName("Address") val address: String = "",
    @SerialName("Id") val id: String = "",
    @SerialName("Name") val name: String = "",
    @SerialName("EndpointAddress") val endpointAddress: String = "",
)

enum class JellyfinNetworkRoute {
    LOCAL_LAN,
    REMOTE_WAN,
    AUTO,
}
