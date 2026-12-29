package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/**
 * D-03 & VP1-DSK-17: both backup restores AND file-open sync/VOD paths only honour local playlists the user
 * picked or typed in the source editor on this machine; ungranted paths and UNC shares are refused without
 * touching disk/SMB.
 */
class V343DesktopLocalDocumentGrantTest {

    private class MemorySecrets : SourceSecretProvider {
        private val map = ConcurrentHashMap<String, SourceSecrets>()
        override fun getSecrets(sourceId: String): SourceSecrets = map[sourceId] ?: SourceSecrets()
        override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
            map[sourceId] = secrets
        }
        override fun deleteSecrets(sourceId: String) {
            map.remove(sourceId)
        }
        override fun allSecrets(): Map<String, SourceSecrets> = map.toMap()
        override fun markPendingDeletion(id: String) = Unit
        override fun pendingDeletions(): Set<String> = emptySet()
        override fun clearPendingDeletion(id: String) = Unit
    }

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
            val engine = LibMpvPlaybackEngine(paths = paths)
            val bridge = WindowsPlatformUiBridge(
                localeHost = WindowsLocaleHost(prefs) {},
                playbackEngine = engine,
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
                // VP3-DSK-06 / DSK-38: shut down the playback engine so threads/proxy/monitors do not leak across the test JVM.
                engine.shutdown()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun openTimeDocumentOpenerRefusesUngrantedLocalFilesAndUncShares() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-open-time-grants-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val grantedFile = File(tempDir, "granted.m3u").apply {
                writeText("#EXTM3U\n#EXTINF:-1,Allowed\nhttps://cdn.example.invalid/a.m3u8\n")
            }
            val ungrantedSecret = File(tempDir, "ungranted-secret.m3u").apply {
                writeText("#EXTM3U\n#EXTINF:-1,Secret\nhttps://cdn.example.invalid/b.m3u8\n")
            }
            val grants = DesktopLocalDocumentGrants(prefs)
            grants.grant(grantedFile.toURI().toString())

            val opener = GrantedLocalDocumentOpener(grants)
            assertNotNull("granted URI opens", opener.openBufferedSource(grantedFile.toURI().toString())?.also { it.close() })
            assertNotNull("canonical path of granted file opens", opener.openBufferedSource(grantedFile.absolutePath)?.also { it.close() })
            assertNull("ungranted local file must be refused at open time", opener.openBufferedSource(ungrantedSecret.absolutePath))
            assertNull("ungranted UNC share must be refused at open time", opener.openBufferedSource("\\\\192.168.1.99\\share\\x.m3u"))

            // End-to-end SyncRepository check: ungranted local source injected into DB/secrets must fail sync cleanly.
            val host = WindowsStorePlatformHost(paths = paths, prefs = prefs)
            val secrets = MemorySecrets()
            secrets.setSecrets("granted", SourceSecrets(playlistUrl = grantedFile.toURI().toString()))
            secrets.setSecrets("injected", SourceSecrets(playlistUrl = ungrantedSecret.absolutePath))
            for (id in listOf("granted", "injected")) {
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = id,
                        name = id,
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    ),
                )
            }
            val repo = host.createSyncRepository(db, secrets, IptvHttpClient())
            val summary = repo.syncAllEnabledSources()
            assertEquals(1, summary.syncedSources)
            assertEquals(1, summary.failedSources)
            assertTrue(db.channelDao().getBySource("granted").any { it.title == "Allowed" })
            assertTrue("ungranted local file must yield zero synced channels", db.channelDao().getBySource("injected").isEmpty())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun remoteSharesAreOnlyAllowedWhenTheUserChoseExactlyThatReference() {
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
                assertFalse(remote, grants.isGrantedForOpen(remote))
            }
            grants.grant(remotes[0])
            assertTrue("the share the user typed is a recorded choice", host.hasRecordedLocalDocumentChoice("  ${remotes[0]}  "))
            assertTrue(grants.isGrantedForOpen(remotes[0]))
            for (other in remotes.drop(1) + "\\\\192.168.1.51\\share\\x.m3u") {
                assertFalse("only the exact reference is honoured: $other", host.hasRecordedLocalDocumentChoice(other))
                assertFalse("exact string required for open too: $other", grants.isGrantedForOpen(other))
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
