package com.dialbird.app

import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.smb.SmbLoopbackHttpProxy
import com.dialbird.app.data.smb.SmbReadAheadBuffer
import com.dialbird.app.data.smb.SmbReadSession
import com.dialbird.app.data.smb.SmbSessionPool
import com.dialbird.app.recording.SmbRecordingStorage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SmbLoopbackHttpProxyTest {

    private val sampleCfg = SmbDvrConfig(
        enabled = true,
        host = "192.168.1.50",
        share = "Media4K",
        username = "nasuser",
        password = "secret",
        domain = "WORKGROUP",
    )

    private class CountingSmbReadSession(
        private val bytes: ByteArray,
        private val totalBytesRead: AtomicLong = AtomicLong(0L),
        private val maxSingleReadLen: AtomicInteger = AtomicInteger(0),
        private val closedFlag: AtomicBoolean = AtomicBoolean(false),
        private val failNextRead: AtomicBoolean = AtomicBoolean(false),
        private val truncateAfterBytes: Int = Int.MAX_VALUE,
    ) : SmbReadSession {
        override val fileLength: Long get() = bytes.size.toLong()

        override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
            if (failNextRead.getAndSet(false)) {
                throw IOException("Simulated stale SMB transport reset")
            }
            maxSingleReadLen.accumulateAndGet(length) { prev, cur -> maxOf(prev, cur) }
            if (offset >= bytes.size.toLong() || offset >= truncateAfterBytes.toLong()) return 0
            val avail = (minOf(bytes.size, truncateAfterBytes).toLong() - offset).toInt()
            val n = minOf(length, avail)
            System.arraycopy(bytes, offset.toInt(), dst, dstOffset, n)
            totalBytesRead.addAndGet(n.toLong())
            return n
        }

        override fun close() {
            closedFlag.set(true)
        }
    }

    private fun awaitIdleSession(proxy: SmbLoopbackHttpProxy, timeoutMs: Long = 1_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (proxy.idlePooledSessionCount() < 1 && System.nanoTime() < deadline) {
            Thread.sleep(5L)
        }
    }

    @Test
    fun smbReadAheadBuffer_respectsRefillFalseAndMaxFetchCap() {
        val total = 2 * 1024 * 1024
        val payload = ByteArray(total) { idx -> ((idx * 13 + 5) and 0xFF).toByte() }
        val maxRequested = AtomicInteger(0)
        val totalRequested = AtomicLong(0L)

        val buf = SmbReadAheadBuffer(SmbReadAheadBuffer.DEFAULT_READ_AHEAD_BYTES)
        val out = ByteArray(64)
        val n = buf.read(
            fileOffset = 1024L,
            dst = out,
            dstOffset = 0,
            length = 64,
            refillToCapacity = false,
        ) { off, target, dstOff, maxLen ->
            maxRequested.accumulateAndGet(maxLen) { a, b -> maxOf(a, b) }
            totalRequested.addAndGet(maxLen.toLong())
            System.arraycopy(payload, off.toInt(), target, dstOff, maxLen)
            maxLen
        }
        assertEquals(64, n)
        assertArrayEquals(payload.copyOfRange(1024, 1088), out)
        assertEquals(64, maxRequested.get())
        assertEquals(64L, totalRequested.get())

        val tailOut = ByteArray(1024)
        val maxBounded = AtomicInteger(0)
        val n2 = buf.read(
            fileOffset = 50_000L,
            dst = tailOut,
            dstOffset = 0,
            length = 1024,
            refillToCapacity = true,
            maxFetchBytes = 4096,
        ) { off, target, dstOff, maxLen ->
            maxBounded.accumulateAndGet(maxLen) { a, b -> maxOf(a, b) }
            System.arraycopy(payload, off.toInt(), target, dstOff, maxLen)
            maxLen
        }
        assertEquals(1024, n2)
        assertEquals(4096, maxBounded.get())
        assertEquals(4096, buf.bufferValidLength)
    }

    @Test
    fun smbLoopbackHttpProxy_servesRangeHead416404405AndReusesPooledSession() {
        val totalSize = 512 * 1024
        val payload = ByteArray(totalSize) { idx -> ((idx * 29 + 11) and 0xFF).toByte() }
        val openCount = AtomicInteger(0)
        val totalBytesRead = AtomicLong(0L)
        val maxSingleRead = AtomicInteger(0)

        SmbLoopbackHttpProxy(
            readAheadBytes = SmbReadAheadBuffer.DEFAULT_READ_AHEAD_BYTES,
            writeChunkBytes = SmbLoopbackHttpProxy.DEFAULT_WRITE_CHUNK_BYTES,
            maxConcurrentStreams = 2,
            maxRegisteredRoutes = 4,
            sessionOpener = { _, _ ->
                openCount.incrementAndGet()
                CountingSmbReadSession(payload, totalBytesRead, maxSingleRead)
            },
        ).use { proxy ->
            val urlStr = proxy.registerTarget(sampleCfg, "Movies/4K/Remux.mkv")
            assertNotNull(urlStr)
            val url = URL(urlStr)

            // HEAD -> 200 + Accept-Ranges + exact Content-Length
            val headConn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(200, headConn.responseCode)
            assertEquals("bytes", headConn.getHeaderField("Accept-Ranges"))
            assertEquals(totalSize.toString(), headConn.getHeaderField("Content-Length"))
            assertEquals("video/x-matroska", headConn.getHeaderField("Content-Type"))
            headConn.disconnect()
            awaitIdleSession(proxy)

            // Small probe: 32 bytes (no 1 MiB read amplification)
            val c1 = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=0-31")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, c1.responseCode)
            assertEquals("bytes 0-31/$totalSize", c1.getHeaderField("Content-Range"))
            assertArrayEquals(payload.copyOfRange(0, 32), c1.inputStream.use { it.readBytes() })
            c1.disconnect()
            awaitIdleSession(proxy)

            // Suffix probe: 128 bytes
            val c2 = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=-128")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, c2.responseCode)
            assertArrayEquals(payload.copyOfRange(totalSize - 128, totalSize), c2.inputStream.use { it.readBytes() })
            c2.disconnect()
            awaitIdleSession(proxy)

            // Out-of-bounds range -> 416
            val oob = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=${totalSize + 10}-")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(416, oob.responseCode)
            oob.disconnect()

            // Disallowed method -> 405
            val postConn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(405, postConn.responseCode)
            postConn.disconnect()

            assertEquals(32L + 128L, totalBytesRead.get())
            assertTrue("Expected bounded probe reads <= 128, got ${maxSingleRead.get()}", maxSingleRead.get() <= 128)
            assertEquals("Sequential probes on same route must reuse pooled session", 1, openCount.get())
            assertFalse(proxy.consumeAnyReadFailure())

            // Unknown token -> 404
            val badToken = URL("http://127.0.0.1:${proxy.portOrZero()}/deadbeef/route/stream.mkv")
            val badConn = (badToken.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(404, badConn.responseCode)
            badConn.disconnect()
        }
    }

    @Test
    fun smbLoopbackHttpProxy_recoversTransparentlyWhenPooledSessionBreaksBeforeHeaders() {
        val payload = ByteArray(16 * 1024) { idx -> (idx and 0xFF).toByte() }
        val openCount = AtomicInteger(0)
        val firstFailNext = AtomicBoolean(false)
        val firstClosed = AtomicBoolean(false)

        SmbLoopbackHttpProxy(
            readAheadBytes = 64 * 1024,
            writeChunkBytes = 8 * 1024,
            sessionOpener = { _, _ ->
                if (openCount.incrementAndGet() == 1) {
                    CountingSmbReadSession(payload, closedFlag = firstClosed, failNextRead = firstFailNext)
                } else {
                    CountingSmbReadSession(payload)
                }
            },
        ).use { proxy ->
            val url = URL(proxy.registerTarget(sampleCfg, "Movies/Test.mkv")!!)

            val c1 = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=0-1023")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, c1.responseCode)
            assertArrayEquals(payload.copyOfRange(0, 1024), c1.inputStream.use { it.readBytes() })
            c1.disconnect()
            awaitIdleSession(proxy)
            assertEquals(1, openCount.get())

            firstFailNext.set(true)

            val c2 = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=1024-2047")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, c2.responseCode)
            assertArrayEquals(payload.copyOfRange(1024, 2048), c2.inputStream.use { it.readBytes() })
            c2.disconnect()

            assertTrue("Broken pooled session must be closed", firstClosed.get())
            assertEquals(2, openCount.get())
            assertFalse("Transparent recovery must not flag failure", proxy.consumeAnyReadFailure())
        }
    }

    @Test
    fun smbLoopbackHttpProxy_refreshesGrowingFileLengthOnReusedSessionAndRecoversOnRefreshFailure() {
        val fullPayload = ByteArray(12 * 1024) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
        val liveFileSize = AtomicInteger(4096)
        val openCount = AtomicInteger(0)
        val refreshCount = AtomicInteger(0)
        val failNextRefresh = AtomicBoolean(false)
        val firstClosed = AtomicBoolean(false)

        SmbLoopbackHttpProxy(
            readAheadBytes = 64 * 1024,
            writeChunkBytes = 4096,
            sessionOpener = { _, _ ->
                val openIdx = openCount.incrementAndGet()
                // Mimic ReadHandle.fileLength: immutable snapshot captured once at open time.
                val initialSnapshotLength = liveFileSize.get().toLong()
                object : SmbReadSession {
                    override val fileLength: Long get() = initialSnapshotLength

                    override fun refreshFileLength(): Long {
                        refreshCount.incrementAndGet()
                        if (failNextRefresh.getAndSet(false)) {
                            throw IOException("Simulated dead idle SMB socket on refreshFileLength")
                        }
                        return liveFileSize.get().toLong()
                    }

                    override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
                        val curLen = liveFileSize.get().toLong()
                        if (offset >= curLen) return 0
                        val n = minOf(length.toLong(), curLen - offset).toInt()
                        System.arraycopy(fullPayload, offset.toInt(), dst, dstOffset, n)
                        return n
                    }

                    override fun close() {
                        if (openIdx == 1) firstClosed.set(true)
                    }
                }
            },
        ).use { proxy ->
            val url = URL(proxy.registerTarget(sampleCfg, "Recordings/ActiveShow.ts")!!)

            // 1) Initial read while file is 4096 bytes -> populates idle session pool.
            val c1 = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=0-4095")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, c1.responseCode)
            assertEquals("bytes 0-4095/4096", c1.getHeaderField("Content-Range"))
            assertArrayEquals(fullPayload.copyOfRange(0, 4096), c1.inputStream.use { it.readBytes() })
            c1.disconnect()
            awaitIdleSession(proxy)
            assertEquals(1, openCount.get())
            assertEquals(0, refreshCount.get())

            // 2) Active recording grows to 8192 bytes while session is idle in pool.
            liveFileSize.set(8192)

            // HEAD on reused session must refresh and advertise the grown length (8192, not stale 4096).
            val headConn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(200, headConn.responseCode)
            assertEquals("8192", headConn.getHeaderField("Content-Length"))
            headConn.disconnect()
            awaitIdleSession(proxy)
            assertEquals(1, openCount.get())
            assertEquals(1, refreshCount.get())

            // Chase-play Range past initial snapshot (4096..8191) must succeed with 206 instead of stale 416.
            val c2 = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=4096-8191")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, c2.responseCode)
            assertEquals("bytes 4096-8191/8192", c2.getHeaderField("Content-Range"))
            assertArrayEquals(fullPayload.copyOfRange(4096, 8192), c2.inputStream.use { it.readBytes() })
            c2.disconnect()
            awaitIdleSession(proxy)
            assertEquals(1, openCount.get())
            assertEquals(2, refreshCount.get())

            // 3) If refreshFileLength() throws on a dead idle socket, proxy marks stale lease broken,
            // closes it, acquires a fresh session, and serves the grown range transparently.
            liveFileSize.set(12 * 1024)
            failNextRefresh.set(true)
            val c3 = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=8192-12287")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, c3.responseCode)
            assertEquals("bytes 8192-12287/12288", c3.getHeaderField("Content-Range"))
            assertArrayEquals(fullPayload.copyOfRange(8192, 12288), c3.inputStream.use { it.readBytes() })
            c3.disconnect()

            assertTrue("Stale session that failed refreshFileLength must be marked broken and closed", firstClosed.get())
            assertEquals(2, openCount.get())
            assertEquals(3, refreshCount.get())
            assertFalse("Transparent recovery on refreshFileLength failure must not flag failure", proxy.consumeAnyReadFailure())
        }
    }

    @Test
    fun smbLoopbackHttpProxy_dynamicTargetValidatesTargetIdRetriesOpenAndFlagsPrematureEof() {
        val payload = ByteArray(8192) { (it * 3 and 0xFF).toByte() }
        val activeCfg = AtomicReference(sampleCfg)
        val openAttempts = AtomicInteger(0)
        val truncateAfter = AtomicInteger(Int.MAX_VALUE)
        val expectedId = SmbRecordingStorage.computeTargetId(sampleCfg)!!

        SmbLoopbackHttpProxy(
            readAheadBytes = 4096,
            writeChunkBytes = 2048,
            openRetryBackoffsMs = longArrayOf(0L, 10L),
            sessionOpener = { _, _ ->
                if (openAttempts.incrementAndGet() == 1) {
                    throw IOException("Transient NAS reset on first attempt")
                }
                CountingSmbReadSession(payload, truncateAfterBytes = truncateAfter.get())
            },
        ).use { proxy ->
            val urlStr = proxy.registerDynamicTarget(
                relativePath = "Recordings/Show.ts",
                configProvider = { activeCfg.get() },
                fileName = "recording.ts",
                expectedTargetId = expectedId,
            )!!
            assertTrue(urlStr.endsWith("/recording.ts"))
            val url = URL(urlStr)

            // 1. Transient first open failure succeeds on retry without flagging failure.
            val c1 = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=0-1023")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, c1.responseCode)
            assertEquals("video/mp2t", c1.getHeaderField("Content-Type"))
            assertArrayEquals(payload.copyOfRange(0, 1024), c1.inputStream.use { it.readBytes() })
            c1.disconnect()
            assertEquals(2, openAttempts.get())
            assertFalse(proxy.consumeAnyReadFailure())

            // 2. Mismatched targetId -> 503 Service Unavailable
            activeCfg.set(sampleCfg.copy(share = "DifferentShare"))
            val mismatch = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(503, mismatch.responseCode)
            mismatch.disconnect()

            // 3. Premature EOF during streaming sets M45 failure flag
            activeCfg.set(sampleCfg)
            truncateAfter.set(2048)
            val urlTrunc = URL(
                proxy.registerDynamicTarget(
                    relativePath = "Recordings/Truncated.ts",
                    configProvider = { activeCfg.get() },
                    fileName = "recording.ts",
                    expectedTargetId = expectedId,
                )!!,
            )
            val truncConn = (urlTrunc.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(200, truncConn.responseCode)
            val readBytes = runCatching { truncConn.inputStream.use { it.readBytes() } }.getOrDefault(ByteArray(0))
            truncConn.disconnect()
            assertTrue("Premature EOF should deliver fewer than full payload bytes", readBytes.size < payload.size)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L)
            var flagged = proxy.consumeAnyReadFailure()
            while (!flagged && System.nanoTime() < deadline) {
                Thread.sleep(5L)
                flagged = proxy.consumeAnyReadFailure()
            }
            assertTrue("Premature EOF must set consumeAnyReadFailure()", flagged)
            assertFalse("consumeAnyReadFailure() must clear after reading", proxy.consumeAnyReadFailure())
        }
    }

    @Test
    fun smbLoopbackHttpProxy_revokeUrlAndCloseTearDownActiveSocketsAndReleasePermits() {
        val readEntered = CountDownLatch(1)
        val sessionClosed = CountDownLatch(1)

        SmbLoopbackHttpProxy(
            readAheadBytes = 64 * 1024,
            writeChunkBytes = 16 * 1024,
            maxConcurrentStreams = 1,
            sessionOpener = { _, _ ->
                val releaseGate = CountDownLatch(1)
                object : SmbReadSession {
                    override val fileLength: Long get() = 1024L * 1024L
                    override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
                        readEntered.countDown()
                        releaseGate.await(5, TimeUnit.SECONDS)
                        throw IOException("Session closed")
                    }

                    override fun close() {
                        releaseGate.countDown()
                        sessionClosed.countDown()
                    }
                }
            },
        ).use { proxy ->
            val urlStr = proxy.registerTarget(sampleCfg, "Movies/Blocked.mkv")!!
            val parsedUrl = URL(urlStr)
            val clientSock = Socket("127.0.0.1", parsedUrl.port)
            try {
                clientSock.soTimeout = 3_000
                val req = "GET ${parsedUrl.path} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
                clientSock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                clientSock.getOutputStream().flush()

                assertTrue(readEntered.await(2, TimeUnit.SECONDS))
                assertEquals(0, proxy.availableStreamPermits())
                assertTrue(proxy.activeSocketCount() >= 1)

                proxy.revokeUrl(urlStr)

                assertTrue(sessionClosed.await(2, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L)
                while ((proxy.availableStreamPermits() < 1 || proxy.activeSocketCount() > 0) &&
                    System.nanoTime() < deadline
                ) {
                    Thread.sleep(10L)
                }
                assertEquals(1, proxy.availableStreamPermits())
                assertEquals(0, proxy.activeSocketCount())
            } finally {
                runCatching { clientSock.close() }
            }
        }
    }

    @Test
    fun smbSessionPool_reusesBeforeTtlEvictsAfterTtlAndClosesOnEvictRoute() {
        val fakeClock = AtomicLong(1_000L)
        val closedFlags = ArrayList<AtomicBoolean>()
        val payload = ByteArray(1024) { it.toByte() }
        val pool = SmbSessionPool(
            sessionOpener = { _, _ ->
                val flag = AtomicBoolean(false)
                closedFlags.add(flag)
                CountingSmbReadSession(payload, closedFlag = flag)
            },
            idleTtlMs = 5_000L,
            maxIdlePerRoute = 2,
            maxTotalIdle = 4,
            clockMs = { fakeClock.get() },
            enableBackgroundReaper = false,
        )
        try {
            val l1 = pool.acquire("r1", sampleCfg, "Movies/A.mkv")
            assertFalse(l1.reused)
            assertEquals(1, pool.activeLeaseCount())
            l1.close()
            assertEquals(0, pool.activeLeaseCount())
            assertEquals(1, pool.idleSessionCount())
            assertFalse(closedFlags[0].get())

            fakeClock.addAndGet(2_000L)
            val l2 = pool.acquire("r1", sampleCfg, "Movies/A.mkv")
            assertTrue(l2.reused)
            assertEquals(1, closedFlags.size)
            l2.close()

            fakeClock.addAndGet(6_000L)
            val l3 = pool.acquire("r1", sampleCfg, "Movies/A.mkv")
            assertFalse(l3.reused)
            assertTrue(closedFlags[0].get())
            assertEquals(2, closedFlags.size)
            l3.close()
            assertEquals(1, pool.idleSessionCount())

            pool.evictRoute("r1")
            assertEquals(0, pool.idleSessionCount())
            assertTrue(closedFlags[1].get())
        } finally {
            pool.close()
        }
    }

    @Test
    fun smbLoopbackHttpProxy_closeAndRevokeDoNotThrowWhenLastSocketRemovedBetweenSizeAndIteration() {
        val payload = ByteArray(1024) { it.toByte() }
        SmbLoopbackHttpProxy(
            sessionOpener = { _, _ -> CountingSmbReadSession(payload) },
        ).use { proxy ->
            val url = proxy.registerTarget(sampleCfg, "Recordings/Race.ts")!!
            val routeKey = URL(url).path.trim('/').split('/').take(2).joinToString("/")

            // 1) Force Kotlin's Collection.toList() size==1 race on socketsByRoute during revokeUrl().
            Socket().use { routeSock ->
                val adversarialRouteSet = object : ConcurrentHashMap<Socket, Boolean>() {
                    override val size: Int
                        get() = super.size.also {
                            if (remove(routeSock) != null) routeSock.close()
                        }
                }.keySet(true)
                adversarialRouteSet.add(routeSock)

                @Suppress("UNCHECKED_CAST")
                val socketsByRoute = SmbLoopbackHttpProxy::class.java
                    .getDeclaredField("socketsByRoute")
                    .apply { isAccessible = true }
                    .get(proxy) as ConcurrentHashMap<String, MutableSet<Socket>>
                socketsByRoute[routeKey] = adversarialRouteSet

                proxy.revokeUrl(url)
                assertTrue("Revoked route socket must be closed", routeSock.isClosed)
                assertTrue("Adversarial route socket set must be drained", adversarialRouteSet.isEmpty())
            }

            // 2) Force Kotlin's Collection.toList() size==1 race on activeSockets during close().
            Socket().use { activeSock ->
                val adversarialActiveSet = object : ConcurrentHashMap<Socket, Boolean>() {
                    override val size: Int
                        get() = super.size.also {
                            if (remove(activeSock) != null) activeSock.close()
                        }
                }.keySet(true)
                adversarialActiveSet.add(activeSock)

                SmbLoopbackHttpProxy::class.java
                    .getDeclaredField("activeSockets")
                    .apply { isAccessible = true }
                    .set(proxy, adversarialActiveSet)

                proxy.close()
                assertTrue("Active socket must be closed on proxy.close()", activeSock.isClosed)
                assertTrue("Adversarial active socket set must be drained", adversarialActiveSet.isEmpty())
            }
        }
    }
}
