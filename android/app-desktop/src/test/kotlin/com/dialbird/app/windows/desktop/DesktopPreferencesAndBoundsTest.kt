package com.dialbird.app.windows.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import java.awt.EventQueue
import java.awt.Rectangle
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopPreferencesAndBoundsTest {
    @Test
    fun localeImmediatelyReadsLatestValueDuringBlockedWriteAndFlushesAtClose() {
        val memory = InMemoryPreferencesStore()
        val first = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val edtWrites = AtomicInteger()
        val prefs = object : PreferencesStore by memory {
            override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
                if (EventQueue.isDispatchThread()) edtWrites.incrementAndGet()
                first.countDown()
                check(unblock.await(5, TimeUnit.SECONDS))
                return memory.edit(commit, block)
            }
        }
        val seen = mutableListOf<String>()
        val host = WindowsLocaleHost(prefs) { seen += it }
        val initial = Locale.getDefault()
        try {
            EventQueue.invokeAndWait { host.writeStoredLanguageTag("fr") }
            assertTrue(first.await(3, TimeUnit.SECONDS))
            EventQueue.invokeAndWait {
                host.writeStoredLanguageTag("hi")
                host.writeStoredLanguageTag("es")
            }
            assertEquals("es", host.readStoredLanguageTag())
            assertEquals("es", host.activeLocaleTag())
            assertEquals(listOf("fr", "hi", "es"), seen)
            assertEquals(0, edtWrites.get())
        } finally {
            unblock.countDown()
            host.close()
            Locale.setDefault(initial)
        }
        assertEquals("es", memory.getString(WindowsLocaleHost.PREF_APP_LANGUAGE))
    }

    @Test
    fun hostAvoidsDuplicateTransactionsAfterStoreCommitButRepairsMissingAliases() {
        val memory = InMemoryPreferencesStore()
        val calls = AtomicInteger()
        val prefs = object : PreferencesStore by memory {
            override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
                calls.incrementAndGet()
                return memory.edit(commit, block)
            }
        }
        val initial = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        val temp = Files.createTempDirectory("dialbird-host-").toFile()
        val modules = EnabledAppModules(iptvLive = true, plex = true, jellyfin = true)
        try {
            val host = WindowsStorePlatformHost(WindowsPlatformPaths.detect(temp).ensureDirectories(), prefs)
            ModuleGatingPolicy.persistModules(memory, modules)
            memory.edit { putBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, true) }
            EventQueue.invokeAndWait {
                host.onEnabledAppModulesChanged(modules)
                host.syncStrictHttpsPref(true)
            }
            assertTrue(StreamUrlResolver.isStrictHttpsCredentialsEnabled())
            assertEquals(modules, host.lastEnabledModules)
            assertEquals(0, calls.get())
            memory.edit { remove(ModulePreferenceKeys.DESKTOP_MODULE_JELLYFIN) }
            host.onEnabledAppModulesChanged(modules)
            assertTrue(memory.getBoolean(ModulePreferenceKeys.DESKTOP_MODULE_JELLYFIN))
            assertEquals(1, calls.get())
        } finally {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(initial)
            temp.deleteRecursively()
        }
    }

    @Test
    fun restoresWideAndNegativeOriginWindowsToTheLargestVisibleArea() {
        val displays = listOf(Rectangle(0, 60, 5120, 2740), Rectangle(-1600, -200, 1600, 960))
        val wide = restoreDesktopWindowBounds(-40, 30, 4660, 2380, false, displays)
        assertEquals(WindowPosition(0.dp, 60.dp), wide.position)
        assertEquals(4660, wide.widthDp)
        assertEquals(2380, wide.heightDp)
        val secondary = restoreDesktopWindowBounds(-1450, -260, 1980, 1280, false, displays)
        assertEquals(WindowPosition((-1600).dp, (-200).dp), secondary.position)
        assertEquals(1600, secondary.widthDp)
        assertEquals(960, secondary.heightDp)
    }

    @Test
    fun disconnectOrCorruptBoundsCannotCreateAnUnreachableWindow() {
        val display = listOf(Rectangle(0, 0, 800, 480))
        val restored = restoreDesktopWindowBounds(Int.MAX_VALUE, -10, Int.MAX_VALUE, -1, true, display)
        assertEquals(WindowPosition.PlatformDefault, restored.position)
        assertEquals(800, restored.widthDp)
        assertEquals(480, restored.heightDp)
        assertTrue(restored.maximized)
        val noScreen = restoreDesktopWindowBounds(40, 80, 1270, 820, false, emptyList())
        assertEquals(WindowPosition.PlatformDefault, noScreen.position)
        assertEquals(1270, noScreen.widthDp)
    }

    @Test
    fun releasingForBackgroundKeepsCapacityLoopReusableUntilFinalShutdown() {
        val temp = Files.createTempDirectory("dialbird-final-shutdown-").toFile()
        val paths = WindowsPlatformPaths.detect(temp).ensureDirectories()
        val engine = DesktopPlaybackEngine(LibMpvPlaybackEngine(paths, audioEndpointMonitor = null))
        try {
            val scope = engine.javaClass.getDeclaredField("capacityFailureScope").apply {
                isAccessible = true
            }.get(engine) as CoroutineScope
            engine.releaseAll()
            assertTrue(scope.isActive)
            engine.shutdown()
            assertFalse(scope.isActive)
        } finally {
            engine.shutdown()
            temp.deleteRecursively()
        }
    }
}
