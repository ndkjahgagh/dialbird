package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.windows.WindowsCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.sun.jna.Platform
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WindowsSavedRecordingPlayerTest {

    @Test
    fun savedRecordingPlayerOpensLocalTsEmitsFramesAndSeeks() = runBlocking {
        assumeTrue("Saved recording player test requires Windows + libmpv-2.dll", Platform.isWindows() && LibMpvNative.isAvailable())

        val tempDir = Files.createTempDirectory("dialbird-saved-player-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val creds = WindowsCredentialStore(paths)
        val mediaFile = System.getProperty("dialbird.testMedia.dir")?.let(::File)
            ?.resolve("test_1080p60_ch1.ts")
            ?.takeIf { it.isFile }
            ?: File("spikes/windows-mpv-dvr/test-media/test_1080p60_ch1.ts").takeIf { it.isFile }
        assumeTrue("Test TS media available", mediaFile != null)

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
            player.setMediaItems(listOf(mediaFile!!.toURI().toString()), startPartIndex = 0, startPositionMs = 0L)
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
            player.pause()
        } finally {
            player.release()
            tempDir.deleteRecursively()
        }
    }
}
