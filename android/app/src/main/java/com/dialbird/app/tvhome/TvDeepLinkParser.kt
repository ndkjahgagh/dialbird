package com.dialbird.app.tvhome

import android.net.Uri
import java.util.Locale

/**
 * Pure builder and parser for `dialbird://` Android TV Home and Watch Next deep links.
 */
internal object TvDeepLinkParser {
    const val DEEP_LINK_SCHEME = "dialbird"
    const val HOST_CHANNEL = "channel"
    const val HOST_REPLAY = "replay"
    const val HOST_RECORDING = "recording"
    const val HOST_CATCHUP = "catchup"
    const val HOST_HOME = "home"
    const val HOST_PLEX = "plex"
    const val HOST_OFFLINE_VOD = "offline_vod"

    fun channelDeepLink(channelId: String): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_CHANNEL).appendPath(channelId).build()

    fun replayDeepLink(replayId: String): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_REPLAY).appendPath(replayId).build()

    fun recordingDeepLink(recordingId: String): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_RECORDING).appendPath(recordingId).build()

    fun catchupDeepLink(channelId: String, startEpochSec: Long): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_CATCHUP).appendPath("$channelId:$startEpochSec").build()

    fun homeDeepLink(): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_HOME).build()

    fun plexDeepLink(serverMachineId: String, ratingKey: String): Uri =
        Uri.Builder()
            .scheme(DEEP_LINK_SCHEME)
            .authority(HOST_PLEX)
            .appendPath(serverMachineId.trim().ifBlank { "default" })
            .appendPath(ratingKey.trim())
            .build()

    fun offlineVodDeepLink(downloadId: String): Uri =
        Uri.Builder()
            .scheme(DEEP_LINK_SCHEME)
            .authority(HOST_OFFLINE_VOD)
            .appendPath(downloadId.trim())
            .build()

    fun parseDeepLink(uri: Uri?): TvHomeChannelPublisher.DeepLinkTarget? {
        if (uri == null) return null
        return parseDeepLinkParts(uri.scheme, uri.authority, uri.pathSegments)
    }

    fun parseDeepLinkParts(
        scheme: String?,
        authority: String?,
        pathSegments: List<String>,
    ): TvHomeChannelPublisher.DeepLinkTarget? {
        if (!scheme.equals(DEEP_LINK_SCHEME, ignoreCase = true)) return null
        val host = authority?.lowercase(Locale.ROOT) ?: return null
        val id = pathSegments.firstOrNull()?.takeIf { it.isNotBlank() }
        return when (host) {
            HOST_CHANNEL -> id?.let(TvHomeChannelPublisher.DeepLinkTarget::Channel)
            HOST_REPLAY -> id?.let(TvHomeChannelPublisher.DeepLinkTarget::Replay)
            HOST_RECORDING -> id?.let(TvHomeChannelPublisher.DeepLinkTarget::Recording)
            HOST_OFFLINE_VOD -> id?.let(TvHomeChannelPublisher.DeepLinkTarget::OfflineVod)
            HOST_CATCHUP -> id?.let { raw ->
                val colon = raw.lastIndexOf(':')
                if (colon > 0 && colon + 1 < raw.length) {
                    val chId = raw.substring(0, colon)
                    val startSec = raw.substring(colon + 1).toLongOrNull()
                    if (chId.isNotBlank() && startSec != null && startSec > 0L) {
                        TvHomeChannelPublisher.DeepLinkTarget.Catchup(chId, startSec)
                    } else null
                } else null
            }
            HOST_PLEX -> {
                val segments = pathSegments.filter { it.isNotBlank() }
                when {
                    segments.size >= 2 -> TvHomeChannelPublisher.DeepLinkTarget.Plex(segments[0], segments[1])
                    segments.size == 1 -> TvHomeChannelPublisher.DeepLinkTarget.Plex("", segments[0])
                    else -> null
                }
            }
            HOST_HOME -> TvHomeChannelPublisher.DeepLinkTarget.Home
            else -> null
        }
    }

    fun resolveProviderIdFromIntentUri(uri: Uri?): String? {
        val target = parseDeepLink(uri) ?: return null
        return resolveProviderIdFromDeepLinkTarget(target)
    }

    fun resolveProviderIdFromDeepLinkTarget(target: TvHomeChannelPublisher.DeepLinkTarget): String? = when (target) {
        is TvHomeChannelPublisher.DeepLinkTarget.Channel -> "channel:${target.channelId}"
        is TvHomeChannelPublisher.DeepLinkTarget.Replay -> "replay:${target.replayId}"
        is TvHomeChannelPublisher.DeepLinkTarget.Recording -> "recording:${target.recordingId}"
        is TvHomeChannelPublisher.DeepLinkTarget.OfflineVod -> "offline_vod:${target.downloadId}"
        is TvHomeChannelPublisher.DeepLinkTarget.Catchup -> "catchup:${target.channelId}:${target.startEpochSec}"
        is TvHomeChannelPublisher.DeepLinkTarget.Plex -> {
            val srv = target.serverMachineId.ifBlank { "default" }
            "${TvHomeChannelPublisher.PLEX_WATCH_NEXT_PREFIX}$srv:${target.ratingKey}"
        }
        TvHomeChannelPublisher.DeepLinkTarget.Home -> null
    }
}
