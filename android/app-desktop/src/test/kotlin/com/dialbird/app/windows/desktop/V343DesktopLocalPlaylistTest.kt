package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/**
 * D-03: "Open playlist file" stores a `file:` URI (and users may type a plain path). The desktop host must wire a
 * local document opener so sync (and M3U On-Demand) read the file instead of handing it to OkHttp.
 */
class V343DesktopLocalPlaylistTest {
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
    fun desktopHostSyncsPickerUriAndTypedPathPlaylistsAndLoadsLocalOnDemand() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird v343 desktop local ").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val playlist = File(tempDir, "my channels.m3u").apply {
                writeText(
                    """
                    #EXTM3U
                    #EXTINF:-1 tvg-id="news.us" group-title="News",News One
                    https://cdn.example.invalid/live/news.m3u8
                    #EXTINF:-1 tvg-id="local.lan" group-title="Local",LAN Tuner
                    http://192.168.1.50:5004/auto/v2.1
                    #EXTINF:7200 group-title="Movies",Feature Film (2024)
                    https://cdn.example.invalid/movie/feature.mp4
                    """.trimIndent(),
                )
            }
            val host = WindowsStorePlatformHost(paths = paths, prefs = prefs)
            assertFalse(
                "a restored reference the user never picked is refused even though the file exists",
                host.hasPersistedReadUriPermission(playlist.toURI().toString()),
            )
            DesktopLocalDocumentGrants(prefs).grant(playlist.toURI().toString())
            DesktopLocalDocumentGrants(prefs).grant(tempDir.absolutePath)
            assertTrue("a picked document may be referenced by a restore", host.hasPersistedReadUriPermission(playlist.toURI().toString()))
            assertFalse("directories are not playlists", host.hasPersistedReadUriPermission(tempDir.absolutePath))

            val secrets = MemorySecrets()
            secrets.setSecrets("picked", SourceSecrets(playlistUrl = playlist.toURI().toString()))
            secrets.setSecrets("typed", SourceSecrets(playlistUrl = playlist.absolutePath))
            for (id in listOf("picked", "typed")) {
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
            assertEquals(summary.errorMessages.joinToString(), 0, summary.failedSources)
            assertEquals(2, summary.syncedSources)
            for (id in listOf("picked", "typed")) {
                val titles = db.channelDao().getBySource(id).map { it.title }.toSet()
                assertTrue("$id: $titles", "News One" in titles)
                // P0-08: local playlists block private-LAN stream URLs by default unless explicitly opted in.
                assertFalse("$id: LAN streams must be blocked unless allowPrivateLanForLocalPlaylist=true: $titles", "LAN Tuner" in titles)
                assertEquals("", db.playlistSourceDao().getById(id)!!.lastSyncError)
            }

            // Explicit opt-in allows private-LAN tuner streams inside a local M3U playlist.
            secrets.setSecrets("picked", SourceSecrets(playlistUrl = playlist.toURI().toString(), allowPrivateLanForLocalPlaylist = true))
            secrets.setSecrets("typed", SourceSecrets(playlistUrl = playlist.absolutePath, allowPrivateLanForLocalPlaylist = true))
            val lanSummary = repo.syncAllEnabledSources()
            assertEquals(lanSummary.errorMessages.joinToString(), 0, lanSummary.failedSources)
            assertEquals(2, lanSummary.syncedSources)
            for (id in listOf("picked", "typed")) {
                val titles = db.channelDao().getBySource(id).map { it.title }.toSet()
                assertTrue("$id: $titles", "News One" in titles)
                assertTrue("$id: LAN streams must be allowed when allowPrivateLanForLocalPlaylist=true: $titles", "LAN Tuner" in titles)
                assertEquals("", db.playlistSourceDao().getById(id)!!.lastSyncError)
            }

            val vod = host.createVodRepository(IptvHttpClient())
            val movieCats = vod.getCategoriesAsync(
                source = db.playlistSourceDao().getById("picked")!!,
                secrets = secrets.getSecrets("picked"),
                kind = VodKind.MOVIE,
                globalDefaultUserAgent = "Dialbird",
            )
            assertTrue("local M3U On-Demand must load: $movieCats", movieCats.isNotEmpty())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
