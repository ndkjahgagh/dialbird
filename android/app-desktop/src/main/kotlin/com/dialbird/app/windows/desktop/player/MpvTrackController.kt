package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MpvTrackList
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.api.ExternalSubtitleConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

/**
 * Parses `libmpv` audio/subtitle tracks, resolves origin-scoped external subtitle sessions
 * (including PMS origin resolution for `plexsmb://` direct-play so external PMS HTTP subtitles
 * retain `X-Plex-Token`), and guarantees cleanup of every registered proxy session if a load is
 * superseded or cancelled mid-loop.
 */
internal object MpvTrackController {

    internal data class ParsedTracks(
        val audioTracks: List<MediaTrackOption>,
        val subtitleTracks: List<MediaTrackOption>,
        val audioOnly: Boolean,
    )

    internal data class ResolvedExternalSubtitle(
        val config: ExternalSubtitleConfig,
        val mpvTargetUrl: String,
        val proxySessionUrl: String?,
    )

    internal fun displayLanguageName(rawCode: String): String {
        val code = rawCode.trim().lowercase(Locale.ROOT)
        if (code.isEmpty() || code == "und" || code == "unk") return ""
        val iso2 = ISO_639_2B_TO_1[code] ?: code
        val locale = Locale.forLanguageTag(iso2)
        val display = locale.getDisplayLanguage(Locale.getDefault()).trim()
        return if (display.isNotEmpty() && !display.equals(iso2, ignoreCase = true)) {
            display.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
        } else {
            code.uppercase(Locale.ROOT)
        }
    }

    private val ISO_639_2B_TO_1 = mapOf(
        "eng" to "en", "spa" to "es", "fra" to "fr", "fre" to "fr", "deu" to "de", "ger" to "de",
        "ita" to "it", "por" to "pt", "nld" to "nl", "dut" to "nl", "pol" to "pl", "tur" to "tr",
        "swe" to "sv", "ell" to "el", "gre" to "el", "ukr" to "uk", "rus" to "ru", "jpn" to "ja",
        "kor" to "ko", "zho" to "zh", "chi" to "zh", "ara" to "ar", "hin" to "hi", "ces" to "cs",
        "cze" to "cs", "ron" to "ro", "rum" to "ro", "slk" to "sk", "slo" to "sk", "cym" to "cy",
        "wel" to "cy", "isl" to "is", "ice" to "is", "nor" to "no", "dan" to "da", "fin" to "fi",
        "heb" to "he", "hun" to "hu", "vie" to "vi", "tha" to "th", "ind" to "id", "msa" to "ms",
        "may" to "ms", "fas" to "fa", "per" to "fa", "cat" to "ca", "hrv" to "hr", "srp" to "sr",
        "bul" to "bg", "lit" to "lt", "lav" to "lv", "est" to "et", "slv" to "sl", "mkd" to "mk",
        "mac" to "mk", "sqi" to "sq", "alb" to "sq", "kat" to "ka", "geo" to "ka", "hye" to "hy",
        "arm" to "hy", "eus" to "eu", "baq" to "eu", "glg" to "gl",
    )

    fun parseTrackList(
        arr: JsonArray,
        activeSubtitles: List<ExternalSubtitleConfig>,
    ): ParsedTracks {
        val audioOpts = ArrayList<MediaTrackOption>()
        val subOpts = ArrayList<MediaTrackOption>()
        for ((idx, el) in arr.withIndex()) {
            val obj = el.jsonObject
            val type = obj["type"]?.jsonPrimitive?.content.orEmpty()
            val id = obj["id"]?.jsonPrimitive?.intOrNull ?: continue
            val selected = obj["selected"]?.jsonPrimitive?.booleanOrNull ?: false
            val lang = obj["lang"]?.jsonPrimitive?.content.orEmpty()
            val title = obj["title"]?.jsonPrimitive?.content.orEmpty()
            val codec = obj["codec"]?.jsonPrimitive?.content.orEmpty()
            val ch = obj["demux-channel-count"]?.jsonPrimitive?.intOrNull ?: 0
            val isDefault = obj["default"]?.jsonPrimitive?.booleanOrNull ?: false
            val langLabel = displayLanguageName(lang)
            val label = listOfNotNull(
                title.takeIf { it.isNotBlank() },
                langLabel.takeIf { it.isNotBlank() },
                codec.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT),
            ).joinToString(" · ").ifBlank { "Track $id" }
            when (type) {
                "audio" -> audioOpts.add(
                    MediaTrackOption(
                        groupIndex = 0,
                        trackIndex = idx,
                        label = label,
                        language = lang,
                        isSelected = selected,
                        trackType = 1,
                        rawLabel = title,
                        channelCount = ch,
                        mimeType = codec,
                        isDefault = isDefault,
                        trackId = id.toString(),
                        streamIndex = obj["ff-index"]?.jsonPrimitive?.intOrNull,
                    ),
                )
                "sub" -> subOpts.add(
                    MediaTrackOption(
                        groupIndex = 1,
                        trackIndex = idx,
                        label = label,
                        language = lang,
                        isSelected = selected,
                        trackType = 3,
                        rawLabel = title,
                        channelCount = 0,
                        mimeType = codec,
                        isDefault = isDefault,
                        trackId = id.toString(),
                        isForced = obj["forced"]?.jsonPrimitive?.booleanOrNull == true,
                        isHearingImpaired = obj["hearing-impaired"]?.jsonPrimitive?.booleanOrNull == true,
                        isExternal = obj["external"]?.jsonPrimitive?.booleanOrNull == true,
                        streamIndex = obj["ff-index"]?.jsonPrimitive?.intOrNull,
                    ),
                )
            }
        }
        return ParsedTracks(
            audioTracks = audioOpts,
            subtitleTracks = MpvTrackList.attachSidecarRoles(subOpts, activeSubtitles),
            audioOnly = MpvTrackList.audioOnly(arr),
        )
    }

    fun mpvTrackPropertyName(type: TrackType): String = when (type) {
        TrackType.AUDIO -> "aid"
        TrackType.TEXT -> "sid"
        TrackType.VIDEO -> "vid"
    }

    /**
     * Resolves the effective main HTTP(S) origin used to authorize forwarding `X-Plex-Token` /
     * session headers onto external HTTP(S) subtitle fetches.
     *
     * For HTTP(S) main streams, this is strictly the main URL's origin. For `plexsmb://` direct-play
     * streams (which have no HTTP origin of their own), this resolves the user's configured PMS
     * origin from `X-Dialbird-Smb-Fallback-Url` or [PlexConfig] base URLs so PMS-hosted external
     * subtitles retain `X-Plex-Token` while third-party origins still have auth headers stripped.
     */
    internal fun resolveMainOriginForSubtitle(
        requestUrl: String?,
        requestHeaders: Map<String, String>,
        plexConfig: PlexConfig?,
        subtitleOrigin: OriginBoundPlaybackProxy.OriginKey?,
    ): OriginBoundPlaybackProxy.OriginKey? {
        if (requestUrl.isNullOrBlank()) return null
        val directOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl(requestUrl)
        if (directOrigin != null) return directOrigin
        if (!MpvSlotSecurity.isPlexSmbUri(requestUrl)) return null

        val candidateUrls = buildList {
            MpvSlotSecurity.extractSmbFallbackHeader(requestHeaders)?.let(::add)
            if (plexConfig != null) {
                addAll(plexConfig.lanBaseUrls)
                addAll(plexConfig.tailscaleBaseUrls)
                addAll(plexConfig.wanBaseUrls)
            }
        }
        val candidateOrigins = ArrayList<OriginBoundPlaybackProxy.OriginKey>(candidateUrls.size)
        for (rawBase in candidateUrls) {
            val baseOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl(rawBase) ?: continue
            candidateOrigins.add(baseOrigin)
            if (subtitleOrigin != null) {
                if (subtitleOrigin == baseOrigin) {
                    return baseOrigin
                }
                val (rewrittenBase, verifyHost) = LanHostAddressPolicy.rewritePlexDirectForMpv(rawBase)
                val rewrittenOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl(rewrittenBase)
                if (rewrittenOrigin != null && (
                        subtitleOrigin == rewrittenOrigin ||
                            OriginBoundPlaybackProxy.isEquivalentVerifiedPlexOrigin(subtitleOrigin, rewrittenOrigin, verifyHost)
                        )
                ) {
                    return subtitleOrigin
                }
                val (rewrittenSub, subVerifyHost) = subtitleOrigin.toOriginUrl().let(LanHostAddressPolicy::rewritePlexDirectForMpv)
                val rewrittenSubOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl(rewrittenSub)
                if (rewrittenSubOrigin != null &&
                    OriginBoundPlaybackProxy.isEquivalentVerifiedPlexOrigin(baseOrigin, rewrittenSubOrigin, subVerifyHost)
                ) {
                    return subtitleOrigin
                }
            }
        }
        return candidateOrigins.firstOrNull()
    }

    /**
     * Resolves and registers external subtitle sessions with leak-proof cleanup: if [isStale]
     * flips mid-loop or any exception/cancellation interrupts registration before [commitToMpv]
     * returns `true`, every already-registered proxy session is unregistered in `finally`.
     */
    suspend fun registerAndCommitExternalSubtitles(
        subs: List<ExternalSubtitleConfig>,
        request: ResolvedPlaybackRequest?,
        mainVerifiedLocal: Boolean,
        plexConfig: PlexConfig?,
        isStale: () -> Boolean,
        isVerifiedLocalFile: (String) -> Boolean,
        registerHttpSubtitleSession: (
            targetUrl: String,
            userAgent: String,
            headers: Map<String, String>,
            allowPrivateLan: Boolean,
            verifyHost: String?,
        ) -> String?,
        unregisterProxySession: (String) -> Unit,
        slotCommandMutex: Mutex,
        commitToMpv: (List<ResolvedExternalSubtitle>) -> Boolean,
    ): Boolean {
        if (subs.isEmpty() || isStale()) return false
        val resolvedSubs = ArrayList<ResolvedExternalSubtitle>(subs.size)
        val allowPrivateLan = request?.allowPrivateLan ?: false
        val userAgent = request?.userAgent ?: StreamUrlResolver.DEFAULT_USER_AGENT
        val rawHeaders = request?.headers.orEmpty()
        val baseHeaders = MpvSlotSecurity.stripSmbFallbackHeader(rawHeaders)
        var committed = false
        try {
            for (sub in subs) {
                if (isStale()) return false
                val rawSubUrl = sub.url.trim()
                if (rawSubUrl.isEmpty()) continue
                val isHttpSub = rawSubUrl.startsWith("http://", ignoreCase = true) ||
                    rawSubUrl.startsWith("https://", ignoreCase = true)
                if (isHttpSub) {
                    val (rewrittenSub, verifyHost) = LanHostAddressPolicy.rewritePlexDirectForMpv(rawSubUrl)
                    if (!OriginBoundPlaybackProxy.isAllowedTargetUrl(
                            rawUrl = rewrittenSub,
                            allowPrivateLan = allowPrivateLan,
                        )
                    ) {
                        continue
                    }
                    val subOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl(rawSubUrl)
                    val mainOrigin = resolveMainOriginForSubtitle(
                        requestUrl = request?.url,
                        requestHeaders = rawHeaders,
                        plexConfig = plexConfig,
                        subtitleOrigin = subOrigin,
                    )
                    val subHeaders = OriginBoundPlaybackProxy.externalSubtitleSessionHeaders(
                        mainHeaders = baseHeaders,
                        mainOrigin = mainOrigin,
                        subtitleOrigin = subOrigin,
                    )
                    val proxiedSubUrl = runCatching {
                        registerHttpSubtitleSession(
                            rewrittenSub,
                            userAgent,
                            subHeaders,
                            allowPrivateLan,
                            verifyHost,
                        )
                    }.getOrNull() ?: continue
                    resolvedSubs.add(
                        ResolvedExternalSubtitle(
                            config = sub,
                            mpvTargetUrl = proxiedSubUrl,
                            proxySessionUrl = proxiedSubUrl,
                        ),
                    )
                } else {
                    if (!mainVerifiedLocal || !isVerifiedLocalFile(rawSubUrl)) continue
                    if (!MpvSlotSecurity.isAllowedPlaybackUrl(rawSubUrl, isVerifiedLocalFile = true)) continue
                    resolvedSubs.add(
                        ResolvedExternalSubtitle(
                            config = sub,
                            mpvTargetUrl = rawSubUrl,
                            proxySessionUrl = null,
                        ),
                    )
                }
            }
            if (resolvedSubs.isEmpty() || isStale()) return false
            slotCommandMutex.withLock {
                if (isStale()) return@withLock
                committed = commitToMpv(resolvedSubs)
            }
            return committed
        } finally {
            if (!committed) {
                for (entry in resolvedSubs) {
                    val proxyUrl = entry.proxySessionUrl
                    if (proxyUrl != null) {
                        runCatching { unregisterProxySession(proxyUrl) }
                    }
                }
            }
        }
    }
}
