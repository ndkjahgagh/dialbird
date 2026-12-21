package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.RecentChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LocalDocumentOpener
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.XtreamClient
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.IOException
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SelectivePlaylistSyncTest {
    private val credentials = SourceSecrets(xtreamBaseUrl = "https://provider.example.org", xtreamUsername = "mock", xtreamPassword = "mock")
    private val source = PlaylistSourceEntity(
        id = "iptv", name = "Provider", sourceType = SourceType.XTREAM.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name, includeSportsReplayVod = false,
    )

    private fun row(category: String, channel: Int, name: String = "Channel $channel") =
        """{"stream_id":$channel,"name":"$name","category_id":"$category","epg_channel_id":"tv$channel"}"""

    private class Provider(
        names: Map<String, String>,
        categoryStatus: Int = 200,
        streams: (String?) -> String,
    ) {
        val requests = CopyOnWriteArrayList<String>()
        private val categories = names.entries.joinToString(",", "[", "]") { (id, name) ->
            """{"category_id":"$id","category_name":"$name"}"""
        }
        private fun date(delta: Long) = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z")
            .withZone(ZoneOffset.UTC).format(Instant.now().plusSeconds(delta))

        val http = IptvHttpClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val id = req.url.queryParameter("category_id")
            val action = if (req.url.encodedPath.endsWith("xmltv.php")) "guide" else req.url.queryParameter("action") ?: "login"
            requests.add(if (action == "get_live_streams") "live/${id ?: "all"}" else action)
            val body = when (action) {
                "login" -> """{"user_info":{"auth":1,"status":"Active"}}"""
                "get_live_categories" -> categories
                "get_live_streams" -> streams(id)
                "guide" -> """<tv><programme start="${date(-300)}" stop="${date(3600)}" channel="tv1"><title>News</title></programme></tv>"""
                else -> error("Unexpected request $action")
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(if (id != null) categoryStatus else 200).message("Response")
                .body(body.toResponseBody()).build()
        }.build())
    }

    private fun withDb(block: suspend (DialbirdDatabase) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("selective-import-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("test.db"))
        try {
            block(db)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun completeScheduledRefreshPrunesOnlyAfterEverySourceIsSafe() = withDb { db ->
        val other = source.copy(id = "second")
        var fail = false
        val provider = Provider(mapOf("1" to "A", "2" to "B")) {
            if (fail) throw IOException("offline")
            "[${row("1", 1)}]"
        }
        val store = InMemorySecretStore().apply {
            setSecrets(source.id, credentials)
            setSecrets(other.id, credentials)
        }
        val prefs = InMemoryPreferencesStore()
        val repo = SyncRepository(db = db, secretProvider = store, httpClient = provider.http, extraEpgScopePrefs = prefs)
        val sources = db.playlistSourceDao()
        sources.upsertAll(listOf(source, other))
        val due = setOf(source.id, other.id)
        db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "gone", addedEpochSec = 1L))
        db.recentChannelDao().upsert(RecentChannelEntity(channelId = "gone", lastWatchedEpochSec = 1L))
        db.channelPrefDao().upsert(ChannelPrefEntity(channelId = "gone", customTitle = "Saved"))
        suspend fun refresh(ids: Set<String>, retained: Boolean = true) {
            val summary = repo.syncAllEnabledSources(onlySourceIds = ids)
            assertEquals(fail, summary.failedSources > 0, summary.errorMessages.toString())
            assertEquals(retained, "gone" in db.favoriteDao().getAllIdsAcrossProfiles())
            assertEquals(retained, db.recentChannelDao().getAllAcrossProfiles().any { it.channelId == "gone" })
            assertEquals(retained, db.channelPrefDao().getById("gone")?.customTitle == "Saved")
        }
        refresh(setOf(source.id))
        sources.setEnabled(other.id, false)
        refresh(due)
        sources.upsert(other.copy(includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(listOf("A"))))
        refresh(due)
        sources.upsert(other)
        prefs.edit { putString(SyncRepository.PREF_SOURCE_FILTER_DSL_JSON, """{"second":"A"}""") }
        refresh(due)
        prefs.edit { remove(SyncRepository.PREF_SOURCE_FILTER_DSL_JSON) }
        fail = true
        refresh(due)
        fail = false
        refresh(due, retained = false)
    }

    @Test
    fun selectedGroupsAdmitUnmatchedMarketsButKeepSmartContentRules() = withDb { db ->
        val names = mapOf("1" to "US| NEWS NETWORK", "2" to "Community", "3" to "Unselected")
        val provider = Provider(names) { id ->
            when (id) {
                "1" -> "[${row(id, 1, "CNN")},${row(id, 2, "Telemundo")}]"
                "2" -> "[${row(id, 3)}]"
                else -> error("unexpected category")
            }
        }
        val repo = SyncRepository(db = db, secretProvider = InMemorySecretStore().apply { setSecrets(source.id, credentials) }, httpClient = provider.http)
        db.playlistSourceDao().upsert(source.copy(
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(names.values.take(2)),
        ))
        assertNull(repo.syncSingleSource(source.id))
        assertEquals(setOf("CNN", "Channel 3"), db.channelDao().getBySource(source.id).map { it.title }.toSet())
    }

    @Test
    fun rateLimitStopsWithoutRetryingOtherHostsOrReplacingTheCatalog() = withDb { db ->
        val store = InMemorySecretStore().apply {
            setSecrets(source.id, credentials.copy(xtreamBackupBaseUrl = "https://backup.example.org"))
        }
        val names = mapOf("1" to "A", "2" to "B")
        db.playlistSourceDao().upsert(source.copy(includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(listOf("A"))))
        val initial = Provider(names) { "[${row("1", 1)}]" }
        assertNull(SyncRepository(db = db, secretProvider = store, httpClient = initial.http).syncSingleSource(source.id))
        val limited = Provider(names, categoryStatus = 429) { "[]" }
        assertNotNull(SyncRepository(db = db, secretProvider = store, httpClient = limited.http).syncSingleSource(source.id))
        assertEquals(listOf("login", "get_live_categories", "live/1"), limited.requests.toList())
        assertEquals("Channel 1", db.channelDao().getBySource(source.id).single().title)
    }

    @Test
    fun largerSelectionsUseOneFilteredDownloadAndOnlyOfferKnownUngroupedStreams() = withDb { db ->
        val names = (1..13).associate { it.toString() to "Group $it" }
        val provider = Provider(names, categoryStatus = 429) {
            (1..14).joinToString(",", "[", "]") { row(it.toString(), it) }
        }
        val store = InMemorySecretStore().apply { setSecrets(source.id, credentials) }
        val repo = SyncRepository(db = db, secretProvider = store, httpClient = provider.http)
        suspend fun hasUngrouped() = repo.fetchAvailableGroupsForSource(source, credentials).any { SourceGroupFilter.isUngrouped(it.groupName) }
        assertEquals(false, hasUngrouped())
        db.playlistSourceDao().upsert(source.copy(includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(names.values.take(12))))
        assertNull(repo.syncSingleSource(source.id))
        assertEquals(listOf("live/all"), provider.requests.filter { it.startsWith("live/") })
        assertEquals(names.values.take(12).toSet(), db.channelDao().getBySource(source.id).map { it.rawGroup }.toSet())
        assertEquals(false, hasUngrouped())
        db.playlistSourceDao().upsert(source)
        assertNull(repo.syncSingleSource(source.id))
        assertTrue(hasUngrouped())
    }

    @Test
    fun discoversWithoutStreamsThenRequestsEachMatchingIdOnly() = withDb { db ->
        val provider = Provider(mapOf("1" to "US  News", "A&B" to "us news", "3" to "México", "4" to "Other")) { id ->
            when (id) {
                "1" -> "[${row(id, 1)}]"
                "A&B" -> "[${row(id, 2)}]"
                "3" -> "[${row(id, 3)}]"
                else -> error("Unrequested category $id")
            }
        }
        val secrets = InMemorySecretStore()
        val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = provider.http)
        val groups = repo.fetchAvailableGroupsForSource(source, credentials)
        assertNull(db.playlistSourceDao().getById(source.id))
        assertEquals(listOf("login", "get_live_categories"), provider.requests.toList())
        assertTrue(groups.all { it.channelCount < 0 })
        assertEquals(1, groups.count { it.groupName == "US News" })
        val names = groups.map { it.groupName }.filter { it in setOf("US News", "México") }
        secrets.setSecrets(source.id, credentials)
        db.playlistSourceDao().upsert(source.copy(includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(names)))
        assertNull(repo.syncSingleSource(source.id))
        assertEquals(listOf("live/1", "live/A&B", "live/3"), provider.requests.filter { it.startsWith("live/") })
        assertEquals(3, db.channelDao().countForSource(source.id))
        assertEquals(1, db.epgProgramDao().countForSource(source.id))
    }

    @Test
    fun ignoredCategoryRestartsCleanAndFailureOnLaterCategoryKeepsPublishedRows() = withDb { db ->
        var fail = false
        val provider = Provider(mapOf("1" to "A", "2" to "B", "3" to "C")) { id ->
            when {
                id == "1" -> "[${row("1", 8)}]"
                id == "2" && fail -> throw IOException("provider unavailable")
                else -> "[${row("1", 1)},${row("2", 2)},${row("3", 3)}]"
            }
        }
        val secrets = InMemorySecretStore().apply { setSecrets(source.id, credentials) }
        val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = provider.http)
        db.playlistSourceDao().upsert(source.copy(includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(listOf("A", "B"))))
        assertNull(repo.syncSingleSource(source.id))
        assertEquals(listOf("live/1", "live/2", "live/all"), provider.requests.filter { it.startsWith("live/") })
        val published = setOf("Channel 1", "Channel 2")
        assertEquals(published, db.channelDao().getBySource(source.id).map { it.title }.toSet())
        fail = true
        provider.requests.clear()
        assertNotNull(repo.syncSingleSource(source.id))
        assertTrue("live/all" !in provider.requests)
        assertEquals(published, db.channelDao().getBySource(source.id).map { it.title }.toSet())
    }

    @Test
    fun rejectedCategoriesMayUseFilteredFallbackButAuthFailureMustStop() = withDb { db ->
        val store = InMemorySecretStore().apply { setSecrets(source.id, credentials) }
        db.playlistSourceDao().upsert(source.copy(includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(listOf("A"))))
        for (code in listOf(400, 404, 405, 422, 501, 401, 403)) {
            val provider = Provider(mapOf("1" to "A", "2" to "B"), code) { id ->
                if (id == null) "[${row("1", 1)},${row("2", 2)}]" else ""
            }
            val repo = SyncRepository(db = db, secretProvider = store, httpClient = provider.http)
            val error = repo.syncSingleSource(source.id)
            if (code == 401 || code == 403) {
                assertNotNull(error)
                assertTrue("live/all" !in provider.requests)
            } else {
                assertNull(error)
                assertEquals(1, provider.requests.count { it == "live/all" })
            }
            assertEquals("Channel 1", db.channelDao().getBySource(source.id).single().title)
        }
    }

    @Test
    fun multiRequestLimitsAndOrderApplyAcrossTheWholeSource() = runTest {
        val provider = Provider(mapOf("1" to "A", "2" to "B", "3" to "C")) { id ->
            "[${row(id!!, id.toInt())}]"
        }
        val client = XtreamClient(provider.http)
        val order = mutableListOf<Int>()
        suspend fun read(limit: Int) = client.fetchXtreamSourceStreamingAtDnsIndexAsync(
            source.id, credentials, "", false, maxEntries = limit, allowedGroupKeys = setOf("a", "b"),
        ) { order.add(it.sortOrder) }
        assertEquals(2, read(2).liveParsedCount)
        assertEquals(listOf(0, 1), order)
        assertFailsWith<IOException> { read(1) }
        val many = (1..100).associate { it.toString() to "Group $it" }
        for (keys in listOf(emptySet(), setOf("missing"), setOf("(No group)"), (1..50).map { "group $it" }.toSet())) {
            assertTrue(XtreamClient.selectedCategoryIds(many, keys).isEmpty())
        }
    }

    @Test
    fun radioRetryCannotSwallowStagingFailures() = runTest {
        var calls = 0
        val provider = Provider((1..25).associate { it.toString() to "Group $it" }) {
            if (++calls == 1) """[{"stream_id":1,"name":"Radio","category_id":"1","stream_type":"radio"}]"""
            else "[${row("2", 2)}]"
        }
        assertFailsWith<IOException> {
            XtreamClient(provider.http).fetchXtreamSourceStreamingAsync(source.id, credentials, "", false) {
                throw IOException("staging failed")
            }
        }
        assertEquals(2, calls)
    }

    @Test
    fun narrowingAndRestoringACommunityPlaylistKeepsUserData() = withDb { db ->
        val playlist = """
            US News,#genre#
            News,https://example.org/news.ts
            España,#genre#
            Canal ES,https://example.org/spain.ts
            Other,#genre#
            Music,https://example.org/music.ts
        """.trimIndent()
        val opener = object : LocalDocumentOpener {
            override fun openBufferedSource(uriString: String) = Buffer().writeUtf8(playlist)
        }
        val m3u = source.copy(sourceType = SourceType.M3U_PLAYLIST.name)
        val local = SourceSecrets(playlistUrl = "content://local/community.m3u")
        val store = InMemorySecretStore().apply { setSecrets(source.id, local) }
        val repo = SyncRepository(db = db, secretProvider = store, localDocumentOpener = opener)
        assertEquals(setOf("US News", "España", "Other"), repo.fetchAvailableGroupsForSource(m3u, local).map { it.groupName }.toSet())
        db.playlistSourceDao().upsert(m3u)
        assertEquals(3, repo.syncAllEnabledSources().totalVisibleChannels)
        val id = db.channelDao().getBySource(source.id).single { it.rawGroup == "Other" }.channelId
        db.favoriteDao().upsert(FavoriteChannelEntity(profileId = "default", channelId = id, addedEpochSec = 1L))
        db.channelPrefDao().upsert(ChannelPrefEntity(channelId = id, customTitle = "Saved"))
        db.playlistSourceDao().upsert(m3u.copy(
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(listOf("US News", "España")),
        ))
        assertEquals(2, repo.syncAllEnabledSources().totalVisibleChannels)
        assertTrue(id in db.favoriteDao().getAllIdsAcrossProfiles())
        db.playlistSourceDao().upsert(m3u)
        assertEquals(3, repo.syncAllEnabledSources().totalVisibleChannels)
        assertEquals("Saved", db.channelPrefDao().getById(id)?.customTitle)
    }
}
