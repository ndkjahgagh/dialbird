package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.sun.jna.Platform
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files

class LibMpvPlaybackEngineIntegrationTest {

    @Test
    fun retainedSurfaceObservesReacquiredSlotAfterSingleAndGlobalRelease() {
        val tempDir = Files.createTempDirectory("dialbird-slot-observer-").toFile()
        val engine = LibMpvPlaybackEngine(
            paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories(),
            audioEndpointMonitor = null,
        )
        try {
            val frames = engine.frameFlow(0)
            val hdr = engine.hdrWhiteLevelMetadataFlow(0)
            engine.acquireSlot(0)
            for (release in listOf({ engine.releaseSlot(0) }, { engine.releaseAll() })) {
                release()
                assertNull(frames.value)
                assertEquals(Bt2408WhiteLevelMetadata.SDR_DEFAULT, hdr.value)
                engine.acquireSlot(0)
                assertSame(frames, engine.frameFlow(0))
                assertSame(hdr, engine.hdrWhiteLevelMetadataFlow(0))
            }
        } finally {
            engine.shutdown()
            tempDir.deleteRecursively()
        }
    }

    private fun resolveTestMediaFiles(): List<File> {
        val mediaDir = System.getProperty("dialbird.testMedia.dir")?.let(::File)
            ?: File("windows/.tools/test-media").takeIf { it.isDirectory }
            ?: File("../windows/.tools/test-media").takeIf { it.isDirectory }
        if (mediaDir != null && mediaDir.isDirectory) {
            val found = (1..4).mapNotNull { idx ->
                File(mediaDir, "test_1080p60_ch$idx.ts").takeIf { it.isFile && it.length() > 1024L }
            }
            if (found.size == 4) return found
        }
        val demo = File(requireNotNull(System.getProperty("dialbird.testMedia.demo")))
        check(demo.isFile && demo.length() > 10_000L) { "Missing bundled playback fixture: $demo" }
        return List(4) { demo }
    }

    @Test
    fun pauseOrPlayIssuedWhileAnOpenIsResolvingDecidesHowTheStreamStarts() = runBlocking {
        assumeTrue("libmpv Windows test requires Windows + libmpv-2.dll", Platform.isWindows() && LibMpvNative.isAvailable())

        val tempDir = Files.createTempDirectory("dialbird-mpv-intent-").toFile()
        // Connections sit in the backlog unanswered, so each stream stays in its opening state.
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val engine = LibMpvPlaybackEngine(
            paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories(),
            audioEndpointMonitor = null,
        )
        try {
            val slot = engine.acquireSlot(0)
            // The first open creates the native handle; the later ones reuse it in both directions.
            for ((index, wantsPlayback) in listOf(false, true, false).withIndex()) {
                val stream = ResolvedPlaybackRequest(
                    url = "http://127.0.0.1:${server.localPort}/live/$index.ts",
                    userAgent = "DialbirdTest/1.0",
                    allowPrivateLan = true,
                )
                slot.open(
                    request = stream.copy(
                        resolvePortalLinkSuspend = {
                            slot.setPlayWhenReady(wantsPlayback)
                            // Let the queued native command drain before the open takes the command lock.
                            delay(300L)
                            stream
                        },
                    ),
                    config = SlotPlaybackConfig(channelId = "intent-$index", isLive = true, playWhenReady = !wantsPlayback),
                )
                delay(500L)
                val state = engine.slots.value[0]
                assertEquals("intent-$index", state?.channelId)
                assertEquals("Open $index lost the latest command", wantsPlayback, state?.playWhenReady)
            }
        } finally {
            engine.shutdown()
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun singleAndQuadMultiViewRenderRealVideoFramesAndDiagnosticsWithLgplLibMpv() = runBlocking {
        assumeTrue("libmpv Windows test requires Windows + libmpv-2.dll", Platform.isWindows() && LibMpvNative.isAvailable())

        val tempDir = Files.createTempDirectory("dialbird-mpv-integ-").toFile()
        var engineRef: LibMpvPlaybackEngine? = null
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val clips = resolveTestMediaFiles().mapIndexed { index, src ->
                if (src.canonicalFile.parentFile == paths.recordingsDir.canonicalFile) {
                    src
                } else {
                    File(paths.recordingsDir, "integ_clip_$index.${src.extension}").also { src.copyTo(it, overwrite = true) }
                }
            }
            val engine = LibMpvPlaybackEngine(paths = paths).also { engineRef = it }
            // 1. Single player slot 0 + properties + diagnostics
            val slot0 = engine.acquireSlot(0)
            slot0.open(
                request = ResolvedPlaybackRequest(url = clips[0].absolutePath, userAgent = "DialbirdTest/1.0", allowPrivateLan = true),
                config = SlotPlaybackConfig(
                    channelId = "ch-1",
                    isLive = false,
                    isMultiView = false,
                    playWhenReady = true,
                    engineConfig = PlayerEngineConfig(
                        videoDecoderMode = VideoDecoderMode.HARDWARE,
                        broadcastLoudnessMode = BroadcastLoudnessMode.STANDARD,
                    ),
                ),
            )

            val retainedSurface = engine.frameFlow(0)
            val firstFrame = withTimeout(15_000L) {
                retainedSurface.first { it != null && it.width > 0 && it.height > 0 }
            }
            assertNotNull(firstFrame)
            assertTrue("Expected non-zero frame width", firstFrame!!.width >= 320)
            assertTrue("Expected non-zero frame height", firstFrame.height >= 180)

            val slot0State = withTimeout(10_000L) {
                engine.slots.first { map ->
                    val st = map[0]
                    st != null && st.firstFrameRendered && st.status == SlotPlaybackStatus.READY
                }[0]!!
            }
            assertTrue(slot0State.videoWidth > 0)
            assertTrue(slot0State.videoHeight > 0)

            slot0.setPlaybackSpeed(1.5f)
            slot0.setAudioDelayMs(120L)
            slot0.setLoudnessMode(BroadcastLoudnessMode.NIGHT)
            slot0.setVideoDecoderOverride(VideoDecoderMode.SOFTWARE)

            val diag = slot0.snapshotDiagnostics()
            assertTrue("Expected decoded videoWidth > 0, got ${diag.videoWidth}", diag.videoWidth > 0)
            assertTrue("Expected non-blank videoCodec, got '${diag.videoCodec}'", diag.videoCodec.isNotBlank())
            assertEquals(1.5f, diag.playbackSpeed, 0.01f)
            slot0.stop()
            engine.releaseSlot(0)
            assertNull(retainedSurface.value)

            // 2. 2x2 Quad Multi-View across slots 0..3 + audio focus switching
            for (slotId in 0..3) {
                val handle = engine.acquireSlot(slotId)
                engine.setSurfaceViewportSize(slotId, 640, 360)
                handle.open(
                    request = ResolvedPlaybackRequest(url = clips[slotId].absolutePath, userAgent = "DialbirdTest/1.0", allowPrivateLan = true),
                    config = SlotPlaybackConfig(
                        channelId = "mv-$slotId",
                        isLive = false,
                        isMultiView = true,
                        playWhenReady = true,
                    ),
                )
            }
            engine.setFocusedAudioSlot(2)

            for (slotId in 0..3) {
                val output = if (slotId == 0) retainedSurface else engine.frameFlow(slotId)
                val f = withTimeout(20_000L) {
                    output.first { it != null && it.width > 0 && it.height > 0 }
                }
                assertNotNull("Expected rendered frame on Multi-View slot $slotId", f)
                assertTrue(f!!.width > 0 && f.height > 0)
            }
        } finally {
            engineRef?.releaseAll()
            tempDir.deleteRecursively()
        }
    }
}
