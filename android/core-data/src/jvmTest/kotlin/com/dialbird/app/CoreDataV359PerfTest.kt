package com.dialbird.app

import androidx.room.useReaderConnection
import com.dialbird.app.data.config.CachedChannelProjection
import com.dialbird.app.data.config.CachedSourceSummary
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.db.DESKTOP_DEFAULT_CACHE_SIZE_KB
import com.dialbird.app.data.db.DESKTOP_MMAP_SIZE_BYTES_64BIT
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.desktopSqliteMmapSizeBytes
import com.dialbird.app.data.db.is64BitJvmArch
import com.dialbird.app.data.db.isMacOs
import com.dialbird.app.data.db.jvmAvailableRamBytes
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.MAX_REDIRECT_DRAIN_BYTES
import com.dialbird.app.data.ingest.POSITIVE_DNS_TTL_MS
import com.dialbird.app.data.ingest.REDIRECT_DRAIN_TIMEOUT_MS
import com.dialbird.app.data.ingest.SHARED_BASE_POOL_KEEP_ALIVE_MINUTES
import com.dialbird.app.data.ingest.drainSmallRedirectBodyAndClose
import kotlinx.coroutines.test.runTest
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Path.Companion.toPath
import okio.Source
import okio.Timeout
import okio.buffer
import okio.fakefilesystem.FakeFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class CoreDataV359PerfTest {

    private fun sampleSnapshot(version: Int = StartupCatalogCache.CURRENT_VERSION): StartupCatalogSnapshot =
        StartupCatalogSnapshot(
            version = version,
            savedAtEpochSec = 1_796_428_800L,
            totalVisibleCount = 1,
            sources = listOf(
                CachedSourceSummary(
                    id = "s1",
                    name = "Test Source",
                    sourceType = "M3U_PLAYLIST",
                    classificationMode = "RAW_PROVIDER_SMART_FILTER",
                ),
            ),
            buckets = listOf("News"),
            channels = listOf(
                CachedChannelProjection(
                    channelId = "c1",
                    sourceId = "s1",
                    title = "Example News",
                    bucket = "News",
                ),
            ),
        )

    @Test
    fun startupCatalogCacheSinglePassRejectsMissingAndWrongVersion() {
        val snap = sampleSnapshot()
        val encoded = StartupCatalogCache.encode(snap)
        assertTrue("Encoded JSON must include version field", "\"version\":1" in encoded)

        val decoded = StartupCatalogCache.decode(encoded)
        assertNotNull(decoded)
        assertEquals(StartupCatalogCache.CURRENT_VERSION, decoded!!.version)
        assertEquals("Example News", decoded.channels.single().title)

        val missingVersion =
            """{"savedAtEpochSec":1796428800,"totalVisibleCount":0,"sources":[],"buckets":[],"channels":[]}"""
        val wrongVersion =
            """{"version":99,"savedAtEpochSec":1796428800,"totalVisibleCount":0,"sources":[],"buckets":[],"channels":[]}"""
        val zeroVersion =
            """{"version":0,"savedAtEpochSec":1796428800,"totalVisibleCount":0,"sources":[],"buckets":[],"channels":[]}"""

        assertNull(StartupCatalogCache.decode(missingVersion))
        assertNull(StartupCatalogCache.decode(wrongVersion))
        assertNull(StartupCatalogCache.decode(zeroVersion))

        val fs = FakeFileSystem()
        val validPath = "/cache/valid_startup.json".toPath()
        val (saved, savedStats) = StartupCatalogCache.saveWithStatsPath(
            enabled = true,
            parentalEnabled = false,
            target = validPath,
            snapshot = snap,
            fs = fs,
        )
        assertTrue(saved)
        assertEquals(1, savedStats.channelCount)

        val (readSnap, readStats) = StartupCatalogCache.readWithStatsPath(
            enabled = true,
            parentalEnabled = false,
            file = validPath,
            fs = fs,
        )
        assertNotNull(readSnap)
        assertEquals(1, readStats.channelCount)
        assertEquals(1, StartupCatalogCache.statsPath(validPath, fs).channelCount)

        for (badJson in listOf(missingVersion, wrongVersion)) {
            val badPath = "/cache/bad_startup.json".toPath()
            fs.createDirectories(badPath.parent!!)
            fs.write(badPath) { writeUtf8(badJson) }
            val (badSnap, _) = StartupCatalogCache.readWithStatsPath(
                enabled = true,
                parentalEnabled = false,
                file = badPath,
                fs = fs,
            )
            assertNull(badSnap)
            assertFalse("Invalid-version cache file must be purged", fs.exists(badPath))
        }
    }

    @Test
    fun boundedRedirectDrainReusesKeepAliveAndBoundsLargeOrStalledBodies() {
        assertEquals(5L, SHARED_BASE_POOL_KEEP_ALIVE_MINUTES)
        assertEquals(4_096L, MAX_REDIRECT_DRAIN_BYTES)
        assertEquals(100L, REDIRECT_DRAIN_TIMEOUT_MS)

        // Small fixed-length, exact 4 KiB fixed-length, and small chunked 302 bodies all reuse the socket.
        assertEquals(1, runKeepAliveRedirectScenario(bodyBytes = 120, chunked = false))
        assertEquals(1, runKeepAliveRedirectScenario(bodyBytes = 4_096, chunked = false))
        assertEquals(1, runKeepAliveRedirectScenario(bodyBytes = 128, chunked = true))

        val req = Request.Builder().url("http://example.invalid/redirect").build()

        // Explicit Content-Length > 4 KiB must skip draining and close immediately.
        val skippedBytes = AtomicLong(0L)
        val skippedClosed = AtomicBoolean(false)
        val overLimitResp = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(302)
            .message("Found")
            .body(countingBody(totalBytes = 16_384L, declaredLength = 5_000L, readCounter = skippedBytes, closedFlag = skippedClosed))
            .build()
        drainSmallRedirectBodyAndClose(overLimitResp)
        assertEquals(0L, skippedBytes.get())
        assertTrue(skippedClosed.get())

        // Unknown-length (> 4 KiB) body must stop reading after the first bounded buffer segment instead of draining 32 KiB.
        val chunkedReadBytes = AtomicLong(0L)
        val chunkedClosed = AtomicBoolean(false)
        val overLimitChunkedResp = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(302)
            .message("Found")
            .body(countingBody(totalBytes = 32_768L, declaredLength = -1L, readCounter = chunkedReadBytes, closedFlag = chunkedClosed))
            .build()
        drainSmallRedirectBodyAndClose(overLimitChunkedResp)
        assertTrue("Expected bounded read << 32 KiB, got ${chunkedReadBytes.get()}", chunkedReadBytes.get() in 4_097L..8_192L)
        assertTrue(chunkedClosed.get())

        // Slow/stalled redirect body must hit the ~100 ms drain deadline and close without waiting for readTimeout.
        val releaseServer = CountDownLatch(1)
        val server = ServerSocket(0, 2, InetAddress.getLoopbackAddress()).apply { soTimeout = 5_000 }
        val serverThread = thread(isDaemon = true, name = "test-stall-redirect") {
            runCatching {
                server.accept().use { sock ->
                    readHttpRequestHead(sock.getInputStream())
                    sock.getOutputStream().write(
                        "HTTP/1.1 302 Found\r\nLocation: /final\r\nContent-Length: 500\r\nConnection: keep-alive\r\n\r\n"
                            .toByteArray(Charsets.US_ASCII),
                    )
                    sock.getOutputStream().flush()
                    releaseServer.await(3, TimeUnit.SECONDS)
                }
            }
        }
        try {
            OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
                .useForTest { client ->
                    val stallReq = Request.Builder().url("http://127.0.0.1:${server.localPort}/stall").build()
                    val resp = client.newCall(stallReq).execute()
                    val startNs = System.nanoTime()
                    drainSmallRedirectBodyAndClose(resp, timeoutMs = 100L)
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                    assertTrue("Stalled redirect drain took too long: ${elapsedMs}ms", elapsedMs < 3_000L)
                }
        } finally {
            releaseServer.countDown()
            runCatching { server.close() }
            serverThread.join(2_000L)
        }
    }

    @Test
    fun parallelDohQueriesConcurrentlyFavorsIpv4AndCachesExtendedTtl() {
        assertEquals(240_000L, POSITIVE_DNS_TTL_MS)
        assertTrue(POSITIVE_DNS_TTL_MS in 180_000L..300_000L)

        val bothStarted = CountDownLatch(2)
        val totalCalls = AtomicInteger(0)
        val bothEnteredConcurrently = AtomicBoolean(false)
        val prevDohEnabled = IptvHttpClient.isDohEnabled()
        val prevDohProvider = IptvHttpClient.currentDohProvider().id
        try {
            IptvHttpClient.configureDoh(enabled = true, providerId = "cloudflare")
            val dns = IptvHttpClient.CachedIpv4FirstDns(
                upstreamDns = Dns.SYSTEM,
                dohExecutor = { req ->
                    totalCalls.incrementAndGet()
                    bothStarted.countDown()
                    if (bothStarted.await(2, TimeUnit.SECONDS)) {
                        bothEnteredConcurrently.set(true)
                    }
                    val url = req.url.toString()
                    val json = if ("type=AAAA" in url) {
                        """{"Status":0,"Answer":[{"type":28,"data":"2001:db8::10"}]}"""
                    } else {
                        """{"Status":0,"Answer":[{"type":1,"data":"203.0.113.10"}]}"""
                    }
                    json.encodeToByteArray()
                },
            )

            val addresses = dns.lookup("parallel.example.invalid")
            assertTrue("Expected A and AAAA DoH queries to run concurrently", bothEnteredConcurrently.get())
            assertEquals(2, totalCalls.get())
            assertEquals(2, addresses.size)
            assertTrue(addresses[0] is Inet4Address)
            assertEquals("203.0.113.10", addresses[0].hostAddress)
            assertTrue(addresses[1] is Inet6Address)
            assertTrue(addresses[1].address.contentEquals(InetAddress.getByName("2001:db8::10").address))

            // Repeat lookup must hit the positive DNS cache without issuing additional DoH queries.
            val cached = dns.lookup("parallel.example.invalid")
            assertEquals(2, totalCalls.get())
            assertEquals("203.0.113.10", cached[0].hostAddress)

            // Cache invalidation forces fresh concurrent resolution.
            dns.clearPositiveCache()
            dns.lookup("parallel.example.invalid")
            assertEquals(4, totalCalls.get())
        } finally {
            IptvHttpClient.configureDoh(enabled = prevDohEnabled, providerId = prevDohProvider)
        }
    }

    @Test
    fun sqliteConnectionPragmaHelpersAndDesktopPoolInheritance() = runTest {
        assertTrue(DESKTOP_DEFAULT_CACHE_SIZE_KB in -128_000..-64_000)

        assertTrue(is64BitJvmArch("amd64"))
        assertTrue(is64BitJvmArch("x86_64"))
        assertTrue(is64BitJvmArch("aarch64"))
        assertTrue(is64BitJvmArch("arm64"))
        assertFalse(is64BitJvmArch("x86"))
        assertFalse(is64BitJvmArch("i386"))
        assertFalse(is64BitJvmArch("arm"))
        assertFalse(is64BitJvmArch("armeabi-v7a"))

        assertEquals(0L, desktopSqliteMmapSizeBytes("x86"))
        assertEquals(DESKTOP_MMAP_SIZE_BYTES_64BIT, desktopSqliteMmapSizeBytes("x86_64"))

        assertTrue(isMacOs("Mac OS X"))
        assertTrue(isMacOs("Darwin"))
        assertFalse(isMacOs("Windows 11"))
        assertFalse(isMacOs("Linux"))
        assertEquals(-1L, jvmAvailableRamBytes(osName = "Mac OS X", freePhysicalBytes = { 32L * 1024L * 1024L }))
        assertEquals(512L * 1024L * 1024L, jvmAvailableRamBytes(osName = "Linux", freePhysicalBytes = { 512L * 1024L * 1024L }))

        val withMmap = DialbirdDatabase.buildSqliteConnectionPragmas(
            cacheSizeKb = 64_000,
            mmapSizeBytes = DESKTOP_MMAP_SIZE_BYTES_64BIT,
            busyTimeoutMs = 10_000,
        )
        assertEquals(
            listOf(
                "PRAGMA busy_timeout = 10000",
                "PRAGMA synchronous = NORMAL",
                "PRAGMA temp_store = MEMORY",
                "PRAGMA cache_size = -64000",
                "PRAGMA mmap_size = $DESKTOP_MMAP_SIZE_BYTES_64BIT",
            ),
            withMmap,
        )

        val withoutMmap = DialbirdDatabase.buildSqliteConnectionPragmas(
            cacheSizeKb = -32_000,
            mmapSizeBytes = 0L,
            busyTimeoutMs = 0,
        )
        assertEquals(
            listOf(
                "PRAGMA synchronous = NORMAL",
                "PRAGMA temp_store = MEMORY",
                "PRAGMA cache_size = -32000",
            ),
            withoutMmap,
        )

        val tempDir = Files.createTempDirectory("dialbird-v359-pragmas-").toFile()
        val dbFile = tempDir.resolve("dialbird.db")
        val db = DialbirdDatabase.buildJvmDatabase(dbFile)
        try {
            var busyTimeout = 0
            var cacheSize = 0
            var tempStore = 0
            var synchronous = -1
            var mmapSize = -1L
            db.useReaderConnection { conn ->
                conn.usePrepared("PRAGMA busy_timeout") { stmt -> if (stmt.step()) busyTimeout = stmt.getInt(0) }
                conn.usePrepared("PRAGMA cache_size") { stmt -> if (stmt.step()) cacheSize = stmt.getInt(0) }
                conn.usePrepared("PRAGMA temp_store") { stmt -> if (stmt.step()) tempStore = stmt.getInt(0) }
                conn.usePrepared("PRAGMA synchronous") { stmt -> if (stmt.step()) synchronous = stmt.getInt(0) }
                conn.usePrepared("PRAGMA mmap_size") { stmt -> if (stmt.step()) mmapSize = stmt.getLong(0) }
            }
            assertEquals(10_000, busyTimeout)
            assertEquals(DESKTOP_DEFAULT_CACHE_SIZE_KB, cacheSize)
            assertEquals(2, tempStore) // MEMORY
            assertEquals(1, synchronous) // NORMAL
            val configuredMmap = desktopSqliteMmapSizeBytes(System.getProperty("os.arch").orEmpty())
            if (configuredMmap == 0L) {
                assertEquals(0L, mmapSize)
            } else if (mmapSize == 0L) {
                var probeMmap = -1L
                db.useReaderConnection { conn ->
                    conn.usePrepared("PRAGMA mmap_size = 65536") { stmt ->
                        if (stmt.step()) probeMmap = stmt.getLong(0)
                    }
                }
                assertEquals(
                    "SQLite supports mmap (probe returned $probeMmap) yet buildJvmDatabase left mmap_size at 0",
                    0L,
                    probeMmap,
                )
            } else {
                assertEquals("Unexpected mmap_size=$mmapSize", configuredMmap, mmapSize)
            }
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    private fun countingBody(
        totalBytes: Long,
        declaredLength: Long,
        readCounter: AtomicLong,
        closedFlag: AtomicBoolean,
    ): okhttp3.ResponseBody {
        val rawSource = object : Source {
            private var remaining = totalBytes
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (remaining <= 0L) return -1L
                val n = minOf(remaining, byteCount)
                sink.write(ByteArray(n.toInt()) { 'z'.code.toByte() })
                remaining -= n
                readCounter.addAndGet(n)
                return n
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() {
                closedFlag.set(true)
            }
        }
        return object : ForwardingSource(rawSource) {}.buffer()
            .asResponseBody("text/plain".toMediaType(), declaredLength)
    }

    private fun runKeepAliveRedirectScenario(bodyBytes: Int, chunked: Boolean): Int {
        val accepted = AtomicInteger(0)
        val servedFinal = AtomicBoolean(false)
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress()).apply { soTimeout = 5_000 }
        val serverThread = thread(isDaemon = true, name = "test-keepalive-$bodyBytes-$chunked") {
            while (!server.isClosed && !servedFinal.get() && accepted.get() < 2) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                accepted.incrementAndGet()
                runCatching {
                    sock.soTimeout = 5_000
                    sock.use { s ->
                        val input = s.getInputStream()
                        val out = s.getOutputStream()
                        while (!servedFinal.get()) {
                            val head = readHttpRequestHead(input) ?: break
                            if (head.startsWith("GET /redirect ")) {
                                if (chunked) {
                                    out.write(
                                        "HTTP/1.1 302 Found\r\nLocation: /final\r\nTransfer-Encoding: chunked\r\nConnection: keep-alive\r\n\r\n"
                                            .toByteArray(Charsets.US_ASCII),
                                    )
                                    if (bodyBytes > 0) {
                                        out.write("${bodyBytes.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                                        out.write(ByteArray(bodyBytes) { 'x'.code.toByte() })
                                        out.write("\r\n".toByteArray(Charsets.US_ASCII))
                                    }
                                    out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                                } else {
                                    out.write(
                                        "HTTP/1.1 302 Found\r\nLocation: /final\r\nContent-Length: $bodyBytes\r\nConnection: keep-alive\r\n\r\n"
                                            .toByteArray(Charsets.US_ASCII),
                                    )
                                    if (bodyBytes > 0) {
                                        out.write(ByteArray(bodyBytes) { 'x'.code.toByte() })
                                    }
                                }
                                out.flush()
                            } else {
                                out.write(
                                    "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
                                        .toByteArray(Charsets.US_ASCII),
                                )
                                out.flush()
                                servedFinal.set(true)
                                break
                            }
                        }
                    }
                }
            }
        }
        try {
            val client = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .connectionPool(ConnectionPool(2, 1, TimeUnit.MINUTES))
                .protocols(listOf(Protocol.HTTP_1_1))
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor { chain ->
                    val resp = chain.proceed(chain.request())
                    if (resp.code == 302) {
                        val nextUrl = resp.request.url.resolve(resp.header("Location")!!)!!
                        drainSmallRedirectBodyAndClose(resp)
                        chain.proceed(resp.request.newBuilder().url(nextUrl).build())
                    } else {
                        resp
                    }
                }
                .build()
            val req = Request.Builder().url("http://127.0.0.1:${server.localPort}/redirect").build()
            client.newCall(req).execute().use { finalResp ->
                assertEquals(200, finalResp.code)
                assertEquals("OK", finalResp.body?.string())
            }
            return accepted.get()
        } finally {
            runCatching { server.close() }
            serverThread.join(2_000L)
        }
    }

    private fun readHttpRequestHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return buf.toString("US-ASCII")
                b == '\r'.code -> 1
                else -> 0
            }
        }
    }
}
