package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.WindowsSavedRecordingPlayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.nio.file.Files

class WindowsPlatformBridgeAndHostsTest {

    @Test
    fun openExternalUrlRejectsOpaqueAndNonHttpUrisAndAcceptsHttpAndHttps() {
        val launched = ArrayList<URI>()
        val rejectCases = listOf(
            "",
            "   ",
            "http:calc.exe",
            "https:calc.exe",
            "javascript:alert(1)",
            "file:///C:/Windows/win.ini",
            "ftp://example.com/file",
            "ms-msdt:/id",
        )
        for (bad in rejectCases) {
            assertNull("Expected URI rejected: '$bad'", WindowsPlatformUiBridge.parseSafeExternalUri(bad))
            assertFalse(
                "Expected openExternalUrl false for '$bad'",
                WindowsPlatformUiBridge.validateAndOpenExternalUrl(bad) {
                    launched.add(it)
                    true
                },
            )
        }
        assertTrue(launched.isEmpty())

        assertTrue(
            WindowsPlatformUiBridge.validateAndOpenExternalUrl("https://example.com/guide?ch=1") {
                launched.add(it)
                true
            },
        )
        assertEquals(1, launched.size)
        assertEquals("example.com", launched.first().host)
    }

    @Test
    fun strictHttpsPrefRoundTripsBetweenSyncAndHydrate() {
        val tempDir = Files.createTempDirectory("dialbird-strict-https-").toFile()
        val prevValue = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val host1 = WindowsStorePlatformHost(paths = paths, prefs = prefs)

            host1.syncStrictHttpsPref(true)
            assertTrue(StreamUrlResolver.isStrictHttpsCredentialsEnabled())

            StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
            val host2 = WindowsStorePlatformHost(
                paths = paths,
                prefs = WindowsPreferencesStore(paths),
            )
            assertTrue(host2.hydrateStrictHttpsPref())
            assertTrue(StreamUrlResolver.isStrictHttpsCredentialsEnabled())

            host2.syncStrictHttpsPref(false)
            assertFalse(StreamUrlResolver.isStrictHttpsCredentialsEnabled())
            assertFalse(WindowsStorePlatformHost(paths, WindowsPreferencesStore(paths)).hydrateStrictHttpsPref())
        } finally {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(prevValue)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun savedRecordingPlayerValidatesExactOriginAndInvalidRanges() {
        assertTrue(
            WindowsSavedRecordingPlayer.matchesHttpOrigin(
                "https://192.0.2.10:44789/api/dvr/recordings/r1/stream",
                "https://192.0.2.10:44789",
            ),
        )
        assertTrue(
            WindowsSavedRecordingPlayer.matchesHttpOrigin(
                "https://companion.example.com/api/dvr/recordings/r1/stream",
                "https://companion.example.com:443/base",
            ),
        )
        assertFalse(
            "Prefix attack with different port must not match",
            WindowsSavedRecordingPlayer.matchesHttpOrigin(
                "https://192.0.2.10:8080/evil",
                "https://192.0.2.10:80",
            ),
        )
        assertFalse(
            "Prefix attack on hostname must not match",
            WindowsSavedRecordingPlayer.matchesHttpOrigin(
                "https://192.0.2.10.evil.example/stream",
                "https://192.0.2.10",
            ),
        )

        // Range end < start must return null (HTTP 416)
        assertNull(WindowsSavedRecordingPlayer.parseByteRange("bytes=200-100", 1024L))
        assertNull(WindowsSavedRecordingPlayer.parseByteRange("bytes=2048-", 1024L))
        val valid = WindowsSavedRecordingPlayer.parseByteRange("bytes=100-199", 1024L)
        assertNotNull(valid)
        assertEquals(Triple(100L, 199L, true), valid)
    }

    @Test
    fun libMpvHttpHeaderFieldsStripCrlfAndPreserveCommas() {
        val fields = LibMpvNative.buildSanitizedHttpHeaderFields(
            linkedMapOf(
                "Accept" to "text/html,application/xhtml+xml\r\nX-Injected: evil",
                "X-Test:\r\n" to "val1, val2\n",
                "   " to "ignored",
            ),
        )
        assertEquals(2, fields.size)
        assertEquals("Accept: text/html,application/xhtml+xmlX-Injected: evil", fields[0])
        assertEquals("X-Test: val1, val2", fields[1])
    }
}
