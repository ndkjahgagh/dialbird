package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.sun.jna.Platform
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WindowsSavedRecordingPlayerTest {

    @Test
    fun savedRecordingPlayerOpensLocalTsEmitsFramesAndSeeks() = runBlocking {
        assumeTrue("Saved recording player test requires Windows + libmpv-2.dll", Platform.isWindows() && LibMpvNative.isAvailable())

        val tempDir = Files.createTempDirectory("dialbird-saved-player-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val creds = DesktopCredentialStore(paths.secretsFile)
        val mediaFile = System.getProperty("dialbird.testMedia.dir")?.let(::File)
            ?.resolve("test_1080p60_ch1.ts")
            ?.takeIf { it.isFile }
            ?: File("windows/.tools/test-media/test_1080p60_ch1.ts").takeIf { it.isFile }
            ?: File("../windows/.tools/test-media/test_1080p60_ch1.ts").takeIf { it.isFile }
            ?: File(requireNotNull(System.getProperty("dialbird.testMedia.ts")))
        check(mediaFile.isFile) { "Missing saved recording fixture: $mediaFile" }
        val stagedMediaFile = File(paths.recordingsDir, mediaFile.name).also {
            mediaFile.copyTo(it, overwrite = true)
        }

        val player = WindowsSavedRecordingPlayer(
            paths = paths,
            smbSecretStore = creds,
            smbRelativePath = "",
            expectedTargetId = "",
            isGrowingProvider = { false },
            httpHeaders = emptyMap(),
            allowedHttpOriginBaseUrl = null,
        )
        try {
            player.updateViewportSize(960, 540)
            player.setMediaItems(listOf(stagedMediaFile.toURI().toString()), startPartIndex = 0, startPositionMs = 0L)
            player.prepareAndPlay()

            val frame = withTimeout(15_000L) {
                player.frameFlow.first { it != null && it.width > 0 && it.height > 0 }
            }
            assertNotNull(frame)
            assertTrue(frame!!.width > 0 && frame.height > 0)

            val playingState = withTimeout(10_000L) {
                player.state.first { it.isPlaying && !it.hasError }
            }
            assertTrue(playingState.isPlaying)

            player.setPlaybackSpeed(1.5f)
            player.seekTo(0, 1_000L)
            val slot = player.engine.acquireSlot(0)
            withTimeout(5_000L) {
                while ((slot.currentPositionMs() ?: 0L) < 1_000L) kotlinx.coroutines.delay(25)
            }
            player.pause()
            assertTrue(!player.state.value.playWhenReady)
        } finally {
            player.release()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun smbProxyWorkerPoolServesConcurrentConnectionsWithoutQueueFilling() {
        // C12: a stalled full-file stream must not block the seek connection libavformat opens next.
        val pool = WindowsSavedRecordingPlayer.newSmbProxyWorkerPool()
        val workers = WindowsSavedRecordingPlayer.SMB_PROXY_MAX_WORKERS
        val started = CountDownLatch(workers)
        val release = CountDownLatch(1)
        try {
            assertEquals(workers, pool.corePoolSize)
            assertEquals(workers, pool.maximumPoolSize)
            assertTrue(pool.allowsCoreThreadTimeOut())
            val tasks = List(workers) {
                pool.submit {
                    started.countDown()
                    check(release.await(30, TimeUnit.SECONDS)) { "Proxy worker timed out before release" }
                }
            }
            assertTrue("all proxy workers run concurrently", started.await(10, TimeUnit.SECONDS))
            release.countDown()
            tasks.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            // Let released workers leave the latch before interrupting any stalled tasks.
            release.countDown()
            pool.shutdown()
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow()
                assertTrue("proxy workers terminate after shutdown", pool.awaitTermination(5, TimeUnit.SECONDS))
            }
        }
    }
}
