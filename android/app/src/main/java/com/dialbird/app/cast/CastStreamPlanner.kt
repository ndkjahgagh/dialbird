package com.dialbird.app.cast

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.plex.PlexPartSpan
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.net.InetAddress
import java.util.Locale

@Serializable
data class CastArchiveWindow(
    val endEpochSec: Long,
    val catchupId: String,
    val contentRating: String,
    val displayOffsetSec: Long,
    val manual: Boolean,
)

@Serializable
data class CastPlexPosition(
    val serverId: String,
    val user: String,
    val partId: Long?,
    val span: PlexPartSpan?,
) {
    fun isValidFor(machineId: String, currentUser: String): Boolean {
        if (serverId.isBlank() || serverId != machineId || user != currentUser) return false
        val part = span ?: return true
        return part.partId == partId && part.partId > 0L && part.startMs >= 0L && part.durationMs > 0L &&
            part.totalMs >= part.durationMs && part.startMs <= part.totalMs - part.durationMs
    }
}

@Serializable
data class CastTargetRef(
    val type: String, // "live" | "catchup" | "replay" | "vod" | "jellyfin" | "plex"
    val channelId: String = "",
    val sourceId: String = "",
    val replayId: String = "",
    val vodItemId: String = "",
    val vodEpisodeId: String = "",
    val programStartEpochSec: Long = 0L,
    val gameId: String? = null,
    val originTeamKey: String? = null,
    val loadNonce: String = "",
    val contentHash: String = "",
    // Only serialized in local Cast preferences. A receiver cannot supply the owner of local history.
    val localOwnerProfileId: String? = null,
    val localPlexPosition: CastPlexPosition? = null,
    val localArchive: CastArchiveWindow? = null,
) {
    internal fun receiverRef() = copy(localOwnerProfileId = null, localPlexPosition = null, localArchive = null)

    /** Session ID and content hash are checked by the caller before joining local metadata. */
    internal fun withVerifiedLocalData(local: CastTargetRef?): CastTargetRef {
        val wire = receiverRef()
        return if (loadNonce.isNotBlank() && contentHash.isNotBlank() && local != null && local.receiverRef() == wire) local else wire
    }

    internal fun restoreProgram(
        guide: List<EpgProgramEntity>,
        tvgIdLower: String,
        title: String,
    ): EpgProgramEntity? {
        val start = programStartEpochSec
        if (type != "catchup" || start <= 0L) return null
        val saved = localArchive
        if (saved?.manual != true) {
            guide.firstOrNull {
                it.sourceId == sourceId && it.providerStartEpochSec() == start && it.providerEndEpochSec() > start
            }?.let { return it }
        }
        if (saved == null || saved.endEpochSec <= start) return null
        return EpgProgramEntity(
            sourceId = sourceId,
            tvgIdLower = if (saved.manual) "__manual_archive__" else tvgIdLower,
            startEpochSec = start,
            endEpochSec = saved.endEpochSec,
            title = title,
            catchupId = saved.catchupId,
            contentRating = saved.contentRating,
        ).withDisplayOffsetSeconds(saved.displayOffsetSec)
    }

    /** Only this allowlist goes on the receiver wire. */
    internal fun toWireMap(): Map<String, Any> = buildMap {
        put("dialbirdCastRef", 1)
        put("type", type)
        if (channelId.isNotEmpty()) put("channelId", channelId)
        if (sourceId.isNotEmpty()) put("sourceId", sourceId)
        if (replayId.isNotEmpty()) put("replayId", replayId)
        if (vodItemId.isNotEmpty()) put("vodItemId", vodItemId)
        if (vodEpisodeId.isNotEmpty()) put("vodEpisodeId", vodEpisodeId)
        if (programStartEpochSec > 0L) put("programStartEpochSec", programStartEpochSec)
        if (!gameId.isNullOrBlank()) put("gameId", gameId)
        if (!originTeamKey.isNullOrBlank()) put("originTeamKey", originTeamKey)
        if (loadNonce.isNotEmpty()) put("loadNonce", loadNonce)
        if (contentHash.isNotEmpty()) put("contentHash", contentHash)
    }

    fun toJsonObject(): JSONObject = JSONObject().apply {
        for ((key, value) in toWireMap()) {
            put(key, value)
        }
    }

    companion object {
        private const val CONTENT_HASH_DOMAIN_SALT = "dialbird-cast-v1"

        fun computeContentHash(url: String?): String {
            val clean = com.dialbird.app.vod.VodDownloadManager.stripAuthFromUrl(url?.trim().orEmpty())
            if (clean.isEmpty()) return ""
            val salted = "$CONTENT_HASH_DOMAIN_SALT|$clean"
            return runCatching {
                java.security.MessageDigest.getInstance("SHA-256")
                    .digest(salted.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
            }.getOrDefault("")
        }

        fun fromJsonObject(obj: JSONObject?): CastTargetRef? {
            if (obj == null || obj.optInt("dialbirdCastRef", 0) != 1) return null
            val type = obj.optString("type", "").trim()
            if (type !in setOf("live", "catchup", "replay", "vod", "jellyfin", "plex")) return null
            return CastTargetRef(
                type = type,
                channelId = obj.optString("channelId", "").trim(),
                sourceId = obj.optString("sourceId", "").trim(),
                replayId = obj.optString("replayId", "").trim(),
                vodItemId = obj.optString("vodItemId", "").trim(),
                vodEpisodeId = obj.optString("vodEpisodeId", "").trim(),
                programStartEpochSec = obj.optLong("programStartEpochSec", 0L),
                gameId = obj.optString("gameId", "").trim().ifEmpty { null },
                originTeamKey = obj.optString("originTeamKey", "").trim().ifEmpty { null },
                loadNonce = obj.optString("loadNonce", "").trim(),
                contentHash = obj.optString("contentHash", "").trim(),
            )
        }
    }
}

enum class CastRejectReason {
    EMPTY_URL,
    HDHOMERUN_OTA,
    LOCAL_OR_NAS_RECORDING,
    TRANSPORT_BLOCKED,
    UNSUPPORTED_PROTOCOL,
}

data class CastMediaPayload(
    val url: String,
    val contentType: String,
    val isLive: Boolean,
    val title: String,
    val subtitle: String,
    val artworkUrl: String,
    val startPositionMs: Long = 0L,
    val hasCustomHeaders: Boolean = false,
    val targetRef: CastTargetRef? = null,
)

sealed class CastPlanResult {
    data class Ready(val payload: CastMediaPayload) : CastPlanResult()
    data class Rejected(val reason: CastRejectReason) : CastPlanResult()
}

/**
 * Pure-Kotlin planner that validates, sanitizes, and adapts resolved Dialbird playback URLs
 * for direct casting to the free Google Default Media Receiver (CC1AD845).
 */
object CastStreamPlanner {

    fun plan(
        rawUrl: String,
        sourceType: SourceType?,
        isLive: Boolean,
        title: String,
        subtitle: String = "",
        logoUrl: String = "",
        startPositionMs: Long = 0L,
        customHeaders: Map<String, String> = emptyMap(),
        streamRefHint: String = "",
        allowPrivateLan: Boolean = false,
        hasExplicitCustomUserAgent: Boolean = false,
        targetRef: CastTargetRef? = null,
    ): CastPlanResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return CastPlanResult.Rejected(CastRejectReason.EMPTY_URL)

        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("file://") || lower.startsWith("content://") || lower.startsWith("smb://")) {
            return CastPlanResult.Rejected(CastRejectReason.LOCAL_OR_NAS_RECORDING)
        }
        if (sourceType == SourceType.HDHOMERUN) {
            return CastPlanResult.Rejected(CastRejectReason.HDHOMERUN_OTA)
        }

        val parsedPipe = StreamUrlResolver.splitUrlAndPipeHeaders(trimmed)
        val rawCleanUrl = parsedPipe.cleanUrl
        val cleanLower = rawCleanUrl.lowercase(Locale.ROOT)
        if (!cleanLower.startsWith("http://") && !cleanLower.startsWith("https://")) {
            return CastPlanResult.Rejected(CastRejectReason.UNSUPPORTED_PROTOCOL)
        }
        if (!StreamUrlResolver.isSafePlaybackOrProviderTransport(rawCleanUrl)) {
            return CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED)
        }
        val cleanUrl = rawCleanUrl.toHttpUrlOrNull()?.toString()
            ?: return CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED)
        if (!allowPrivateLan && !StreamUrlResolver.isPublicNonLanHttpUrl(cleanUrl)) {
            return CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED)
        }

        val rewrittenUrl = rewriteXtreamLiveTsToHls(
            url = cleanUrl,
            sourceType = sourceType,
            isLive = isLive,
            streamRefHint = streamRefHint,
        )
        if (!StreamUrlResolver.isSafePlaybackOrProviderTransport(rewrittenUrl)) {
            return CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED)
        }
        val castUrl = rewrittenUrl.toHttpUrlOrNull()?.toString()
            ?: return CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED)
        if (!allowPrivateLan && !StreamUrlResolver.isPublicNonLanHttpUrl(castUrl)) {
            return CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED)
        }

        val contentType = inferContentTypeForSource(castUrl, isLive, sourceType)
        // Artwork stays public-only for every source type (incl. a LAN Dispatcharr's logo cache):
        // the Chromecast receiver never gets a private-LAN logo URL.
        val safeArtwork = StreamUrlResolver.sanitizePublicLogoUrl(logoUrl)
        val safeStartMs = if (isLive) 0L else startPositionMs.coerceAtLeast(0L)
        val hasPipeHeaders = parsedPipe.userAgent.isNotEmpty() || parsedPipe.referer.isNotEmpty()

        return CastPlanResult.Ready(
            CastMediaPayload(
                url = castUrl,
                contentType = contentType,
                isLive = isLive,
                title = title.trim(),
                subtitle = subtitle.trim(),
                artworkUrl = safeArtwork,
                startPositionMs = safeStartMs,
                hasCustomHeaders = customHeaders.isNotEmpty() || hasPipeHeaders || hasExplicitCustomUserAgent,
                targetRef = targetRef,
            ),
        )
    }

    /**
     * Sender-side DNS destination validation before delegating a URL to Chromecast's Default Media Receiver.
     * Blocks loopback, link-local, metadata, multicast, and embedded special IPv6 destinations unconditionally,
     * blocks private LAN destinations for non-LAN sources, and strips unsafe artwork destinations.
     */
    fun verifyResolvedDestinations(
        payload: CastMediaPayload,
        allowPrivateLan: Boolean,
        dnsLookup: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): CastPlanResult {
        val streamUrl = payload.url.toHttpUrlOrNull()
            ?: return CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED)
        val streamAddrs = runCatching { dnsLookup(streamUrl.host) }.getOrNull()
        if (streamAddrs == null || streamAddrs.isEmpty()) {
            return CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED)
        }
        if (streamAddrs.any { StreamUrlResolver.isBlockedSpecialAddress(it) || StreamUrlResolver.isNonNat64EmbeddedIpv4Address(it) }) {
            return CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED)
        }
        if (!allowPrivateLan && streamAddrs.any { StreamUrlResolver.isPrivateLanAddress(it) }) {
            return CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED)
        }
        val safeArtwork = if (payload.artworkUrl.isNotBlank()) {
            val artUrl = payload.artworkUrl.toHttpUrlOrNull()
            val artAddrs = artUrl?.let { runCatching { dnsLookup(it.host) }.getOrNull() }
            if (artUrl != null &&
                !artAddrs.isNullOrEmpty() &&
                artAddrs.none {
                    StreamUrlResolver.isBlockedSpecialAddress(it) ||
                        StreamUrlResolver.isNonNat64EmbeddedIpv4Address(it) ||
                        StreamUrlResolver.isPrivateLanAddress(it)
                }
            ) {
                payload.artworkUrl
            } else {
                ""
            }
        } else {
            ""
        }
        return CastPlanResult.Ready(
            if (safeArtwork == payload.artworkUrl) payload else payload.copy(artworkUrl = safeArtwork),
        )
    }

    /**
     * Xtream panels store live channels as `/live/{user}/{pass}/{id}.ts`, `/{prefix}/live/{user}/{pass}/{id}.ts`,
     * or `/{user}/{pass}/{id}.ts` (raw progressive MPEG-TS), which Chromecast's Default Media Receiver rejects.
     * Rewriting the numeric stream segment to `.m3u8` via O(N) [okhttp3.HttpUrl] path-segment inspection lets
     * Chromecast use its native HLS player on the exact same Xtream live stream ID without regex backtracking.
     */
    internal fun rewriteXtreamLiveTsToHls(
        url: String,
        sourceType: SourceType?,
        isLive: Boolean,
        streamRefHint: String = "",
    ): String {
        if (!isLive) return url
        // Dispatcharr serves its own XC-style `/live/{user}/{pass}/{channel_id}` endpoint; it is not an
        // Xtream panel and has no `.m3u8` twin for that path, so never rewrite its URLs.
        if (sourceType == SourceType.DISPATCHARR) return url
        val httpUrl = url.toHttpUrlOrNull() ?: return url
        val encSegs = httpUrl.encodedPathSegments
        val lastIdx = encSegs.indexOfLast { it.isNotEmpty() }
        if (lastIdx < 2) return url
        val lastRaw = encSegs[lastIdx]
        if (!lastRaw.endsWith(".ts", ignoreCase = true)) return url
        val stem = lastRaw.dropLast(3)
        if (stem.isEmpty() || !stem.all(Char::isDigit)) return url

        val nonEmpty = httpUrl.pathSegments.filter { it.isNotEmpty() }
        val isXtreamLike = sourceType == SourceType.XTREAM ||
            streamRefHint.startsWith("xtream:live:", ignoreCase = true)
        val hasLivePrefix = nonEmpty.size >= 4 &&
            nonEmpty[nonEmpty.size - 4].equals("live", ignoreCase = true)
        val isThreeSegXtream = isXtreamLike &&
            nonEmpty.size == 3 &&
            nonEmpty[0].lowercase(Locale.ROOT) !in StreamUrlResolver.GENERIC_NON_XTREAM_FIRST_SEGMENTS

        if (!hasLivePrefix && !isThreeSegXtream) return url

        return httpUrl.newBuilder()
            .setEncodedPathSegment(lastIdx, "$stem.m3u8")
            .build()
            .toString()
    }

    /**
     * [inferContentType] with one source-specific correction: Dispatcharr live channels
     * (`/proxy/ts/stream/<uuid>`, XC `/live/U/P/<id>`) are raw MPEG-TS, so an extension-less live URL
     * without an explicit HLS/DASH hint is labelled `video/mp2t` instead of the generic HLS guess.
     * Casting is not blocked; behaviour otherwise matches other plain-TS sources.
     */
    internal fun inferContentTypeForSource(url: String, isLive: Boolean, sourceType: SourceType?): String {
        val inferred = inferContentType(url, isLive)
        if (sourceType != SourceType.DISPATCHARR || !isLive) return inferred
        if (inferred != HLS_CONTENT_TYPE) return inferred
        // With isLive=false the HLS type is only returned for an explicit extension/query hint.
        val explicitHls = inferContentType(url, isLive = false) == HLS_CONTENT_TYPE
        return if (explicitHls) inferred else "video/mp2t"
    }

    private const val HLS_CONTENT_TYPE = "application/x-mpegURL"

    internal fun inferContentType(url: String, isLive: Boolean): String {
        val noFragment = url.substringBefore('#')
        val pathLower = noFragment.substringBefore('?').lowercase(Locale.ROOT)
        val queryLower = noFragment.substringAfter('?', "").lowercase(Locale.ROOT)
        return when {
            pathLower.endsWith(".m3u8") || pathLower.endsWith(".m3u") -> "application/x-mpegURL"
            pathLower.endsWith(".mpd") -> "application/dash+xml"
            pathLower.endsWith(".mp4") || pathLower.endsWith(".m4v") -> "video/mp4"
            pathLower.endsWith(".webm") -> "video/webm"
            pathLower.endsWith(".mkv") -> "video/x-matroska"
            pathLower.endsWith(".ts") -> "video/mp2t"
            queryLower.contains("type=m3u8") ||
                queryLower.contains("output=hls") ||
                queryLower.contains("output=m3u8") ||
                queryLower.contains("format=hls") ||
                queryLower.contains("format=m3u8") -> "application/x-mpegURL"
            queryLower.contains("type=mpd") ||
                queryLower.contains("output=dash") ||
                queryLower.contains("format=dash") -> "application/dash+xml"
            isLive -> "application/x-mpegURL"
            else -> "video/mp4"
        }
    }
}
