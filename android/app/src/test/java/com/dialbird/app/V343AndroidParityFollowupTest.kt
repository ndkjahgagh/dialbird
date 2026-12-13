package com.dialbird.app

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.player.PlaylistCookieMergeInterceptor
import com.dialbird.app.player.PlaylistCookieSeed
import com.dialbird.app.player.api.SlotPlaybackConfig
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Android/TV parity follow-ups for D-30 playlist cookies (AND-PARITY-1/-2) and D-08 multicast scope (AND-PARITY-5). */
class V343AndroidParityFollowupTest {

    // ---------------------------------------------------------------- AND-PARITY-1 (libmpv)

    @Test
    fun libmpvNeverSendsThePlaylistCookieAsAnUnscopedHeader() {
        val request = ResolvedPlaybackRequest(
            url = "https://live.example.invalid/live/x.m3u8",
            userAgent = "Dialbird/3.4",
            headers = mapOf(
                "Cookie" to "sid=SECRET; lang=en,US",
                "Origin" to "https://site.example.invalid",
                "Referer" to "https://ref.example.invalid/",
            ),
        )
        val opts = AndroidMpvPlaybackEngine.buildMpvOptions(request, SlotPlaybackConfig(channelId = "ch1", isLive = true))

        val headerFields = opts["http-header-fields"].orEmpty()
        assertFalse(headerFields, headerFields.contains("cookie", ignoreCase = true))
        assertFalse(headerFields, "SECRET" in headerFields)
        assertTrue(headerFields, "Origin: https://site.example.invalid" in headerFields)

        val cookies = "sid=SECRET; path=/; domain=live.example.invalid\n" +
            "lang=en,US; path=/; domain=live.example.invalid"
        val encoded = "cookies=%${cookies.toByteArray(Charsets.UTF_8).size}%$cookies"
        assertEquals("protocol_whitelist=[http,https,tls,tcp,crypto,data],$encoded", opts["demuxer-lavf-o"])
        assertEquals(encoded, opts["stream-lavf-o"])
        // What mpv actually hands FFmpeg: exactly two AVOptions, the whole whitelist and the cookie lines.
        assertEquals(
            mapOf("protocol_whitelist" to "http,https,tls,tcp,crypto,data", "cookies" to cookies),
            parseMpvKeyValueList(opts.getValue("demuxer-lavf-o")),
        )
        assertEquals(mapOf("cookies" to cookies), parseMpvKeyValueList(opts.getValue("stream-lavf-o")))

        // plex.direct: the cookie is scoped to the IP literal + port libmpv actually connects to, next to verifyhost.
        val plex = AndroidMpvPlaybackEngine.buildMpvOptions(
            request.copy(url = "https://192-168-1-50.abc123.plex.direct:32400/library/parts/1/file.mkv", headers = mapOf("Cookie" to "a=1")),
            SlotPlaybackConfig(channelId = "plex_1", isLive = false),
        )
        val plexCookie = "a=1; path=/; domain=192.168.1.50:32400"
        assertEquals(
            "verifyhost=192-168-1-50.abc123.plex.direct,cookies=%${plexCookie.length}%$plexCookie",
            plex["stream-lavf-o"],
        )
        assertEquals(
            mapOf("verifyhost" to "192-168-1-50.abc123.plex.direct", "cookies" to plexCookie),
            parseMpvKeyValueList(plex.getValue("stream-lavf-o")),
        )
        assertTrue(ffmpegSendsCookie(plexCookie, "https://192.168.1.50:32400/library/parts/1/file.mkv"))
        assertNull(plex["http-header-fields"])

        // No cookie: the options stay as before.
        val plain = AndroidMpvPlaybackEngine.buildMpvOptions(
            request.copy(headers = mapOf("Origin" to "https://site.example.invalid")),
            SlotPlaybackConfig(channelId = "ch1", isLive = true),
        )
        assertEquals("protocol_whitelist=[http,https,tls,tcp,crypto,data]", plain["demuxer-lavf-o"])
        assertEquals(
            mapOf("protocol_whitelist" to "http,https,tls,tcp,crypto,data"),
            parseMpvKeyValueList(plain.getValue("demuxer-lavf-o")),
        )
        assertNull(plain["stream-lavf-o"])
        assertNull(AndroidMpvPlaybackEngine.buildScopedFfmpegCookies(listOf("sid=1"), "rtsp://cam.example.invalid/live"))
        assertNull(AndroidMpvPlaybackEngine.buildScopedFfmpegCookies(listOf("; =x; bad name=1"), "https://live.example.invalid/"))
    }

    @Test
    fun scopedCookieDomainMatchesFfmpegHostStringForPortsAndIpv6() {
        fun line(url: String) = AndroidMpvPlaybackEngine.buildScopedFfmpegCookies(listOf("sid=1"), url)!!

        assertEquals("sid=1; path=/; domain=h.example.invalid", line("http://h.example.invalid/live.m3u8"))
        assertEquals("sid=1; path=/; domain=h.example.invalid:8080", line("http://h.example.invalid:8080/live.m3u8"))
        assertEquals("sid=1; path=/; domain=[::1]:8080", line("http://[::1]:8080/live.m3u8"))
        assertEquals("sid=1; path=/; domain=[fe80::1]", line("http://[fe80::1]/x.ts"))
        // An explicit default port is still part of FFmpeg's host string (OkHttp would drop it).
        assertEquals("sid=1; path=/; domain=h.example.invalid:80", line("http://user:pw@h.example.invalid:80/x.ts"))
        assertEquals("sid=1; path=/; domain=h.example.invalid:443", line("https://h.example.invalid:0443/x.ts"))

        val cases = listOf(
            "http://h.example.invalid/live.m3u8",
            "http://h.example.invalid:8080/live.m3u8",
            "https://h.example.invalid:25461/live/1.ts",
            "http://[::1]:8080/live.m3u8",
            "http://[fe80::1]/x.ts",
            "http://192.168.1.50:32400/x.ts",
        )
        for (url in cases) {
            assertTrue("cookie for $url must be sent to its own host:port", ffmpegSendsCookie(line(url), url))
        }
        // Still scoped: another port or another host gets nothing.
        assertFalse(ffmpegSendsCookie(line("http://h.example.invalid:8080/a"), "http://h.example.invalid:9090/a"))
        assertFalse(ffmpegSendsCookie(line("http://h.example.invalid:8080/a"), "http://h.example.invalid/a"))
        assertFalse(ffmpegSendsCookie(line("http://h.example.invalid/a"), "http://cdn.example.invalid/a"))
        assertNull(AndroidMpvPlaybackEngine.ffmpegCookieDomain("http://h.example.invalid:/a"))
    }

    // ---------------------------------------------------------------- AND-PARITY-2 (Media3 / OkHttp cookie jar)

    /** Minimal HTTP/1.1 loopback server (the Android unit-test classpath has no JDK HttpServer). */
    private class LoopbackServer(private val setCookie: String?, private val seen: MutableList<Pair<String, String?>>) {
        private val socket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val port: Int get() = socket.localPort

        init {
            thread(isDaemon = true, name = "parity-loopback-$port") {
                while (!socket.isClosed) {
                    val conn = runCatching { socket.accept() }.getOrNull() ?: break
                    conn.use { c ->
                        val reader = c.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val path = reader.readLine()?.split(' ')?.getOrNull(1).orEmpty()
                        var cookie: String? = null
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Cookie:", ignoreCase = true)) cookie = line.substringAfter(':').trim()
                        }
                        seen += "$port$path" to cookie
                        val extra = if (setCookie != null && path.endsWith(".m3u8")) "Set-Cookie: $setCookie\r\n" else ""
                        val body = "#EXTM3U\n"
                        c.getOutputStream().apply {
                            write(
                                ("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n$extra\r\n$body")
                                    .toByteArray(Charsets.ISO_8859_1),
                            )
                            flush()
                        }
                    }
                }
            }
        }

        fun stop() = runCatching { socket.close() }
    }

    @Test
    fun playlistCookieSurvivesServerSetCookieAndStaysOnItsOrigin() {
        val seen = CopyOnWriteArrayList<Pair<String, String?>>()
        val main = LoopbackServer("lb=node1; Path=/", seen)
        val other = LoopbackServer(null, seen)
        try {
            val client = OkHttpClient.Builder()
                .cookieJar(IptvPlayerPool.InMemoryPlaybackCookieJar())
                .addNetworkInterceptor(PlaylistCookieMergeInterceptor)
                .build()
            val origin = "http://127.0.0.1:${main.port}/live/master.m3u8".toHttpUrl()
            val headers = mapOf("Cookie" to "sid=SECRET; theme=dark", "Origin" to "https://site.example.invalid")
            fun get(url: String): Request {
                val raw = Request.Builder().url(url).build()
                return IptvPlayerPool.withOriginHeaders(raw, origin, headers)
            }

            val manifest = get(origin.toString())
            assertNull("the playlist cookie is never a raw header", manifest.header("Cookie"))
            assertEquals("https://site.example.invalid", manifest.header("Origin"))
            client.newCall(manifest).execute().close()
            client.newCall(get("http://127.0.0.1:${main.port}/live/seg1.ts")).execute().close()
            // A CDN segment on another origin gets nothing from the playlist entry.
            client.newCall(get("http://127.0.0.1:${other.port}/cdn/seg2.ts")).execute().close()
            // Even a request that still carries the tag (e.g. after a cross-origin redirect) is not seeded.
            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:${other.port}/cdn/seg3.ts")
                    .tag(PlaylistCookieSeed::class.java, PlaylistCookieSeed(origin, "sid=SECRET"))
                    .build(),
            ).execute().close()

            val byPath = seen.toMap()
            assertEquals("sid=SECRET; theme=dark", byPath["${main.port}/live/master.m3u8"])
            assertEquals(
                "server cookie and playlist cookie are merged, not replaced",
                "lb=node1; sid=SECRET; theme=dark",
                byPath["${main.port}/live/seg1.ts"],
            )
            // (The jar's own host-only cookies are port-agnostic like a browser's; the playlist cookie is not.)
            assertFalse("SECRET" in byPath["${other.port}/cdn/seg2.ts"].orEmpty())
            assertFalse("SECRET" in byPath["${other.port}/cdn/seg3.ts"].orEmpty())
            assertTrue("${other.port}/cdn/seg3.ts" in byPath)
        } finally {
            main.stop()
            other.stop()
        }
        // A server cookie with the playlist cookie's name wins, as in a browser.
        assertEquals("sid=server; theme=dark", IptvPlayerPool.mergePlaylistCookieHeader("sid=server", "sid=SECRET; theme=dark"))
        assertEquals("sid=SECRET", IptvPlayerPool.mergePlaylistCookieHeader(null, "sid=SECRET"))
    }

    // ---------------------------------------------------------------- AND-PARITY-5 (multicast scope)

    @Test
    fun multicastScopeMatchesDesktopTable() {
        val failingDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException(hostname)
        }
        val client = OkHttpClient.Builder().dns(failingDns).build()
        fun allowed(url: String, lan: Boolean): Boolean = MpvStreamSecurity.resolveAuthenticatedRedirects(
            request = ResolvedPlaybackRequest(url = url, userAgent = "Dialbird/3.4", allowPrivateLan = lan),
            httpClient = client,
            isLive = true,
        ) is MpvStreamSecurity.RedirectResolutionResult.Success

        // Same table as Desktop V343DesktopMpvProxyHardeningTest.localScopeMulticastFollowsPrivateLanAndNodeLocalIsAlwaysRejected.
        for (url in listOf("udp://224.0.0.251:5353", "udp://@239.255.255.250:1900", "rtp://[ff02::fb]:5004", "udp://[ff05::2]:1234")) {
            assertFalse("$url must need allowPrivateLan", allowed(url, lan = false))
            assertTrue("$url is fine with allowPrivateLan", allowed(url, lan = true))
        }
        assertFalse(allowed("udp://[ff01::1]:1234", lan = true))
        assertFalse(allowed("udp://[ff00::1]:1234", lan = true))
        for (url in listOf("udp://@239.1.1.1:1234", "udp://239.35.10.1:10000", "rtp://232.1.2.3:5004", "udp://[ff0e::1]:1234", "udp://[ff38::1]:1234")) {
            assertTrue("$url is a routed group", allowed(url, lan = false))
        }
    }

    @Test
    fun multicastHostnamesAreResolvedAndScopedLikeLiterals() {
        val zone = mapOf(
            "ssdp.example.invalid" to listOf(InetAddress.getByName("239.255.255.250")),
            "lan.example.invalid" to listOf(InetAddress.getByName("192.168.1.50")),
            "iptv.example.invalid" to listOf(InetAddress.getByName("239.1.1.1")),
            "mdns6.example.invalid" to listOf(InetAddress.getByName("ff02::fb")),
            "node6.example.invalid" to listOf(InetAddress.getByName("ff01::1")),
            "loop.example.invalid" to listOf(InetAddress.getByName("127.0.0.1")),
            "mixed.example.invalid" to listOf(InetAddress.getByName("239.1.1.1"), InetAddress.getByName("239.255.255.250")),
        )
        val lookups = CopyOnWriteArrayList<String>()
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                lookups += hostname
                return zone[hostname] ?: throw UnknownHostException(hostname)
            }
        }
        val client = OkHttpClient.Builder().dns(fakeDns).build()
        fun allowed(url: String, lan: Boolean): Boolean = MpvStreamSecurity.resolveAuthenticatedRedirects(
            request = ResolvedPlaybackRequest(url = url, userAgent = "Dialbird/3.4", allowPrivateLan = lan),
            httpClient = client,
            isLive = true,
        ) is MpvStreamSecurity.RedirectResolutionResult.Success

        for (scheme in listOf("udp", "rtp")) {
            // Local-network groups and private unicast need allowPrivateLan, exactly like their literals.
            for (host in listOf("ssdp.example.invalid", "lan.example.invalid", "mdns6.example.invalid", "mixed.example.invalid")) {
                assertFalse("$scheme $host must need allowPrivateLan", allowed("$scheme://$host:1900", lan = false))
                assertTrue("$scheme $host is fine with allowPrivateLan", allowed("$scheme://@$host:1900", lan = true))
            }
            assertTrue(allowed("$scheme://iptv.example.invalid:1234", lan = false))
            for (host in listOf("node6.example.invalid", "loop.example.invalid", "missing.example.invalid")) {
                assertFalse("$scheme $host is never allowed", allowed("$scheme://$host:1234", lan = true))
            }
        }
        assertTrue("ssdp.example.invalid" in lookups)
        // Literals are judged without DNS.
        lookups.clear()
        assertTrue(allowed("udp://239.1.1.1:1234", lan = false))
        assertTrue(allowed("udp://192.168.1.50:1234", lan = true))
        assertTrue(lookups.isEmpty())
    }

    /**
     * mpv's key/value-list splitter (m_option.c `parse_keyvalue_list` + `read_subparam`): `key=value` pairs
     * separated by `,`; a value may be `[...]`-quoted, `"..."`-quoted or `%n%`-length-prefixed (n in bytes).
     */
    private fun parseMpvKeyValueList(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val bytes = raw.toByteArray(Charsets.UTF_8)
        var i = 0
        fun readUntil(terms: String): String {
            val start = i
            while (i < bytes.size && bytes[i].toInt().toChar() !in terms) i++
            return String(bytes, start, i - start, Charsets.UTF_8)
        }
        while (i < bytes.size) {
            val key = readUntil("=")
            check(i < bytes.size && bytes[i] == '='.code.toByte()) { "Expected '=' and a value after '$key'" }
            i++
            val value = when (bytes.getOrNull(i)?.toInt()?.toChar()) {
                '[' -> { i++; readUntil("]").also { check(i < bytes.size) { "unterminated [" }; i++ } }
                '"' -> { i++; readUntil("\"").also { check(i < bytes.size) { "unterminated quote" }; i++ } }
                '%' -> {
                    i++
                    val n = readUntil("%").toInt()
                    i++
                    String(bytes, i, n, Charsets.UTF_8).also { i += n }
                }
                else -> readUntil(",")
            }
            check(out.put(key, value) == null) { "duplicate key $key" }
            if (i < bytes.size) {
                check(bytes[i] == ','.code.toByte()) { "Expected ',' after '$key'" }
                i++
            }
        }
        return out
    }

    /**
     * FFmpeg http.c `get_cookies()` rule for one request: the cookie's `domain` must be a case-insensitive suffix
     * of `hoststr` (`ff_url_join(hostname, port)`: IPv6 bracketed, `:port` when the URL has one) and its `path`
     * a prefix of the request path.
     */
    private fun ffmpegSendsCookie(setCookieLines: String, requestUrl: String): Boolean {
        val afterScheme = requestUrl.substringAfter("://")
        val authority = afterScheme.substringBefore('/').substringAfterLast('@')
        val path = "/" + afterScheme.substringAfter('/', "")
        val (host, port) = if (authority.startsWith("[")) {
            authority.substring(1, authority.indexOf(']')) to authority.substringAfter("]").removePrefix(":").toIntOrNull()
        } else {
            authority.substringBefore(':') to authority.substringAfter(':', "").toIntOrNull()
        }
        val hostStr = (if (':' in host) "[$host]" else host) + (port?.let { ":$it" } ?: "")
        return setCookieLines.split('\n').any { cookie ->
            val params = cookie.split(';').drop(1).associate { it.trim().substringBefore('=').lowercase() to it.trim().substringAfter('=') }
            val domain = params["domain"]
            val domainOk = domain == null ||
                (hostStr.length >= domain.length && hostStr.substring(hostStr.length - domain.length).equals(domain, ignoreCase = true))
            val cookiePath = params["path"]
            domainOk && cookiePath != null && path.startsWith(cookiePath, ignoreCase = true)
        }
    }
}
