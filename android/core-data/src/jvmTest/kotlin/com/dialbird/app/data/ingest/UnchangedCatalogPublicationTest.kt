package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import java.io.IOException
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class UnchangedCatalogPublicationTest {
    private val source = PlaylistSourceEntity(
        id = "unchanged-catalog", name = "Provider", sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
    )

    private class FailingSecrets(
        private val delegate: InMemorySecretStore,
    ) : SourceSecretProvider by delegate {
        var failDiscoveredGuides = false
        override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
            if (failDiscoveredGuides && secrets.discoveredEpgUrls.isNotEmpty()) throw IOException("vault unavailable")
            delegate.setSecrets(sourceId, secrets)
        }
    }

    private inner class Fixture(val db: DialbirdDatabase) {
        var unchanged = false
        var sendsValidators = true
        var notModifiedResponses = 0
        var playlist = "#EXTM3U\n" + entry("News", 1)
        val secrets = FailingSecrets(
            InMemorySecretStore().apply {
                setSecrets(source.id, SourceSecrets(playlistUrl = "https://provider.example.com/list.m3u"))
            },
        )
        val repo = SyncRepository(
            db = db,
            secretProvider = secrets,
            httpClient = IptvHttpClient(
                OkHttpClient.Builder()
                    .dns(object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> =
                            listOf(InetAddress.getByAddress(hostname, byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
                    })
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val isPlaylist = req.url.encodedPath == "/list.m3u"
                        val notModified = isPlaylist && unchanged && req.header("If-None-Match") != null
                        if (notModified) notModifiedResponses++
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fixture")
                            .code(if (notModified) 304 else if (isPlaylist) 200 else 503)
                            .apply { if (sendsValidators) header("ETag", "\"v1\"") }
                            .body((if (isPlaylist && !notModified) playlist else "").toResponseBody("text/plain".toMediaType()))
                            .build()
                    }
                    .build(),
            ),
        )
    }

    private fun entry(name: String, id: Int) =
        "#EXTINF:-1 tvg-id=\"ch$id\" group-title=\"Local\",$name\nhttps://cdn.example.com/$id.ts\n"

    private fun revision() = SyncRepository.catalogRevision.value

    private fun withFixture(block: suspend Fixture.() -> Unit) = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(source)
            Fixture(db).block()
        } finally {
            db.close()
        }
    }

    @Test
    fun unchangedPlaylistsDoNotRepublishTheCatalogue() = withFixture {
        val initial = revision()
        assertEquals(1, repo.syncAllEnabledSources().syncedSources)
        assertEquals(initial + 1, revision())

        unchanged = true
        assertEquals(1, repo.syncAllEnabledSources().syncedSources)
        assertNull(repo.syncSingleSource(source.id))
        assertEquals(2, notModifiedResponses)
        assertEquals(initial + 1, revision())
        assertEquals(1, db.channelDao().countForSource(source.id))
        assertEquals(1, assertNotNull(db.playlistSourceDao().getById(source.id)).lastSyncChannelCount)
    }

    @Test
    fun changedPlaylistsPublishOncePerRefresh() = withFixture {
        repo.syncAllEnabledSources()
        val before = revision()
        playlist += entry("Sports", 2)
        repo.syncAllEnabledSources()
        assertEquals(2, db.channelDao().countForSource(source.id))
        assertEquals(before + 1, revision())

        playlist += entry("Movies", 3)
        assertNull(repo.syncSingleSource(source.id))
        assertEquals(3, db.channelDao().countForSource(source.id))
        assertEquals(before + 2, revision())
    }

    @Test
    fun aVisibilityChangePublishesEvenWhenThePlaylistIsUnchanged() = withFixture {
        repo.syncAllEnabledSources()
        val channelId = db.channelDao().getChannelIdsForSource(source.id).single()
        db.channelDao().updateVisibilityPairs(listOf(channelId to "standby"))
        val before = revision()
        unchanged = true
        repo.syncAllEnabledSources()
        assertEquals(1, notModifiedResponses)
        assertEquals("visible", assertNotNull(db.channelDao().getById(channelId)).visibility)
        assertEquals(before + 1, revision())
    }

    @Test
    fun rowsCommittedByAFailedRefreshArePublishedByTheNextUnchangedOne() = withFixture {
        repo.syncAllEnabledSources()
        val before = revision()
        playlist = "#EXTM3U x-tvg-url=\"https://guide.example.com/guide.xml\"\n" + entry("News", 1) + entry("Sports", 2)
        secrets.failDiscoveredGuides = true
        assertEquals(1, repo.syncAllEnabledSources().failedSources)
        assertEquals(2, db.channelDao().countForSource(source.id))

        secrets.failDiscoveredGuides = false
        unchanged = true
        repo.syncAllEnabledSources()
        assertTrue(notModifiedResponses > 0)
        assertEquals(before + 1, revision())
    }

    @Test
    fun anIdenticalPlaylistWithoutValidatorsKeepsTheStoredRows() = withFixture {
        sendsValidators = false
        playlist += entry("Sports", 2) + "#EXTINF:5400 group-title=\"NBA Replays\",Lakers vs Celtics\nhttps://cdn.example.com/movie/9.mp4\n"
        db.playlistSourceDao().upsert(source.copy(includeSportsReplayVod = true))
        repo.syncAllEnabledSources()
        val rows = db.channelDao().getBySource(source.id)
        assertEquals(1, db.sportsReplayDao().countReplaysForSource(source.id))
        db.sportsReplayDao().deleteBySource(source.id)
        val before = revision()

        assertEquals(1, repo.syncAllEnabledSources().syncedSources)
        assertNull(repo.syncSingleSource(source.id))
        // Sealed addresses differ after every commit, so equal rows were not written again.
        assertEquals(rows, db.channelDao().getBySource(source.id))
        assertEquals(before, revision())
        assertEquals(1, db.sportsReplayDao().countReplaysForSource(source.id))
        assertEquals(0, db.channelDao().countStagingForSource("${source.id}__staging"))
        assertEquals(2, assertNotNull(db.playlistSourceDao().getById(source.id)).lastSyncChannelCount)
    }

    @Test
    fun everyKindOfLineupChangeIsStillCommitted() = withFixture {
        sendsValidators = false
        repo.syncAllEnabledSources()
        suspend fun commits(change: suspend () -> Unit) {
            val before = revision()
            change()
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            assertEquals(before + 1, revision())
        }
        commits { playlist = playlist.replace(",News", ",News HD") }
        assertEquals("News HD", db.channelDao().getBySource(source.id).single().title)
        commits { playlist = playlist.replace("group-title=\"Local\"", "group-title=\"Regional\"") }
        commits { playlist = playlist.replace("/1.ts", "/1.m3u8") }
        commits { playlist = playlist.replace("group-title", "user-agent=\"Player\" group-title") }
        commits { secrets.setSecrets(source.id, secrets.getSecrets(source.id).copy(streamStorageKey = StreamFieldCipher.newKey())) }
        commits { db.channelDao().deleteBySource(source.id) }
        assertEquals(1, db.channelDao().countForSource(source.id))
    }

    @Test
    fun aDifferenceAnywhereInALongLineupIsCommittedWhole() = withFixture {
        sendsValidators = false
        val names = (1..1_000).associateWithTo(LinkedHashMap()) { "Station $it" }
        suspend fun refresh(): Map<String, String> {
            playlist = "#EXTM3U\n" + names.entries.joinToString("") { entry(it.value, it.key) }
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            val rows = db.channelDao().getBySource(source.id)
            assertEquals(names.values.toList(), rows.sortedBy { it.sortOrder }.map { it.title })
            val key = secrets.getSecrets(source.id)
            assertTrue(rows.all { StreamFieldCipher.open(it.streamRef, key) == "https://cdn.example.com/${it.tvgId.removePrefix("ch")}.ts" })
            assertEquals(0, db.channelDao().countStagingForSource("${source.id}__staging"))
            return rows.associate { it.tvgId to it.channelId }
        }
        val ids = refresh()
        assertEquals(ids, refresh())
        names[700] = "Renamed"
        assertEquals(ids - "ch700", refresh() - "ch700")
        names[1_001] = "Added"
        refresh()
        names.remove(1_001)
        refresh()
        // Ends exactly where the first batch does.
        names.keys.removeAll { it > 500 }
        assertEquals(ids.filterKeys { it.removePrefix("ch").toInt() <= 500 }, refresh())
        val before = revision()
        refresh()
        assertEquals(before, revision())
    }

    @Test
    fun aRepeatedSmartLineupKeepsItsSelectedGroups() = withFixture {
        sendsValidators = false
        db.playlistSourceDao().upsert(source.copy(classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name))
        fun station(name: String, group: String, id: Int) =
            "#EXTINF:-1 tvg-id=\"s$id\" group-title=\"$group\",$name\nhttps://cdn.example.com/s$id.ts\n"
        val body = station("XX: Kanal", "Unknown Market", 1) + station("US: ESPN HD", "US Sports", 2) + station("US: CNN HD", "US News", 3)
        suspend fun refresh(text: String): Pair<List<String>, Int> {
            playlist = "#EXTM3U\n$text"
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            return db.channelDao().getBySource(source.id).map { "${it.title} ${it.visibility}" }.sorted() to
                assertNotNull(db.playlistSourceDao().getById(source.id)).lastSyncChannelCount
        }
        for (groups in listOf(null, "[\"US Sports\",\"Unknown Market\"]")) {
            db.playlistSourceDao().upsert(assertNotNull(db.playlistSourceDao().getById(source.id)).copy(includedGroupsJson = groups))
            val first = refresh(body)
            assertTrue(first.first.isNotEmpty())
            assertEquals(first, refresh(body))
            refresh(body + station("US: TNT HD", "US Sports", 4))
            assertEquals(first, refresh(body))
        }
    }

    @Test
    fun aDuplicateSetAsideEarlierStillCountsForItsGroup() = withFixture {
        sendsValidators = false
        db.playlistSourceDao().upsert(
            source.copy(classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name, includedGroupsJson = "[\"US| NFL TEAMS\",\"US Sports\"]"),
        )
        fun station(name: String, group: String, id: Int) =
            "#EXTINF:-1 tvg-id=\"s$id\" group-title=\"$group\",$name\nhttps://cdn.example.com/s$id.ts\n"
        playlist = "#EXTM3U\n" + station("US: NFL Network", "US| NFL TEAMS", 1) + station("US: Chicago Bears", "US| NFL TEAMS", 2) +
            (3..600).joinToString("") { station("US: Sports Arena $it", "US Sports", it) }
        suspend fun visibilities() = db.channelDao().getBySource(source.id).associate { it.tvgId to it.visibility }
        repo.syncAllEnabledSources()
        val first = visibilities()
        assertEquals(listOf("visible", "hidden_pool"), listOf(first["s1"], first["s2"]))

        val network = db.channelDao().getBySource(source.id).single { it.tvgId == "s1" }.channelId
        db.channelDao().updateVisibilityPairs(listOf(network to "standby"))
        playlist += station("US: Sports Arena 601", "US Sports", 601)
        repo.syncAllEnabledSources()
        assertEquals(first, visibilities() - "s601")
    }
}
