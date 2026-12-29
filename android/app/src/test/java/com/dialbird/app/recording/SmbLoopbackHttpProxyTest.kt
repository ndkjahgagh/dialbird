package com.dialbird.app.recording

import com.dialbird.app.data.config.SmbDvrConfig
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
    ) : SmbReadSession {
        override val fileLength: Long get() = bytes.size.toLong()

        override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
            if (failNextRead.getAndSet(false)) {
                throw IOException("Simulated stale SMB transport reset")
            }
            maxSingleReadLen.accumulateAndGet(length) { prev, cur -> maxOf(prev, cur) }
            if (offset >= bytes.size.toLong()) return 0
            val avail = (bytes.size.toLong() - offset).toInt()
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
        val deadline = System.currentTimeMillis() + timeoutMs
        while (proxy.idlePooledSessionCount() < 1 && System.currentTimeMillis() < deadline) {
            Thread.sleep(5L)
        }
    }

    @Test
    fun smbReadAheadBuffer_respectsRefillFalseAndMaxFetchCapWithout1MiBAmplification() {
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
        assertEquals("refillToCapacity=false must NOT request 1 MiB", 64, maxRequested.get())
        assertEquals(64L, totalRequested.get())

        // Bounded maxFetchBytes caps refill even when refillToCapacity = true.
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
    fun smbLoopbackHttpProxy_smallRangeProbesAvoid1MiBAmplificationAndReusePooledSession() {
        val totalSize = 2 * 1024 * 1024 // 2 MiB
        val payload = ByteArray(totalSize) { idx -> ((idx * 29 + 11) and 0xFF).toByte() }
        val openCount = AtomicInteger(0)
        val totalBytesRead = AtomicLong(0L)
        val maxSingleRead = AtomicInteger(0)

        SmbLoopbackHttpProxy(
            readAheadBytes = SmbReadAheadBuffer.DEFAULT_READ_AHEAD_BYTES, // 1 MiB
            writeChunkBytes = SmbLoopbackHttpProxy.DEFAULT_WRITE_CHUNK_BYTES, // 256 KiB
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

            // Probe 1: 32-byte MKV EBML header probe
            val c1 = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=0-31")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, c1.responseCode)
            assertArrayEquals(payload.copyOfRange(0, 32), c1.inputStream.use { it.readBytes() })
            c1.disconnect()
            awaitIdleSession(proxy)

            // Probe 2: 4 KiB cue probe
            val c2 = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=65536-69631")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, c2.responseCode)
            assertArrayEquals(payload.copyOfRange(65536, 69632), c2.inputStream.use { it.readBytes() })
            c2.disconnect()
            awaitIdleSession(proxy)

            // Probe 3: 128-byte suffix probe
            val c3 = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=-128")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, c3.responseCode)
            assertArrayEquals(payload.copyOfRange(totalSize - 128, totalSize), c3.inputStream.use { it.readBytes() })
            c3.disconnect()

            val expectedTotalBytes = 32L + 4096L + 128L
            assertEquals("Small Range probes must not over-read SMB", expectedTotalBytes, totalBytesRead.get())
            assertTrue("Max SMB read must be <= 4096 bytes, got ${maxSingleRead.get()}", maxSingleRead.get() <= 4096)
            assertEquals("Sequential Range probes on same route must reuse pooled SMB session", 1, openCount.get())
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

            // Request 1 succeeds and pools session #1.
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

            // Simulate NAS dropping idle session #1.
            firstFailNext.set(true)

            // Request 2 transparently replaces broken session #1 with fresh session #2 and succeeds.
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
        }
    }

    @Test
    fun smbLoopbackHttpProxy_revokeUrlAndCloseTearDownActiveSocketsAndReleaseStreamPermits() {
        val readEntered = CountDownLatch(1)
        val sessionClosed = CountDownLatch(1)

        val blockingSessionFactory: (SmbDvrConfig, String) -> SmbReadSession = { _, _ ->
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
        }

        // 1. Verify revokeUrl() tears down active client sockets & in-flight SMB session so streamPermits never wedge.
        SmbLoopbackHttpProxy(
            readAheadBytes = 64 * 1024,
            writeChunkBytes = 16 * 1024,
            maxConcurrentStreams = 1,
            sessionOpener = blockingSessionFactory,
        ).use { proxy ->
            val urlStr = proxy.registerTarget(sampleCfg, "Movies/Blocked.mkv")!!
            val parsedUrl = URL(urlStr)
            val clientSock = Socket("127.0.0.1", parsedUrl.port)
            try {
                clientSock.soTimeout = 3_000
                val req = "GET ${parsedUrl.path} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
                clientSock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                clientSock.getOutputStream().flush()

                assertTrue("Worker should enter SMB read", readEntered.await(2, TimeUnit.SECONDS))
                assertEquals("Active stream should hold the single permit", 0, proxy.availableStreamPermits())
                assertTrue(proxy.activeSocketCount() >= 1)

                proxy.revokeUrl(urlStr)

                assertTrue("revokeUrl must close in-flight SMB session", sessionClosed.await(2, TimeUnit.SECONDS))
                val deadline = System.currentTimeMillis() + 2_000L
                while ((proxy.availableStreamPermits() < 1 || proxy.activeSocketCount() > 0) &&
                    System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(20L)
                }
                assertEquals("streamPermits must be released after revokeUrl", 1, proxy.availableStreamPermits())
                assertEquals("activeSockets must be cleared after revokeUrl", 0, proxy.activeSocketCount())
            } finally {
                runCatching { clientSock.close() }
            }
        }

        // 2. Verify close() tears down active client sockets & unblocks permits cleanly.
        val readEntered2 = CountDownLatch(1)
        val sessionClosed2 = CountDownLatch(1)
        val proxy2 = SmbLoopbackHttpProxy(
            readAheadBytes = 64 * 1024,
            writeChunkBytes = 16 * 1024,
            maxConcurrentStreams = 1,
            sessionOpener = { _, _ ->
                val releaseGate = CountDownLatch(1)
                object : SmbReadSession {
                    override val fileLength: Long get() = 1024L * 1024L
                    override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
                        readEntered2.countDown()
                        releaseGate.await(5, TimeUnit.SECONDS)
                        throw IOException("Proxy closed")
                    }

                    override fun close() {
                        releaseGate.countDown()
                        sessionClosed2.countDown()
                    }
                }
            },
        )
        val urlStr2 = proxy2.registerTarget(sampleCfg, "Movies/Blocked2.mkv")!!
        val parsedUrl2 = URL(urlStr2)
        val clientSock2 = Socket("127.0.0.1", parsedUrl2.port)
        val idleSock = Socket("127.0.0.1", parsedUrl2.port)
        try {
            clientSock2.soTimeout = 3_000
            idleSock.soTimeout = 3_000
            val req = "GET ${parsedUrl2.path} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
            clientSock2.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
            clientSock2.getOutputStream().flush()

            assertTrue(readEntered2.await(2, TimeUnit.SECONDS))
            assertEquals(0, proxy2.availableStreamPermits())
            val acceptDeadline = System.currentTimeMillis() + 1_000L
            while (proxy2.activeSocketCount() < 2 && System.currentTimeMillis() < acceptDeadline) {
                Thread.sleep(5L)
            }

            assertTrue("Proxy must have accepted the idle socket", proxy2.activeSocketCount() >= 2)
            proxy2.close()

            assertTrue(sessionClosed2.await(2, TimeUnit.SECONDS))
            // Idle socket that never sent a request must also see EOF/reset when proxy closes active sockets.
            try {
                assertEquals(-1, idleSock.getInputStream().read())
            } catch (reset: java.net.SocketException) {
                val msg = reset.message.orEmpty()
                assertTrue(
                    "Expected abrupt socket teardown on close, got: $msg",
                    msg.contains("reset", ignoreCase = true) ||
                        msg.contains("forcibly closed", ignoreCase = true) ||
                        msg.contains("abort", ignoreCase = true) ||
                        msg.contains("closed", ignoreCase = true) ||
                        msg.contains("broken pipe", ignoreCase = true),
                )
            }
            val deadline = System.currentTimeMillis() + 2_000L
            while ((proxy2.availableStreamPermits() < 1 || proxy2.activeSocketCount() > 0) &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(20L)
            }
            assertEquals(1, proxy2.availableStreamPermits())
            assertEquals(0, proxy2.activeSocketCount())
        } finally {
            runCatching { idleSock.close() }
            runCatching { clientSock2.close() }
            runCatching { proxy2.close() }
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
            // Acquire and return session #0 -> pooled.
            val l1 = pool.acquire("r1", sampleCfg, "Movies/A.mkv")
            assertFalse(l1.reused)
            assertEquals(1, pool.activeLeaseCount())
            l1.close()
            assertEquals(0, pool.activeLeaseCount())
            assertEquals(1, pool.idleSessionCount())
            assertFalse(closedFlags[0].get())

            // Within TTL -> reused cleanly.
            fakeClock.addAndGet(2_000L)
            val l2 = pool.acquire("r1", sampleCfg, "Movies/A.mkv")
            assertTrue(l2.reused)
            assertEquals(1, closedFlags.size)
            l2.close()

            // Past TTL -> expired and closed, fresh session #1 opened.
            fakeClock.addAndGet(6_000L)
            val l3 = pool.acquire("r1", sampleCfg, "Movies/A.mkv")
            assertFalse(l3.reused)
            assertTrue("Expired idle session must be closed", closedFlags[0].get())
            assertEquals(2, closedFlags.size)
            l3.close()
            assertEquals(1, pool.idleSessionCount())

            // Route eviction closes idle session #1 immediately.
            pool.evictRoute("r1")
            assertEquals(0, pool.idleSessionCount())
            assertTrue(closedFlags[1].get())
        } finally {
            pool.close()
        }
    }
}
