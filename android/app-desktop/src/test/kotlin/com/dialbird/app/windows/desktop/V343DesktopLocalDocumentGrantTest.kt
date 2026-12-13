package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Review follow-up (D-03): a backup restore (file or LAN `/api/restore`) may only reference local playlists the user
 * picked or typed in the source editor on this machine; any other path is refused without being resolved on disk.
 */
class V343DesktopLocalDocumentGrantTest {

    @Test
    fun restoreOnlyHonoursDocumentsTheUserChoseInTheEditor() {
        val tempDir = Files.createTempDirectory("dialbird v343 grants ").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val picked = File(tempDir, "picked list.m3u").apply { writeText("#EXTM3U\n") }
            val typed = File(tempDir, "typed.m3u8").apply { writeText("#EXTM3U\n") }
            val other = File(tempDir, "secret.txt").apply { writeText("not a playlist\n") }
            val host = WindowsStorePlatformHost(paths = paths, prefs = prefs)
            val bridge = WindowsPlatformUiBridge(
                localeHost = WindowsLocaleHost(prefs) {},
                playbackEngine = LibMpvPlaybackEngine(paths = paths),
                initialDirProvider = { paths.recordingsDir },
                prefs = prefs,
            )
            try {
                val pickedUri = picked.toURI().toString()
                // Nothing chosen yet: existing, readable files are still refused for an untrusted restore.
                for (ref in listOf(pickedUri, typed.absolutePath, other.absolutePath)) {
                    assertFalse(ref, host.hasPersistedReadUriPermission(ref))
                }
                // The editor saves a picked URI and a typed path: both are recorded.
                assertTrue(bridge.takePersistableReadPermission(pickedUri))
                assertTrue(bridge.takePersistableReadPermission(typed.absolutePath))
                assertTrue(host.hasPersistedReadUriPermission(pickedUri))
                assertTrue(host.hasPersistedReadUriPermission("  ${typed.absolutePath}  "))
                assertFalse("unchosen files stay refused", host.hasPersistedReadUriPermission(other.absolutePath))

                // Unreadable locations are neither accepted by the editor nor recorded.
                val missing = File(tempDir, "missing.m3u").absolutePath
                assertFalse(bridge.takePersistableReadPermission(missing))
                assertFalse(DesktopLocalDocumentGrants(prefs).isGranted(missing))

                // A granted file that later disappears is refused again.
                assertTrue(typed.delete())
                assertFalse(host.hasPersistedReadUriPermission(typed.absolutePath))

                // Content URIs and http(s) URLs are never recorded as desktop grants.
                DesktopLocalDocumentGrants(prefs).grant("content://media/1")
                DesktopLocalDocumentGrants(prefs).grant("https://example.invalid/list.m3u")
                assertFalse(DesktopLocalDocumentGrants(prefs).isGranted("content://media/1"))
                assertFalse(DesktopLocalDocumentGrants(prefs).isGranted("https://example.invalid/list.m3u"))
            } finally {
                bridge.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun remoteSharesAreOnlyAllowedWhenTheUserChoseExactlyThatReference() {
        // Review follow-up: a network-share playlist the user typed in the editor (which records a grant) must be
        // restorable, while any other share is refused by an exact-string lookup that never touches the network.
        val tempDir = Files.createTempDirectory("dialbird v343 grants remote ").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val host = WindowsStorePlatformHost(paths = paths, prefs = prefs)
            val grants = DesktopLocalDocumentGrants(prefs)
            val remotes = listOf(
                "\\\\192.168.1.50\\share\\x.m3u",
                "file:///%5C%5C192.168.1.50%5Cshare%5Cx.m3u",
                "file://%5C%5C192.168.1.50/share/x.m3u",
                "file:/%2F%2F192.168.1.50/share/x.m3u",
            )
            for (remote in remotes) {
                assertTrue(remote, LocalPlaylistReference.isRemoteShare(remote))
                // Ungranted: refused by both checks without resolving the path (no SMB session to the host).
                assertFalse(remote, host.hasRecordedLocalDocumentChoice(remote))
                assertFalse(remote, host.hasPersistedReadUriPermission(remote))
            }
            grants.grant(remotes[0])
            assertTrue("the share the user typed is a recorded choice", host.hasRecordedLocalDocumentChoice("  ${remotes[0]}  "))
            for (other in remotes.drop(1) + "\\\\192.168.1.51\\share\\x.m3u") {
                assertFalse("only the exact reference is honoured: $other", host.hasRecordedLocalDocumentChoice(other))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun grantSetIsBounded() {
        val tempDir = Files.createTempDirectory("dialbird v343 grants bound ").toFile()
        try {
            val prefs = WindowsPreferencesStore(WindowsPlatformPaths.detect(tempDir).ensureDirectories())
            val grants = DesktopLocalDocumentGrants(prefs)
            repeat(DesktopLocalDocumentGrants.MAX_GRANTS + 10) { grants.grant("C:\\lists\\list$it.m3u") }
            assertTrue(prefs.getStringSet(DesktopLocalDocumentGrants.PREF_KEY).size <= DesktopLocalDocumentGrants.MAX_GRANTS)
            assertTrue("the newest choice is always kept", grants.isGranted("C:\\lists\\list${DesktopLocalDocumentGrants.MAX_GRANTS + 9}.m3u"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
