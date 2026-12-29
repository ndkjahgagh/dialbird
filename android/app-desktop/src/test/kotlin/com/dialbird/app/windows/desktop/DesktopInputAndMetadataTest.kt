package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.MpvHdrMetadataExtractor
import com.dialbird.app.windows.desktop.player.WindowsSavedRecordingPlayer
import com.sun.jna.Platform
import java.awt.EventQueue
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class DesktopInputAndMetadataTest {
    @Test
    fun perTileMutePreservesIndividualGainAndNeverTogglesSavedAudio() {
        val root = Files.createTempDirectory("dialbird-mix-").toFile()
        val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
        val engine = LibMpvPlaybackEngine(paths, audioEndpointMonitor = null)
        val bridge = WindowsPlatformUiBridge(
            localeHost = WindowsLocaleHost(WindowsPreferencesStore(paths)) {},
            playbackEngine = engine,
            initialDirProvider = { paths.recordingsDir },
        )
        val saved = WindowsSavedRecordingPlayer(
            paths = paths,
            smbSecretStore = object : SmbDvrSecretStore {
                override fun getSmbDvrConfig() = SmbDvrConfig()
                override fun setSmbDvrConfig(config: SmbDvrConfig) = Unit
                override fun clearSmbDvrConfig() = Unit
            },
            smbRelativePath = "",
            expectedTargetId = "",
            isGrowingProvider = { false },
            httpHeaders = emptyMap(),
            allowedHttpOriginBaseUrl = null,
            sharedPrefs = InMemoryPreferencesStore(),
        )
        try {
            bridge.registerSavedRecordingPlayer(saved)
            bridge.setMediaVolumeFraction(0.35f)
            engine.acquireSlot(0).setVolume(0f)
            assertTrue(bridge.toggleMuteSlot(0))
            assertFalse(saved.isMutedForTest())
            assertFalse(bridge.toggleMuteSlot(0))
            assertFalse("slot-specific zero volume must survive mute", engine.isSlotEffectivelyAudible(0))
            assertEquals(true, bridge.toggleSavedPlayerMute())
            assertFalse(engine.getSlotMute(0))
            assertTrue(saved.isMutedForTest())
            bridge.setMediaVolumeFraction(0f)
            assertFalse(bridge.toggleMuteSlot(0))
            assertEquals(0.35f, bridge.getMediaVolumeFraction(), 0.001f)
            assertTrue(saved.isMutedForTest())
        } finally {
            bridge.close()
            saved.release()
            engine.shutdown()
            root.deleteRecursively()
        }
    }

    @Test
    fun dynamicDolbyVisionProfilePrefersTheCurrentVideoTrackAndRetainsLegacyFallbacks() {
        val selected = "current-tracks/video/dolby-vision-profile"
        val previous = "video-params/dolby-vision-profile"
        assertTrue(selected in MpvHdrMetadataExtractor.VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES)
        assertTrue(selected in MpvHdrMetadataExtractor.OBSERVED_MPV_PROPERTIES.toMap())
        fun profile(vararg values: Pair<String, Long>) =
            MpvHdrMetadataExtractor.dolbyVisionProfile(mapOf(*values)::get)
        assertEquals(8, profile(selected to 8L, previous to 7L, "dovi" to 5L))
        assertEquals(7, profile(previous to 7L, "dovi" to 5L))
        assertEquals(5, profile("dovi" to 5L))
        assertEquals(0, profile(selected to 0L, previous to 7L))
        assertEquals(0, profile())
    }

    @Test
    fun nativeTitlebarRefreshPreservesGeometryAndHiddenState() {
        assumeTrue(Platform.isWindows() && !GraphicsEnvironment.isHeadless())
        EventQueue.invokeAndWait {
            val frame = Frame("Dialbird titlebar test")
            try {
                frame.setBounds(60, 60, 475, 260)
                frame.addNotify()
                val original = frame.bounds
                for (dark in listOf(true, false, true)) {
                    Win32WindowStyle.applyTitlebarTheme(frame, dark)
                    assertEquals(original, frame.bounds)
                    assertFalse(frame.isVisible)
                }
            } finally {
                frame.dispose()
            }
        }
    }
}
