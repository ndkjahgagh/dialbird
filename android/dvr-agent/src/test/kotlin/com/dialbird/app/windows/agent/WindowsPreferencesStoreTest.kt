package com.dialbird.app.windows.agent

import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class WindowsPreferencesStoreTest {
    @Test
    fun getIntAcceptsOnlyRepresentableLongValuesAcrossReopen() {
        val dir = Files.createTempDirectory("dialbird-pref-range-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(dir).ensureDirectories()
            val store = WindowsPreferencesStore(paths)
            store.edit(commit = true) {
                putLong("timestamp", 5_000_000_000L)
                putLong("below", Int.MIN_VALUE.toLong() - 1)
                putLong("above", Int.MAX_VALUE.toLong() + 1)
                putLong("min", Int.MIN_VALUE.toLong())
                putLong("max", Int.MAX_VALUE.toLong())
            }
            for (reader in listOf(store, WindowsPreferencesStore(paths))) {
                assertEquals(-1, reader.getInt("timestamp", -1))
                assertEquals(5_000_000_000L, reader.getLong("timestamp", -1))
                assertEquals(7, reader.getInt("below", 7))
                assertEquals(8, reader.getInt("above", 8))
                assertEquals(Int.MIN_VALUE, reader.getInt("min", 0))
                assertEquals(Int.MAX_VALUE, reader.getInt("max", 0))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun disablingMigratedParentalControlsPreservesGeneralPreferencesAcrossReopen() {
        val dir = Files.createTempDirectory("dialbird-parental-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(dir).ensureDirectories()
            val shared = WindowsPreferencesStore(paths)
            shared.edit {
                putString("verifier", "old-verifier")
                putStringSet("groups", setOf("Blocked"))
                putString("lang", "fr")
            }
            val dedicated = shared.openParentalStore(paths)
            assertEquals("old-verifier", dedicated.getString("verifier"))
            assertEquals(setOf("Blocked"), shared.openParentalStore(paths).getStringSet("groups", emptySet()))
            assertTrue(!shared.contains("verifier") && !shared.contains("groups"))
            com.dialbird.app.data.config.ParentalControls(dedicated).disable()
            val reopened = WindowsPreferencesStore(paths)
            assertEquals("fr", reopened.getString("lang"))
            assertTrue(!reopened.openParentalStore(paths).contains("verifier"))
        } finally {
            dir.deleteRecursively()
        }
    }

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

            // Match both the prior timestamp and file length, as on a coarse filesystem.
            val previousTimestamp = Files.getLastModifiedTime(paths.prefsFile.toPath())
            storeB.edit { putString("lang", "pt") }
            Files.setLastModifiedTime(paths.prefsFile.toPath(), previousTimestamp)
            assertEquals("pt", storeA.getString("lang", null))

            storeB.edit { putString("lang", "fr") }
            val diff = storeA.reloadIfChanged()
            assertTrue("lang" in diff)
            assertEquals("fr", storeA.getString("lang", null))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
