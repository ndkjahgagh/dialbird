package com.dialbird.app.data.playback

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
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
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackProxyHardeningTest {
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

    @Test fun headErrorEndsAtHeadersAndChunkFramingIsInPlace() {
        val out = java.io.ByteArrayOutputStream()
        ProxyHttpServer.writePlainError(out, 400, "Bad Request", keepAlive = true, headOnly = true)
        assertTrue(out.toString("UTF-8").endsWith("\r\n\r\n"))
        out.reset()
        val offset = ProxyHttpServer.CHUNK_HEADROOM
        val bytes = ByteArray(offset + 12)
        "0123456789".toByteArray().copyInto(bytes, offset)
        ProxyHttpServer.writeChunk(out, bytes, offset, 10)
        assertEquals("a\r\n0123456789\r\n", out.toString("UTF-8"))
    }

    @Test fun knownManifestDropsPlayerRangeBeforeRewriting() {
        Upstream { _, socket ->
            respond(socket, 200, "Content-Type: application/vnd.apple.mpegurl\r\n", "#EXTM3U\nsegment.ts\n")
        }.use { server ->
            OriginBoundPlaybackProxy().use { proxy ->
                val url = proxy.registerSession("http://127.0.0.1:${server.port}/index.m3u8", "UA", emptyMap(), true)
                client.newCall(Request.Builder().url(url).header("Range", "bytes=0-").build()).execute().use {
                    assertEquals(200, it.code)
                    assertTrue(it.body.string().contains("http://127.0.0.1:"))
                }
                assertFalse(server.requests.single().second.any { it.startsWith("Range:", ignoreCase = true) })
            }
        }
    }

    @Test fun excessiveSingleLineFailsClosedAndUtf16RequiresSubtitleStructure() {
        OriginBoundPlaybackProxy().use { proxy ->
            val origin = "https://cdn.example.invalid/"
            val error = runCatching {
                proxy.rewriteHlsPlaylistForProxy("#EXTM3U\n" + "a".repeat(70_000), origin.toParsedHttpUrlOrNull()!!, publicSession(origin))
            }.exceptionOrNull()
            assertTrue(error is IOException)
        }
        val srt = "1\n00:00:00,000 --> 00:00:01,000\nHello"
        assertEquals(srt, OriginBoundPlaybackProxy.transcodeSubtitle(srt.toByteArray(Charsets.UTF_16))?.decodeToString())
        assertNull(OriginBoundPlaybackProxy.transcodeSubtitle("#EXTM3U\nfoo.ts".toByteArray(Charsets.UTF_16)))
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @After
    fun tearDown() {
        client.closeForTest()
    }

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
        try {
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
        } finally {
            upstreamClient.closeForTest()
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

    // ---------------------------------------------------------------- D-53

    @Test
    fun stalledProgressiveStreamsDoNotStarveNewRequestsAndAreCancelledOnUnregister() = OriginBoundPlaybackProxy().use { proxy ->
        val stalledCount = 20 // more than the old 16 core workers
        val stallRelease = CountDownLatch(1)
        val stalledLatch = CountDownLatch(stalledCount)
        Upstream { path, sock ->
            if (path.startsWith("/stall")) {
                val out = sock.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(ByteArray(8 * 1024) { 0x47 })
                out.flush()
                stalledLatch.countDown()
                stallRelease.await(20, TimeUnit.SECONDS)
            } else {
                respond(sock, 200, "Content-Type: video/mp2t\r\n", "FAST")
            }
        }.use { upstream ->
            val readers = Executors.newFixedThreadPool(stalledCount) { r ->
                Thread(r, "proxy-hardening-reader").apply { isDaemon = true }
            }
            val sockets = CopyOnWriteArrayList<Socket>()
            try {
                assertTrue(proxy.maxWorkerThreads >= 32)
                val stallUrl = proxy.registerSession("http://127.0.0.1:${upstream.port}/stall", "DialbirdTest/3.4.3", emptyMap(), allowPrivateLan = true)
                repeat(stalledCount) {
                    readers.execute {
                        runCatching {
                            val u = stallUrl.toParsedHttpUrlOrNull()!!
                            val s = Socket("127.0.0.1", u.port)
                            sockets.add(s)
                            val path = stallUrl.substringAfter("127.0.0.1:${u.port}")
                            s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                            s.getOutputStream().flush()
                            s.getInputStream().read(ByteArray(1024))
                        }
                    }
                }
                assertTrue("Timed out waiting for $stalledCount stalled workers", stalledLatch.await(10, TimeUnit.SECONDS))
                assertEquals(stalledCount, proxy.activeCallCount(stallUrl))

                // A new open must be served while all 20 stalled workers are still held (proving non-starvation).
                val fastUrl = proxy.registerSession("http://127.0.0.1:${upstream.port}/fast", "DialbirdTest/3.4.3", emptyMap(), allowPrivateLan = true)
                client.newCall(Request.Builder().url(fastUrl).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("FAST", resp.body!!.string())
                }
                assertEquals(stalledCount, proxy.activeCallCount(stallUrl))

                // Closing the session cancels its in-flight upstream calls and frees the workers.
                proxy.unregisterSession(stallUrl)
                assertEquals(0, proxy.activeCallCount(stallUrl))
                val freeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (proxy.activeWorkerCount > 0 && System.nanoTime() < freeDeadline) Thread.sleep(10)
                assertEquals("stalled workers must be released after unregister", 0, proxy.activeWorkerCount)
                Unit
            } finally {
                stallRelease.countDown()
                sockets.forEach { runCatching { it.close() } }
                readers.shutdownNow()
                readers.awaitTermination(3, TimeUnit.SECONDS)
            }
        }
    }

    @Test
    fun droppedPlaylistUrisAlsoDropTheirEntryTags() = OriginBoundPlaybackProxy().use { proxy ->
        val base = "http://192.168.1.50:8080/live/index.m3u8".toParsedHttpUrlOrNull()!!
        val session = OriginBoundPlaybackProxy.ProxySession(
            sessionId = "s-extinf",
            allowedOrigin = OriginBoundPlaybackProxy.OriginKey.from(base),
            userAgent = "DialbirdTest/3.4.3",
            headers = emptyMap(),
            allowPrivateLan = true,
            allowLoopback = false,
        )
        val media = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:4.0,
            seg1.ts
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:1000@0
            file:///etc/passwd
            #EXTINF:5.0,
            seg3.ts
        """.trimIndent()
        val out = proxy.rewriteHlsPlaylistForProxy(media, base, session).lines()
        assertEquals(2, out.count { it.startsWith("#EXTINF") })
        assertFalse(out.any { it.startsWith("#EXT-X-BYTERANGE") })
        assertTrue("non-entry tags are kept", out.contains("#EXT-X-KEY:METHOD=NONE"))
        // Every remaining #EXTINF is immediately followed by its own (proxied) URI.
        out.forEachIndexed { i, line ->
            if (line.startsWith("#EXTINF")) assertTrue(out[i + 1].startsWith("http://127.0.0.1:"))
        }
        assertTrue(out.last().startsWith("http://127.0.0.1:"))
        assertNotNull(out.firstOrNull { it == "#EXTINF:5.0," })

        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000
            lua:os.execute("id")
            #EXT-X-STREAM-INF:BANDWIDTH=2000
            hi/index.m3u8
        """.trimIndent()
        val masterOut = proxy.rewriteHlsPlaylistForProxy(master, base, session).lines()
        assertEquals(listOf("#EXT-X-STREAM-INF:BANDWIDTH=2000"), masterOut.filter { it.startsWith("#EXT-X-STREAM-INF") })
        assertTrue(OriginBoundPlaybackProxy.looksLikeHlsPlaylistText("﻿  \r\n#EXTM3U\n"))
        assertFalse(OriginBoundPlaybackProxy.looksLikeHlsPlaylistText("<MPD>"))
    }

    @Test
    fun upstreamFailureClassificationAndRetryAfterSanitising() {
        assertEquals(
            OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_HTTPS_DOWNGRADE,
            OriginBoundPlaybackProxy.classifyUpstreamCallFailure(IOException("wrap", CredentialTransportException(true))),
        )
        assertEquals(
            OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY,
            OriginBoundPlaybackProxy.classifyUpstreamCallFailure(IOException("Blocked public-origin socket connection to private LAN IP")),
        )
        assertEquals(
            OriginBoundPlaybackProxy.ProxyFailureKind.UPSTREAM_UNREACHABLE,
            OriginBoundPlaybackProxy.classifyUpstreamCallFailure(java.net.ConnectException("Connection refused")),
        )

        assertEquals("120", OriginBoundPlaybackProxy.sanitizeRetryAfter(" 120 "))
        assertEquals("Wed, 21 Oct 2026 07:28:00 GMT", OriginBoundPlaybackProxy.sanitizeRetryAfter("Wed, 21 Oct 2026 07:28:00 GMT"))
        assertNull(OriginBoundPlaybackProxy.sanitizeRetryAfter("120\r\nSet-Cookie: x=y"))
        assertNull(OriginBoundPlaybackProxy.sanitizeRetryAfter("<script>"))
        assertNull(OriginBoundPlaybackProxy.sanitizeRetryAfter("9".repeat(100)))
        assertNull(OriginBoundPlaybackProxy.sanitizeRetryAfter(null))
    }
}
