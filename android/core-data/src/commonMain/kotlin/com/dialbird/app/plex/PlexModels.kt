package com.dialbird.app.plex

import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.player.DeviceCapabilitySnapshot
import kotlinx.serialization.Serializable
import okio.IOException

@Serializable
data class PlexPinSession(
    val id: Long,
    val code: String,
    val authToken: String = "",
    val expiresAt: String = "",
    val linkUrl: String = "https://plex.tv/link",
) {
    val isAuthorized: Boolean get() = authToken.isNotBlank()
}

@Serializable
data class PlexHomeUser(
    val uuid: String,
    val id: Long = 0L,
    val title: String,
    val username: String = "",
    val thumb: String = "",
    val hasPassword: Boolean = false,
    val protected: Boolean = false,
    val admin: Boolean = false,
    val restricted: Boolean = false,
)

@Serializable
data class PlexConnectionEndpoint(
    val uri: String,
    val protocol: String = "https",
    val address: String = "",
    val port: Int = 32400,
    val local: Boolean = false,
    val relay: Boolean = false,
    val iPv6: Boolean = false,
    val tier: PlexRouteTier = PlexRouteTier.WAN,
)

@Serializable
data class PlexResourceServer(
    val name: String,
    val clientIdentifier: String,
    val accessToken: String = "",
    val owned: Boolean = true,
    val productVersion: String = "",
    val platform: String = "",
    val connections: List<PlexConnectionEndpoint> = emptyList(),
) {
    val lanBaseUrls: List<String>
        get() = connections.filter { it.tier == PlexRouteTier.LAN_HTTP }.map { it.uri }

    val tailscaleBaseUrls: List<String>
        get() = connections.filter { it.tier == PlexRouteTier.TAILSCALE }.map { it.uri }

    val wanBaseUrls: List<String>
        get() = connections.filter { it.tier == PlexRouteTier.WAN }.map { it.uri }

    val relayBaseUrls: List<String>
        get() = connections.filter { it.tier == PlexRouteTier.RELAY }.map { it.uri }
}

@Serializable
data class PlexEndpointProbeResult(
    val baseUrl: String,
    val tier: PlexRouteTier,
    val machineIdentifier: String = "",
    val version: String = "",
    val latencyMs: Long = 0L,
    val smbPath: String? = null,
    val smbShare: String? = null,
    val smbRelativePath: String? = null,
    /** Found through Plex's server directory. Such an address is used from memory and never stored. */
    val fromDirectory: Boolean = false,
)

@Serializable
data class PlexLibrarySection(
    val key: String,
    val title: String,
    val type: String,
    val agent: String = "",
    val thumb: String = "",
    val art: String = "",
)

@Serializable
data class PlexMediaStream(
    val id: Long,
    val streamType: Int, // 1 = Video, 2 = Audio, 3 = Subtitle
    val codec: String = "",
    val displayTitle: String = "",
    val extendedDisplayTitle: String = "",
    val language: String = "",
    val languageCode: String = "",
    val selected: Boolean = false,
    val default: Boolean = false,
    val forced: Boolean = false,
    val key: String = "", // e.g. "/library/streams/12345"
    val channels: Int = 0,
    val bitDepth: Int = 0,
    val profile: String = "",
    val dolbyVisionProfile: Int? = null,
    val dolbyVisionBlPresent: Boolean = false,
    val dolbyVisionElPresent: Boolean = false,
    val dolbyVisionRpuPresent: Boolean = false,
    val colorTransfer: String = "",
    val colorSpace: String = "",
    val index: Int? = null,
    val hearingImpaired: Boolean = false,
    val title: String = "",
    val languageTag: String = "",
) {
    val isVideo: Boolean get() = streamType == 1
    val isAudio: Boolean get() = streamType == 2
    val isSubtitle: Boolean get() = streamType == 3
    val isImageSubtitle: Boolean
        get() = codec.lowercase() in setOf("pgs", "hdmv_pgs_subtitle", "dvd_subtitle", "vobsub")
    val isAssSubtitle: Boolean
        get() = codec.lowercase() in setOf("ass", "ssa")
    val isDolbyVision: Boolean
        get() {
            if (dolbyVisionProfile != null) return true
            val p = profile.trim().lowercase()
            if (p.isEmpty()) return false
            return "dvhe" in p || "dvh1" in p || "dovi" in p || "dolby" in p
        }
}

@Serializable
data class PlexMediaPart(
    val id: Long,
    val key: String,
    val file: String = "",
    val sizeBytes: Long = 0L,
    val durationMs: Long = 0L,
    val container: String = "",
    val streams: List<PlexMediaStream> = emptyList(),
    val accessible: Boolean = true,
    val exists: Boolean = true,
    val hasPreviewIndex: Boolean = false,
)

@Serializable
data class PlexMediaVersion(
    val id: Long = 0L,
    val bitrateKbps: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val videoCodec: String = "",
    val audioCodec: String = "",
    val audioChannels: Int = 0,
    val container: String = "",
    val videoProfile: String = "",
    val parts: List<PlexMediaPart> = emptyList(),
    val selected: Boolean = false,
) {
    /** The file this version starts with, or its first listed file when none is available. */
    val startPart: PlexMediaPart? get() = parts.firstOrNull { it.accessible && it.exists } ?: parts.firstOrNull()
}

@Serializable
data class PlexMarker(
    val id: Long = 0L,
    val type: String, // "intro" | "credits" | "commercial"
    val startTimeOffsetMs: Long,
    val endTimeOffsetMs: Long,
    val final: Boolean = false,
)

@Serializable
data class PlexChapter(
    val id: Long = 0L,
    val index: Int = 0,
    val tag: String = "",
    val startTimeOffsetMs: Long,
    val endTimeOffsetMs: Long,
    val thumb: String = "",
)

@Serializable
data class PlexMediaItem(
    val ratingKey: String,
    val key: String,
    val guid: String = "",
    val type: String, // "movie", "show", "season", "episode"
    val title: String,
    val originalTitle: String = "",
    val summary: String = "",
    val year: Int? = null,
    val contentRating: String = "",
    val rating: Float? = null,
    val audienceRating: Float? = null,
    val durationMs: Long = 0L,
    val viewOffsetMs: Long = 0L,
    val viewCount: Int = 0,
    val thumb: String = "",
    val art: String = "",
    val parentThumb: String = "",
    val grandparentThumb: String = "",
    val grandparentArt: String = "",
    val parentRatingKey: String = "",
    val grandparentRatingKey: String = "",
    val parentTitle: String = "",
    val grandparentTitle: String = "",
    val index: Int? = null,
    val parentIndex: Int? = null,
    val leafCount: Int = 0,
    val viewedLeafCount: Int = 0,
    val librarySectionId: String = "",
    val librarySectionTitle: String = "",
    val genres: List<String> = emptyList(),
    val media: List<PlexMediaVersion> = emptyList(),
    val markers: List<PlexMarker> = emptyList(),
    val chapters: List<PlexChapter> = emptyList(),
    val editionTitle: String = "",
    /** Plex reports playback activity as Unix seconds, not playback offsets. */
    val lastViewedAt: Long = 0L,
) {
    val isWatched: Boolean
        get() = if ((type.equals("show", ignoreCase = true) || type.equals("season", ignoreCase = true)) && leafCount > 0) {
            viewedLeafCount >= leafCount
        } else {
            viewCount > 0 && viewOffsetMs <= 0L
        }
    val unwatchedCount: Int
        get() = if (leafCount > 0) (leafCount - viewedLeafCount).coerceAtLeast(0) else 0
    val primaryMedia: PlexMediaVersion? get() = media.firstOrNull { it.selected } ?: media.firstOrNull()
    val primaryPart: PlexMediaPart? get() = primaryMedia?.startPart

    /**
     * Versions a viewer can choose between, empty when there is no choice. The files of a split title
     * belong to one version, so they are never offered separately.
     */
    val selectableVersions: List<PlexMediaVersion>
        get() = media.filter { version ->
            version.startPart?.let { it.id > 0L && it.accessible && it.exists } == true
        }.takeIf { it.size > 1 }.orEmpty()

    /** This item with the version that contains [partId] as its primary one. An unknown part changes nothing. */
    fun withSelectedVersion(partId: Long): PlexMediaItem {
        if (partId <= 0L || media.none { version -> version.parts.any { it.id == partId } }) return this
        return copy(media = media.map { version -> version.copy(selected = version.parts.any { it.id == partId }) })
    }
}

@Serializable
data class PlexHub(
    val hubIdentifier: String,
    val title: String,
    val type: String = "",
    val context: String = "",
    val items: List<PlexMediaItem> = emptyList(),
)

@Serializable
data class PlexExternalSubtitle(
    val streamId: Long,
    val language: String = "",
    val languageCode: String = "",
    val displayTitle: String = "",
    val codec: String = "",
    val url: String,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isHearingImpaired: Boolean = false,
)

@Serializable
data class PlexTimelineResponse(
    val terminationCode: Int? = null,
    val terminationText: String = "",
) {
    val isTerminated: Boolean
        get() = (terminationCode != null && terminationCode != 0) || terminationText.isNotBlank()
}

/** Everything a transcode URL carries except the credential, which must never reach a printed request. */
data class PlexTranscodeRequest(
    val baseUrl: String,
    val clientIdentifier: String,
    val sessionIdentifier: String,
    val ratingKey: String,
    val directPlay: Boolean = false,
    val directStream: Boolean = true,
    val maxVideoBitrateKbps: Int = 0,
    val videoResolution: String = "",
    val controlledTranscode: Boolean = false,
    val audioStreamId: Long? = null,
    val mediaIndex: Int = 0,
    val partIndex: Int = 0,
    val location: String = "wan",
    val platform: String = PlexClient.PLEX_PLATFORM,
    val platformVersion: String = "",
    val device: String = "",
    val deviceName: String = "",
    val playbackId: String? = null,
    val deviceCapabilities: DeviceCapabilitySnapshot? = null,
    val ffmpegAudioAvailable: Boolean = true,
    val forcedBurnStreamId: Long? = null,
)

@Serializable
data class PlexTranscodeDecision(
    val generalDecisionCode: Int = 0,
    val generalDecisionText: String = "",
    val videoDecision: String = "",
    val audioDecision: String = "",
    val subtitleDecision: String = "",
    val transcodeSessionKey: String = "",
    val container: String = "",
    val videoCodec: String = "",
    val audioCodec: String = "",
    /** The audio stream the server confirmed, or null when its answer names none. */
    val audioStreamId: Long? = null,
    val bitrateKbps: Int = 0,
    val directPlayUrl: String? = null,
    val mdeDecisionCode: Int = 0,
    val mdeDecisionText: String = "",
    val transcodeDecisionCode: Int = 0,
    val transcodeDecisionText: String = "",
)

/** The account a playback session was opened with. Its progress belongs there even if the active Home user changes. */
@Serializable
data class PlexSessionOwner(
    val profileId: String,
    /** Blank when the account has no tracked Home users. */
    val homeUserUuid: String,
    val serverMachineId: String,
) {
    override fun toString(): String = "PlexSessionOwner([redacted])"
}

@Serializable
data class PlexPlaybackPlan(
    val ratingKey: String,
    val sessionIdentifier: String,
    val playbackMode: PlexPlaybackMode,
    val routeTier: PlexRouteTier,
    val primaryUrl: String,
    val fallbackUrl: String? = null,
    val apiBaseUrl: String = "",
    val token: String = "",
    val isDirectPlay: Boolean = false,
    val isDirectStream: Boolean = false,
    val isTranscode: Boolean = false,
    val isOffline: Boolean = false,
    val smbPath: String? = null,
    val externalSubtitles: List<PlexExternalSubtitle> = emptyList(),
    val selectedAudioStreamId: Long? = null,
    /** The track a conversion really carries, when the server named one. It is not the viewer's choice. */
    val grantedAudioStreamId: Long? = null,
    val selectedSubtitleStreamId: Long? = null,
    val bitrateKbps: Int = 0,
    val container: String = "",
    val allowPrivateLan: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    val playbackId: String = "",
    val subtitlesBurnedIn: Boolean = false,
    val explicitSubtitleSelection: Boolean = false,
    val explicitAudioSelection: Boolean = false,
    val partSpan: PlexPartSpan? = null,
    val activePartId: Long? = null,
    val clientIdentifier: String = "",
    val trackScope: String? = null,
    val automaticSubtitles: Boolean = false,
    val owner: PlexSessionOwner? = null,
    val requestedBitrateKbps: Int = 0,
) {
    /** Plex uses 0 for explicit Off. null keeps automatic track selection. */
    val clientSubtitlesDisabled: Boolean get() = selectedSubtitleStreamId == 0L || subtitlesBurnedIn
}

class PlexForceDirectStreamRejectedException(
    val videoDecision: String,
    val reason: String = "",
) : IllegalStateException(
    "Force Direct Stream rejected: server returned videoDecision='$videoDecision'${if (reason.isNotBlank()) " ($reason)" else ""}",
)

class PlexHttpException(
    val statusCode: Int,
    message: String,
) : IOException(message)
