package com.dialbird.app.data.ingest

import android.content.Context
import coil.ImageLoader
import coil.annotation.ExperimentalCoilApi
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.player.DeviceProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.StreamResetException
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class CredentialTransportException(downgraded: Boolean) : IOException(
    if (downgraded) "Provider redirected to HTTP with credentials. Ask for an HTTPS stream URL."
    else "This provider request requires HTTPS to protect credentials"
) {
    companion object {
        fun find(cause: Throwable): CredentialTransportException? =
            generateSequence(cause) { it.cause }.filterIsInstance<CredentialTransportException>().firstOrNull()
    }
}

/**
 * SSRF guard refusal: a public-looking host resolved to a private-LAN address and the request was not LAN-scoped.
 * Thrown as a plain [IOException] (its class name is surfaced in editor probe results), recognised by message.
 */
internal object PrivateLanResolutionBlocked {
    const val MESSAGE: String = "Blocked public-origin request resolving to private LAN IP"

    fun exception(): IOException = IOException(MESSAGE)

    fun isIn(cause: Throwable): Boolean =
        generateSequence(cause) { it.cause }.any { it is IOException && it.message == MESSAGE }
}

class NonImageArtworkResponseException(
    val mimeType: String,
) : IOException("Unexpected non-image artwork response ($mimeType)")

sealed class ConditionalHttpResult {
    data object NotModified : ConditionalHttpResult()
    data class Modified(
        val response: Response,
        val etag: String,
        val lastModified: String,
    ) : ConditionalHttpResult()
}

class IptvHttpClient(
    baseClient: OkHttpClient = sharedBaseClient,
) {
    val client: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(240, TimeUnit.SECONDS)
        .build()

    fun openStream(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        longCatalogImport: Boolean = false,
        allowPrivateLan: Boolean = false,
    ): Response {
        val req = buildRequest(url, userAgent, headers, etag = "", lastModified = "", allowPrivateLan = allowPrivateLan)
        val call = client.newCall(req)
        if (longCatalogImport) call.timeout().timeout(20, TimeUnit.MINUTES)
        SyncRequests.register(call)
        val resp = try {
            call.execute()
        } catch (t: Throwable) {
            SyncRequests.unregister(call)
            throw t
        }
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            SyncRequests.unregister(call)
            throw IOException("HTTP $code")
        }
        return wrapUnregisterOnClose(resp, call)
    }

    fun openStreamConditional(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        etag: String = "",
        lastModified: String = "",
        longGuideImport: Boolean = false,
        allowPrivateLan: Boolean = false,
    ): ConditionalHttpResult {
        val req = buildRequest(url, userAgent, headers, etag = etag, lastModified = lastModified, allowPrivateLan = allowPrivateLan)
        val call = client.newCall(req)
        // The call remains open while SAX parses and Room stages batches. A large guide
        // can make continuous progress beyond the interactive request deadline on a TV.
        if (longGuideImport) call.timeout().timeout(20, TimeUnit.MINUTES)
        SyncRequests.register(call)
        val resp = try {
            call.execute()
        } catch (t: Throwable) {
            SyncRequests.unregister(call)
            throw t
        }
        if (resp.code == 304) {
            resp.close()
            SyncRequests.unregister(call)
            if (resp.request.header("If-None-Match").isNullOrBlank() && resp.request.header("If-Modified-Since").isNullOrBlank()) {
                throw IOException("Unexpected 304 for an unconditional request")
            }
            return ConditionalHttpResult.NotModified
        }
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            SyncRequests.unregister(call)
            throw IOException("HTTP $code")
        }
        val newEtag = resp.header("ETag").orEmpty().trim()
        val newLastMod = resp.header("Last-Modified").orEmpty().trim()
        return ConditionalHttpResult.Modified(
            response = wrapUnregisterOnClose(resp, call),
            etag = newEtag,
            lastModified = newLastMod,
        )
    }

    private fun wrapUnregisterOnClose(resp: Response, call: Call): Response {
        val body = resp.body ?: run {
            SyncRequests.unregister(call)
            return resp
        }
        val done = AtomicBoolean(false)
        val unregister = {
            if (done.compareAndSet(false, true)) {
                SyncRequests.unregister(call)
            }
        }
        val wrappedSource = object : ForwardingSource(body.source()) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    unregister()
                }
            }
        }.buffer()
        val wrappedBody = object : ResponseBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun source(): BufferedSource = wrappedSource
            override fun close() {
                try {
                    super.close()
                } finally {
                    runCatching { body.close() }
                    unregister()
                }
            }
        }
        return resp.newBuilder().body(wrappedBody).build()
    }

    fun fetchText(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 16 * 1024 * 1024,
        allowPrivateLan: Boolean = false,
    ): String {
        openStream(url, userAgent, headers, allowPrivateLan = allowPrivateLan).use { resp ->
            val body = resp.body ?: throw IOException("Empty response body")
            val source = body.source()
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16_384)
            var total = 0
            while (true) {
                val n = source.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IOException("Response exceeded $maxBytes byte limit")
                }
                out.write(buf, 0, n)
            }
            return out.toString("UTF-8")
        }
    }

    private fun buildRequest(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        etag: String,
        lastModified: String,
        allowPrivateLan: Boolean = false,
    ): Request {
        val safeUa = StreamUrlResolver.sanitizeHeaderValue(userAgent).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", safeUa)
            .header("Accept", "*/*")
        // Always tag explicitly: the shared client's untagged default is fail-closed (no private LAN),
        // so only callers whose source is itself a configured private-LAN source opt in.
        reqBuilder.tag(OriginZonePolicy::class.java, OriginZonePolicy(allowPrivateLan = allowPrivateLan))
        if (etag.isNotBlank()) {
            reqBuilder.header("If-None-Match", StreamUrlResolver.sanitizeHeaderValue(etag))
        }
        if (lastModified.isNotBlank()) {
            reqBuilder.header("If-Modified-Since", StreamUrlResolver.sanitizeHeaderValue(lastModified))
        }
        for ((k, v) in headers) {
            if (StreamUrlResolver.isValidCustomHeaderName(k)) {
                val safeV = StreamUrlResolver.sanitizeHeaderValue(v)
                if (safeV.isNotEmpty()) {
                    reqBuilder.header(k.trim(), safeV)
                }
            }
        }
        return reqBuilder.build()
    }

    internal data class OriginZonePolicy(
        val allowPrivateLan: Boolean = true,
        val lanOnly: Boolean = false,
        val rootOriginHost: String? = null,
    )

    internal class CachedIpv4FirstDns(
        private val upstreamDns: Dns = Dns.SYSTEM,
        private val negativeTtlMs: Long = 10 * 60_000L,
        private val maxNegativeEntries: Int = 256,
    ) : Dns {
        private data class Entry(val addresses: List<InetAddress>, val expiresAtMs: Long)
        private val cache = ConcurrentHashMap<String, Entry>()
        private val negativeCache = ConcurrentHashMap<String, Long>()

        override fun lookup(hostname: String): List<InetAddress> {
            val cleanHost = hostname.trim()
            if (!StreamUrlResolver.isSafeHostString(cleanHost)) {
                throw UnknownHostException("Blocked unsafe host: $cleanHost")
            }
            val cacheKey = cleanHost.lowercase(Locale.ROOT)
            val now = System.currentTimeMillis()
            val hit = cache[cacheKey]
            if (hit != null && hit.expiresAtMs > now && hit.addresses.isNotEmpty()) {
                return hit.addresses
            }
            val negUntil = negativeCache[cacheKey]
            if (negUntil != null) {
                if (negUntil > now) {
                    throw UnknownHostException("Cached NXDOMAIN for host: $cleanHost")
                } else {
                    negativeCache.remove(cacheKey, negUntil)
                }
            }
            val raw = try {
                upstreamDns.lookup(cleanHost)
            } catch (e: UnknownHostException) {
                // Bounded TTL-expiring negative cache for dead provider logo/CDN hostnames;
                // never negative-cache IP literals and clear on connectivity change.
                if (negativeTtlMs > 0L && !isLikelyIpLiteral(cleanHost)) {
                    if (negativeCache.size >= maxNegativeEntries) {
                        negativeCache.entries.removeIf { it.value <= now }
                        if (negativeCache.size >= maxNegativeEntries) {
                            val oldest = negativeCache.entries.minByOrNull { it.value }?.key
                            if (oldest != null) negativeCache.remove(oldest)
                        }
                    }
                    negativeCache[cacheKey] = now + negativeTtlMs
                }
                throw e
            }
            negativeCache.remove(cacheKey)
            val safe = raw.filter { !StreamUrlResolver.isBlockedSpecialAddress(it) }
            if (safe.isEmpty()) {
                throw UnknownHostException("Host resolved exclusively to blocked special addresses: $cleanHost")
            }
            val ordered = safe.sortedBy { if (it is Inet4Address) 0 else 1 }
            if (cache.size >= 512) {
                cache.entries.removeIf { it.value.expiresAtMs <= now }
                if (cache.size >= 512) {
                    val oldestKey = cache.entries.minByOrNull { it.value.expiresAtMs }?.key
                    if (oldestKey != null) cache.remove(oldestKey)
                }
            }
            cache[cacheKey] = Entry(ordered, now + 90_000L)
            return ordered
        }

        private fun isLikelyIpLiteral(host: String): Boolean {
            if (':' in host) return true
            return host.all { it in '0'..'9' || it == '.' }
        }

        fun clearNegativeCache() {
            negativeCache.clear()
        }
    }

    internal class SocketZoneGuardInterceptor(
        private val defaultAllowPrivateLan: Boolean = true,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            val policy = req.tag(OriginZonePolicy::class.java)
            val allowPrivateLan = policy?.allowPrivateLan ?: defaultAllowPrivateLan
            val lanOnly = policy?.lanOnly ?: false
            val peerAddr = chain.connection()?.socket()?.inetAddress
            if (peerAddr != null) {
                if (StreamUrlResolver.isBlockedSpecialAddress(peerAddr)) {
                    runCatching { chain.connection()?.socket()?.close() }
                    throw IOException("Blocked socket connection to special address")
                }
                if (lanOnly && !com.dialbird.app.recording.SmbRecordingStorage.isAllowedLanInetAddress(peerAddr)) {
                    runCatching { chain.connection()?.socket()?.close() }
                    throw IOException("Blocked LAN-only request connected to non-LAN peer")
                }
                if (!allowPrivateLan && StreamUrlResolver.isPrivateLanAddress(peerAddr)) {
                    runCatching { chain.connection()?.socket()?.close() }
                    throw IOException("Blocked public-origin socket connection to private LAN IP")
                }
            }
            return chain.proceed(req)
        }
    }

    internal class SafeRedirectAndSsrfInterceptor(
        private val dns: CachedIpv4FirstDns,
        private val activeSecretsProvider: () -> Collection<String> = StreamUrlResolver::activeConfiguredSecrets,
        private val httpsOnlySecretsProvider: () -> Collection<String> = StreamUrlResolver::httpsOnlyConfiguredSecrets,
        private val defaultAllowPrivateLan: Boolean = true,
        private val blockHttpsToHttpDowngradeProvider: () -> Boolean = StreamUrlResolver::isStrictHttpsCredentialsEnabled,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val initialRequest = chain.request()
            val initialUrl = initialRequest.url
            val activeSecrets = activeSecretsProvider()
            val httpsOnlySecrets = httpsOnlySecretsProvider()
            val blockHttpsToHttpDowngrade = blockHttpsToHttpDowngradeProvider()
            val zonePolicy = initialRequest.tag(OriginZonePolicy::class.java)
            var allowPrivateLan = zonePolicy?.allowPrivateLan ?: defaultAllowPrivateLan
            val lanOnly = zonePolicy?.lanOnly ?: false
            val rootOriginHost = zonePolicy?.rootOriginHost?.trim()?.takeIf { it.isNotEmpty() }
            if (allowPrivateLan && rootOriginHost != null && !rootOriginHost.equals(initialUrl.host, ignoreCase = true)) {
                val rootResolved = runCatching { dns.lookup(rootOriginHost) }.getOrNull()
                // Public-origin HLS/DASH manifests must never pivot sub-requests onto private LAN hosts.
                if (rootResolved.isNullOrEmpty() || rootResolved.any { !StreamUrlResolver.isPrivateLanAddress(it) }) {
                    allowPrivateLan = false
                }
            }
            checkTransport(initialRequest, activeSecrets, httpsOnlySecrets, blockHttpsToHttpDowngrade = blockHttpsToHttpDowngrade)
            if (!StreamUrlResolver.isSafeHttpUrl(initialUrl.toString())) {
                throw IOException("Blocked unsafe URL scheme or host")
            }
            var chainCarriedCredentials: Boolean? = null
            fun computeInitialCarriedCredentials(): Boolean {
                if (StreamUrlResolver.headersContainSensitiveMaterial(initialRequest.headers, activeSecrets)) return true
                val initialHttpProbe = initialUrl.newBuilder().scheme("http").build().toString()
                return !StreamUrlResolver.isCredentialSafeTransport(initialHttpProbe, credentialed = false, knownSecrets = activeSecrets)
            }
            val httpsOrigins = ArrayList<HttpUrl>(2)
            if (initialUrl.isHttps) {
                httpsOrigins.add(initialUrl)
            }
            val initialResolved = dns.lookup(initialUrl.host)
            if (initialResolved.isEmpty()) {
                throw UnknownHostException("Blocked request to unresolved/unsafe host: ${initialUrl.host}")
            }
            if (lanOnly) {
                if (initialResolved.isEmpty() || !initialResolved.all { com.dialbird.app.recording.SmbRecordingStorage.isAllowedLanInetAddress(it) }) {
                    throw IOException("Blocked LAN-only request resolving outside private LAN")
                }
            }
            if (!allowPrivateLan && initialResolved.any { StreamUrlResolver.isPrivateLanAddress(it) }) {
                throw PrivateLanResolutionBlocked.exception()
            }
            val isConfiguredDualStackLanRoot = allowPrivateLan &&
                rootOriginHost != null &&
                rootOriginHost.equals(initialUrl.host, ignoreCase = true) &&
                StreamUrlResolver.isPrivateLanHostString(rootOriginHost) &&
                initialResolved.any { StreamUrlResolver.isPrivateLanAddress(it) }
            // Treat any mixed public+private RRset as public-origin so dual-stack spoofing cannot bypass cross-zone checks,
            // except for an explicitly configured private LAN root hostname (e.g. *.local / *.ts.net) resolving dual-stack.
            val initialStartedPublic = !allowPrivateLan ||
                (!isConfiguredDualStackLanRoot && initialResolved.any { !StreamUrlResolver.isPrivateLanAddress(it) })
            val effectivePolicy = OriginZonePolicy(
                allowPrivateLan = allowPrivateLan && !initialStartedPublic,
                lanOnly = lanOnly,
            )

            var currentRequest = initialRequest.newBuilder().tag(OriginZonePolicy::class.java, effectivePolicy).build()
            var response = chain.proceed(currentRequest)
            var hops = 0
            while (response.code in REDIRECT_CODES && hops < MAX_REDIRECTS) {
                val location = response.header("Location")?.trim().orEmpty()
                if (location.isEmpty()) break
                val nextUrl = currentRequest.url.resolve(location)
                if (nextUrl == null || !StreamUrlResolver.isSafeHttpUrl(nextUrl.toString())) {
                    response.close()
                    throw IOException("Blocked unsafe HTTP redirect target")
                }
                val targetResolved = runCatching { dns.lookup(nextUrl.host) }.getOrNull()
                if (targetResolved.isNullOrEmpty()) {
                    response.close()
                    throw IOException("Blocked HTTP redirect to unresolved/unsafe host")
                }
                if (lanOnly && !targetResolved.all { com.dialbird.app.recording.SmbRecordingStorage.isAllowedLanInetAddress(it) }) {
                    response.close()
                    throw IOException("Blocked LAN-only redirect outside private LAN")
                }
                if (initialStartedPublic && targetResolved.any { StreamUrlResolver.isPrivateLanAddress(it) }) {
                    response.close()
                    throw IOException("Blocked cross-zone redirect from public host to LAN IP")
                }

                response.close()
                val sameOrigin = sameOrigin(currentRequest.url, nextUrl)
                val downgradeToHttp = (currentRequest.url.isHttps || httpsOrigins.isNotEmpty()) && !nextUrl.isHttps
                if (blockHttpsToHttpDowngrade) {
                    if (chainCarriedCredentials == null) {
                        chainCarriedCredentials = computeInitialCarriedCredentials()
                    }
                    if (downgradeToHttp && (
                            chainCarriedCredentials == true ||
                                StreamUrlResolver.containsKnownSecret(nextUrl, activeSecrets) ||
                                reusesNonTrivialHttpsSegments(httpsOrigins, nextUrl)
                            )
                    ) {
                        throw CredentialTransportException(downgraded = true)
                    }
                    if (!sameOrigin && !nextUrl.isHttps && StreamUrlResolver.containsKnownSecret(nextUrl, httpsOnlySecrets)) {
                        throw CredentialTransportException(downgraded = true)
                    }
                }
                val preserveMethod = response.code == 307 || response.code == 308
                if (!sameOrigin && preserveMethod && currentRequest.body != null) {
                    throw IOException("Provider redirected an authenticated form to another origin")
                }
                val nextBuilder = currentRequest.newBuilder().url(nextUrl)
                if (!preserveMethod && currentRequest.method != "GET" && currentRequest.method != "HEAD") {
                    nextBuilder.method("GET", null)
                }
                if (!sameOrigin || downgradeToHttp) {
                    // Strip sensitive custom/auth headers on cross-origin or HTTPS->HTTP redirects
                    for (name in currentRequest.headers.names()) {
                        if (name.lowercase(Locale.ROOT) !in SAFE_CROSS_ORIGIN_REDIRECT_HEADERS) {
                            nextBuilder.removeHeader(name)
                        }
                    }
                }
                currentRequest = nextBuilder.build()
                if (nextUrl.isHttps) {
                    httpsOrigins.add(nextUrl)
                }
                if (chainCarriedCredentials != true) {
                    val hopHttpProbe = nextUrl.newBuilder().scheme("http").build().toString()
                    if (!StreamUrlResolver.isCredentialSafeTransport(hopHttpProbe, credentialed = false, knownSecrets = activeSecrets)) {
                        chainCarriedCredentials = true
                    }
                }
                checkTransport(currentRequest, activeSecrets, httpsOnlySecrets, downgradeToHttp, blockHttpsToHttpDowngrade)
                response = chain.proceed(currentRequest)
                hops++
            }
            if (response.code in REDIRECT_CODES && hops >= MAX_REDIRECTS) {
                response.close()
                throw IOException("Too many redirects ($MAX_REDIRECTS)")
            }
            return response
        }

        private fun hasCredentialFormBody(
            body: okhttp3.RequestBody?,
            activeSecrets: Collection<String>,
        ): Boolean {
            val form = body as? okhttp3.FormBody ?: return false
            val credKeys = setOf("password", "pass", "pwd", "login", "username", "user", "token", "auth", "apikey", "api_key", "key", "secret")
            for (i in 0 until form.size) {
                val name = form.name(i).trim().lowercase(Locale.ROOT)
                val value = form.value(i).trim()
                if (value.isEmpty()) continue
                if (name in credKeys) return true
                if (activeSecrets.any { s -> s.length >= 3 && value.contains(s, ignoreCase = false) }) return true
            }
            return false
        }

        private fun checkTransport(
            request: Request,
            activeSecrets: Collection<String>,
            httpsOnlySecrets: Collection<String>,
            downgraded: Boolean = false,
            blockHttpsToHttpDowngrade: Boolean = false,
        ) {
            if (request.url.isHttps) return
            val hasPrivateHeaders = StreamUrlResolver.headersContainSensitiveMaterial(request.headers, activeSecrets)
            val hasCredBody = hasCredentialFormBody(request.body, activeSecrets)
            if (blockHttpsToHttpDowngrade) {
                if (hasPrivateHeaders || hasCredBody ||
                    !StreamUrlResolver.isCredentialSafeTransport(request.url.toString(), hasPrivateHeaders, activeSecrets) ||
                    !StreamUrlResolver.isSafePlaybackOrProviderTransport(
                        raw = request.url.toString(),
                        httpsOnlySecrets = httpsOnlySecrets,
                        enforceHttpsOnlySecrets = true,
                        hasPrivateHeaders = hasPrivateHeaders,
                    )
                ) {
                    throw CredentialTransportException(downgraded = downgraded)
                }
                return
            }
            if (!StreamUrlResolver.isSafePlaybackOrProviderTransport(
                    raw = request.url.toString(),
                    httpsOnlySecrets = httpsOnlySecrets,
                    enforceHttpsOnlySecrets = false,
                )
            ) {
                throw CredentialTransportException(downgraded = false)
            }
        }

        private fun reusesNonTrivialHttpsSegments(httpsOrigins: List<HttpUrl>, httpTarget: HttpUrl): Boolean {
            if (httpsOrigins.isEmpty()) return false
            val originTokens = HashSet<String>()
            for (origin in httpsOrigins) {
                collectNonTrivialTokens(origin, originTokens)
            }
            if (originTokens.isEmpty()) return false
            val targetTokens = HashSet<String>()
            collectNonTrivialTokens(httpTarget, targetTokens)
            return targetTokens.any { it in originTokens }
        }

        private fun collectNonTrivialTokens(url: HttpUrl, out: MutableSet<String>) {
            for (seg in url.pathSegments) {
                val clean = seg.trim()
                if (isNonTrivialToken(clean)) {
                    out.add(clean)
                    val decoded = StreamUrlResolver.decodePercentPreservingPlus(clean).trim()
                    if (isNonTrivialToken(decoded)) out.add(decoded)
                }
            }
            for (i in 0 until url.querySize) {
                val rawVal = url.queryParameterValue(i)?.trim().orEmpty()
                if (isNonTrivialToken(rawVal)) {
                    out.add(rawVal)
                }
            }
        }

        private fun isNonTrivialToken(token: String): Boolean {
            if (token.length < 4) return false
            val low = token.lowercase(Locale.ROOT)
            if (low in GENERIC_MEDIA_SEGMENTS) return false
            if (GENERIC_MEDIA_PREFIXES.any { low.startsWith(it) }) return false
            return true
        }
    }

    companion object {
        internal const val COIL_ACCEPT_HEADER = "image/jpeg,image/png,image/webp,image/*;q=0.8"
        private const val JELLYFIN_DISK_CACHE_DIR = "jellyfin_image_cache_v2"
        private const val LEGACY_JELLYFIN_DISK_CACHE_DIR = "jellyfin_image_cache"
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val SAFE_CROSS_ORIGIN_REDIRECT_HEADERS = setOf(
            "user-agent",
            "accept",
            "accept-encoding",
            "accept-language",
            "range",
        )
        private val GENERIC_MEDIA_SEGMENTS = setOf(
            "hls",
            "live",
            "vod",
            "dash",
            "media",
            "video",
            "audio",
            "stream",
            "streams",
            "channel",
            "channels",
            "playlist",
            "playlist.m3u8",
            "index",
            "index.m3u8",
            "master",
            "master.m3u8",
            "mono.m3u8",
            "manifest",
            "manifest.mpd",
            "chunklist",
            "chunklist.m3u8",
            "segments",
            "segment",
            "chunks",
            "chunk",
            "archive",
            "timeshift",
            "movie",
            "movies",
            "series",
            "play",
            "watch",
            "public",
            "free",
            "open",
            "auto",
            "iptv",
            "cdn",
            "edge",
            "origin",
            "content",
            "assets",
            "files",
            "feed",
            "feeds",
            "xmltv",
            "xmltv.xml",
            "epg.xml",
            "epg.xml.gz",
            "guide",
            "guide.xml",
            "1080p",
            "720p",
            "480p",
            "2160p",
        )
        private val GENERIC_MEDIA_PREFIXES = listOf(
            "index.",
            "playlist.",
            "master.",
            "chunklist",
            "manifest.",
            "mono.",
        )
        private val sharedDns = CachedIpv4FirstDns(negativeTtlMs = 15_000L)
        private val imageNegativeDns = CachedIpv4FirstDns(negativeTtlMs = 10 * 60_000L)

        /**
         * Shared guarded client. Untagged requests are fail-closed (private LAN blocked): every caller
         * that legitimately targets a private-LAN source (HDHomeRun, LAN M3U/Xtream/Stalker/Dispatcharr,
         * Jellyfin on LAN, LAN playback/recording/probes) tags an explicit [OriginZonePolicy] derived
         * from the source's own configured host. Clients derived via `newBuilder()` inherit this.
         */
        val sharedBaseClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(12, 2, TimeUnit.MINUTES))
                .dns(sharedDns)
                .addInterceptor(SafeRedirectAndSsrfInterceptor(sharedDns, defaultAllowPrivateLan = false))
                .addNetworkInterceptor(SocketZoneGuardInterceptor(defaultAllowPrivateLan = false))
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(true)
                .build()
        }

        internal fun createGuardedClient(
            upstreamDns: Dns = Dns.SYSTEM,
            activeSecretsProvider: () -> Collection<String> = StreamUrlResolver::activeConfiguredSecrets,
            httpsOnlySecretsProvider: () -> Collection<String> = StreamUrlResolver::httpsOnlyConfiguredSecrets,
            defaultAllowPrivateLan: Boolean = true,
            blockHttpsToHttpDowngrade: Boolean = false,
        ): OkHttpClient {
            val guardedDns = CachedIpv4FirstDns(upstreamDns)
            return OkHttpClient.Builder()
                .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
                .dns(guardedDns)
                .addInterceptor(
                    SafeRedirectAndSsrfInterceptor(
                        dns = guardedDns,
                        activeSecretsProvider = activeSecretsProvider,
                        httpsOnlySecretsProvider = httpsOnlySecretsProvider,
                        defaultAllowPrivateLan = defaultAllowPrivateLan,
                        blockHttpsToHttpDowngradeProvider = { blockHttpsToHttpDowngrade },
                    )
                )
                .addNetworkInterceptor(SocketZoneGuardInterceptor(defaultAllowPrivateLan = defaultAllowPrivateLan))
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(true)
                .build()
        }

        @Volatile
        var isCoilImageLoaderInitialized: Boolean = false
            private set

        private data class JellyfinArtworkAuthBinding(
            val origin: HttpUrl,
            val authHeader: String,
        )

        private val jellyfinLoaderLock = Any()
        private val diskCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @Volatile
        private var jellyfinImageLoaderRef: ImageLoader? = null

        @Volatile
        private var jellyfinPinnedOriginRef: HttpUrl? = null

        @Volatile
        private var jellyfinArtworkAuthRef: JellyfinArtworkAuthBinding? = null

        internal fun hasJellyfinImageLoader(): Boolean = jellyfinImageLoaderRef != null

        fun setJellyfinArtworkAuth(origin: HttpUrl?, authHeader: String?) {
            val cleanHeader = authHeader?.let(StreamUrlResolver::sanitizeHeaderValue).orEmpty()
            synchronized(jellyfinLoaderLock) {
                if (origin == null || cleanHeader.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(origin.toString())) {
                    jellyfinArtworkAuthRef = null
                    return
                }
                jellyfinArtworkAuthRef = JellyfinArtworkAuthBinding(origin = origin, authHeader = cleanHeader)
            }
        }

        fun clearJellyfinArtworkAuth() {
            synchronized(jellyfinLoaderLock) {
                jellyfinArtworkAuthRef = null
            }
        }

        internal fun resolveJellyfinArtworkAuthHeader(allowedOrigin: HttpUrl): String? {
            val binding = jellyfinArtworkAuthRef ?: return null
            if (!sameOrigin(binding.origin, allowedOrigin)) return null
            return binding.authHeader.takeIf { it.isNotBlank() }
        }

        fun clearNegativeDnsCache() {
            sharedDns.clearNegativeCache()
            imageNegativeDns.clearNegativeCache()
        }

        fun trimJellyfinImageMemoryCache(level: Int) {
            jellyfinImageLoaderRef?.let { loader ->
                runCatching { loader.memoryCache?.trimMemory(level) }
            }
        }

        fun clearJellyfinImageMemoryCache() {
            jellyfinImageLoaderRef?.let { loader ->
                runCatching { loader.memoryCache?.clear() }
            }
        }

        private fun rotateJellyfinDiskCacheToTrashLocked(appCtx: Context): File? {
            val cacheDir = File(appCtx.cacheDir, JELLYFIN_DISK_CACHE_DIR)
            if (!cacheDir.exists()) return null
            val trash = File(appCtx.cacheDir, "jellyfin_image_cache_trash_${System.nanoTime()}")
            if (cacheDir.renameTo(trash)) return trash
            // Rename failed: remove synchronously under jellyfinLoaderLock and return null so async cleanup never wipes the live DiskCache.
            runCatching { cacheDir.deleteRecursively() }
            return null
        }

        private fun deleteJellyfinTrashAsync(appCtx: Context, primaryTrash: File?) {
            diskCleanupScope.launch {
                if (primaryTrash != null) {
                    runCatching { primaryTrash.deleteRecursively() }
                }
                val legacyDir = File(appCtx.cacheDir, LEGACY_JELLYFIN_DISK_CACHE_DIR)
                if (legacyDir.exists()) {
                    runCatching { legacyDir.deleteRecursively() }
                }
                appCtx.cacheDir
                    .listFiles { f -> f.isDirectory && f.name.startsWith("jellyfin_image_cache_trash_") }
                    ?.forEach { leftover -> runCatching { leftover.deleteRecursively() } }
            }
        }

        @OptIn(ExperimentalCoilApi::class)
        fun evictJellyfinDiskCacheKeysAsync(
            @Suppress("UNUSED_PARAMETER") context: Context,
            keys: Collection<String>,
        ) {
            val cleanKeys = keys.asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .toList()
            if (cleanKeys.isEmpty()) return
            val loader = jellyfinImageLoaderRef ?: return
            for (k in cleanKeys) {
                runCatching { loader.memoryCache?.remove(MemoryCache.Key(k)) }
            }
            diskCleanupScope.launch {
                val disk = loader.diskCache ?: return@launch
                for (k in cleanKeys) {
                    runCatching { disk.remove(k) }
                }
            }
        }

        fun shutdownJellyfinImageLoader(context: Context? = null) {
            val appCtx = context?.applicationContext
            val trashDir = synchronized(jellyfinLoaderLock) {
                jellyfinArtworkAuthRef = null
                val prev = jellyfinImageLoaderRef
                jellyfinImageLoaderRef = null
                jellyfinPinnedOriginRef = null
                if (prev != null) {
                    runCatching { prev.memoryCache?.clear() }
                    runCatching { prev.shutdown() }
                }
                if (appCtx != null) rotateJellyfinDiskCacheToTrashLocked(appCtx) else null
            }
            if (appCtx != null) {
                deleteJellyfinTrashAsync(appCtx, trashDir)
            }
        }

        internal fun isRetryableStaleStreamIo(e: IOException): Boolean =
            generateSequence<Throwable>(e) { it.cause }.take(6).any { t ->
                t is java.io.EOFException ||
                    t is java.net.SocketException ||
                    t is java.net.ProtocolException ||
                    t is StreamResetException ||
                    t is ConnectionShutdownException ||
                    t.message?.contains("unexpected end of stream", ignoreCase = true) == true
            }

        private fun validateJellyfinArtworkResponse(resp: Response): Response {
            if (!resp.isSuccessful) return resp
            val body = resp.body
            if (body == null || body.contentLength() == 0L) {
                resp.close()
                throw NonImageArtworkResponseException("empty")
            }
            val mediaType = body.contentType() ?: resp.header("Content-Type")?.toMediaTypeOrNull()
            if (mediaType != null) {
                val type = mediaType.type.lowercase(Locale.ROOT)
                val subtype = mediaType.subtype.lowercase(Locale.ROOT)
                if (type == "text" || "json" in subtype || "xml" in subtype || "html" in subtype) {
                    resp.close()
                    throw NonImageArtworkResponseException("$type/$subtype")
                }
            } else {
                val rawCt = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (rawCt.isNotEmpty() && (rawCt.startsWith("text/") || "json" in rawCt || "xml" in rawCt || "html" in rawCt)) {
                    resp.close()
                    throw NonImageArtworkResponseException(rawCt)
                }
            }
            return resp
        }

        internal fun createJellyfinArtworkHttpClient(
            allowedOrigin: HttpUrl,
            upstreamDns: Dns? = null,
            authHeaderProvider: () -> String? = { resolveJellyfinArtworkAuthHeader(allowedOrigin) },
            strictHttpsProvider: () -> Boolean = StreamUrlResolver::isStrictHttpsCredentialsEnabled,
        ): OkHttpClient {
            val allowLan = StreamUrlResolver.isPrivateLanHostString(allowedOrigin.host)
            val effectiveDns = if (upstreamDns != null) CachedIpv4FirstDns(upstreamDns) else sharedDns
            return sharedBaseClient.newBuilder()
                .apply {
                    interceptors().clear()
                    networkInterceptors().clear()
                }
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(4, 15, TimeUnit.SECONDS))
                .dns(effectiveDns)
                .addInterceptor { chain ->
                    val req = chain.request()
                    if (!sameOrigin(req.url, allowedOrigin)) {
                        throw IOException("Blocked cross-origin Jellyfin artwork request")
                    }
                    val strictHttps = strictHttpsProvider()
                    val builder = req.newBuilder()
                        .header("Accept", COIL_ACCEPT_HEADER)
                        .header("User-Agent", StreamUrlResolver.DEFAULT_USER_AGENT)
                        .tag(
                            OriginZonePolicy::class.java,
                            OriginZonePolicy(
                                allowPrivateLan = allowLan,
                                rootOriginHost = allowedOrigin.host,
                            ),
                        )
                    val authHeader = authHeaderProvider()?.let(StreamUrlResolver::sanitizeHeaderValue).orEmpty()
                    if (authHeader.isNotEmpty() && isTrustedJellyfinAuthOrigin(req.url, allowedOrigin) && (req.url.isHttps || !strictHttps)) {
                        builder.header("Authorization", authHeader)
                    }
                    val prepared = builder.build()
                    val resp = try {
                        chain.proceed(prepared)
                    } catch (e: IOException) {
                        if (!prepared.method.equals("GET", ignoreCase = true) ||
                            chain.call().isCanceled() ||
                            !isRetryableStaleStreamIo(e)
                        ) {
                            throw e
                        }
                        chain.proceed(prepared.newBuilder().header("Connection", "close").build())
                    }
                    validateJellyfinArtworkResponse(resp)
                }
                .addInterceptor(
                    SafeRedirectAndSsrfInterceptor(
                        dns = effectiveDns,
                        defaultAllowPrivateLan = false,
                        blockHttpsToHttpDowngradeProvider = { false },
                    ),
                )
                .addInterceptor { chain ->
                    val req = chain.request()
                    val strictHttps = strictHttpsProvider()
                    if (!isAllowedJellyfinArtworkUrl(req.url, allowedOrigin, strictHttps = strictHttps)) {
                        throw IOException("Blocked redirected cross-origin Jellyfin artwork request")
                    }
                    val isCrossHost = !req.url.host.equals(allowedOrigin.host, ignoreCase = true)
                    val builder = req.newBuilder()
                    if (isCrossHost) {
                        val resolved = runCatching { effectiveDns.lookup(req.url.host) }.getOrNull()
                        if (resolved.isNullOrEmpty() || resolved.any { StreamUrlResolver.isPrivateLanAddress(it) }) {
                            throw IOException("Blocked redirected cross-origin Jellyfin artwork request to private LAN IP")
                        }
                        builder.tag(OriginZonePolicy::class.java, OriginZonePolicy(allowPrivateLan = false, lanOnly = false))
                    }
                    if (!isTrustedJellyfinAuthOrigin(req.url, allowedOrigin)) {
                        builder.removeHeader("Authorization")
                    } else if (req.header("Authorization").isNullOrBlank()) {
                        val authHeader = authHeaderProvider()?.let(StreamUrlResolver::sanitizeHeaderValue).orEmpty()
                        if (authHeader.isNotEmpty() && (req.url.isHttps || !strictHttps)) {
                            builder.header("Authorization", authHeader)
                        }
                    }
                    chain.proceed(builder.build())
                }
                .addNetworkInterceptor { chain ->
                    val req = chain.request()
                    if (!isAllowedJellyfinArtworkUrl(req.url, allowedOrigin, strictHttps = strictHttpsProvider())) {
                        throw IOException("Blocked redirected cross-origin Jellyfin artwork request")
                    }
                    if (!isTrustedJellyfinAuthOrigin(req.url, allowedOrigin) && !req.header("Authorization").isNullOrBlank()) {
                        throw IOException("Blocked unauthorized cross-origin Jellyfin artwork credential header")
                    }
                    chain.proceed(req)
                }
                .addNetworkInterceptor(SocketZoneGuardInterceptor(defaultAllowPrivateLan = false))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .callTimeout(35, TimeUnit.SECONDS)
                .build()
        }

        /**
         * Returns a lazy Coil [ImageLoader] strictly pinned to [allowedOrigin] (`scheme`, `host`, `port`).
         * Stays unallocated (`null`) until Jellyfin is enabled and rendered, and permits private LAN
         * sockets ONLY for the exact configured Jellyfin origin while keeping IPTV logo SSRF blocks intact.
         */
        @OptIn(ExperimentalCoroutinesApi::class)
        fun jellyfinImageLoader(context: Context, allowedOrigin: HttpUrl?): ImageLoader? {
            if (allowedOrigin == null) return null
            if (!StreamUrlResolver.isSafeHttpUrl(allowedOrigin.toString())) return null
            val existing = jellyfinImageLoaderRef
            val existingOrigin = jellyfinPinnedOriginRef
            if (existing != null && existingOrigin != null && sameOrigin(existingOrigin, allowedOrigin)) {
                return existing
            }
            val appCtx = context.applicationContext
            val trashDir: File?
            val created: ImageLoader
            synchronized(jellyfinLoaderLock) {
                val cur = jellyfinImageLoaderRef
                val curOrigin = jellyfinPinnedOriginRef
                if (cur != null && curOrigin != null && sameOrigin(curOrigin, allowedOrigin)) {
                    return cur
                }
                if (cur != null) {
                    runCatching { cur.memoryCache?.clear() }
                    runCatching { cur.shutdown() }
                }
                trashDir = if (cur != null) rotateJellyfinDiskCacheToTrashLocked(appCtx) else null
                val diskCapBytes = DeviceProfile.budgetedDiskCacheBytes(
                    cacheDir = appCtx.cacheDir,
                    maxCapBytes = 40L * 1024L * 1024L,
                    minFreeBytes = 200L * 1024L * 1024L,
                )
                created = ImageLoader.Builder(appCtx)
                    .okHttpClient { createJellyfinArtworkHttpClient(allowedOrigin) }
                    .networkObserverEnabled(false)
                    .allowHardware(false)
                    .allowRgb565(false)
                    .fetcherDispatcher(Dispatchers.IO.limitedParallelism(3))
                    .decoderDispatcher(Dispatchers.Default.limitedParallelism(2))
                    .memoryCache {
                        MemoryCache.Builder(appCtx)
                            .maxSizeBytes((DeviceProfile.coilMemoryCacheBytes(appCtx) / 2).coerceAtLeast(4 * 1024 * 1024))
                            .build()
                    }
                    .apply {
                        if (diskCapBytes > 0L) {
                            diskCache {
                                DiskCache.Builder()
                                    .directory(File(appCtx.cacheDir, JELLYFIN_DISK_CACHE_DIR))
                                    .maxSizeBytes(diskCapBytes)
                                    .build()
                            }
                        } else {
                            diskCache(null)
                            diskCachePolicy(coil.request.CachePolicy.DISABLED)
                        }
                    }
                    .respectCacheHeaders(false)
                    .crossfade(false)
                    .build()
                jellyfinImageLoaderRef = created
                jellyfinPinnedOriginRef = allowedOrigin
            }
            deleteJellyfinTrashAsync(appCtx, trashDir)
            return created
        }

        internal fun isTrustedJellyfinAuthOrigin(candidate: HttpUrl, allowedOrigin: HttpUrl): Boolean =
            candidate.host.equals(allowedOrigin.host, ignoreCase = true) &&
                (candidate.scheme.equals(allowedOrigin.scheme, ignoreCase = true) || (!allowedOrigin.isHttps && candidate.isHttps))

        internal fun isAllowedJellyfinArtworkUrl(
            candidate: HttpUrl,
            allowedOrigin: HttpUrl,
            strictHttps: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
        ): Boolean {
            if (!StreamUrlResolver.isSafeHttpUrl(candidate.toString())) return false
            if (sameOrigin(candidate, allowedOrigin)) return true
            if (strictHttps && allowedOrigin.isHttps && !candidate.isHttps) return false
            if (candidate.host.equals(allowedOrigin.host, ignoreCase = true)) {
                return true
            }
            return StreamUrlResolver.isPublicNonLanHttpUrl(candidate.toString())
        }

        private fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
            a.scheme.equals(b.scheme, ignoreCase = true) &&
                a.host.equals(b.host, ignoreCase = true) &&
                a.port == b.port

        @OptIn(ExperimentalCoroutinesApi::class)
        fun createCoilImageLoader(context: Context): ImageLoader {
            isCoilImageLoaderInitialized = true
            // Channel logos should never probe private LAN/router endpoints from public playlists.
            // Defer OkHttpClient construction off the Main thread until the first image load.
            val appCtx = context.applicationContext
            val diskCapBytes = DeviceProfile.budgetedDiskCacheBytes(
                cacheDir = appCtx.cacheDir,
                maxCapBytes = 100L * 1024L * 1024L,
                minFreeBytes = 200L * 1024L * 1024L,
            )
            return ImageLoader.Builder(appCtx)
                .okHttpClient {
                    OkHttpClient.Builder()
                        .connectionPool(ConnectionPool(6, 1, TimeUnit.MINUTES))
                        .dns(imageNegativeDns)
                        .addInterceptor { chain ->
                            val original = chain.request()
                            val builder = original.newBuilder()
                                .header("Accept", COIL_ACCEPT_HEADER)
                            // Logos/posters from public playlists never reach private LAN hosts. The only
                            // exception is artwork served by a host the user configured as a private-LAN
                            // source (e.g. a LAN Dispatcharr/M3U server's own logo cache), pinned to that
                            // origin (host + port).
                            val lanOrigin = LanArtworkOriginPolicy.pinnedLanOriginFor(
                                original.url.host,
                                original.url.port,
                                LanArtworkOriginPolicy.configuredLanOrigins(),
                            )
                            if (lanOrigin != null) {
                                builder.tag(
                                    OriginZonePolicy::class.java,
                                    OriginZonePolicy(allowPrivateLan = true, rootOriginHost = original.url.host),
                                )
                                builder.tag(LanArtworkOriginPolicy.Pin::class.java, lanOrigin)
                            } else {
                                builder.tag(OriginZonePolicy::class.java, OriginZonePolicy(allowPrivateLan = false))
                            }
                            chain.proceed(builder.build())
                        }
                        .addInterceptor(
                            SafeRedirectAndSsrfInterceptor(
                                dns = imageNegativeDns,
                                defaultAllowPrivateLan = false,
                                blockHttpsToHttpDowngradeProvider = { false },
                            )
                        )
                        .addNetworkInterceptor(LanArtworkOriginPolicy.hopGuardNetworkInterceptor())
                        .addNetworkInterceptor(SocketZoneGuardInterceptor(defaultAllowPrivateLan = false))
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .connectTimeout(8, TimeUnit.SECONDS)
                        .readTimeout(15, TimeUnit.SECONDS)
                        .callTimeout(20, TimeUnit.SECONDS)
                        .build()
                }
                .networkObserverEnabled(false)
                .fetcherDispatcher(Dispatchers.IO.limitedParallelism(4))
                .decoderDispatcher(Dispatchers.Default.limitedParallelism(2))
                .memoryCache {
                    MemoryCache.Builder(appCtx)
                        .maxSizeBytes(DeviceProfile.coilMemoryCacheBytes(appCtx))
                        .build()
                }
                .apply {
                    if (diskCapBytes > 0L) {
                        diskCache {
                            DiskCache.Builder()
                                .directory(File(appCtx.cacheDir, "image_cache"))
                                .maxSizeBytes(diskCapBytes)
                                .build()
                        }
                    } else {
                        diskCache(null)
                        diskCachePolicy(coil.request.CachePolicy.DISABLED)
                    }
                }
                .allowRgb565(true)
                .allowHardware(true)
                .respectCacheHeaders(false)
                .crossfade(false)
                .build()
        }
    }
}

/**
 * Private-LAN artwork policy for the shared Coil image loader (channel logos, VOD posters).
 *
 * Policy: artwork URLs come from playlists/providers and are untrusted, so private-LAN destinations
 * are blocked by default. They are allowed only when the artwork host is itself the host of a
 * private-LAN source the user explicitly configured (HDHomeRun, LAN M3U/Xtream/Stalker server,
 * LAN Dispatcharr whose playlist points logos at its own `/api/channels/logos/...` cache, or a LAN
 * EPG URL), matched on host AND port. Such requests are pinned to that origin: any redirect hop to
 * a *different* host or port must land on a public address. Public-host artwork is unaffected
 * (still public-only).
 *
 * The registry is global (Coil has no per-source context), so it is deliberately narrow: pinning the
 * port as well as the host means an untrusted (e.g. public) playlist can at most point logo GETs at
 * the configured LAN service itself (e.g. Dispatcharr on :9191), never at other services on the same
 * machine (NAS admin UI, router pages, ...). Ports 80 and 443 are treated as one web origin so an
 * HTTPS reverse proxy that emits http:// logo URLs (or vice versa) keeps working.
 *
 * The registry is refreshed from the configured source secrets (see
 * [com.dialbird.app.data.config.StreamUrlResolver.updateActiveConfiguredSecrets]).
 */
object LanArtworkOriginPolicy {
    /**
     * A configured private-LAN source origin (normalized host + port key, see [portKey]); also the
     * request tag marking an artwork request pinned to that origin.
     */
    data class Pin(val host: String, val port: Int)

    /** Port key shared by the default web ports 80 and 443. */
    const val DEFAULT_WEB_PORT_KEY = 0

    private val lanOriginsRef = java.util.concurrent.atomic.AtomicReference<Set<Pin>>(emptySet())

    fun configuredLanOrigins(): Set<Pin> = lanOriginsRef.get()

    fun updateFromSecrets(allSecrets: Collection<com.dialbird.app.data.config.SourceSecrets>) {
        lanOriginsRef.set(lanSourceOrigins(allSecrets))
    }

    fun clear() {
        lanOriginsRef.set(emptySet())
    }

    fun portKey(port: Int): Int = if (port == 80 || port == 443) DEFAULT_WEB_PORT_KEY else port

    /** Pure: the normalized private-LAN origins (host + port key) of every user-configured source endpoint. */
    fun lanSourceOrigins(allSecrets: Collection<com.dialbird.app.data.config.SourceSecrets>): Set<Pin> {
        val out = LinkedHashSet<Pin>()
        for (s in allSecrets) {
            val endpoints = listOf(
                s.playlistUrl,
                s.xtreamBaseUrl,
                s.xtreamBackupBaseUrl,
                s.portalUrl,
                s.epgUrl,
                s.hdhomerunHost,
                s.dispatcharrUrl,
            )
            for (raw in endpoints) {
                val origin = configuredOriginOf(raw) ?: continue
                if (StreamUrlResolver.isSafeHostString(origin.host) && StreamUrlResolver.isPrivateLanHostString(origin.host)) {
                    out.add(origin)
                }
            }
        }
        return out
    }

    /**
     * Pure: returns the pinned LAN origin when [requestHost]:[requestPort] exactly matches a
     * configured private-LAN source origin, else `null` (artwork must stay on the public Internet).
     */
    fun pinnedLanOriginFor(requestHost: String, requestPort: Int, configuredLanOrigins: Set<Pin>): Pin? {
        if (configuredLanOrigins.isEmpty()) return null
        val host = normalizeHost(requestHost)
        if (host.isEmpty()) return null
        val candidate = Pin(host, portKey(requestPort))
        return candidate.takeIf { it in configuredLanOrigins && StreamUrlResolver.isPrivateLanHostString(host) }
    }

    /**
     * Pure: whether a (possibly redirected) hop of a pinned artwork request may use a socket whose
     * peer is ([peerIsPrivateLan]) on the private LAN. Only the pinned origin may be private.
     */
    fun isHopAllowed(pin: Pin, hopHost: String, hopPort: Int, peerIsPrivateLan: Boolean): Boolean =
        !peerIsPrivateLan || (normalizeHost(hopHost) == pin.host && portKey(hopPort) == pin.port)

    /** Pure: the normalized origin pin (host + port key) of [host]:[port]. */
    fun pinOf(host: String, port: Int): Pin = Pin(normalizeHost(host), portKey(port))

    /**
     * Network interceptor: a LAN-pinned artwork request (tagged with a [Pin]) may only touch a private-LAN
     * socket on its own configured origin; redirects elsewhere must stay on the public Internet.
     */
    fun hopGuardNetworkInterceptor(): Interceptor = Interceptor { chain ->
        val req = chain.request()
        val pin = req.tag(Pin::class.java)
        val peerAddr = chain.connection()?.socket()?.inetAddress
        if (pin != null && peerAddr != null &&
            !isHopAllowed(pin, req.url.host, req.url.port, StreamUrlResolver.isPrivateLanAddress(peerAddr))
        ) {
            runCatching { chain.connection()?.socket()?.close() }
            throw IOException("Blocked LAN artwork redirect to a different private LAN host")
        }
        chain.proceed(req)
    }

    private fun configuredOriginOf(raw: String): Pin? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("content://", ignoreCase = true)) return null
        val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
        val parsed = withScheme.toHttpUrlOrNull() ?: return null
        val host = normalizeHost(parsed.host)
        if (host.isEmpty()) return null
        return Pin(host, portKey(parsed.port))
    }

    private fun normalizeHost(rawHost: String): String {
        var host = rawHost.trim().lowercase(Locale.ROOT)
        while (host.endsWith('.')) host = host.dropLast(1)
        if (host.startsWith("[") && host.endsWith("]") && host.length > 2) host = host.substring(1, host.length - 1)
        return host
    }
}
