package com.dialbird.app.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.PublicDohResolver
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import com.dialbird.app.player.api.ExternalSubtitleConfig
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native FFmpeg does its own DNS. With public DoH enabled, only opaque loopback URLs
 * reach loadfile/sub-add. OkHttp owns upstream TLS, DNS, redirects and manifest fetches.
 * Routes are registered after the Android URL, origin and subtitle checks have passed.
 */
internal class MpvDohRouter(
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
        private val closed = AtomicBoolean(false)
        fun emptyHttpResponse(): Boolean = primary?.let { server.emptyHttpResponse(it) } == true

        fun lastFailure(): OriginBoundPlaybackProxy.SessionFailure? =
            primary?.let { server.lastFailureForSession(it) }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                routes.forEach { runCatching { server.unregisterSession(it) } }
            }
        }
    }

    /** Called on IO. Never fall back to a native public URL when registration fails. */
    fun register(
        request: ResolvedPlaybackRequest,
        subtitles: List<ExternalSubtitleConfig>,
        enabled: Boolean = PublicDohResolver.isEnabled(),
    ): Session? {
        if (!enabled) return null
        val routeMedia = shouldRoute(request.url)
        if (!routeMedia && subtitles.none { shouldRoute(it.url) }) return null
        val proxy = server()
        val registered = ArrayList<String>(1 + subtitles.size)
        try {
            val origin = request.url.toHttpUrlOrNull()
            val userAgent = request.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                ?.value?.takeIf { it.isNotBlank() } ?: request.userAgent
            // Host, framing and proxy headers must be generated for each individual hop.
            val headers = request.headers.filterKeys {
                !it.equals(IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true) &&
                    it.trim().lowercase() !in reservedHeaders
            }
            val primary = if (routeMedia) {
                proxy.registerSession(
                    targetUrl = request.url,
                    userAgent = userAgent,
                    headers = headers,
                    allowPrivateLan = request.allowPrivateLan,
                    allowLoopback = false,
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
                if (!shouldRoute(sub.url)) return@mapNotNull sub
                val target = sub.url.toHttpUrlOrNull() ?: return@mapNotNull null
                val sameOrigin = origin != null && MpvStreamSecurity.isSameOrigin(origin, target)
                val route = try {
                    proxy.registerExternalSubtitleSession(
                        targetUrl = sub.url,
                        userAgent = userAgent,
                        headers = if (sameOrigin) headers else emptyMap(),
                        allowPrivateLan = sameOrigin && request.allowPrivateLan,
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

    private fun shouldRoute(url: String): Boolean {
        if (!StreamUrlResolver.isPublicNonLanHttpUrl(url)) return false
        val host = url.toHttpUrlOrNull()?.host ?: return false
        // A literal public IP may serve a playlist containing named CDN resources.
        return LanHostAddressPolicy.parsePlexDirectIpBytes(host) == null
    }
}
