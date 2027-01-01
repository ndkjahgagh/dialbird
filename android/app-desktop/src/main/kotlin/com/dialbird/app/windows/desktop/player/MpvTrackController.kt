package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MpvTrackList
import com.dialbird.app.player.SharedMpvStreamSecurity
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.api.ExternalSubtitleConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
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
        val iso2 = MpvTrackList.normalizeLanguageCode(rawCode)
        if (iso2.isEmpty()) return ""
        val locale = Locale.forLanguageTag(iso2)
        val display = locale.getDisplayLanguage(Locale.getDefault()).trim()
        return if (display.isNotEmpty() && !display.equals(iso2, ignoreCase = true)) {
            display.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
        } else {
            rawCode.trim().uppercase(Locale.ROOT)
        }
    }

    fun parseTrackList(
        arr: JsonArray,
        activeSubtitles: List<ExternalSubtitleConfig>,
    ): ParsedTracks {
        val parsed = MpvTrackList.parse(
            tracks = arr,
            activeSubtitles = activeSubtitles,
            languageLabel = ::displayLanguageName,
        )
        return ParsedTracks(
            audioTracks = parsed.audioTracks,
            subtitleTracks = parsed.subtitleTracks,
            audioOnly = parsed.audioOnly,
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
        if (!SharedMpvStreamSecurity.isPlexSmbUri(requestUrl)) return null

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
