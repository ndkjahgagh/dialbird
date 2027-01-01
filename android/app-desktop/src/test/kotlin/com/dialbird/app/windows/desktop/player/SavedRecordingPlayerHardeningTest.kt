package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import com.dialbird.app.data.smb.SmbLoopbackHttpProxy
import com.dialbird.app.data.smb.SmbReadSession
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behavioral regression tests for [WindowsSavedRecordingPlayer] and [SmbLoopbackHttpProxy]:
 * - `VP1-DSK-14`: derived `allowPrivateLan`, non-blocking `handlePartEnded()`, concurrent
 *   `seekTo`/`appendMediaItems`/`setMediaItems` serialization, shared proxy/prefs injection.
 * - `VP1-DSK-08`: active client socket closure on [SmbLoopbackHttpProxy.close] and dynamic config resolution.
 */
class SavedRecordingPlayerHardeningTest {

    private class FakeSmbSecretStore(
        private var cfg: SmbDvrConfig = SmbDvrConfig(),
    ) : SmbDvrSecretStore {
        override fun getSmbDvrConfig(): SmbDvrConfig = cfg
        override fun setSmbDvrConfig(config: SmbDvrConfig) { cfg = config }
        override fun clearSmbDvrConfig() { cfg = SmbDvrConfig() }
    }

    // ---------------------------------------------------------------- VP1-DSK-14: allowPrivateLan derivation

    @Test
    fun allowPrivateLanIsDerivedFromOriginPolicyInsteadOfHardcodedTrue() {
        // Public remote HTTP recording must NEVER default to allowPrivateLan = true.
        assertFalse(
            WindowsSavedRecordingPlayer.resolveAllowPrivateLan(
                explicitAllowPrivateLan = null,
                resolvedUrl = "https://cdn.provider.example/recordings/show.ts",
                allowedHttpOriginBaseUrl = "https://cdn.provider.example",
            ),
        )
        assertFalse(
            WindowsSavedRecordingPlayer.resolveAllowPrivateLan(
                explicitAllowPrivateLan = null,
                resolvedUrl = "https://cdn.provider.example/recordings/show.ts",
                allowedHttpOriginBaseUrl = null,
            ),
        )
        // Private LAN companion recording matching allowedHttpOriginBaseUrl derives true.
        assertTrue(
            WindowsSavedRecordingPlayer.resolveAllowPrivateLan(
                explicitAllowPrivateLan = null,
                resolvedUrl = "https://192.168.1.25:8989/api/dvr/recordings/r1/stream",
                allowedHttpOriginBaseUrl = "https://192.168.1.25:8989",
            ),
        )
        // Origin mismatch denies private LAN even if allowedHttpOriginBaseUrl is private.
        assertFalse(
            WindowsSavedRecordingPlayer.resolveAllowPrivateLan(
                explicitAllowPrivateLan = null,
                resolvedUrl = "https://192.168.1.99:8989/evil.ts",
                allowedHttpOriginBaseUrl = "https://192.168.1.25:8989",
            ),
        )
        // Local SMB range proxy URL always permits loopback/LAN; explicit override always wins.
        assertTrue(
            WindowsSavedRecordingPlayer.resolveAllowPrivateLan(
                explicitAllowPrivateLan = null,
                resolvedUrl = "http://127.0.0.1:45000/tok/key/recording.ts",
                allowedHttpOriginBaseUrl = null,
                isLocalSmbProxyUrl = true,
            ),
        )
        assertFalse(
            WindowsSavedRecordingPlayer.resolveAllowPrivateLan(
                explicitAllowPrivateLan = false,
                resolvedUrl = "https://192.168.1.25:8989/api/dvr/recordings/r1/stream",
                allowedHttpOriginBaseUrl = "https://192.168.1.25:8989",
            ),
        )
        assertTrue(
            WindowsSavedRecordingPlayer.resolveAllowPrivateLan(
                explicitAllowPrivateLan = true,
                resolvedUrl = "https://cdn.provider.example/rec.ts",
                allowedHttpOriginBaseUrl = "https://cdn.provider.example",
            ),
        )
    }

    // ---------------------------------------------------------------- VP1-DSK-14: non-blocking handlePartEnded, concurrency & shared proxy

    @Test
    fun growingHttpSnapshotReopensAfterAuthenticatedHeadShowsNewMedia() =
        exerciseHttpEof(grows = true, rangeOnly = false)

    @Test
    fun rangeOnlyArchiveReopensUsingTotalLengthInsteadOfOneBytePayload() =
        exerciseHttpEof(grows = true, rangeOnly = true)

    @Test
    fun finalizedHttpSnapshotWithoutNewMediaLeavesBufferingAndEnds() =
        exerciseHttpEof(grows = false, rangeOnly = false)

    private fun exerciseHttpEof(grows: Boolean, rangeOnly: Boolean) {
        val dir = Files.createTempDirectory("dialbird-http-snapshot-").toFile()
        val upstream = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val measured = AtomicInteger()
        val recording = java.util.concurrent.atomic.AtomicBoolean(true)
        upstream.createContext("/recording.ts") { exchange ->
            exchange.use {
                if (it.requestHeaders.getFirst("X-Fixture") != "authorized") {
                    it.sendResponseHeaders(401, -1L)
                    return@use
                }
                val head = it.requestMethod == "HEAD"
                if (head && rangeOnly) {
                    it.sendResponseHeaders(405, -1L)
                    return@use
                }
                if (!head && it.requestHeaders.getFirst("Range") != "bytes=0-0") {
                    it.sendResponseHeaders(400, -1L)
                    return@use
                }
                val sample = measured.incrementAndGet()
                if (!grows && sample > 1) recording.set(false)
                val length = if (grows && sample > 1) 2_000_000L else 1_000_000L
                it.responseHeaders.set("Content-Type", "video/mp2t")
                if (head) {
                    it.responseHeaders.set("Content-Length", length.toString())
                    it.sendResponseHeaders(200, -1L)
                } else {
                    it.responseHeaders.set("Content-Range", "bytes 0-0/$length")
                    it.sendResponseHeaders(206, 1L)
                    it.responseBody.use { body -> body.write(0x47) }
                }
            }
        }
        upstream.start()
        val origin = "http://127.0.0.1:" + upstream.address.port
        val reopened = CountDownLatch(1)
        val player = WindowsSavedRecordingPlayer(
            paths = WindowsPlatformPaths.detect(dir).ensureDirectories(),
            smbSecretStore = FakeSmbSecretStore(),
            smbRelativePath = "",
            expectedTargetId = "",
            isGrowingProvider = recording::get,
            httpHeaders = mapOf("X-Fixture" to "authorized"),
            allowedHttpOriginBaseUrl = origin,
            sharedPrefs = InMemoryPreferencesStore(),
        )
        player.engine.nativeInitHookForTest = { throw UnsatisfiedLinkError("fixture requires no native renderer") }
        player.openPartObserverForTest = { index, url, allowPrivate ->
            if (index == 0 && url == "$origin/recording.ts" && allowPrivate) reopened.countDown()
        }
        try {
            player.setMediaItems(listOf("$origin/recording.ts"), startPartIndex = 0, startPositionMs = 0L)
            player.handlePartEnded()
            if (grows) {
                assertTrue("A larger fixed-length HTTP snapshot must reopen", reopened.await(8, TimeUnit.SECONDS))
            } else {
                val terminal = runBlocking { withTimeout(8_000L) { player.state.first { it.isEnded } } }
                assertFalse(terminal.isBuffering)
                assertFalse(terminal.playWhenReady)
                assertFalse(terminal.hasError)
                assertEquals(1L, reopened.count)
            }
            assertTrue("Expected baseline and updated byte counts", measured.get() >= 2)
        } finally {
            player.release()
            upstream.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun invalidSmbRouteEndsOpeningWithAnError() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-invalid-route").toFile()
        val player = WindowsSavedRecordingPlayer(
            paths = WindowsPlatformPaths.detect(dir).ensureDirectories(),
            smbSecretStore = FakeSmbSecretStore(),
            smbRelativePath = "../outside.ts",
            expectedTargetId = "",
            isGrowingProvider = { false },
            httpHeaders = emptyMap(),
            allowedHttpOriginBaseUrl = null,
            sharedPrefs = InMemoryPreferencesStore(),
        )
        try {
            player.setMediaItems(listOf("smb://"), startPartIndex = 0, startPositionMs = 0L)
            player.prepareAndPlay()
            val failed = withTimeout(5_000) { player.state.first { it.hasError } }
            assertFalse(failed.isBuffering || failed.isPlaying || failed.playWhenReady)
        } finally {
            player.release()
            dir.deleteRecursively()
        }
    }

    @Test
    fun handlePartEndedOffloadsBlockingSmbMeasurementAndSharedProxySurvivesPlayerRelease() {
        val tempDir = Files.createTempDirectory("dialbird-saved-hardening-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val sharedPrefs = InMemoryPreferencesStore()
        val sharedProxy = OriginBoundPlaybackProxy()
        val measureStarted = CountDownLatch(1)
        val allowMeasureReturn = CountDownLatch(1)
        val measureThreadName = java.util.concurrent.atomic.AtomicReference<String>()

        val player = WindowsSavedRecordingPlayer(
            paths = paths,
            smbSecretStore = FakeSmbSecretStore(),
            smbRelativePath = "Dialbird/show.ts",
            expectedTargetId = "",
            isGrowingProvider = { true },
            httpHeaders = emptyMap(),
            allowedHttpOriginBaseUrl = "https://cdn.provider.example",
            recordingId = "rec-1",
            sharedPrefs = sharedPrefs,
            sharedProxy = sharedProxy,
        )
        player.engine.nativeInitHookForTest = { throw UnsatisfiedLinkError("test: skip native mpv") }
        player.partByteMeasurerForTest = {
            measureThreadName.set(Thread.currentThread().name)
            measureStarted.countDown()
            allowMeasureReturn.await(3, TimeUnit.SECONDS)
            1024L
        }
        try {
            player.setMediaItems(listOf("smb://dialbird-nas/Dialbird/show.ts"), startPartIndex = 0, startPositionMs = 0L)

            // D01: Play intent tracks explicit pause/play independently of engine readiness.
            player.setPlayWhenReady(false)
            assertFalse("Pausing must clear playWhenReady intent", player.state.value.playWhenReady)
            assertFalse("Pausing must clear isPlaying", player.state.value.isPlaying)
            player.setPlayWhenReady(true)
            assertTrue("Resuming must restore playWhenReady intent", player.state.value.playWhenReady)

            val callerThread = Thread.currentThread().name
            val t0 = System.nanoTime()
            player.handlePartEnded()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("handlePartEnded() must not block caller thread on SMB/disk I/O (took ${elapsedMs}ms)", elapsedMs < 2_000L)
            assertTrue("Expected measurePartBytes to execute asynchronously on Dispatchers.IO", measureStarted.await(2, TimeUnit.SECONDS))
            assertTrue("Measurement must run off the caller thread", measureThreadName.get() != callerThread)
            allowMeasureReturn.countDown()

            // Concurrent appendMediaItems + seekTo + setMediaItems must stay synchronized with zero races.
            val pool = Executors.newFixedThreadPool(4)
            val errCount = AtomicInteger(0)
            val doneLatch = CountDownLatch(4)
            try {
                repeat(4) { worker ->
                    pool.execute {
                        try {
                            repeat(40) { i ->
                                player.appendMediaItems(listOf("https://cdn.provider.example/p_${worker}_$i.ts"))
                                player.seekTo(i % 3, i * 100L)
                            }
                        } catch (_: Throwable) {
                            errCount.incrementAndGet()
                        } finally {
                            doneLatch.countDown()
                        }
                    }
                }
                assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
                assertEquals("Concurrent seekTo/appendMediaItems must not throw", 0, errCount.get())
            } finally {
                pool.shutdownNow()
            }
        } finally {
            allowMeasureReturn.countDown()
            player.release()
            assertTrue(
                "WindowsSavedRecordingPlayer.release() must permanently shut down its private HDR controller",
                player.engine.displayHdrController.isClosedForTest,
            )
            assertFalse(
                "WindowsSavedRecordingPlayer must not leave a leaked HDR worker executor behind",
                player.engine.displayHdrController.hasAsyncExecutorForTest,
            )
            // Shared proxy MUST remain usable after an individual saved player releases!
            val stillOpenUrl = sharedProxy.registerSession(
                targetUrl = "https://203.0.113.10/check.ts",
                userAgent = "Test/1.0",
                headers = emptyMap(),
                allowPrivateLan = false,
            )
            assertTrue(stillOpenUrl.startsWith("http://127.0.0.1:"))
            sharedProxy.close()
            tempDir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- VP1-DSK-08: SmbLoopbackHttpProxy socket tracking & dynamic targets

    @Test
    fun smbLoopbackHttpProxyRejectsInvalidTokenAndClosesActiveClientsOnClose() {
        val store = FakeSmbSecretStore(
            SmbDvrConfig(enabled = true, host = "192.168.1.50", share = "dvr", username = "guest"),
        )
        val proxy = SmbLoopbackHttpProxy(
            openRetryBackoffsMs = longArrayOf(0L),
            sessionOpener = { _, _ ->
                object : SmbReadSession {
                    override val fileLength: Long = 1024L
                    override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int = 0
                    override fun close() = Unit
                }
            },
        )
        try {
            val url = proxy.registerDynamicTarget(
                relativePath = "rec/recording.ts",
                configProvider = { store.getSmbDvrConfig() },
                fileName = "recording.ts",
            )
            assertNotNull(url)
            val port = proxy.portOrZero()
            assertTrue("Expected bound port > 0", port > 0)

            // 1. Bad token must return 404.
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 3_000
                client.getOutputStream().write("GET /invalid/key/recording.ts HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
                val statusLine = client.getInputStream().bufferedReader().readLine().orEmpty()
                assertTrue("Expected HTTP 404 for invalid token, got '$statusLine'", statusLine.contains("404"))
            }

            // 2. Open a stalled client socket (never sending full headers) -> proxy.close() must close it immediately!
            val stalledClient = Socket("127.0.0.1", port)
            try {
                stalledClient.soTimeout = 3_000
                stalledClient.getOutputStream().write("GET /partial".toByteArray())
                stalledClient.getOutputStream().flush()
                val deadline = System.currentTimeMillis() + 2_000L
                while (proxy.activeSocketCount() == 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10L)
                }
                assertTrue("Expected active client socket to be tracked", proxy.activeSocketCount() >= 1)

                proxy.close()
                val readResult = try { stalledClient.getInputStream().read() } catch (_: java.net.SocketException) { -1 }
                assertEquals("Closing proxy must forcibly close tracked client sockets", -1, readResult)
                assertEquals(0, proxy.activeSocketCount())
            } finally {
                runCatching { stalledClient.close() }
            }
        } finally {
            proxy.close()
        }
    }
}
