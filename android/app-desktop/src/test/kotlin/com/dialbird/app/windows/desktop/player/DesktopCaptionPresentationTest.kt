package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.api.SlotPlaybackConfig
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class DesktopCaptionPresentationTest {
    @Test
    fun captionedFrameIsComposedAtItsVisibleAspectBeforeSkiaScalesIt() {
        assertEquals(900 to 900, MpvRenderPipeline.captionTargetSize(900, 900, VideoAspectMode.FILL))
        assertEquals(900 to 674, MpvRenderPipeline.captionTargetSize(900, 900, VideoAspectMode.RATIO_4_3))
        assertEquals(900 to 506, MpvRenderPipeline.captionTargetSize(900, 900, VideoAspectMode.RATIO_16_9))
        assertEquals(1080 to 2160, MpvRenderPipeline.captionTargetSize(2160, 4320, VideoAspectMode.FILL))
        assertNull(MpvRenderPipeline.captionTargetSize(900, 900, VideoAspectMode.FIT))
        for (mode in VideoAspectMode.entries) {
            val native = MpvRenderPipeline.resolveEffectiveAspectMpvOptions(true, mode)
            assertEquals(native, MpvRenderPipeline.resolveEffectiveAspectMpvOptions(false, mode, true))
        }
    }

    @Test
    fun captionPeakAppliesOnceAndResetsToAutomaticForSdr() {
        val commands = mutableListOf<String>()
        val hdr = WindowsDisplayHdrController.computeBt2408WhiteLevelMetadata(true, 50)
        val sdr = Bt2408WhiteLevelMetadata.SDR_DEFAULT
        assertEquals(sdr, LibMpvPlaybackEngine.applySubtitlePeak(hdr) { commands.add(it) })
        assertEquals(sdr, LibMpvPlaybackEngine.applySubtitlePeak(sdr) { commands.add(it) })
        assertEquals(listOf("102", "auto"), commands)
        assertEquals(hdr, LibMpvPlaybackEngine.applySubtitlePeak(hdr) { false })
    }

    @Test
    fun anEightBitCanvasAndDisabledAutoHdrDoNotAdvertiseHdrOutput() {
        fun hint(native: Boolean, auto: Boolean) = LibMpvPlaybackEngine.resolvePlaybackVideoOptions(
            config = PlayerEngineConfig(),
            enhancement = DesktopVideoEnhancementConfig(autoDisplayHdrToggle = auto),
            directD3d11 = native,
            streamInterlaced = false,
        )["target-colorspace-hint"]
        assertEquals("no", hint(false, true))
        assertEquals("no", hint(true, false))
        assertEquals("no", hint(false, false))
    }

    @Test
    fun authoredGraphicsKeepTheirCoordinatesAndPlainTextRestoresTheRequestedMode() {
        for (mode in VideoAspectMode.entries) {
            for (codec in listOf("ass", "SSA", "hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle")) {
                assertEquals(VideoAspectMode.FIT, MpvRenderPipeline.captionSafeAspect(mode, codec, true))
            }
            for (codec in listOf(null, "", "subrip", "webvtt", "mov_text")) {
                assertEquals(mode, MpvRenderPipeline.captionSafeAspect(mode, codec, true))
            }
            assertEquals(mode, MpvRenderPipeline.captionSafeAspect(mode, "ass", false))
            assertEquals(VideoAspectMode.FIT, MpvRenderPipeline.captionSafeAspect(mode, "pgs", false))
        }
    }

    @Test
    fun softwareRenderFormatIsOpaqueBgr0SoCpuOsdBlendsCaptions() {
        assertEquals("bgr0", MpvRenderPipeline.SW_RENDER_FORMAT)
    }

    @Test
    fun embeddedAssAndPgsEdgeMarkersStaySquareAndExpireAfterASeek() = runBlocking {
        assertEmbeddedAssAndPgsEdgeMarkersStaySquare(forceSoftwareRender = false)
    }

    @Test
    fun embeddedAssAndPgsEdgeMarkersRenderInSoftwareMode() = runBlocking {
        assertEmbeddedAssAndPgsEdgeMarkersStaySquare(forceSoftwareRender = true)
    }

    private suspend fun assertEmbeddedAssAndPgsEdgeMarkersStaySquare(forceSoftwareRender: Boolean) {
        assumeTrue(LibMpvNative.isAvailable())
        val root = Files.createTempDirectory("dialbird-caption-markers").toFile()
        val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
        val engine = LibMpvPlaybackEngine(
            paths,
            forceSoftwareRender = forceSoftwareRender,
            audioEndpointMonitor = null,
        )
        try {
            // Silent 640x360 test clip. Each embedded track draws three 24px squares from 1s to 6s.
            val local = paths.recordingsDir.resolve("markers.mkv")
            checkNotNull(DesktopCaptionPresentationTest::class.java.getResourceAsStream("caption-markers.mkv")).use { input ->
                local.outputStream().use { input.copyTo(it) }
            }
            engine.setDefaultSlotVolume(0f)
            engine.setSurfaceViewportSize(0, 420, 420)
            val slot = engine.acquireSlot(0)
            engine.setSlotMute(0, true)
            slot.open(
                ResolvedPlaybackRequest(url = local.absolutePath, userAgent = "DialbirdTest/1.0"),
                SlotPlaybackConfig(channelId = "markers", isLive = false, playWhenReady = true),
            )
            val tracks = withTimeout(12_000L) {
                engine.slots.first { it[0]?.subtitleTracks?.size == 2 }.getValue(0).subtitleTracks
            }
            assertEquals(setOf("ass", "hdmv_pgs_subtitle"), tracks.map { it.mimeType }.toSet())
            withTimeout(12_000L) { engine.frameFlow(0).first { it != null } }
            slot.pause()
            withTimeout(5_000L) { engine.slots.first { it[0]?.playWhenReady == false } }
            suspend fun verify(positionMs: Long, height: Int, visible: Boolean) {
                val before = engine.frameFlow(0).value
                slot.seekTo(positionMs)
                withTimeout(8_000L) {
                    engine.frameFlow(0).first { frame ->
                        frame != null && frame !== before && frame.width == 420 && frame.height == height &&
                            frame.matchesMarkerGeometry(visible)
                    }
                }
            }
            for (track in tracks) {
                slot.selectTrack(TrackType.TEXT, track.trackId)
                withTimeout(5_000L) {
                    engine.slots.first { state ->
                        state[0]?.subtitleTracks?.any { it.trackId == track.trackId && it.isSelected } == true
                    }
                }
                engine.setAspectMode(0, VideoAspectMode.FILL)
                verify(3_400L, 420, visible = true)
                engine.setAspectMode(0, VideoAspectMode.RATIO_4_3)
                verify(4_200L, 314, visible = true)
                verify(7_100L, 314, visible = false)
            }
        } finally {
            engine.shutdown()
            root.deleteRecursively()
        }
    }

    private fun SlotRenderFrame.matchesMarkerGeometry(visible: Boolean): Boolean {
        if (!tryRetain()) return false
        val png = try {
            checkNotNull(image.encodeToData()).use { it.bytes }
        } finally {
            release()
        }
        val bitmap = javax.imageio.ImageIO.read(png.inputStream())
        val bounds = Array(3) { java.awt.Rectangle(0, 0, -1, -1) }
        for (y in 0 until height) for (x in 0 until width) {
            if ((bitmap.getRGB(x, y) and 255) >= 135) bounds[x * 3 / width].add(x, y)
        }
        // At 420px wide each square spans 15–16 pixels, with antialiasing at either edge.
        return if (visible) bounds.all {
            it.x > 0 && it.maxX < width - 1 && it.y > 0 && it.maxY < height - 1 &&
                it.width + 1 in 14..17 && it.height + 1 in 14..17
        } else bounds.all { it.isEmpty }
    }

    @Test
    fun localSidecarTracksFollowPausedResizeAndForcedAspectThenReturnToNormalReadback() = runBlocking {
        assumeTrue(LibMpvNative.isAvailable())
        val clip = System.getProperty("dialbird.testMedia.dir")?.let { File(it, "test_1080p60_ch1.ts") }
            ?.takeIf { it.isFile } ?: File(requireNotNull(System.getProperty("dialbird.testMedia.demo")))
        val root = Files.createTempDirectory("dialbird-caption-layout").toFile()
        val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
        val engine = LibMpvPlaybackEngine(paths, audioEndpointMonitor = null)
        try {
            val local = clip.copyTo(paths.recordingsDir.resolve("test." + clip.extension))
            val sidecar = paths.recordingsDir.resolve("custom.srt").apply {
                writeText("1\n00:00:00,000 --> 00:00:30,000\nVisible captions at both edges of a long line\n")
            }
            engine.setDefaultSlotVolume(0f)
            engine.setSurfaceViewportSize(0, 480, 480)
            val slot = engine.acquireSlot(0)
            engine.setSlotMute(0, true)
            slot.open(
                ResolvedPlaybackRequest(url = local.absolutePath, userAgent = "DialbirdTest/1.0"),
                SlotPlaybackConfig(
                    channelId = "captioned", isLive = false, playWhenReady = true,
                    aspectMode = VideoAspectMode.FILL,
                    externalSubtitles = listOf(ExternalSubtitleConfig(sidecar.absolutePath, "application/x-subrip", isDefault = true)),
                ),
            )
            suspend fun frameSize(w: Int, h: Int) {
                withTimeout(12_000L) {
                    engine.frameFlow(0).first { it?.width == w && it.height == h }
                }
            }
            withTimeout(12_000L) {
                engine.slots.first { it[0]?.subtitleTracks?.any { sub -> sub.isSelected } == true }
            }
            frameSize(480, 480)
            slot.pause()
            withTimeout(5_000L) { engine.slots.first { it[0]?.playWhenReady == false } }
            engine.setSurfaceViewportSize(0, 384, 480)
            frameSize(384, 480)
            engine.setAspectMode(0, VideoAspectMode.RATIO_4_3)
            frameSize(384, 288)
            engine.setAspectMode(0, VideoAspectMode.FILL)
            frameSize(384, 480)
            slot.selectTrack(TrackType.TEXT, null)
            withTimeout(10_000L) {
                engine.slots.first { it[0]?.subtitleTracks?.none { sub -> sub.isSelected } == true }
                val regular = engine.frameFlow(0).first { it != null && it.width != 384 }
                assertTrue(checkNotNull(regular).width > regular.height)
            }
        } finally {
            engine.shutdown()
            root.deleteRecursively()
        }
    }
}
