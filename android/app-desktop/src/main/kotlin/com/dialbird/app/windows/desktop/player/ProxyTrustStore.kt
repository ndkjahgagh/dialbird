package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.DesktopSystemTrust
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.PlatformTlsTrust
import com.dialbird.app.data.net.PlatformTrust
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/**
 * TLS trust store, DNS guards, default OkHttpClient factory, and bounded LRU derived-client
 * cache for [OriginBoundPlaybackProxy].
 *
 * - On Windows, reuses [PlatformTrust.current] (`jvm+windows-root`) shared with sync/EPG clients.
 * - On Linux and macOS, merges validated/deny-filtered JVM and OS CA certificates via
 *   [DesktopCaBundleExporter.loadValidatedMergedCaCertificates] so self-signed / enterprise /
 *   private-CA servers trusted by the OS work identically across desktop platforms while macOS
 *   Keychain Deny / Never Trust policies are strictly enforced against both JVM `cacerts` and
 *   OS roots.
 */
internal object ProxyTrustStore {
    internal const val MAX_DERIVED_CLIENTS = 16
    private val log: Logger = Logger.getLogger("com.dialbird.app.tls")

    internal val currentTrust: PlatformTlsTrust? by lazy {
        runCatching { buildMergedTlsTrust() }.getOrElse { t ->
            log.log(Level.WARNING, "Proxy TLS trust setup failed; keeping JDK default (${t.javaClass.simpleName})")
            null
        }
    }

    internal fun buildMergedTlsTrust(
        os: DesktopOs = detectDesktopOs(),
        osCertsProvider: ((DesktopOs) -> List<X509Certificate>)? = null,
        defaultTrustManagerProvider: () -> X509TrustManager = DesktopSystemTrust::defaultJvmTrustManager,
        windowsPlatformTrustProvider: () -> PlatformTlsTrust? = { PlatformTrust.current },
        macTrustPolicyProvider: (() -> DesktopCaBundleExporter.MacOsTrustPolicy?)? = null,
    ): PlatformTlsTrust? {
        if (os == DesktopOs.WINDOWS) {
            return windowsPlatformTrustProvider()
        }
        val jvmTm = defaultTrustManagerProvider()
        val jvmCerts = runCatching { jvmTm.acceptedIssuers.toList() }.getOrElse { emptyList() }
        val mergedBundle = if (osCertsProvider == null) {
            DesktopCaBundleExporter.loadValidatedMergedCaCertificates(
                os = os,
                trustManagerCertsProvider = { jvmCerts },
                macTrustPolicyProvider = macTrustPolicyProvider,
            )
        } else {
            val providedOsCerts = runCatching { osCertsProvider(os) }.getOrElse { t ->
                log.log(Level.WARNING, "Proxy TLS trust: failed loading OS CA certs for $os (${t.javaClass.simpleName})")
                emptyList()
            }
            DesktopCaBundleExporter.loadValidatedMergedCaCertificates(
                os = os,
                trustManagerCertsProvider = { jvmCerts },
                windowsRootCertsProvider = { providedOsCerts },
                macKeychainCertsProvider = { providedOsCerts },
                linuxCaCertsProvider = { providedOsCerts },
                macTrustPolicyProvider = macTrustPolicyProvider
                    ?: if (os == DesktopOs.MACOS) ({ DesktopCaBundleExporter.loadMacOsTrustPolicy() }) else null,
            )
        }
        val macPolicy = mergedBundle.macOsTrustPolicy
        val hasMacDenies = macPolicy?.hasDenyRules == true
        if (mergedBundle.osCertificateCount == 0 && !hasMacDenies) return null

        val effectiveTm: X509TrustManager = if (mergedBundle.certificates.isEmpty()) {
            if (!hasMacDenies) return null
            // Fail closed when a macOS Deny policy removed every candidate trust anchor.
            RejectAllX509TrustManager
        } else {
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            mergedBundle.certificates.forEachIndexed { idx, cert ->
                ks.setCertificateEntry("dialbird-ca-$idx", cert)
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(ks)
            }
            val baseTm = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull() ?: return null
            if (hasMacDenies && macPolicy != null) {
                DenyEnforcingX509TrustManager(baseTm, macPolicy)
            } else {
                baseTm
            }
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(effectiveTm), null)
        }
        val desc = "jvm+os-ca-${os.name.lowercase(Locale.ROOT)}"
        log.info("Proxy TLS trust: $desc (${effectiveTm.acceptedIssuers.size} issuers)")
        return PlatformTlsTrust(sslContext.socketFactory, effectiveTm, desc)
    }

    internal fun applyTo(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        if (detectDesktopOs() == DesktopOs.WINDOWS) {
            return PlatformTrust.applyTo(builder)
        }
        val trust = currentTrust ?: return builder
        return builder.sslSocketFactory(trust.sslSocketFactory, trust.trustManager)
    }

    private val plexDirectAwareDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            LanHostAddressPolicy.parsePlexDirectIpBytes(hostname)?.let { bytes ->
                return listOf(InetAddress.getByAddress(hostname, bytes))
            }
            return Dns.SYSTEM.lookup(hostname)
        }
    }

    // H43 / M225: Match sharedDns 15s negative TTL and honor Public DNS-over-HTTPS for playback hosts.
    internal val guardedDns: IptvHttpClient.CachedIpv4FirstDns =
        IptvHttpClient.CachedIpv4FirstDns(plexDirectAwareDns, negativeTtlMs = 15_000L, allowDoh = true)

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
        if (peerAddr != null && !peerAddr.isLoopbackAddress) {
            runCatching { chain.connection()?.socket()?.close() }
            throw IOException("Blocked non-loopback socket connection for loopback proxy session")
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
        if (pinPolicy != null && peerAddr != null && !peerAddr.isLoopbackAddress) {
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
     * M226: Bounded, RFC-matching in-memory [okhttp3.CookieJar] for the desktop playback proxy so
     * upstream `Set-Cookie` headers from redirects and rewritten HLS/DASH manifests are sent on
     * subsequent same-origin variant/key/segment requests without leaking cross-origin.
     */
    internal class PlaybackProxyCookieJar(
        private val maxCookies: Int = 256,
    ) : okhttp3.CookieJar {
        private data class CookieKey(val name: String, val domain: String, val path: String)

        private val lock = Any()
        private val store = LinkedHashMap<CookieKey, okhttp3.Cookie>(32)

        override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
            if (cookies.isEmpty()) return
            val now = System.currentTimeMillis()
            synchronized(lock) {
                pruneExpiredLocked(now)
                for (cookie in cookies) {
                    val key = CookieKey(cookie.name, cookie.domain, cookie.path)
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
                return store.values.filter { it.matches(url) }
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
        .dns(guardedDns)
        .cookieJar(cookieJar)
        .addNetworkInterceptor(IptvHttpClient.SocketZoneGuardInterceptor(defaultAllowPrivateLan = false))
        .addNetworkInterceptor(pinnedOriginSocketGuard)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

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

    internal class MergedX509TrustManager(
        delegates: List<X509TrustManager>,
    ) : X509ExtendedTrustManager() {
        private val delegates: List<X509TrustManager> = delegates.toList()

        init {
            require(this.delegates.isNotEmpty()) { "MergedX509TrustManager requires at least one delegate" }
        }

        private val issuers: Array<X509Certificate> by lazy {
            val seen = LinkedHashSet<X509Certificate>()
            for (d in this.delegates) {
                runCatching { d.acceptedIssuers }.getOrNull()?.let(seen::addAll)
            }
            seen.toTypedArray()
        }

        private inline fun firstAccepting(check: (X509TrustManager) -> Unit) {
            var firstFailure: CertificateException? = null
            for (d in delegates) {
                try {
                    check(d)
                    return
                } catch (e: CertificateException) {
                    val first = firstFailure
                    if (first == null) firstFailure = e else first.addSuppressed(e)
                }
            }
            throw firstFailure ?: CertificateException("Certificate chain not trusted")
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            firstAccepting { it.checkClientTrusted(chain, authType) }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            firstAccepting { it.checkServerTrusted(chain, authType) }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
            firstAccepting {
                if (it is X509ExtendedTrustManager) it.checkClientTrusted(chain, authType, socket)
                else it.checkClientTrusted(chain, authType)
            }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
            firstAccepting {
                if (it is X509ExtendedTrustManager) it.checkServerTrusted(chain, authType, socket)
                else it.checkServerTrusted(chain, authType)
            }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
            firstAccepting {
                if (it is X509ExtendedTrustManager) it.checkClientTrusted(chain, authType, engine)
                else it.checkClientTrusted(chain, authType)
            }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
            firstAccepting {
                if (it is X509ExtendedTrustManager) it.checkServerTrusted(chain, authType, engine)
                else it.checkServerTrusted(chain, authType)
            }

        override fun getAcceptedIssuers(): Array<X509Certificate> = issuers.clone()
    }

    internal class DenyEnforcingX509TrustManager(
        private val delegate: X509TrustManager,
        private val macOsTrustPolicy: DesktopCaBundleExporter.MacOsTrustPolicy,
    ) : X509ExtendedTrustManager() {
        private fun checkChainNotDenied(chain: Array<out X509Certificate>?) {
            if (chain == null) return
            for (cert in chain) {
                if (macOsTrustPolicy.isDenied(cert)) {
                    throw CertificateException("Certificate is explicitly denied by macOS Keychain trust settings")
                }
            }
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            checkChainNotDenied(chain)
            delegate.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            checkChainNotDenied(chain)
            delegate.checkServerTrusted(chain, authType)
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
            checkChainNotDenied(chain)
            if (delegate is X509ExtendedTrustManager) delegate.checkClientTrusted(chain, authType, socket)
            else delegate.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
            checkChainNotDenied(chain)
            if (delegate is X509ExtendedTrustManager) delegate.checkServerTrusted(chain, authType, socket)
            else delegate.checkServerTrusted(chain, authType)
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
            checkChainNotDenied(chain)
            if (delegate is X509ExtendedTrustManager) delegate.checkClientTrusted(chain, authType, engine)
            else delegate.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
            checkChainNotDenied(chain)
            if (delegate is X509ExtendedTrustManager) delegate.checkServerTrusted(chain, authType, engine)
            else delegate.checkServerTrusted(chain, authType)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers
    }

    private object RejectAllX509TrustManager : X509ExtendedTrustManager() {
        private fun reject(): Nothing =
            throw CertificateException("No trusted CA certificates remain after trust policy filtering")

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = reject()
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = reject()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = reject()
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = reject()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = reject()
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = reject()
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
