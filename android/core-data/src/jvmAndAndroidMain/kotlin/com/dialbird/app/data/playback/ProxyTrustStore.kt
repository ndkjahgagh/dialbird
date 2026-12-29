package com.dialbird.app.data.playback

import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.PlatformTrust
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier

/**
 * TLS trust store, DNS guards, default OkHttpClient factory, and bounded LRU derived-client
 * cache for [OriginBoundPlaybackProxy].
 *
 * Uses [PlatformTrust.current] for the same desktop OS roots and deny rules as provider sync.
 */
internal object ProxyTrustStore {
    internal const val MAX_DERIVED_CLIENTS = 16

    internal fun applyTo(builder: OkHttpClient.Builder): OkHttpClient.Builder = PlatformTrust.applyTo(builder)

    private val plexDirectAwareDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            LanHostAddressPolicy.parsePlexDirectIpBytes(hostname)?.let { bytes ->
                return listOf(InetAddress.getByAddress(hostname, bytes))
            }
            return Dns.SYSTEM.lookup(hostname)
        }
    }

    // H43 / M225: Match sharedDns 15s negative TTL and honor Public DNS-over-HTTPS for playback hosts.
    internal val guardedDns = createGuardedDns()

    internal fun createGuardedDns(
        upstreamDns: Dns = plexDirectAwareDns,
        dohExecutor: ((okhttp3.Request) -> ByteArray?)? = null,
    ) = IptvHttpClient.CachedIpv4FirstDns(
        upstreamDns, negativeTtlMs = 15_000L, dohExecutor = dohExecutor, allowDoh = true,
    )

    internal val loopbackOnlyDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addrs = Dns.SYSTEM.lookup(hostname).filter { it.isLoopbackAddress }
            if (addrs.isEmpty()) {
                throw UnknownHostException("Blocked non-loopback address for loopback proxy target: $hostname")
            }
            return addrs
        }
    }

    internal val loopbackOnlySocketGuard: Interceptor = Interceptor { chain ->
        val peerAddr = chain.connection()?.socket()?.inetAddress
        if (peerAddr == null || !peerAddr.isLoopbackAddress) {
            runCatching { chain.connection()?.socket()?.close() }
            throw IOException("Blocked non-loopback or unresolved socket connection for loopback proxy session")
        }
        chain.proceed(chain.request())
    }

    /**
     * Network interceptor verifying that when a request is permitted to reach a private-LAN origin
     * with pinned origin IP(s), the actually connected socket peer belongs to that pinned set
     * (blocking mid-request DNS-rebinding pivots to unrelated LAN hosts).
     */
    internal val pinnedOriginSocketGuard: Interceptor = Interceptor { chain ->
        val req = chain.request()
        val pinPolicy = req.tag(ProxySsrfPolicy.PinnedOriginPolicy::class.java)
        val peerAddr = chain.connection()?.socket()?.inetAddress
        if (peerAddr == null) {
            runCatching { chain.connection()?.socket()?.close() }
            throw IOException("Blocked socket connection with unresolved peer address")
        }
        if (pinPolicy != null && !peerAddr.isLoopbackAddress) {
            if (com.dialbird.app.data.config.StreamUrlResolver.isBlockedSpecialAddress(peerAddr)) {
                runCatching { chain.connection()?.socket()?.close() }
                throw IOException("Blocked socket connection to special address")
            }
            if (com.dialbird.app.data.config.StreamUrlResolver.isPrivateLanAddress(peerAddr)) {
                if (!pinPolicy.allowPrivateLan) {
                    runCatching { chain.connection()?.socket()?.close() }
                    throw IOException("Blocked cross-origin socket connection to private LAN IP")
                }
                if (pinPolicy.pinnedPrivateIps.isNotEmpty()) {
                    val peerIp = ProxySsrfPolicy.canonicalIp(peerAddr)
                    if (peerIp !in pinPolicy.pinnedPrivateIps) {
                        runCatching { chain.connection()?.socket()?.close() }
                        throw IOException("Blocked socket connection to unpinned private LAN IP")
                    }
                }
            }
        }
        chain.proceed(req)
    }

    /**
     * M226: Bounded, RFC-matching in-memory [okhttp3.CookieJar] for the playback proxy so
     * upstream `Set-Cookie` headers from redirects and rewritten HLS/DASH manifests are sent on
     * subsequent same-origin variant/key/segment requests without leaking cross-origin.
     */
    internal class PlaybackProxyCookieJar(
        private val maxCookies: Int = 256,
    ) : okhttp3.CookieJar {
        // Cookie.matches alone allows sibling hosts through Domain and ignores ports.
        // Scope both writes and reads to the exact origin that issued the cookie.
        private data class CookieKey(
            val origin: OriginBoundPlaybackProxy.OriginKey,
            val name: String,
            val domain: String,
            val path: String,
        )

        private fun origin(url: okhttp3.HttpUrl) =
            OriginBoundPlaybackProxy.OriginKey(url.scheme, url.host, url.port)


        private val lock = Any()
        private val store = LinkedHashMap<CookieKey, okhttp3.Cookie>(32)

        override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
            if (cookies.isEmpty()) return
            val now = System.currentTimeMillis()
            synchronized(lock) {
                pruneExpiredLocked(now)
                for (cookie in cookies) {
                    val key = CookieKey(origin(url), cookie.name, cookie.domain, cookie.path)
                    store.remove(key)
                    if (cookie.expiresAt > now) {
                        store[key] = cookie
                    }
                }
                while (store.size > maxCookies) {
                    val oldest = store.keys.firstOrNull() ?: break
                    store.remove(oldest)
                }
            }
        }

        override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> {
            val now = System.currentTimeMillis()
            synchronized(lock) {
                pruneExpiredLocked(now)
                val issuer = origin(url)
                return store.mapNotNull { (key, cookie) ->
                    cookie.takeIf { key.origin == issuer && it.matches(url) }
                }
            }
        }

        fun clear() {
            synchronized(lock) { store.clear() }
        }

        private fun pruneExpiredLocked(nowMs: Long) {
            val it = store.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.expiresAt <= nowMs) it.remove()
            }
        }
    }

    fun defaultClient(cookieJar: okhttp3.CookieJar = PlaybackProxyCookieJar()): OkHttpClient = applyTo(OkHttpClient.Builder())
        // The socket guards below judge the connected peer, which must be the origin and not a system proxy.
        .proxy(Proxy.NO_PROXY)
        .dns(guardedDns)
        .cookieJar(cookieJar)
        .addNetworkInterceptor(IptvHttpClient.SocketZoneGuardInterceptor(defaultAllowPrivateLan = false))
        .addNetworkInterceptor(pinnedOriginSocketGuard)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * The upstream connections of one proxy session. Sessions never share a pool, so ending one closes its idle
     * keep-alive sockets at once and leaves those of every other session open.
     */
    internal class SessionConnections {
        private val pool = ConnectionPool(4, 30, TimeUnit.SECONDS)
        private val clients = ConcurrentHashMap<OkHttpClient, OkHttpClient>()

        fun clientFor(shared: OkHttpClient): OkHttpClient =
            clients.computeIfAbsent(shared) { it.newBuilder().connectionPool(pool).build() }

        fun closeIdle() = pool.evictAll()
    }

    internal data class ClientCacheKey(
        val verifyHost: String?,
        val loopback: Boolean,
    )

    /**
     * Thread-safe bounded LRU cache for derived [OkHttpClient] instances (loopback or Plex
     * `verifyHost` overrides). Each derived client owns a small [ConnectionPool] while sharing
     * the parent dispatcher so evicted clients can cleanly evict idle sockets without disturbing
     * [upstreamClient].
     */
    internal class DerivedClientCache(
        private val upstreamClient: OkHttpClient,
        private val maxEntries: Int = MAX_DERIVED_CLIENTS,
    ) {
        init {
            require(maxEntries >= 1) { "maxEntries must be >= 1" }
        }

        private val lock = Any()
        private val lru = LinkedHashMap<ClientCacheKey, OkHttpClient>(maxEntries + 1, 0.75f, true)

        val size: Int
            get() = synchronized(lock) { lru.size }

        fun getOrCreate(key: ClientCacheKey): OkHttpClient {
            synchronized(lock) {
                lru[key]?.let { return it }
            }
            val built = buildDerivedClient(key)
            val evicted: OkHttpClient?
            val result: OkHttpClient
            synchronized(lock) {
                val existing = lru[key]
                if (existing != null) {
                    evicted = built
                    result = existing
                } else {
                    evicted = if (lru.size >= maxEntries) {
                        val iter = lru.entries.iterator()
                        if (iter.hasNext()) {
                            val eldest = iter.next().value
                            iter.remove()
                            eldest
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                    lru[key] = built
                    result = built
                }
            }
            if (evicted != null) {
                runCatching { evicted.connectionPool.evictAll() }
            }
            return result
        }

        private fun buildDerivedClient(key: ClientCacheKey): OkHttpClient {
            val builder = upstreamClient.newBuilder()
                .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
                .followRedirects(false)
                .followSslRedirects(false)
            if (key.loopback) {
                builder.dns(loopbackOnlyDns)
                builder.networkInterceptors().removeAll {
                    it is IptvHttpClient.SocketZoneGuardInterceptor || it === pinnedOriginSocketGuard
                }
                builder.addNetworkInterceptor(loopbackOnlySocketGuard)
            } else if (builder.networkInterceptors().none { it === pinnedOriginSocketGuard }) {
                builder.addNetworkInterceptor(pinnedOriginSocketGuard)
            }
            if (key.verifyHost != null) {
                val vh = key.verifyHost
                builder.hostnameVerifier(HostnameVerifier { _, sslSession ->
                    upstreamClient.hostnameVerifier.verify(vh, sslSession)
                })
            }
            return builder.build()
        }

        fun clear() {
            val snapshot = synchronized(lock) {
                val list = lru.values.toList()
                lru.clear()
                list
            }
            for (client in snapshot) {
                runCatching { client.connectionPool.evictAll() }
            }
        }
    }
}
