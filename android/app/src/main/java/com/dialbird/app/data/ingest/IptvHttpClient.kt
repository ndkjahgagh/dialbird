package com.dialbird.app.data.ingest

import android.content.Context
import coil.ImageLoader
import com.dialbird.app.data.config.StreamUrlResolver
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal class CredentialTransportException(downgraded: Boolean) : IOException(
    if (downgraded) "Provider redirected to HTTP with credentials. Ask for an HTTPS stream URL."
    else "This provider request requires HTTPS to protect credentials"
) {
    companion object {
        fun find(cause: Throwable): CredentialTransportException? =
            generateSequence(cause) { it.cause }.filterIsInstance<CredentialTransportException>().firstOrNull()
    }
}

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
    ): Response {
        val req = buildRequest(url, userAgent, headers, etag = "", lastModified = "")
        val call = client.newCall(req)
        SyncRequests.register(call)
        val resp = call.execute()
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            throw IOException("HTTP $code")
        }
        return resp
    }

    fun openStreamConditional(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        etag: String = "",
        lastModified: String = "",
        longGuideImport: Boolean = false,
    ): ConditionalHttpResult {
        val req = buildRequest(url, userAgent, headers, etag = etag, lastModified = lastModified)
        val call = client.newCall(req)
        // The call remains open while SAX parses and Room stages batches. A large guide
        // can make continuous progress beyond the interactive request deadline on a TV.
        if (longGuideImport) call.timeout().timeout(20, TimeUnit.MINUTES)
        SyncRequests.register(call)
        val resp = call.execute()
        if (resp.code == 304) {
            resp.close()
            if (resp.request.header("If-None-Match").isNullOrBlank() && resp.request.header("If-Modified-Since").isNullOrBlank()) {
                throw IOException("Unexpected 304 for an unconditional request")
            }
            return ConditionalHttpResult.NotModified
        }
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            throw IOException("HTTP $code")
        }
        val newEtag = resp.header("ETag").orEmpty().trim()
        val newLastMod = resp.header("Last-Modified").orEmpty().trim()
        return ConditionalHttpResult.Modified(
            response = resp,
            etag = newEtag,
            lastModified = newLastMod,
        )
    }

    fun fetchText(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 16 * 1024 * 1024,
    ): String {
        openStream(url, userAgent, headers).use { resp ->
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
    ): Request {
        val safeUa = StreamUrlResolver.sanitizeHeaderValue(userAgent).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", safeUa)
            .header("Accept", "*/*")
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

    private class CachedIpv4FirstDns : Dns {
        private data class Entry(val addresses: List<InetAddress>, val expiresAtMs: Long)
        private val cache = ConcurrentHashMap<String, Entry>()

        override fun lookup(hostname: String): List<InetAddress> {
            val cleanHost = hostname.trim()
            if (!StreamUrlResolver.isSafeHostString(cleanHost)) {
                throw UnknownHostException("Blocked unsafe host: $cleanHost")
            }
            val now = System.currentTimeMillis()
            val hit = cache[cleanHost]
            if (hit != null && hit.expiresAtMs > now && hit.addresses.isNotEmpty()) {
                return hit.addresses
            }
            val raw = Dns.SYSTEM.lookup(cleanHost)
            val safe = raw.filter { !StreamUrlResolver.isBlockedSpecialAddress(it) }
            if (safe.isEmpty()) {
                throw UnknownHostException("Host resolved exclusively to blocked special addresses: $cleanHost")
            }
            val ordered = safe.sortedBy { if (it is Inet4Address) 0 else 1 }
            if (cache.size >= 512) {
                cache.clear()
            }
            cache[cleanHost] = Entry(ordered, now + 90_000L)
            return ordered
        }
    }

    private class SafeRedirectAndSsrfInterceptor(
        private val dns: CachedIpv4FirstDns,
        private val activeSecretsProvider: () -> Collection<String> = StreamUrlResolver::activeConfiguredSecrets,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val initialRequest = chain.request()
            val initialUrl = initialRequest.url
            val activeSecrets = activeSecretsProvider()
            checkTransport(initialRequest, activeSecrets)
            if (!StreamUrlResolver.isSafeHttpUrl(initialUrl.toString())) {
                throw IOException("Blocked unsafe URL scheme or host")
            }
            val initialHasPrivateHeaders = initialRequest.headers.names().any { it.lowercase(Locale.ROOT) !in PUBLIC_HTTP_HEADERS }
            val initialHttpProbe = initialUrl.newBuilder().scheme("http").build().toString()
            var chainCarriedCredentials = initialHasPrivateHeaders ||
                !StreamUrlResolver.isCredentialSafeTransport(initialHttpProbe, credentialed = false, knownSecrets = activeSecrets)
            val httpsOrigins = ArrayList<HttpUrl>(2)
            if (initialUrl.isHttps) {
                httpsOrigins.add(initialUrl)
            }
            val initialResolved = runCatching { dns.lookup(initialUrl.host) }.getOrDefault(emptyList())
            val initialStartedPublic = initialResolved.isNotEmpty() && initialResolved.none { StreamUrlResolver.isPrivateLanAddress(it) }

            var currentRequest = initialRequest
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
                if (initialStartedPublic && targetResolved.any { StreamUrlResolver.isPrivateLanAddress(it) }) {
                    response.close()
                    throw IOException("Blocked cross-zone redirect from public host to LAN IP")
                }

                response.close()
                val sameOrigin = sameOrigin(currentRequest.url, nextUrl)
                val downgradeToHttp = (currentRequest.url.isHttps || httpsOrigins.isNotEmpty()) && !nextUrl.isHttps
                if (downgradeToHttp && (
                        chainCarriedCredentials ||
                            StreamUrlResolver.containsKnownSecret(nextUrl, activeSecrets) ||
                            reusesNonTrivialHttpsSegments(httpsOrigins, nextUrl)
                        )
                ) {
                    throw CredentialTransportException(downgraded = true)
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
                val hopHttpProbe = nextUrl.newBuilder().scheme("http").build().toString()
                if (!StreamUrlResolver.isCredentialSafeTransport(hopHttpProbe, credentialed = false, knownSecrets = activeSecrets)) {
                    chainCarriedCredentials = true
                }
                checkTransport(currentRequest, activeSecrets, downgradeToHttp)
                response = chain.proceed(currentRequest)
                hops++
            }
            if (response.code in REDIRECT_CODES && hops >= MAX_REDIRECTS) {
                response.close()
                throw IOException("Too many redirects ($MAX_REDIRECTS)")
            }
            return response
        }

        private fun checkTransport(request: Request, activeSecrets: Collection<String>, downgraded: Boolean = false) {
            if (request.url.isHttps) return
            val hasPrivateHeaders = request.headers.names().any { it.lowercase(Locale.ROOT) !in PUBLIC_HTTP_HEADERS }
            if (downgraded) {
                if (!StreamUrlResolver.isCredentialSafeTransport(request.url.toString(), hasPrivateHeaders, activeSecrets)) {
                    throw CredentialTransportException(downgraded = true)
                }
                return
            }
            if (!StreamUrlResolver.isSafePlaybackOrProviderTransport(request.url.toString())) {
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

        private fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
            a.scheme.equals(b.scheme, ignoreCase = true) &&
                a.host.equals(b.host, ignoreCase = true) &&
                a.port == b.port
    }

    companion object {
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val SAFE_CROSS_ORIGIN_REDIRECT_HEADERS = setOf(
            "user-agent",
            "accept",
            "accept-encoding",
            "accept-language",
            "range",
        )
        private val PUBLIC_HTTP_HEADERS = StreamUrlResolver.PUBLIC_HTTP_HEADERS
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
        private val sharedDns = CachedIpv4FirstDns()

        val sharedBaseClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(12, 2, TimeUnit.MINUTES))
                .dns(sharedDns)
                .addInterceptor(SafeRedirectAndSsrfInterceptor(sharedDns))
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(true)
                .build()
        }

        fun createCoilImageLoader(context: Context): ImageLoader {
            val imageHttp = sharedBaseClient.newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .build()
            return ImageLoader.Builder(context.applicationContext)
                .okHttpClient(imageHttp)
                .crossfade(false)
                .build()
        }
    }
}
