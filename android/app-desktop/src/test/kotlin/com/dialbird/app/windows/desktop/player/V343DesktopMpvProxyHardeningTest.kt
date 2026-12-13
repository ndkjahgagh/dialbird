package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.MulticastScope
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Follow-up hardening of the Desktop libmpv path and its origin-bound proxy:
 * FFmpeg protocol_whitelist per target, multicast scope policy, pre-connect DNS-zone checks on redirect hops,
 * HTTPS-downgrade tracking through manifests, cross-origin header allow-list, blocked HLS URI tags, primary vs
 * sub-request failure attribution, 503 on worker saturation and D-29 display-size observation.
 */
class V343DesktopMpvProxyHardeningTest {
    private class Upstream(
        val handler: (path: String, socket: Socket) -> Unit,
    ) : AutoCloseable {
        val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort

        /** Request path and raw header lines of every request received. */
        val requests = CopyOnWriteArrayList<Pair<String, List<String>>>()
        private val running = AtomicBoolean(true)
        private val pool = Executors.newCachedThreadPool { r -> Thread(r, "mpv-hardening-upstream").apply { isDaemon = true } }

        init {
            pool.execute {
                while (running.get() && !server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    pool.execute {
                        try {
                            sock.soTimeout = 15_000
                            val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            val reqLine = reader.readLine() ?: return@execute
                            val headerLines = ArrayList<String>()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                headerLines.add(line)
                            }
                            val path = reqLine.split(' ').getOrNull(1).orEmpty()
                            requests.add(path to headerLines)
                            handler(path, sock)
                        } catch (_: IOException) {
                        } finally {
                            runCatching { sock.close() }
                        }
                    }
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            pool.shutdownNow()
        }
    }

    private fun respond(sock: Socket, code: Int, headers: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code X\r\nContent-Length: ${bytes.size}\r\n${headers}Connection: close\r\n\r\n"
        sock.getOutputStream().apply {
            write(head.toByteArray(Charsets.ISO_8859_1))
            write(bytes)
            flush()
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private fun get(url: String): Pair<Int, String> =
        client.newCall(Request.Builder().url(url).build()).execute().use { it.code to it.body!!.string() }

    private fun publicSession(
        origin: String,
        credentialed: Boolean = false,
    ): OriginBoundPlaybackProxy.ProxySession = OriginBoundPlaybackProxy.ProxySession(
        sessionId = "s-hardening",
        allowedOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl(origin)!!,
        userAgent = "DialbirdTest/3.4.3",
        headers = emptyMap(),
        allowPrivateLan = false,
        allowLoopback = false,
        credentialed = credentialed,
    )

    // ---------------------------------------------------------------- item 1: protocol_whitelist

    @Test
    fun ffmpegProtocolWhitelistIsPerTargetAndNeverOpensLocalFilesForNetworkTargets() {
        val proxied = LibMpvPlaybackEngine.ffmpegProtocolWhitelist("http://127.0.0.1:40000/tok/fetch?s=s1&u=abc", false)
        assertEquals(listOf("http", "tcp", "crypto", "data"), proxied)
        assertEquals(listOf("udp"), LibMpvPlaybackEngine.ffmpegProtocolWhitelist("udp://@239.1.1.1:1234", false))
        assertEquals(listOf("rtp", "udp"), LibMpvPlaybackEngine.ffmpegProtocolWhitelist("rtp://239.1.1.1:5004", false))
        assertTrue("tcp" in LibMpvPlaybackEngine.ffmpegProtocolWhitelist("rtsp://192.168.1.50/stream", false))
        assertTrue("tls" in LibMpvPlaybackEngine.ffmpegProtocolWhitelist("rtmps://192.168.1.50/live/key", false))
        assertEquals(listOf("srt"), LibMpvPlaybackEngine.ffmpegProtocolWhitelist("srt://192.168.1.50:9000", false))
        for (url in listOf(
            "http://127.0.0.1:40000/x", "https://cdn.example.invalid/x", "udp://239.1.1.1:1", "rtp://239.1.1.1:1",
            "rtsp://192.168.1.50/s", "rtsps://192.168.1.50/s", "rtmp://192.168.1.50/l", "rtmps://192.168.1.50/l",
            "srt://192.168.1.50:9000", "smb://192.168.1.50/share/a.ts", "concat:a|b", "subfile:x",
        )) {
            val demuxer = LibMpvPlaybackEngine.ffmpegProtocolWhitelist(url, isVerifiedLocalFile = false)
            val stream = LibMpvPlaybackEngine.ffmpegStreamProtocolWhitelist(demuxer)
            for (local in listOf("file", "concat", "subfile", "pipe", "fd")) {
                assertFalse("$local must not be reachable for $url", local in demuxer || local in stream)
            }
        }
        // Unverified scheme-less paths fail closed.
        assertEquals(emptyList<String>(), LibMpvPlaybackEngine.ffmpegProtocolWhitelist("/etc/passwd", false))

        // The dedicated local/saved-recording path keeps file access (local HLS segments) but no network transport,
        // while the SMB saved-recording range proxy (loopback http) uses the proxied set.
        val local = LibMpvPlaybackEngine.ffmpegProtocolWhitelist("C:\\Users\\me\\Videos\\Dialbird\\rec.ts", true)
        assertEquals(listOf("file", "crypto", "data"), local)
        assertEquals(proxied, LibMpvPlaybackEngine.ffmpegProtocolWhitelist("http://127.0.0.1:41000/t/p/recording.ts", false))
        // Stream level adds only loopback-proxy http/tcp (external subtitles are always proxied).
        assertEquals(listOf("file", "crypto", "data", "http", "tcp"), LibMpvPlaybackEngine.ffmpegStreamProtocolWhitelist(local))
    }

    @Test
    fun protocolWhitelistIsQuotedForMpvAndMergedWithClearKeyOptions() {
        val wl = LibMpvPlaybackEngine.protocolWhitelistLavfOption(listOf("http", "tcp", "crypto", "data"))
        assertEquals("protocol_whitelist=[http,tcp,crypto,data]", wl)
        val clearKey = LibMpvPlaybackEngine.buildClearKeyDemuxerLavfOptions(
            listOf("0123456789abcdef0123456789abcdef" to "fedcba9876543210fedcba9876543210"),
        )
        assertEquals(
            "protocol_whitelist=[http,tcp,crypto,data]," +
                "decryption_key=fedcba9876543210fedcba9876543210,cenc_decryption_key=fedcba9876543210fedcba9876543210",
            LibMpvPlaybackEngine.joinLavfOptions(wl, clearKey),
        )
        assertEquals(wl, LibMpvPlaybackEngine.joinLavfOptions("", wl, ""))
        // Before any open, both lavf layers are already restricted (fail closed).
        val sec = LibMpvPlaybackEngine.buildMpvSecurityOptions(null)
        assertEquals(wl, sec["stream-lavf-o"])
        assertEquals(wl, sec["demuxer-lavf-o"])
    }

    // ---------------------------------------------------------------- item 2(g): multicast scope

    @Test
    fun localScopeMulticastFollowsPrivateLanAndNodeLocalIsAlwaysRejected() {
        val failingDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException(hostname)
        }
        fun allowed(url: String, lan: Boolean) = LibMpvPlaybackEngine.isAllowedNativeNetworkTarget(url, lan, failingDns)

        // Link-local control block (mDNS 224.0.0.251) and RFC 2365 local scope (SSDP 239.255.255.250).
        for (url in listOf("udp://224.0.0.251:5353", "udp://@239.255.255.250:1900", "rtp://[ff02::fb]:5004", "udp://[ff05::2]:1234")) {
            assertFalse("$url must need allowPrivateLan", allowed(url, lan = false))
            assertTrue("$url is fine with allowPrivateLan", allowed(url, lan = true))
        }
        // Interface/node-local and reserved scopes never leave the host: rejected like loopback.
        assertFalse(allowed("udp://[ff01::1]:1234", lan = true))
        assertFalse(allowed("udp://[ff00::1]:1234", lan = true))
        // Routed ISP IPTV groups (admin-scoped 239.x below 239.252, SSM 232/8, global IPv6) stay exempt.
        for (url in listOf("udp://@239.1.1.1:1234", "udp://239.35.10.1:10000", "rtp://232.1.2.3:5004", "udp://[ff0e::1]:1234", "udp://[ff38::1]:1234")) {
            assertTrue("$url is a routed group", allowed(url, lan = false))
        }

        assertEquals(MulticastScope.LOCAL_NETWORK, LibMpvPlaybackEngine.classifyMulticastScope(byteArrayOf(224.toByte(), 0, 0, 1)))
        assertEquals(MulticastScope.ROUTED, LibMpvPlaybackEngine.classifyMulticastScope(byteArrayOf(224.toByte(), 0, 1, 1)))
        assertEquals(MulticastScope.ROUTED, LibMpvPlaybackEngine.classifyMulticastScope(byteArrayOf(239.toByte(), 251.toByte(), 0, 1)))
        assertEquals(MulticastScope.LOCAL_NETWORK, LibMpvPlaybackEngine.classifyMulticastScope(byteArrayOf(239.toByte(), 252.toByte(), 0, 1)))
    }

    // ---------------------------------------------------------------- item 2(a): pre-connect DNS zone check

    @Test
    fun preflightDnsZoneCheckCoversEmbeddedIpv4AndSeparatesUnresolvedFromBlocked() {
        val target = "http://cdn.example.invalid/live.m3u8".toParsedHttpUrlOrNull()!!
        fun dnsOf(vararg ips: String) = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = ips.map { InetAddress.getByName(it) }
        }
        val blocked = OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY
        assertNull(OriginBoundPlaybackProxy.preflightDnsZoneFailure(target, false, dnsOf("203.0.113.10")))
        // IPv4-mapped, 6to4 and well-known NAT64 forms of private 10.0.0.5, plus link-local metadata via NAT64.
        for (ip in listOf("::ffff:10.0.0.5", "2002:0a00:0005::1", "64:ff9b::a00:5", "10.0.0.5")) {
            assertEquals("$ip must be blocked without LAN", blocked, OriginBoundPlaybackProxy.preflightDnsZoneFailure(target, false, dnsOf(ip)))
        }
        assertNull(OriginBoundPlaybackProxy.preflightDnsZoneFailure(target, true, dnsOf("2002:0a00:0005::1")))
        assertEquals(blocked, OriginBoundPlaybackProxy.preflightDnsZoneFailure(target, true, dnsOf("64:ff9b::a9fe:a9fe")))
        // One private address among public ones is enough to block.
        assertEquals(blocked, OriginBoundPlaybackProxy.preflightDnsZoneFailure(target, false, dnsOf("203.0.113.10", "192.168.1.50")))
        val nxdomain = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException(hostname)
        }
        assertEquals(
            OriginBoundPlaybackProxy.ProxyFailureKind.UPSTREAM_UNREACHABLE,
            OriginBoundPlaybackProxy.preflightDnsZoneFailure(target, false, nxdomain),
        )
    }

    @Test
    fun redirectHopToNameResolvingIntoPrivateLanIsBlockedBeforeConnecting() {
        val connectTargets = CopyOnWriteArrayList<InetAddress>()
        val rebindingDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                if (hostname == "cdn.example.invalid") {
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(10, 0, 0, 5)))
                } else {
                    Dns.SYSTEM.lookup(hostname)
                }
        }
        // No SocketZoneGuardInterceptor on this client: only the pre-connect check can stop the hop.
        val upstreamClient = OkHttpClient.Builder()
            .dns(rebindingDns)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(2, TimeUnit.SECONDS)
            .eventListener(
                object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connectTargets.add(inetSocketAddress.address)
                    }
                },
            )
            .build()
        Upstream { path, sock ->
            if (path.startsWith("/start")) {
                respond(sock, 302, "Location: http://cdn.example.invalid/live.m3u8\r\n", "")
            } else {
                respond(sock, 404, "", "")
            }
        }.use { upstream ->
            OriginBoundPlaybackProxy(upstreamClient).use { proxy ->
                val route = proxy.registerSession(
                    targetUrl = "http://127.0.0.1:${upstream.port}/start",
                    userAgent = "DialbirdTest/3.4.3",
                    headers = emptyMap(),
                    allowPrivateLan = true,
                )
                assertEquals(403, get(route).first)
                assertEquals(
                    OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY,
                    proxy.lastFailureForSession(route)?.proxyKind,
                )
                assertTrue("only the loopback origin may be dialled: $connectTargets", connectTargets.all { it.isLoopbackAddress })
            }
        }
    }

    // ---------------------------------------------------------------- item 2(b): HTTPS downgrade through manifests

    @Test
    fun httpsManifestReachedFromHttpSessionRejectsHttpEntriesWhenCredentialed() {
        val previous = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
        try {
            OriginBoundPlaybackProxy().use { proxy ->
                // Registered over http, redirected to an https playlist (the playlist base is the final https URL).
                val session = publicSession("http://cdn.example.invalid/", credentialed = true)
                val httpsBase = "https://cdn.example.invalid/live/index.m3u8".toParsedHttpUrlOrNull()!!
                val media = """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:4
                    #EXT-X-KEY:METHOD=AES-128,URI="http://cdn.example.invalid/key.bin"
                    #EXTINF:4.0,
                    http://cdn.example.invalid/live/seg1.ts
                    #EXTINF:4.0,
                    seg2.ts
                """.trimIndent()
                val out = proxy.rewriteHlsPlaylistForProxy(media, httpsBase, session)
                val proxiedTargets = Regex("""[?&]u=([A-Za-z0-9_\-]+)""").findAll(out)
                    .map { String(java.util.Base64.getUrlDecoder().decode(it.groupValues[1])) }
                    .toList()
                assertEquals(listOf("https://cdn.example.invalid/live/seg2.ts"), proxiedTargets)
                assertEquals(1, out.lines().count { it.startsWith("#EXTINF") })
                assertFalse("downgraded key tag is dropped", out.contains("#EXT-X-KEY"))

                // Uncredentialed sessions keep mixed-content playlists working.
                val open = proxy.rewriteHlsPlaylistForProxy(media, httpsBase, publicSession("http://cdn.example.invalid/"))
                assertEquals(2, open.lines().count { it.startsWith("#EXTINF") })
            }
        } finally {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(previous)
        }
    }

    // ---------------------------------------------------------------- item 2(c): cross-origin header allow-list

    @Test
    fun crossOriginRequestsOnlyCarryAllowListedHeaders() {
        val origin = OriginBoundPlaybackProxy.OriginKey.fromUrl("https://portal.example.invalid/")!!
        val headers = linkedMapOf(
            "Origin" to "https://portal.example.invalid",
            "Referer" to "https://portal.example.invalid/player",
            "Cookie" to "sid=1",
            "Authorization" to "Bearer abc",
            "X-Provider-Id" to "42",
            "X-Device" to "box",
            "Accept" to "*/*",
            "Accept-Language" to "en",
            "User-Agent" to "UA",
            "Range" to "bytes=0-",
        )
        val cross = OriginBoundPlaybackProxy.buildOutboundHeadersForTarget(origin, "https://cdn.example.invalid/a.ts", headers)
        assertEquals(setOf("Accept", "Accept-Language", "User-Agent", "Range"), cross.keys)
        val forced = OriginBoundPlaybackProxy.buildOutboundHeadersForTarget(
            origin, "https://portal.example.invalid/a.ts", headers, forceStripAuth = true,
        )
        assertEquals(setOf("Accept", "Accept-Language", "User-Agent", "Range"), forced.keys)
        val same = OriginBoundPlaybackProxy.buildOutboundHeadersForTarget(origin, "https://portal.example.invalid/a.ts", headers)
        assertEquals(headers.keys, same.keys)
    }

    // ---------------------------------------------------------------- item 2(d): blocked URI tags dropped

    @Test
    fun hlsTagsWithBlockedUriAreDroppedInsteadOfEmittingEmptyUri() {
        OriginBoundPlaybackProxy().use { proxy ->
            val base = "https://cdn.example.invalid/live/master.m3u8".toParsedHttpUrlOrNull()!!
            val master = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="en",URI="file:///etc/passwd"
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="de",URI="audio/de.m3u8"
                #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=100,URI="lua:os.execute('id')"
                #EXT-X-MAP:URI="http://192.168.1.50/init.mp4"
                #EXT-X-SESSION-KEY:METHOD=AES-128,URI="data:text/plain;base64,AAAA"
                #EXT-X-STREAM-INF:BANDWIDTH=1000,AUDIO="aud"
                video/720.m3u8
            """.trimIndent()
            val out = proxy.rewriteHlsPlaylistForProxy(master, base, publicSession("https://cdn.example.invalid/")).lines()
            assertFalse("no empty URI attribute may be emitted: $out", out.any { it.contains("URI=\"\"") })
            assertEquals(1, out.count { it.startsWith("#EXT-X-MEDIA") })
            assertTrue(out.single { it.startsWith("#EXT-X-MEDIA") }.contains("NAME=\"de\",URI=\"http://127.0.0.1:"))
            assertFalse(out.any { it.startsWith("#EXT-X-I-FRAME-STREAM-INF") || it.startsWith("#EXT-X-MAP") || it.startsWith("#EXT-X-SESSION-KEY") })
            // The variant entry and its #EXT-X-STREAM-INF stay paired.
            val inf = out.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
            assertTrue(out[inf + 1].startsWith("http://127.0.0.1:"))
        }
    }

    @Test
    fun hlsTagsWithUnquotedOrOverridingUriAttributesAreDropped() {
        OriginBoundPlaybackProxy().use { proxy ->
            val base = "https://cdn.example.invalid/live/master.m3u8".toParsedHttpUrlOrNull()!!
            val master = """
                #EXTM3U
                #EXT-X-KEY:METHOD=AES-128,URI=http://192.168.1.50/admin
                #EXT-X-MAP:URI=http://169.254.169.254/x
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="en",URI=http://10.0.0.1/a.m3u8
                #EXT-X-KEY:METHOD=AES-128,URI="ok.key",URI=http://10.0.0.1/
                #EXT-X-KEY:METHOD=AES-128,IV=0x1,URI="ok.key"URI=http://10.0.0.2/
                #EXT-X-SESSION-KEY:METHOD=AES-128,URI="k\",URI=http://10.0.0.3/"
                #EXT-X-MAP:URI="init\".mp4"
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="de",URI="audio/de.m3u8"
                #EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example.invalid/key?redirectURI=abc"
                #EXT-X-STREAM-INF:BANDWIDTH=1000,AUDIO="aud",URI=http://10.0.0.4/
                video/dropped.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=2000,AUDIO="aud"
                video/720.m3u8
            """.trimIndent()
            val out = proxy.rewriteHlsPlaylistForProxy(master, base, publicSession("https://cdn.example.invalid/")).lines()
            val proxyPrefix = "http://127.0.0.1:${proxy.boundPort}/"
            for (line in out) {
                val urls = Regex("""https?://[^\s",]+""", RegexOption.IGNORE_CASE).findAll(line).map { it.value }.toList()
                assertTrue("non-proxy URL emitted in: $line ($out)", urls.all { it.startsWith(proxyPrefix) })
                assertFalse("unquoted URI attribute emitted: $line", Regex("""URI=(?!")""", RegexOption.IGNORE_CASE).containsMatchIn(line))
            }
            assertEquals(1, out.count { it.startsWith("#EXT-X-MEDIA") })
            assertTrue(out.single { it.startsWith("#EXT-X-MEDIA") }.contains("NAME=\"de\""))
            // Only the legitimate key (an innocuous URI= inside its query string) survives.
            assertEquals(1, out.count { it.startsWith("#EXT-X-KEY") })
            assertFalse(out.any { it.startsWith("#EXT-X-MAP") || it.startsWith("#EXT-X-SESSION-KEY") })
            // The variant whose #EXT-X-STREAM-INF was dropped is dropped too; the other stays paired.
            assertEquals(1, out.count { it.startsWith("#EXT-X-STREAM-INF") })
            val inf = out.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
            assertTrue(out[inf].contains("BANDWIDTH=2000"))
            assertTrue(out[inf + 1].startsWith(proxyPrefix))
            assertEquals(1, out.count { it.startsWith(proxyPrefix) })
        }
    }

    @Test
    fun crossOriginExternalSubtitleSessionOnlySendsAllowListedHeaders() {
        Upstream { _, sock ->
            respond(sock, 200, "Content-Type: text/vtt\r\n", "WEBVTT\n")
        }.use { upstream ->
            OriginBoundPlaybackProxy().use { proxy ->
                val mainHeaders = linkedMapOf(
                    "Origin" to "https://portal.example.invalid",
                    "Referer" to "https://portal.example.invalid/player",
                    "X-Provider-Id" to "42",
                    "X-Device" to "box",
                    "Cookie" to "sid=1",
                    "Authorization" to "Bearer abc",
                    "Accept" to "*/*",
                    "Accept-Language" to "de-DE",
                )
                val subUrl = "http://127.0.0.1:${upstream.port}/subs/en.vtt"
                val subHeaders = OriginBoundPlaybackProxy.externalSubtitleSessionHeaders(
                    mainHeaders = mainHeaders,
                    mainOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl("https://portal.example.invalid/live/1.m3u8"),
                    subtitleOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl(subUrl),
                )
                assertEquals(setOf("Accept", "Accept-Language"), subHeaders.keys)
                val route = proxy.registerExternalSubtitleSession(
                    targetUrl = subUrl,
                    userAgent = "DialbirdTest/3.4.3",
                    headers = subHeaders,
                    allowPrivateLan = true,
                )
                val (code, body) = get(route)
                assertEquals(200, code)
                assertEquals("WEBVTT\n", body)
                val received = upstream.requests.single().second
                    .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
                val transport = setOf("host", "connection", "accept-encoding")
                val allowed = setOf("user-agent", "accept", "accept-language", "range")
                assertTrue("unexpected headers sent to the subtitle origin: $received", (received.keys - transport).all { it in allowed })
                assertEquals("de-DE", received["accept-language"])
                assertEquals("DialbirdTest/3.4.3", received["user-agent"])
            }
        }
        // Same origin as the main stream: the session keeps every caller header (auth included).
        val same = OriginBoundPlaybackProxy.externalSubtitleSessionHeaders(
            mainHeaders = mapOf("Cookie" to "sid=1", "X-Provider-Id" to "42"),
            mainOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl("https://portal.example.invalid/live/1.m3u8"),
            subtitleOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl("https://portal.example.invalid/subs/en.vtt"),
        )
        assertEquals(setOf("Cookie", "X-Provider-Id"), same.keys)
        // Unknown main origin: never treated as same-origin.
        assertTrue(
            OriginBoundPlaybackProxy.externalSubtitleSessionHeaders(
                mainHeaders = mapOf("Cookie" to "sid=1"),
                mainOrigin = null,
                subtitleOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl("https://portal.example.invalid/subs/en.vtt"),
            ).isEmpty(),
        )
    }

    // ---------------------------------------------------------------- item 2(e): failure attribution

    @Test
    fun variantPlaylistReloadFailureSurvivesConcurrentSegmentSuccess() {
        val variantCalls = AtomicInteger(0)
        Upstream { path, sock ->
            when {
                path.startsWith("/live/master.m3u8") -> respond(
                    sock,
                    200,
                    "Content-Type: application/vnd.apple.mpegurl\r\n",
                    "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nvariant/720.m3u8\n",
                )
                path.startsWith("/live/variant/720.m3u8") ->
                    if (variantCalls.incrementAndGet() == 1) {
                        respond(
                            sock,
                            200,
                            "Content-Type: application/vnd.apple.mpegurl\r\n",
                            "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nseg1.ts\n#EXTINF:4.0,\nmissing.ts\n",
                        )
                    } else {
                        respond(sock, 403, "Content-Type: text/plain\r\n", "token expired")
                    }
                path.startsWith("/live/variant/seg1.ts") -> respond(sock, 200, "Content-Type: video/mp2t\r\n", "SEG")
                else -> respond(sock, 404, "", "missing")
            }
        }.use { upstream ->
            OriginBoundPlaybackProxy().use { proxy ->
                val route = proxy.registerSession(
                    targetUrl = "http://127.0.0.1:${upstream.port}/live/master.m3u8",
                    userAgent = "DialbirdTest/3.4.3",
                    headers = emptyMap(),
                    allowPrivateLan = true,
                )
                val urlRe = Regex("""http://127\.0\.0\.1:\d+/[^\s"]+""")
                val (masterCode, master) = get(route)
                assertEquals(200, masterCode)
                val variantUrl = urlRe.findAll(master).single().value
                val (variantCode, variant) = get(variantUrl)
                assertEquals(200, variantCode)
                val (segUrl, missingUrl) = urlRe.findAll(variant).map { it.value }.toList()

                // Segment failures stay sub-request failures, cleared by any later success.
                assertEquals(404, get(missingUrl).first)
                assertEquals(200, get(segUrl).first)
                assertNull(proxy.lastFailureForSession(route))

                // The live token expires on the variant reload (a sub-request URL, not the registered master).
                assertEquals(403, get(variantUrl).first)
                // In-flight/queued segment fetches complete afterwards: neither their 2xx nor a 404 hides the 403.
                assertEquals(200, get(segUrl).first)
                assertEquals(OriginBoundPlaybackProxy.SessionFailure(null, 403, null), proxy.lastFailureForSession(route))
                assertEquals(404, get(missingUrl).first)
                assertEquals(403, proxy.lastFailureForSession(route)?.httpStatus)
                // Nor does a success of another playlist (the master): only the variant itself succeeding clears it.
                assertEquals(200, get(route).first)
                assertEquals(403, proxy.lastFailureForSession(route)?.httpStatus)
            }
        }
    }

    @Test
    fun subRequestResponsesNeverEraseOrReplaceThePrimaryFailure() {
        val masterCalls = AtomicInteger(0)
        Upstream { path, sock ->
            when {
                path.startsWith("/live/index.m3u8") ->
                    if (masterCalls.incrementAndGet() == 1) {
                        respond(
                            sock,
                            200,
                            "Content-Type: application/vnd.apple.mpegurl\r\n",
                            "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nseg1.ts\n#EXTINF:4.0,\nmissing.ts\n",
                        )
                    } else {
                        respond(sock, 403, "Content-Type: text/plain\r\n", "expired")
                    }
                path.startsWith("/live/seg1.ts") -> respond(sock, 200, "Content-Type: video/mp2t\r\n", "SEG")
                else -> respond(sock, 404, "", "missing")
            }
        }.use { upstream ->
            OriginBoundPlaybackProxy().use { proxy ->
                val route = proxy.registerSession(
                    targetUrl = "http://127.0.0.1:${upstream.port}/live/index.m3u8",
                    userAgent = "DialbirdTest/3.4.3",
                    headers = emptyMap(),
                    allowPrivateLan = true,
                )
                val (code, playlist) = get(route)
                assertEquals(200, code)
                val (segUrl, missingUrl) = Regex("""http://127\.0\.0\.1:\d+/[^\s"]+""").findAll(playlist).map { it.value }.toList()

                // A sub-request failure is recorded while nothing else failed...
                assertEquals(404, get(missingUrl).first)
                assertEquals(404, proxy.lastFailureForSession(route)?.httpStatus)
                // ...and cleared by a later sub-request success.
                assertEquals(200, get(segUrl).first)
                assertNull(proxy.lastFailureForSession(route))

                // The primary (registered) target fails: concurrent segment success/failure must not hide it.
                assertEquals(403, get(route).first)
                assertEquals(200, get(segUrl).first)
                assertEquals(OriginBoundPlaybackProxy.SessionFailure(null, 403, null), proxy.lastFailureForSession(route))
                assertEquals(404, get(missingUrl).first)
                assertEquals(403, proxy.lastFailureForSession(route)?.httpStatus)
            }
        }
    }

    // ---------------------------------------------------------------- item 2(f): saturation -> 503

    @Test
    fun saturatedWorkerPoolAnswers503InsteadOfResettingTheConnection() {
        val release = CountDownLatch(1)
        val stalled = CountDownLatch(1)
        Upstream { path, sock ->
            if (path.startsWith("/stall")) {
                val out = sock.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(ByteArray(1024) { 0x47 })
                out.flush()
                stalled.countDown()
                release.await(20, TimeUnit.SECONDS)
            } else {
                respond(sock, 200, "Content-Type: video/mp2t\r\n", "FAST")
            }
        }.use { upstream ->
            OriginBoundPlaybackProxy(workerThreadLimit = 1).use { proxy ->
                val stallRoute = proxy.registerSession("http://127.0.0.1:${upstream.port}/stall", "UA", emptyMap(), allowPrivateLan = true)
                val holder = Socket("127.0.0.1", proxy.boundPort)
                try {
                    val path = stallRoute.substringAfter("127.0.0.1:${proxy.boundPort}")
                    holder.getOutputStream().write("GET $path HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                    holder.getOutputStream().flush()
                    assertTrue(stalled.await(10, TimeUnit.SECONDS))

                    val fastRoute = proxy.registerSession("http://127.0.0.1:${upstream.port}/fast", "UA", emptyMap(), allowPrivateLan = true)
                    client.newCall(Request.Builder().url(fastRoute).build()).execute().use { resp ->
                        assertEquals(503, resp.code)
                        assertEquals("1", resp.header("Retry-After"))
                    }
                } finally {
                    release.countDown()
                    runCatching { holder.close() }
                }
            }
        }
    }

    // ---------------------------------------------------------------- D-29

    @Test
    fun displaySizeAndAspectAreObservedSoMidStreamAspectChangesResizeSurfaces() {
        val observed = LibMpvPlaybackEngine.OBSERVED_MPV_PROPERTIES.toMap()
        assertEquals(LibMpvNative.MPV_FORMAT_INT64, observed["dwidth"])
        assertEquals(LibMpvNative.MPV_FORMAT_INT64, observed["dheight"])
        assertEquals(LibMpvNative.MPV_FORMAT_DOUBLE, observed["video-params/aspect"])
        for (prop in listOf("dwidth", "dheight", "video-params/aspect")) {
            assertTrue("$prop must re-sync video dimensions", prop in LibMpvPlaybackEngine.VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES)
        }
        // Same storage size, SAR switch 4:3 -> 16:9: the display size (render target ratio) follows.
        assertEquals(768 to 576, LibMpvPlaybackEngine.computeDisplayVideoSize(720, 576, 4f / 3f))
        assertEquals(1024 to 576, LibMpvPlaybackEngine.computeDisplayVideoSize(720, 576, 16f / 9f))
    }
}
