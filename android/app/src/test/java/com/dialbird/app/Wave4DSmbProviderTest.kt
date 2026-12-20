package com.dialbird.app

import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.recording.PlexSmbMedia3DataSource
import com.dialbird.app.recording.PlexSmbProbeResult
import com.dialbird.app.recording.PlexSmbProber
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.SmbLoopbackHttpProxy
import com.dialbird.app.recording.SmbReadSession
import com.hierynomus.smbj.common.SMBRuntimeException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@UnstableApi
class Wave4DSmbProviderTest {

    private class InMemorySmbReadSession(
        private val bytes: ByteArray,
        private val closedFlag: AtomicBoolean = AtomicBoolean(false),
    ) : SmbReadSession {
        override val fileLength: Long get() = bytes.size.toLong()

        override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
            if (offset >= bytes.size.toLong()) return 0
            val avail = (bytes.size.toLong() - offset).toInt()
            val n = minOf(length, avail)
            System.arraycopy(bytes, offset.toInt(), dst, dstOffset, n)
            return n
        }

        override fun close() {
            closedFlag.set(true)
        }
    }

    @Test
    fun plexSmbUri_parsesPlexSmbAndLanSmbAndRejectsTraversalAndWan() {
        val plexParsed = PlexSmbUri.parseAnySmbUri("plexsmb://Media4K/Movies/Dune.2021.mkv")
        assertNotNull(plexParsed)
        assertEquals("Media4K", plexParsed!!.shareName)
        assertEquals("Movies\\Dune.2021.mkv", plexParsed.relativePath)
        assertNull(plexParsed.hostOverride)
        assertFalse(plexParsed.isDvrAuthority)

        val smbParsed = PlexSmbUri.parseAnySmbUri("smb://192.168.1.50/Media4K/Movies/Dune.2021.mkv")
        assertNotNull(smbParsed)
        assertEquals("Media4K", smbParsed!!.shareName)
        assertEquals("Movies\\Dune.2021.mkv", smbParsed.relativePath)
        assertEquals("192.168.1.50", smbParsed.hostOverride)
        assertFalse(smbParsed.isDvrAuthority)

        val dvrParsed = PlexSmbUri.parseAnySmbUri("smb://dialbird-nas/Dialbird/rec.ts")
        assertNotNull(dvrParsed)
        assertTrue(dvrParsed!!.isDvrAuthority)
        assertEquals("Dialbird\\rec.ts", dvrParsed.relativePath)

        assertNull(PlexSmbUri.parseAnySmbUri("smb://192.168.1.50/MediaOnly"))
        assertNull(PlexSmbUri.parseAnySmbUri("smb://192.168.1.50/Media/../secret.mkv"))
        assertNull(PlexSmbUri.parseAnySmbUri("plexsmb://Media/%2e%2e/secret.mkv"))
        assertNull(PlexSmbUri.parseAnySmbUri("plexsmb://Media/C:/secret.mkv"))

        val plexCfg = PlexConfig(
            enabled = true,
            lanBaseUrls = listOf("https://192-168-1-50.test.plex.direct:32400"),
            smbUsername = "nasuser",
            smbPassword = "pw",
            smbDomain = "CORP",
            smbAllowUnencryptedSmb2Fallback = true,
        )
        val allowed = PlexSmbMedia3DataSource.resolveReadOnlySmbConfig(
            shareName = "Media4K",
            plexConfig = plexCfg,
            uriHostOverride = "192.168.1.50",
        )
        assertNotNull(allowed)
        assertEquals("192.168.1.50", allowed!!.host)
        assertEquals("CORP", allowed.domain)
        assertEquals("nasuser", allowed.username)

        val blockedUnconfiguredLan = PlexSmbMedia3DataSource.resolveReadOnlySmbConfig(
            shareName = "Media4K",
            plexConfig = plexCfg,
            uriHostOverride = "192.168.1.99",
        )
        assertNull(blockedUnconfiguredLan)

        val blockedWan = PlexSmbMedia3DataSource.resolveReadOnlySmbConfig(
            shareName = "Media4K",
            plexConfig = plexCfg,
            uriHostOverride = "8.8.8.8",
        )
        assertNull(blockedWan)
    }

    @Test
    fun plexSmbProber_publishesSuccessOnlyAfterClosingSession() = runBlocking {
        val closing = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val calls = AtomicInteger()
        val session = object : SmbReadSession by InMemorySmbReadSession(byteArrayOf(1)) {
            override fun close() {
                calls.incrementAndGet()
                closing.countDown()
                allowClose.await(5, TimeUnit.SECONDS)
            }
        }
        val result = async(Dispatchers.Default) {
            PlexSmbProber.probeOffMain(
                uriString = "plexsmb://Media4K/Movies/film.mkv",
                plexConfigProvider = {
                    PlexConfig(enabled = true, smbHostOverride = "192.168.1.50", smbUsername = "u", smbPassword = "p")
                },
                sessionOpener = { _, _ -> session },
            )
        }
        try {
            assertTrue("Probe never reached close", closing.await(3, TimeUnit.SECONDS))
            assertNull("Probe completed while close was blocked", withTimeoutOrNull(200) { result.await() })
        } finally {
            allowClose.countDown()
        }
        assertEquals(PlexSmbProbeResult.Reachable(fileLengthBytes = 1, verifiedBytes = 1), result.await())
        assertEquals(1, calls.get())
    }

    @Test
    fun plexSmbProber_closesLateSessionOnceAfterCancellation() = runBlocking {
        val opening = CountDownLatch(1)
        val allowOpen = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val duplicate = CountDownLatch(1)
        val session = object : SmbReadSession by InMemorySmbReadSession(byteArrayOf(1)) {
            override fun close() {
                if (closed.count == 0L) duplicate.countDown()
                closed.countDown()
            }
        }
        val job = launch(Dispatchers.Default) {
            PlexSmbProber.probeOffMain(
                uriString = "plexsmb://Media4K/Movies/film.mkv",
                plexConfigProvider = {
                    PlexConfig(enabled = true, smbHostOverride = "192.168.1.50", smbUsername = "u", smbPassword = "p")
                },
                sessionOpener = { _, _ ->
                    opening.countDown()
                    allowOpen.await(5, TimeUnit.SECONDS)
                    session
                },
            )
        }
        try {
            assertTrue("Probe never reached open", opening.await(3, TimeUnit.SECONDS))
            job.cancelAndJoin()
        } finally {
            allowOpen.countDown()
        }
        assertTrue("Late session leaked", closed.await(3, TimeUnit.SECONDS))
        assertFalse("Late session closed twice", duplicate.await(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun plexSmbProber_runsOffCallingThreadAndTimesOutBoundedly() = runTest {
        val testThreadName = Thread.currentThread().name
        val openedThreadName = AtomicReference<String?>(null)
        val closedFlag = AtomicBoolean(false)
        val plexCfg = PlexConfig(
            enabled = true,
            smbHostOverride = "192.168.1.50",
            smbUsername = "u",
            smbPassword = "p",
            smbDomain = "WORKGROUP",
        )
        val payload = ByteArray(4096) { idx -> (idx and 0xFF).toByte() }

        val ok = PlexSmbProber.probeOffMain(
            uriString = "plexsmb://Media4K/Movies/film.mkv",
            plexConfigProvider = { plexCfg },
            timeoutMs = 1_500L,
            sessionOpener = { _, _ ->
                openedThreadName.set(Thread.currentThread().name)
                InMemorySmbReadSession(payload, closedFlag)
            },
        )
        assertTrue(ok is PlexSmbProbeResult.Reachable)
        val reachable = ok as PlexSmbProbeResult.Reachable
        assertEquals(4096L, reachable.fileLengthBytes)
        assertEquals(1, reachable.verifiedBytes)
        assertTrue(closedFlag.get())
        assertNotNull(openedThreadName.get())
        assertFalse(openedThreadName.get() == testThreadName)

        // Hanging SMB connect/open must time out boundedly and not hang the caller.
        val releaseSlowOpen = CountDownLatch(1)
        val timedOut = try {
            PlexSmbProber.probeOffMain(
                uriString = "plexsmb://Media4K/Movies/slow.mkv",
                plexConfigProvider = { plexCfg },
                timeoutMs = 150L,
                sessionOpener = { _, _ ->
                    releaseSlowOpen.await(5, TimeUnit.SECONDS)
                    InMemorySmbReadSession(payload)
                },
            )
        } finally {
            releaseSlowOpen.countDown()
        }
        assertTrue(timedOut is PlexSmbProbeResult.Unreachable)
        assertEquals("TIMED_OUT", (timedOut as PlexSmbProbeResult.Unreachable).errorCode)

        // Auth/open exception returns Unreachable cleanly.
        val failed = PlexSmbProber.probeOffMain(
            uriString = "plexsmb://Media4K/Movies/denied.mkv",
            plexConfigProvider = { plexCfg },
            timeoutMs = 1_000L,
            sessionOpener = { _, _ -> throw IOException("STATUS_LOGON_FAILURE") },
        )
        assertTrue(failed is PlexSmbProbeResult.Unreachable)
        assertEquals("IO_ERROR", (failed as PlexSmbProbeResult.Unreachable).errorCode)
    }

    @Test
    fun smbLoopbackHttpProxy_servesRangeHead416404AndBoundsRoutes() {
        val totalSize = 300 * 1024
        val payload = ByteArray(totalSize) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
        val cfg = SmbDvrConfig(
            enabled = true,
            host = "192.168.1.50",
            share = "Media4K",
            username = "u",
            password = "p",
            domain = "WORKGROUP",
        )
        SmbLoopbackHttpProxy(
            readAheadBytes = 64 * 1024,
            writeChunkBytes = 16 * 1024,
            maxConcurrentStreams = 2,
            maxRegisteredRoutes = 3,
            sessionOpener = { _, _ -> InMemorySmbReadSession(payload) },
        ).use { proxy ->
            val urlStr = proxy.registerTarget(cfg, "Movies/4K/Dune.mkv")
            assertNotNull(urlStr)
            val streamUrl = URL(urlStr)

            // 1. HEAD request returns 200 + Accept-Ranges + exact Content-Length
            val headConn = (streamUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(200, headConn.responseCode)
            assertEquals("bytes", headConn.getHeaderField("Accept-Ranges"))
            assertEquals(totalSize.toString(), headConn.getHeaderField("Content-Length"))
            assertEquals("video/x-matroska", headConn.getHeaderField("Content-Type"))
            headConn.disconnect()

            // 2. Partial byte Range request -> 206 Partial Content
            val rangeConn = (streamUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=1000-2047")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, rangeConn.responseCode)
            assertEquals("bytes 1000-2047/$totalSize", rangeConn.getHeaderField("Content-Range"))
            val slice = rangeConn.inputStream.use { it.readBytes() }
            assertArrayEquals(payload.copyOfRange(1000, 2048), slice)
            rangeConn.disconnect()

            // 3. Suffix Range request -> 206 tail bytes
            val suffixConn = (streamUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=-512")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, suffixConn.responseCode)
            val tail = suffixConn.inputStream.use { it.readBytes() }
            assertArrayEquals(payload.copyOfRange(totalSize - 512, totalSize), tail)
            suffixConn.disconnect()

            // 4. Out-of-bounds Range -> 416 Range Not Satisfiable
            val oobConn = (streamUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=${totalSize + 100}-")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(416, oobConn.responseCode)
            oobConn.disconnect()

            // 5. Full GET -> 200 exact payload
            val fullConn = (streamUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2_000
                readTimeout = 4_000
            }
            assertEquals(200, fullConn.responseCode)
            val fullBody = fullConn.inputStream.use { it.readBytes() }
            assertArrayEquals(payload, fullBody)
            fullConn.disconnect()

            // 6. Route table cap (maxRegisteredRoutes = 3) evicts eldest route & returns 404 for unknown/revoked
            val r2 = proxy.registerTarget(cfg, "Movies/2.mkv")!!
            val r3 = proxy.registerTarget(cfg, "Movies/3.mkv")!!
            val r4 = proxy.registerTarget(cfg, "Movies/4.mkv")!!
            assertEquals(3, proxy.activeRouteCount())

            val evictedConn = (streamUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(404, evictedConn.responseCode)
            evictedConn.disconnect()

            proxy.revokeUrl(r2)
            assertEquals(2, proxy.activeRouteCount())
            proxy.revokeUrl(r3)
            proxy.revokeUrl(r4)
            assertEquals(0, proxy.activeRouteCount())
        }
    }

    @Test
    fun iptvPlayerPool_prePlaybackSmbFallbackAndIsSmbIoError() {
        val fallbackHttp = "https://192-168-1-50.hash.plex.direct:32400/library/parts/1/file.mkv?X-Plex-Token=tok"
        val smbReq = ResolvedPlaybackRequest(
            url = "plexsmb://Media4K/Movies/Dune.mkv",
            userAgent = "DialbirdTest/1.0",
            headers = mapOf(
                "X-Plex-Token" to "tok",
                IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER to fallbackHttp,
            ),
            allowPrivateLan = true,
        )

        // When pre-playback probe is unreachable, switches cleanly to authenticated HTTP & strips fallback header.
        val fellBack = IptvPlayerPool.resolvePrePlaybackSmbFallback(
            request = smbReq,
            fallbackHttpUrl = null,
            probeResult = PlexSmbProbeResult.Unreachable("SMB auth denied", "AUTH_FAILED"),
        )
        assertTrue(fellBack.fellBackToHttp)
        assertEquals(fallbackHttp, fellBack.request.url)
        assertFalse(IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER in fellBack.request.headers)
        assertEquals("tok", fellBack.request.headers["X-Plex-Token"])

        // When pre-playback probe succeeds, keeps plexsmb:// primary URL.
        val stayedSmb = IptvPlayerPool.resolvePrePlaybackSmbFallback(
            request = smbReq,
            fallbackHttpUrl = fallbackHttp,
            probeResult = PlexSmbProbeResult.Reachable(fileLengthBytes = 10_000_000L, verifiedBytes = 1),
        )
        assertFalse(stayedSmb.fellBackToHttp)
        assertEquals("plexsmb://Media4K/Movies/Dune.mkv", stayedSmb.request.url)

        // Without a fallback URL, returns original request cleanly.
        val noFallback = IptvPlayerPool.resolvePrePlaybackSmbFallback(
            request = smbReq.copy(headers = emptyMap()),
            fallbackHttpUrl = null,
            probeResult = PlexSmbProbeResult.Unreachable("timeout", "TIMED_OUT"),
        )
        assertFalse(noFallback.fellBackToHttp)
        assertEquals("plexsmb://Media4K/Movies/Dune.mkv", noFallback.request.url)

        // SMB / I/O error classification covers IOException, PlaybackException IO codes, and SMBRuntimeException.
        assertTrue(IptvPlayerPool.isSmbIoError(IOException("SMB read error")))
        assertTrue(IptvPlayerPool.isSmbIoError(SMBRuntimeException("Transport disconnected")))
        assertTrue(
            IptvPlayerPool.isSmbIoError(
                object : PlaybackException(
                    "io",
                    null,
                    ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                    android.os.Bundle.EMPTY,
                    0L,
                ) {},
            ),
        )
        assertFalse(IptvPlayerPool.isSmbIoError(IllegalStateException("codec failed")))
        assertFalse(IptvPlayerPool.isSmbIoError(null))
    }
}
