package com.dialbird.app.data.playback

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Localhost (`127.0.0.1`) origin-bound HTTP/HTTPS playback proxy for `libmpv`.
 *
 * Delegates HTTP/1.1 serving & socket lifecycle to [ProxyHttpServer], SSRF/DNS/origin policy to
 * [ProxySsrfPolicy], HLS/DASH manifest rewriting & lineage tracking to [ProxyManifestRewriter],
 * and cross-OS TLS trust + bounded LRU derived clients to [ProxyTrustStore].
 */
class OriginBoundPlaybackProxy internal constructor(
    providedUpstreamClient: OkHttpClient? = null,
    workerThreadLimit: Int = MAX_WORKER_THREADS,
    keepAliveIdleTimeoutMs: Int = ProxyHttpServer.DEFAULT_KEEP_ALIVE_IDLE_TIMEOUT_MS,
    serverSocketFactory: (() -> ServerSocket)? = null,
) : Closeable {

    /** Platform TLS, guarded DNS, manual redirects and private per-session cookies. */
    constructor() : this(providedUpstreamClient = null)

    private val ownsUpstreamClient: Boolean = providedUpstreamClient == null
    // M226: Manage cookies strictly per ProxySession so cookies never leak across sessions.
    private val upstreamClient: OkHttpClient = providedUpstreamClient
        ?: ProxyTrustStore.defaultClient(CookieJar.NO_COOKIES)

    data class OriginKey(
        val scheme: String,
        val host: String,
        val normalizedPort: Int,
    ) {
        fun toOriginUrl(): String {
            val formattedHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
            return "$scheme://$formattedHost:$normalizedPort/"
        }

        companion object {
            fun from(parsed: ParsedHttpUrl): OriginKey {
                val cleanScheme = parsed.scheme.trim().lowercase(Locale.ROOT)
                val cleanHost = parsed.host
                    .trim()
                    .trimEnd('.')
                    .removePrefix("[")
                    .removeSuffix("]")
                    .lowercase(Locale.ROOT)
                return OriginKey(
                    scheme = cleanScheme,
                    host = cleanHost,
                    normalizedPort = parsed.port,
                )
            }

            fun fromUrl(rawUrl: String): OriginKey? {
                val parsed = rawUrl.trim().toParsedHttpUrlOrNull() ?: return null
                return from(parsed)
            }
        }
    }

    internal enum class OriginIpZone {
        PUBLIC,
        PRIVATE_LAN,
        LOOPBACK,
        UNRESOLVED,
    }

    internal data class ProxySession(
        val sessionId: String,
        val allowedOrigin: OriginKey,
        val userAgent: String,
        val headers: Map<String, String>,
        val allowPrivateLan: Boolean,
        val allowLoopback: Boolean,
        val verifyHost: String? = null,
        val credentialed: Boolean = false,
        /** Upstream URL the session was registered for; its responses are the session's primary status. */
        val primaryTarget: String? = null,
        /** Parsed [primaryTarget] cached for same-origin Basic-auth fallback (`M113`). */
        val primaryParsedUrl: ParsedHttpUrl? = primaryTarget?.toParsedHttpUrlOrNull(),
        /** M226: Per-session cookie jar cleared immediately on [unregisterSession]. */
        val cookieJar: ProxyTrustStore.PlaybackProxyCookieJar = ProxyTrustStore.PlaybackProxyCookieJar(),
        /** Pinned origin IP zone resolved at registration. */
        val originZone: OriginIpZone = ProxySsrfPolicy.defaultOriginZone(allowedOrigin, allowPrivateLan, allowLoopback),
        /** Canonical IP addresses pinned for [allowedOrigin] at registration. */
        val pinnedOriginIps: Set<String> = ProxySsrfPolicy.defaultPinnedOriginIps(allowedOrigin, allowPrivateLan, allowLoopback),
        /** Credential-free Referer/Origin added to requests that leave [allowedOrigin]. */
        val crossOriginHeaders: Map<String, String> = emptyMap(),
        val externalSubtitle: Boolean = false,
    ) {
        val upstreamConnections = ProxyTrustStore.SessionConnections()
        val mediaBytes = AtomicLong()
        @Volatile var lastActivityNs = System.nanoTime()
        @Volatile var emptyHttpResponse = false
        @Volatile private var lazyOriginZone: OriginIpZone = originZone
        @Volatile private var lazyPinnedIps: Set<String> = pinnedOriginIps

        internal fun effectiveOriginZone(): OriginIpZone = lazyOriginZone
        internal fun effectivePinnedOriginIps(): Set<String> = lazyPinnedIps

        internal fun pinOriginIfUnresolved(resolution: ProxySsrfPolicy.OriginPinResolution) {
            if (lazyOriginZone == OriginIpZone.UNRESOLVED && resolution.zone != OriginIpZone.UNRESOLVED) {
                lazyPinnedIps = resolution.pinnedOriginIps
                lazyOriginZone = resolution.zone
            }
        }
    }

    /** Proxy-generated failure categories, reported to the engine instead of a misleading HTTP status. */
    enum class ProxyFailureKind {
        /** DNS failure, connection refused/reset or timeout before any upstream response. */
        UPSTREAM_UNREACHABLE,

        /** The upstream answered, but with something the proxy cannot relay (redirect loop, oversized/invalid manifest). */
        UPSTREAM_INVALID,

        /** Origin/zone (SSRF) policy blocked the target, a redirect or a sub-resource. */
        BLOCKED_BY_POLICY,

        /** HTTPS to HTTP downgrade carrying credentials was blocked (strict HTTPS credential transport). */
        BLOCKED_HTTPS_DOWNGRADE,
    }

    /**
     * Last failed response the proxy returned to libmpv for a session.
     * [proxyKind] != null: the proxy synthesised [httpStatus] itself; null: [httpStatus] is the upstream status.
     */
    data class SessionFailure(
        val proxyKind: ProxyFailureKind?,
        val httpStatus: Int,
        val retryAfter: String? = null,
    )

    private class FailureRecord(val failure: SessionFailure, val primaryKey: String?)

    /**
     * Server-stored manifest lineage records per session (`VP0-04`).
     * Deduplicates query lineages by boolean `(leftLanZone, stillSameOrigin)` tuple (at most 4 tokens
     * per session) and stores DASH template base-directory lineages with a strict per-session cap.
     */
    private class SessionLineageStore(private val random: SecureRandom) {
        private val lineageToId = ConcurrentHashMap<ProxyManifestRewriter.ManifestLineage, String>()
        private val idToLineage = ConcurrentHashMap<String, ProxyManifestRewriter.ManifestLineage>()
        private val dashBaseLineages = ConcurrentHashMap<String, ProxyManifestRewriter.ManifestLineage>()

        fun idFor(lineage: ProxyManifestRewriter.ManifestLineage): String =
            lineageToId.computeIfAbsent(lineage) {
                val id = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    ByteArray(8).also(random::nextBytes),
                )
                idToLineage[id] = lineage
                id
            }

        fun lineageForId(id: String): ProxyManifestRewriter.ManifestLineage? = idToLineage[id]

        fun recordDashBase(baseDir: String, lineage: ProxyManifestRewriter.ManifestLineage) {
            if (dashBaseLineages.size >= MAX_DASH_BASE_LINEAGES_PER_SESSION && !dashBaseLineages.containsKey(baseDir)) {
                return
            }
            dashBaseLineages.merge(baseDir, lineage) { existing, incoming ->
                ProxyManifestRewriter.ManifestLineage(
                    leftLanZone = existing.leftLanZone || incoming.leftLanZone,
                    stillSameOrigin = existing.stillSameOrigin && incoming.stillSameOrigin,
                )
            }
        }

        fun lineageForDashBase(baseDir: String): ProxyManifestRewriter.ManifestLineage? =
            dashBaseLineages[baseDir]
    }

    private val secureRandom = SecureRandom()
    private val token: String = Base64.getUrlEncoder().withoutPadding().encodeToString(
        ByteArray(24).also(secureRandom::nextBytes),
    )
    private val tokenBytes: ByteArray = token.toByteArray(StandardCharsets.US_ASCII)
    private val sessionSeq = AtomicLong(0L)
    private val sessions = ConcurrentHashMap<String, ProxySession>()
    private val derivedClients = ProxyTrustStore.DerivedClientCache(upstreamClient)
    private val closed = AtomicBoolean(false)
    private val activeCalls = ConcurrentHashMap<String, MutableSet<Call>>()
    private val sessionFailures = ConcurrentHashMap<String, FailureRecord>()
    private val manifestTargets = ConcurrentHashMap<String, MutableSet<String>>()
    private val manifestLineages = ConcurrentHashMap<String, SessionLineageStore>()

    private val keepAliveTimeoutSeconds: Int = (keepAliveIdleTimeoutMs / 1000).coerceAtLeast(1)

    private val manifestRewriter = ProxyManifestRewriter(
        buildQueryFetchUrl = { sid, upstreamUrl, lineage ->
            val lid = registerManifestLineage(sid, lineage)
            buildProxyFetchUrl(sid, upstreamUrl, lineageId = lid)
        },
        buildDashTemplateFetchUrl = { sid, upstreamBaseDir, restoredTail, lineage ->
            recordDashBaseLineage(sid, upstreamBaseDir, lineage)
            val encodedBase = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(upstreamBaseDir.toByteArray(StandardCharsets.UTF_8))
            "http://127.0.0.1:$boundPort/$token/fetch/$sid/$encodedBase/$restoredTail"
        },
        onManifestTarget = ::markManifestTarget,
    )

    private val httpServer = ProxyHttpServer(
        workerThreadLimit = workerThreadLimit,
        keepAliveIdleTimeoutMs = keepAliveIdleTimeoutMs,
        serverSocketFactory = serverSocketFactory,
        requestHandler = ::handleParsedRequest,
    )

    internal val activeWorkerCount: Int get() = httpServer.activeWorkerCount
    internal val maxWorkerThreads: Int get() = httpServer.maxWorkerThreads
    internal val activeClientSocketCount: Int get() = httpServer.activeClientSocketCount
    val boundPort: Int get() = httpServer.boundPort

    init {
        httpServer.start()
    }

    /**
     * With [forwardReferrerCrossOrigin], a Referer or Origin in [headers] that carries no credentials also goes to
     * redirect targets and manifest entries on other origins. Every other header stays on the origin of [targetUrl].
     */
    fun registerSession(
        targetUrl: String,
        userAgent: String,
        headers: Map<String, String>,
        allowPrivateLan: Boolean,
        allowLoopback: Boolean = allowPrivateLan && isLoopbackHttpUrl(targetUrl),
        verifyHost: String? = null,
        forwardReferrerCrossOrigin: Boolean = false,
        externalSubtitle: Boolean = false,
    ): String {
        check(!closed.get()) { "OriginBoundPlaybackProxy is closed" }
        val parsed = targetUrl.trim().toParsedHttpUrlOrNull()
            ?: throw IllegalArgumentException("Proxy requires an HTTP(S) URL")
        val origin = OriginKey.from(parsed)
        val sid = "s${sessionSeq.incrementAndGet()}"
        val sanitizedHeaders = LinkedHashMap<String, String>(headers.size)
        for ((k, v) in headers) {
            val cleanKey = stripPlaybackHeaderControls(k).replace(":", "").trim()
            if (cleanKey.isEmpty()) continue
            val cleanVal = stripPlaybackHeaderControls(v).trim()
            sanitizedHeaders[cleanKey] = cleanVal
        }
        val cleanUa = stripPlaybackHeaderControls(userAgent).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val originPin = ProxySsrfPolicy.resolveOriginPinAtRegistration(
            allowedOrigin = origin,
            allowPrivateLan = allowPrivateLan,
            allowLoopback = allowLoopback,
            dns = upstreamClient.dns,
        )
        val session = ProxySession(
            sessionId = sid,
            allowedOrigin = origin,
            userAgent = cleanUa,
            headers = sanitizedHeaders,
            credentialed = StreamUrlResolver.hasPrivateHeaders(sanitizedHeaders) ||
                ProxySsrfPolicy.hasUrlCredentials(parsed),
            allowPrivateLan = allowPrivateLan,
            allowLoopback = allowLoopback,
            verifyHost = verifyHost?.trim()?.takeIf { it.isNotEmpty() },
            primaryTarget = parsed.toString(),
            externalSubtitle = externalSubtitle,
            primaryParsedUrl = parsed,
            originZone = originPin.zone,
            pinnedOriginIps = originPin.pinnedOriginIps,
            crossOriginHeaders = if (forwardReferrerCrossOrigin) {
                credentialFreeReferrerHeaders(sanitizedHeaders)
            } else {
                emptyMap()
            },
        )
        require(isAllowedUpstreamUrl(parsed, session)) {
            "Blocked upstream playback target: ${parsed.host}"
        }
        sessions[sid] = session
        // DNS resolution may have outlived the engine during a concurrent release.
        if (closed.get()) {
            unregisterSession(sid)
            error("OriginBoundPlaybackProxy is closed")
        }
        // H08: return an opaque session-only URL with zero reversible upstream URL/credentials in argv.
        return "http://127.0.0.1:$boundPort/$token/fetch?s=$sid"
    }

    fun registerExternalSubtitleSession(
        targetUrl: String,
        userAgent: String,
        headers: Map<String, String>,
        allowPrivateLan: Boolean,
        allowLoopback: Boolean = allowPrivateLan && isLoopbackHttpUrl(targetUrl),
        verifyHost: String? = null,
    ): String {
        val parsed = targetUrl.trim().toParsedHttpUrlOrNull()
            ?: throw IllegalArgumentException("External subtitle requires an HTTP(S) URL")
        if (!allowLoopback && !isDnsZoneAllowed(parsed, allowPrivateLan = allowPrivateLan, dns = upstreamClient.dns)) {
            throw IllegalArgumentException("External subtitle target failed DNS/IP-zone SSRF check: ${parsed.host}")
        }
        return registerSession(
            targetUrl = targetUrl,
            userAgent = userAgent,
            headers = headers,
            allowPrivateLan = allowPrivateLan,
            allowLoopback = allowLoopback,
            verifyHost = verifyHost,
            externalSubtitle = true,
        )
    }

    /** Returns once the session's upstream calls are cancelled and its idle upstream sockets are closed. */
    fun unregisterSession(proxyUrlOrSessionId: String) {
        val sid = sessionIdOf(proxyUrlOrSessionId)
        if (!sid.isNullOrBlank()) {
            val session = sessions.remove(sid)
            session?.cookieJar?.clear()
            sessionFailures.remove(sid)
            manifestTargets.remove(sid)
            manifestLineages.remove(sid)
            cancelSessionCalls(sid)
            session?.upstreamConnections?.closeIdle()
            httpServer.closeIdleSocketsForSession(sid)
        }
    }

    fun emptyHttpResponse(proxyUrl: String): Boolean =
        sessionIdOf(proxyUrl)?.let { sessions[it] }?.let { it.emptyHttpResponse && it.mediaBytes.get() == 0L } == true

    fun mediaBytesRead(proxyUrl: String): Long? =
        sessionIdOf(proxyUrl)?.let { sessions[it]?.mediaBytes?.get() }

    /** Last failed response for the session behind [proxyUrlOrSessionId], or null if its latest response succeeded. */
    fun lastFailureForSession(proxyUrlOrSessionId: String): SessionFailure? {
        val sid = sessionIdOf(proxyUrlOrSessionId) ?: return null
        return sessionFailures[sid]?.failure
    }

    fun idleDurationMs(proxyUrlOrSessionId: String): Long? {
        val session = sessionIdOf(proxyUrlOrSessionId)?.let { sessions[it] } ?: return null
        return (System.nanoTime() - session.lastActivityNs).coerceAtLeast(0L) / 1_000_000L
    }

    fun activeCallCount(proxyUrlOrSessionId: String): Int {
        val sid = sessionIdOf(proxyUrlOrSessionId) ?: return 0
        return activeCalls[sid]?.size ?: 0
    }

    internal fun rewriteHlsPlaylistForProxy(
        manifestText: String,
        playlistBaseUrl: ParsedHttpUrl,
        session: ProxySession,
        manifestLeftLanZone: Boolean = false,
        manifestStillSameOrigin: Boolean = ProxySsrfPolicy.isEquivalentSessionOrigin(
            OriginKey.from(playlistBaseUrl),
            session,
        ),
    ): String = manifestRewriter.rewriteHlsPlaylistForProxy(
        manifestText = manifestText,
        playlistBaseUrl = playlistBaseUrl,
        session = session,
        manifestLeftLanZone = manifestLeftLanZone,
        manifestStillSameOrigin = manifestStillSameOrigin,
    )?.readUtf8() ?: throw java.io.IOException("Playlist exceeds rewrite budget")

    internal fun rewriteDashManifestForProxy(
        manifestText: String,
        manifestBaseUrl: ParsedHttpUrl,
        session: ProxySession,
        manifestLeftLanZone: Boolean = false,
        manifestStillSameOrigin: Boolean = ProxySsrfPolicy.isEquivalentSessionOrigin(
            OriginKey.from(manifestBaseUrl),
            session,
        ),
    ): String? = manifestRewriter.rewriteDashManifestForProxy(
        manifestText = manifestText,
        manifestBaseUrl = manifestBaseUrl,
        session = session,
        manifestLeftLanZone = manifestLeftLanZone,
        manifestStillSameOrigin = manifestStillSameOrigin,
    )

    private fun registerManifestLineage(
        sessionId: String,
        lineage: ProxyManifestRewriter.ManifestLineage,
    ): String {
        val store = manifestLineages.computeIfAbsent(sessionId) { SessionLineageStore(secureRandom) }
        val id = store.idFor(lineage)
        if (!sessions.containsKey(sessionId) || closed.get()) {
            manifestLineages.remove(sessionId)
        }
        return id
    }

    private fun recordDashBaseLineage(
        sessionId: String,
        upstreamBaseDir: String,
        lineage: ProxyManifestRewriter.ManifestLineage,
    ) {
        val store = manifestLineages.computeIfAbsent(sessionId) { SessionLineageStore(secureRandom) }
        store.recordDashBase(upstreamBaseDir, lineage)
        if (!sessions.containsKey(sessionId) || closed.get()) manifestLineages.remove(sessionId, store)
    }

    private fun sessionIdOf(proxyUrlOrSessionId: String): String? {
        val sid = if (proxyUrlOrSessionId.startsWith("http://", ignoreCase = true)) {
            proxyUrlOrSessionId.toParsedHttpUrlOrNull()?.queryParameter("s")
                ?: proxyUrlOrSessionId.substringBefore('?').trimStart('/').split('/').let { parts ->
                    val idx = parts.indexOf("fetch")
                    if (idx >= 0) parts.getOrNull(idx + 1) else null
                }
        } else {
            proxyUrlOrSessionId
        }
        return sid?.takeIf { it.isNotBlank() }
    }

    private fun cancelSessionCalls(sessionId: String) {
        val calls = activeCalls.remove(sessionId) ?: return
        for (call in calls) {
            runCatching { call.cancel() }
        }
    }

    private fun trackCall(sessionId: String, call: Call): Boolean {
        activeCalls.compute(sessionId) { _, existing ->
            (existing ?: ConcurrentHashMap.newKeySet()).apply { add(call) }
        }
        if (closed.get() || !sessions.containsKey(sessionId)) {
            untrackCall(sessionId, call)
            call.cancel()
            return false
        }
        return true
    }

    private fun untrackCall(sessionId: String, call: Call) {
        sessions[sessionId]?.lastActivityNs = System.nanoTime()
        activeCalls.computeIfPresent(sessionId) { _, set ->
            set.remove(call)
            if (set.isEmpty()) null else set
        }
    }

    private fun markManifestTarget(sessionId: String, upstreamUrl: String) {
        if (!sessions.containsKey(sessionId)) return
        val set = manifestTargets.computeIfAbsent(sessionId) { ConcurrentHashMap.newKeySet() }
        if (set.size < MAX_MANIFEST_TARGETS_PER_SESSION) set.add(upstreamUrl)
        if (!sessions.containsKey(sessionId)) manifestTargets.remove(sessionId)
    }

    private fun primaryKeyFor(session: ProxySession, upstreamUrl: String): String? =
        upstreamUrl.takeIf {
            it == session.primaryTarget || manifestTargets[session.sessionId]?.contains(it) == true
        }

    private fun storeSessionFailure(sessionId: String, failure: SessionFailure, primaryKey: String?) {
        if (!sessions.containsKey(sessionId)) return
        sessionFailures.compute(sessionId) { _, existing ->
            if (existing?.primaryKey != null && primaryKey == null) existing else FailureRecord(failure, primaryKey)
        }
        if (!sessions.containsKey(sessionId)) sessionFailures.remove(sessionId)
    }

    private fun clearSessionFailure(sessionId: String, primaryKey: String?) {
        sessionFailures.computeIfPresent(sessionId) { _, existing ->
            if (existing.primaryKey == null || existing.primaryKey == primaryKey) null else existing
        }
    }

    private fun recordProxyFailure(sessionId: String, kind: ProxyFailureKind, code: Int, primaryKey: String?) {
        storeSessionFailure(sessionId, SessionFailure(proxyKind = kind, httpStatus = code), primaryKey)
    }

    private fun recordUpstreamStatus(sessionId: String, code: Int, retryAfter: String?, primaryKey: String?) {
        if (code >= 400) {
            storeSessionFailure(sessionId, SessionFailure(proxyKind = null, httpStatus = code, retryAfter = retryAfter), primaryKey)
        } else if (code in 200..299) {
            clearSessionFailure(sessionId, primaryKey)
        }
    }

    private fun writeProxyFailure(
        method: String,
        output: OutputStream,
        session: ProxySession,
        kind: ProxyFailureKind,
        code: Int,
        text: String,
        primaryKey: String?,
        keepAlive: Boolean,
    ): Boolean {
        recordProxyFailure(session.sessionId, kind, code, primaryKey)
        ProxyHttpServer.writePlainError(output, code, text, keepAlive = keepAlive, headOnly = method == "HEAD")
        return keepAlive
    }

    private fun buildProxyFetchUrl(
        sessionId: String,
        upstreamUrl: String,
        lineageId: String? = null,
    ): String {
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(upstreamUrl.toByteArray(StandardCharsets.UTF_8))
        return if (lineageId.isNullOrBlank()) {
            "http://127.0.0.1:$boundPort/$token/fetch?s=$sessionId&u=$encoded"
        } else {
            "http://127.0.0.1:$boundPort/$token/fetch?s=$sessionId&u=$encoded&l=$lineageId"
        }
    }

    private fun handleParsedRequest(
        request: ProxyHttpServer.ParsedHttpRequest,
        output: OutputStream,
    ): ProxyHttpServer.RequestOutcome {
        val method = request.method
        if (method != "GET" && method != "HEAD") {
            ProxyHttpServer.writePlainError(output, 405, "Method Not Allowed", keepAlive = false, headOnly = method == "HEAD")
            return ProxyHttpServer.RequestOutcome(keepAlive = false)
        }

        val target = request.target
        val pathOnly = target.substringBefore('?')
        val pathSegments = pathOnly.trimStart('/').split('/')
        if (pathSegments.size < 2 || pathSegments[1] != "fetch") {
            ProxyHttpServer.writePlainError(output, 404, "Not Found", keepAlive = false, headOnly = method == "HEAD")
            return ProxyHttpServer.RequestOutcome(keepAlive = false)
        }
        val suppliedTokenBytes = pathSegments[0].toByteArray(StandardCharsets.US_ASCII)
        if (!MessageDigest.isEqual(tokenBytes, suppliedTokenBytes)) {
            ProxyHttpServer.writePlainError(output, 403, "Forbidden", keepAlive = false, headOnly = method == "HEAD")
            return ProxyHttpServer.RequestOutcome(keepAlive = false)
        }

        val session: ProxySession
        val parsedUpstream: ParsedHttpUrl
        val initialLineage: ProxyManifestRewriter.ManifestLineage
        var primaryKey: String? = null
        if (pathSegments.size == 2) {
            val query = parseQueryParams(target.substringAfter('?', ""))
            val sid = query["s"].orEmpty()
            val foundSession = sessions[sid]
            if (foundSession == null) {
                ProxyHttpServer.writePlainError(output, 404, "Unknown session", keepAlive = false, headOnly = method == "HEAD")
                return ProxyHttpServer.RequestOutcome(keepAlive = false)
            }
            val rawEncodedUrl = query["u"].orEmpty()
            val upstreamUrl = if (rawEncodedUrl.isEmpty()) {
                foundSession.primaryTarget
            } else {
                runCatching {
                    String(Base64.getUrlDecoder().decode(rawEncodedUrl), StandardCharsets.UTF_8)
                }.getOrNull()
            }
            val candidateUpstream = upstreamUrl?.toParsedHttpUrlOrNull()
            primaryKey = candidateUpstream?.let { primaryKeyFor(foundSession, it.toString()) }
            if (candidateUpstream == null || !isAllowedUpstreamUrl(candidateUpstream, foundSession)) {
                val keep = writeProxyFailure(method,
                    output = output,
                    session = foundSession,
                    kind = ProxyFailureKind.BLOCKED_BY_POLICY,
                    code = 403,
                    text = "Blocked upstream target",
                    primaryKey = primaryKey,
                    keepAlive = request.clientAllowsKeepAlive,
                )
                return ProxyHttpServer.RequestOutcome(keepAlive = keep, sessionId = foundSession.sessionId)
            }
            val lineageId = query["l"]?.takeIf { it.isNotBlank() }
            initialLineage = if (lineageId != null) {
                manifestLineages[sid]?.lineageForId(lineageId)
                    ?: ProxyManifestRewriter.ManifestLineage(leftLanZone = true, stillSameOrigin = false)
            } else if (candidateUpstream.toString() == foundSession.primaryTarget) {
                ProxyManifestRewriter.ManifestLineage(
                    leftLanZone = false,
                    stillSameOrigin = ProxySsrfPolicy.isEquivalentSessionOrigin(
                        OriginKey.from(candidateUpstream),
                        foundSession,
                    ),
                )
            } else {
                val same = ProxySsrfPolicy.isEquivalentSessionOrigin(
                    OriginKey.from(candidateUpstream),
                    foundSession,
                )
                ProxyManifestRewriter.ManifestLineage(leftLanZone = !same, stillSameOrigin = same)
            }
            session = foundSession
            parsedUpstream = candidateUpstream
        } else if (pathSegments.size >= 4) {
            val sid = pathSegments[2]
            val foundSession = sessions[sid]
            if (foundSession == null) {
                ProxyHttpServer.writePlainError(output, 404, "Unknown session", keepAlive = false, headOnly = method == "HEAD")
                return ProxyHttpServer.RequestOutcome(keepAlive = false)
            }
            val baseUrlStr = runCatching {
                String(Base64.getUrlDecoder().decode(pathSegments[3]), StandardCharsets.UTF_8)
            }.getOrNull()
            val parsedBase = baseUrlStr?.toParsedHttpUrlOrNull()
            if (parsedBase == null || !isAllowedUpstreamUrl(parsedBase, foundSession)) {
                val keep = writeProxyFailure(method,
                    output = output,
                    session = foundSession,
                    kind = ProxyFailureKind.BLOCKED_BY_POLICY,
                    code = 403,
                    text = "Blocked upstream base target",
                    primaryKey = null,
                    keepAlive = request.clientAllowsKeepAlive,
                )
                return ProxyHttpServer.RequestOutcome(keepAlive = keep, sessionId = foundSession.sessionId)
            }
            val tail = ProxyManifestRewriter.extractDashFetchTail(target)
            if (tail == null || !ProxyManifestRewriter.isSafeRelativeFetchTail(tail)) {
                val keep = writeProxyFailure(method,
                    output = output,
                    session = foundSession,
                    kind = ProxyFailureKind.BLOCKED_BY_POLICY,
                    code = 403,
                    text = "Blocked relative upstream path",
                    primaryKey = null,
                    keepAlive = request.clientAllowsKeepAlive,
                )
                return ProxyHttpServer.RequestOutcome(keepAlive = keep, sessionId = foundSession.sessionId)
            }
            val candidateUpstream = if (tail.isEmpty()) parsedBase else parsedBase.resolve(tail)
            if (candidateUpstream == null ||
                OriginKey.from(candidateUpstream) != OriginKey.from(parsedBase) ||
                !isAllowedUpstreamUrl(candidateUpstream, foundSession)
            ) {
                val keep = writeProxyFailure(method,
                    output = output,
                    session = foundSession,
                    kind = ProxyFailureKind.BLOCKED_BY_POLICY,
                    code = 403,
                    text = "Blocked upstream target",
                    primaryKey = null,
                    keepAlive = request.clientAllowsKeepAlive,
                )
                return ProxyHttpServer.RequestOutcome(keepAlive = keep, sessionId = foundSession.sessionId)
            }
            val storedDashLineage = manifestLineages[sid]?.let { store ->
                store.lineageForDashBase(baseUrlStr) ?: store.lineageForDashBase(parsedBase.toString())
            }
            initialLineage = storedDashLineage ?: run {
                val same = ProxySsrfPolicy.isEquivalentSessionOrigin(
                    OriginKey.from(candidateUpstream),
                    foundSession,
                )
                ProxyManifestRewriter.ManifestLineage(leftLanZone = !same, stillSameOrigin = same)
            }
            session = foundSession
            parsedUpstream = candidateUpstream
        } else {
            ProxyHttpServer.writePlainError(output, 404, "Not Found", keepAlive = false, headOnly = method == "HEAD")
            return ProxyHttpServer.RequestOutcome(keepAlive = false)
        }

        val rangeHeader = request.headerValue("Range")
        val keepAlive = forwardWithOriginBoundRedirects(
            session = session,
            initialTarget = parsedUpstream,
            initialLineage = initialLineage,
            request = request,
            rangeHeader = rangeHeader,
            output = output,
            primaryKey = primaryKey,
        )
        return ProxyHttpServer.RequestOutcome(keepAlive = keepAlive, sessionId = session.sessionId)
    }

    private fun forwardWithOriginBoundRedirects(
        session: ProxySession,
        initialTarget: ParsedHttpUrl,
        initialLineage: ProxyManifestRewriter.ManifestLineage,
        request: ProxyHttpServer.ParsedHttpRequest,
        rangeHeader: String?,
        output: OutputStream,
        primaryKey: String?,
    ): Boolean {
        val sid = session.sessionId
        val method = request.method
        val allowKeepAlive = request.clientAllowsKeepAlive
        var current = initialTarget
        var fetchWhole = session.externalSubtitle
        var stillSameOrigin = initialLineage.stillSameOrigin &&
            ProxySsrfPolicy.isEquivalentSessionOrigin(OriginKey.from(current), session)
        var leftLanZone = initialLineage.leftLanZone
        if (session.effectiveOriginZone() == OriginIpZone.UNRESOLVED &&
            stillSameOrigin &&
            !leftLanZone &&
            session.allowPrivateLan
        ) {
            val lazyPin = ProxySsrfPolicy.resolveOriginPinAtRegistration(
                allowedOrigin = session.allowedOrigin,
                allowPrivateLan = session.allowPrivateLan,
                allowLoopback = session.allowLoopback,
                dns = upstreamClient.dns,
            )
            session.pinOriginIfUnresolved(lazyPin)
        }
        var hops = 0
        while (true) {
            val currentOrigin = OriginKey.from(current)
            val currentIsLoopback = session.allowLoopback &&
                isLoopbackHttpUrl(current.toString()) &&
                ProxySsrfPolicy.isEquivalentSessionOrigin(currentOrigin, session)
            val allowPrivateForHop = ProxySsrfPolicy.isPrivateLanPermittedForHop(
                session = session,
                current = current,
                stillSameOrigin = stillSameOrigin,
                leftLanZone = leftLanZone,
                currentIsLoopback = currentIsLoopback,
            )
            val pinnedIpsForHop = if (allowPrivateForHop) session.effectivePinnedOriginIps() else emptySet()
            val sendAuth = stillSameOrigin && ProxySsrfPolicy.isEquivalentSessionOrigin(currentOrigin, session)
            val outboundHeaders = buildOutboundHeadersForTarget(
                allowedOrigin = session.allowedOrigin,
                targetUrl = current.toString(),
                headers = session.headers,
                forceStripAuth = !sendAuth,
                verifyHost = session.verifyHost,
            )
            val client = clientForTarget(current, session, currentIsLoopback)
            if (!currentIsLoopback) {
                val zoneFailure = preflightDnsZoneFailure(current, allowPrivateForHop, client.dns, pinnedIpsForHop)
                if (zoneFailure != null) {
                    return if (zoneFailure == ProxyFailureKind.UPSTREAM_UNREACHABLE) {
                        writeProxyFailure(method, output, session, zoneFailure, 502, "Upstream connection failed", primaryKey, allowKeepAlive)
                    } else {
                        writeProxyFailure(method, output, session, zoneFailure, 403, "Blocked upstream target", primaryKey, allowKeepAlive)
                    }
                }
            }
            val reqBuilder = Request.Builder()
                .url(current.toString())
                .header("User-Agent", session.userAgent)
                .tag(
                    IptvHttpClient.OriginZonePolicy::class.java,
                    IptvHttpClient.OriginZonePolicy(
                        allowPrivateLan = allowPrivateForHop,
                        lanOnly = false,
                        rootOriginHost = session.allowedOrigin.host,
                    ),
                )
                .tag(
                    ProxySsrfPolicy.PinnedOriginPolicy::class.java,
                    ProxySsrfPolicy.PinnedOriginPolicy(
                        allowPrivateLan = allowPrivateForHop,
                        pinnedPrivateIps = pinnedIpsForHop,
                    ),
                )
            if (method == "HEAD") {
                reqBuilder.head()
            } else {
                reqBuilder.get()
            }
            var hasAuthHeader = false
            var configuredCookieHeader: String? = null
            for ((k, v) in outboundHeaders) {
                if (k.equals("user-agent", ignoreCase = true)) continue
                if (k.equals("authorization", ignoreCase = true)) hasAuthHeader = true
                if (k.equals("cookie", ignoreCase = true)) {
                    configuredCookieHeader = v
                    continue
                }
                reqBuilder.header(k, v)
            }
            if (!sendAuth) {
                for ((k, v) in session.crossOriginHeaders) reqBuilder.header(k, v)
            }
            // M113: Convert URL userinfo (direct or same-origin primaryTarget) into Basic Authorization.
            if (sendAuth && !hasAuthHeader) {
                val strictHttpsBlock = !current.isHttps && StreamUrlResolver.isStrictHttpsCredentialsEnabled()
                if (!strictHttpsBlock) {
                    val credSource = when {
                        current.encodedUsername.isNotEmpty() || current.encodedPassword.isNotEmpty() -> current
                        else -> session.primaryParsedUrl?.takeIf {
                            it.encodedUsername.isNotEmpty() || it.encodedPassword.isNotEmpty()
                        }
                    }
                    if (credSource != null) {
                        reqBuilder.header(
                            "Authorization",
                            Credentials.basic(credSource.username, credSource.password, StandardCharsets.UTF_8),
                        )
                    }
                }
            }
            // M226: Merge session cookies matching this hop URL without leaking across zones or sessions.
            val currentHttpUrl = current.toString().toHttpUrlOrNull()
            // An untrusted redirect cannot regain the primary origin's credentials.
            val allowSessionCookies = sendAuth || !ProxySsrfPolicy.isEquivalentSessionOrigin(currentOrigin, session)
            val mergedCookie = if (currentHttpUrl != null && allowSessionCookies) {
                val jarCookies = session.cookieJar.loadForRequest(currentHttpUrl)
                mergeCookieHeaders(configuredCookieHeader, jarCookies)
            } else {
                configuredCookieHeader
            }
            if (!mergedCookie.isNullOrBlank()) {
                reqBuilder.header("Cookie", mergedCookie)
            }
            fetchWhole = fetchWhole || ProxyManifestRewriter.isM3uOrPlsHint(current, null) ||
                ProxyManifestRewriter.isExplicitDashManifest(current, null)
            if (rangeHeader != null && !fetchWhole) {
                reqBuilder.header("Range", stripPlaybackHeaderControls(rangeHeader))
            }

            val call = client.newCall(reqBuilder.build())
            if (!trackCall(sid, call)) return false
            try {
                val resp: Response = try {
                    call.execute()
                } catch (t: Throwable) {
                    if (call.isCanceled()) return false
                    val kind = classifyUpstreamCallFailure(t)
                    return if (kind == ProxyFailureKind.UPSTREAM_UNREACHABLE) {
                        writeProxyFailure(method, output, session, kind, 502, "Upstream connection failed", primaryKey, allowKeepAlive)
                    } else {
                        writeProxyFailure(method, output, session, kind, 403, "Blocked upstream connection", primaryKey, allowKeepAlive)
                    }
                }
                if (currentHttpUrl != null && allowSessionCookies) {
                    val setCookies = Cookie.parseAll(currentHttpUrl, resp.headers)
                    if (setCookies.isNotEmpty()) {
                        session.cookieJar.saveFromResponse(currentHttpUrl, setCookies)
                    }
                }

                if (resp.code in REDIRECT_CODES) {
                    val location = resp.header("Location")?.trim()
                    try {
                        if (!drainBoundedRedirectBody(resp)) {
                            call.cancel()
                        }
                    } finally {
                        resp.close()
                    }
                    if (location.isNullOrBlank() || hops >= MAX_REDIRECTS) {
                        return writeProxyFailure(method,
                            output,
                            session,
                            ProxyFailureKind.UPSTREAM_INVALID,
                            502,
                            "Invalid or excessive redirects",
                            primaryKey,
                            allowKeepAlive,
                        )
                    }
                    val resolvedNext = current.resolve(location)
                    if (resolvedNext == null) {
                        return writeProxyFailure(method,
                            output,
                            session,
                            ProxyFailureKind.UPSTREAM_INVALID,
                            502,
                            "Invalid redirect target",
                            primaryKey,
                            allowKeepAlive,
                        )
                    }
                    if (isBlockedHttpsDowngrade(current, resolvedNext, session)) {
                        return writeProxyFailure(method,
                            output,
                            session,
                            ProxyFailureKind.BLOCKED_HTTPS_DOWNGRADE,
                            403,
                            "Blocked redirect target",
                            primaryKey,
                            allowKeepAlive,
                        )
                    }
                    if (!isAllowedUpstreamUrl(resolvedNext, session)) {
                        return writeProxyFailure(method,
                            output,
                            session,
                            ProxyFailureKind.BLOCKED_BY_POLICY,
                            403,
                            "Blocked redirect target",
                            primaryKey,
                            allowKeepAlive,
                        )
                    }
                    val nextIsLoopback = isLoopbackHttpUrl(resolvedNext.toString())
                    if (nextIsLoopback && !session.allowLoopback) {
                        return writeProxyFailure(method,
                            output,
                            session,
                            ProxyFailureKind.BLOCKED_BY_POLICY,
                            403,
                            "Blocked redirect to loopback",
                            primaryKey,
                            allowKeepAlive,
                        )
                    }
                    val nextOrigin = OriginKey.from(resolvedNext)
                    val nextSameOrigin = stillSameOrigin &&
                        ProxySsrfPolicy.isEquivalentSessionOrigin(nextOrigin, session)
                    val nextIsPrivateLanLiteral = !nextIsLoopback &&
                        ProxySsrfPolicy.isPrivateOrTailscaleHostString(resolvedNext.host)
                    if (nextIsPrivateLanLiteral) {
                        if (!session.allowPrivateLan ||
                            session.effectiveOriginZone() != OriginIpZone.PRIVATE_LAN ||
                            leftLanZone ||
                            !nextSameOrigin
                        ) {
                            return writeProxyFailure(method,
                                output,
                                session,
                                ProxyFailureKind.BLOCKED_BY_POLICY,
                                403,
                                "Blocked cross-zone redirect to private LAN",
                                primaryKey,
                                allowKeepAlive,
                            )
                        }
                    } else if (!nextIsLoopback && !nextSameOrigin) {
                        leftLanZone = true
                    }
                    stillSameOrigin = nextSameOrigin
                    current = resolvedNext
                    hops++
                    continue
                }

                if (resp.code == 206 && method != "HEAD") {
                    val type = resp.header("Content-Type")
                    val prefix = ProxyManifestRewriter.peekPrefixBytes(resp).toString(StandardCharsets.UTF_8)
                    if (fetchWhole || ProxyManifestRewriter.isM3uOrPlsHint(current, type) ||
                        ProxyManifestRewriter.isExplicitDashManifest(current, type) ||
                        ProxyManifestRewriter.isCandidateXmlForDash(type) ||
                        ProxyManifestRewriter.looksLikeHlsPlaylistText(prefix) ||
                        ProxyManifestRewriter.looksLikePlsPlaylistText(prefix)
                    ) {
                        resp.close()
                        if (fetchWhole || rangeHeader == null) {
                            return writeProxyFailure(method, output, session, ProxyFailureKind.UPSTREAM_INVALID,
                                502, "Incomplete playlist", primaryKey, allowKeepAlive)
                        }
                        // The server identified a manifest only after seeing our request.
                        // Re-fetch once without Range before rewriting any URLs.
                        fetchWhole = true
                        continue
                    }
                }
                return resp.use { finalResp ->
                    relayFinalResponse(
                        session = session,
                        current = current,
                        request = request,
                        finalResp = finalResp,
                        output = output,
                        primaryKey = primaryKey,
                        manifestLeftLanZone = leftLanZone,
                        manifestStillSameOrigin = stillSameOrigin,
                    )
                }
            } finally {
                untrackCall(sid, call)
                // A connection that was still in use when the session ended becomes idle only now.
                if (closed.get() || !sessions.containsKey(sid)) session.upstreamConnections.closeIdle()
            }
        }
    }

    private fun relayFinalResponse(
        session: ProxySession,
        current: ParsedHttpUrl,
        request: ProxyHttpServer.ParsedHttpRequest,
        finalResp: Response,
        output: OutputStream,
        primaryKey: String?,
        manifestLeftLanZone: Boolean,
        manifestStillSameOrigin: Boolean,
    ): Boolean {
        val method = request.method
        val allowKeepAlive = request.clientAllowsKeepAlive
        val contentType = finalResp.header("Content-Type")
        val retryAfter = sanitizeRetryAfter(finalResp.header("Retry-After"))
        recordUpstreamStatus(session.sessionId, finalResp.code, retryAfter, primaryKey)
        val declaredHls = ProxyManifestRewriter.isHlsPlaylistResponse(current, contentType)
        val explicitDash = !declaredHls && ProxyManifestRewriter.isExplicitDashManifest(current, contentType)
        val candidateXml = !declaredHls && !explicitDash && ProxyManifestRewriter.isCandidateXmlForDash(contentType)
        val contentLenHint = finalResp.body.contentLength()
        val primaryGet = primaryKey != null && method == "GET"
        val checkEmpty = primaryGet && finalResp.code == 200 && session.mediaBytes.get() == 0L
        if (primaryGet) session.emptyHttpResponse = checkEmpty && contentLenHint == 0L

        val sniffedBytes = if (method != "HEAD" && finalResp.isSuccessful) {
            ProxyManifestRewriter.peekPrefixBytes(finalResp)
        } else {
            ByteArray(0)
        }
        val sniffedText = if (sniffedBytes.isNotEmpty()) sniffedBytes.toString(StandardCharsets.UTF_8) else ""
        if (session.externalSubtitle && sniffedBytes.size >= 2 &&
            ((sniffedBytes[0] == (-1).toByte() && sniffedBytes[1] == (-2).toByte()) ||
                (sniffedBytes[0] == (-2).toByte() && sniffedBytes[1] == (-1).toByte()))
        ) {
            val utf8 = readBoundedBytes(finalResp, MAX_PLAYLIST_BYTES)?.let(::transcodeSubtitle)
                ?: return writeProxyFailure(method, output, session, ProxyFailureKind.BLOCKED_BY_POLICY,
                    403, "Unsupported subtitle format", primaryKey, allowKeepAlive)
            ProxyHttpServer.writeHttpHeaders(
                output = output, code = 200, reason = "OK", contentType = "text/plain; charset=utf-8",
                contentLength = utf8.size.toLong(), extraHeaders = "", keepAlive = allowKeepAlive,
            )
            output.write(utf8)
            output.flush()
            return allowKeepAlive
        }
        if (ProxyManifestRewriter.hasAmbiguousPlaylistPrefix(sniffedBytes, sniffedText)) {
            return writeProxyFailure(method,
                output, session, ProxyFailureKind.BLOCKED_BY_POLICY,
                403, "Unsupported playlist encoding or prefix", primaryKey, allowKeepAlive,
            )
        }
        val sniffedHls = sniffedText.isNotEmpty() && ProxyManifestRewriter.looksLikeHlsPlaylistText(sniffedText)
        val declaredPls = !declaredHls && !explicitDash && !candidateXml &&
            ProxyManifestRewriter.isPlsPlaylistResponse(current, contentType)
        val sniffedPls = !sniffedHls &&
            sniffedText.isNotEmpty() && ProxyManifestRewriter.looksLikePlsPlaylistText(sniffedText)
        val sniffedBlockedPlaylist = !sniffedHls && !sniffedPls &&
            sniffedText.isNotEmpty() && ProxyManifestRewriter.looksLikeBlockedMpvPlaylistText(sniffedText)
        val declaredOtherPlaylist = !declaredHls && !explicitDash && !candidateXml && !sniffedHls && !declaredPls && !sniffedPls &&
            ProxyManifestRewriter.isM3uOrPlsHint(current, contentType) &&
            sniffedBytes.isNotEmpty() &&
            ProxyManifestRewriter.looksLikeHeaderlessPlaylistText(sniffedBytes, sniffedText)
        if (sniffedBlockedPlaylist || declaredOtherPlaylist) {
            return writeProxyFailure(method,
                output,
                session,
                ProxyFailureKind.BLOCKED_BY_POLICY,
                403,
                "Blocked external playlist format",
                primaryKey,
                allowKeepAlive,
            )
        }
        val looksLikeHls = declaredHls || sniffedHls
        val looksLikePls = declaredPls || sniffedPls
        val rewritesManifest = finalResp.isSuccessful && (looksLikeHls || looksLikePls || explicitDash || candidateXml)
        val shouldBufferForInspection = method != "HEAD" &&
            rewritesManifest &&
            (looksLikeHls || looksLikePls || !candidateXml || contentLenHint <= MAX_PLAYLIST_BYTES)
        if (shouldBufferForInspection) {
            val bodyBytes = readBoundedBytes(finalResp, MAX_PLAYLIST_BYTES)
            if (bodyBytes == null) {
                return writeProxyFailure(method,
                    output,
                    session,
                    ProxyFailureKind.UPSTREAM_INVALID,
                    502,
                    "Playlist too large",
                    primaryKey,
                    allowKeepAlive,
                )
            }
            if (checkEmpty && bodyBytes.isEmpty()) session.emptyHttpResponse = true
            val rawText = bodyBytes.toString(StandardCharsets.UTF_8)
            if (looksLikeHls && looksLikeHlsPlaylistText(rawText)) {
                val rewritten = manifestRewriter.rewriteHlsPlaylistForProxy(
                    manifestText = rawText,
                    playlistBaseUrl = current,
                    session = session,
                    manifestLeftLanZone = manifestLeftLanZone,
                    manifestStillSameOrigin = manifestStillSameOrigin,
                ) ?: return writeProxyFailure(method, output, session, ProxyFailureKind.UPSTREAM_INVALID,
                    502, "Playlist exceeds rewrite budget", primaryKey, allowKeepAlive)
                ProxyHttpServer.writeHttpHeaders(
                    output = output,
                    code = finalResp.code,
                    reason = finalResp.message.ifBlank { "OK" },
                    contentType = ProxyManifestRewriter.HLS_PLAYLIST_CONTENT_TYPE,
                    contentLength = rewritten.size,
                    extraHeaders = "",
                    keepAlive = allowKeepAlive,
                    chunked = false,
                    keepAliveTimeoutSeconds = keepAliveTimeoutSeconds,
                )
                rewritten.writeTo(output)
                output.flush()
                return allowKeepAlive
            } else if ((looksLikePls || ProxyManifestRewriter.looksLikePlsPlaylistText(rawText)) &&
                ProxyManifestRewriter.looksLikePlsPlaylistText(rawText)
            ) {
                val rewritten = manifestRewriter.rewritePlsPlaylistForProxy(
                    manifestText = rawText,
                    playlistBaseUrl = current,
                    session = session,
                    manifestLeftLanZone = manifestLeftLanZone,
                    manifestStillSameOrigin = manifestStillSameOrigin,
                ) ?: return writeProxyFailure(method,
                    output,
                    session,
                    ProxyFailureKind.BLOCKED_BY_POLICY,
                    403,
                    "Blocked external playlist",
                    primaryKey,
                    allowKeepAlive,
                )
                val outBytes = rewritten.toByteArray(StandardCharsets.UTF_8)
                ProxyHttpServer.writeHttpHeaders(
                    output = output,
                    code = finalResp.code,
                    reason = finalResp.message.ifBlank { "OK" },
                    contentType = "audio/x-scpls; charset=utf-8",
                    contentLength = outBytes.size.toLong(),
                    extraHeaders = "",
                    keepAlive = allowKeepAlive,
                    chunked = false,
                    keepAliveTimeoutSeconds = keepAliveTimeoutSeconds,
                )
                if (outBytes.isNotEmpty()) {
                    output.write(outBytes)
                }
                output.flush()
                return allowKeepAlive
            } else if (explicitDash || (candidateXml && ProxyManifestRewriter.looksLikeDashMpdBody(rawText))) {
                val rewritten = rewriteDashManifestForProxy(
                    manifestText = rawText,
                    manifestBaseUrl = current,
                    session = session,
                    manifestLeftLanZone = manifestLeftLanZone,
                    manifestStillSameOrigin = manifestStillSameOrigin,
                )
                if (rewritten == null) {
                    return writeProxyFailure(method,
                        output,
                        session,
                        ProxyFailureKind.UPSTREAM_INVALID,
                        502,
                        "Invalid DASH manifest",
                        primaryKey,
                        allowKeepAlive,
                    )
                }
                val outBytes = rewritten.toByteArray(StandardCharsets.UTF_8)
                ProxyHttpServer.writeHttpHeaders(
                    output = output,
                    code = finalResp.code,
                    reason = finalResp.message.ifBlank { "OK" },
                    contentType = contentType ?: "application/dash+xml; charset=utf-8",
                    contentLength = outBytes.size.toLong(),
                    extraHeaders = "",
                    keepAlive = allowKeepAlive,
                    chunked = false,
                    keepAliveTimeoutSeconds = keepAliveTimeoutSeconds,
                )
                if (outBytes.isNotEmpty()) {
                    output.write(outBytes)
                }
                output.flush()
                return allowKeepAlive
            } else if (ProxyManifestRewriter.looksLikeBlockedMpvPlaylistText(rawText) ||
                ((looksLikeHls || looksLikePls) && ProxyManifestRewriter.looksLikeHeaderlessPlaylistText(bodyBytes, rawText))
            ) {
                return writeProxyFailure(method,
                    output,
                    session,
                    ProxyFailureKind.BLOCKED_BY_POLICY,
                    403,
                    "Blocked external playlist format",
                    primaryKey,
                    allowKeepAlive,
                )
            }
            ProxyHttpServer.writeHttpHeaders(
                output = output,
                code = finalResp.code,
                reason = finalResp.message.ifBlank { "OK" },
                contentType = contentType ?: "application/octet-stream",
                contentLength = bodyBytes.size.toLong(),
                extraHeaders = "",
                keepAlive = allowKeepAlive,
                chunked = false,
                keepAliveTimeoutSeconds = keepAliveTimeoutSeconds,
            )
            if (bodyBytes.isNotEmpty()) {
                output.write(bodyBytes)
            }
            output.flush()
            return allowKeepAlive
        }

        val len = when {
            method != "HEAD" -> finalResp.body.contentLength()
            looksLikeHls || explicitDash -> -1L
            else -> finalResp.header("Content-Length")?.toLongOrNull() ?: -1L
        }
        val useChunked = method != "HEAD" && len < 0L && allowKeepAlive && request.isHttp11OrHigher
        val responseKeepAlive = when {
            method == "HEAD" -> allowKeepAlive
            len >= 0L -> allowKeepAlive
            useChunked -> true
            else -> false
        }
        val extra = buildString {
            finalResp.header("Accept-Ranges")?.let {
                append("Accept-Ranges: ").append(stripPlaybackHeaderControls(it)).append("\r\n")
            }
            finalResp.header("Content-Range")?.let {
                append("Content-Range: ").append(stripPlaybackHeaderControls(it)).append("\r\n")
            }
            if (retryAfter != null) {
                append("Retry-After: ").append(retryAfter).append("\r\n")
            }
        }
        ProxyHttpServer.writeHttpHeaders(
            output = output,
            code = finalResp.code,
            reason = finalResp.message.ifBlank { "OK" },
            contentType = contentType ?: "application/octet-stream",
            contentLength = len,
            extraHeaders = extra,
            keepAlive = responseKeepAlive,
            chunked = useChunked,
            keepAliveTimeoutSeconds = keepAliveTimeoutSeconds,
        )
        if (method == "HEAD") {
            output.flush()
            return responseKeepAlive
        }
        var bytesWritten = 0L
        var cleanEof = false
        finalResp.body.byteStream().use { stream ->
            val offset = if (useChunked) ProxyHttpServer.CHUNK_HEADROOM else 0
            val buf = ByteArray(offset + 64 * 1024 + 2)
            while (!closed.get()) {
                val n = stream.read(buf, offset, 64 * 1024)
                if (n <= 0) {
                    if (checkEmpty && contentLenHint < 0L && session.mediaBytes.get() == 0L) {
                        session.emptyHttpResponse = true
                    }
                    cleanEof = true
                    break
                }
                session.mediaBytes.addAndGet(n.toLong())
                bytesWritten += n.toLong()
                if (useChunked) {
                    ProxyHttpServer.writeChunk(output, buf, offset, n)
                } else {
                    output.write(buf, 0, n)
                }
                output.flush()
            }
        }
        if (useChunked) {
            if (cleanEof && !closed.get()) {
                ProxyHttpServer.writeFinalChunk(output)
                output.flush()
                return true
            }
            return false
        }
        output.flush()
        return responseKeepAlive && cleanEof && !closed.get() && (len < 0L || bytesWritten == len)
    }

    private fun clientForTarget(
        target: ParsedHttpUrl,
        session: ProxySession,
        isLoopbackTarget: Boolean,
    ): OkHttpClient {
        val targetOrigin = OriginKey.from(target)
        val effectiveVerifyHost = session.verifyHost?.takeIf {
            target.isHttps && targetOrigin == session.allowedOrigin
        }
        val shared = if (effectiveVerifyHost == null && !isLoopbackTarget) {
            upstreamClient
        } else {
            derivedClients.getOrCreate(
                ProxyTrustStore.ClientCacheKey(verifyHost = effectiveVerifyHost, loopback = isLoopbackTarget),
            )
        }
        return session.upstreamConnections.clientFor(shared)
    }

    private fun readBoundedBytes(resp: Response, maxBytes: Int): ByteArray? {
        val len = resp.body.contentLength()
        if (len > maxBytes) return null
        val stream = resp.body.byteStream()
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        stream.use { s ->
            while (true) {
                val n = s.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) return null
                baos.write(buf, 0, n)
            }
        }
        return baos.toByteArray()
    }

    private fun parseQueryParams(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            map[pair.substring(0, eq)] = pair.substring(eq + 1)
        }
        return map
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val ended = ArrayList(sessions.values)
        ended.forEach { it.cookieJar.clear() }
        sessions.clear()
        sessionFailures.clear()
        manifestTargets.clear()
        manifestLineages.clear()
        for (sid in activeCalls.keys) {
            cancelSessionCalls(sid)
        }
        ended.forEach { it.upstreamConnections.closeIdle() }
        derivedClients.clear()
        httpServer.close()
        if (ownsUpstreamClient) {
            runCatching { upstreamClient.dispatcher.executorService.shutdown() }
            runCatching { upstreamClient.connectionPool.evictAll() }
        }
    }

    companion object {
        internal const val MAX_REDIRECT_DRAIN_BYTES = 4 * 1024
        internal const val REDIRECT_DRAIN_TIMEOUT_MS = 100L
        private const val MAX_PLAYLIST_BYTES = 4 * 1024 * 1024
        private const val MAX_REDIRECTS = 5
        private const val MAX_WORKER_THREADS = ProxyHttpServer.MAX_WORKER_THREADS
        private const val MAX_MANIFEST_TARGETS_PER_SESSION = 256
        private const val MAX_DASH_BASE_LINEAGES_PER_SESSION = 256
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        /**
         * Drains a small unread redirect body (`<= [maxBytes]`) within `[timeoutMs]` before closing
         * [resp] so OkHttp can reuse HTTP/1.1 keep-alive sockets (including HTTPS primary connections)
         * without letting oversized or slow/tarpit redirect bodies stall channel zaps.
         *
         * Returns `true` when the response carries no body (e.g. `HEAD`, null/empty body) or was
         * drained cleanly to EOF within both bounds; `false` when callers should cancel the exchange
         * rather than letting `resp.close()` spend extra time discarding bytes.
         */
        internal fun drainBoundedRedirectBody(
            resp: Response,
            maxBytes: Int = MAX_REDIRECT_DRAIN_BYTES,
            timeoutMs: Long = REDIRECT_DRAIN_TIMEOUT_MS,
            nanoTime: () -> Long = System::nanoTime,
        ): Boolean {
            if (resp.request.method.equals("HEAD", ignoreCase = true)) return true
            val body = resp.body
            if (maxBytes < 0 || timeoutMs <= 0L) return false
            val declaredLength = body.contentLength()
            if (declaredLength == 0L) return true
            val limit = maxBytes.toLong()
            if (declaredLength > limit) return false

            val source = try {
                body.source()
            } catch (_: IllegalStateException) {
                return false
            }
            val timeout = source.timeout()
            val hadDeadline = timeout.hasDeadline()
            val prevDeadlineNs = if (hadDeadline) timeout.deadlineNanoTime() else 0L
            val prevTimeoutNs = timeout.timeoutNanos()
            val timeoutNs = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            val realDrainDeadlineNs = System.nanoTime() + timeoutNs
            val drainDeadlineNs = nanoTime() + timeoutNs
            if (!hadDeadline || realDrainDeadlineNs - prevDeadlineNs < 0L) {
                timeout.deadlineNanoTime(realDrainDeadlineNs)
            }
            if (prevTimeoutNs == 0L || prevTimeoutNs > timeoutNs) {
                timeout.timeout(timeoutMs, TimeUnit.MILLISECONDS)
            }
            return try {
                val buf = ByteArray(minOf(1024L, limit + 1L).toInt())
                var total = 0L
                var drained = false
                while (true) {
                    if (nanoTime() - drainDeadlineNs >= 0L) break
                    val toRead = minOf(buf.size.toLong(), limit - total + 1L).toInt()
                    val n = source.read(buf, 0, toRead)
                    if (n < 0) {
                        drained = true
                        break
                    }
                    if (n == 0) continue
                    total += n.toLong()
                    if (total > limit) break
                }
                drained
            } catch (_: IOException) {
                false
            } catch (_: IllegalStateException) {
                false
            } finally {
                if (hadDeadline) {
                    timeout.deadlineNanoTime(prevDeadlineNs)
                } else {
                    timeout.clearDeadline()
                }
                timeout.timeout(prevTimeoutNs, TimeUnit.NANOSECONDS)
            }
        }

        val guardedDns: IptvHttpClient.CachedIpv4FirstDns
            get() = ProxyTrustStore.guardedDns

        internal fun transcodeSubtitle(body: ByteArray): ByteArray? {
            val text = runCatching {
                StandardCharsets.UTF_16.newDecoder().decode(java.nio.ByteBuffer.wrap(body)).toString()
            }.getOrNull() ?: return null
            if ('\u0000' in text) return null
            val prefix = text.trimStart().take(4096)
            val lines = prefix.lineSequence()
            val initial = lines.firstOrNull().orEmpty().trim()
            val srtTime = Regex("""\d{1,3}:\d{2}:\d{2}[,.]\d{3}\s+-->\s+\d{1,3}:\d{2}:\d{2}[,.]\d{3}.*""")
            val valid = initial == "WEBVTT" || initial.startsWith("WEBVTT ") ||
                initial.equals("[Script Info]", ignoreCase = true) ||
                srtTime.matches(initial) ||
                (initial.toLongOrNull() != null && srtTime.matches(lines.drop(1).firstOrNull()?.trim().orEmpty()))
            return if (valid) text.toByteArray(StandardCharsets.UTF_8) else null
        }

        fun defaultClient(): OkHttpClient = ProxyTrustStore.defaultClient()

        internal fun isHlsPlaylistUriTag(trimmedLine: String): Boolean =
            ProxyManifestRewriter.isHlsPlaylistUriTag(trimmedLine)

        internal fun isHlsNextUriTag(trimmedLine: String): Boolean =
            ProxyManifestRewriter.isHlsNextUriTag(trimmedLine)

        internal fun looksLikeHlsPlaylistText(text: String): Boolean =
            ProxyManifestRewriter.looksLikeHlsPlaylistText(text)

        internal fun mergeCookieHeaders(configuredCookie: String?, jarCookies: List<Cookie>): String? {
            if (jarCookies.isEmpty()) return configuredCookie?.takeIf { it.isNotBlank() }
            val parts = LinkedHashMap<String, String>()
            if (!configuredCookie.isNullOrBlank()) {
                for (pair in configuredCookie.split(';')) {
                    val trimmed = pair.trim()
                    if (trimmed.isEmpty()) continue
                    val eq = trimmed.indexOf('=')
                    if (eq > 0) {
                        parts[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim()
                    }
                }
            }
            for (c in jarCookies) {
                parts.putIfAbsent(c.name, c.value)
            }
            if (parts.isEmpty()) return null
            return parts.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }

        internal fun sanitizeRetryAfter(raw: String?): String? =
            ProxySsrfPolicy.sanitizeRetryAfter(raw)

        internal fun classifyUpstreamCallFailure(t: Throwable): ProxyFailureKind =
            ProxySsrfPolicy.classifyUpstreamCallFailure(t)

        internal fun isCrossOriginSafeHeader(headerName: String): Boolean =
            ProxySsrfPolicy.isCrossOriginSafeHeader(headerName)

        fun credentialFreeReferrerHeaders(headers: Map<String, String>): Map<String, String> =
            ProxySsrfPolicy.credentialFreeReferrerHeaders(headers)

        fun externalSubtitleSessionHeaders(
            mainHeaders: Map<String, String>,
            mainOrigin: OriginKey?,
            subtitleOrigin: OriginKey?,
        ): Map<String, String> = ProxySsrfPolicy.externalSubtitleSessionHeaders(mainHeaders, mainOrigin, subtitleOrigin)

        fun isEquivalentVerifiedPlexOrigin(
            origin: OriginKey,
            allowedOrigin: OriginKey,
            verifyHost: String?,
        ): Boolean = ProxySsrfPolicy.isEquivalentVerifiedPlexOrigin(origin, allowedOrigin, verifyHost)

        internal fun isEquivalentVerifiedPlexOrigin(origin: OriginKey, session: ProxySession): Boolean =
            ProxySsrfPolicy.isEquivalentVerifiedPlexOrigin(origin, session)

        internal fun shouldForwardAuthHeaders(
            allowedOrigin: OriginKey,
            targetUrl: String,
            verifyHost: String? = null,
        ): Boolean = ProxySsrfPolicy.shouldForwardAuthHeaders(allowedOrigin, targetUrl, verifyHost)

        internal fun buildOutboundHeadersForTarget(
            allowedOrigin: OriginKey,
            targetUrl: String,
            headers: Map<String, String>,
            forceStripAuth: Boolean = false,
            verifyHost: String? = null,
        ): Map<String, String> = ProxySsrfPolicy.buildOutboundHeadersForTarget(
            allowedOrigin = allowedOrigin,
            targetUrl = targetUrl,
            headers = headers,
            forceStripAuth = forceStripAuth,
            verifyHost = verifyHost,
        )

        fun isLoopbackHostString(rawHost: String): Boolean =
            ProxySsrfPolicy.isLoopbackHostString(rawHost)

        internal fun isLoopbackHttpUrl(url: String): Boolean =
            ProxySsrfPolicy.isLoopbackHttpUrl(url)

        internal fun isAllowedUpstreamUrl(parsed: ParsedHttpUrl, session: ProxySession): Boolean =
            ProxySsrfPolicy.isAllowedUpstreamUrl(parsed, session)

        fun isAllowedTargetUrl(
            rawUrl: String,
            allowPrivateLan: Boolean,
            allowLoopback: Boolean = allowPrivateLan && isLoopbackHttpUrl(rawUrl),
        ): Boolean = ProxySsrfPolicy.isAllowedTargetUrl(rawUrl, allowPrivateLan, allowLoopback)

        internal fun isDnsZoneAllowed(
            parsed: ParsedHttpUrl,
            allowPrivateLan: Boolean,
            dns: Dns = guardedDns,
        ): Boolean = ProxySsrfPolicy.isDnsZoneAllowed(parsed, allowPrivateLan, dns)

        fun isResolvedZoneAllowed(resolved: List<InetAddress>, allowPrivateLan: Boolean): Boolean =
            ProxySsrfPolicy.isResolvedZoneAllowed(resolved, allowPrivateLan)

        internal fun preflightDnsZoneFailure(
            parsed: ParsedHttpUrl,
            allowPrivateLan: Boolean,
            dns: Dns,
            pinnedPrivateIps: Set<String> = emptySet(),
        ): ProxyFailureKind? = ProxySsrfPolicy.preflightDnsZoneFailure(parsed, allowPrivateLan, dns, pinnedPrivateIps)

        internal fun isBlockedHttpsDowngrade(from: ParsedHttpUrl, to: ParsedHttpUrl, session: ProxySession): Boolean =
            ProxySsrfPolicy.isBlockedHttpsDowngrade(from, to, session)
    }
}


/** HTTP header values must never inject another line or terminal control sequence. */
fun stripPlaybackHeaderControls(raw: String): String =
    raw.filterNot { it.code < 0x20 || it.code == 0x7f }
