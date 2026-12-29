package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import coil3.annotation.ExperimentalCoilApi
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.event.WindowEvent
import java.nio.file.Files
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

@OptIn(ExperimentalTestApi::class, ExperimentalCoilApi::class)
class DesktopLifecycleAndArtworkTest {
    @Test
    fun initialBoundsUseDensityOnlyForUnmeasuredAxes() {
        val density = Density(1.75f, fontScale = 2f)
        assertEquals(2240 to 1260, desktopDialogBoundsPx(IntSize.Zero, density))
        assertEquals(850 to 1260, desktopDialogBoundsPx(IntSize(850, 0), density))
        assertEquals(2240 to 540, desktopDialogBoundsPx(IntSize(0, 540), density))
        assertEquals(850 to 540, desktopDialogBoundsPx(IntSize(850, 540), density))
    }

    @Test
    fun hiddenPrimaryWindowWaitsForVisibilityAndDuplicateAwtSignalsAreCoalesced() {
        assumeFalse("An AWT display is required", GraphicsEnvironment.isHeadless())
        runComposeUiTest {
            val primary = Frame()
            val events = mutableListOf<String>()
            fun send(type: Int) = primary.dispatchEvent(WindowEvent(primary, type))
            try {
                setContent {
                    CompositionLocalProvider(LocalDesktopPrimaryWindow provides primary) {
                        PlatformLifecycleObserver(
                            onResume = { events += "resume" },
                            onStop = { events += "stop" },
                        )
                    }
                }
                runOnIdle {
                    send(WindowEvent.WINDOW_DEICONIFIED)
                    assertTrue("A hidden mount must stay idle", events.isEmpty())
                    primary.isAutoRequestFocus = false
                    primary.focusableWindowState = false
                    primary.isUndecorated = true
                    primary.setBounds(-10_000, -10_000, 1, 1)
                    primary.isVisible = true
                    send(WindowEvent.WINDOW_OPENED)
                    send(WindowEvent.WINDOW_DEICONIFIED)
                    assertEquals(listOf("resume"), events)
                    primary.isVisible = false
                    send(WindowEvent.WINDOW_ICONIFIED)
                    send(WindowEvent.WINDOW_CLOSING)
                    send(WindowEvent.WINDOW_DEICONIFIED)
                    assertEquals(listOf("resume", "stop"), events)
                }
            } finally {
                runOnIdle { primary.dispose() }
            }
        }
    }

    @Test
    fun reusedHostCanEvictNewJellyfinKeysAfterRepeatedShutdown() = runBlocking {
        val root = Files.createTempDirectory("dialbird-artwork-reopen-").toFile()
        val host = JvmPlatformArtworkHost(root)
        val origin = "https://example.invalid".toHttpUrl()
        try {
            val old = checkNotNull(host.getOrCreateJellyfinImageLoader(origin))
            host.shutdown()
            host.shutdown()
            val current = checkNotNull(host.getOrCreateJellyfinImageLoader(origin))
            assertNotSame(old, current)
            val disk = checkNotNull(current.diskCache)
            fun contains(key: String): Boolean = disk.openSnapshot(key)?.also { it.close() } != null
            for (key in listOf("retired", "keep")) {
                val editor = checkNotNull(disk.openEditor(key))
                disk.fileSystem.write(editor.metadata) { writeUtf8("metadata") }
                disk.fileSystem.write(editor.data) { writeUtf8("poster") }
                editor.commit()
                assertTrue(contains(key))
            }
            host.evictJellyfinDiskCacheKeysAsync(listOf("retired"))
            withTimeout(5_000L) {
                while (contains("retired")) delay(10L)
            }
            assertTrue("Unrelated entries must remain usable", contains("keep"))
        } finally {
            host.shutdown()
            root.deleteRecursively()
        }
    }
}
