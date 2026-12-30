package com.dialbird.app.ui.vod

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import coil3.ImageLoader
import com.dialbird.app.PlexOwnership
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

fun plexRouteTierLabelRes(tier: PlexRouteTier): StringResource = when (tier) {
    PlexRouteTier.OFFLINE -> Res.string.plex_route_offline
    PlexRouteTier.LAN_SMB -> Res.string.plex_route_lan_smb
    PlexRouteTier.LAN_HTTP -> Res.string.plex_route_lan
    PlexRouteTier.TAILSCALE -> Res.string.plex_route_tailscale
    PlexRouteTier.WAN -> Res.string.plex_route_wan
    PlexRouteTier.RELAY -> Res.string.plex_route_relay
}

fun plexPlaybackModeLabelRes(mode: PlexPlaybackMode): StringResource = when (mode) {
    PlexPlaybackMode.AUTO -> Res.string.plex_mode_auto
    PlexPlaybackMode.FORCE_DIRECT_PLAY -> Res.string.plex_mode_direct_play
    PlexPlaybackMode.FORCE_DIRECT_STREAM -> Res.string.plex_mode_direct_stream
    PlexPlaybackMode.CONTROLLED_TRANSCODE -> Res.string.plex_mode_transcode
}

/** Extracts concise media capability badges (`4K`, `DV`, `HDR10`, `TrueHD`, `DTS-HD`, `PGS`, `ASS`, bitrate). */
fun plexFormatBadges(
    item: PlexMediaItem,
    locale: Locale = Locale.getDefault(),
    formatMbps: (String) -> String = { "$it Mbps" },
): List<String> {
    val badges = LinkedHashSet<String>()
    val ver = item.primaryMedia
    val part = item.primaryPart
    if (ver != null) {
        when {
            ver.height >= 2000 || ver.width >= 3800 -> badges.add("4K")
            ver.height >= 1000 || ver.width >= 1900 -> badges.add("1080p")
            ver.height >= 700 || ver.width >= 1200 -> badges.add("720p")
        }
        val streams = part?.streams.orEmpty()
        val videoStream = streams.firstOrNull { it.isVideo }
        when {
            videoStream?.isDolbyVision == true -> badges.add("DV")
            videoStream?.colorTransfer.equals("smpte2084", ignoreCase = true) -> badges.add("HDR10")
        }
        val audio = streams.firstOrNull { it.isAudio && it.selected } ?: streams.firstOrNull { it.isAudio }
        val codec = (audio?.codec ?: ver.audioCodec).lowercase(Locale.ROOT)
        val audioCodec = (if (codec == "dca") "dts" else codec) + " " + audio?.profile.orEmpty().lowercase(Locale.ROOT)
        when {
            "truehd" in audioCodec -> badges.add("TrueHD")
            "dts" in audioCodec && ("hd" in audioCodec || "ma" in audioCodec || "x" in audioCodec) -> badges.add("DTS-HD")
            "dts" in audioCodec -> badges.add("DTS")
            "eac3" in audioCodec -> badges.add("EAC3")
            "ac3" in audioCodec -> badges.add("AC3")
            "aac" in audioCodec -> badges.add("AAC")
        }
        for (stream in streams) {
            if (!stream.isSubtitle) continue
            when (stream.codec.lowercase(Locale.ROOT)) {
                "pgs", "hdmv_pgs_subtitle" -> badges.add("PGS")
                "dvd_subtitle", "vobsub" -> badges.add("VobSub")
            }
        }
        if (streams.any { it.isSubtitle && it.isAssSubtitle }) badges.add("ASS")
        if (ver.bitrateKbps >= 1_000) {
            val numberLocale = LocaleFormatters.westernDigitLocale(locale)
            val mbps = (ver.bitrateKbps / 1_000.0)
            val formattedNumber = if (mbps >= 10.0) {
                String.format(numberLocale, "%d", mbps.toInt())
            } else {
                String.format(numberLocale, "%.1f", mbps)
            }
            badges.add(formatMbps(formattedNumber))
        }
    }
    return badges.toList()
}

/** One selectable version. [number] is its position, shown when [details] alone cannot tell versions apart. */
internal data class PlexVersionChoice(
    val partId: Long,
    val details: String,
    val number: Int,
    val needsNumber: Boolean,
)

internal fun plexVersionChoices(
    item: PlexMediaItem,
    locale: Locale = Locale.getDefault(),
    formatMbps: (String) -> String = { "$it Mbps" },
): List<PlexVersionChoice> {
    val described = item.selectableVersions.mapNotNull { version ->
        val partId = version.startPart?.id ?: return@mapNotNull null
        // The format badges name no resolution below 720p.
        val lowResolution = "${version.height}p".takeIf { version.height in 1 until 700 && version.width < 1200 }
        partId to (listOfNotNull(lowResolution) + plexFormatBadges(item.withSelectedVersion(partId), locale, formatMbps)).joinToString(" · ")
    }
    return described.mapIndexed { index, (partId, details) ->
        PlexVersionChoice(
            partId = partId,
            details = details,
            number = index + 1,
            needsNumber = details.isBlank() || described.count { it.second == details } > 1,
        )
    }
}

fun plexItemArtworkUrl(
    plex: PlexUiState,
    item: PlexMediaItem,
    maxWidth: Int = 400,
    maxHeight: Int = 600,
): String {
    val rawPath = item.thumb.ifBlank { item.parentThumb }.ifBlank { item.grandparentThumb }
    if (rawPath.isBlank() || plex.activeBaseUrl.isBlank()) return ""
    // Token is attached securely by IptvHttpClient.createArtworkHttpClient() for the configured Plex origin.
    return PlexClient.buildImageUrl(
        baseUrl = plex.activeBaseUrl,
        thumbOrArtPath = rawPath,
        token = "",
        maxWidth = maxWidth,
        maxHeight = maxHeight,
    )
}

@Composable
internal fun rememberPlexShelfArtwork(
    plex: PlexUiState,
    item: PlexMediaItem,
    wide: Boolean,
    hideUnstartedEpisodeSpoilers: Boolean,
): Pair<String, String> {
    val hideEpStill = hideUnstartedEpisodeSpoilers &&
        item.type.equals("episode", ignoreCase = true) &&
        !item.isWatched &&
        item.viewOffsetMs <= 0L
    val path = if (hideEpStill) {
        if (wide) item.grandparentArt.ifBlank { item.grandparentThumb }.ifBlank { item.parentThumb }
        else item.parentThumb.ifBlank { item.grandparentThumb }
    } else {
        item.shelfArtworkPath(wide)
    }
    val artworkKey = remember(
        plex.artworkScope,
        plex.artworkProfileId,
        plex.activeHomeUserUuid,
        plex.serverMachineId,
        plex.sessionRevision,
        item.ratingKey,
        path,
        wide,
    ) {
        PlexOwnership.artwork(plex, item, path, if (wide) "landscape:640x360:448x252" else PLEX_POSTER_RENDITION)
    }
    val posterUrl = remember(plex.activeBaseUrl, path, wide) {
        when {
            plex.activeBaseUrl.isBlank() || path.isBlank() -> ""
            else -> PlexClient.buildImageUrl(
                baseUrl = plex.activeBaseUrl,
                thumbOrArtPath = path,
                token = "",
                maxWidth = if (wide) 640 else 400,
                maxHeight = if (wide) 360 else 600,
            )
        }
    }
    return remember(posterUrl, artworkKey) { posterUrl to artworkKey }
}

internal const val PLEX_POSTER_RENDITION = "poster:400x600:280x420"

@Composable
fun PlexPosterCard(
    item: PlexMediaItem,
    plex: PlexUiState,
    imageLoader: ImageLoader,
    modifier: Modifier = Modifier,
    retryGeneration: Int = 0,
    seriesFirst: Boolean = false,
    landscape: Boolean = false,
    isContinueWatching: Boolean = false,
    hideUnstartedEpisodeSpoilers: Boolean = false,
    onClick: () -> Unit,
) {
    val wide = landscape
    val activeLocale = rememberActiveDialbirdLocale()
    val numberLocale = remember(activeLocale) { LocaleFormatters.westernDigitLocale(activeLocale) }
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val (posterUrl, artworkKey) = rememberPlexShelfArtwork(plex, item, wide, hideUnstartedEpisodeSpoilers)
    val episode = if (seriesFirst) item.episodeCaption(isRtl = isRtl) else null
    val subtitle = episode?.subtitle ?: remember(item.type, item.grandparentTitle, item.year, item.parentIndex, item.index, isRtl) {
        when {
            item.type.equals("episode", ignoreCase = true) -> {
                val epTag = if (item.parentIndex != null && item.index != null) {
                    LocaleFormatters.isolateLtr("S${item.parentIndex}E${item.index}", isRtl)
                } else ""
                listOfNotNull(item.grandparentTitle.takeIf { it.isNotBlank() }, epTag.takeIf { it.isNotBlank() })
                    .joinToString(" · ")
            }
            else -> item.year?.toString().orEmpty()
        }
    }
    val isContainer = item.type.equals("show", ignoreCase = true) || item.type.equals("season", ignoreCase = true)
    val unwatchedBadge = if (isContainer && item.unwatchedCount > 0) {
        stringResource(Res.string.plex_unwatched_count, item.unwatchedCount)
    } else null
    val showNextUp = isContinueWatching &&
        item.type.equals("episode", ignoreCase = true) &&
        !item.isWatched &&
        item.viewOffsetMs <= 0L
    val progress = remember(item.viewOffsetMs, item.durationMs, item.viewCount, item.leafCount, item.viewedLeafCount, item.type) {
        when {
            item.durationMs > 0L && item.viewOffsetMs > 0L ->
                (item.viewOffsetMs.toFloat() / item.durationMs.toFloat()).coerceIn(0f, 1f)
            item.isWatched -> 1f
            else -> 0f
        }
    }
    val ratingText = remember(item.audienceRating, item.rating, numberLocale) {
        val r = item.audienceRating ?: item.rating
        r?.let { String.format(numberLocale, "%.1f", it) }.orEmpty()
    }
    VodPosterCardBase(
        title = episode?.title ?: item.title,
        subtitle = if (item.type.equals("collection", true)) stringResource(Res.string.plex_collections) else subtitle,
        rating = ratingText,
        posterUrl = posterUrl,
        imageLoader = imageLoader,
        progressFraction = if (item.isWatched) 0f else progress,
        retryGeneration = retryGeneration,
        cacheKey = artworkKey,
        landscape = wide,
        remainingMs = if (item.isWatched) null else remainingPlaybackMs(item.durationMs, item.viewOffsetMs),
        showWatchedTick = item.isWatched,
        showNextUpBadge = showNextUp,
        badgeText = unwatchedBadge,
        decodeWidthPx = if (wide) 448 else 280,
        decodeHeightPx = if (wide) 252 else 420,
        isJellyfinArtwork = false,
        modifier = modifier,
        onClick = onClick,
    )
}
