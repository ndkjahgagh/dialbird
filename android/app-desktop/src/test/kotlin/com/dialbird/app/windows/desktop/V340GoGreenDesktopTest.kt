package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V340GoGreenDesktopTest {
    // B085: LibMpvPlaybackEngine permits files inside extraAllowedLocalRootsProvider & blocks outside files
    // -------------------------------------------------------------------------
    @Test
    fun libMpvPlaybackEngineAllowsConfiguredExtraLocalRootAndBlocksArbitrarySibling() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-gogreen-b085-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val customDvrDir = File(tempDir, "custom-dvr-share").apply { mkdirs() }
        val customFile = File(customDvrDir, "allowed_rec.ts").apply { writeBytes(ByteArray(188) { 0x47 }) }
        val outsideDir = File(tempDir, "outside-secret").apply { mkdirs() }
        val outsideFile = File(outsideDir, "unauthorized.ts").apply { writeBytes(ByteArray(188) { 0x47 }) }

        val slotErrors = CopyOnWriteArrayList<SlotErrorEvent>()
        val engine = LibMpvPlaybackEngine(
            paths = paths,
            extraAllowedLocalRootsProvider = { listOf(customDvrDir) },
        )
        engine.addListener(
            object : PlaybackEngineListener {
                override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                    slotErrors.add(event)
                }
            },
        )
        try {
            val slot = engine.acquireSlot(0)
            engine.setSurfaceViewportSize(0, 640, 360)

            // 1. Arbitrary file outside recordingsDir/downloadsDir/extraAllowedLocalRootsProvider must be blocked at URL gate
            slot.open(
                request = ResolvedPlaybackRequest(
                    url = outsideFile.absolutePath,
                    userAgent = "DialbirdDesktopTest/3.4.0",
                ),
                config = SlotPlaybackConfig(channelId = "outside-test", isLive = false, playWhenReady = false),
            )
            kotlinx.coroutines.withTimeout(5_000L) {
                while (slotErrors.none { it.localizedMessage?.contains("Blocked playback URL scheme") == true }) {
                    kotlinx.coroutines.yield()
                }
            }
            assertTrue(
                "Outside file must be blocked with URL scheme error: $slotErrors",
                slotErrors.any { it.localizedMessage?.contains("Blocked playback URL scheme") == true },
            )

            // 2. File inside extraAllowedLocalRootsProvider passes the verified-local-file check
            slotErrors.clear()
            slot.open(
                request = ResolvedPlaybackRequest(
                    url = customFile.absolutePath,
                    userAgent = "DialbirdDesktopTest/3.4.0",
                ),
                config = SlotPlaybackConfig(channelId = "custom-dvr-test", isLive = false, playWhenReady = false),
            )
            assertFalse(
                "Custom DVR root file must NOT be rejected by the URL allowlist gate: ${engine.slots.value[0]?.errorMessage}",
                engine.slots.value[0]?.errorMessage?.contains("Blocked playback URL scheme") == true,
            )
            assertFalse(
                "Custom DVR root file must NOT be rejected by the URL allowlist gate: $slotErrors",
                slotErrors.any { it.localizedMessage?.contains("Blocked playback URL scheme") == true },
            )
        } finally {
            engine.releaseAll()
            tempDir.deleteRecursively()
        }
    }
}
