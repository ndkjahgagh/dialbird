package com.dialbird.app.windows.agent

import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class WindowsPreferencesStoreTest {
    @Test
    fun persistsAtomicallyNotifiesListenersAndReloadsAcrossInstances() {
        val tempDir = Files.createTempDirectory("dialbird-prefs-test-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val storeA = WindowsPreferencesStore(paths)
            val storeB = WindowsPreferencesStore(paths)

            val observedChanges = ArrayList<Set<String>>()
            storeA.addListener { keys -> observedChanges.add(keys) }

            storeA.edit {
                putBoolean("dark_mode", true)
                putInt("window_w", 1440)
                putLong("last_sync", 123456789L)
                putString("lang", "es")
                putStringSet("tags", setOf("hd", "sports"))
            }

            assertEquals(1, observedChanges.size)
            assertTrue("lang" in observedChanges.first())

            // Simulate another process updating prefs.json.
            storeB.reloadIfChanged()
            assertEquals(true, storeB.getBoolean("dark_mode", false))
            assertEquals(1440, storeB.getInt("window_w", 0))
            assertEquals(123456789L, storeB.getLong("last_sync", 0L))
            assertEquals("es", storeB.getString("lang", null))
            assertEquals(setOf("hd", "sports"), storeB.getStringSet("tags", emptySet()))

            storeB.edit { putString("lang", "fr") }
            val diff = storeA.reloadIfChanged()
            assertTrue("lang" in diff)
            assertEquals("fr", storeA.getString("lang", null))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
