package com.dialbird.app.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.PublicDohResolver
import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import com.dialbird.app.player.api.ExternalSubtitleConfig
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.Closeable
import java.util.Locale

/**
 * Native FFmpeg does its own DNS and follows redirects without a zone check, so a single check before
 * loadfile cannot bind the request it makes later. For public media and subtitles only opaque loopback URLs
 * reach loadfile/sub-add. OkHttp owns upstream TLS, DNS, redirects and manifest fetches.
 * LAN sources stay direct.
 * Routes are registered after the Android URL, origin and subtitle checks have passed.
 */
internal class MpvDohRouter(
    private val dns: Dns = OriginBoundPlaybackProxy.guardedDns,
    private val createProxy: () -> OriginBoundPlaybackProxy = { OriginBoundPlaybackProxy() },
) : Closeable {
    private var proxy: OriginBoundPlaybackProxy? = null
    private var closed = false

    private fun server(): OriginBoundPlaybackProxy = synchronized(this) {
        check(!closed) { "Playback router closed" }
        proxy ?: createProxy().also { proxy = it }
    }

    override fun close() {
        val toClose = synchronized(this) {
            closed = true
            proxy.also { proxy = null }
        }
        toClose?.close()
    }

    class Session(
        val request: ResolvedPlaybackRequest,
        val subtitles: List<ExternalSubtitleConfig>,
        private val server: OriginBoundPlaybackProxy,
        private val primary: String?,
        private val routes: List<String>,
    ) : Closeable {
        private val closeLock = Any()
        private var closed = false

        /** Demuxer options for [request], or null when the media itself is not routed. */
        val demuxerOptions: String? get() = ROUTED_DEMUXER_OPTIONS.takeIf { primary != null }

        /** Replaces the demuxer limits in [options] that were built for a direct URL. */
        fun applyDemuxerOptions(options: MutableMap<String, String>) {
            demuxerOptions?.let { options["demuxer-lavf-o"] = it }
        }

        fun emptyHttpResponse(): Boolean = primary?.let { server.emptyHttpResponse(it) } == true

        fun lastFailure(): OriginBoundPlaybackProxy.SessionFailure? =
            primary?.let { server.lastFailureForSession(it) }

        /** Every caller, not only the first, returns after the upstream connections of all routes are closed. */
        override fun close() {
            synchronized(closeLock) {
                if (closed) return
                routes.forEach { runCatching { server.unregisterSession(it) } }
                closed = true
            }
        }
    }

    /** Called on IO. Never fall back to a native public URL when registration fails. */
    fun register(
        request: ResolvedPlaybackRequest,
        subtitles: List<ExternalSubtitleConfig>,
        dohEnabled: Boolean = PublicDohResolver.isEnabled(),
        subtitleMainRequest: ResolvedPlaybackRequest = request,
        subtitlesOnly: Boolean = false,
    ): Session? {
        val subOrigin = subtitleMainRequest.url.toHttpUrlOrNull()
        val forceProxySubtitles = subtitleMainRequest.url != request.url
        fun allowsSubtitlePrivateLan(url: String): Boolean = subtitleMainRequest.allowPrivateLan && subOrigin != null &&
            url.toHttpUrlOrNull()?.let { MpvStreamSecurity.isSameOrigin(subOrigin, it) } == true
        val routeMedia = !subtitlesOnly && shouldRoute(request.url, request.allowPrivateLan, dohEnabled)
        val routedSubtitleUrls = subtitles.map { it.url }
            .filterTo(HashSet<String>()) { subUrl ->
                shouldRoute(subUrl, allowsSubtitlePrivateLan(subUrl), dohEnabled) ||
                    (forceProxySubtitles && StreamUrlResolver.isSafeHttpUrl(subUrl) && allowsSubtitlePrivateLan(subUrl))
            }
        if (!routeMedia && routedSubtitleUrls.isEmpty()) return null
        val proxy = server()
        val registered = ArrayList<String>(1 + subtitles.size)
        try {
            fun sanitizedHeadersFor(req: ResolvedPlaybackRequest): Pair<String, Map<String, String>> {
                val ua = req.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                    ?.value?.takeIf { it.isNotBlank() } ?: req.userAgent
                // Host, framing and proxy headers must be generated for each individual hop.
                val sanitized = req.headers.filterKeys {
                    !it.equals(IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true) &&
                        it.trim().lowercase(Locale.ROOT) !in reservedHeaders
                }.mapKeys { (name, _) -> if (name.trim().equals("Referrer", ignoreCase = true)) "Referer" else name }
                return ua to sanitized
            }
            val (userAgent, headers) = sanitizedHeadersFor(request)
            val (subtitleUserAgent, subtitleHeaders) = if (subtitleMainRequest === request) {
                userAgent to headers
            } else {
                sanitizedHeadersFor(subtitleMainRequest)
            }
            val primary = if (routeMedia) {
                proxy.registerSession(
                    targetUrl = request.url,
                    userAgent = userAgent,
                    headers = headers,
                    allowPrivateLan = request.allowPrivateLan,
                    allowLoopback = false,
                    // CDNs that host the segments or the redirect target often check the configured Referer.
                    forwardReferrerCrossOrigin = true,
                ).also { registered.add(it) }
            } else null
            val routedRequest = if (primary != null) {
                request.copy(
                    url = primary,
                    userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                    headers = emptyMap(),
                    resolvePortalLink = null,
                    resolvePortalLinkSuspend = null,
                )
            } else request
            val routedSubtitles = subtitles.mapNotNull { sub ->
                if (sub.url !in routedSubtitleUrls) return@mapNotNull sub
                val target = sub.url.toHttpUrlOrNull() ?: return@mapNotNull null
                val sameOrigin = subOrigin != null && MpvStreamSecurity.isSameOrigin(subOrigin, target)
                val route = try {
                    proxy.registerExternalSubtitleSession(
                        targetUrl = sub.url,
                        userAgent = subtitleUserAgent,
                        headers = if (sameOrigin) subtitleHeaders else emptyMap(),
                        allowPrivateLan = allowsSubtitlePrivateLan(sub.url),
                        allowLoopback = false,
                    )
                } catch (_: IllegalArgumentException) {
                    // A rejected optional subtitle must neither bypass the proxy nor abort the video.
                    return@mapNotNull null
                }
                registered.add(route)
                sub.copy(url = route)
            }
            return Session(routedRequest, routedSubtitles, proxy, primary, registered)
        } catch (t: Throwable) {
            registered.forEach { runCatching { proxy.unregisterSession(it) } }
            throw t
        }
    }

    private val reservedHeaders = setOf(
        "host", "content-length", "transfer-encoding", "connection", "upgrade",
        "proxy-authorization", "proxy-connection", "user-agent",
    )

    private fun shouldRoute(url: String, allowPrivateLan: Boolean, dohEnabled: Boolean): Boolean {
        if (!StreamUrlResolver.isPublicNonLanHttpUrl(url)) return false
        // Native lookups would leak past DoH, so a public name is routed wherever it points.
        if (!allowPrivateLan || dohEnabled) return true
        val host = url.toHttpUrlOrNull()?.host ?: return true
        // A public name that points only at the LAN (split-horizon DNS) is a LAN source. An unresolved or
        // partly public name is not.
        val resolved = runCatching { dns.lookup(host) }.getOrNull().orEmpty()
        return resolved.isEmpty() || !resolved.all { StreamUrlResolver.isPrivateLanAddress(it) }
    }

    companion object {
        /**
         * `demuxer-lavf-o` for a routed stream. The proxy only hands out plain HTTP loopback URLs, so TLS and
         * every other protocol can be refused. Those URLs carry no file extension, which FFmpeg's HLS demuxer
         * would otherwise reject for segments.
         */
        internal val ROUTED_DEMUXER_OPTIONS: String =
            MpvOptionsBuilder.protocolWhitelistLavfOption(listOf("http", "tcp", "crypto", "data")) +
                ",extension_picky=0"
    }
}

/**
 * Stops a routed slot on its native thread. The routed session closes first, so mpv does not wait on the proxy, and
 * the provider drain completes last, so the next open never overlaps a connection of this one.
 */
internal fun MpvProviderDrain.stopRouted(
    executor: MpvSerialExecutor,
    session: Closeable?,
    detachObservers: () -> Unit = {},
    stop: () -> Unit,
) = stopNative(executor) { closeThenStop(session, detachObservers, stop) }

/** Like [stopRouted], for a slot whose native handle is destroyed as well. The caller has begun the drain. */
internal fun MpvProviderDrain.disposeRouted(
    executor: MpvSerialExecutor,
    session: Closeable?,
    detachObservers: () -> Unit = {},
    stop: () -> Unit,
    destroy: () -> Unit,
) {
    val disposedHere = executor.dispose(
        quiesce = { closeThenStop(session, detachObservers, stop) },
        destroy = {
            try {
                destroy()
            } finally {
                complete()
            }
        },
    )
    if (!disposedHere) complete()
}

private fun closeThenStop(session: Closeable?, detachObservers: () -> Unit, stop: () -> Unit) {
    runCatching(detachObservers)
    runCatching { session?.close() }
    runCatching(stop)
}
