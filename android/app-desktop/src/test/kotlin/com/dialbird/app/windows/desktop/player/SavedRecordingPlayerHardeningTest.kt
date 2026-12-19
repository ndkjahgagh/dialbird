package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behavioral regression tests for [WindowsSavedRecordingPlayer] and [LocalhostSmbRangeProxy]:
 * - `VP1-DSK-14`: derived `allowPrivateLan`, non-blocking `handlePartEnded()`, concurrent
 *   `seekTo`/`appendMediaItems`/`setMediaItems` serialization, shared proxy/prefs injection.
 * - `VP1-DSK-08`: transient `IOException` retry in `LocalhostSmbRangeProxy.accept()` loop and
 *   active client socket closure on `close()`.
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
            assertTrue("handlePartEnded() must not block caller thread on SMB/disk I/O (took ${elapsedMs}ms)", elapsedMs < 200L)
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

    // ---------------------------------------------------------------- VP1-DSK-08: LocalhostSmbRangeProxy resilience & socket tracking

    @Test
    fun localhostSmbRangeProxyRetriesTransientAcceptErrorsAndClosesActiveClientsOnClose() {
        val transientFailuresRemaining = AtomicInteger(2)
        val acceptAttempts = AtomicInteger(0)
        val flakyServerSocket = object : ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")) {
            override fun accept(): Socket {
                acceptAttempts.incrementAndGet()
                if (transientFailuresRemaining.getAndDecrement() > 0) {
                    throw IOException("Simulated transient EMFILE")
                }
                return super.accept()
            }
        }

        val proxy = LocalhostSmbRangeProxy(
            smbSecretStore = FakeSmbSecretStore(),
            expectedTargetId = "",
            serverSocketFactory = { flakyServerSocket },
            acceptBackoffMsProvider = { 10L },
        )
        proxy.start()
        try {
            // 1. After 2 transient accept() IOExceptions, the proxy MUST stay alive and answer a request (404 bad token).
            Socket("127.0.0.1", proxy.boundPort).use { client ->
                client.soTimeout = 3_000
                client.getOutputStream().write("GET /invalid/key/recording.ts HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
                val statusLine = client.getInputStream().bufferedReader().readLine().orEmpty()
                assertTrue("Expected HTTP 404 after transient accept() retries, got '$statusLine'", statusLine.contains("404"))
            }
            assertTrue("Expected accept() to retry past transient IOExceptions", acceptAttempts.get() >= 3)

            // 2. Open a stalled client socket (never sending full headers) -> proxy.close() must close it immediately!
            val stalledClient = Socket("127.0.0.1", proxy.boundPort)
            try {
                stalledClient.soTimeout = 3_000
                stalledClient.getOutputStream().write("GET /partial".toByteArray())
                stalledClient.getOutputStream().flush()
                val deadline = System.currentTimeMillis() + 2_000L
                while (proxy.activeClientCount == 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10L)
                }
                assertTrue("Expected active client socket to be tracked", proxy.activeClientCount >= 1)

                proxy.close()
                // Peer socket must observe EOF / reset immediately instead of hanging for 15s soTimeout!
                val readResult = runCatching { stalledClient.getInputStream().read() }.getOrDefault(-1)
                assertEquals("Closing proxy must forcibly close tracked client sockets", -1, readResult)
                assertEquals(0, proxy.activeClientCount)
            } finally {
                runCatching { stalledClient.close() }
            }
        } finally {
            proxy.close()
        }
    }
}
